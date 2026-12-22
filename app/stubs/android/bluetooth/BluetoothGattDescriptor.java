package android.bluetooth;
import java.util.UUID;
public class BluetoothGattDescriptor {
    public static final int PERMISSION_READ = 1;
    public static final int PERMISSION_WRITE = 16;
    public static final byte[] ENABLE_NOTIFICATION_VALUE = {0x01, 0x00};
    public static final byte[] DISABLE_NOTIFICATION_VALUE = {0x00, 0x00};
    public BluetoothGattDescriptor(UUID uuid, int permissions) {}
    public UUID getUuid() { return null; }
    public BluetoothGattCharacteristic getCharacteristic() { return null; }
    public boolean setValue(byte[] value) { return false; }
}
