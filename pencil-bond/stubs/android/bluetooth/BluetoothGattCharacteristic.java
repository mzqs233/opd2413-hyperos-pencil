package android.bluetooth;
import java.util.List;
import java.util.UUID;
public class BluetoothGattCharacteristic {
    public static final int PROPERTY_WRITE = 8;
    public static final int PROPERTY_NOTIFY = 16;
    public static final int PROPERTY_INDICATE = 32;
    public static final int WRITE_TYPE_NO_RESPONSE = 1;
    public static final int WRITE_TYPE_DEFAULT = 2;
    public UUID getUuid() { return null; }
    public int getProperties() { return 0; }
    public BluetoothGattDescriptor getDescriptor(UUID uuid) { return null; }
    public List<BluetoothGattDescriptor> getDescriptors() { return null; }
    public byte[] getValue() { return null; }
}
