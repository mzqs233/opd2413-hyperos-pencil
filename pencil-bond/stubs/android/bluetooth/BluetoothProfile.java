package android.bluetooth;
public interface BluetoothProfile {
    int HID_HOST = 4;
    int STATE_CONNECTED = 2;
    interface ServiceListener {
        void onServiceConnected(int profile, BluetoothProfile proxy);
        void onServiceDisconnected(int profile);
    }
}
