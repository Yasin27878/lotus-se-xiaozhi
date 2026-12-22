package com.lotus.home;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * BleConfigService — Ultra-lightweight BLE GATT Provisioning & Remote Control Service.
 *
 * Service UUID: 4c4f5455-5300-4000-8000-00805f9b34fb ("LOTUS")
 * RX (Write):   4c4f5455-5301-4000-8000-00805f9b34fb (newline-delimited UTF-8 JSON requests)
 * TX (Notify):  4c4f5455-5302-4000-8000-00805f9b34fb (newline-delimited UTF-8 JSON responses)
 *
 * Zero CPU wakelocks: BLE advertising is offloaded to the BT controller so Linux Deep Sleep is unaffected.
 */
public class BleConfigService extends Service {
    private static final String TAG = "LotusBle";
    private static final String CTL_SOCK = "lotus_xz_ctl";
    private static final String NOTIF_CHANNEL = "lotus_ble_cfg";
    private static final int NOTIF_ID = 1001;

    public static final UUID SERVICE_UUID = UUID.fromString("4c4f5455-5300-4000-8000-00805f9b34fb");
    public static final UUID RX_UUID      = UUID.fromString("4c4f5455-5301-4000-8000-00805f9b34fb");
    public static final UUID TX_UUID      = UUID.fromString("4c4f5455-5302-4000-8000-00805f9b34fb");
    public static final UUID CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private BluetoothManager btManager;
    private BluetoothAdapter btAdapter;
    private BluetoothGattServer gattServer;
    private BluetoothGattCharacteristic txChar;
    private BluetoothGattCharacteristic blufiTxChar;
    private BluetoothLeAdvertiser advertiser;
    private volatile boolean advertising = false;
    private volatile boolean advFallbackSingleUuid = false;
    // 0=IDLE, 1=ADDING_LOTUS, 2=ADDING_BLUFI, 3=READY (prevents concurrent addService() race on Android 8.1!)
    private volatile int gattInitStage = 0;
    private EspBlufiHandler blufiHandler;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, ByteArrayOutputStream> rxBuffers = new ConcurrentHashMap<>();
    private final Map<String, Integer> deviceMtus = new ConcurrentHashMap<>();
    private final Map<String, Boolean> notifyEnabled = new ConcurrentHashMap<>();
    private final Object txLock = new Object();
    private volatile CountDownLatch pendingNotifyLatch = null;
    private volatile boolean receiverRegistered = false;

    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF);
                Log.i(TAG, "BT state changed -> " + st);
                if (st == BluetoothAdapter.STATE_ON) {
                    mainHandler.postDelayed(BleConfigService.this::startBleStack, 600L);
                } else if (st == BluetoothAdapter.STATE_OFF) {
                    stopBleStack();
                }
            }
        }
    };

    private final AdvertiseCallback advCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            advertising = true;
            Log.i(TAG, "BLE advertising started OK (UUID=" + SERVICE_UUID + ")");
        }

        @Override
        public void onStartFailure(int errorCode) {
            advertising = false;
            Log.w(TAG, "BLE advertising start failed, errorCode=" + errorCode);
            if (errorCode == 1 && !advFallbackSingleUuid) {
                advFallbackSingleUuid = true;
                mainHandler.postDelayed(BleConfigService.this::ensureAdvertising, 300L);
            }
        }
    };

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            UUID u = (service != null) ? service.getUuid() : null;
            Log.i(TAG, "onServiceAdded status=" + status + " uuid=" + u + " stage=" + gattInitStage);
            if (SERVICE_UUID.equals(u) && gattInitStage == 1) {
                gattInitStage = 2;
                mainHandler.post(BleConfigService.this::addBlufiGattService);
            } else if (EspBlufiHandler.SERVICE_UUID.equals(u) && gattInitStage == 2) {
                gattInitStage = 3;
                mainHandler.post(BleConfigService.this::ensureAdvertising);
            }
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            String addr = (device != null) ? device.getAddress() : "unknown";
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT connected: " + addr);
                rxBuffers.put(addr, new ByteArrayOutputStream());
                deviceMtus.put(addr, 23);
                if (blufiHandler != null) blufiHandler.onConnected(device);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "GATT disconnected: " + addr);
                rxBuffers.remove(addr);
                deviceMtus.remove(addr);
                notifyEnabled.remove(addr + ":" + TX_UUID);
                notifyEnabled.remove(addr + ":" + EspBlufiHandler.NOTIFY_UUID);
                if (blufiHandler != null) blufiHandler.onDisconnected(device);
                // Re-advertise so another phone/session can discover the speaker
                mainHandler.postDelayed(BleConfigService.this::ensureAdvertising, 400L);
            }
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            if (device != null) {
                deviceMtus.put(device.getAddress(), mtu);
                Log.i(TAG, "GATT MTU changed for " + device.getAddress() + " -> " + mtu);
            }
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset, BluetoothGattDescriptor descriptor) {
            if (gattServer == null) return;
            if (CCCD_UUID.equals(descriptor.getUuid())) {
                String key = cccdKey(device, descriptor);
                boolean en = Boolean.TRUE.equals(notifyEnabled.get(key));
                byte[] val = en ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, val);
            } else {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null);
            }
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId, BluetoothGattDescriptor descriptor,
                                             boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (gattServer == null) return;
            if (CCCD_UUID.equals(descriptor.getUuid())) {
                boolean en = value != null && value.length >= 2 && value[0] == 1;
                String key = cccdKey(device, descriptor);
                notifyEnabled.put(key, en);
                Log.i(TAG, "CCCD notify for " + key + " -> " + en);
                if (responseNeeded) {
                    gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value);
                }
            } else if (responseNeeded) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null);
            }
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset, BluetoothGattCharacteristic characteristic) {
            if (gattServer == null) return;
            byte[] val = "{\"service\":\"lotus-se\",\"v\":2,\"blufi\":true}".getBytes(StandardCharsets.UTF_8);
            gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, val);
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId, BluetoothGattCharacteristic characteristic,
                                                 boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (gattServer != null && responseNeeded) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
            }
            if (value == null || value.length == 0 || characteristic == null) return;

            UUID cu = characteristic.getUuid();
            if (EspBlufiHandler.WRITE_UUID.equals(cu)) {
                final BluetoothDevice target = device;
                final byte[] copy = Arrays.copyOf(value, value.length);
                worker.execute(() -> {
                    if (blufiHandler != null) blufiHandler.handleWrite(target, copy);
                });
                return;
            }
            if (!RX_UUID.equals(cu)) return;

            String addr = device.getAddress();
            ByteArrayOutputStream buf = rxBuffers.get(addr);
            if (buf == null) {
                buf = new ByteArrayOutputStream();
                rxBuffers.put(addr, buf);
            }
            synchronized (buf) {
                if (buf.size() + value.length > 16384) {
                    buf.reset();
                }
                buf.write(value, 0, value.length);
                byte[] all = buf.toByteArray();
                int start = 0;
                for (int i = 0; i < all.length; i++) {
                    if (all[i] == (byte) '\n') {
                        String line = new String(all, start, i - start, StandardCharsets.UTF_8).trim();
                        start = i + 1;
                        if (!line.isEmpty()) {
                            final BluetoothDevice target = device;
                            final String reqLine = line;
                            worker.execute(() -> handleRequest(target, reqLine));
                        }
                    }
                }
                if (start > 0) {
                    buf.reset();
                    if (start < all.length) {
                        buf.write(all, start, all.length - start);
                    }
                }
            }
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            CountDownLatch l = pendingNotifyLatch;
            if (l != null) l.countDown();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        promoteForeground();
        initBlufiHandler();
        btManager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        if (btManager != null) {
            btAdapter = btManager.getAdapter();
        }
        try {
            registerReceiver(btStateReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
            receiverRegistered = true;
        } catch (Throwable t) {
            Log.e(TAG, "registerReceiver err", t);
        }
        startBleStack();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteForeground();
        if (gattServer == null || !advertising) {
            startBleStack();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(btStateReceiver); } catch (Throwable ignored) {}
            receiverRegistered = false;
        }
        stopBleStack();
        worker.shutdownNow();
        super.onDestroy();
    }

    private void promoteForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(NOTIF_CHANNEL, "和家小荷蓝牙配网", NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Notification n = new Notification.Builder(this, NOTIF_CHANNEL)
                .setContentTitle("和家小荷蓝牙控制已就绪")
                .setContentText("支持手机蓝牙配网与远程开关")
                .setSmallIcon(0x01080080) // android.R.drawable.stat_sys_data_bluetooth
                .setOngoing(true)
                .build();
            startForeground(NOTIF_ID, n);
        } catch (Throwable t) {
            Log.e(TAG, "promoteForeground err", t);
        }
    }

    private synchronized void startBleStack() {
        try {
            if (btManager == null) {
                btManager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            }
            if (btManager == null) return;
            btAdapter = btManager.getAdapter();
            if (btAdapter == null || !btAdapter.isEnabled()) {
                Log.i(TAG, "BT disabled; waiting for STATE_ON to start BLE GATT");
                return;
            }
            if (gattServer == null) {
                gattServer = btManager.openGattServer(this, gattCallback);
                if (gattServer == null) {
                    Log.w(TAG, "openGattServer returned null");
                    return;
                }
                BluetoothGattService svc = new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
                BluetoothGattCharacteristic rx = new BluetoothGattCharacteristic(
                    RX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE
                );
                txChar = new BluetoothGattCharacteristic(
                    TX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ
                );
                BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE
                );
                txChar.addDescriptor(cccd);
                svc.addCharacteristic(rx);
                svc.addCharacteristic(txChar);
                gattInitStage = 1;
                gattServer.addService(svc);
                Log.i(TAG, "Lotus GATT service add requested (BluFi chained via onServiceAdded)");
                return;
            }
            if (gattInitStage == 1 || gattInitStage == 2) {
                // Async addService() already in flight — MUST NOT overlap on Android 8.1 BluetoothGattServer!
                Log.i(TAG, "GATT service registration in progress (stage=" + gattInitStage + "), skipping duplicate startBleStack");
                return;
            }
            ensureAdvertising();
        } catch (Throwable t) {
            Log.e(TAG, "startBleStack err", t);
        }
    }

    private synchronized void addBlufiGattService() {
        try {
            if (gattServer == null || gattInitStage != 2) return;
            BluetoothGattService blufiSvc = new BluetoothGattService(
                EspBlufiHandler.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            BluetoothGattCharacteristic blufiWrite = new BluetoothGattCharacteristic(
                EspBlufiHandler.WRITE_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            );
            blufiTxChar = new BluetoothGattCharacteristic(
                EspBlufiHandler.NOTIFY_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            );
            BluetoothGattDescriptor blufiCccd = new BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE
            );
            blufiTxChar.addDescriptor(blufiCccd);
            blufiSvc.addCharacteristic(blufiWrite);
            blufiSvc.addCharacteristic(blufiTxChar);
            boolean ok = gattServer.addService(blufiSvc);
            Log.i(TAG, "EspBluFi GATT service (0xFFFF) add requested ok=" + ok);
        } catch (Throwable t) {
            Log.e(TAG, "addBlufiGattService err", t);
            ensureAdvertising();
        }
    }

    private static String cccdKey(BluetoothDevice device, BluetoothGattDescriptor descriptor) {
        String addr = (device != null) ? device.getAddress() : "unknown";
        BluetoothGattCharacteristic ch = (descriptor != null) ? descriptor.getCharacteristic() : null;
        UUID cu = (ch != null) ? ch.getUuid() : TX_UUID;
        return addr + ":" + cu;
    }

    private void initBlufiHandler() {
        blufiHandler = new EspBlufiHandler(new EspBlufiHandler.Bridge() {
            @Override
            public int getMtu(BluetoothDevice device) {
                Integer m = (device != null) ? deviceMtus.get(device.getAddress()) : null;
                return (m != null) ? m : 23;
            }

            @Override
            public boolean sendNotify(BluetoothDevice device, byte[] packet) {
                return sendRawNotify(device, blufiTxChar, packet);
            }

            @Override
            public JSONArray scanWifi() {
                try {
                    String arrStr = queryCtl("WIFI_SCAN", 8000);
                    if (arrStr != null && arrStr.startsWith("[")) {
                        return new JSONArray(arrStr);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "BluFi scanWifi err: " + t.getMessage());
                }
                return new JSONArray();
            }

            @Override
            public EspBlufiHandler.WifiStatus connectWifi(String ssid, String password) {
                return connectWifiSync(ssid, password, false);
            }

            @Override
            public void disconnectWifi() {
                try {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) wm.disconnect();
                } catch (Throwable ignored) {}
            }

            @Override
            public EspBlufiHandler.WifiStatus getWifiStatus() {
                return readCurrentWifiStatus();
            }

            @Override
            public void disconnectBle(BluetoothDevice device) {
                try {
                    if (gattServer != null && device != null) {
                        gattServer.cancelConnection(device);
                    }
                } catch (Throwable ignored) {}
            }

            @Override
            public String handleCustomData(String text) {
                if (text == null || text.isEmpty()) return "";
                if ("STATUS".equalsIgnoreCase(text)) {
                    String raw = queryCtl("STATUS", 3000);
                    return raw != null ? raw : "{}";
                }
                if ("OTA_REFRESH".equalsIgnoreCase(text) || "ACT_CODE".equalsIgnoreCase(text)) {
                    String raw = queryCtl("OTA_REFRESH", 10000);
                    return raw != null ? raw : "{}";
                }
                sendCtlOnly(text);
                return "{\"ok\":true}";
            }
        });
    }

    private synchronized void ensureAdvertising() {
        try {
            if (btAdapter == null || !btAdapter.isEnabled()) return;
            if (!btAdapter.isMultipleAdvertisementSupported()) {
                Log.w(TAG, "Multiple BLE advertisement reported unsupported by adapter");
            }
            advertiser = btAdapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                Log.w(TAG, "getBluetoothLeAdvertiser returned null");
                return;
            }
            if (advertising) {
                try { advertiser.stopAdvertising(advCallback); } catch (Throwable ignored) {}
                advertising = false;
            }
            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build();
            // ADV packet: Flags(3B) + 128-bit Lotus UUID(18B) + 16-bit BluFi UUID 0xFFFF(4B) = 25B <= 31B.
            // ScanResponse carries the device name (for WeChat EspBlufi mini-program & Web Bluetooth picker).
            AdvertiseData.Builder advBuilder = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addServiceUuid(new ParcelUuid(EspBlufiHandler.SERVICE_UUID));
            if (!advFallbackSingleUuid) {
                advBuilder.addServiceUuid(new ParcelUuid(SERVICE_UUID));
            }
            AdvertiseData advData = advBuilder.build();
            AdvertiseData scanResp = new AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build();
            advertiser.startAdvertising(settings, advData, scanResp, advCallback);
        } catch (Throwable t) {
            Log.e(TAG, "ensureAdvertising err", t);
        }
    }

    private synchronized void stopBleStack() {
        try {
            if (advertiser != null && advertising) {
                try { advertiser.stopAdvertising(advCallback); } catch (Throwable ignored) {}
            }
            advertising = false;
            if (gattServer != null) {
                try { gattServer.close(); } catch (Throwable ignored) {}
                gattServer = null;
            }
            gattInitStage = 0;
            blufiTxChar = null;
            if (blufiHandler != null) blufiHandler.resetAll();
            rxBuffers.clear();
            deviceMtus.clear();
            notifyEnabled.clear();
            Log.i(TAG, "BLE GATT stopped");
        } catch (Throwable t) {
            Log.e(TAG, "stopBleStack err", t);
        }
    }

    // ==================== REQUEST DISPATCH ====================
    private void handleRequest(BluetoothDevice device, String rawJson) {
        int reqId = 0;
        String op = "";
        try {
            JSONObject req = new JSONObject(rawJson);
            reqId = req.optInt("id", 0);
            op = req.optString("op", "").trim().toLowerCase();
            Log.i(TAG, "BLE RX op=" + op + " id=" + reqId);

            if ("status".equals(op)) {
                sendStatusReply(device, reqId, "status", null);
            } else if ("wifi_scan".equals(op)) {
                String arrStr = queryCtl("WIFI_SCAN", 8000);
                JSONArray nets = (arrStr != null && arrStr.startsWith("[")) ? new JSONArray(arrStr) : new JSONArray();
                JSONObject resp = new JSONObject();
                resp.put("id", reqId);
                resp.put("ok", true);
                resp.put("op", "wifi_scan");
                resp.put("networks", nets);
                sendJson(device, resp.toString());
            } else if ("wifi_connect".equals(op)) {
                String ssid = req.optString("ssid", "");
                String pass = req.optString("password", "");
                boolean hidden = req.optBoolean("hidden", false);
                handleWifiConnect(device, reqId, ssid, pass, hidden);
            } else if ("wifi_saved".equals(op)) {
                handleWifiSaved(device, reqId);
            } else if ("wifi_forget".equals(op)) {
                int netId = req.optInt("net_id", -1);
                handleWifiForget(device, reqId, netId);
            } else if ("cmd".equals(op)) {
                String cmd = req.optString("cmd", "").trim();
                if (cmd.isEmpty()) {
                    sendError(device, reqId, op, "空指令");
                    return;
                }
                sendCtlOnly(cmd);
                try { Thread.sleep(160L); } catch (InterruptedException ignored) {}
                sendStatusReply(device, reqId, "cmd", cmd);
            } else if ("config_set".equals(op)) {
                String ws = req.optString("ws_url", "").trim();
                String ota = req.optString("ota_url", "").trim();
                if (!ws.isEmpty()) sendCtlOnly("CONFIG_SET_WS " + ws);
                if (!ota.isEmpty()) sendCtlOnly("CONFIG_SET_OTA " + ota);
                try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                sendStatusReply(device, reqId, "config_set", null);
            } else if ("ota_refresh".equals(op)) {
                String otaRes = queryCtl("OTA_REFRESH", 10000);
                JSONObject resp = new JSONObject();
                resp.put("id", reqId);
                resp.put("ok", otaRes != null && !otaRes.isEmpty());
                resp.put("op", "ota_refresh");
                if (otaRes != null && otaRes.startsWith("{")) {
                    resp.put("data", new JSONObject(otaRes));
                }
                sendJson(device, resp.toString());
            } else {
                sendError(device, reqId, op, "不支持的操作: " + op);
            }
        } catch (Throwable t) {
            Log.e(TAG, "handleRequest err: " + rawJson, t);
            sendError(device, reqId, op, t.getMessage() != null ? t.getMessage() : "请求解析失败");
        }
    }

    private void sendStatusReply(BluetoothDevice device, int reqId, String op, String cmdEcho) {
        try {
            String raw = queryCtl("STATUS", 3000);
            JSONObject data = (raw != null && raw.startsWith("{")) ? new JSONObject(raw) : new JSONObject();
            if (btAdapter != null) {
                String nm = btAdapter.getName();
                if (nm != null && !nm.isEmpty()) data.put("bt_name", nm);
            }
            JSONObject resp = new JSONObject();
            resp.put("id", reqId);
            resp.put("ok", true);
            resp.put("op", op);
            if (cmdEcho != null) resp.put("cmd", cmdEcho);
            resp.put("data", data);
            sendJson(device, resp.toString());
        } catch (Throwable t) {
            sendError(device, reqId, op, "读取状态失败");
        }
    }

    private void handleWifiSaved(BluetoothDevice device, int reqId) {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            JSONArray arr = new JSONArray();
            if (wm != null) {
                List<WifiConfiguration> list = wm.getConfiguredNetworks();
                if (list != null) {
                    for (WifiConfiguration c : list) {
                        if (c == null || c.SSID == null) continue;
                        String s = stripQuotes(c.SSID);
                        if (s.isEmpty()) continue;
                        JSONObject item = new JSONObject();
                        item.put("net_id", c.networkId);
                        item.put("ssid", s);
                        arr.put(item);
                    }
                }
            }
            JSONObject resp = new JSONObject();
            resp.put("id", reqId);
            resp.put("ok", true);
            resp.put("op", "wifi_saved");
            resp.put("networks", arr);
            sendJson(device, resp.toString());
        } catch (Throwable t) {
            sendError(device, reqId, "wifi_saved", "获取已保存 Wi-Fi 失败: " + t.getMessage());
        }
    }

    private void handleWifiForget(BluetoothDevice device, int reqId, int netId) {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            boolean ok = false;
            if (wm != null && netId >= 0) {
                ok = wm.removeNetwork(netId);
                wm.saveConfiguration();
            }
            JSONObject resp = new JSONObject();
            resp.put("id", reqId);
            resp.put("ok", ok);
            resp.put("op", "wifi_forget");
            resp.put("net_id", netId);
            sendJson(device, resp.toString());
        } catch (Throwable t) {
            sendError(device, reqId, "wifi_forget", "删除 Wi-Fi 失败");
        }
    }

    private EspBlufiHandler.WifiStatus readCurrentWifiStatus() {
        EspBlufiHandler.WifiStatus st = new EspBlufiHandler.WifiStatus();
        try {
            String raw = queryCtl("STATUS", 2000);
            if (raw != null && raw.startsWith("{")) {
                JSONObject j = new JSONObject(raw);
                st.ssid = j.optString("wifi_ssid", "");
                st.ip = j.optString("wifi_ip", "");
                st.connected = !st.ssid.isEmpty() && !st.ip.isEmpty();
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    if (st.bssid.isEmpty() && info.getBSSID() != null) {
                        st.bssid = info.getBSSID();
                    }
                    if (!st.connected && info.getIpAddress() != 0) {
                        String s = stripQuotes(info.getSSID());
                        if (!s.isEmpty() && !"<unknown ssid>".equals(s)) {
                            st.ssid = s;
                            st.connected = true;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "readCurrentWifiStatus warn: " + t.getMessage());
        }
        return st;
    }

    private EspBlufiHandler.WifiStatus connectWifiSync(String ssid, String password, boolean hidden) {
        EspBlufiHandler.WifiStatus res = new EspBlufiHandler.WifiStatus();
        if (ssid == null || ssid.isEmpty()) return res;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return res;

            sendCtlOnly("WIFI_PROMPT connecting");
            if (!wm.isWifiEnabled()) {
                wm.setWifiEnabled(true);
                for (int i = 0; i < 20 && !wm.isWifiEnabled(); i++) {
                    Thread.sleep(200L);
                }
            }

            // Remove stale config with same SSID to prevent stuck wrong-password entries
            String quotedSsid = "\"" + ssid + "\"";
            List<WifiConfiguration> existing = wm.getConfiguredNetworks();
            if (existing != null) {
                for (WifiConfiguration c : existing) {
                    if (c != null && quotedSsid.equals(c.SSID)) {
                        wm.removeNetwork(c.networkId);
                    }
                }
            }

            WifiConfiguration cfg = new WifiConfiguration();
            cfg.SSID = quotedSsid;
            cfg.hiddenSSID = hidden;
            if (password == null || password.isEmpty()) {
                cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
            } else {
                cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                if (password.matches("[0-9a-fA-F]{64}")) {
                    cfg.preSharedKey = password;
                } else {
                    cfg.preSharedKey = "\"" + password + "\"";
                }
            }

            int netId = wm.addNetwork(cfg);
            if (netId < 0) {
                sendCtlOnly("WIFI_PROMPT fail");
                return res;
            }
            wm.disconnect();
            boolean en = wm.enableNetwork(netId, true);
            wm.reconnect();
            wm.saveConfiguration();
            Log.i(TAG, "WiFi connecting ssid=" + ssid + " netId=" + netId + " en=" + en);

            // Wait briefly after disconnect/reconnect so we never read stale pre-disconnect Wi-Fi state
            Thread.sleep(1200L);

            // Poll connection result up to 18 seconds
            for (int i = 0; i < 36; i++) {
                Thread.sleep(500L);
                EspBlufiHandler.WifiStatus cur = readCurrentWifiStatus();
                if (cur.connected && ssid.equals(cur.ssid)) {
                    sendCtlOnly("WIFI_PROMPT ok");
                    return cur;
                }
            }
            sendCtlOnly("WIFI_PROMPT fail");
        } catch (Throwable t) {
            Log.e(TAG, "connectWifiSync err", t);
            sendCtlOnly("WIFI_PROMPT fail");
        }
        return res;
    }

    private void handleWifiConnect(BluetoothDevice device, int reqId, String ssid, String password, boolean hidden) {
        if (ssid == null || ssid.isEmpty()) {
            sendError(device, reqId, "wifi_connect", "Wi-Fi 名称不能为空");
            return;
        }
        try {
            EspBlufiHandler.WifiStatus st = connectWifiSync(ssid, password, hidden);
            JSONObject resp = new JSONObject();
            resp.put("id", reqId);
            resp.put("op", "wifi_connect");
            if (st.connected) {
                resp.put("ok", true);
                resp.put("connected", true);
                resp.put("ssid", st.ssid);
                resp.put("ip", st.ip);
            } else {
                resp.put("ok", false);
                resp.put("connected", false);
                resp.put("error", "连接超时或密码错误，请核对 Wi-Fi 密码或路由器信号");
            }
            sendJson(device, resp.toString());
        } catch (Throwable t) {
            Log.e(TAG, "handleWifiConnect err", t);
            sendError(device, reqId, "wifi_connect", "配网异常: " + t.getMessage());
        }
    }

    private static String stripQuotes(String s) {
        if (s == null) return "";
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private void sendError(BluetoothDevice device, int reqId, String op, String msg) {
        try {
            JSONObject resp = new JSONObject();
            resp.put("id", reqId);
            resp.put("ok", false);
            resp.put("op", op != null ? op : "");
            resp.put("error", msg != null ? msg : "unknown error");
            sendJson(device, resp.toString());
        } catch (Throwable ignored) {}
    }

    private boolean sendRawNotify(BluetoothDevice device, BluetoothGattCharacteristic targetChar, byte[] packet) {
        if (device == null || gattServer == null || targetChar == null || packet == null) return false;
        synchronized (txLock) {
            targetChar.setValue(packet);
            CountDownLatch latch = new CountDownLatch(1);
            pendingNotifyLatch = latch;
            boolean sent = false;
            try {
                sent = gattServer.notifyCharacteristicChanged(device, targetChar, false);
            } catch (Throwable t) {
                Log.w(TAG, "notify err: " + t.getMessage());
                pendingNotifyLatch = null;
                return false;
            }
            if (!sent) {
                try { Thread.sleep(25L); } catch (InterruptedException ignored) {}
                try { sent = gattServer.notifyCharacteristicChanged(device, targetChar, false); } catch (Throwable ignored) {}
                if (!sent) {
                    Log.w(TAG, "notify dropped len=" + packet.length);
                    pendingNotifyLatch = null;
                    return false;
                }
            }
            try {
                latch.await(300L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                pendingNotifyLatch = null;
                return false;
            }
            pendingNotifyLatch = null;
            return true;
        }
    }

    private void sendJson(BluetoothDevice device, String json) {
        if (device == null || gattServer == null || txChar == null) return;
        byte[] payload = (json + "\n").getBytes(StandardCharsets.UTF_8);
        Integer mtuObj = deviceMtus.get(device.getAddress());
        int mtu = (mtuObj != null) ? mtuObj : 23;
        int chunkSize = Math.max(20, Math.min(mtu - 3, 240));

        int offset = 0;
        while (offset < payload.length) {
            int len = Math.min(chunkSize, payload.length - offset);
            byte[] chunk = Arrays.copyOfRange(payload, offset, offset + len);
            if (!sendRawNotify(device, txChar, chunk)) {
                Log.w(TAG, "notify dropped at offset=" + offset + "/" + payload.length);
                break;
            }
            offset += len;
        }
    }

    // ==================== @lotus_xz_ctl SOCKET BRIDGE ====================
    private void sendCtlOnly(String cmd) {
        LocalSocket s = null;
        try {
            s = new LocalSocket();
            s.connect(new LocalSocketAddress(CTL_SOCK, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(2000);
            OutputStream os = s.getOutputStream();
            os.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Throwable t) {
            Log.w(TAG, "sendCtlOnly(" + cmd + ") warn: " + t.getMessage());
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private String queryCtl(String cmd, int timeoutMs) {
        LocalSocket s = null;
        try {
            s = new LocalSocket();
            s.connect(new LocalSocketAddress(CTL_SOCK, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(timeoutMs);
            OutputStream os = s.getOutputStream();
            os.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            return br.readLine();
        } catch (Throwable t) {
            Log.w(TAG, "queryCtl(" + cmd + ") warn: " + t.getMessage());
            return null;
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
        }
    }
}
