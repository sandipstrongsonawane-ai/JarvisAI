package com.getmaya.android.agentic.ondevice

import java.nio.ByteBuffer

/**
 * JNI bindings for the extracted `libpockettts_jni.so` — the PocketTTS ("hunter")
 * on-device voice engine. Signatures mirror the original
 * `com.getmaya.android.agentic.ondevice.PocketTtsNative` exactly: JNI binds by class +
 * method name, so package/class/method names must not change.
 *
 * Usage sequence (see PocketTtsEngine):
 *   load() -> nativeNew(threads) -> nativeGraphFromFile x4 -> nativeTokenizerFromFile
 *   -> nativeVoiceFromFile -> nativeConfigure -> nativeReady -> nativeSetVoice
 *   -> nativePrime -> nativeSpeak(text, PcmSink) -> nativeClose
 */
object PocketTtsNative {
    // Graph slots for nativeGraphFromFile
    const val GRAPH_TEXT = 0
    const val GRAPH_MAIN = 1
    const val GRAPH_FLOW = 2
    const val GRAPH_DECODER = 3

    // nativeSpeak result codes
    const val CUT = 0     // interrupted via nativeCut
    const val SPOKEN = 1  // completed fully
    const val E_TEXT = -7 // text/input error

    private @Volatile var tried = false
    private @Volatile var failure: String? = null

    /** Loads libonnxruntime then libpockettts_jni. Returns null on success, else the error. */
    @JvmStatic
    fun load(): String? {
        if (tried) return failure
        tried = true
        try {
            System.loadLibrary("onnxruntime")
            System.loadLibrary("pockettts_jni")
            failure = null
        } catch (e: SecurityException) {
            failure = "library: " + e.javaClass.simpleName
        } catch (e: UnsatisfiedLinkError) {
            failure = "library: " + (e.message ?: "")
        }
        return failure
    }

    @JvmStatic external fun nativeNew(threads: Int): Long
    @JvmStatic external fun nativeClose(id: Long)
    @JvmStatic external fun nativeGraphFromFile(id: Long, graph: Int, path: String): Int
    @JvmStatic external fun nativeGraphFromStage(id: Long, graph: Int): Int
    @JvmStatic external fun nativeTokenizerFromFile(id: Long, path: String): Int
    @JvmStatic external fun nativeTokenizerFromStage(id: Long): Int
    @JvmStatic external fun nativeVoiceFromFile(id: Long, name: String, path: String): Int
    @JvmStatic external fun nativeVoiceFromStage(id: Long, name: String): Int
    @JvmStatic external fun nativeConfigure(
        id: Long,
        temperature: Float,
        eosThreshold: Float,
        eosExtraFrames: Int,
        firstChunkFrames: Int,
        maxChunkFrames: Int,
        maxTokensPerChunk: Int,
        padShortInputs: Boolean,
        appendTerminalPunctuation: Boolean,
        voiceStateCache: Int
    ): Int

    @JvmStatic external fun nativeReady(id: Long): Int
    @JvmStatic external fun nativeSetVoice(id: Long, name: String): Int
    @JvmStatic external fun nativePrime(id: Long): Int
    @JvmStatic external fun nativeSpeak(id: Long, utf8: ByteArray, sink: PcmSink): Int
    @JvmStatic external fun nativeCut(id: Long)
    @JvmStatic external fun nativeLastError(id: Long): String?
    @JvmStatic external fun nativeInfo(id: Long): String?
    @JvmStatic external fun nativeStage(id: Long, size: Long): ByteBuffer?
    @JvmStatic external fun nativeUnstage(id: Long)
    @JvmStatic external fun nativePurge(): Int
    @JvmStatic external fun nativeRssKb(peak: Boolean): Long
    @JvmStatic external fun nativeLiveEngines(): Int
}
