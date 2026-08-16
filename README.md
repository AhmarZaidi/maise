<div align="center" id="top">
  <img alt="logo" height="200px" src="https://raw.githubusercontent.com/Mobile-Artificial-Intelligence/maid/main/assets/graphics/logo.svg">
  <h1>Maise - Mobile Artificial Intelligence Speech Engine</h1>
  <p><b>High-Performance, Privacy-First, 100% On-Device Neural Speech Engine for Android</b></p>
</div>

---

## Overview

**Maise** is an open-source Android speech engine that provides studio-quality, on-device text-to-speech (TTS) synthesis and high-accuracy automatic speech recognition (ASR). 

- **System-Wide Text-to-Speech**: Implemented as a native Android `TextToSpeechService`, integrating seamlessly with any app that uses the standard Android `TextToSpeech` API without external dependencies or cloud calls.
- **System-Wide Speech Recognition**: Implemented as an Android `RecognitionService` and Voice Input Keyboard (`InputMethodService`), compatible with Google Assistant voice search, messaging apps, and any app using the Android `SpeechRecognizer` API.
- **Audio Library & Background Exporter**: Synthesize and export long-form voice notes in the background with incremental disk writing, lossless audio metadata embedding, and resume-ready playback.

---

## Key Features

### 🎙️ Text-to-Speech (TTS)
- **Streaming Pipeline**: Concurrent producer-consumer synthesis engine that begins audio playback immediately while remaining sentences synthesize in the background.
- **Karaoke Text Highlighting**: Real-time sentence-by-sentence tracking with synchronized smooth auto-scrolling.
- **Hardware-Optimized Kokoro Engine**: Multi-worker thread pool optimized for modern mobile processors (e.g., Qualcomm Snapdragon 8 Gen 2 / Tensor / Dimensity).
- **Interactive Android 15 Waveform Scrubber**: Responsive audio waveform seekbar with live amplitude visualization and smooth scrubbing.
- **Circular Media Player Controls**: Modern music-player controls with large circular Play/Pause, ±5s skip buttons, and fine speed stepping (0.50x – 2.00x).
- **System Media Notification**: Notification shade and lock-screen playback controls with interactive seekbar and transport actions.

### 📚 Audio Library & Voice Note Exporter
- **Non-Blocking Background Export**: Export long documents (20–30+ minutes) in the background with a persistent progress notification.
- **Incremental Chunk Streaming**: Audio data is safely flushed to disk chunk-by-chunk with dynamic header updates, preventing RAM exhaustion and ensuring audio remains playable even if interrupted.
- **Lossless WAV Metadata Embedding**: Voice notes embed JSON metadata (title, text transcript, sentence timing markers, voice profile) inside a dedicated RIFF `maIs` subchunk. Unrecognized by standard audio players (VLC, ExoPlayer) but fully recoverable by Maise upon import.
- **Audio Importer**: Import external audio files directly into your library with automatic duration and metadata parsing.
- **Smart Playback Resume**: Remembers your exact playback position across app restarts and resumes with a gentle **-5s lead-in**.
- **Loop Toggle & Note Management**: One-tap loop playback toggle, inline title renaming, and export to device Downloads folder.

### 👂 Speech Recognition (ASR)
- **Whisper On-Device Transcription**: Powered by `distil-small.en` running locally on ONNX Runtime.
- **System-Wide Voice Typing Keyboard**: Voice input IME compatible with all Android input fields and keyboards.
- **Real-Time Spectrogram Generation**: Computes 80-band log-mel spectrograms directly from microphone PCM streams.

### 🎨 Design & Accessibility
- **Modern Adaptive Theme**: Curated Light and Dark palettes with instant theme switching via Material pill chips.
- **Top Quick Settings**: Dedicated settings overlay for rapid audio engine tuning, speed increments, and system accessibility shortcuts.

---

## How It Works

