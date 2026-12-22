package android.bluetooth;
import android.os.Parcelable;
public final class BluetoothDevice implements Parcelable {
    public String getAddress() { return ""; }
    public String getName() { return ""; }
    public boolean setPairingConfirmation(boolean confirm) { return false; }
}
