package com.stereoplayer.app;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Sleep timer with smooth 5-second DSP fade-out before pausing playback.
 */
final class SleepTimer {
    enum Option {
        OFF("关闭", 0),
        MIN_15("15 分钟", 15 * 60_000L),
        MIN_30("30 分钟", 30 * 60_000L),
        MIN_60("60 分钟", 60 * 60_000L),
        END_OF_TRACK("播完当前曲目", -1L);

        final String label;
        final long durationMs;

        Option(String label, long durationMs) {
            this.label = label;
            this.durationMs = durationMs;
        }
    }

    private static final long FADE_MS = 5_000L;
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static Option active = Option.OFF;
    private static long deadlineMs;
    private static Runnable onExpire;

    private static final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (active == Option.OFF || active == Option.END_OF_TRACK) {
                DspSettings.sleepFadeGain = 1f;
                return;
            }
            long remaining = deadlineMs - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                DspSettings.sleepFadeGain = 1f;
                active = Option.OFF;
                deadlineMs = 0;
                Runnable action = onExpire;
                if (action != null) action.run();
                return;
            }
            if (remaining <= FADE_MS) {
                float frac = Math.max(0f, Math.min(1f, remaining / (float) FADE_MS));
                DspSettings.sleepFadeGain = frac * frac; // smooth exponential fade
                handler.postDelayed(this, 80);
            } else {
                DspSettings.sleepFadeGain = 1f;
                handler.postDelayed(this, Math.min(1000L, remaining - FADE_MS));
            }
        }
    };

    static void start(Option option, Runnable expireCallback) {
        handler.removeCallbacks(ticker);
        DspSettings.sleepFadeGain = 1f;
        active = option == null ? Option.OFF : option;
        onExpire = expireCallback;
        if (active.durationMs > 0) {
            deadlineMs = SystemClock.elapsedRealtime() + active.durationMs;
            handler.post(ticker);
        } else {
            deadlineMs = 0;
        }
    }

    static Option activeOption() {
        return active;
    }

    static boolean stopAfterCurrentTrack() {
        return active == Option.END_OF_TRACK;
    }

    static void consumeEndOfTrack() {
        if (active == Option.END_OF_TRACK) {
            active = Option.OFF;
            deadlineMs = 0;
            DspSettings.sleepFadeGain = 1f;
        }
    }

    static String statusLabel() {
        if (active == Option.OFF) return "关闭";
        if (active == Option.END_OF_TRACK) return "播完当前曲目";
        long rem = Math.max(0, deadlineMs - SystemClock.elapsedRealtime());
        int mins = (int) ((rem + 59_999L) / 60_000L);
        return "剩余约 " + Math.max(1, mins) + " 分钟";
    }
}
