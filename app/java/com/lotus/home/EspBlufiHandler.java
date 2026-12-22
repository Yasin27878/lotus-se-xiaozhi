package com.lotus.home;

import android.bluetooth.BluetoothDevice;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * EspBlufiHandler — Standard Espressif BluFi (v1.3) GATT Server Protocol Implementation.
 *
 * Enables Wi-Fi provisioning directly from Espressif's official WeChat Mini Program
 * (EspBlufi / 乐鑫配网) and EspBluFi Android/iOS apps over standard BLE GATT:
 *   Service UUID:  0000ffff-0000-1000-8000-00805f9b34fb (0xFFFF)
 *   Write (P->E):  0000ff01-0000-1000-8000-00805f9b34fb (0xFF01)
 *   Notify (E->P): 0000ff02-0000-1000-8000-00805f9b34fb (0xFF02)
 *
 * Implements full BluFi v1.3 spec:
 *   - Frame header, sequence numbers, fragmentation & reassembly, ACK
 *   - CRC-16/GENIBUS (esp_crc16_be(0, ...)) checksum verification & generation
 *   - Diffie-Hellman key exchange + MD5 key derivation + AES-128-CFB (IV=[seq,0..0])
 *   - GET_VERSION (1.3), GET_WIFI_LIST, STA_SSID / STA_PASSWD / CONN_TO_AP,
 *     DISCONN_FROM_AP, GET_WIFI_STATUS, DISCONNECT_BLE, and CUSTOM_DATA pass-through.
 */
public class EspBlufiHandler {
    private static final String TAG = "LotusBluFi";

    public static final UUID SERVICE_UUID = UUID.fromString("0000ffff-0000-1000-8000-00805f9b34fb");
    public static final UUID WRITE_UUID   = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb");
    public static final UUID NOTIFY_UUID  = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb");

    // BluFi protocol version 1.3 (uses Security V1: DH + MD5 + AES-128-CFB)
    private static final int VER_MAJOR = 0x01;
    private static final int VER_MINOR = 0x03;

    // Frame Types
    private static final int TYPE_CTRL = 0x00;
    private static final int TYPE_DATA = 0x01;

    // Control Subtypes
    private static final int CTRL_ACK             = 0x00;
    private static final int CTRL_SET_SEC_MODE    = 0x01;
    private static final int CTRL_SET_WIFI_OPMODE = 0x02;
    private static final int CTRL_CONN_TO_AP      = 0x03;
    private static final int CTRL_DISCONN_FROM_AP = 0x04;
    private static final int CTRL_GET_WIFI_STATUS = 0x05;
    private static final int CTRL_DEAUTH_STA      = 0x06;
    private static final int CTRL_GET_VERSION     = 0x07;
    private static final int CTRL_DISCONNECT_BLE  = 0x08;
    private static final int CTRL_GET_WIFI_LIST   = 0x09;

    // Data Subtypes
    private static final int DATA_NEG             = 0x00;
    private static final int DATA_STA_BSSID       = 0x01;
    private static final int DATA_STA_SSID        = 0x02;
    private static final int DATA_STA_PASSWD      = 0x03;
    private static final int DATA_WIFI_REP        = 0x0f;
    private static final int DATA_REPLY_VERSION   = 0x10;
    private static final int DATA_WIFI_LIST       = 0x11;
    private static final int DATA_ERROR_INFO      = 0x12;
    private static final int DATA_CUSTOM_DATA     = 0x13;

    // Frame Control bitmasks
    private static final int FC_ENC     = 0x01;
    private static final int FC_CHECK   = 0x02;
    private static final int FC_DIR_E2P = 0x04;
    private static final int FC_REQ_ACK = 0x08;
    private static final int FC_FRAG    = 0x10;

    // Security Mode bitmasks
    private static final int DATA_SEC_CHECK = 0x01;
    private static final int DATA_SEC_ENC   = 0x02;
    private static final int CTRL_SEC_CHECK = 0x10;

    // DH Negotiation packet types
    private static final int SEC_TYPE_DH_PARAM_LEN  = 0x00;
    private static final int SEC_TYPE_DH_PARAM_DATA = 0x01;

