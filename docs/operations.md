# Privacy, permissions and costs

[Home](../README.md) · [Setup](getting-started.md) · [Report a security concern](../SECURITY.md)

## Before connecting an account

Your chosen model receives the context required to answer a message. That can include saved facts and device information even when retrieval runs locally. Review **AI Settings → Memory** before connecting a paid provider. **Proactive check-ins** and **Living user profile** start enabled. Switch them off and save if you want to avoid those automatic requests. Scheduled reminders also stop when check-ins are disabled.

| Feature | Data that can leave the phone | Control |
| --- | --- | --- |
| Model browsing and chat | Provider requests, messages, conversation summaries, relevant facts, active goals, notes, skills, identity, attachments and device context | **Model** selects the endpoint and key. Check the destination before saving. |
| Context | Local time, time zone, battery and charging state. With usage access, a recent foreground app name or package may appear. | [DeviceContext](../android/app/src/main/java/com/ayaf/personalassistant/agent/DeviceContext.kt) builds this context. Revoke usage access in Android settings to withhold app activity. |
| Background reviews | Relevant context and goal details for model-generated follow-ups. Explicit timed reminders can run locally. | **Memory → Proactive check-ins** and its custom model controls |
| Summaries | Selected facts for the profile, older messages for conversation compaction and eligible entries for optional cleanup | **Memory → Living user profile** and **Daily memory cleanup**. Long conversations can still be compacted by the chat model. |
| Embeddings | Remote embedders receive search queries and memory text, including existing facts when re-indexing | Use keyword mode or local Potion 4M to keep embedding work offline. |
| Speech | Optional cloud transcription sends recorded WAV audio. Cloud speech synthesis sends reply text. Wake detection and phrase tests run locally. | **Voice** configures each direction separately. A fallback cannot undo an upload. |
| Extra local speech models | The phone contacts Hugging Face to download the chosen model when requested. | The built-in recognizer needs no extra download. |

There is no project-operated account service. Providers control their own pricing, retention and logging. Deleting the phone's copy cannot remove provider records. Avoid sending sensitive material to a provider you haven't evaluated.

## What is stored

- The [SQLite workspace](memory-library-design.md) lives in app-private `noBackupFilesDir/assistant/`. Chat and voice share sessions. Memories, summaries, notes and goals have separate lifecycles. Deleting a conversation may leave facts saved from it.
- Android prepares a small preview locally. Sending an image shares the original file, including any embedded metadata, with the chosen provider. The app removes its private temporary copy when you remove the image or the request finishes. If the process stops unexpectedly, it clears the copy the next time the assistant starts. The chat database stores text only. For a message with photos and no caption, the saved transcript shows an attachment label after the previews expire.
- API keys and preferences use app-private Android `SharedPreferences`. Masking the settings field protects against casual viewing. The app does not add a separate encryption layer for keys or databases. Treat debug builds, raw logs and device backups as sensitive.
- Android automatic backup is disabled. Clearing storage or uninstalling erases the local workspace. Revoke exposed keys with the provider.
- The [network policy](../android/app/src/main/res/xml/network_security_config.xml) allows cleartext HTTP only on `localhost` and `127.0.0.1`. Provider bases should contain no credentials, query parameters or fragments. If you leave the custom check-in or embedding key blank, the app can send the corresponding saved provider key to your chosen endpoint. Set a dedicated key for a different host.
- Cloud transcription uses multipart WAV and Bearer authentication for OpenAI-compatible APIs, or a WAV body and Token authentication for Deepgram-compatible APIs. A matching saved chat or speech key may be reused. A custom transcription endpoint does not redirect synthesized speech.

## Android permissions

| Access | Purpose and trade-off |
| --- | --- |
| Network and network state | Model calls, optional speech services and model downloads |
| Notifications and vibration | Reminders, task actions and foreground-service indicators. Consider hiding notification content on the lock screen. |
| Microphone | Voice messages and optional wake listening. Enabled wake listening keeps a microphone service running. |
| Display over other apps | Floating voice controls can appear over other apps. |
| Usage access | Optional app context described above. Text chat works without it. |
| Boot, foreground services and battery settings | Restore enabled services and run background work. Battery exemptions can increase power use. Android still controls timing. |

Review the [manifest](../android/app/src/main/AndroidManifest.xml) for the full list. Android permission names and background restrictions vary by device. For a text-only setup, leave wake listening off and skip microphone, overlay and usage access.

For build-time downloads, see [third-party components](../THIRD_PARTY.md).
