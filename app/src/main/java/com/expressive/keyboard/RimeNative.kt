package com.expressive.keyboard

/**
 * JNI-обёртка над librime (`libmaterialboard_rime.so`, librime + lua/octagram/predict, только arm64-v8a).
 * Все вызовы — строго из одного потока «rime-engine» (см. [RimeEngine]): librime не терпит параллельного доступа.
 * Строки из Rime приходят через NewString (UTF-16), поэтому эмодзи-кандидаты rime-ice не роняют ART.
 */
internal object RimeNative {
    @Volatile var loaded: Boolean = false
        private set

    init {
        loaded = runCatching {
            System.loadLibrary("materialboard_rime")
            true
        }.getOrDefault(false)
    }

    @JvmStatic external fun nativeSetup(sharedDataDir: String, userDataDir: String, appName: String, appVersion: String): Boolean
    @JvmStatic external fun nativeDeploy(fullCheck: Boolean): Boolean
    @JvmStatic external fun nativeSyncUserData(): Boolean
    @JvmStatic external fun nativeFinalize()
    @JvmStatic external fun nativeCreateSession(): Long
    @JvmStatic external fun nativeDestroySession(sessionId: Long)
    @JvmStatic external fun nativeFindSession(sessionId: Long): Boolean
    @JvmStatic external fun nativeProcessKey(sessionId: Long, keycode: Int, mask: Int): Boolean
    @JvmStatic external fun nativeClearComposition(sessionId: Long)
    @JvmStatic external fun nativeCommitComposition(sessionId: Long): Boolean
    @JvmStatic external fun nativeGetCommitText(sessionId: Long): String?
    @JvmStatic external fun nativeGetContextJson(sessionId: Long, maxCandidates: Int): String?
    @JvmStatic external fun nativeSelectCandidate(sessionId: Long, index: Int): Boolean
    @JvmStatic external fun nativeDeleteCandidate(sessionId: Long, index: Int): Boolean
    @JvmStatic external fun nativeGetSchemaList(): Array<String>
    @JvmStatic external fun nativeGetCurrentSchema(sessionId: Long): String?
    @JvmStatic external fun nativeSelectSchema(sessionId: Long, schemaId: String): Boolean
    @JvmStatic external fun nativeSetOption(sessionId: Long, option: String, value: Boolean)
    @JvmStatic external fun nativeGetOption(sessionId: Long, option: String): Boolean
    @JvmStatic external fun nativeGetVersion(): String
}