    // Wi-Fi opmode & STA status codes
    private static final int OP_MODE_STA = 0x01;
    private static final int STA_CONN_SUCCESS = 0x00;
    private static final int STA_CONN_FAIL    = 0x01;

    // BluFi Error codes
    private static final int ERR_SEQUENCE   = 0x00;
    private static final int ERR_CHECKSUM   = 0x01;
    private static final int ERR_DECRYPT    = 0x02;
    private static final int ERR_ENCRYPT    = 0x03;
    private static final int ERR_DH_PARAM   = 0x07;
    private static final int ERR_DATA_FMT   = 0x0a;

    // Exact ESP-IDF / BlufiCRC lookup table (CRC-16/CCITT-FALSE poly=0x1021)
    private static final int[] CRC_TB = {
        0x0000, 0x1021, 0x2042, 0x3063, 0x4084, 0x50a5, 0x60c6, 0x70e7, 0x8108, 0x9129, 0xa14a, 0xb16b, 0xc18c, 0xd1ad, 0xe1ce, 0xf1ef,
        0x1231, 0x0210, 0x3273, 0x2252, 0x52b5, 0x4294, 0x72f7, 0x62d6, 0x9339, 0x8318, 0xb37b, 0xa35a, 0xd3bd, 0xc39c, 0xf3ff, 0xe3de,
        0x2462, 0x3443, 0x0420, 0x1401, 0x64e6, 0x74c7, 0x44a4, 0x5485, 0xa56a, 0xb54b, 0x8528, 0x9509, 0xe5ee, 0xf5cf, 0xc5ac, 0xd58d,
        0x3653, 0x2672, 0x1611, 0x0630, 0x76d7, 0x66f6, 0x5695, 0x46b4, 0xb75b, 0xa77a, 0x9719, 0x8738, 0xf7df, 0xe7fe, 0xd79d, 0xc7bc,
        0x48c4, 0x58e5, 0x6886, 0x78a7, 0x0840, 0x1861, 0x2802, 0x3823, 0xc9cc, 0xd9ed, 0xe98e, 0xf9af, 0x8948, 0x9969, 0xa90a, 0xb92b,
        0x5af5, 0x4ad4, 0x7ab7, 0x6a96, 0x1a71, 0x0a50, 0x3a33, 0x2a12, 0xdbfd, 0xcbdc, 0xfbbf, 0xeb9e, 0x9b79, 0x8b58, 0xbb3b, 0xab1a,
        0x6ca6, 0x7c87, 0x4ce4, 0x5cc5, 0x2c22, 0x3c03, 0x0c60, 0x1c41, 0xedae, 0xfd8f, 0xcdec, 0xddcd, 0xad2a, 0xbd0b, 0x8d68, 0x9d49,
        0x7e97, 0x6eb6, 0x5ed5, 0x4ef4, 0x3e13, 0x2e32, 0x1e51, 0x0e70, 0xff9f, 0xefbe, 0xdfdd, 0xcffc, 0xbf1b, 0xaf3a, 0x9f59, 0x8f78,
        0x9188, 0x81a9, 0xb1ca, 0xa1eb, 0xd10c, 0xc12d, 0xf14e, 0xe16f, 0x1080, 0x00a1, 0x30c2, 0x20e3, 0x5004, 0x4025, 0x7046, 0x6067,
        0x83b9, 0x9398, 0xa3fb, 0xb3da, 0xc33d, 0xd31c, 0xe37f, 0xf35e, 0x02b1, 0x1290, 0x22f3, 0x32d2, 0x4235, 0x5214, 0x6277, 0x7256,
        0xb5ea, 0xa5cb, 0x95a8, 0x8589, 0xf56e, 0xe54f, 0xd52c, 0xc50d, 0x34e2, 0x24c3, 0x14a0, 0x0481, 0x7466, 0x6447, 0x5424, 0x4405,
        0xa7db, 0xb7fa, 0x8799, 0x97b8, 0xe75f, 0xf77e, 0xc71d, 0xd73c, 0x26d3, 0x36f2, 0x0691, 0x16b0, 0x6657, 0x7676, 0x4615, 0x5634,
        0xd94c, 0xc96d, 0xf90e, 0xe92f, 0x99c8, 0x89e9, 0xb98a, 0xa9ab, 0x5844, 0x4865, 0x7806, 0x6827, 0x18c0, 0x08e1, 0x3882, 0x28a3,
        0xcb7d, 0xdb5c, 0xeb3f, 0xfb1e, 0x8bf9, 0x9bd8, 0xabbb, 0xbb9a, 0x4a75, 0x5a54, 0x6a37, 0x7a16, 0x0af1, 0x1ad0, 0x2ab3, 0x3a92,
        0xfd2e, 0xed0f, 0xdd6c, 0xcd4d, 0xbdaa, 0xad8b, 0x9de8, 0x8dc9, 0x7c26, 0x6c07, 0x5c64, 0x4c45, 0x3ca2, 0x2c83, 0x1ce0, 0x0cc1,
        0xef1f, 0xff3e, 0xcf5d, 0xdf7c, 0xaf9b, 0xbfba, 0x8fd9, 0x9ff8, 0x6e17, 0x7e36, 0x4e55, 0x5e74, 0x2e93, 0x3eb2, 0x0ed1, 0x1ef0
    };

