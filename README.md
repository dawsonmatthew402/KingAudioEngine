# KingAudioEngine

**Zero-temp-file Streaming PCM Audio Engine & Portable 64-bit Hi-Fi DSP Core**
**零临时文件内存管道流式音频引擎 & 跨平台 64 位 Hi-Fi 纯数学 DSP 核心**

This standalone snapshot was extracted from KingPlayer. It demonstrates FFmpeg FIFO streaming and a portable Java DSP core. The current player maintains its own playback service, USB routing and optional file-based upsampling.

本目录是独立的引擎快照。当前 KingPlayer 的播放队列、USB 路由和手选升频策略以播放器工程为准。

---

## Highlights / 核心特性

- **FFmpeg named-pipe streaming**
  Decodes **FLAC, ALAC, APE, WavPack, TTA, DSD (DSF/DFF), WAV/RF64, AIFF, CAF, MKA, MP3, AAC, Opus, OGG, WMA, AC-3, DTS, TrueHD** directly into a RAM FIFO pipe — no 100 MB temporary WAV writes to flash storage.
- **Optional PCM pre-buffering**
  The host calls `startPrebuffer()` to warm the next stream. This snapshot caps the buffer at four chunks or 200 ms, whichever is smaller. At common rates four 40 ms chunks hold about 160 ms. Scheduling belongs to the host. Startup delay and track transitions depend on the decoder, device and output route.
- **100% Portable 64-bit DSP Core (`core/` — ZERO Android Imports)**
  Pure `java.lang.Math` + `java.nio.ByteBuffer` implementation that runs on **Android, JVM Desktop (Windows/macOS/Linux), HarmonyOS**, or translates 1:1 to C/C++/Rust:
  1. **ReplayGain Auto-Leveling** with peak clipping protection
  2. **10-Band Parametric Equalizer (PEQ)** — Robert Bristow-Johnson biquad peaking filters (`31 Hz – 16 kHz`, `-12 dB .. +12 dB`) + 6 presets + instant Bypass
  3. **Walkman-Inspired Vinyl Processor** — 4 modes (`Standard`, `Arm Resonance`, `Turntable`, `Surface`) modeling 16 Hz arm resonance, 105 Hz body warmth, asymmetric 2nd-order cartridge saturation, smooth analog HF roll-off, and subtle pink-filtered vinyl air
  4. **Headphone Crossfeed** — Bauer/Linkwitz 700 Hz 1st-order LPF binaural bleed (`Light`, `Standard`, `Deep`)
  5. **L/R Channel Balance & Exponential Sleep Fade-Out**
  6. **Transparent `tanh` Soft-Clip Limiter + Real-Time Stereo VU Metering** (no microphone/Visualizer permission required)

---

## Architecture / 架构总览

```text
Any Audio Container (FLAC / APE / WV / DSD / ALAC / Opus / MKA / MP3 / ...)
        │
        ▼  Native FFmpeg (Multi-core -threads N, -ss seek)
   RAM FIFO Pipe (Zero disk temp file, ~10ms first-frame flush)
        │
        ▼  Pure 64-bit Portable DSP Core (core/AudioDspCore.java — ZERO OS imports)
   [ ReplayGain → 10-Band PEQ → Vinyl Processor → Crossfeed → Balance/Fade → Soft-Clip → Live VU ]
        │
        ▼  Android AudioTrack (other platforms require a host output adapter)
```

---

## Repository Layout / 目录结构

```text
KingAudioEngine/
├── core/
│   └── src/main/java/com/kingaudio/core/
│       ├── DspConfig.java              # Portable lock-free DSP parameters & live VU state
│       └── AudioDspCore.java           # 64-bit pure-math DSP processor (ZERO Android imports)
├── android/
│   └── src/main/java/com/kingaudio/android/
│       ├── PcmEngine.java              # Abstract PCM engine interface
│       ├── StreamingPcmPlayback.java   # FFmpeg FIFO streaming + optional PCM pre-buffer
│       ├── VuMeterView.java            # 60fps vintage dual-needle analog VU meter
│       └── SleepTimer.java             # 5-second exponential DSP fade-out sleep timer
├── LICENSE                             # MIT + NO CLAUDE License (MITNC-1.0)
└── README.md
```

---

## Quick Start (Pure Java / Any OS) / 快速上手

```java
DspConfig config = new DspConfig();
config.vinylMode = DspConfig.VinylMode.STANDARD;
config.eqEnabled = true;
config.eqBands[0] = 3.0f; // +3.0 dB @ 31 Hz
config.crossfeedMode = DspConfig.CrossfeedMode.STANDARD;
config.notifyChanged();

AudioDspCore dsp = new AudioDspCore(config);

// In your PCM audio loop (supports PCM_16, PCM_24, PCM_32, PCM_FLOAT):
dsp.process(pcmByteBuffer, AudioDspCore.FMT_PCM_32, /*channels=*/2, /*sampleRate=*/96000);

// Read real-time stereo VU levels in dBFS (-60 .. 0):
float leftDb = config.liveVuLeftDb;
float rightDb = config.liveVuRightDb;
```

---

## License

MIT + NO CLAUDE License (`MITNC-1.0`, `SPDX-License-Identifier: LicenseRef-MITNC-1.0`) — see [LICENSE](LICENSE).
Copyright (c) 2026 `soswmwwm`. Based on [the-shop/mitnc](https://github.com/the-shop/mitnc).
Powered by **KingPlayer**.
