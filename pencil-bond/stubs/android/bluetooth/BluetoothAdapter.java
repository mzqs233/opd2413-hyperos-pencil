package android.bluetooth;
import java.util.Set;
public class BluetoothAdapter {
    public boolean isEnabled() { return false; }
    public Set<BluetoothDevice> getBondedDevices() { return null; }
    public BluetoothDevice getRemoteDevice(String address) { return null; }
    public boolean getProfileProxy(android.content.Context context, BluetoothProfile.ServiceListener listener, int profile) { return false; }
    public void closeProfileProxy(int profile, BluetoothProfile proxy) {}
}
