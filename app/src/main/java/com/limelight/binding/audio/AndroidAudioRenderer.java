package com.limelight.binding.audio;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.audiofx.AudioEffect;
import android.os.Build;

import com.limelight.LimeLog;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.jni.MoonBridge;

import java.util.concurrent.ArrayBlockingQueue;

public class AndroidAudioRenderer implements AudioRenderer {

    private final Context context;
    private final boolean enableAudioFx;

    private AudioTrack track;

    // On Amlogic boxes (onn 4K Pro), AudioTrack.write() into the Dolby MS12 mixer blocks for
    // ~150 ms at a time. Writing from the decode thread then backs up moonlight-common-c's
    // 30-packet queue, which flushes 150-300 ms of audio at once. Instead we hand decoded
    // frames to a dedicated drain thread through a bounded queue, so decoding never blocks.
    private static final int DRAIN_QUEUE_FRAMES = 60; // ~300 ms of 5 ms Opus frames
    private ArrayBlockingQueue<short[]> drainQueue;
    private Thread drainThread;
    private volatile boolean draining;

    // Keep audio close to the picture: when more than ~100 ms is queued, drop 1 in 8
    // incoming 5 ms frames until it's back down. That trims about 60 ms per second.
    private static final int DRAIN_TARGET_FRAMES = 20;
    private int trimCounter;

    public AndroidAudioRenderer(Context context, boolean enableAudioFx) {
        this.context = context;
        this.enableAudioFx = enableAudioFx;
    }

    private AudioTrack createAudioTrack(int channelConfig, int sampleRate, int bufferSize, boolean lowLatency) {
        AudioAttributes.Builder attributesBuilder = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME);
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .build();

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Use FLAG_LOW_LATENCY on L through N
            if (lowLatency) {
                attributesBuilder.setFlags(AudioAttributes.FLAG_LOW_LATENCY);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioTrack.Builder trackBuilder = new AudioTrack.Builder()
                    .setAudioFormat(format)
                    .setAudioAttributes(attributesBuilder.build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferSize);

            // Use PERFORMANCE_MODE_LOW_LATENCY on O and later
            if (lowLatency) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }

