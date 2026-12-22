package android.content;
import android.os.Parcelable;
public class Intent {
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;
    public static final String ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED";
    public Intent(String action) {}
    public Intent(Context packageContext, Class<?> cls) {}
    public Intent addFlags(int flags) { return this; }
    public String getAction() { return null; }
    public int getIntExtra(String name, int defaultValue) { return defaultValue; }
    public <T extends Parcelable> T getParcelableExtra(String name) { return null; }
}
