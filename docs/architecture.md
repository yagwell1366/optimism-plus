# How the assistant works

[Home](../README.md) · [Data handling](operations.md) · [Memory and scheduling](memory-library-design.md)

A single Android application hosts two Rust libraries. Kotlin owns the Android lifecycle, permissions and UI. It also supplies device context, delivers notifications and bridges speech events. The native assistant runs inside the app process. There is no separate HTTP service to deploy.

```mermaid
flowchart TB
    subgraph Phone["Android device"]
        UI["Compose · Chat, goals, notes, skills"]
        Voice["Voice overlay and wake service"]
        Audio["Rust audio · PCM, pauses, phrases"]
        Speech["Sherpa-ONNX · Zipformer and Piper"]
        Job["Android JobScheduler"]
        Bridge["Kotlin orchestration and JNI"]
        Core["Rust assistant · tools and retrieval"]
        DB[("Private SQLite stores")]
        Embed["Keyword search or Potion 4M"]
        UI <--> Bridge
        Voice <--> Bridge
        Voice <--> Audio
        Voice <--> Speech
        Job --> Bridge
        Bridge <--> Core
        Core <--> DB
        Core <--> Embed
    end
    Core <-->|"Chat and optional embeddings"| Provider["Configured model endpoint"]
    Voice -.->|"Optional audio or reply text"| Remote["Speech provider"]
```

The endpoint can be a remote API or a compatible model server you run on the phone. An offline embedder affects retrieval. Chat still sends selected context to the configured endpoint.

## Follow a request

1. [ChatScreen](../android/app/src/main/java/com/ayaf/personalassistant/ui/chat/ChatScreen.kt) collects a message and checks attachment availability. [AgentLoop](../android/app/src/main/java/com/ayaf/personalassistant/agent/AgentLoop.kt) adds device context and coordinates replies.
2. [DeviceAssistant](../android/app/src/main/java/com/ayaf/personalassistant/memory/DeviceAssistant.kt) calls the [JNI bridge](../android/assistant-core/src/jni_bridge.rs). The [router](../android/assistant-core/src/router.rs) maps method and path strings to local operations. These are in-process calls.
3. The [Rust agent](../android/assistant-core/src/agent/) assembles context and tools. The [provider client](../android/assistant-core/src/llm/) handles catalog capabilities and streaming requests. [Storage](../android/assistant-core/src/storage/) and [memory](../android/assistant-core/src/memory/) persist changes.
4. [CheckInJob](../android/app/src/main/java/com/ayaf/personalassistant/memory/CheckInJob.kt) asks the [scheduler](../android/assistant-core/src/storage/scheduler.rs) for eligible work. Saved timed reminders use local text. Flexible reviews can use a model. A task revision protects against stale notification actions.

## Image attachments

Android checks the model's input types and decodes [bounded previews](../android/app/src/main/java/com/ayaf/personalassistant/ui/chat/ImagePreview.kt) one at a time off the UI thread. Only the list of random image IDs crosses JNI for photos. After checking model capabilities and size limits, [the Rust encoder](../android/assistant-core/src/agent/image.rs) builds one image part per file in selection order. It adds a text part only when the user supplies a caption or document. The images stay available for tool calls during that turn.

## Follow a voice turn

[Android audio](../android/app/src/main/java/com/ayaf/personalassistant/voice/audio/) captures audio and manages playback. [Rust audio](../android/native-audio/src/) converts samples, detects speech boundaries and segments streaming replies. Sherpa-ONNX handles local recognition and Piper synthesis. The [overlay](../android/app/src/main/java/com/ayaf/personalassistant/voice/VoiceAssistantOverlayService.kt) shares conversation and goal state with the app.

## Build boundaries

The [core](../android/app/native-core.gradle) and [audio](../android/app/native-audio.gradle) Gradle tasks call Cargo with locked dependencies for ARM64 and x86-64. Generated libraries, SDK paths and downloaded assets stay out of Git. The [core tests](../android/assistant-core/src/lib.rs), [goal tests](../android/assistant-core/src/tests/goals.rs), [audio bridge smoke test](../android/native-audio/tests/AudioSmoke.java) and [device probe](../android/app/src/androidTest/java/com/ayaf/personalassistant/MemoryProbe.kt) exercise different parts of this boundary.
