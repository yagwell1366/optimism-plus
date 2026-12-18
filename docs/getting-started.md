# Build and use Optimism +

[Home](../README.md) · [Data handling](operations.md) · [Troubleshooting](#troubleshooting)

## 1. Prepare your computer

Start in the folder containing `README.md`. No API key is needed for builds or tests.

1. Install Android Studio and a JDK. Set `JAVA_HOME` to JDK 17 or 21 and check `java -version`.
2. Open **SDK Manager**. Install Android SDK Platform 34, Build-Tools 34.0.0, Platform-Tools and the side-by-side NDK **28.2.13676358**. Enable **Show Package Details** in SDK Tools to select the exact revision. Accept the SDK licenses.
3. Set `ANDROID_HOME` to the SDK directory. Add its `platform-tools` directory to `PATH` for `adb`. For a standalone NDK set `ANDROID_NDK_HOME` to its root. Gradle can also read `sdk.dir` from the ignored `android/local.properties`.
4. Install [rustup](https://rustup.rs/) with the host prerequisites it suggests. On Windows the default MSVC toolchain needs Visual Studio C++ build tools. Check `cargo --version` inside `android/assistant-core`. Both crates pin Rust 1.90.0 and the Android targets.
5. Install Python 3.11. The two asset scripts use its standard library at build time.

## 2. Prepare assets and build

Read the [asset terms](../THIRD_PARTY.md) first. The first build needs network access. Downloads are checked against SHA-256 digests in the preparation scripts. Repeat preparation when model files change.

**Windows PowerShell**

```powershell
Set-Location android
python prepare_memory.py
python prepare_voice.py
.\gradlew.bat assembleDebug
```

**Linux or macOS**

```sh
cd android
python3 prepare_memory.py
python3 prepare_voice.py
bash gradlew assembleDebug
```

The output is `android/app/build/outputs/apk/debug/app-debug.apk` from the repository root. To work in Android Studio, open the **android** directory after preparing assets and let Gradle sync.

## 3. Install on a device

Use Android 8.0 (API 26) or newer with a 64-bit ARM or x86 processor. Start an emulator or enable USB debugging on a test phone and approve the computer. With one authorized device listed by `adb devices`, run from **android/**.

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **Optimism +**. Updates need the same signing key. If Android reports a signature mismatch, use an [isolated build](../CONTRIBUTING.md#isolated-device-checks) or the original signing key. Uninstalling deletes the local workspace.

## 4. Connect a model

Tap **Set up your model** on the empty chat, or open the gear → **Model**.

| Provider | Steps |
| --- | --- |
| OpenRouter | Enter your key, choose **Browse all models**, select a chat model and save. The catalog filters for text input and output. |
| OpenAI compatible | Enter a key and browse or enter a model ID. For another provider select **Use a custom endpoint** and enter its API base, for example `https://example.org/v1`. |
| Server on this phone | Choose **OpenAI compatible** and enter the server base, for example `http://127.0.0.1:8080/v1`. A key is optional on loopback. You supply and run the model server. |

The phone's `localhost` points to the phone. Remote hosts require HTTPS. Use only endpoints you trust. Review [what leaves the phone](operations.md), especially automatic check-ins and summaries.

Choose a model with streaming and tool support for goals, skills and memory actions. The chat bubble toggle limits tools to memory, notes and time. Leave it off to work with goals and skills. Try a short message, then create a test goal and verify it under **Goals**. The sun or moon between **Chat** and **Skills** changes the theme.

## 5. Choose optional features

- **Memory** starts with keyword retrieval. Choose **On device (Potion 4M)** for local English semantic search, or configure a separate embedding provider. Turning off proactive check-ins also stops scheduled reminders.
- **Voice** starts with local input. The built-in Zipformer works while the optional Canary or Parakeet models are absent. Piper uses the US English Lessac voice. Canary downloads about 198 MiB and Parakeet about 631 MiB. The app recommends at least 6 GB of RAM for Parakeet.
- **Wake phrase** lets you edit “Hey computer” and test it on the device. Test where you plan to use it. The microphone needs permission and floating controls need overlay access.
- **Assistant identity** changes how the assistant responds. **Skills** holds reusable instructions you can enable, edit or reject.

### Optional speech APIs

In **AI Settings → Voice**, configure input and spoken replies independently. Enter the provider base URL where available, key and model, then save. For transcription, an optional language code such as `en` is passed to the provider.

| Choice | Example base | Route or model |
| --- | --- | --- |
| OpenAI-compatible transcription | `https://api.openai.com/v1` | `/audio/transcriptions`, browse or enter the ID |
| Deepgram-compatible transcription | `https://api.deepgram.com/v1` | `/listen`, enter an ID such as `nova-3` |
| OpenAI-compatible speech | `https://api.openai.com/v1` | `/audio/speech`, configure model and voice |
| Deepgram speech | Deepgram service | Uses the spoken-reply key |

A failed request can fall back to local speech. The remote provider may already have received the recording or reply.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| Gradle cannot find Sherpa, Potion or a model | Run both preparation scripts from **android/**. For a voice checksum error, remove only the cache file named in the error and rerun. Never bypass a checksum. |
| Gradle cannot find Cargo or clang | Check `cargo --version` inside each crate and the NDK revision. Stop Gradle via the wrapper's `--stop` option after changing the environment and restart Android Studio. |
| No models appear | Verify the API base, key and catalog access. OpenAI-compatible providers allow a manual model ID. OpenRouter lists language models only. |
| An attachment is refused | The model must advertise input support. Text and Markdown must be UTF-8, up to 128 KiB. For vision models, use **+** to select up to eight images or add more to the same message. Captions are optional. JPEG, PNG, WebP and GIF files are limited to 8 MiB each and 32 MiB combined, with at most 128 megapixels and 32,768 pixels per side. Providers may set lower limits. Unknown capabilities block attachments. |
| A reminder arrives late | Check **Memory → Proactive check-ins**, notification access, the goal's status and Android battery restrictions. Explicit times bypass quiet hours but Android may delay delivery. |
| Wake detection misses a phrase | Check microphone access, try a distinct English phrase and test again. Recognition depends on noise and pronunciation. |

## FAQ

**Can I use it offline?** You can work with saved notes, goals and conversations, use local speech and search, and receive saved timed reminders. New model-generated answers require a reachable provider, which can be a compatible server on the phone.

**Is there a subscription?** The source includes no paid plan or model credits. Providers set their prices. Background reviews, profile generation and remote embeddings can generate charges.

**Can I move my data to another phone?** Automatic Android backup is disabled. Plan for the workspace to stay on one device. Clearing storage or uninstalling removes it.
