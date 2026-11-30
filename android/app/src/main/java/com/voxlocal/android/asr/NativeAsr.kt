package com.voxlocal.android.asr

object NativeAsr {
    init {
        System.loadLibrary("voxalocal_asr")
    }

    external fun nativeLoad(asrPath: String, vadPath: String): Long
    external fun nativeFree(handle: Long)
    external fun nativeStartSession(handle: Long, langs: String, beam: Int): Long
    external fun nativePushAudio(sessionHandle: Long, pcm: FloatArray): String
    external fun nativeFinishSession(sessionHandle: Long): String
    external fun nativeFreeSession(sessionHandle: Long)
    external fun nativeStartFileTranscription(handle: Long, pcm: FloatArray, langs: String, beam: Int): Long
    external fun nativeNextFilePiece(jobHandle: Long): String
    external fun nativeFreeFileJob(jobHandle: Long)
}
