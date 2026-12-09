# Greby 🤖

A fun AI app for Android that runs its AI models **on the phone itself**: chat, camera, voice calls and live video, no accounts or servers. Only "Create image" uses the internet.

Built to run on old, cheap phones (tested target: Huawei Y6 2019, 2 GB RAM, 32-bit Android 9).

## Features

- 💬 ChatGPT-style chat with a friendly animated Greby face, dark and light mode
- 🔀 Model picker: **Greby 2.5** (fast, can see), **Greby 5** (smartest), **Greby 5 Think** (shows its reasoning)
- 📷 Take a photo in the app or pick one, and ask about it (reads text in photos too)
- 📞 Voice calls and 🎥 **Live camera**: talk to Greby while it looks through your camera
- 🎤 Offline speech recognition and dictation (no Google needed)
- 💻 Writes code with Copy buttons; HTML code has **▶ Run** to preview it inside the app (sandboxed)
- 🖼️ Create images (online, via the free [Pollinations](https://pollinations.ai) service)
- 🗂️ Chat history grouped by day, read-aloud, copy, easter eggs (`/party`, poke the face 5 times)
- Android 7+ · 32-bit and 64-bit ARM

## How it works

| Part | What |
|---|---|
| Engine | [llama.cpp](https://github.com/ggml-org/llama.cpp) (+ `mtmd` for images), compiled into the app with the NDK. One model is loaded at a time. |
| Models | [LFM2.5-VL-450M](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF) (Greby 2.5), [LFM2.5-1.2B-Instruct](https://huggingface.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF) (Greby 5), [Qwen3-0.6B](https://huggingface.co/unsloth/Qwen3-0.6B-GGUF) (Greby 5 Think) |
| Ears | [Vosk](https://alphacephei.com/vosk/) small English model, fully offline |
| Voice | Android's built-in `TextToSpeech` |
| App | Plain Java `Activity` + a `WebView` UI (`app/src/main/assets/index.html`), served from an https asset origin so the camera works |

`app/src/main/cpp/greby.cpp` is the whole bridge between Java and llama.cpp.

## Build it yourself

You need the Android SDK (platform 36, build-tools 36.1, NDK 29.0.14206865, CMake 3.31.6), JDK 17+ and Gradle 9.

1. Get llama.cpp (tested at commit `a4e4ef8`) next to this project, or point `llamaDir` at it in `~/.gradle/gradle.properties`:
   ```
   git clone https://github.com/ggml-org/llama.cpp ../llama.cpp
   ```
2. Download the model files into `app/src/main/assets/` (too big for GitHub):

   | Save as | Download |
   |---|---|
   | `greby.gguf` | [LFM2.5-VL-450M-Q4_0.gguf](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF/resolve/main/LFM2.5-VL-450M-Q4_0.gguf) |
   | `eyes.gguf` | [mmproj-LFM2.5-VL-450m-Q8_0.gguf](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF/resolve/main/mmproj-LFM2.5-VL-450m-Q8_0.gguf) |
   | `smart.gguf` | [LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf](https://huggingface.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF/resolve/main/LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf) |
   | `think.gguf` | [Qwen3-0.6B-Q4_0.gguf](https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_0.gguf) |
   | `vosk/` (folder) | unzip [vosk-model-small-en-us-0.15.zip](https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip) and rename the folder |
3. Build:
   ```
   gradle assembleRelease
   ```
   The APK lands in `app/build/outputs/apk/release/`. The first build compiles llama.cpp and takes a while.

Model licenses: Liquid AI models under the [LFM Open License v1.0](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF), Qwen3 and Vosk under Apache 2.0. They are not covered by this repo.

## Install on a phone

See [INSTALL.md](INSTALL.md).
