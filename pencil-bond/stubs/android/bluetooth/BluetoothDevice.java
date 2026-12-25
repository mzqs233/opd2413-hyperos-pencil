package android.bluetooth;
import android.content.Context;
public class BluetoothDevice {
    public static final int BOND_NONE = 10;
    public static final int BOND_BONDING = 11;
    public static final int BOND_BONDED = 12;
    public static final int TRANSPORT_LE = 2;
    public String getName() { return null; }
    public String getAddress() { return null; }
    public int getBondState() { return 0; }
    public BluetoothGatt connectGatt(Context context, boolean autoConnect, BluetoothGattCallback callback, int transport) { return null; }
}
