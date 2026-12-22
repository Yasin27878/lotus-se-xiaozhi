package android.bluetooth;
import java.util.UUID;
public class BluetoothGattService {
    public static final int SERVICE_TYPE_PRIMARY = 0;
    public BluetoothGattService(UUID uuid, int serviceType) {}
    public UUID getUuid() { return null; }
    public boolean addCharacteristic(BluetoothGattCharacteristic characteristic) { return false; }
}