    public static final class WifiStatus {
        public boolean connected;
        public String ssid = "";
        public String bssid = "";
        public String ip = "";
    }

    public interface Bridge {
        int getMtu(BluetoothDevice device);
        boolean sendNotify(BluetoothDevice device, byte[] packet);
        JSONArray scanWifi();
        WifiStatus connectWifi(String ssid, String password);
        void disconnectWifi();
        WifiStatus getWifiStatus();
        void disconnectBle(BluetoothDevice device);
        String handleCustomData(String text);
    }

    private static final class Session {
        int recvSeq = 0;
        int sendSeq = 0;
        int secMode = 0;
        byte[] aesKey = null;
        ByteArrayOutputStream fragBuf = null;
        int fragTotalLen = 0;
        int dhExpectedLen = 0;
        int wifiOpMode = OP_MODE_STA;
        String pendingSsid = "";
        String pendingPass = "";
    }

    private final Bridge bridge;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final SecureRandom rng = new SecureRandom();

    public EspBlufiHandler(Bridge bridge) {
        this.bridge = bridge;
    }

    public void onConnected(BluetoothDevice device) {
        if (device == null) return;
        sessions.put(device.getAddress(), new Session());
    }

    public void onDisconnected(BluetoothDevice device) {
        if (device == null) return;
        sessions.remove(device.getAddress());
    }

    public void resetAll() {
        sessions.clear();
    }

    public static int calcCrc16(int crc, byte[] data, int off, int len) {
        crc = (~crc) & 0xffff;
        for (int i = 0; i < len; i++) {
            crc = CRC_TB[((crc >> 8) ^ (data[off + i] & 0xff)) & 0xff] ^ ((crc << 8) & 0xffff);
            crc &= 0xffff;
        }
        return (~crc) & 0xffff;
    }

    private static int buildType(int type, int subtype) {
        return (type & 0x03) | ((subtype & 0x3f) << 2);
    }

