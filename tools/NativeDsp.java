package com.example.acousticranger;

/** Host-side synthetic test for the exact JNI C++ DSP implementation. */
public final class NativeDsp {
    static { System.loadLibrary("acoustic_dsp"); }

    public native long nativeCreate(int sampleRate, int centerHz, int levelPercent,
                                    int thresholdPercent, float maxRangeM);
    public native short[] nativeMakePulse(long handle);
    public native float[] nativeProcess(long handle, short[] input);
    public native float[] nativeGetPeaks(long handle);
    public native void nativeDestroy(long handle);

    public static void main(String[] args) {
        NativeDsp dsp = new NativeDsp();
        long handle = dsp.nativeCreate(48_000, 14_000, 45, 20, 8.0f);
        try {
            short[] pulse = dsp.nativeMakePulse(handle);
            short[] input = new short[9_600];
            add(input, pulse, 1_000, 1.0f);
            add(input, pulse, 1_144, 0.55f); // 3 ms after the reference return.
            add(input, pulse, 2_440, 0.40f); // 30 ms after the reference return.

            float[] profile = dsp.nativeProcess(handle, input);
            float[] peaks = dsp.nativeGetPeaks(handle);
            if (profile.length < 3 || peaks.length < 5 || (int) peaks[0] != 2) {
                throw new AssertionError("Expected two echo peaks in one profile.");
            }
            float firstMs = peaks[1] * 1_000.0f / 48_000.0f;
            float secondMs = peaks[3] * 1_000.0f / 48_000.0f;
            if (Math.abs(firstMs - 3.0f) > 0.15f || Math.abs(secondMs - 30.0f) > 0.15f) {
                throw new AssertionError("Wrong echo delays: " + firstMs + " ms, " + secondMs + " ms");
            }
            System.out.printf(java.util.Locale.US,
                "PASS: one profile contains echoes at %.2f ms and %.2f ms (%d plotted samples).%n",
                firstMs, secondMs, (int) profile[1]);
        } finally {
            dsp.nativeDestroy(handle);
        }
    }

    private static void add(short[] destination, short[] source, int offset, float gain) {
        for (int i = 0; i < source.length && offset + i < destination.length; i++) {
            int value = destination[offset + i] + Math.round(source[i] * gain);
            destination[offset + i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
        }
    }
}
