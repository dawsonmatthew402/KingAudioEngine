package com.stereoplayer.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegKitConfig;
import com.arthenica.ffmpegkit.FFmpegSession;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Zero-temp-file real-time FFmpeg Named-Pipe Streaming PCM playback engine.
 * Decodes ANY audio format/container directly into RAM pipe -> 64-bit AudioDspEngine -> AudioTrack
 * with < 50ms startup latency and instant -ss seeking.
 */
final class StreamingPcmPlayback extends PcmEngine {
    private final Context context;
    private final Uri sourceUri;
    private final AudioFormatInfo format;
    private final int upsampleRate;
    private final MusicUpsampling.Enhancement enhancement;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioDspEngine dsp = new AudioDspEngine();

    private volatile String errorMessage;
    private AudioTrack track;
    private PcmPlayback.Encoding encoding;
    private int outputRate;
    private int outputChannels;
    private int frameBytes;
    private int durationMillis;
    private long basePositionMs;
    private long writtenFrames;
    private volatile int positionMillis;
    private int generation;
    private boolean released, playing, looping, preparedNotified, prebuffering;
    private byte[] prebufferBytes;
    private int prebufferLength;

    private FFmpegSession activeSession;
    private String activePipe;
    private FileInputStream activeStream;
    private Thread pumpThread;
    private PowerManager.WakeLock wakeLock;

    StreamingPcmPlayback(Context context, Uri sourceUri, AudioFormatInfo format,
                         int upsampleRate, MusicUpsampling.Enhancement enhancement) {
        this.context = context.getApplicationContext();
        this.sourceUri = sourceUri;
        this.format = format;
        this.upsampleRate = upsampleRate;
        this.enhancement = enhancement == null ? MusicUpsampling.Enhancement.LINEAR : enhancement;
        this.durationMillis = format != null ? Math.max(0, format.durationMs) : 0;
    }

    @Override void prepareAsync() {
        new Thread(this::prepare, "KingPlayer Stream Prepare").start();
    }

