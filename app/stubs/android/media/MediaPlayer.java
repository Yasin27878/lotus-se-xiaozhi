package android.media;
import java.io.FileDescriptor;
import java.io.IOException;
public class MediaPlayer {
    public MediaPlayer() {}
    public void setAudioAttributes(AudioAttributes attributes) {}
    public void setDataSource(FileDescriptor fd) throws IOException {}
    public void prepare() throws IOException {}
    public void start() {}
    public void pause() {}
    public void stop() {}
    public void release() {}
    public int getDuration() { return 0; }
    public int getCurrentPosition() { return 0; }
    public boolean isPlaying() { return false; }
    public void setOnCompletionListener(OnCompletionListener listener) {}
    public void setOnErrorListener(OnErrorListener listener) {}
    public interface OnCompletionListener { void onCompletion(MediaPlayer mp); }
    public interface OnErrorListener { boolean onError(MediaPlayer mp, int what, int extra); }
}
