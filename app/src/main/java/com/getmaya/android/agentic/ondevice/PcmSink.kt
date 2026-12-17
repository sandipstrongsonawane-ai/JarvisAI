package com.getmaya.android.agentic.ondevice

/**
 * Streaming PCM callback for [PocketTtsNative.nativeSpeak].
 *
 * NOTE: This interface intentionally lives in the `com.getmaya.android.agentic.ondevice`
 * namespace because the extracted native library `libpockettts_jni.so` binds JNI symbols
 * by exact class name (Java_com_getmaya_android_agentic_ondevice_*). Do NOT move/rename.
 *
 * PCM format delivered to [onPcm]: 24 kHz, mono, 16-bit little-endian.
 * Return true to continue synthesis, false to abort (barge-in / cut).
 */
interface PcmSink {
    fun onPcm(buffer: ByteArray, length: Int): Boolean
}
