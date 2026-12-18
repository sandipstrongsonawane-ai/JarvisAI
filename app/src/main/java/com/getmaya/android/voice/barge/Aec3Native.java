package com.getmaya.android.voice.barge;

/**
 * JNI bindings for libmaya_aec3.so — the WebRTC AEC3 echo canceller wrapper
 * packaged in the Maya app (WebRTC BSD-3-Clause, wrapper MIT).
 *
 * The exported symbols in the library are:
 *   Java_com_getmaya_android_voice_barge_Aec3Native_nativeCreate
 *   Java_com_getmaya_android_voice_barge_Aec3Native_nativeSetStreamDelayMs
 *   Java_com_getmaya_android_voice_barge_Aec3Native_nativeProcessRender
 *   Java_com_getmaya_android_voice_barge_Aec3Native_nativeProcessCapture
 *   Java_com_getmaya_android_voice_barge_Aec3Native_nativeMetrics
 *   Java_com_getmaya_android_voice_barge_Aec3Native_nativeDestroy
 *
 * Frames are 10 ms mono PCM16: 160 samples at 16 kHz.
 */
public final class Aec3Native {
    private Aec3Native() {}

    public static native long nativeCreate(int sampleRate);

    public static native int nativeSetStreamDelayMs(long handle, int ms);

    public static native int nativeProcessRender(long handle, short[] pcm);

    public static native int nativeProcessCapture(long handle, short[] pcm, short[] out);

    public static native int nativeMetrics(long handle, float[] out);

    public static native void nativeDestroy(long handle);
}
