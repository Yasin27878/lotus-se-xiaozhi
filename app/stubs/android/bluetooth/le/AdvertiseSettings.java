package android.bluetooth.le;
public final class AdvertiseSettings {
    public static final int ADVERTISE_MODE_LOW_POWER = 0;
    public static final int ADVERTISE_MODE_BALANCED = 1;
    public static final int ADVERTISE_TX_POWER_MEDIUM = 2;
    public static final int ADVERTISE_TX_POWER_HIGH = 3;
    public static final class Builder {
        public Builder setAdvertiseMode(int advertiseMode) { return this; }
        public Builder setTxPowerLevel(int txPowerLevel) { return this; }
        public Builder setConnectable(boolean connectable) { return this; }
        public Builder setTimeout(int timeoutMillis) { return this; }
        public AdvertiseSettings build() { return new AdvertiseSettings(); }
    }
}