            return trackBuilder.build();
        }
        else {
            return new AudioTrack(attributesBuilder.build(),
                    format,
                    bufferSize,
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE);
        }
    }

    @Override
    public int setup(MoonBridge.AudioConfiguration audioConfiguration, int sampleRate, int samplesPerFrame) {
        int channelConfig;
        int bytesPerFrame;

        switch (audioConfiguration.channelCount)
        {
            case 2:
                channelConfig = AudioFormat.CHANNEL_OUT_STEREO;
                break;
            case 4:
                channelConfig = AudioFormat.CHANNEL_OUT_QUAD;
                break;
            case 6:
                channelConfig = AudioFormat.CHANNEL_OUT_5POINT1;
                break;
            case 8:
                // AudioFormat.CHANNEL_OUT_7POINT1_SURROUND isn't available until Android 6.0,
                // yet the CHANNEL_OUT_SIDE_LEFT and CHANNEL_OUT_SIDE_RIGHT constants were added
                // in 5.0, so just hardcode the constant so we can work on Lollipop.
                channelConfig = 0x000018fc; // AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
                break;
            default:
                LimeLog.severe("Decoder returned unhandled channel count");
                return -1;
        }

        LimeLog.info("Audio channel config: "+String.format("0x%X", channelConfig));

        bytesPerFrame = audioConfiguration.channelCount * samplesPerFrame * 2;

        // We're not supposed to request less than the minimum
        // buffer size for our buffer, but it appears that we can
        // do this on many devices and it lowers audio latency.
        // We'll try the small buffer size first and if it fails,
        // use the recommended larger buffer size.

        // Amlogic boxes (onn 4K Pro, etc.) route PCM through Dolby MS12, which drains the
        // AudioTrack in ~150 ms bursts. With Moonlight's tiny buffer every write blocks, the
        // pending queue overflows, and 150-650 ms of audio gets dropped every few seconds.
        // Give the track room for those bursts instead.
        boolean amlogic = isAmlogicDevice();
        if (amlogic) {
            LimeLog.info("Amlogic device detected: using a large audio buffer for the MS12 mixer");
        }

        for (int i = 0; i < 4; i++) {
            boolean lowLatency;
            int bufferSize;

            if (amlogic && (i == 0 || i == 2)) {
                // Skip the small-buffer attempts
                continue;
            }

            // We will try:
            // 1) Small buffer, low latency mode
            // 2) Large buffer, low latency mode
            // 3) Small buffer, standard mode
            // 4) Large buffer, standard mode

            switch (i) {
                case 0:
                case 1:
                    lowLatency = true;
                    break;
                case 2:
                case 3:
                    lowLatency = false;
                    break;
                default:
                    // Unreachable
                    throw new IllegalStateException();
            }

            switch (i) {
                case 0:
                case 2:
                    bufferSize = bytesPerFrame * 2;
                    break;

                case 1:
                case 3:
                    // Try the larger buffer size
                    bufferSize = Math.max(AudioTrack.getMinBufferSize(sampleRate,
                            channelConfig,
                            AudioFormat.ENCODING_PCM_16BIT),
                            bytesPerFrame * 2);

                    if (amlogic) {
                        // ~250 ms of audio
                        bufferSize = Math.max(bufferSize, (sampleRate / 4) * audioConfiguration.channelCount * 2);
                    }

                    // Round to next frame
                    bufferSize = (((bufferSize + (bytesPerFrame - 1)) / bytesPerFrame) * bytesPerFrame);
                    break;
                default:
                    // Unreachable
                    throw new IllegalStateException();
            }

            // Skip low latency options if hardware sample rate doesn't match the content
            if (AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC) != sampleRate && lowLatency) {
                continue;
            }

            // Skip low latency options when using audio effects, since low latency mode
            // precludes the use of the audio effect pipeline (as of Android 13).
            if (enableAudioFx && lowLatency) {
                continue;
            }

            try {
                track = createAudioTrack(channelConfig, sampleRate, bufferSize, lowLatency);
                track.play();

                // Successfully created working AudioTrack. We're done here.
                LimeLog.info("Audio track configuration: "+bufferSize+" "+lowLatency);
                break;
            } catch (Exception e) {
                // Try to release the AudioTrack if we got far enough
                e.printStackTrace();
                try {
                    if (track != null) {
                        track.release();
                        track = null;
                    }
                } catch (Exception ignored) {}
            }
        }

        if (track == null) {
            // Couldn't create any audio track for playback
            return -2;
        }

        if (amlogic) {
            drainQueue = new ArrayBlockingQueue<>(DRAIN_QUEUE_FRAMES);
            draining = true;
            drainThread = new Thread(() -> {
                long lastLogMs = 0;
                int maxFill = 0;
                while (draining) {
                    try {
                        short[] frame = drainQueue.take();
                        maxFill = Math.max(maxFill, drainQueue.size() + 1);
                        long now = android.os.SystemClock.uptimeMillis();
                        if (now - lastLogMs >= 1000) {
                            LimeLog.info("Audio drain queue max fill: " + maxFill + "/" + DRAIN_QUEUE_FRAMES);
                            lastLogMs = now;
                            maxFill = 0;
                        }
                        track.write(frame, 0, frame.length);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "Audio drain");
            drainThread.setPriority(Thread.MAX_PRIORITY);
            drainThread.start();
        }

        return 0;
    }

    private static boolean isAmlogicDevice() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                Build.SOC_MANUFACTURER != null &&
                Build.SOC_MANUFACTURER.toLowerCase().contains("amlogic")) {
            return true;
        }
        return Build.HARDWARE != null && Build.HARDWARE.toLowerCase().contains("amlogic");
    }

    @Override
    public void playDecodedAudio(short[] audioData) {
        if (drainQueue != null) {
            // The native side reuses this array, so copy it. If the mixer has fallen more than
            // ~300 ms behind, drop the oldest frame rather than a whole burst.
            if (drainQueue.size() > DRAIN_TARGET_FRAMES && (++trimCounter % 8) == 0) {
                return;
            }
            short[] copy = audioData.clone();
            while (!drainQueue.offer(copy)) {
                drainQueue.poll();
            }
            return;
        }

        // Only queue up to 40 ms of pending audio data in addition to what AudioTrack is buffering for us.
        if (MoonBridge.getPendingAudioDuration() < 40) {
            // This will block until the write is completed. That can cause a backlog
            // of pending audio data, so we do the above check to be able to bound
            // latency at 40 ms in that situation.
            track.write(audioData, 0, audioData.length);
        }
        else {
            LimeLog.info("Too much pending audio data: " + MoonBridge.getPendingAudioDuration() +" ms");
        }
    }

    @Override
    public void start() {
        if (enableAudioFx) {
            // Open an audio effect control session to allow equalizers to apply audio effects
            Intent i = new Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
            i.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, track.getAudioSessionId());
            i.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName());
            i.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_GAME);
            context.sendBroadcast(i);
        }
    }

    @Override
    public void stop() {
        if (enableAudioFx) {
            // Close our audio effect control session when we're stopping
            Intent i = new Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
            i.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, track.getAudioSessionId());
            i.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName());
            context.sendBroadcast(i);
        }
    }

    @Override
    public void cleanup() {
        if (drainThread != null) {
            draining = false;
            drainThread.interrupt();
            try {
                drainThread.join(500);
            } catch (InterruptedException ignored) {}
            drainThread = null;
            drainQueue = null;
        }

        // Immediately drop all pending data
        track.pause();
        track.flush();

        track.release();
    }
}
