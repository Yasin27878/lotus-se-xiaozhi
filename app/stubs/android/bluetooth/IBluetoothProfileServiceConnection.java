package android.bluetooth;
import android.content.ComponentName;
import android.os.IBinder;
public interface IBluetoothProfileServiceConnection {
    abstract class Stub {
        public Stub() {}
        public abstract void onServiceConnected(ComponentName comp, IBinder service);
        public abstract void onServiceDisconnected(ComponentName comp);
    }
}