    private void prepare() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
        try {
            int desiredRate = upsampleRate > 0 ? upsampleRate
                    : (format != null && format.isDsd()) ? 176400
                    : (format != null && format.sampleRate > 0) ? format.sampleRate : 48000;
            int desiredChannels = (format != null && format.channels == 1) ? 1 : 2;
            if (!openTrack(desiredRate, desiredChannels)) {
                errorMessage = "无法初始化原生流式音频输出";
                reportFailure();
                return;
            }
            synchronized (this) {
                if (released) {
                    releaseTrack();
                    return;
                }
                basePositionMs = 0;
                writtenFrames = 0;
                positionMillis = 0;
                preparedNotified = true;
            }
            main.post(() -> notifyCurrent(prepared, -1));
        } catch (RuntimeException | LinkageError error) {
            errorMessage = error.getMessage();
            reportFailure();
        }
    }

    private boolean openTrack(int desiredRate, int channels) {
        AudioManager manager = context.getSystemService(AudioManager.class);
        int mixerRate = 48000;
        if (manager != null) {
            try {
                int parsed = Integer.parseInt(manager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE));
                if (parsed > 0) mixerRate = parsed;
            } catch (RuntimeException ignored) {}
        }
        int[] candidateRates = {desiredRate, 192000, 96000, mixerRate, 48000, 44100};
        PcmPlayback.Encoding[] encodings = {
                PcmPlayback.Encoding.PCM_32,
                PcmPlayback.Encoding.PCM_FLOAT,
                PcmPlayback.Encoding.PCM_24,
                PcmPlayback.Encoding.PCM_16
        };
        int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        for (int rate : candidateRates) {
            if (rate < 8000 || rate > 384000) continue;
            for (PcmPlayback.Encoding enc : encodings) {
                if (Build.VERSION.SDK_INT < enc.minSdk) continue;
                AudioTrack candidate = null;
                try {
                    int minBytes = AudioTrack.getMinBufferSize(rate, mask, enc.androidFormat);
                    if (minBytes <= 0) continue;
                    int fBytes = channels * enc.bytes;
                    int targetBytes = Math.max(minBytes * 2, (rate / 10) * fBytes);
                    targetBytes = ((targetBytes + fBytes - 1) / fBytes) * fBytes;
                    AudioFormat af = new AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setChannelMask(mask)
                            .setEncoding(enc.androidFormat)
                            .build();
                    candidate = new AudioTrack.Builder()
                            .setAudioAttributes(attributes)
                            .setAudioFormat(af)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .setBufferSizeInBytes(targetBytes)
                            .build();
                    if (candidate.getState() == AudioTrack.STATE_INITIALIZED && candidate.getSampleRate() == rate) {
                        track = candidate;
                        encoding = enc;
                        outputRate = rate;
                        outputChannels = channels;
                        frameBytes = fBytes;
                        return true;
                    }
                } catch (RuntimeException ignored) {}
                if (candidate != null) candidate.release();
            }
        }
        return false;
    }

    private synchronized void startStreamAt(long seekMs) {
        stopCurrentPipeLocked();
        if (released || track == null) return;
        int myGen = ++generation;
        basePositionMs = Math.max(0, seekMs);
        writtenFrames = 0;
        positionMillis = (int) Math.min(Integer.MAX_VALUE, basePositionMs);
        dsp.resetState();

        String input = FFmpegKitConfig.getSafParameterForRead(context, sourceUri);
        if (input == null) {
            errorMessage = "无法读取音频文件";
            reportFailure();
            return;
        }
        String pipe = FFmpegKitConfig.registerNewFFmpegPipe(context);
        if (pipe == null) {
            errorMessage = "无法创建音频流管道";
            reportFailure();
            return;
        }
        activePipe = pipe;
        String[] cmd = AudioFormatInfo.buildStreamingPcmCommand(
                input, pipe, format, upsampleRate, outputRate, outputChannels,
                encoding.format, seekMs, enhancement);
        activeSession = FFmpegKit.executeWithArgumentsAsync(cmd, session -> {
            // EOF on pipe naturally finishes the reader loop.
        });

        Thread reader = new Thread(() -> pumpStream(myGen, pipe), "KingPlayer Stream Pump");
        pumpThread = reader;
        reader.start();
    }

    private void pumpStream(int myGen, String pipe) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(pipe);
            synchronized (this) {
                if (released || myGen != generation) {
                    try { fis.close(); } catch (IOException ignored) {}
                    return;
                }
                activeStream = fis;
            }
            int chunkFrames = Math.max(256, outputRate / 25); // ~40ms chunks for snappy DSP + low latency
            int chunkBytes = chunkFrames * frameBytes;
            byte[] raw = new byte[chunkBytes];
            ByteBuffer direct = ByteBuffer.allocateDirect(chunkBytes);
            int dspFmt = toDspFormat(encoding);

            // If launched in prebuffer mode, warm up ~200ms of PCM in RAM and wait silently for start()
            boolean isPrebuf;
            synchronized (this) { isPrebuf = prebuffering && !playing; }
            if (isPrebuf) {
                int targetPre = Math.max(frameBytes, Math.min(chunkBytes * 4, (outputRate / 5) * frameBytes));
                byte[] warm = new byte[targetPre];
                int filled = 0;
                while (filled < targetPre) {
                    int n = fis.read(warm, filled, targetPre - filled);
                    if (n < 0) break;
                    filled += n;
                    synchronized (this) {
                        if (released || myGen != generation || playing) break;
                    }
                }
                int alignedWarm = (filled / frameBytes) * frameBytes;
                synchronized (this) {
                    if (released || myGen != generation) return;
                    prebufferBytes = warm;
                    prebufferLength = alignedWarm;
                    prebuffering = false;
                }
            }

            // Flush any prebuffered RAM PCM immediately upon start() for zero-latency gapless handoff
            byte[] initialWarm;
            int initialLen;
            synchronized (this) {
                while (!released && myGen == generation && !playing) {
                    try {
                        wait();
                    } catch (InterruptedException ignored) {}
                }
                if (released || myGen != generation) return;
                initialWarm = prebufferBytes;
                initialLen = prebufferLength;
                prebufferBytes = null;
                prebufferLength = 0;
            }
            if (initialWarm != null && initialLen > 0) {
                int pos = 0;
                while (pos < initialLen) {
                    int step = Math.min(chunkBytes, initialLen - pos);
                    direct.clear();
                    direct.put(initialWarm, pos, step);
                    direct.flip();
                    dsp.process(direct, dspFmt, outputChannels, outputRate);
                    while (direct.hasRemaining()) {
                        int written = track.write(direct, direct.remaining(), AudioTrack.WRITE_BLOCKING);
                        if (written < 0) {
                            if (myGen == generation && !released) reportFailure();
                            return;
                        }
                        if (written > 0) {
                            long framesAdded = written / frameBytes;
                            synchronized (this) {
                                if (myGen != generation || released) return;
                                writtenFrames += framesAdded;
                                long playedMs = basePositionMs + (writtenFrames * 1000L / outputRate);
                                if (durationMillis > 0) playedMs = Math.min(durationMillis, playedMs);
                                positionMillis = (int) Math.min(Integer.MAX_VALUE, playedMs);
                            }
                        }
                    }
                    pos += step;
                }
            }

            while (true) {
                synchronized (this) {
                    while (!released && myGen == generation && !playing) {
                        try {
                            wait();
                        } catch (InterruptedException ignored) {}
                    }
                    if (released || myGen != generation) return;
                }

                // Read a whole number of audio frames from the FIFO pipe
                int offset = 0;
                while (offset < chunkBytes) {
                    int n = fis.read(raw, offset, chunkBytes - offset);
                    if (n < 0) break;
                    offset += n;
                    // Flush quickly once we have at least 10ms of audio so first sample plays immediately!
                    if (writtenFrames == 0 && offset >= Math.max(frameBytes, (outputRate / 100) * frameBytes)) break;
                }
                int aligned = (offset / frameBytes) * frameBytes;
                if (aligned <= 0) {
                    // End of stream reached!
                    handleStreamEof(myGen);
                    return;
                }

                direct.clear();
                direct.put(raw, 0, aligned);
                direct.flip();
                dsp.process(direct, dspFmt, outputChannels, outputRate);

                while (direct.hasRemaining()) {
                    synchronized (this) {
                        while (!released && myGen == generation && !playing) {
                            try {
                                wait();
                            } catch (InterruptedException ignored) {}
                        }
                        if (released || myGen != generation) return;
                    }
                    int written = track.write(direct, direct.remaining(), AudioTrack.WRITE_BLOCKING);
                    if (written < 0) {
                        if (myGen == generation && !released) reportFailure();
                        return;
                    }
                    if (written > 0) {
                        long framesAdded = written / frameBytes;
                        synchronized (this) {
                            if (myGen != generation || released) return;
                            writtenFrames += framesAdded;
                            long playedMs = basePositionMs + (writtenFrames * 1000L / outputRate);
                            if (durationMillis > 0) playedMs = Math.min(durationMillis, playedMs);
                            positionMillis = (int) Math.min(Integer.MAX_VALUE, playedMs);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException error) {
            synchronized (this) {
                if (!released && myGen == generation) {
                    // Only treat as failure if not cancelled by seek/release
                    if (writtenFrames == 0) {
                        errorMessage = error.getMessage();
                        reportFailure();
                    } else {
                        handleStreamEof(myGen);
                    }
                }
            }
        } finally {
            if (fis != null) {
                try { fis.close(); } catch (IOException ignored) {}
            }
            FFmpegKitConfig.closeFFmpegPipe(pipe);
        }
    }

    private void handleStreamEof(int myGen) {
        synchronized (this) {
            if (released || myGen != generation) return;
            if (durationMillis == 0 && writtenFrames > 0) {
                durationMillis = (int) Math.min(Integer.MAX_VALUE, basePositionMs + (writtenFrames * 1000L / outputRate));
            }
            if (looping) {
                startStreamAt(0);
                return;
            }
            playing = false;
            DspSettings.resetVu();
            updateWakeLock();
            if (durationMillis > 0) positionMillis = durationMillis;
            main.post(() -> notifyCurrent(completed, myGen));
        }
    }

    private void stopCurrentPipeLocked() {
        FFmpegSession s = activeSession;
        activeSession = null;
        if (s != null) AudioFormatInfo.cancel(s);
        FileInputStream fis = activeStream;
        activeStream = null;
        if (fis != null) {
            try { fis.close(); } catch (IOException ignored) {}
        }
        String pipe = activePipe;
        activePipe = null;
        if (pipe != null) FFmpegKitConfig.closeFFmpegPipe(pipe);
    }

    synchronized void startPrebuffer() {
        if (released || track == null || playing || activeSession != null) return;
        prebuffering = true;
        startStreamAt(0);
    }

    @Override synchronized void start() {
        if (released || track == null || playing) return;
        playing = true;
        prebuffering = false;
        track.play();
        updateWakeLock();
        if (activeSession == null) {
            long startAt = (durationMillis > 0 && positionMillis >= durationMillis) ? 0 : positionMillis;
            startStreamAt(startAt);
        } else {
            notifyAll();
        }
    }

    @Override synchronized void pause() {
        if (released || !playing) return;
        playing = false;
        if (track != null) track.pause();
        DspSettings.resetVu();
        updateWakeLock();
        notifyAll();
    }

    @Override synchronized void seekTo(long millis) {
        if (released || track == null) return;
        long clamped = Math.max(0, durationMillis > 0 ? Math.min(durationMillis, millis) : millis);
        track.pause();
        track.flush();
        DspSettings.resetVu();
        if (playing) {
            track.play();
            startStreamAt(clamped);
        } else {
            stopCurrentPipeLocked();
            generation++;
            basePositionMs = clamped;
            writtenFrames = 0;
            positionMillis = (int) Math.min(Integer.MAX_VALUE, clamped);
        }
        int seekGen = generation;
        main.post(() -> notifyCurrent(sought, seekGen));
    }

    @Override synchronized int sampleRate() { return outputRate; }
    @Override synchronized int duration() { return durationMillis; }
    @Override int position() { return positionMillis; }
    @Override synchronized boolean isPlaying() { return playing; }
    @Override synchronized void setLooping(boolean loop) { looping = loop; }
    @Override String errorMessage() { return errorMessage; }

    @Override synchronized void setWakeMode(int mode) {
        if (released || wakeLock != null) return;
        wakeLock = context.getSystemService(PowerManager.class).newWakeLock(mode, "KingPlayer:StreamPCM");
        wakeLock.setReferenceCounted(false);
        updateWakeLock();
    }

    private void updateWakeLock() {
        if (wakeLock == null) return;
        if (playing && !wakeLock.isHeld()) wakeLock.acquire();
        else if (!playing && wakeLock.isHeld()) wakeLock.release();
    }

    private void releaseTrack() {
        if (track != null) {
            try { track.stop(); } catch (IllegalStateException ignored) {}
            track.release();
            track = null;
        }
    }

    @Override synchronized void release() {
        if (released) return;
        released = true;
        playing = false;
        generation++;
        DspSettings.resetVu();
        updateWakeLock();
        stopCurrentPipeLocked();
        notifyAll();
        releaseTrack();
    }

    private void reportFailure() {
        main.post(() -> notifyCurrent(failed, -1));
    }

    private void notifyCurrent(Runnable listener, int expectedGeneration) {
        synchronized (this) {
            if (released || (expectedGeneration >= 0 && expectedGeneration != generation)) return;
        }
        if (listener != null) listener.run();
    }

    private static int toDspFormat(PcmPlayback.Encoding enc) {
        if (enc == null) return AudioDspEngine.FMT_PCM_32;
        switch (enc) {
            case PCM_16: return AudioDspEngine.FMT_PCM_16;
            case PCM_24: return AudioDspEngine.FMT_PCM_24;
            case PCM_FLOAT: return AudioDspEngine.FMT_PCM_FLOAT;
            default: return AudioDspEngine.FMT_PCM_32;
        }
    }
}
