package com.example.acousticranger

/** Native C++ pulse generation and matched-filter processing. */
object NativeDsp {
    init {
        System.loadLibrary("acoustic_dsp")
    }

    external fun nativeCreate(
        sampleRate: Int,
        centerHz: Int,
        levelPercent: Int,
        thresholdPercent: Int,
        maxRangeM: Float
    ): Long

    external fun nativeConfigure(handle: Long, centerHz: Int, levelPercent: Int, thresholdPercent: Int)
    external fun nativeMakePulse(handle: Long): ShortArray
    external fun nativeProcess(handle: Long, input: ShortArray): FloatArray
    external fun nativeGetPeaks(handle: Long): FloatArray
    external fun nativeDestroy(handle: Long)
}
