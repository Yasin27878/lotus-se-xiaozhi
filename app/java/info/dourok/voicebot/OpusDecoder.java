package info.dourok.voicebot;

public class OpusDecoder {
    private long nativeDecoderHandle;
    private final int maxPcmSize;

    public OpusDecoder(int sampleRate, int channels, int frameSizeMs) {
        int frameSize = (sampleRate * frameSizeMs) / 1000;
        this.maxPcmSize = frameSize * channels * 2;
        this.nativeDecoderHandle = nativeInitDecoder(sampleRate, channels);
        if (this.nativeDecoderHandle == 0L) {
            throw new IllegalStateException("Failed to initialize Opus decoder");
        }
    }

    public byte[] decode(byte[] opusData) {
        if (nativeDecoderHandle == 0L || opusData == null || opusData.length == 0) {
            return null;
        }
        byte[] out = new byte[maxPcmSize];
        int n = nativeDecodeBytes(nativeDecoderHandle, opusData, opusData.length, out, out.length);
        if (n <= 0) return null;
        if (n == out.length) return out;
        byte[] res = new byte[n];
        System.arraycopy(out, 0, res, 0, n);
        return res;
    }

    public synchronized void release() {
        if (nativeDecoderHandle != 0L) {
            nativeReleaseDecoder(nativeDecoderHandle);
            nativeDecoderHandle = 0L;
        }
    }

    private native long nativeInitDecoder(int sampleRate, int channels);
    private native int nativeDecodeBytes(long decoderHandle, byte[] inputBuffer, int inputSize, byte[] outputBuffer, int maxOutputSize);
    private native void nativeReleaseDecoder(long decoderHandle);
}
