package android.bluetooth.le;
import android.os.ParcelUuid;
public final class AdvertiseData {
    public static final class Builder {
        public Builder setIncludeDeviceName(boolean includeDeviceName) { return this; }
        public Builder setIncludeTxPowerLevel(boolean includeTxPowerLevel) { return this; }
        public Builder addServiceUuid(ParcelUuid serviceUuid) { return this; }
        public AdvertiseData build() { return new AdvertiseData(); }
    }
}
