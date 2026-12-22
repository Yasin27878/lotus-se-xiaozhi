package info.dourok.voicebot;

public class OpusEncoder {
    private long nativeEncoderHandle;
    private final int frameBytes;

    public OpusEncoder(int sampleRate, int channels, int frameSizeMs) {
        int frameSize = (sampleRate * frameSizeMs) / 1000;
        this.frameBytes = frameSize * channels * 2;
        this.nativeEncoderHandle = nativeInitEncoder(sampleRate, channels, 2048); // OPUS_APPLICATION_VOIP
        if (this.nativeEncoderHandle == 0L) {
            throw new IllegalStateException("Failed to initialize Opus encoder");
        }
    }

    public byte[] encode(byte[] pcmData) {
        if (nativeEncoderHandle == 0L || pcmData == null || pcmData.length != frameBytes) {
            return null;
        }
        byte[] out = new byte[frameBytes];
        int n = nativeEncodeBytes(nativeEncoderHandle, pcmData, pcmData.length, out, out.length);
        if (n <= 0) return null;
        byte[] res = new byte[n];
        System.arraycopy(out, 0, res, 0, n);
        return res;
    }

    public synchronized void release() {
        if (nativeEncoderHandle != 0L) {
            nativeReleaseEncoder(nativeEncoderHandle);
            nativeEncoderHandle = 0L;
        }
    }

    private native long nativeInitEncoder(int sampleRate, int channels, int application);
    private native int nativeEncodeBytes(long encoderHandle, byte[] inputBuffer, int inputSize, byte[] outputBuffer, int maxOutputSize);
    private native void nativeReleaseEncoder(long encoderHandle);
}
