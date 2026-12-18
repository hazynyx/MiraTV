package com.hazynyx.miratvsender;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Captures the Android screen via MediaProjection -> hardware H.264 MediaCodec and optional
 * system audio via AudioPlaybackCapture -> AAC MediaCodec, muxing both into TsMuxer.
 */
final class ScreenStreamer {
    private static final String TAG = "MiraTVSender";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;

    private final Context ctx;
    private final MediaProjection projection;
    private final TsMuxer muxer;
    private final int width;
    private final int height;
    private final int bitrateBps;
    private final boolean enableAudio;

    private volatile boolean running;
    private MediaCodec videoCodec;
    private Surface inputSurface;
    private VirtualDisplay virtualDisplay;
    private Thread videoThread;

    private AudioRecord audioRecord;
    private MediaCodec audioCodec;
    private Thread audioFeedThread;
    private Thread audioDrainThread;

    ScreenStreamer(Context ctx, MediaProjection projection, TsMuxer muxer, boolean hd1080p, boolean enableAudio) {
        this.ctx = ctx;
        this.projection = projection;
        this.muxer = muxer;
        this.width = hd1080p ? 1920 : 1280;
        this.height = hd1080p ? 1080 : 720;
        this.bitrateBps = hd1080p ? 10_000_000 : 6_000_000;
        this.enableAudio = enableAudio;
    }

    void start() throws IOException {
        running = true;
        startVideo();
        if (enableAudio) {
            try {
                startAudio();
            } catch (Throwable t) {
                Log.w(TAG, "Audio capture unavailable, continuing video-only: " + t.getMessage());
            }
        }
    }

    void requestKeyframe() {
        MediaCodec vc = videoCodec;
        if (vc == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            vc.setParameters(b);
        } catch (Exception ignored) { }
    }

    void stop() {
        running = false;
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Exception ignored) { }
            virtualDisplay = null;
        }
        if (videoCodec != null) {
            try { videoCodec.signalEndOfInputStream(); } catch (Exception ignored) { }
        }
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Exception ignored) { }
        }
        joinQuiet(videoThread);
        joinQuiet(audioFeedThread);
        joinQuiet(audioDrainThread);

        if (videoCodec != null) {
            try { videoCodec.stop(); videoCodec.release(); } catch (Exception ignored) { }
            videoCodec = null;
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Exception ignored) { }
            inputSurface = null;
        }
        if (audioCodec != null) {
            try { audioCodec.stop(); audioCodec.release(); } catch (Exception ignored) { }
            audioCodec = null;
        }
        if (audioRecord != null) {
            try { audioRecord.release(); } catch (Exception ignored) { }
            audioRecord = null;
        }
        try { muxer.flushRtp(); } catch (IOException ignored) { }
    }

    private void startVideo() throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);

        videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            videoCodec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (RuntimeException e) {
            // Some SoC encoders reject CBR mode; fall back to default bitrate mode
            videoCodec.release();
            videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            f.removeKey(MediaFormat.KEY_BITRATE_MODE);
            videoCodec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        inputSurface = videoCodec.createInputSurface();
        videoCodec.start();

        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) wm.getDefaultDisplay().getRealMetrics(dm);
        int dpi = dm.densityDpi > 0 ? dm.densityDpi : 320;

        virtualDisplay = projection.createVirtualDisplay(
                "MiraTV-Cast", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, null);

        videoThread = new Thread(new Runnable() {
            @Override public void run() { drainVideoLoop(); }
        }, "video-enc");
        videoThread.start();
    }

    private void drainVideoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int idx = videoCodec.dequeueOutputBuffer(info, 20000);
                if (idx < 0) continue;
                ByteBuffer buf = videoCodec.getOutputBuffer(idx);
                if (buf != null && info.size > 0) {
                    byte[] data = new byte[info.size];
                    buf.position(info.offset);
                    buf.get(data, 0, info.size);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        muxer.setVideoCsd(data);
                    } else {
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        muxer.writeVideo(data, 0, data.length, info.presentationTimeUs, key);
                    }
                }
                videoCodec.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            } catch (Exception e) {
                if (running) Log.w(TAG, "video drain: " + e.getMessage());
                break;
            }
        }
    }

    private void startAudio() throws IOException {
        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();

        AudioFormat af = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();

        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        audioRecord = new AudioRecord.Builder()
                .setAudioFormat(af)
                .setBufferSizeInBytes(Math.max(minBuf * 2, 16384))
                .setAudioPlaybackCaptureConfig(cfg)
                .build();
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IOException("AudioRecord init failed");
        }

        MediaFormat mf = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
        mf.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        mf.setInteger(MediaFormat.KEY_BIT_RATE, 192000);
        mf.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);

        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audioCodec.configure(mf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        audioCodec.start();
        audioRecord.startRecording();

        audioFeedThread = new Thread(new Runnable() {
            @Override public void run() { feedAudioLoop(); }
        }, "audio-cap");
        audioDrainThread = new Thread(new Runnable() {
            @Override public void run() { drainAudioLoop(); }
        }, "audio-enc");
        audioFeedThread.start();
        audioDrainThread.start();
    }

    private void feedAudioLoop() {
        byte[] pcm = new byte[4096];
        long startNs = System.nanoTime();
        long totalSamples = 0;
        while (running) {
            int n = audioRecord.read(pcm, 0, pcm.length);
            if (n <= 0) continue;
            try {
                int idx = audioCodec.dequeueInputBuffer(10000);
                if (idx >= 0) {
                    ByteBuffer in = audioCodec.getInputBuffer(idx);
                    in.clear();
                    int put = Math.min(n, in.capacity());
                    in.put(pcm, 0, put);
                    long ptsUs = (totalSamples * 1_000_000L) / SAMPLE_RATE;
                    if (ptsUs == 0) ptsUs = (System.nanoTime() - startNs) / 1000L;
                    audioCodec.queueInputBuffer(idx, 0, put, ptsUs, 0);
                    totalSamples += put / (CHANNELS * 2);
                }
            } catch (Exception e) {
                if (running) Log.w(TAG, "audio feed: " + e.getMessage());
                break;
            }
        }
    }

    private void drainAudioLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        final int rateIdx = TsMuxer.adtsSampleRateIndex(SAMPLE_RATE);
        while (running) {
            try {
                int idx = audioCodec.dequeueOutputBuffer(info, 20000);
                if (idx < 0) continue;
                ByteBuffer buf = audioCodec.getOutputBuffer(idx);
                if (buf != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    byte[] raw = new byte[info.size];
                    buf.position(info.offset);
                    buf.get(raw, 0, info.size);
                    muxer.writeAudioAdts(raw, 0, raw.length, info.presentationTimeUs, rateIdx, CHANNELS);
                }
                audioCodec.releaseOutputBuffer(idx, false);
            } catch (Exception e) {
                if (running) Log.w(TAG, "audio drain: " + e.getMessage());
                break;
            }
        }
    }

    private static void joinQuiet(Thread t) {
        if (t != null) {
            try { t.join(500); } catch (InterruptedException ignored) { }
        }
    }
}
