package android.media;
public class AudioRecord {
    public static final int STATE_INITIALIZED = 1;
    public AudioRecord(int src, int rate, int ch, int fmt, int buf) {}
    public static int getMinBufferSize(int rate, int ch, int fmt) { return 0; }
    public int getState() { return 0; }
    public int getAudioSessionId() { return 0; }
    public void startRecording() {}
    public int read(byte[] data, int off, int len) { return 0; }
    public void stop() {}
    public void release() {}
}