package com.kingaudio.core;

import java.nio.ByteBuffer;

/**
 * Pure portable 64-bit floating-point Audio DSP engine (ZERO OS / Android imports).
 *
 * Processing chain:
 *   1. ReplayGain auto-leveling with peak protection
 *   2. 10-band Parametric Equalizer (RBJ biquad peaking filters)
 *   3. Walkman-inspired Vinyl Processor (Arm Resonance, Turntable Warmth, Surface Air)
 *   4. Bauer/Linkwitz Headphone Crossfeed (700 Hz LPF binaural bleed)
 *   5. L/R Channel Balance + Exponential Fade-Out
 *   6. Transparent Soft-Clip Limiter + Real-Time Stereo VU Metering
 */
public final class AudioDspCore {
    public static final int FMT_PCM_16 = 16;
    public static final int FMT_PCM_24 = 24;
    public static final int FMT_PCM_32 = 32;
    public static final int FMT_PCM_FLOAT = 33;

    private final DspConfig config;
    private int configuredRate;
    private int configuredVersion = -1;

    private final Biquad[] eqL = new Biquad[DspConfig.BAND_COUNT];
    private final Biquad[] eqR = new Biquad[DspConfig.BAND_COUNT];

    private final Biquad vinylArmL = new Biquad();
    private final Biquad vinylArmR = new Biquad();
    private final Biquad vinylBodyL = new Biquad();
    private final Biquad vinylBodyR = new Biquad();
    private final Biquad vinylAirL = new Biquad();
    private final Biquad vinylAirR = new Biquad();

    private double cfLpL, cfLpR;
    private double cfAlpha;

    private int rngState = 0x5A17C3E9;
    private double pinkB0, pinkB1, pinkB2;

    private boolean eqActive;
    private DspConfig.VinylMode vinylMode = DspConfig.VinylMode.OFF;
    private float cfAmount;
    private double gainL = 1.0, gainR = 1.0;
    private double replayGainLin = 1.0;

    public AudioDspCore(DspConfig config) {
        this.config = config;
        for (int i = 0; i < DspConfig.BAND_COUNT; i++) {
            eqL[i] = new Biquad();
            eqR[i] = new Biquad();
        }
    }

    public void resetState() {
        for (int i = 0; i < DspConfig.BAND_COUNT; i++) {
            eqL[i].reset();
            eqR[i].reset();
        }
        vinylArmL.reset();
        vinylArmR.reset();
        vinylBodyL.reset();
        vinylBodyR.reset();
        vinylAirL.reset();
        vinylAirR.reset();
        cfLpL = cfLpR = 0.0;
        pinkB0 = pinkB1 = pinkB2 = 0.0;
    }

    private void syncConfig(int sampleRate) {
        int ver = config.version.get();
        if (ver == configuredVersion && sampleRate == configuredRate) return;
        configuredVersion = ver;
        configuredRate = sampleRate;

        if (config.replayGainEnabled) {
            double lin = Math.pow(10.0, config.trackGainDb / 20.0);
            if (config.trackPeak > 0f && lin * config.trackPeak > 0.98) {
                lin = 0.98 / config.trackPeak;
            }
            replayGainLin = lin;
        } else {
            replayGainLin = 1.0;
        }

        eqActive = config.eqEnabled;
        if (eqActive) {
            for (int i = 0; i < DspConfig.BAND_COUNT; i++) {
                double f = DspConfig.BAND_FREQS[i];
                double db = config.eqBands[i];
                if (f >= sampleRate * 0.46) db = 0.0;
                eqL[i].setPeaking(sampleRate, f, 1.41, db);
                eqR[i].setPeaking(sampleRate, f, 1.41, db);
            }
        }

        vinylMode = config.vinylMode;
        if (vinylMode != DspConfig.VinylMode.OFF) {
            double armGain, bodyGain, airCutHz;
            switch (vinylMode) {
                case ARM_RESONANCE: armGain = 2.6; bodyGain = 1.8; airCutHz = 18500.0; break;
                case TURNTABLE:     armGain = 1.4; bodyGain = 2.2; airCutHz = 16800.0; break;
                case SURFACE:       armGain = 1.2; bodyGain = 1.4; airCutHz = 17500.0; break;
                default:            armGain = 1.6; bodyGain = 1.5; airCutHz = 18000.0; break;
            }
            vinylArmL.setPeaking(sampleRate, 16.0, 1.8, armGain);
            vinylArmR.setPeaking(sampleRate, 16.0, 1.8, armGain);
            vinylBodyL.setPeaking(sampleRate, 105.0, 0.95, bodyGain);
            vinylBodyR.setPeaking(sampleRate, 105.0, 0.95, bodyGain);
            double safeAir = Math.min(airCutHz, sampleRate * 0.44);
            vinylAirL.setLowPass(sampleRate, safeAir, 0.707);
            vinylAirR.setLowPass(sampleRate, safeAir, 0.707);
        }

        DspConfig.CrossfeedMode cf = config.crossfeedMode;
        cfAmount = cf.amount;
        if (cfAmount > 0f) {
            double dt = 1.0 / sampleRate;
            double rc = 1.0 / (2.0 * Math.PI * cf.cutoffHz);
            cfAlpha = dt / (rc + dt);
        }

        double bal = config.balance;
        gainL = bal > 0 ? Math.max(0.0, 1.0 - bal) : 1.0;
        gainR = bal < 0 ? Math.max(0.0, 1.0 + bal) : 1.0;
    }

