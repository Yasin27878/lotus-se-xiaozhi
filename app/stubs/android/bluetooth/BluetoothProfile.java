package android.bluetooth;
import java.util.List;
public interface BluetoothProfile {
    int STATE_DISCONNECTED = 0;
    int STATE_CONNECTED = 2;
    int A2DP_SINK = 11;
    List<BluetoothDevice> getConnectedDevices();
    interface ServiceListener {
        void onServiceConnected(int profile, BluetoothProfile proxy);
        void onServiceDisconnected(int profile);
    }
}
