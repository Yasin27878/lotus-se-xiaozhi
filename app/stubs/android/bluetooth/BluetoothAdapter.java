package android.bluetooth;
import android.bluetooth.le.BluetoothLeAdvertiser;
public final class BluetoothAdapter {
    public static final String ACTION_STATE_CHANGED = "android.bluetooth.adapter.action.STATE_CHANGED";
    public static final String EXTRA_STATE = "android.bluetooth.adapter.extra.STATE";
    public static final int STATE_OFF = 10;
    public static final int STATE_ON = 12;
    public boolean isEnabled() { return false; }
    public boolean isMultipleAdvertisementSupported() { return false; }
    public String getName() { return ""; }
    public BluetoothLeAdvertiser getBluetoothLeAdvertiser() { return null; }
}