    public void handleWrite(BluetoothDevice device, byte[] raw) {
        if (device == null || raw == null || raw.length < 4) return;
        Session s = sessions.get(device.getAddress());
        if (s == null) {
            s = new Session();
            sessions.put(device.getAddress(), s);
        }

        synchronized (s) {
            int typeByte = raw[0] & 0xff;
            int fc = raw[1] & 0xff;
            int seq = raw[2] & 0xff;
            int dataLen = raw[3] & 0xff;

            boolean hasCheck = (fc & FC_CHECK) != 0;
            boolean isEnc = (fc & FC_ENC) != 0;
            boolean reqAck = (fc & FC_REQ_ACK) != 0;
            boolean isFrag = (fc & FC_FRAG) != 0;

            int needed = 4 + dataLen + (hasCheck ? 2 : 0);
            if (raw.length < needed) {
                Log.w(TAG, "Truncated BluFi pkt len=" + raw.length + " need=" + needed);
                sendError(device, s, ERR_DATA_FMT);
                return;
            }

            if (seq != s.recvSeq) {
                // WeChat mini-programs often start a 2nd provisioning attempt on the same BLE link with seq=0
                if (seq == 0 && !isFrag && s.recvSeq > 0 && s.recvSeq < 250) {
                    Log.i(TAG, "BluFi client restarted session at seq=0 (prev recvSeq=" + s.recvSeq + "); resetting session state");
                    s.recvSeq = 0;
                    s.sendSeq = 0;
                    s.secMode = 0;
                    s.aesKey = null;
                    s.fragBuf = null;
                    s.fragTotalLen = 0;
                    s.pendingSsid = "";
                    s.pendingPass = "";
                } else {
                    Log.w(TAG, "BluFi seq mismatch got=" + seq + " expect=" + s.recvSeq);
                    sendError(device, s, ERR_SEQUENCE);
                    return;
                }
            }
            s.recvSeq = (s.recvSeq + 1) & 0xff;

            byte[] payload = Arrays.copyOfRange(raw, 4, 4 + dataLen);

            // Step 1: Decrypt payload if FC_ENC set
            if (isEnc) {
                if (s.aesKey == null) {
                    Log.w(TAG, "BluFi encrypted pkt received before DH negotiation");
                    sendError(device, s, ERR_DECRYPT);
                    return;
                }
                payload = aesCfb(Cipher.DECRYPT_MODE, s.aesKey, seq, payload);
                if (payload == null) {
                    sendError(device, s, ERR_DECRYPT);
                    return;
                }
            }

            // Step 2: Verify CRC-16 over [seq, dataLen, decryptedPayload]
            if (hasCheck) {
                byte[] crcInput = new byte[2 + dataLen];
                crcInput[0] = (byte) seq;
                crcInput[1] = (byte) dataLen;
                System.arraycopy(payload, 0, crcInput, 2, dataLen);
                int calc = calcCrc16(0, crcInput, 0, crcInput.length);
                int pktCrc = (raw[4 + dataLen] & 0xff) | ((raw[4 + dataLen + 1] & 0xff) << 8);
                if (calc != pktCrc) {
                    Log.w(TAG, String.format("BluFi CRC mismatch calc=0x%04x pkt=0x%04x", calc, pktCrc));
                    sendError(device, s, ERR_CHECKSUM);
                    return;
                }
            }

            // Step 3: Reply ACK if requested
            if (reqAck) {
                sendFrame(device, s, buildType(TYPE_CTRL, CTRL_ACK), new byte[]{ (byte) seq });
            }

            // Step 4: Fragment reassembly
            if (isFrag) {
                if (dataLen < 2) {
                    sendError(device, s, ERR_DATA_FMT);
                    return;
                }
                int remainLen = (payload[0] & 0xff) | ((payload[1] & 0xff) << 8);
                if (s.fragBuf == null) {
                    if (remainLen > 8192) {
                        sendError(device, s, ERR_DATA_FMT);
                        return;
                    }
                    s.fragBuf = new ByteArrayOutputStream(remainLen);
                    s.fragTotalLen = remainLen;
                }
                s.fragBuf.write(payload, 2, dataLen - 2);
                return;
            }

            byte[] fullPayload;
            if (s.fragBuf != null) {
                s.fragBuf.write(payload, 0, payload.length);
                fullPayload = s.fragBuf.toByteArray();
                s.fragBuf = null;
                s.fragTotalLen = 0;
            } else {
                fullPayload = payload;
            }

            dispatch(device, s, typeByte, fullPayload);
        }
    }

