package android.bluetooth;
import java.util.List;
import java.util.UUID;
public class BluetoothGatt {
    public static final int GATT_SUCCESS = 0;
    public boolean discoverServices() { return false; }
    public List<BluetoothGattService> getServices() { return null; }
    public BluetoothGattService getService(UUID uuid) { return null; }
    public boolean readCharacteristic(BluetoothGattCharacteristic c) { return false; }
    public boolean setCharacteristicNotification(BluetoothGattCharacteristic c, boolean enable) { return false; }
    public int writeDescriptor(BluetoothGattDescriptor d, byte[] value) { return -1; }
    public int writeCharacteristic(BluetoothGattCharacteristic c, byte[] value, int writeType) { return -1; }
    public void close() {}
}
