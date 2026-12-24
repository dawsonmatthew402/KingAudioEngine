package com.stereoplayer.app;

import android.media.AudioAttributes;

abstract class PcmEngine {
    AudioAttributes attributes;
    Runnable prepared, completed, sought, failed;

    abstract void prepareAsync();
    abstract void start();
    abstract void pause();
    abstract void seekTo(long millis);
    abstract int sampleRate();
    abstract int duration();
    abstract int position();
    abstract boolean isPlaying();
    abstract void setLooping(boolean looping);
    abstract void setWakeMode(int mode);
    abstract String errorMessage();
    abstract void release();
}
