package android.media;
public class AudioManager {
    public static final int STREAM_MUSIC = 3;
    public int getStreamVolume(int streamType) { return 5; }
    public int getStreamMaxVolume(int streamType) { return 10; }
    public void setStreamVolume(int streamType, int index, int flags) {}
}
