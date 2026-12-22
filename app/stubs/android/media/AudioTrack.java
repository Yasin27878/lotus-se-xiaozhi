package android.media;
public class AudioTrack {
    public static final int MODE_STATIC = 0;
    public static final int MODE_STREAM = 1;
    public static int getMinBufferSize(int rate, int ch, int fmt) { return 0; }
    public void play() {}
    public void pause() {}
    public void flush() {}
    public void stop() {}
    public void release() {}
    public int write(byte[] data, int off, int len) { return 0; }
    public int write(short[] data, int off, int len) { return 0; }
    public static class Builder {
        public Builder setAudioAttributes(AudioAttributes a) { return this; }
        public Builder setAudioFormat(AudioFormat f) { return this; }
        public Builder setBufferSizeInBytes(int b) { return this; }
        public Builder setTransferMode(int m) { return this; }
        public AudioTrack build() { return new AudioTrack(); }
    }
}