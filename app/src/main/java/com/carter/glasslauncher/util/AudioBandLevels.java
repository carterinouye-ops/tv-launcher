package com.carter.glasslauncher.util;

/** Android Visualizer's packed signed-byte FFT. Output: vocal-range, bass, and high-frequency levels. */
public final class AudioBandLevels {
    private AudioBandLevels() {}
    public static void measure(byte[] fft, int samplingRateMilliHz, float[] output) {
        double vocals = 0, bass = 0, highs = 0;
        if (samplingRateMilliHz > 0 && fft.length >= 4) {
            double binHz = samplingRateMilliHz / (1000.0 * fft.length);
            // Byte 0 is DC and byte 1 is Nyquist, not a complex frequency bin.
            for (int bin = 1; bin < fft.length / 2; bin++) {
                double hz = bin * binHz;
                if (hz > 12000) break;
                double re = fft[2 * bin], im = fft[2 * bin + 1];
                double power = re * re + im * im;
                if (hz >= 60 && hz <= 250) bass += power;
                if (hz >= 300 && hz <= 3400) vocals += power;
                if (hz >= 4000 && hz <= 12000) highs += power;
            }
        }
        // Soft compression preserves headroom rather than pinning loud tracks at 1.
        output[0] = (float) (1 - Math.exp(-Math.sqrt(vocals) / 128.0 * 2.5));
        output[1] = (float) (1 - Math.exp(-Math.sqrt(bass) / 128.0 * 3.5));
        output[2] = (float) (1 - Math.exp(-Math.sqrt(highs) / 128.0 * 2.5));
    }
}