    public void process(ByteBuffer buffer, int format, int channels, int sampleRate) {
        if (buffer == null || sampleRate <= 0 || channels <= 0) return;
        syncConfig(sampleRate);

        int start = buffer.position();
        int end = buffer.limit();
        int sampleBytes = format == FMT_PCM_16 ? 2 : format == FMT_PCM_24 ? 3 : 4;
        int frameBytes = sampleBytes * channels;
        if (end - start < frameBytes) return;

        double fade = config.fadeGain;
        boolean needProcess = eqActive
                || vinylMode != DspConfig.VinylMode.OFF
                || cfAmount > 0f
                || replayGainLin != 1.0
                || gainL != 1.0 || gainR != 1.0
                || fade < 0.999;

        double sumSqL = 0.0, sumSqR = 0.0;
        int frameCount = 0;

        for (int pos = start; pos + frameBytes <= end; pos += frameBytes) {
            double l = readSample(buffer, pos, format);
            double r = channels >= 2 ? readSample(buffer, pos + sampleBytes, format) : l;

            if (needProcess) {
                if (replayGainLin != 1.0) { l *= replayGainLin; r *= replayGainLin; }
                if (eqActive) {
                    for (int b = 0; b < DspConfig.BAND_COUNT; b++) {
                        l = eqL[b].process(l);
                        r = eqR[b].process(r);
                    }
                }
                if (vinylMode != DspConfig.VinylMode.OFF) {
                    l = vinylArmL.process(l);
                    r = vinylArmR.process(r);
                    l = vinylBodyL.process(l);
                    r = vinylBodyR.process(r);
                    double sat = vinylMode == DspConfig.VinylMode.TURNTABLE ? 0.075 : 0.042;
                    l = l + sat * (l * l) - (sat * 0.35) * (l * l * l);
                    r = r + sat * (r * r) - (sat * 0.35) * (r * r * r);
                    l = vinylAirL.process(l);
                    r = vinylAirR.process(r);
                    if (vinylMode == DspConfig.VinylMode.SURFACE || vinylMode == DspConfig.VinylMode.STANDARD) {
                        double floor = vinylMode == DspConfig.VinylMode.SURFACE ? 0.0011 : 0.00032;
                        double surface = nextVinylSurface() * floor;
                        l += surface;
                        r += surface * 0.92;
                    }
                }
                if (cfAmount > 0f && channels >= 2) {
                    cfLpL += cfAlpha * (l - cfLpL);
                    cfLpR += cfAlpha * (r - cfLpR);
                    double dry = 1.0 - cfAmount * 0.35;
                    double outL = l * dry + cfLpR * cfAmount;
                    double outR = r * dry + cfLpL * cfAmount;
                    l = outL; r = outR;
                }
                l *= gainL * fade;
                r *= gainR * fade;
                l = softClip(l);
                r = softClip(r);
                writeSample(buffer, pos, format, l);
                if (channels >= 2) writeSample(buffer, pos + sampleBytes, format, r);
            }

            sumSqL += l * l;
            sumSqR += r * r;
            frameCount++;
        }

        if (frameCount > 0) {
            double rmsL = Math.sqrt(sumSqL / frameCount);
            double rmsR = Math.sqrt(sumSqR / frameCount);
            config.liveVuLeftDb = Math.max(-60f, Math.min(0f, rmsL > 1e-6 ? (float) (20.0 * Math.log10(rmsL)) : -60f));
            config.liveVuRightDb = Math.max(-60f, Math.min(0f, rmsR > 1e-6 ? (float) (20.0 * Math.log10(rmsR)) : -60f));
        }
    }

    private double nextVinylSurface() {
        int x = rngState;
        x ^= (x << 13); x ^= (x >>> 17); x ^= (x << 5);
        rngState = x;
        double white = (x & 0x7fffffff) / 1073741824.0 - 1.0;
        pinkB0 = 0.99765 * pinkB0 + white * 0.0990460;
        pinkB1 = 0.96300 * pinkB1 + white * 0.2965164;
        pinkB2 = 0.57000 * pinkB2 + white * 1.0526913;
        double pink = (pinkB0 + pinkB1 + pinkB2 + white * 0.1848) * 0.16;
        if ((x & 0xFFFF) == 7) pink += (white > 0 ? 1.8 : -1.8);
        return pink;
    }

