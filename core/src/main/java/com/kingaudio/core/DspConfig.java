package com.kingaudio.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * OS-independent lock-free configuration and real-time telemetry state for {@link AudioDspCore}.
 * Zero Android or platform-specific imports.
 */
public final class DspConfig {
    public static final int BAND_COUNT = 10;
    public static final float[] BAND_FREQS = {31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f};

    public enum VinylMode {
        OFF,
        STANDARD,
        ARM_RESONANCE,
        TURNTABLE,
        SURFACE
    }

    public enum CrossfeedMode {
        OFF(0f, 700f),
        LIGHT(0.15f, 750f),
        STANDARD(0.28f, 700f),
        DEEP(0.40f, 620f);

        public final float amount;
        public final float cutoffHz;

        CrossfeedMode(float amount, float cutoffHz) {
            this.amount = amount;
            this.cutoffHz = cutoffHz;
        }
    }

    public final AtomicInteger version = new AtomicInteger(1);

    public volatile VinylMode vinylMode = VinylMode.OFF;
    public volatile boolean eqEnabled = false;
    public final float[] eqBands = new float[BAND_COUNT];
    public volatile CrossfeedMode crossfeedMode = CrossfeedMode.OFF;
    public volatile float balance = 0f; // -1.0 (L) .. +1.0 (R)
    public volatile boolean replayGainEnabled = false;
    public volatile float trackGainDb = 0f;
    public volatile float trackPeak = 1f;
    public volatile float fadeGain = 1f;

    // Real-time stereo VU metering in dBFS (-60 .. 0)
    public volatile float liveVuLeftDb = -60f;
    public volatile float liveVuRightDb = -60f;

    public void notifyChanged() {
        version.incrementAndGet();
    }

    public void resetVu() {
        liveVuLeftDb = -60f;
        liveVuRightDb = -60f;
    }
}