    private void dispatch(BluetoothDevice device, Session s, int typeByte, byte[] data) {
        int type = typeByte & 0x03;
        int subtype = (typeByte >> 2) & 0x3f;
        Log.i(TAG, "BluFi RX type=" + type + " subtype=0x" + Integer.toHexString(subtype) + " len=" + data.length);

        if (type == TYPE_CTRL) {
            switch (subtype) {
                case CTRL_ACK:
                    break;
                case CTRL_SET_SEC_MODE:
                    if (data.length >= 1) {
                        s.secMode = data[0] & 0xff;
                        Log.i(TAG, "BluFi secMode=0x" + Integer.toHexString(s.secMode));
                    }
                    break;
                case CTRL_SET_WIFI_OPMODE:
                    if (data.length >= 1) {
                        s.wifiOpMode = data[0] & 0xff;
                    }
                    break;
                case CTRL_GET_VERSION:
                    sendFrame(device, s, buildType(TYPE_DATA, DATA_REPLY_VERSION),
                        new byte[]{ (byte) VER_MAJOR, (byte) VER_MINOR });
                    break;
                case CTRL_GET_WIFI_STATUS: {
                    WifiStatus st = bridge.getWifiStatus();
                    sendWifiReport(device, s, st);
                    break;
                }
                case CTRL_GET_WIFI_LIST:
                    sendWifiList(device, s);
                    break;
                case CTRL_CONN_TO_AP: {
                    Log.i(TAG, "BluFi CONN_TO_AP ssid=" + s.pendingSsid);
                    WifiStatus st = bridge.connectWifi(s.pendingSsid, s.pendingPass);
                    sendWifiReport(device, s, st);
                    break;
                }
                case CTRL_DISCONN_FROM_AP:
                    bridge.disconnectWifi();
                    sendWifiReport(device, s, bridge.getWifiStatus());
                    break;
                case CTRL_DISCONNECT_BLE:
                    bridge.disconnectBle(device);
                    break;
                case CTRL_DEAUTH_STA:
                    break;
                default:
                    Log.w(TAG, "BluFi unknown ctrl subtype=0x" + Integer.toHexString(subtype));
                    break;
            }
        } else if (type == TYPE_DATA) {
            switch (subtype) {
                case DATA_NEG:
                    handleDhNegotiate(device, s, data);
                    break;
                case DATA_STA_BSSID:
                    // Optional target BSSID ignored (Android WifiManager connects by SSID)
                    break;
                case DATA_STA_SSID:
                    s.pendingSsid = new String(data, StandardCharsets.UTF_8);
                    Log.i(TAG, "BluFi STA_SSID=" + s.pendingSsid);
                    break;
                case DATA_STA_PASSWD:
                    s.pendingPass = new String(data, StandardCharsets.UTF_8);
                    Log.i(TAG, "BluFi STA_PASSWD len=" + s.pendingPass.length());
                    break;
                case DATA_CUSTOM_DATA: {
                    String req = new String(data, StandardCharsets.UTF_8).trim();
                    String rep = bridge.handleCustomData(req);
                    if (rep != null && !rep.isEmpty()) {
                        sendFrame(device, s, buildType(TYPE_DATA, DATA_CUSTOM_DATA),
                            rep.getBytes(StandardCharsets.UTF_8));
                    }
                    break;
                }
                default:
                    Log.w(TAG, "BluFi unknown data subtype=0x" + Integer.toHexString(subtype));
                    break;
            }
        }
    }

    private void handleDhNegotiate(BluetoothDevice device, Session s, byte[] data) {
        if (data == null || data.length < 1) return;
        int secType = data[0] & 0xff;
        if (secType == SEC_TYPE_DH_PARAM_LEN) {
            if (data.length >= 3) {
                s.dhExpectedLen = ((data[1] & 0xff) << 8) | (data[2] & 0xff);
                Log.i(TAG, "BluFi DH param len=" + s.dhExpectedLen);
            }
            return;
        }
        if (secType == SEC_TYPE_DH_PARAM_DATA) {
            try {
                int pos = 1;
                if (pos + 2 > data.length) throw new IllegalArgumentException("short P len");
                int pLen = ((data[pos] & 0xff) << 8) | (data[pos + 1] & 0xff);
                pos += 2;
                if (pLen <= 0 || pos + pLen > data.length) throw new IllegalArgumentException("bad P len " + pLen);
                byte[] pBytes = Arrays.copyOfRange(data, pos, pos + pLen);
                pos += pLen;

                if (pos + 2 > data.length) throw new IllegalArgumentException("short G len");
                int gLen = ((data[pos] & 0xff) << 8) | (data[pos + 1] & 0xff);
                pos += 2;
                if (gLen <= 0 || pos + gLen > data.length) throw new IllegalArgumentException("bad G len " + gLen);
                byte[] gBytes = Arrays.copyOfRange(data, pos, pos + gLen);
                pos += gLen;

                if (pos + 2 > data.length) throw new IllegalArgumentException("short K len");
                int kLen = ((data[pos] & 0xff) << 8) | (data[pos + 1] & 0xff);
                pos += 2;
                if (kLen <= 0 || pos + kLen > data.length) throw new IllegalArgumentException("bad K len " + kLen);
                byte[] kBytes = Arrays.copyOfRange(data, pos, pos + kLen);

                BigInteger P = new BigInteger(1, pBytes);
                BigInteger G = new BigInteger(1, gBytes);
                BigInteger clientPub = new BigInteger(1, kBytes);

                // 256-bit private exponent is fast (<5ms on MT6739) and secure for 1024..3072-bit DH
                BigInteger priv;
                do {
                    priv = new BigInteger(256, rng);
                } while (priv.compareTo(BigInteger.valueOf(2)) < 0);

                BigInteger myPub = G.modPow(priv, P);
                BigInteger shared = clientPub.modPow(priv, P);

                // Strip leading 0x00 bytes to match EspBlufi BlufiDH.generateSecretKey() & mbedtls_dhm_calc_secret
                byte[] sharedBytes = toUnsignedMinimalBytes(shared);
                MessageDigest md5 = MessageDigest.getInstance("MD5");
                s.aesKey = md5.digest(sharedBytes);

                byte[] pubOut = toFixedBigEndianBytes(myPub, pLen);
                Log.i(TAG, "BluFi DH negotiated OK! pLen=" + pLen + " pubOut=" + pubOut.length);
                sendFrame(device, s, buildType(TYPE_DATA, DATA_NEG), pubOut);
            } catch (Throwable t) {
                Log.e(TAG, "BluFi DH negotiate failed", t);
                sendError(device, s, ERR_DH_PARAM);
            }
        }
    }

