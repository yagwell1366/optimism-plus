# Optimism +

**An Android assistant that remembers where you left off.**

Tell Optimism + what you're working on, give it a deadline, and ask for one manageable next step. It can track dependencies, surface reminders, and help you resume after an interruption. The default instructions use short, ADHD-friendly steps. You can rewrite them.

[Build and install](docs/getting-started.md) · [Privacy](docs/operations.md) · [Architecture](docs/architecture.md) · [Contribute](CONTRIBUTING.md) · [MIT license](LICENSE)

<p align="center">
  <img src="docs/screenshots/day.png" width="30%" alt="Light chat home with Goals and Notes shortcuts">
  <img src="docs/screenshots/night.png" width="30%" alt="Dark chat home with the sun switch between Chat and Skills">
  <img src="docs/screenshots/settings.png" width="30%" alt="AI Settings with model, memory, identity, voice and workspace controls">
</p>

**Local storage, your choice of model.** Your phone stores conversations, memories, notes, goals and skills. Chat requires an OpenRouter or OpenAI-compatible endpoint. Remote providers receive your messages and relevant context, potentially including memories and attachments. A compatible server on the phone can use loopback. No companion backend or Firebase project is required.

## Try a first goal

> Help me get a demo ready by Friday. I can draft the slides today, but I need feedback before I record. Remind me at 3 pm to request it.

1. Choose a model with tool calling in **AI Settings → Model**. Leave the chat bubble toggle off so the assistant can manage goals.
2. Send the request. Open **Goals** to verify the saved steps, dependencies and times. A model's reply alone doesn't confirm a write.
3. Mark a step **Done** or choose **Remind in 15 min**. When you return, ask “What can I do while I wait?”

Android can delay background jobs. Use a dedicated alarm for time-critical reminders.

## What works without a model connection?

| Feature | On the phone | With a model or speech provider |
| --- | --- | --- |
| Goals and reminders | Edit tasks, track prerequisites and deliver saved timed reminders | Plan from conversation and suggest next steps |
| Memory | Keyword search by default, optional English Potion 4M embeddings | Optional remote embeddings, profile summaries and cleanup |
| Voice | Wake phrase, English transcription and Piper speech | Optional OpenAI-compatible or Deepgram services |
| Chat and notes | Read saved sessions and edit notes | Generate replies with selected context and supported attachments |
| Skills | Write instructions and review proposals | A tool-capable model can read relevant skills and propose changes |

**Check-ins and profile summaries are enabled by default.** They can use provider credits outside an active chat. Review **AI Settings → Memory** before configuring a paid endpoint. Daily cleanup is opt-in and can replace older entries with summaries.

## Build from source

This repository ships source. Model weights and provider credentials are separate. Start with the [setup guide](docs/getting-started.md) for prerequisites, Windows commands and troubleshooting.

With JDK 17 or 21, Android SDK 34, NDK r28c, Rust via rustup and Python 3.11 available, run from the repository root on Linux or macOS.

```sh
cd android
python3 prepare_memory.py
python3 prepare_voice.py
bash gradlew installDebug
```

Connect an authorized Android 8+ device or start an emulator first. Supported ABIs are `arm64-v8a` and `x86_64`. The first build downloads dependencies and model assets. Review [third-party terms](THIRD_PARTY.md) before building or redistributing binaries.

## Find your way around

- [Setup, voice and FAQ](docs/getting-started.md) covers providers, attachments and wake testing.
- [Architecture](docs/architecture.md) maps Kotlin, the two Rust libraries and SQLite.
- [Memory and check-ins](docs/memory-library-design.md) explains retrieval, scheduling, recovery and cleanup.
- [Skills](docs/skills.md) describes the proposal and approval flow.
- [Contributing](CONTRIBUTING.md) covers checks and isolated device tests. See the [changelog](CHANGELOG.md), [release checklist](docs/releasing.md) and [security policy](SECURITY.md).

## License

Original project code and documentation are available under the [MIT License](LICENSE). Dependencies, voices, datasets and models retain [their own terms](THIRD_PARTY.md).
