# Greby 🤖

A fun, fully offline AI chat app for Android. Greby runs a small AI model **on the phone itself**: no internet, no accounts, no servers. The app doesn't even have the internet permission.

Built to run on old, cheap phones (tested target: Huawei Y6 2019, 2 GB RAM, 32-bit Android 9).

## Features

- 💬 Chat with an animated Greby face that blinks, thinks and talks
- 📷 Show Greby a picture and ask about it (vision model, offline)
- 📞 Voice call mode: talk to Greby and it talks back
- 🗂️ Chat history: saved chats you can reopen or delete
- 🎨 4 themes, easter eggs (`/party`, poke the face 5 times), long-press a reply to hear it
- Android 7+ · 32-bit and 64-bit ARM

## How it works

| Part | What |
|---|---|
| Engine | [llama.cpp](https://github.com/ggml-org/llama.cpp) (+ `mtmd` for images), compiled into the app with the NDK |
| Model | [LFM2.5-VL-450M](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF) by Liquid AI, Q4_0 + vision projector |
| App | Plain Java `Activity` + a `WebView` UI (`app/src/main/assets/index.html`) |
| Voice | Android's built-in `SpeechRecognizer` and `TextToSpeech` |

`app/src/main/cpp/greby.cpp` is the whole bridge between Java and llama.cpp.

## Build it yourself

You need the Android SDK (platform 36, build-tools 36.1, NDK 29.0.14206865, CMake 3.31.6), JDK 17+ and Gradle 9.

1. Get llama.cpp (tested at commit `a4e4ef8`) next to this project, or point `llamaDir` at it in `~/.gradle/gradle.properties`:
   ```
   git clone https://github.com/ggml-org/llama.cpp ../llama.cpp
   ```
2. Download the model files into `app/src/main/assets/`:
   - [`LFM2.5-VL-450M-Q4_0.gguf`](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF/resolve/main/LFM2.5-VL-450M-Q4_0.gguf) → save as `greby.gguf`
   - [`mmproj-LFM2.5-VL-450m-Q8_0.gguf`](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF/resolve/main/mmproj-LFM2.5-VL-450m-Q8_0.gguf) → save as `eyes.gguf`
3. Build:
   ```
   gradle assembleRelease
   ```
   The APK lands in `app/build/outputs/apk/release/`. The first build compiles llama.cpp and takes a while.

The model files are under Liquid AI's [LFM Open License v1.0](https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF), not this repo's.

## Install on a phone

See [INSTALL.md](INSTALL.md).