    private void sendWifiList(BluetoothDevice device, Session s) {
        try {
            JSONArray nets = bridge.scanWifi();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int count = (nets != null) ? Math.min(nets.length(), 20) : 0;
            for (int i = 0; i < count; i++) {
                JSONObject item = nets.optJSONObject(i);
                if (item == null) continue;
                String ssid = item.optString("ssid", "");
                if (ssid.isEmpty()) continue;
                byte[] ssidBytes = ssid.getBytes(StandardCharsets.UTF_8);
                if (ssidBytes.length > 32) {
                    ssidBytes = Arrays.copyOf(ssidBytes, 32);
                }
                int rssi = item.optInt("rssi", -70);
                if (rssi < -128) rssi = -128;
                if (rssi > 127) rssi = 127;
                out.write(1 + ssidBytes.length);
                out.write((byte) rssi);
                out.write(ssidBytes);
            }
            byte[] payload = out.toByteArray();
            Log.i(TAG, "BluFi sending WIFI_LIST entries=" + count + " bytes=" + payload.length);
            sendFrame(device, s, buildType(TYPE_DATA, DATA_WIFI_LIST), payload);
        } catch (Throwable t) {
            Log.e(TAG, "sendWifiList err", t);
        }
    }

    private void sendWifiReport(BluetoothDevice device, Session s, WifiStatus st) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean connected = (st != null && st.connected);
        out.write(OP_MODE_STA);
        out.write(connected ? STA_CONN_SUCCESS : STA_CONN_FAIL);
        out.write(0); // softap_conn_num = 0
        if (connected) {
            byte[] bssid = parseMac(st.bssid);
            if (bssid != null) {
                out.write(DATA_STA_BSSID);
                out.write(6);
                out.write(bssid, 0, 6);
            }
            if (st.ssid != null && !st.ssid.isEmpty()) {
                byte[] sb = st.ssid.getBytes(StandardCharsets.UTF_8);
                if (sb.length > 32) sb = Arrays.copyOf(sb, 32);
                out.write(DATA_STA_SSID);
                out.write(sb.length);
                out.write(sb, 0, sb.length);
            }
        }
        sendFrame(device, s, buildType(TYPE_DATA, DATA_WIFI_REP), out.toByteArray());
    }

    private void sendError(BluetoothDevice device, Session s, int errCode) {
        sendFrame(device, s, buildType(TYPE_DATA, DATA_ERROR_INFO), new byte[]{ (byte) errCode });
    }

    private void sendFrame(BluetoothDevice device, Session s, int typeByte, byte[] data) {
        if (data == null) data = new byte[0];
        int mtu = bridge.getMtu(device);
        // Reserve: 3B ATT + 4B hdr + 2B fragLen + 2B CRC = 11B
        int maxFrag = Math.max(12, Math.min(mtu - 11, 200));

        int total = data.length;
        int offset = 0;
        boolean first = true;
        while (offset < total || first) {
            first = false;
            int remain = total - offset;
            int fc = FC_DIR_E2P;
            byte[] frameData;
            int consumed;
            if (remain > maxFrag) {
                fc |= FC_FRAG;
                consumed = maxFrag;
                frameData = new byte[2 + consumed];
                frameData[0] = (byte) (remain & 0xff);
                frameData[1] = (byte) ((remain >> 8) & 0xff);
                System.arraycopy(data, offset, frameData, 2, consumed);
            } else {
                consumed = remain;
                frameData = new byte[consumed];
                if (consumed > 0) {
                    System.arraycopy(data, offset, frameData, 0, consumed);
                }
            }

            int seq = s.sendSeq;
            s.sendSeq = (s.sendSeq + 1) & 0xff;

            boolean isCtrl = (typeByte & 0x03) == TYPE_CTRL;
            int subtype = (typeByte >> 2) & 0x3f;
            boolean applyCheck = false;
            boolean applyEnc = false;

            if (isCtrl) {
                applyCheck = (s.secMode & CTRL_SEC_CHECK) != 0;
            } else if (subtype != DATA_NEG && subtype != DATA_ERROR_INFO) {
                applyCheck = (s.secMode & DATA_SEC_CHECK) != 0;
                applyEnc = ((s.secMode & DATA_SEC_ENC) != 0) && (s.aesKey != null);
            }

            int crc = 0;
            if (applyCheck) {
                fc |= FC_CHECK;
                byte[] crcInput = new byte[2 + frameData.length];
                crcInput[0] = (byte) seq;
                crcInput[1] = (byte) frameData.length;
                System.arraycopy(frameData, 0, crcInput, 2, frameData.length);
                crc = calcCrc16(0, crcInput, 0, crcInput.length);
            }

            byte[] wireData = frameData;
            if (applyEnc) {
                wireData = aesCfb(Cipher.ENCRYPT_MODE, s.aesKey, seq, frameData);
                if (wireData == null) {
                    Log.e(TAG, "BluFi AES encrypt failed");
                    return;
                }
                fc |= FC_ENC;
            }

            byte[] pkt = new byte[4 + wireData.length + (applyCheck ? 2 : 0)];
            pkt[0] = (byte) typeByte;
            pkt[1] = (byte) fc;
            pkt[2] = (byte) seq;
            pkt[3] = (byte) wireData.length;
            System.arraycopy(wireData, 0, pkt, 4, wireData.length);
            if (applyCheck) {
                pkt[4 + wireData.length] = (byte) (crc & 0xff);
                pkt[4 + wireData.length + 1] = (byte) ((crc >> 8) & 0xff);
            }

            if (!bridge.sendNotify(device, pkt)) {
                Log.w(TAG, "BluFi notify failed at offset=" + offset + "/" + total);
                return;
            }
            offset += consumed;
        }
    }

    private static byte[] aesCfb(int mode, byte[] key, int seq, byte[] input) {
        try {
            if (input.length == 0) return input;
            byte[] iv = new byte[16];
            iv[0] = (byte) (seq & 0xff);
            Cipher cipher = Cipher.getInstance("AES/CFB/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return cipher.doFinal(input);
        } catch (Throwable t) {
            Log.e(TAG, "AES CFB err", t);
            return null;
        }
    }

    private static byte[] toUnsignedMinimalBytes(BigInteger v) {
        byte[] raw = v.toByteArray();
        int off = 0;
        while (off < raw.length - 1 && raw[off] == 0) off++;
        if (off == 0) return raw;
        return Arrays.copyOfRange(raw, off, raw.length);
    }

    private static byte[] toFixedBigEndianBytes(BigInteger v, int size) {
        byte[] min = toUnsignedMinimalBytes(v);
        if (min.length == size) return min;
        byte[] out = new byte[size];
        if (min.length > size) {
            System.arraycopy(min, min.length - size, out, 0, size);
        } else {
            System.arraycopy(min, 0, out, size - min.length, min.length);
        }
        return out;
    }

    private static byte[] parseMac(String mac) {
        if (mac == null) return null;
        String[] parts = mac.trim().split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) {
                out[i] = (byte) Integer.parseInt(parts[i], 16);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