All machine learning inference runs completely offline on your device using [ONNX Runtime](https://github.com/microsoft/onnxruntime).

```mermaid
flowchart TD
    subgraph TTS ["Text-to-Speech Engine"]
        A[Raw Input Text] --> B[Text Normalization]
        B --> C[Open Phonemizer]
        C --> D[Kokoro Neural Model]
        D --> E[24 kHz 16-bit Mono PCM]
        E --> F[AudioTrack Streaming / WAV Chunk Writer]
    end

    subgraph ASR ["Speech Recognition Engine"]
        G[Microphone 16 kHz Audio] --> H[Log-Mel Spectrogram Generator]
        H --> I[Distil-Whisper Transformer]
        I --> J[Greedy Token Decoder]
        J --> K[Transcribed Text]
    end
```

### Text-to-Speech Pipeline
1. **Text Normalization** — Raw input text is normalized (numbers, abbreviations, currency, dates, and punctuation).
2. **Phonemization** — [Open Phonemizer](https://github.com/NeuralVox/OpenPhonemizer) converts normalized text into IPA phoneme sequences.
3. **Neural Synthesis** — Phonemes and voice style embeddings are processed by [Kokoro](https://github.com/hexgrad/kokoro) to synthesize raw 24 kHz 16-bit PCM audio.
4. **Streaming Playback / Background Export** — Chunks are routed to either a low-latency `AudioTrack` playback loop or the `VoiceNoteExportService` multi-worker pipeline.

### Speech Recognition Pipeline
1. **Audio Capture** — Captures 16 kHz mono 16-bit PCM audio from the device microphone.
2. **Feature Extraction** — Converts PCM frames into an 80-channel log-mel spectrogram on-device.
3. **Inference & Decoding** — Feeds spectrogram frames through [distil-whisper/distil-small.en](https://github.com/huggingface/distil-whisper) using greedy autoregressive decoding.

---

## Voices

Maise ships with built-in Kokoro voice models across multiple languages and accents:

| Language | Voices |
|---|---|
| **English (US)** | `alloy`, `aoede`, `bella`, `heart`, `jessica`, `kore`, `nicole`, `nova`, `river`, `sarah`, `sky`, `adam`, `echo`, `eric`, `fenrir`, `liam`, `michael`, `onyx`, `puck`, `santa` |
| **English (UK)** | `alice`, `emma`, `isabella`, `lily`, `daniel`, `fable`, `george`, `lewis` |
| **German** | `dora`, `alex`, `santa` |
| **French** | `siwis` |
| **Greek** | `alpha-f`, `beta-f`, `omega-m`, `psi-m` |
| **Italian** | `sara`, `nicola` |
| **Japanese** | `alpha-f`, `gongitsune`, `nezumi`, `tebukuro`, `kumo` |
| **Portuguese (BR)** | `dora`, `alex`, `santa` |
| **Chinese (Simplified)** | `xiaobei`, `xiaoni`, `xiaoxiao`, `xiaoyi`, `yunjian`, `yunxi`, `yunxia`, `yunyang` |

> Default Voice: `en-US-heart-kokoro`

---

## Setup & Configuration

### 1. System Default Text-to-Speech Engine
To enable Maise across third-party e-readers, navigation apps, and accessibility tools:
1. Open **Android Settings** &rarr; **Accessibility** &rarr; **Text-to-Speech output** (or search for *"TTS"*).
2. Select **Maise** as the **Preferred engine**.

### 2. System Default Speech Recognizer
To use Maise for system voice search:
1. Open **Android Settings** &rarr; **Apps** &rarr; **Default Apps** &rarr; **Assist & voice input**.
2. Select **Maise** as the **Voice input engine**.

### 3. Voice Input Keyboard (IME)
To dictate text using Maise in any app:
1. Open **Android Settings** &rarr; **System** &rarr; **Languages & Input** &rarr; **On-screen keyboard**.
2. Enable **Maise Voice Input**.
3. Grant the `RECORD_AUDIO` permission when prompted.

---

## Building from Source

### Prerequisites
- Android Studio Hedgehog (2023.1.1) or newer
- Android SDK 34+
- Java JDK 17+

### Clone & Build

```bash
# Clone the repository
git clone https://github.com/Mobile-Artificial-Intelligence/maise.git
cd maise

# Build Release APK
./gradlew :app:assembleRelease

# Build Debug APK
./gradlew :app:assembleDebug
```

Output APK locations:
- **Release**: `app/build/outputs/apk/release/app-release.apk`
- **Debug**: `app/build/outputs/apk/debug/app-debug.apk`

---

## Acknowledgments & Open Source Credits

Maise is built upon several open-source technologies:
- [Kokoro TTS](https://github.com/hexgrad/kokoro) — High-quality multi-lingual neural text-to-speech.
- [Open Phonemizer](https://github.com/NeuralVox/OpenPhonemizer) — Fast and accurate text-to-phoneme conversion.
- [Distil-Whisper](https://github.com/huggingface/distil-whisper) — Compact, fast speech recognition transformer model.
- [ONNX Runtime](https://github.com/microsoft/onnxruntime) — High-performance cross-platform ML engine.

---

<div align="center">
  <sub>Built with ❤️ by the Mobile Artificial Intelligence team</sub>
</div>