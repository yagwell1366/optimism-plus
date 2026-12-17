# Keep JNI entry points called by Rust native libraries.
-keep class com.ayaf.personalassistant.memory.NativeAssistantBridge {
    native <methods>;
}
-keep class com.ayaf.personalassistant.voice.audio.NativeAudioBridge {
    native <methods>;
}
