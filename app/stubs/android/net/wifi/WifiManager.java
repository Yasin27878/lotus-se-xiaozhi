package android.net.wifi;
import java.util.List;
public class WifiManager {
    public boolean isWifiEnabled() { return false; }
    public boolean setWifiEnabled(boolean enabled) { return false; }
    public WifiInfo getConnectionInfo() { return null; }
    public List<WifiConfiguration> getConfiguredNetworks() { return null; }
    public int addNetwork(WifiConfiguration config) { return -1; }
    public int updateNetwork(WifiConfiguration config) { return -1; }
    public boolean enableNetwork(int netId, boolean attemptConnect) { return false; }
    public boolean removeNetwork(int netId) { return false; }
    public boolean disconnect() { return false; }
    public boolean reconnect() { return false; }
    public boolean saveConfiguration() { return false; }
}
