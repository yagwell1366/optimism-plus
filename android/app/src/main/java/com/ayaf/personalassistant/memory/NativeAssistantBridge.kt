package com.ayaf.personalassistant.memory

/**
 * Low-level JNI bridge to the Rust `libassistant_core.so` runtime.
 *
 * Every native symbol catches Rust panics before returning across FFI and
 * translates domain errors into typed Java exceptions without leaking secrets.
 */
internal object NativeAssistantBridge {
    init {
        System.loadLibrary("assistant_core")
    }

    @JvmStatic external fun nativeStart(
        dataDir: String,
        potionDir: String,
        embedderJson: String,
        livingProfile: Boolean,
    ): String

    @JvmStatic external fun nativeStatus(): String

    /** `livingProfileTri`: -1 = unchanged, 0 = false, 1 = true. */
    @JvmStatic external fun nativeConfigure(embedderJson: String, livingProfileTri: Int): String

    @JvmStatic external fun nativeMaintain(
        provider: String,
        base: String,
        model: String,
        apiKey: String,
    ): String

    @JvmStatic external fun nativeRegenerateProfile(
        provider: String,
        base: String,
        model: String,
        apiKey: String,
    ): String

    @JvmStatic external fun nativePlan(claim: Boolean): String

    @JvmStatic external fun nativeRequest(method: String, path: String, body: String): String

    @JvmStatic external fun nativeStartStream(path: String, body: String): Long

    @JvmStatic external fun nativeNextStreamEvent(handle: Long): String?

    @JvmStatic external fun nativeCancelStream(handle: Long)

    @JvmStatic external fun nativeCloseStream(handle: Long)
}