    private static double softClip(double x) {
        if (x > 0.92) return 0.92 + 0.075 * Math.tanh((x - 0.92) / 0.075);
        if (x < -0.92) return -0.92 + 0.075 * Math.tanh((x + 0.92) / 0.075);
        return x;
    }

    private static double readSample(ByteBuffer buf, int pos, int format) {
        switch (format) {
            case FMT_PCM_16: {
                int lo = buf.get(pos) & 0xFF;
                int hi = buf.get(pos + 1);
                return ((hi << 8) | lo) / 32768.0;
            }
            case FMT_PCM_24: {
                int b0 = buf.get(pos) & 0xFF;
                int b1 = buf.get(pos + 1) & 0xFF;
                int b2 = buf.get(pos + 2);
                return ((b2 << 16) | (b1 << 8) | b0) / 8388608.0;
            }
            case FMT_PCM_FLOAT: {
                int bits = (buf.get(pos) & 0xFF)
                        | ((buf.get(pos + 1) & 0xFF) << 8)
                        | ((buf.get(pos + 2) & 0xFF) << 16)
                        | ((buf.get(pos + 3) & 0xFF) << 24);
                return Float.intBitsToFloat(bits);
            }
            default: {
                int v = (buf.get(pos) & 0xFF)
                        | ((buf.get(pos + 1) & 0xFF) << 8)
                        | ((buf.get(pos + 2) & 0xFF) << 16)
                        | ((buf.get(pos + 3) & 0xFF) << 24);
                return v / 2147483648.0;
            }
        }
    }

    private static void writeSample(ByteBuffer buf, int pos, int format, double v) {
        if (v > 0.999999) v = 0.999999;
        else if (v < -0.999999) v = -0.999999;
        switch (format) {
            case FMT_PCM_16: {
                int s = (int) Math.round(v * 32767.0);
                buf.put(pos, (byte) (s & 0xFF));
                buf.put(pos + 1, (byte) ((s >> 8) & 0xFF));
                break;
            }
            case FMT_PCM_24: {
                int s = (int) Math.round(v * 8388607.0);
                buf.put(pos, (byte) (s & 0xFF));
                buf.put(pos + 1, (byte) ((s >> 8) & 0xFF));
                buf.put(pos + 2, (byte) ((s >> 16) & 0xFF));
                break;
            }
            case FMT_PCM_FLOAT: {
                int bits = Float.floatToRawIntBits((float) v);
                buf.put(pos, (byte) (bits & 0xFF));
                buf.put(pos + 1, (byte) ((bits >> 8) & 0xFF));
                buf.put(pos + 2, (byte) ((bits >> 16) & 0xFF));
                buf.put(pos + 3, (byte) ((bits >> 24) & 0xFF));
                break;
            }
            default: {
                int s = (int) Math.round(v * 2147483647.0);
                buf.put(pos, (byte) (s & 0xFF));
                buf.put(pos + 1, (byte) ((s >> 8) & 0xFF));
                buf.put(pos + 2, (byte) ((s >> 16) & 0xFF));
                buf.put(pos + 3, (byte) ((s >> 24) & 0xFF));
                break;
            }
        }
    }

    private static final class Biquad {
        private double b0 = 1.0, b1, b2, a1, a2;
        private double z1, z2;

        void reset() { z1 = z2 = 0.0; }

        void setPeaking(int sampleRate, double freq, double q, double gainDb) {
            if (Math.abs(gainDb) < 0.01 || freq <= 0 || freq >= sampleRate * 0.49) {
                b0 = 1.0; b1 = b2 = a1 = a2 = 0.0;
                return;
            }
            double a = Math.pow(10.0, gainDb / 40.0);
            double w0 = 2.0 * Math.PI * freq / sampleRate;
            double cosW = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha / a;
            b0 = (1.0 + alpha * a) / a0;
            b1 = (-2.0 * cosW) / a0;
            b2 = (1.0 - alpha * a) / a0;
            a1 = (-2.0 * cosW) / a0;
            a2 = (1.0 - alpha / a) / a0;
        }

        void setLowPass(int sampleRate, double freq, double q) {
            if (freq <= 0 || freq >= sampleRate * 0.49) {
                b0 = 1.0; b1 = b2 = a1 = a2 = 0.0;
                return;
            }
            double w0 = 2.0 * Math.PI * freq / sampleRate;
            double cosW = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha;
            b0 = ((1.0 - cosW) * 0.5) / a0;
            b1 = (1.0 - cosW) / a0;
            b2 = b0;
            a1 = (-2.0 * cosW) / a0;
            a2 = (1.0 - alpha) / a0;
        }

        double process(double in) {
            double out = b0 * in + z1;
            z1 = b1 * in - a1 * out + z2;
            z2 = b2 * in - a2 * out;
            return out;
        }
    }
}
