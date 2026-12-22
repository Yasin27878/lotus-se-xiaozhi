package android.bluetooth;
public final class BluetoothGattServer {
    public boolean addService(BluetoothGattService service) { return false; }
    public boolean sendResponse(BluetoothDevice device, int requestId, int status, int offset, byte[] value) { return false; }
    public boolean notifyCharacteristicChanged(BluetoothDevice device, BluetoothGattCharacteristic characteristic, boolean confirm) { return false; }
    public void cancelConnection(BluetoothDevice device) {}
    public void close() {}
}
