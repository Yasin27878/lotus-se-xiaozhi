package android.content;
import android.content.res.Resources;
public abstract class Context {
    public static final String BLUETOOTH_SERVICE = "bluetooth";
    public static final String WIFI_SERVICE = "wifi";
    public static final String NOTIFICATION_SERVICE = "notification";
    public Resources getResources() { return null; }
    public Context getApplicationContext() { return this; }
    public Object getSystemService(String name) { return null; }
    public void startActivity(Intent intent) {}
    public ComponentName startService(Intent service) { return null; }
    public ComponentName startForegroundService(Intent service) { return null; }
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) { return null; }
    public void unregisterReceiver(BroadcastReceiver receiver) {}
}
