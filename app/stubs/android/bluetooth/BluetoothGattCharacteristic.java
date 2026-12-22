package android.bluetooth;
import java.util.UUID;
public class BluetoothGattCharacteristic {
    public static final int PROPERTY_READ = 2;
    public static final int PROPERTY_WRITE_NO_RESPONSE = 4;
    public static final int PROPERTY_WRITE = 8;
    public static final int PROPERTY_NOTIFY = 16;
    public static final int PERMISSION_READ = 1;
    public static final int PERMISSION_WRITE = 16;
    public BluetoothGattCharacteristic(UUID uuid, int properties, int permissions) {}
    public UUID getUuid() { return null; }
    public boolean addDescriptor(BluetoothGattDescriptor descriptor) { return false; }
    public boolean setValue(byte[] value) { return false; }
    public byte[] getValue() { return null; }
}
