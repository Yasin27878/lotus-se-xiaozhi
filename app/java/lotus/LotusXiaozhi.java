package lotus;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ServiceManager;
import info.dourok.voicebot.OpusDecoder;
import info.dourok.voicebot.OpusEncoder;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

public class LotusXiaozhi {
    private static final String CTL_SOCK = "lotus_xz_ctl";
    private static final String BASE_DIR = "/data/local/lotus-ai";
    private static final String CFG_FILE = BASE_DIR + "/config.properties";

    // Xiaozhi States
    private static final int STATE_IDLE = 0;
    private static final int STATE_CONNECTING = 1;
    private static final int STATE_LISTENING = 2;
    private static final int STATE_SPEAKING = 3;

    // LedManager status codes (ILedService -> led_server)
    private static final int LED_MARQUEE = -1; // white walking marquee (Wi-Fi provisioning / manual marquee)
    private static final int LED_OFF = 0;      // off & resets led_server priority lock!
    private static final int LED_VOLUME = 1;   // 5-LED volume progress bar (data: 0..10)

    // Unified 6-Domain AW9523B RGB Palette (soft non-glaring PWM)
    // AI Voice domain: Ice-Cyan (wake/connect) -> Sky-Cyan (listen) -> Cyan-Violet (think) -> Violet wave (speak)
    private static final int LISTEN_LED_R = 0;
    private static final int LISTEN_LED_G = 145;
    private static final int LISTEN_LED_B = 165;

    private static final int SPEAK_LED_R = 115;
    private static final int SPEAK_LED_G = 0;
    private static final int SPEAK_LED_B = 165;

    // User manual ambient light state (automatically restored after transient system/voice/volume effects!)
    private static final int AMBIENT_OFF = 0;
    private static final int AMBIENT_SOLID = 1;
    private static final int AMBIENT_RAINBOW = 2;
    private static final int AMBIENT_MARQUEE = 3;
    private volatile int ambientMode = AMBIENT_OFF;
    private volatile int ambientR = 0;
    private volatile int ambientG = 0;
    private volatile int ambientB = 0;

    private static final int MIC_RATE = 16000;
    private static final int FRAME_MS = 60;
    private static final int MIC_FRAME_BYTES = (MIC_RATE * FRAME_MS / 1000) * 2; // 1920 bytes

    private final AtomicInteger state = new AtomicInteger(STATE_IDLE);
    private final Object sessionLock = new Object();

    private String deviceId = "";
    private String clientId = "";
    private String otaUrl = "https://api.tenclass.net/xiaozhi/ota/";
    private String wsUrl = "wss://api.tenclass.net/xiaozhi/v1/";
    private int btIdleTimeoutSec = 300; // 5 min auto-sleep in battery mode when disconnected
    private volatile String powerMode = "auto"; // "auto" (dual), "ac" (always wake), "battery" (power save)
    private volatile boolean acOnline = false;
    private volatile boolean wakeupActive = false;
    private volatile boolean turenPausedForSession = false;
    private volatile Process turenProc = null;
    private volatile java.net.Socket turenAwakeSock = null;
    private volatile boolean pendingWakeReadyLed = false;
    private volatile long lastWakeTriggerMs = 0;
    private final Object turenLock = new Object();
    private volatile String accessToken = "test-token";
    private volatile long lastOtaFetchMs = 0;
    private volatile String lastActivationCode = "";

    private volatile WsClient ws;
    private volatile String sessionId = "";
    private volatile int ttsSampleRate = 24000;
    private volatile int ttsFrameMs = 60;
    private volatile CountDownLatch helloLatch;

    private volatile Process micProc;
    private volatile boolean recordingActive = false;
    private volatile boolean micMutedDuringTts = false;
    private volatile boolean wsReadyForAudio = false;
    private final LinkedBlockingQueue<byte[]> preRollQueue = new LinkedBlockingQueue<>(60);
    private final LinkedBlockingQueue<byte[]> playQueue = new LinkedBlockingQueue<>(200);
    private volatile AudioTrack currentTrack;
    private volatile boolean loggedFirstTtsFrame = false;

    // System context from ActivityThread.systemMain()
    private static Context sSystemContext;

    // BT idle, prompt audio, Local TF Music & Battery state
    private volatile long btDisconnectedSinceMs = 0;
    private volatile boolean btReducedForBattery = false;
    private volatile boolean btAutoSleptInBatteryMode = false;
    private final Object btIdleSleepLock = new Object();
    private final Object a2dpVerifyLock = new Object();
    private long lastA2dpVerifyMs = 0;
    private int lastA2dpVerifiedState = 0;
    private String lastA2dpVerifiedAddr = null;
    private boolean loggedStuckA2dpState = false;
    private volatile long suppressNextDisconnectSoundUntilMs = 0;
    private final Object promptLock = new Object();
    private volatile MediaPlayer activePromptPlayer;
    private int lastWarnedBatteryLevel = 100;
    private LocalMusicPlayer musicPlayer;
    private volatile boolean startMusicAfterTts = false;
    private volatile boolean resumeMusicAfterSession = false;
    private volatile boolean closeSessionAfterTts = false;
    private volatile long localMusicStoppedBySttMs = 0;
    private volatile String pendingPowerAction = null;
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private volatile boolean btConnectedForPower = false;
    private volatile boolean kernelWakeLockHeld = false;
    private volatile boolean highPerfCpuActive = false;
    private final Object wakeLockSync = new Object();
    private final Object awLock = new Object();
    private volatile int ledAnimGen = 0;

    private static void log(String msg) {
        String ts = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT).format(new java.util.Date());
        System.out.println("[" + ts + "][LotusXiaozhi] " + msg);
        System.out.flush();
    }

    public static void main(String[] args) {
        try {
            Class<?> looperCls = Class.forName("android.os.Looper");
            looperCls.getMethod("prepareMainLooper").invoke(null);
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            sSystemContext = (Context) atCls.getMethod("getSystemContext").invoke(at);
            log("ActivityThread.systemMain() + SystemContext OK");
        } catch (Throwable t) {
            log("ActivityThread init warn: " + t);
        }

        try {
            File baseDir = new File(BASE_DIR);
            if (!baseDir.exists()) baseDir.mkdirs();
        } catch (Throwable ignored) {}

        try {
            String libDir = resolveNativeLibDir();
            System.load(libDir + "/libc++_shared.so");
            System.load(libDir + "/libopus.so");
            System.load(libDir + "/libapp.so");
            log("Loaded native Opus libraries OK from " + libDir);
        } catch (Throwable t) {
            log("FATAL: Failed to load native Opus libs: " + t);
            t.printStackTrace(System.out);
            System.exit(1);
        }

        ensureStockSounds();

        LotusXiaozhi app = new LotusXiaozhi();
        app.normalizeProcessScheduling();
        app.loadConfig();
        app.setLed(LED_OFF, 0, 0);
        // Initialize local TF/SD card & internal Music player (auto-detects TF card hot-plug)
        app.musicPlayer = new LocalMusicPlayer(new LocalMusicPlayer.PromptCallback() {
            @Override
            public void playPrompt(String filename, double[] fallbackFreqs, int fallbackMs) {
                app.playSoundFile(filename, fallbackFreqs, fallbackMs);
            }
            @Override
            public void onLog(String msg) {
                log(msg);
            }
            @Override
            public void onPlaybackStateChanged(boolean playing) {
                app.updateKernelWakeLock();
                if (playing && app.state.get() == STATE_IDLE && !app.turenPausedForSession
                        && app.shouldEnableWakeup(app.acOnline) && (!app.wakeupActive || !app.isTurenAlive())) {
                    new Thread(() -> app.applyWakeupDesired(true, false), "MusicWakeStart").start();
                }
            }
        });
        // Arm MT6739 mtk-kpd hardware keypad wakeup immediately so MENU/MUTE/VOL keys wake from Deep Sleep
        app.enableDeepSleepKeypadWakeup();
        // Ensure MTK Bluetooth A2DP Sink audio is unmuted by default
        app.setBtMute(false);
        // Start lightweight direct-Binder BT state poller (connection/disconnection/new-bond)
        app.startBtEventPoller();
        // Pre-fetch OTA token in background
        new Thread(app::fetchOtaToken, "PreOta").start();
        // Start background Battery & BT idle monitor (checks every 60s)
        app.startHealthMonitor();
        // Ensure Bluetooth is discoverable if enabled on boot
        new Thread(app::makeBtDiscoverableIfOn, "BtInit").start();
        // Smart power saving: SIM-aware 4G modem sleep + virtual display sleep for Linux Deep Sleep
        new Thread(app::initPowerSaving, "PowerSaveInit").start();
        // Dual Power Mode (Battery vs Plugged-in) & offline 「小智小智」 wake-word engine watcher
        app.startPowerModeWatcher();

        log("Ready! Device-Id=" + app.deviceId + " listening on @" + CTL_SOCK);
        app.serveControlSocket();
    }

    private static String resolveNativeLibDir() {
        String[] candidates = new String[] {
            System.getProperty("lotus.lib.dir"),
            System.getenv("LOTUS_LIB_DIR"),
            BASE_DIR + "/libs"
        };
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty()) {
                File f = new File(c.trim(), "libopus.so");
                if (f.exists()) return c.trim();
            }
        }
        // Fallback: scan installed LotusSuite (com.lotus.home) native library dir
        File appDir = new File("/data/app");
        File[] entries = appDir.listFiles();
        if (entries != null) {
            for (File e : entries) {
                if (e.isDirectory() && e.getName().startsWith("com.lotus.home-")) {
                    File libArm = new File(e, "lib/arm");
                    if (new File(libArm, "libopus.so").exists()) {
                        return libArm.getAbsolutePath();
                    }
                }
            }
        }
        return BASE_DIR + "/libs";
    }

    private static void ensureStockSounds() {
        String[] names = new String[] {
            "bt_open.mp3", "bt_close.mp3", "bt_connect_success.mp3", "bt_disconnect.mp3",
            "bt_connect_net_success.mp3", "low_battery.mp3", "net_connecting.mp3", "net_problem.mp3",
            "sdcard_in.mp3", "sdcard_out.mp3", "shutdown.mp3",
            "wake_up_ai.mp3", "wake_up_nishuo.mp3", "wake_up_wolaile.mp3", "wake_up_wozaine.mp3"
        };
        File soundsDir = new File(BASE_DIR + "/sounds");
        if (!soundsDir.exists()) soundsDir.mkdirs();

        boolean missingAny = false;
        for (String n : names) {
            File f = new File(soundsDir, n);
            if (!f.exists() || f.length() == 0) {
                missingAny = true;
                break;
            }
        }
        if (!missingAny) return;

        File oemApk = new File("/system/priv-app/Ad107System/Ad107System.apk");
        if (!oemApk.exists()) {
            log("Stock sound extract skipped: " + oemApk + " not found");
            return;
        }

        int extracted = 0;
        ZipFile zf = null;
        try {
            zf = new ZipFile(oemApk);
            byte[] buf = new byte[8192];
            for (String n : names) {
                File out = new File(soundsDir, n);
                if (out.exists() && out.length() > 0) continue;
                ZipEntry ze = zf.getEntry("res/raw/" + n);
                if (ze == null) continue;
                try (InputStream is = zf.getInputStream(ze); FileOutputStream fos = new FileOutputStream(out)) {
                    int r;
                    while ((r = is.read(buf)) > 0) fos.write(buf, 0, r);
                }
                out.setReadable(true, false);
                extracted++;
            }
            if (extracted > 0) {
                log("Auto-extracted " + extracted + " stock Chinese voice prompts from Ad107System.apk");
            }
        } catch (Throwable t) {
            log("Stock sound extract warn: " + t.getMessage());
        } finally {
            if (zf != null) try { zf.close(); } catch (Throwable ignored) {}
        }
    }

    private void loadConfig() {
        File f = new File(CFG_FILE);
        Properties p = new Properties();
        if (f.exists()) {
            try (FileInputStream fis = new FileInputStream(f)) {
                p.load(fis);
                deviceId = p.getProperty("device_id", deviceId).trim();
                clientId = p.getProperty("client_id", clientId).trim();
                otaUrl = p.getProperty("ota_url", otaUrl).trim();
                wsUrl = p.getProperty("ws_url", wsUrl).trim();
                btIdleTimeoutSec = Integer.parseInt(p.getProperty("bt_idle_timeout_sec", String.valueOf(btIdleTimeoutSec)).trim());
                String pm = p.getProperty("power_mode", powerMode).trim().toLowerCase(java.util.Locale.ROOT);
                if ("auto".equals(pm) || "ac".equals(pm) || "battery".equals(pm)) {
                    powerMode = pm;
                }
            } catch (Exception e) {
                log("Config read error: " + e);
            }
        } else {
            // Generate a fresh locally-administered MAC & UUID on first boot (no hardcoded secrets)
            Random rnd = new Random();
            byte[] mac = new byte[6];
            rnd.nextBytes(mac);
            mac[0] = (byte) ((mac[0] & 0xfe) | 0x02);
            deviceId = String.format("%02x:%02x:%02x:%02x:%02x:%02x",
                mac[0] & 0xff, mac[1] & 0xff, mac[2] & 0xff, mac[3] & 0xff, mac[4] & 0xff, mac[5] & 0xff);
            clientId = UUID.randomUUID().toString();
            p.setProperty("device_id", deviceId);
            p.setProperty("client_id", clientId);
            p.setProperty("ota_url", otaUrl);
            p.setProperty("ws_url", wsUrl);
            p.setProperty("bt_idle_timeout_sec", String.valueOf(btIdleTimeoutSec));
            p.setProperty("power_mode", powerMode);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                p.store(fos, "Lotus SE Headless Xiaozhi + BT + Battery Config");
            } catch (Exception ignored) {}
        }
    }

    private void saveConfig() {
        Properties p = new Properties();
        p.setProperty("device_id", deviceId);
        p.setProperty("client_id", clientId);
        p.setProperty("ota_url", otaUrl);
        p.setProperty("ws_url", wsUrl);
        p.setProperty("bt_idle_timeout_sec", String.valueOf(btIdleTimeoutSec));
        p.setProperty("power_mode", powerMode);
        try (FileOutputStream fos = new FileOutputStream(new File(CFG_FILE))) {
            p.store(fos, "Lotus SE Headless Xiaozhi + BT + Battery Config");
        } catch (Exception e) {
            log("Config save error: " + e);
        }
    }

    // ==================== LED CONTROL (ILedService) ====================
    private synchronized void setLedRaw(int status, int duration, int data) {
        try {
            IBinder b = ServiceManager.getService("led");
            if (b != null) {
                Parcel in = Parcel.obtain();
                Parcel out = Parcel.obtain();
                try {
                    in.writeInterfaceToken("android.os.ILedService");
                    in.writeInt(status);
                    in.writeInt(duration);
                    in.writeInt(data);
                    b.transact(1, in, out, 0);
                    out.readException();
                } finally {
                    in.recycle();
                    out.recycle();
                }
            }
        } catch (Throwable t) {
            log("LED call warn: " + t.getMessage());
        }
    }

    // led_server rejects new_status < cur_status unless reset to 0 first!
    // Also, led_server ignores LED_OFF(0) if cur_status is already 0, which would leave direct AW9523B
    // RGB writes (wake green / power-mode pulse / custom ambient) stuck on unless we zero AW9523B directly!
    private synchronized void setLed(int status, int duration, int data) {
        ledAnimGen++; // stop any custom RGB/rainbow animation first
        if (status != LED_OFF && status != LED_MARQUEE) {
            setLedRaw(LED_OFF, 0, 0);
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
        }
        if (status != LED_OFF) {
            // Clear any direct AW9523B channels (e.g. orange-yellow listening / wake green / custom RGB)
            // before handing back to led_server so leftover R/G/B channels never bleed into led_server effects!
            clearAw9523All();
        }
        setLedRaw(status, duration, data);
        if (status == LED_OFF) {
            clearAw9523All();
        }
    }

    // ==================== DIRECT AW9523B 16.7M RGB LED CONTROL ====================
    // Hardware map (reverse-engineered from aw9523_led kernel driver):
    // 5 RGB LEDs (id=0..4), ch 0=Blue, ch 1=Green, ch 2=Red, ch 3=All (0..255 PWM)
    private void writeAw9523Reg(int ledId, int ch, int val) {
        if (val < 0) val = 0;
        if (val > 255) val = 255;
        writeSysfs("/sys/class/leds/aw9523_led/reg", ledId + " " + ch + " " + val + "\n");
    }

    private void clearAw9523All() {
        synchronized (awLock) {
            for (int i = 0; i < 5; i++) {
                writeAw9523Reg(i, 3, 0);
            }
        }
    }

    private void writeAw9523All(int r, int g, int b) {
        synchronized (awLock) {
            for (int i = 0; i < 5; i++) {
                writeAw9523Reg(i, 2, r);
                writeAw9523Reg(i, 1, g);
                writeAw9523Reg(i, 0, b);
            }
        }
    }

    private synchronized void setLedRgbSolid(int r, int g, int b) {
        ledAnimGen++;
        setLedRaw(LED_OFF, 0, 0);
        try { Thread.sleep(80); } catch (InterruptedException ignored) {}
        writeAw9523All(r, g, b);
        log("AW9523B RGB solid -> (" + r + "," + g + "," + b + ")");
    }

    private void setUserAmbientOff() {
        ambientMode = AMBIENT_OFF;
        ambientR = 0; ambientG = 0; ambientB = 0;
        setLed(LED_OFF, 0, 0);
    }

    private void setUserAmbientSolid(int r, int g, int b) {
        ambientMode = AMBIENT_SOLID;
        ambientR = r; ambientG = g; ambientB = b;
        setLedRgbSolid(r, g, b);
    }

    private void setUserAmbientRainbow() {
        ambientMode = AMBIENT_RAINBOW;
        startLedRainbow();
    }

    private void setUserAmbientMarquee() {
        ambientMode = AMBIENT_MARQUEE;
        setLed(LED_MARQUEE, 0, 0);
    }

    /** Restore user's ambient light (or turn off) only if no newer LED effect took over and speaker is idle. */
    private void restoreAmbientOrOff(int expectedGen) {
        if (ledAnimGen != expectedGen) return;
        if (shuttingDown.get() || state.get() != STATE_IDLE) return;
        int mode = ambientMode;
        if (mode == AMBIENT_SOLID) {
            setLedRgbSolid(ambientR, ambientG, ambientB);
        } else if (mode == AMBIENT_RAINBOW) {
            startLedRainbow();
        } else if (mode == AMBIENT_MARQUEE) {
            setLed(LED_MARQUEE, 0, 0);
        } else {
            synchronized (this) {
                if (ledAnimGen == expectedGen) {
                    setLedRaw(LED_OFF, 0, 0);
                    clearAw9523All();
                }
            }
        }
    }

    /** Immediately return to user's ambient light (or smoothly fade out to dark) when leaving an active session. */
    private void restoreAmbientNow() {
        int mode = ambientMode;
        if (shuttingDown.get() || mode == AMBIENT_OFF) {
            setLed(LED_OFF, 0, 0);
            return;
        }
        if (mode == AMBIENT_SOLID) {
            setLedRgbSolid(ambientR, ambientG, ambientB);
        } else if (mode == AMBIENT_RAINBOW) {
            startLedRainbow();
        } else if (mode == AMBIENT_MARQUEE) {
            setLed(LED_MARQUEE, 0, 0);
        }
    }

    private void showVolumeLed(int vol) {
        setLed(LED_VOLUME, 1500, vol);
        if (ambientMode != AMBIENT_OFF) {
            final int myGen = ledAnimGen;
            new Thread(() -> {
                try { Thread.sleep(1650L); } catch (InterruptedException ignored) { return; }
                restoreAmbientOrOff(myGen);
            }, "VolAmbientRestore").start();
        }
    }

    // ---- Domain 1: Xiaozhi AI Voice (Ice-Cyan -> Sky-Cyan -> Cyan-Violet -> Violet Wave) ----
    private void startLedAiConnecting(boolean instantFlash) {
        final int myGen = ++ledAnimGen;
        if (instantFlash) {
            // Instant (<2ms) ice-cyan visual confirmation on wake-word detection
            writeAw9523All(0, 175, 210);
        }
        new Thread(() -> {
            try {
                setLedRaw(LED_OFF, 0, 0);
                Thread.sleep(70L);
                double pos = 0.0;
                while (ledAnimGen == myGen && state.get() == STATE_CONNECTING) {
                    synchronized (awLock) {
                        if (ledAnimGen != myGen || state.get() != STATE_CONNECTING) break;
                        for (int i = 0; i < 5; i++) {
                            double d = Math.abs(i - pos);
                            if (d > 2.5) d = 5.0 - d;
                            double w = Math.max(0.18, 1.0 - d * 0.42);
                            writeAw9523Reg(i, 2, 0);
                            writeAw9523Reg(i, 1, (int) Math.round(195 * w));
                            writeAw9523Reg(i, 0, (int) Math.round(225 * w));
                        }
                    }
                    pos = (pos + 0.35) % 5.0;
                    Thread.sleep(55L);
                }
            } catch (Throwable ignored) {}
        }, "LedAiConn").start();
    }

    private void setLedListening() {
        setLedRgbSolid(LISTEN_LED_R, LISTEN_LED_G, LISTEN_LED_B);
    }

    private void startLedAiThinking() {
        final int myGen = ++ledAnimGen;
        new Thread(() -> {
            try {
                setLedRaw(LED_OFF, 0, 0);
                Thread.sleep(70L);
                double phase = 0.0;
                while (ledAnimGen == myGen && state.get() == STATE_LISTENING) {
                    synchronized (awLock) {
                        if (ledAnimGen != myGen || state.get() != STATE_LISTENING) break;
                        for (int i = 0; i < 5; i++) {
                            double mix = 0.5 + 0.5 * Math.sin(phase + i * 1.256); // 2*pi/5
                            int r = (int) Math.round(115 * mix);
                            int g = (int) Math.round(145 * (1.0 - mix));
                            int b = (int) Math.round(195 * (0.65 + 0.35 * mix));
                            writeAw9523Reg(i, 2, r);
                            writeAw9523Reg(i, 1, g);
                            writeAw9523Reg(i, 0, b);
                        }
                    }
                    phase += 0.34;
                    if (phase > Math.PI * 2.0) phase -= Math.PI * 2.0;
                    Thread.sleep(55L);
                }
            } catch (Throwable ignored) {}
        }, "LedAiThink").start();
    }

    private synchronized void startLedSpeaking() {
        final int myGen = ++ledAnimGen;
        setLedRaw(LED_OFF, 0, 0);
        new Thread(() -> {
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
            double phase = 0.0;
            log("AW9523B speaking purple pulse started");
            while (ledAnimGen == myGen && state.get() == STATE_SPEAKING) {
                synchronized (awLock) {
                    if (ledAnimGen != myGen || state.get() != STATE_SPEAKING) break;
                    for (int i = 0; i < 5; i++) {
                        double wave = 0.35 + 0.65 * (0.5 + 0.5 * Math.sin(phase + i * 0.6));
                        writeAw9523Reg(i, 2, (int) Math.round(SPEAK_LED_R * wave));
                        writeAw9523Reg(i, 1, SPEAK_LED_G);
                        writeAw9523Reg(i, 0, (int) Math.round(SPEAK_LED_B * wave));
                    }
                }
                phase += 0.28;
                if (phase > Math.PI * 2.0) phase -= Math.PI * 2.0;
                try { Thread.sleep(70); } catch (InterruptedException ignored) { break; }
            }
        }, "LedSpeak").start();
    }

    // ---- Unified Transient Feedback Effects (auto-restore user ambient light when done) ----
    private void playLedBreaths(final int r, final int g, final int b, final int pulses, final int riseMs, final int holdMs, final int fallMs) {
        if (shuttingDown.get() || state.get() != STATE_IDLE) return;
        final int myGen = ++ledAnimGen;
        new Thread(() -> {
            try {
                setLedRaw(LED_OFF, 0, 0);
                Thread.sleep(60L);
                for (int p = 0; p < pulses && ledAnimGen == myGen && state.get() == STATE_IDLE; p++) {
                    int riseSteps = Math.max(1, riseMs / 40);
                    for (int s = 1; s <= riseSteps && ledAnimGen == myGen && state.get() == STATE_IDLE; s++) {
                        double k = (double) s / riseSteps;
                        writeAw9523All((int) Math.round(r * k), (int) Math.round(g * k), (int) Math.round(b * k));
                        Thread.sleep(40L);
                    }
                    if (holdMs > 0 && ledAnimGen == myGen && state.get() == STATE_IDLE) {
                        writeAw9523All(r, g, b);
                        long end = System.currentTimeMillis() + holdMs;
                        while (System.currentTimeMillis() < end && ledAnimGen == myGen && state.get() == STATE_IDLE) {
                            Thread.sleep(40L);
                        }
                    }
                    int fallSteps = Math.max(1, fallMs / 40);
                    for (int s = fallSteps - 1; s >= 0 && ledAnimGen == myGen && state.get() == STATE_IDLE; s--) {
                        double k = (double) s / fallSteps;
                        writeAw9523All((int) Math.round(r * k), (int) Math.round(g * k), (int) Math.round(b * k));
                        Thread.sleep(40L);
                    }
                    if (p + 1 < pulses && ledAnimGen == myGen && state.get() == STATE_IDLE) {
                        Thread.sleep(100L);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                restoreAmbientOrOff(myGen);
            }
        }, "LedBreath").start();
    }

    private void playLedFadeOut(final int r, final int g, final int b, final int durationMs) {
        if (shuttingDown.get() || state.get() != STATE_IDLE) return;
        final int myGen = ++ledAnimGen;
        new Thread(() -> {
            try {
                setLedRaw(LED_OFF, 0, 0);
                Thread.sleep(60L);
                int steps = Math.max(3, durationMs / 45);
                for (int s = steps; s >= 0 && ledAnimGen == myGen && state.get() == STATE_IDLE; s--) {
                    double k = (double) s / steps;
                    writeAw9523All((int) Math.round(r * k), (int) Math.round(g * k), (int) Math.round(b * k));
                    Thread.sleep(45L);
                }
            } catch (Throwable ignored) {
            } finally {
                restoreAmbientOrOff(myGen);
            }
        }, "LedFade").start();
    }

    // Domain 2: Bluetooth Speaker (Deep Sea Blue)
    private void flashLedBtPairing() { playLedBreaths(0, 65, 225, 2, 240, 120, 240); }
    private void flashLedBtConnected() { playLedBreaths(0, 70, 225, 1, 240, 760, 280); }
    private void flashLedBtOff() { playLedFadeOut(0, 55, 180, 420); }

    // Domain 3: Local Music (Mint Emerald Green)
    private void flashLedMusicPlay() {
        if (shuttingDown.get() || state.get() != STATE_IDLE) return;
        final int myGen = ++ledAnimGen;
        new Thread(() -> {
            try {
                setLedRaw(LED_OFF, 0, 0);
                Thread.sleep(60L);
                // Smooth 1-lap circular mint-green sweep across all 5 LEDs + gentle fade-out (~0.8s)
                for (int step = 0; step < 12 && ledAnimGen == myGen && state.get() == STATE_IDLE; step++) {
                    double head = (step * 5.0) / 8.0;
                    double fade = (step >= 8) ? (1.0 - (step - 7) / 5.0) : 1.0;
                    synchronized (awLock) {
                        if (ledAnimGen != myGen || state.get() != STATE_IDLE) break;
                        for (int i = 0; i < 5; i++) {
                            double dist = Math.abs(i - (head % 5.0));
                            if (dist > 2.5) dist = 5.0 - dist;
                            double w = Math.max(0.15, 1.0 - dist * 0.45) * fade;
                            writeAw9523Reg(i, 2, 0);
                            writeAw9523Reg(i, 1, (int) Math.round(190 * w));
                            writeAw9523Reg(i, 0, (int) Math.round(80 * w));
                        }
                    }
                    Thread.sleep(55L);
                }
            } catch (Throwable ignored) {
            } finally {
                restoreAmbientOrOff(myGen);
            }
        }, "LedMusicPlay").start();
    }

    private void flashLedMusicPause() { playLedFadeOut(0, 110, 45, 380); }

    // Domain 4: Wi-Fi Provisioning (White Marquee -> Emerald Double Breath)
    private void flashLedWifiOk() { playLedBreaths(0, 210, 95, 2, 220, 100, 220); }

    // Domain 5: Power & Alerts (Warm Gold / Amber / Red)
    private void flashLedPowerOn() { playLedBreaths(215, 165, 65, 1, 280, 420, 280); }
    private void flashLedPowerBattery() { playLedFadeOut(210, 95, 0, 720); }
    private void flashLedLowBattery() { playLedBreaths(210, 15, 10, 3, 280, 160, 280); }
    private void flashLedError() { playLedBreaths(220, 15, 10, 2, 120, 120, 140); }

    private void flashLedPowerOff() {
        final int myGen = ++ledAnimGen;
        ambientMode = AMBIENT_OFF;
        new Thread(() -> {
            try {
                setLedRaw(LED_OFF, 0, 0);
                Thread.sleep(60L);
                // Warm white shrinking inward (0,4 -> 1,3 -> 2 -> off) while shutdown voice plays
                writeAw9523All(180, 145, 70);
                Thread.sleep(360L);
                if (ledAnimGen != myGen) return;
                synchronized (awLock) {
                    writeAw9523Reg(0, 3, 0); writeAw9523Reg(4, 3, 0);
                    for (int i = 1; i <= 3; i++) {
                        writeAw9523Reg(i, 2, 140); writeAw9523Reg(i, 1, 110); writeAw9523Reg(i, 0, 50);
                    }
                }
                Thread.sleep(360L);
                if (ledAnimGen != myGen) return;
                synchronized (awLock) {
                    writeAw9523Reg(1, 3, 0); writeAw9523Reg(3, 3, 0);
                    writeAw9523Reg(2, 2, 100); writeAw9523Reg(2, 1, 75); writeAw9523Reg(2, 0, 30);
                }
                Thread.sleep(360L);
                if (ledAnimGen != myGen) return;
                clearAw9523All();
            } catch (Throwable ignored) {}
        }, "LedPowerOff").start();
    }

    private static int[] hsvToRgb(float h, float s, float v) {
        h = ((h % 360f) + 360f) % 360f;
        float c = v * s;
        float x = c * (1f - Math.abs((h / 60f) % 2f - 1f));
        float m = v - c;
        float r1 = 0, g1 = 0, b1 = 0;
        if (h < 60) { r1 = c; g1 = x; }
        else if (h < 120) { r1 = x; g1 = c; }
        else if (h < 180) { g1 = c; b1 = x; }
        else if (h < 240) { g1 = x; b1 = c; }
        else if (h < 300) { r1 = x; b1 = c; }
        else { r1 = c; b1 = x; }
        return new int[]{
            Math.round((r1 + m) * 255f),
            Math.round((g1 + m) * 255f),
            Math.round((b1 + m) * 255f)
        };
    }

    private synchronized void startLedRainbow() {
        final int myGen = ++ledAnimGen;
        setLedRaw(LED_OFF, 0, 0);
        new Thread(() -> {
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
            float hueBase = 0f;
            log("AW9523B RGB rainbow animation started");
            while (ledAnimGen == myGen) {
                for (int i = 0; i < 5 && ledAnimGen == myGen; i++) {
                    int[] rgb = hsvToRgb(hueBase + i * 55f, 1.0f, 0.72f);
                    writeAw9523Reg(i, 2, rgb[0]);
                    writeAw9523Reg(i, 1, rgb[1]);
                    writeAw9523Reg(i, 0, rgb[2]);
                }
                hueBase = (hueBase + 6f) % 360f;
                try { Thread.sleep(60); } catch (InterruptedException ignored) { break; }
            }
        }, "LedRainbow").start();
    }

    private String applyNamedLedColor(String color, int brightnessPct) {
        if (color == null) color = "off";
        String c = color.trim().toLowerCase(java.util.Locale.ROOT);
        if (brightnessPct < 10) brightnessPct = 10;
        if (brightnessPct > 100) brightnessPct = 100;
        double scale = brightnessPct / 100.0;
        if ("off".equals(c) || "close".equals(c)) {
            setUserAmbientOff();
            return "已关闭顶部灯环";
        } else if ("marquee".equals(c)) {
            setUserAmbientMarquee();
            return "已打开白色跑马灯";
        } else if ("rainbow".equals(c)) {
            setUserAmbientRainbow();
            return "已打开七彩彩虹流光灯效";
        } else if ("volume".equals(c)) {
            handleVolumeChanged();
            return "已显示音量灯条";
        }
        int r = 0, g = 0, b = 0;
        String label = c;
        if (c.startsWith("#") && c.length() == 7) {
            try {
                r = Integer.parseInt(c.substring(1, 3), 16);
                g = Integer.parseInt(c.substring(3, 5), 16);
                b = Integer.parseInt(c.substring(5, 7), 16);
                label = "自定义颜色 " + c.toUpperCase(java.util.Locale.ROOT);
            } catch (Throwable ignored) {}
        } else if ("red".equals(c)) { r = 255; g = 0; b = 0; label = "红色"; }
        else if ("orange".equals(c)) { r = 255; g = 75; b = 0; label = "橙色"; }
        else if ("yellow".equals(c)) { r = 255; g = 180; b = 0; label = "黄色"; }
        else if ("green".equals(c)) { r = 0; g = 255; b = 0; label = "绿色"; }
        else if ("cyan".equals(c)) { r = 0; g = 220; b = 220; label = "青色"; }
        else if ("blue".equals(c)) { r = 0; g = 0; b = 255; label = "蓝色"; }
        else if ("purple".equals(c)) { r = 180; g = 0; b = 255; label = "紫色"; }
        else if ("pink".equals(c)) { r = 255; g = 30; b = 120; label = "粉色"; }
        else if ("warm_white".equals(c) || "warm".equals(c)) { r = 255; g = 150; b = 45; label = "暖白氛围灯"; }
        else if ("white".equals(c)) { r = 220; g = 220; b = 220; label = "纯白色"; }
        else {
            setUserAmbientOff();
            return "未识别的灯光颜色: " + color;
        }
        setUserAmbientSolid((int) Math.round(r * scale), (int) Math.round(g * scale), (int) Math.round(b * scale));
        return "已将顶部灯环设置为" + label + "（亮度 " + brightnessPct + "%）";
    }

    // ==================== PORTED FEATURE 3: VOLUME LED SYNC ====================
    private void handleVolumeChanged() {
        new Thread(() -> {
            try {
                Thread.sleep(90);
                int vol = getMusicVolume();
                if (vol >= 0) {
                    showVolumeLed(vol);
                    log("Volume LED updated -> " + vol + "/10");
                }
            } catch (Throwable t) {
                log("Vol LED err: " + t.getMessage());
            }
        }, "VolLed").start();
    }

    private int getMusicVolume() {
        try {
            if (sSystemContext != null) {
                Method getSvc = sSystemContext.getClass().getMethod("getSystemService", String.class);
                AudioManager am = (AudioManager) getSvc.invoke(sSystemContext, "audio");
                if (am != null) {
                    return am.getStreamVolume(AudioManager.STREAM_MUSIC);
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private int getMaxMusicVolume() {
        try {
            if (sSystemContext != null) {
                Method getSvc = sSystemContext.getClass().getMethod("getSystemService", String.class);
                AudioManager am = (AudioManager) getSvc.invoke(sSystemContext, "audio");
                if (am != null) {
                    int m = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    if (m > 0) return m;
                }
            }
        } catch (Throwable ignored) {}
        return 10;
    }

    private int setMusicVolumePercent(int pct) {
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        int maxVol = getMaxMusicVolume();
        int idx = (int) Math.round(pct * maxVol / 100.0);
        if (pct > 0 && idx == 0) idx = 1;
        try {
            if (sSystemContext != null) {
                Method getSvc = sSystemContext.getClass().getMethod("getSystemService", String.class);
                AudioManager am = (AudioManager) getSvc.invoke(sSystemContext, "audio");
                if (am != null) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0);
                    showVolumeLed(idx);
                    log("[MCP] Volume set -> " + idx + "/" + maxVol + " (" + pct + "%)");
                    return (int) Math.round(idx * 100.0 / maxVol);
                }
            }
        } catch (Throwable t) {
            log("setMusicVolume err: " + t.getMessage());
        }
        return pct;
    }

    private void stepMusicVolume(int step) {
        try {
            if (sSystemContext != null) {
                Method getSvc = sSystemContext.getClass().getMethod("getSystemService", String.class);
                AudioManager am = (AudioManager) getSvc.invoke(sSystemContext, "audio");
                if (am != null) {
                    int maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int curV = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int nextV = Math.max(0, Math.min(maxV, curV + step));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, nextV, 0);
                    showVolumeLed(nextV);
                    log("Volume step (" + step + ") -> " + nextV + "/" + maxV);
                }
            }
        } catch (Throwable t) {
            log("stepMusicVolume err: " + t.getMessage());
        }
    }

    // ==================== SMART POWER SAVING (DEEP SLEEP + SIM-AWARE 4G + WAKELOCK) ====================
    private void writeSysfs(String path, String val) {
        try (FileOutputStream fos = new FileOutputStream(path)) {
            fos.write(val.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private void normalizeProcessScheduling() {
        // MT6739 boot/ActivityThread can leave app_process main thread at SCHED_RR prio 94,
        // which child threads (including turenproc's 17 CTC/AEC threads) inherit and preempt
        // AudioFlinger/mediaserver causing audible music glitches. Reset ourselves to SCHED_OTHER.
        try {
            String myPid = new File("/proc/self").getCanonicalFile().getName();
            if (myPid != null && myPid.matches("\\d+")) {
                execStdout("/system/bin/chrt -o -p 0 " + myPid + " 2>/dev/null || true");
            }
        } catch (Throwable ignored) {}
    }

    private void updateCpuPerformanceProfileLocked(boolean highPerf) {
        if (highPerf && !highPerfCpuActive) {
            writeSysfs("/sys/devices/system/cpu/cpu0/cpufreq/scaling_min_freq", "845000");
            highPerfCpuActive = true;
            log("[Power] CPU min_freq -> 845MHz (smooth AC/audio mode)");
        } else if (!highPerf && highPerfCpuActive) {
            writeSysfs("/sys/devices/system/cpu/cpu0/cpufreq/scaling_min_freq", "299000");
            highPerfCpuActive = false;
            log("[Power] CPU min_freq -> 299MHz (battery idle power-save)");
        }
    }

    private void updateKernelWakeLock() {
        synchronized (wakeLockSync) {
            boolean acKeepAwake = acOnline && !"battery".equals(powerMode);
            boolean activeAudio = (state.get() != STATE_IDLE)
                || (musicPlayer != null && musicPlayer.isPlaying())
                || btConnectedForPower;
            boolean need = activeAudio || wakeupActive || acKeepAwake;
            if (need && !kernelWakeLockHeld) {
                writeSysfs("/sys/power/wake_lock", "lotus_active");
                kernelWakeLockHeld = true;
                log("[Power] Kernel wakelock ACQUIRED (lotus_active)");
            } else if (!need && kernelWakeLockHeld) {
                writeSysfs("/sys/power/wake_unlock", "lotus_active");
                kernelWakeLockHeld = false;
                log("[Power] Kernel wakelock RELEASED -> eligible for Deep Sleep");
            }
            // Keep CPU floor at 845MHz whenever plugged in (AC/auto) or playing audio so MT6739 never
            // downclocks to 299MHz mid-playback; drop back to 299MHz on battery idle for Deep Sleep.
            updateCpuPerformanceProfileLocked(acKeepAwake || activeAudio);
        }
    }

    private void pulseBriefWakeLock(long ms) {
        new Thread(() -> {
            writeSysfs("/sys/power/wake_lock", "lotus_cmd");
            try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
            writeSysfs("/sys/power/wake_unlock", "lotus_cmd");
        }, "CmdWL").start();
    }

    private String execStdout(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line.trim());
                }
            }
            p.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private void sleepVirtualDisplayIfFallbackHome() {
        try {
            String awake = execStdout("dumpsys power 2>/dev/null | grep -m1 'mWakefulness='");
            if (!awake.contains("Awake")) return;
            String hold = execStdout("dumpsys window windows 2>/dev/null | grep -m1 'mHoldScreenWindow='");
            if (hold.contains("FallbackHome")) {
                Runtime.getRuntime().exec(new String[]{"/system/bin/input", "keyevent", "223"}).waitFor();
                log("[Power] Virtual display put to SLEEP (released FallbackHome screen lock)");
            }
        } catch (Throwable ignored) {}
    }

    private void enableDeepSleepKeypadWakeup() {
        try {
            // MT6739 mtk-kpd driver disables KP_EN in kpd_pdrv_suspend() whenever kpd_call_state != 2,
            // blocking MENU (voice), MUTE (BT), and VOL+/- from waking the SoC out of Linux Deep Sleep.
            // Setting kpd_call_state=2 keeps KP_EN=1 during suspend with zero side effects (SPM bit 2 R12_KP_IRQ_B is already enabled).
            String path = "/sys/bus/platform/drivers/mtk-kpd/kpd_call_state";
            if (!"2".equals(readFileLine(path))) {
                writeSysfs(path, "2");
            }
            String cur = readFileLine(path);
            log("[Power] Deep Sleep keypad wakeup armed (kpd_call_state=" + cur + ")");
        } catch (Throwable t) {
            log("[Power] enableDeepSleepKeypadWakeup warn: " + t.getMessage());
        }
    }

    private void initPowerSaving() {
        try {
            Thread.sleep(6000L);
            enableDeepSleepKeypadWakeup();
            // 1. Ensure valid 30s screen timeout (fixes Settings -> Battery crash & allows scrcpy sleep)
            execStdout("settings put system screen_off_timeout 30000");
            // 2. Restrict Airplane Mode strictly to cellular radio (NEVER touch Wi-Fi or Bluetooth)
            execStdout("settings put global airplane_mode_radios cell,wimax");

            // 3. SIM-aware 4G modem power management:
            //    On cold boot (uptime < 120s), let MT6739 RIL probe the SIM slot first;
            //    if SIM is ABSENT -> power off 4G LTE modem; if SIM is inserted -> keep 4G ON!
            double uptimeSec = 999.0;
            try {
                String up = readFileLine("/proc/uptime");
                if (!up.isEmpty()) uptimeSec = Double.parseDouble(up.split("\\s+")[0]);
            } catch (Throwable ignored) {}

            String curAirplane = execStdout("settings get global airplane_mode_on");
            if (uptimeSec < 120.0 && "1".equals(curAirplane)) {
                log("[Power] Cold boot: briefly probing SIM slot before sleeping 4G modem...");
                execStdout("settings put global airplane_mode_on 0; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false >/dev/null");
                Thread.sleep(10000L);
            } else if (uptimeSec < 30.0) {
                Thread.sleep(6000L);
            }

            String simState = execStdout("getprop gsm.sim.state");
            log("[Power] SIM state=" + (simState.isEmpty() ? "EMPTY" : simState) + " (uptime=" + (int) uptimeSec + "s)");
            boolean noSim = simState.isEmpty() || simState.equalsIgnoreCase("ABSENT") || simState.equalsIgnoreCase("UNKNOWN");
            if (noSim) {
                if (!"1".equals(execStdout("settings get global airplane_mode_on"))) {
                    boolean wasBtOn = isBtEnabled();
                    execStdout("settings put global airplane_mode_on 1; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true >/dev/null");
                    log("[Power] No SIM detected -> powered OFF 4G LTE cellular modem (Wi-Fi/BT preserved)");
                    if (wasBtOn) {
                        Thread.sleep(1500L);
                        if (!isBtEnabled()) {
                            Object adapter = getBtAdapter();
                            if (adapter != null) adapter.getClass().getMethod("enable").invoke(adapter);
                        }
                    }
                } else {
                    log("[Power] No SIM detected -> 4G LTE modem already POWER_OFF");
                }
            } else {
                if ("1".equals(execStdout("settings get global airplane_mode_on"))) {
                    execStdout("settings put global airplane_mode_on 0; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false >/dev/null");
                }
                log("[Power] SIM card detected (" + simState + ") -> keeping 4G LTE modem ON");
            }

            // 4. Ensure Wi-Fi stays enabled after boot/airplane-mode toggle (MTK WifiService can stay off on boot if airplane_mode_on=1)
            if ("1".equals(execStdout("settings get global wifi_on")) && getWifiIp().isEmpty()) {
                execStdout("svc wifi enable");
                log("[Power] Re-enabled Wi-Fi (preserving WLAN while 4G modem sleeps)");
            }

            // 4b. Reduce idle Wi-Fi / BLE standby wakeups (no open-Wi-Fi notifications, no Wi-Fi auto-wakeup,
            //     no BLE always-on scan keeping BT chip awake when BT is OFF, no mDNS multicast subscriptions)
            execStdout("settings put global wifi_networks_available_notification_on 0;"
                + " settings put global wifi_wakeup_enabled 0;"
                + " settings put global wifi_scan_always_enabled 0;"
                + " settings put global ble_scan_always_enabled 0;"
                + " settings put global wifi_suspend_optimizations_enabled 1;"
                + " stop mdnsd 2>/dev/null || true");
            log("[Power] Applied Wi-Fi/BLE standby filters (mdnsd stopped, ble_scan_always=0, suspend_opt=1)");

            // 5. Put headless virtual display to sleep so MT6739 can enter Linux Deep Sleep
            sleepVirtualDisplayIfFallbackHome();
            updateKernelWakeLock();
        } catch (Throwable t) {
            log("[Power] initPowerSaving warn: " + t.getMessage());
        }
    }

    private boolean isCellularEnabled() {
        String ap = execStdout("settings get global airplane_mode_on");
        return !"1".equals(ap);
    }

    private String getSimState() {
        String s = execStdout("getprop gsm.sim.state");
        return s.isEmpty() ? "ABSENT" : s;
    }

    private String setCellularEnabled(boolean enable) {
        try {
            execStdout("settings put global airplane_mode_radios cell,wimax");
            if (enable) {
                execStdout("settings put global airplane_mode_on 0; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false >/dev/null");
                log("[Power] 4G LTE cellular modem ENABLED");
                String sim = getSimState();
                return "已打开4G蜂窝移动网络（当前SIM卡状态: " + sim + "，若刚插卡请稍候数秒搜网）";
            } else {
                boolean wasBtOn = isBtEnabled();
                execStdout("settings put global airplane_mode_on 1; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true >/dev/null");
                log("[Power] 4G LTE cellular modem DISABLED (Wi-Fi/BT preserved)");
                if (wasBtOn) {
                    new Thread(() -> {
                        try {
                            Thread.sleep(1500L);
                            if (!isBtEnabled()) {
                                Object adapter = getBtAdapter();
                                if (adapter != null) adapter.getClass().getMethod("enable").invoke(adapter);
                            }
                        } catch (Throwable ignored) {}
                    }, "BtKeepOn").start();
                }
                return "已关闭4G蜂窝基带省电（Wi-Fi 和蓝牙保持正常开启）";
            }
        } catch (Throwable t) {
            log("setCellularEnabled err: " + t);
            return "切换4G网络失败: " + t.getMessage();
        }
    }

    private void handleReboot() {
        if (!shuttingDown.compareAndSet(false, true)) return;
        new Thread(() -> {
            log("REBOOT requested!");
            try {
                startMusicAfterTts = false;
                resumeMusicAfterSession = false;
                stopSession(false);
                stopTurenProc();
                if (musicPlayer != null) musicPlayer.stop();
                flashLedPowerOff();
                playSoundFile("shutdown.mp3", new double[]{783.99, 659.25, 523.25}, 120);
                Thread.sleep(2000);
            } catch (Throwable ignored) {}
            try {
                IBinder b = ServiceManager.getService("power");
                if (b != null) {
                    Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
                    Object pm = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                    if (pm != null) {
                        try {
                            pm.getClass().getMethod("rebootWTWD", boolean.class, String.class, boolean.class)
                                .invoke(pm, false, "userrequested", false);
                            Thread.sleep(3000);
                        } catch (NoSuchMethodException e) {
                            pm.getClass().getMethod("reboot", boolean.class, String.class, boolean.class)
                                .invoke(pm, false, "userrequested", false);
                            Thread.sleep(3000);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                Runtime.getRuntime().exec(new String[]{"/system/bin/setprop", "sys.powerctl", "reboot"}).waitFor();
                Thread.sleep(2000);
            } catch (Throwable ignored) {}
            try {
                Runtime.getRuntime().exec(new String[]{"/system/bin/reboot"});
            } catch (Throwable ignored) {}
        }, "Reboot").start();
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "");
    }

    private String getWifiIp() {
        try {
            java.net.NetworkInterface ni = java.net.NetworkInterface.getByName("wlan0");
            if (ni != null) {
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String unescapeWpaSsid(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(raw.length());
        int n = raw.length();
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < n) {
                char nx = raw.charAt(i + 1);
                if (nx == 'x' && i + 3 < n) {
                    try {
                        int b = Integer.parseInt(raw.substring(i + 2, i + 4), 16);
                        bos.write(b);
                        i += 3;
                        continue;
                    } catch (Throwable ignored) {}
                } else if (nx == '\\' || nx == '"') {
                    bos.write((byte) nx);
                    i++;
                    continue;
                }
            }
            byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            bos.write(utf8, 0, utf8.length);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private String getWifiSsid() {
        try {
            String out = execStdout("wpa_cli -i wlan0 status 2>/dev/null");
            if (out != null) {
                for (String line : out.split("\n")) {
                    if (line.startsWith("ssid=")) {
                        return unescapeWpaSsid(line.substring(5).trim());
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private String scanWifiJson() {
        try {
            execStdout("svc wifi enable 2>/dev/null || true");
            execStdout("wpa_cli -i wlan0 scan 2>/dev/null || true");
            try { Thread.sleep(2600L); } catch (InterruptedException ignored) {}
            String out = execStdout("wpa_cli -i wlan0 scan_results 2>/dev/null");
            java.util.LinkedHashMap<String, int[]> bestMeta = new java.util.LinkedHashMap<>();
            java.util.HashMap<String, String> bestSec = new java.util.HashMap<>();
            if (out != null) {
                String[] lines = out.split("\n");
                for (int i = 1; i < lines.length; i++) {
                    String[] cols = lines[i].split("\t", 5);
                    if (cols.length < 5) continue;
                    String ssid = unescapeWpaSsid(cols[4].trim());
                    if (ssid.isEmpty()) continue;
                    int freq = 0, rssi = -100;
                    try { freq = Integer.parseInt(cols[1].trim()); } catch (Throwable ignored) {}
                    try { rssi = Integer.parseInt(cols[2].trim()); } catch (Throwable ignored) {}
                    String flags = cols[3];
                    String sec = (flags.contains("WPA2") || flags.contains("RSN")) ? "WPA2"
                        : (flags.contains("WPA") ? "WPA" : (flags.contains("WEP") ? "WEP" : "OPEN"));
                    int[] prev = bestMeta.get(ssid);
                    if (prev == null || rssi > prev[0]) {
                        bestMeta.put(ssid, new int[]{rssi, freq});
                        bestSec.put(ssid, sec);
                    }
                }
            }
            java.util.List<String> ssids = new java.util.ArrayList<>(bestMeta.keySet());
            java.util.Collections.sort(ssids, (a, b) -> Integer.compare(bestMeta.get(b)[0], bestMeta.get(a)[0]));
            StringBuilder sb = new StringBuilder("[");
            int count = 0;
            for (String s : ssids) {
                if (count >= 20) break;
                if (count > 0) sb.append(",");
                int[] meta = bestMeta.get(s);
                sb.append("{\"ssid\":\"").append(jsonEsc(s))
                  .append("\",\"rssi\":").append(meta[0])
                  .append(",\"freq\":").append(meta[1])
                  .append(",\"sec\":\"").append(bestSec.get(s)).append("\"}");
                count++;
            }
            sb.append("]");
            return sb.toString();
        } catch (Throwable t) {
            log("scanWifiJson err: " + t.getMessage());
            return "[]";
        }
    }

    private void ensureBleServiceStarted() {
        new Thread(() -> {
            try {
                execStdout("am start-foreground-service -n com.lotus.home/.BleConfigService >/dev/null 2>&1 || am startservice -n com.lotus.home/.BleConfigService >/dev/null 2>&1");
            } catch (Throwable ignored) {}
        }, "StartBleSvc").start();
    }

    private String buildStatusJson() {
        int maxV = getMaxMusicVolume();
        int curV = getMusicVolume();
        int volPct = (curV >= 0) ? (int) Math.round(curV * 100.0 / maxV) : 50;
        boolean btOn = isBtEnabled();
        boolean btConn = btOn && isBtA2dpConnected();
        String btDev = btConn ? getConnectedBtDeviceName() : "";
        if (btDev == null) btDev = "";
        boolean cellOn = isCellularEnabled();
        String sim = getSimState();
        String cap = readFileLine("/sys/class/power_supply/battery/capacity");
        String batSt = readFileLine("/sys/class/power_supply/battery/status");
        int batPct = 0;
        try { if (!cap.isEmpty()) batPct = Integer.parseInt(cap); } catch (Throwable ignored) {}
        String wifiIp = getWifiIp();
        String wifiSsid = getWifiSsid();
        boolean tf = (musicPlayer != null && musicPlayer.isTfMounted());
        String mState = (musicPlayer != null) ? musicPlayer.getStateString() : "stopped";
        String mTitle = (musicPlayer != null) ? musicPlayer.getCurrentTitle() : "";
        String mMode = (musicPlayer != null) ? musicPlayer.getPlayMode() : "order";
        return "{"
            + "\"xz_state\":" + state.get() + ","
            + "\"vol\":" + curV + ",\"vol_max\":" + maxV + ",\"vol_pct\":" + volPct + ","
            + "\"bt_on\":" + btOn + ",\"bt_conn\":" + btConn + ",\"bt_dev\":\"" + jsonEsc(btDev) + "\","
            + "\"bt_sleep_min\":" + (btIdleTimeoutSec / 60) + ","
            + "\"cell_on\":" + cellOn + ",\"sim_state\":\"" + jsonEsc(sim) + "\","
            + "\"wifi_ip\":\"" + jsonEsc(wifiIp) + "\","
            + "\"wifi_ssid\":\"" + jsonEsc(wifiSsid) + "\","
            + "\"bat_pct\":" + batPct + ",\"bat_status\":\"" + jsonEsc(batSt) + "\","
            + "\"ac_online\":" + acOnline + ","
            + "\"power_mode\":\"" + jsonEsc(powerMode) + "\","
            + "\"wakeup_active\":" + wakeupActive + ","
            + "\"wake_word\":\"小智小智\","
            + "\"tf_mounted\":" + tf + ","
            + "\"music_state\":\"" + jsonEsc(mState) + "\","
            + "\"music_title\":\"" + jsonEsc(mTitle) + "\","
            + "\"music_mode\":\"" + jsonEsc(mMode) + "\","
            + "\"device_id\":\"" + jsonEsc(deviceId) + "\","
            + "\"ws_url\":\"" + jsonEsc(wsUrl) + "\","
            + "\"ota_url\":\"" + jsonEsc(otaUrl) + "\","
            + "\"activation_code\":\"" + jsonEsc(lastActivationCode) + "\""
            + "}";
    }

    // ==================== POWER-KEY SAFE SHUTDOWN (PORTED FROM AD107 PowerKey) ====================
    private void handleShutdown() {
        if (!shuttingDown.compareAndSet(false, true)) return;
        new Thread(() -> {
            log("SHUTDOWN requested by POWER hold (2.5s)!");
            try {
                startMusicAfterTts = false;
                resumeMusicAfterSession = false;
                stopSession(false);
                stopTurenProc();
                if (musicPlayer != null) musicPlayer.stop();
                flashLedPowerOff();
                // Play stock shutdown voice/chime and wait for it to finish cleanly
                playSoundFile("shutdown.mp3", new double[]{783.99, 659.25, 523.25}, 120);
                Thread.sleep(2100);
                setLed(LED_OFF, 0, 0);
            } catch (Throwable ignored) {}

            // 1. Official WTWD IPowerManager.shutdownWTWD(false, "", false)
            try {
                IBinder b = ServiceManager.getService("power");
                if (b != null) {
                    Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
                    Object pm = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                    if (pm != null) {
                        try {
                            pm.getClass().getMethod("shutdownWTWD", boolean.class, String.class, boolean.class)
                                .invoke(pm, false, "userrequested", false);
                            log("Called IPowerManager.shutdownWTWD()");
                            Thread.sleep(3000);
                        } catch (NoSuchMethodException e) {
                            pm.getClass().getMethod("shutdown", boolean.class, String.class, boolean.class)
                                .invoke(pm, false, "userrequested", false);
                            log("Called IPowerManager.shutdown()");
                            Thread.sleep(3000);
                        }
                    }
                }
            } catch (Throwable t) {
                log("IPowerManager shutdown warn: " + t);
            }

            // 2. Fallback: Android init sys.powerctl shutdown & reboot -p
            try {
                log("Fallback: setprop sys.powerctl shutdown");
                Runtime.getRuntime().exec(new String[]{"/system/bin/setprop", "sys.powerctl", "shutdown"}).waitFor();
                Thread.sleep(2000);
            } catch (Throwable ignored) {}
            try {
                Runtime.getRuntime().exec(new String[]{"/system/bin/reboot", "-p"});
            } catch (Throwable ignored) {}
        }, "Shutdown").start();
    }

    // ==================== PORTED FEATURE 1: INDEPENDENT BLUETOOTH + A2DP SINK + IDLE SLEEP ====================
    private void setBtMute(boolean mute) {
        String val = mute ? "true" : "false";
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            sp.getMethod("set", String.class, String.class).invoke(null, "persist.sys.bt.is.mute", val);
            log("BT A2DP mute -> " + val);
        } catch (Throwable t) {
            try {
                Runtime.getRuntime().exec(new String[]{"/system/bin/setprop", "persist.sys.bt.is.mute", val});
            } catch (Throwable ignored) {}
        }
    }

    private Object getBtAdapter() {
        try {
            Class<?> cls = Class.forName("android.bluetooth.BluetoothAdapter");
            return cls.getMethod("getDefaultAdapter").invoke(null);
        } catch (Throwable t) {
            log("getBtAdapter err: " + t);
            return null;
        }
    }

    private boolean isBtEnabled() {
        try {
            Object adapter = getBtAdapter();
            if (adapter == null) return false;
            return Boolean.TRUE.equals(adapter.getClass().getMethod("isEnabled").invoke(adapter));
        } catch (Throwable t) {
            return false;
        }
    }

    private int verifyA2dpSinkFromDumpsys() {
        synchronized (a2dpVerifyLock) {
            long now = System.currentTimeMillis();
            if ((now - lastA2dpVerifyMs) < 4000L) {
                return lastA2dpVerifiedState;
            }
            int realState = 0;
            String realAddr = null;
            try {
                String out = execStdout("dumpsys bluetooth_manager 2>/dev/null | grep -A 8 'Profile: A2dpSinkService'");
                if (!out.isEmpty()) {
                    boolean stateConnected = false;
                    boolean stateDisconnected = false;
                    for (String raw : out.split("\n")) {
                        String line = raw.trim();
                        if (line.startsWith("mCurrentDevice:")) {
                            String addr = line.substring("mCurrentDevice:".length()).trim();
                            if (!addr.isEmpty() && !"null".equalsIgnoreCase(addr)) {
                                realAddr = addr;
                            }
                        } else if (line.contains("A2dpSinkStateMachine")) {
                            if (line.contains("state=Connected")) stateConnected = true;
                            else if (line.contains("state=Disconnected")) stateDisconnected = true;
                        }
                    }
                    if (stateConnected || (realAddr != null && !stateDisconnected)) {
                        realState = 2;
                    } else {
                        realState = 0;
                        realAddr = null;
                    }
                }
            } catch (Throwable ignored) {}
            lastA2dpVerifyMs = now;
            lastA2dpVerifiedState = realState;
            lastA2dpVerifiedAddr = realAddr;
            if (realState == 0) {
                if (!loggedStuckA2dpState) {
                    log("[BT] Ignored stale getProfileConnectionState(11)=2 (A2dpSinkStateMachine is Disconnected)");
                    loggedStuckA2dpState = true;
                }
            } else {
                loggedStuckA2dpState = false;
            }
            return realState;
        }
    }

    private int getA2dpSinkConnectionState() {
        try {
            Object adapter = getBtAdapter();
            if (adapter == null) return 0;
            // BluetoothProfile.A2DP_SINK = 11 (direct IBluetooth Binder call, ~0.1ms)
            Object res = adapter.getClass().getMethod("getProfileConnectionState", int.class).invoke(adapter, 11);
            int st = (res instanceof Integer) ? (Integer) res : 0;
            if (st == 0) {
                synchronized (a2dpVerifyLock) {
                    lastA2dpVerifyMs = 0;
                    lastA2dpVerifiedState = 0;
                    lastA2dpVerifiedAddr = null;
                    loggedStuckA2dpState = false;
                }
                return 0;
            }
            if (st == 2) {
                // Android 8.1 MTK AdapterProperties can get stuck returning 2 after an A2DP supervision timeout (reason=8)
                // even though A2dpSinkStateMachine is Disconnected -> cross-check ground truth (4s cached)
                return verifyA2dpSinkFromDumpsys();
            }
            return st;
        } catch (Throwable ignored) {}
        return 0;
    }

    private String getConnectedBtDeviceAddr() {
        if (getA2dpSinkConnectionState() != 2) return null;
        synchronized (a2dpVerifyLock) {
            if (lastA2dpVerifiedAddr != null && !lastA2dpVerifiedAddr.isEmpty()) {
                return lastA2dpVerifiedAddr;
            }
        }
        return null;
    }

    private void setBtSrcPriority(String addr, int prio) {
        if (addr == null || addr.isEmpty()) return;
        try {
            Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                "settings put global bluetooth_a2dp_src_priority_" + addr + " " + prio}).waitFor();
            log("BT priority[" + addr + "] -> " + prio);
        } catch (Throwable ignored) {}
    }

    private String getConnectedBtDeviceName() {
        String addr = getConnectedBtDeviceAddr();
        if (addr == null) return null;
        Set<BluetoothDevice> bonded = getBondedBtDevices();
        if (bonded != null) {
            for (BluetoothDevice d : bonded) {
                if (d != null && addr.equalsIgnoreCase(d.getAddress())) {
                    String n = d.getName();
                    return (n != null && !n.isEmpty()) ? n : addr;
                }
            }
        }
        return addr;
    }

    @SuppressWarnings("unchecked")
    private Set<BluetoothDevice> getBondedBtDevices() {
        try {
            Object adapter = getBtAdapter();
            if (adapter != null) {
                return (Set<BluetoothDevice>) adapter.getClass().getMethod("getBondedDevices").invoke(adapter);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void startBtEventPoller() {
        new Thread(() -> {
            boolean prevEnabled = isBtEnabled();
            int prevConnState = prevEnabled ? getA2dpSinkConnectionState() : 0;
            btConnectedForPower = (prevConnState == 2);
            Set<String> knownBonded = new HashSet<>();
            if (prevEnabled) {
                Set<BluetoothDevice> initBonded = getBondedBtDevices();
                if (initBonded != null) {
                    for (BluetoothDevice d : initBonded) {
                        if (d != null && d.getAddress() != null) knownBonded.add(d.getAddress());
                    }
                }
            }
            while (true) {
                try {
                    Thread.sleep(prevEnabled ? 2500L : 5000L);
                    boolean curEnabled = isBtEnabled();
                    if (curEnabled && !prevEnabled) {
                        log("BT poller: OFF -> ON");
                        setBtMute(state.get() != STATE_IDLE);
                        setBtDiscoverable();
                        Set<BluetoothDevice> b = getBondedBtDevices();
                        knownBonded.clear();
                        if (b != null) {
                            for (BluetoothDevice d : b) {
                                if (d != null && d.getAddress() != null) knownBonded.add(d.getAddress());
                            }
                        }
                        prevConnState = getA2dpSinkConnectionState();
                    } else if (!curEnabled && prevEnabled) {
                        log("BT poller: ON -> OFF");
                        prevConnState = 0;
                        btDisconnectedSinceMs = 0;
                    }
                    prevEnabled = curEnabled;
                    if (!curEnabled) continue;

                    int curConnState = getA2dpSinkConnectionState();

                    // 1. Detect newly bonded device: if another old device is occupying the single A2DP Sink slot,
                    //    reset BT cleanly with enableNoAutoConnect so the newly paired device can connect immediately!
                    Set<BluetoothDevice> bonded = getBondedBtDevices();
                    if (bonded != null) {
                        Set<String> curAddrs = new HashSet<>();
                        boolean newlyBonded = false;
                        for (BluetoothDevice d : bonded) {
                            if (d == null || d.getAddress() == null) continue;
                            String addr = d.getAddress();
                            curAddrs.add(addr);
                            if (!knownBonded.contains(addr)) {
                                log("New BT device bonded: " + d.getName() + " [" + addr + "]");
                                newlyBonded = true;
                            }
                        }
                        knownBonded = curAddrs;
                        if (newlyBonded && curConnState == 2) {
                            log("Another device occupies A2DP Sink -> resetting BT with enableNoAutoConnect for new device");
                            disconnectBluetooth(false);
                            continue;
                        }
                    }

                    // 2. Detect A2DP Sink connection / disconnection transitions -> play stock voice prompt!
                    if (curConnState == 2 && prevConnState != 2) {
                        String devName = getConnectedBtDeviceName();
                        log("A2DP Sink CONNECTED: " + (devName != null ? devName : "device"));
                        btDisconnectedSinceMs = 0;
                        btConnectedForPower = true;
                        updateKernelWakeLock();
                        if (state.get() == STATE_IDLE && !turenPausedForSession
                                && shouldEnableWakeup(acOnline) && (!wakeupActive || !isTurenAlive())) {
                            new Thread(() -> applyWakeupDesired(true, false), "BtWakeStart").start();
                        }
                        if (state.get() == STATE_IDLE) {
                            setBtMute(false);
                            flashLedBtConnected();
                        }
                        playSoundFile("bt_connect_success.mp3", new double[]{587.33, 880.0}, 100);
                    } else if (curConnState == 0 && prevConnState == 2) {
                        log("A2DP Sink DISCONNECTED");
                        btDisconnectedSinceMs = System.currentTimeMillis();
                        btConnectedForPower = false;
                        updateKernelWakeLock();
                        if (!isPluggedOrForcedAc(acOnline) && !btReducedForBattery && isBtEnabled()) {
                            new Thread(this::setBtConnectableOnly, "BtBatterySave").start();
                        }
                        if (System.currentTimeMillis() > suppressNextDisconnectSoundUntilMs && isBtEnabled()) {
                            playSoundFile("bt_disconnect.mp3", new double[]{659.25, 440.0}, 100);
                        }
                    }
                    prevConnState = curConnState;

                    // 3. Wall-clock BT idle auto-sleep check (runs on every 2.5s poller tick instead of
                    //    waiting for HealthMonitor's 60s monotonic sleep which freezes during Deep Sleep)
                    checkBtIdleAutoSleep();
                } catch (Throwable t) {
                    log("BT poller warn: " + t.getMessage());
                }
            }
        }, "BtPoller").start();
    }

    private boolean isBtA2dpConnected() {
        return getA2dpSinkConnectionState() == 2;
    }

    private void setBtDiscoverable() {
        try {
            Object adapter = getBtAdapter();
            if (adapter == null) return;
            try {
                Method tmo = adapter.getClass().getMethod("setDiscoverableTimeout", int.class);
                tmo.invoke(adapter, 0);
            } catch (Throwable ignored) {}
            // SCAN_MODE_CONNECTABLE_DISCOVERABLE = 23, duration = 0 (always while ON)
            Method m = adapter.getClass().getMethod("setScanMode", int.class, int.class);
            m.invoke(adapter, 23, 0);
            btReducedForBattery = false;
            log("BT scanMode -> CONNECTABLE_DISCOVERABLE (timeout=0)");
        } catch (Throwable t) {
            log("setScanMode warn: " + t.getMessage());
        }
    }

    private void setBtConnectableOnly() {
        try {
            Object adapter = getBtAdapter();
            if (adapter == null) return;
            // SCAN_MODE_CONNECTABLE = 21: stops continuous Inquiry Scan in battery mode while keeping paired devices connectable
            Method m = adapter.getClass().getMethod("setScanMode", int.class, int.class);
            m.invoke(adapter, 21, 0);
            btReducedForBattery = true;
            log("BT scanMode -> CONNECTABLE (battery power-saving; paired devices can still connect)");
        } catch (Throwable t) {
            log("setBtConnectableOnly warn: " + t.getMessage());
        }
    }

    private void checkBtIdleAutoSleep() {
        synchronized (btIdleSleepLock) {
            if (btIdleTimeoutSec > 0 && isBtEnabled() && !isPluggedOrForcedAc(acOnline)) {
                if (isBtA2dpConnected()) {
                    btDisconnectedSinceMs = 0;
                } else {
                    long now = System.currentTimeMillis();
                    if (btDisconnectedSinceMs == 0) {
                        btDisconnectedSinceMs = now;
                        if (!btReducedForBattery) {
                            new Thread(this::setBtConnectableOnly, "BtBatterySave").start();
                        }
                    } else if ((now - btDisconnectedSinceMs) >= btIdleTimeoutSec * 1000L) {
                        long idleSec = (now - btDisconnectedSinceMs) / 1000L;
                        log("BT idle for " + idleSec + "s (limit=" + btIdleTimeoutSec + "s) in battery mode -> auto-sleeping BT");
                        btDisconnectedSinceMs = 0;
                        btAutoSleptInBatteryMode = true;
                        btReducedForBattery = false;
                        pulseBriefWakeLock(3000L);
                        disableBluetooth(false);
                    }
                }
            } else {
                btDisconnectedSinceMs = 0;
                if (btConnectedForPower && (!isBtEnabled() || !isBtA2dpConnected())) {
                    btConnectedForPower = false;
                    updateKernelWakeLock();
                }
            }
        }
    }

    private void makeBtDiscoverableIfOn() {
        try {
            Thread.sleep(3000);
            setBtMute(false);
            if (!isBtEnabled()) {
                Object adapter = getBtAdapter();
                if (adapter != null) {
                    adapter.getClass().getMethod("enable").invoke(adapter);
                    for (int i = 0; i < 20; i++) {
                        Thread.sleep(250);
                        if (isBtEnabled()) break;
                    }
                }
            }
            if (isBtEnabled()) {
                setBtDiscoverable();
                btDisconnectedSinceMs = System.currentTimeMillis();
                ensureBleServiceStarted();
            }
            // Clear boot marquee LED cleanly (PowerModeWatcher flashes warm-gold breath when AC ready)
            if (state.get() == STATE_IDLE) {
                restoreAmbientNow();
            }
        } catch (Throwable ignored) {}
    }

    private void ensureBleConfigService() {
        try {
            execStdout("dumpsys deviceidle whitelist +com.lotus.home >/dev/null 2>&1; am start-foreground-service -n com.lotus.home/.BleConfigService >/dev/null 2>&1");
        } catch (Throwable ignored) {}
    }

    private void enableBluetooth(boolean playPrompt) {
        new Thread(() -> {
            try {
                Object adapter = getBtAdapter();
                if (adapter == null) return;
                if (playPrompt) {
                    playSoundFile("bt_open.mp3", new double[]{523.25, 659.25, 783.99}, 110);
                }
                setBtMute(state.get() != STATE_IDLE);
                if (!isBtEnabled()) {
                    adapter.getClass().getMethod("enable").invoke(adapter);
                    log("BT enabling...");
                    for (int i = 0; i < 25; i++) {
                        Thread.sleep(200);
                        if (isBtEnabled()) break;
                    }
                }
                ensureBleConfigService();
                setBtDiscoverable();
                btAutoSleptInBatteryMode = false;
                btDisconnectedSinceMs = System.currentTimeMillis();
                ensureBleServiceStarted();
                if (state.get() == STATE_IDLE) {
                    flashLedBtPairing();
                }
                log("BT enabled & discoverable");
            } catch (Throwable t) {
                log("enableBluetooth err: " + t);
            }
        }, "BtOn").start();
    }

    private void disableBluetooth(boolean playPrompt) {
        new Thread(() -> {
            try {
                Object adapter = getBtAdapter();
                if (adapter == null) return;
                suppressNextDisconnectSoundUntilMs = System.currentTimeMillis() + 4000;
                if (playPrompt) {
                    btAutoSleptInBatteryMode = false;
                    btReducedForBattery = false;
                    playSoundFile("bt_close.mp3", new double[]{783.99, 523.25}, 110);
                    Thread.sleep(120);
                }
                adapter.getClass().getMethod("disable").invoke(adapter);
                btDisconnectedSinceMs = 0;
                if (state.get() == STATE_IDLE && playPrompt) {
                    flashLedBtOff();
                }
                log("BT disabled");
            } catch (Throwable t) {
                log("disableBluetooth err: " + t);
            }
        }, "BtOff").start();
    }

    private void disconnectBluetooth(boolean playPrompt) {
        new Thread(() -> {
            try {
                Object adapter = getBtAdapter();
                if (adapter == null) return;
                final String oldAddr = getConnectedBtDeviceAddr();
                boolean wasConn = (oldAddr != null) || isBtA2dpConnected();
                if (playPrompt) {
                    if (wasConn) {
                        playSoundFile("bt_disconnect.mp3", new double[]{659.25, 440.0}, 110);
                    } else {
                        playSoundFile("bt_open.mp3", new double[]{523.25, 659.25, 783.99}, 110);
                    }
                }
                suppressNextDisconnectSoundUntilMs = System.currentTimeMillis() + 6000;
                // Temporarily block old device from immediately stealing back the single A2DP Sink slot for 25s
                if (oldAddr != null) {
                    setBtSrcPriority(oldAddr, 0);
                    new Thread(() -> {
                        try { Thread.sleep(25000L); } catch (InterruptedException ignored) {}
                        setBtSrcPriority(oldAddr, 100);
                    }, "BtPrioRestore").start();
                }
                if (isBtEnabled()) {
                    adapter.getClass().getMethod("disable").invoke(adapter);
                    for (int i = 0; i < 20 && isBtEnabled(); i++) {
                        Thread.sleep(200);
                    }
                    Thread.sleep(300);
                }
                adapter.getClass().getMethod("enable").invoke(adapter);
                for (int i = 0; i < 25 && !isBtEnabled(); i++) {
                    Thread.sleep(200);
                }
                setBtDiscoverable();
                btAutoSleptInBatteryMode = false;
                setBtMute(state.get() != STATE_IDLE);
                btDisconnectedSinceMs = System.currentTimeMillis();
                if (state.get() == STATE_IDLE) {
                    flashLedBtPairing();
                }
                log("BT disconnected old=" + oldAddr + " & discoverable (25s switch window)");
            } catch (Throwable t) {
                log("disconnectBluetooth err: " + t);
            }
        }, "BtDisc").start();
    }

    // ==================== PORTED FEATURE 2: BATTERY & BT IDLE MONITOR ====================
    private String readFileLine(String path) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(path), StandardCharsets.UTF_8))) {
            String s = br.readLine();
            return s != null ? s.trim() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private void startHealthMonitor() {
        new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(60_000L);

                    // 1. Battery low check
                    String capStr = readFileLine("/sys/class/power_supply/battery/capacity");
                    String status = readFileLine("/sys/class/power_supply/battery/status");
                    if (!capStr.isEmpty()) {
                        int cap = Integer.parseInt(capStr);
                        boolean charging = "Charging".equalsIgnoreCase(status) || "Full".equalsIgnoreCase(status);
                        if (charging) {
                            lastWarnedBatteryLevel = 100;
                        } else if (cap <= 15) {
                            int bucket = (cap <= 5) ? 5 : (cap <= 10 ? 10 : 15);
                            if (bucket < lastWarnedBatteryLevel) {
                                lastWarnedBatteryLevel = bucket;
                                log("LOW BATTERY WARNING: " + cap + "% (" + status + ")");
                                if (state.get() == STATE_IDLE) {
                                    flashLedLowBattery();
                                }
                                playSoundFile("low_battery.mp3", new double[]{880.0, 0.0, 880.0, 0.0, 660.0}, 120);
                            }
                        }
                    }

                    // 2. BT idle auto-sleep check (paused when plugged-in / wakeupActive; active in battery mode)
                    checkBtIdleAutoSleep();

                    // 3. Keep plugged-in CPU min_freq floor intact in case MTK perfserv resets it
                    if (acOnline && !"battery".equals(powerMode)) {
                        String curMin = readFileLine("/sys/devices/system/cpu/cpu0/cpufreq/scaling_min_freq");
                        if (!"845000".equals(curMin)) {
                            writeSysfs("/sys/devices/system/cpu/cpu0/cpufreq/scaling_min_freq", "845000");
                        }
                    }

                    // 4. Re-sleep headless FallbackHome virtual display if it stayed awake
                    sleepVirtualDisplayIfFallbackHome();
                } catch (Throwable t) {
                    log("HealthMonitor warn: " + t.getMessage());
                }
            }
        }, "HealthMonitor").start();
    }

    // ==================== DUAL POWER MODE & OFFLINE WAKE-WORD ENGINE (turenproc) ====================
    private boolean readExternalPowerOnline() {
        return "1".equals(readFileLine("/sys/class/power_supply/usb/online"))
            || "1".equals(readFileLine("/sys/class/power_supply/ac/online"));
    }

    private boolean isPluggedOrForcedAc(boolean externalPower) {
        return "ac".equals(powerMode) || ("auto".equals(powerMode) && externalPower);
    }

    private boolean isActiveAudioForWakeup() {
        return (musicPlayer != null && musicPlayer.isPlaying()) || btConnectedForPower;
    }

    private boolean shouldEnableWakeup(boolean externalPower) {
        if ("ac".equals(powerMode)) return true;
        if ("battery".equals(powerMode)) return false;
        // In auto mode, keep hands-free 「小智小智」 active whenever plugged in OR playing audio
        // (while music/BT audio is active, SoC already holds lotus_active wakelock; stops cleanly once idle!)
        return externalPower || isActiveAudioForWakeup();
    }

    private void restoreBtForAcMode() {
        this.btDisconnectedSinceMs = 0; // pause BT auto-sleep while plugged-in/AC mode
        if (btAutoSleptInBatteryMode && !isBtEnabled()) {
            btAutoSleptInBatteryMode = false;
            btReducedForBattery = false;
            log("[PowerMode] Plugged in -> restoring auto-slept Bluetooth");
            enableBluetooth(false);
        } else if (btReducedForBattery && isBtEnabled()) {
            btReducedForBattery = false;
            new Thread(this::setBtDiscoverable, "BtRestoreDisc").start();
        }
    }

    private String setPowerMode(String mode) {
        if (mode == null) mode = "auto";
        String m = mode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"auto".equals(m) && !"ac".equals(m) && !"battery".equals(m)) {
            return "未知供电模式: " + mode + "（仅支持 auto/ac/battery）";
        }
        powerMode = m;
        saveConfig();
        boolean ext = readExternalPowerOnline();
        acOnline = ext;
        final boolean want = shouldEnableWakeup(ext);
        log("[PowerMode] User set power_mode=" + m + " (acOnline=" + ext + " -> wakeup=" + want + ")");
        new Thread(() -> applyWakeupDesired(want, true), "PowerModeApply").start();
        if ("ac".equals(m)) return "已切换为常开语音唤醒模式（小智小智随时待命，不自动休眠）";
        if ("battery".equals(m)) return "已切换为电池省电模式（关闭常驻语音唤醒，仅保留按键唤醒与深度休眠）";
        return "已切换为自动双模式（插电或播歌时自动开启「小智小智」语音唤醒，拔电空闲自动切回深度省电）";
    }

    private void startPowerModeWatcher() {
        new Thread(() -> {
            // Brief startup delay so boot finishes cleanly before probing power/turenproc
            try { Thread.sleep(2500L); } catch (InterruptedException ignored) {}
            long unplugSinceMs = 0;
            boolean prevAcMode = false;
            boolean pendingUnplugLed = false;
            while (!shuttingDown.get()) {
                try {
                    boolean ext = readExternalPowerOnline();
                    boolean extChanged = (ext != acOnline);
                    acOnline = ext;
                    boolean curAcMode = isPluggedOrForcedAc(ext);
                    if (curAcMode != prevAcMode) {
                        if (!curAcMode && prevAcMode) {
                            pendingUnplugLed = true;
                        } else if (curAcMode) {
                            pendingUnplugLed = false;
                            restoreBtForAcMode();
                        }
                        prevAcMode = curAcMode;
                    }
                    if (extChanged) {
                        updateKernelWakeLock();
                    }
                    boolean want = shouldEnableWakeup(ext);
                    if (want) {
                        unplugSinceMs = 0;
                        if (state.get() == STATE_IDLE && !turenPausedForSession && (!wakeupActive || !isTurenAlive())) {
                            applyWakeupDesired(true, curAcMode);
                        }
                    } else {
                        if (wakeupActive) {
                            long now = System.currentTimeMillis();
                            if (unplugSinceMs == 0) {
                                unplugSinceMs = now;
                                log("[PowerMode] " + (pendingUnplugLed ? "Unplugged/battery" : "Battery playback idle")
                                    + " -> 5s debounce before stopping wake-word engine");
                            } else if ((now - unplugSinceMs) >= 5000L && state.get() == STATE_IDLE) {
                                boolean doFlash = pendingUnplugLed;
                                pendingUnplugLed = false;
                                applyWakeupDesired(false, doFlash);
                                unplugSinceMs = 0;
                            }
                        } else {
                            unplugSinceMs = 0;
                            pendingUnplugLed = false;
                        }
                    }
                } catch (Throwable t) {
                    log("[PowerMode] watcher warn: " + t.getMessage());
                }
                try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
            }
        }, "PowerModeWatcher").start();
    }

    private boolean isTurenAlive() {
        Process p = this.turenProc;
        if (p == null) return false;
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException alive) {
            return true;
        }
    }

    private void applyWakeupDesired(boolean enable, boolean flashLed) {
        boolean transitionedOn = false;
        boolean transitionedOff = false;
        synchronized (turenLock) {
            if (shuttingDown.get()) enable = false;
            boolean wasActive = this.wakeupActive;
            if (enable) {
                if (wakeupActive && isTurenAlive()) return;
                if (flashLed && !wasActive) {
                    // Defer warm white-gold "ready" breath until turenproc finishes loading CTC model,
                    // binds 30201, and warms up AEC (~3.5-4.0s) instead of flashing 4.5s too early!
                    this.pendingWakeReadyLed = true;
                }
                startTurenProcLocked();
                transitionedOn = !wasActive && this.wakeupActive;
                if (!transitionedOn) this.pendingWakeReadyLed = false;
            } else {
                this.pendingWakeReadyLed = false;
                if (!wakeupActive && turenProc == null) return;
                stopTurenProcLocked();
                transitionedOff = wasActive && !this.wakeupActive;
            }
        }
        if (flashLed && transitionedOff) {
            // Warm amber slow fade-out (~0.8s): entering battery power-saving / deep sleep mode
            flashLedPowerBattery();
        }
    }

    private void prepareTurenBindMounts() {
        // Non-destructive bind-mount of tuned 「小智小智」 configs onto /system/workdir_asr_cn/ (zero /system flash writes!)
        // Key fixes verified against libturen.so (R2AsrParser::searchAndAddDetWord):
        //   - max.delay: MUST stay 500 (stock). Lowering to 150 drops valid wakes during music/AEC batching delay!
        //   - vt.energy.big.than.left: 1.0 (stock default 1.5 drops valid wakes when music elevates leftEnergy!)
        //   - min.energy: 5000 -> 1500, min.score: -5.0 -> -6.6, keyprons: -1.8 -> -2.6 (tuned for generic 436-syllable CTC model)
        String script =
            "mkdir -p " + BASE_DIR + "/asr_cn; "
            + "umount /system/workdir_asr_cn/ctc.ad107.cfg 2>/dev/null || true; "
            + "if ! grep -q 'vt.energy.big.than.left=1.0' " + BASE_DIR + "/asr_cn/word.xiaozhixiaozhi.cfg 2>/dev/null "
            + "   || ! grep -q 'max.delay=500' " + BASE_DIR + "/asr_cn/word.xiaozhixiaozhi.cfg 2>/dev/null; then "
            + "  umount /system/workdir_asr_cn/word.xiaohexiaohe.cfg 2>/dev/null || true; "
            + "  SRC=/system/workdir_asr_cn/word.xiaohexiaohe.cfg; "
            + "  [ -f " + BASE_DIR + "/asr_cn/word.xiaohexiaohe.orig.cfg ] && SRC=" + BASE_DIR + "/asr_cn/word.xiaohexiaohe.orig.cfg; "
            + "  sed -e 's/小荷小荷/小智小智/g' -e 's/xiao he xiao he/xiao zhi xiao zhi/g' "
            + "      -e 's/min.energy=5000/min.energy=1500/g' -e 's/min.energy=2200/min.energy=1500/g' "
            + "      -e 's/min.score=-5.0/min.score=-6.6/g' -e 's/min.score=-6.2/min.score=-6.6/g' "
            + "      -e 's/block.score.avg=4.2/block.score.avg=3.6/g' -e 's/block.score.min=2.7/block.score.min=2.2/g' "
            + "      -e 's/max.delay=150/max.delay=500/g' "
            + "    \"$SRC\" > " + BASE_DIR + "/asr_cn/word.xiaozhixiaozhi.cfg; "
            + "  grep -q 'vt.energy.big.than.left=' " + BASE_DIR + "/asr_cn/word.xiaozhixiaozhi.cfg "
            + "    || printf '\\nvt.energy.big.than.left=1.0\\n' >> " + BASE_DIR + "/asr_cn/word.xiaozhixiaozhi.cfg; "
            + "fi; "
            + "if ! grep -q 'xiao zhi xiao zhi|-2.6' " + BASE_DIR + "/asr_cn/rasr.emb.ad107.ini 2>/dev/null; then "
            + "  umount /system/workdir_asr_cn/rasr.emb.ad107.ini 2>/dev/null || true; "
            + "  sed -e 's/xiao he xiao he|-1.8/xiao zhi xiao zhi|-2.6/g' "
            + "      -e 's/xiao zhi xiao zhi|-2.2/xiao zhi xiao zhi|-2.6/g' "
            + "    /system/workdir_asr_cn/rasr.emb.ad107.ini > " + BASE_DIR + "/asr_cn/rasr.emb.ad107.ini; "
            + "fi; "
            + "mount | grep -q 'word.xiaohexiaohe.cfg' || mount -o bind " + BASE_DIR + "/asr_cn/word.xiaozhixiaozhi.cfg /system/workdir_asr_cn/word.xiaohexiaohe.cfg; "
            + "mount | grep -q 'rasr.emb.ad107.ini' || mount -o bind " + BASE_DIR + "/asr_cn/rasr.emb.ad107.ini /system/workdir_asr_cn/rasr.emb.ad107.ini; ";
        execStdout(script);
    }

    /**
     * MT6739 Linux Deep Sleep resets the Audio AFE hardware domain (AUDIO_TOP_CON0 PDN_22M/PDN_APLL_TUNER,
     * AFE_APLL1_TUNER_CFG=0, AFE_HD_ENGEN_ENABLE=0), while Linux CCF keeps clk enable_count=1 and never
     * re-writes the APLL1 hardware registers. Without APLL1 24.576MHz clock, the Lattice iCE40UP5K 4-mic
     * FPGA loses its TDM sync clock and both turenproc and tinycap_wd freeze on "buffer not find channel_num".
     * Restoring only the APLL1 bits via /sys/kernel/debug/mtksocaudio recovers the 4-mic array instantaneously.
     */
    private boolean ensureAfeApll1Clock(boolean force) {
        try {
            File dbg = new File("/sys/kernel/debug/mtksocaudio");
            if (!dbg.exists()) return false;
            long topCon0 = -1, engen = -1, tuner = -1;
            try (BufferedReader br = new BufferedReader(new java.io.FileReader(dbg))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("AUDIO_TOP_CON0 = 0x")) {
                        topCon0 = Long.parseLong(line.substring("AUDIO_TOP_CON0 = 0x".length()).trim(), 16);
                    } else if (line.startsWith("AFE_HD_ENGEN_ENABLE = 0x")) {
                        engen = Long.parseLong(line.substring("AFE_HD_ENGEN_ENABLE = 0x".length()).trim(), 16);
                    } else if (line.startsWith("AFE_APLL1_TUNER_CFG = 0x")) {
                        tuner = Long.parseLong(line.substring("AFE_APLL1_TUNER_CFG = 0x".length()).trim(), 16);
                    }
                }
            }
            if (topCon0 < 0 || engen < 0 || tuner < 0) return false;
            boolean needTop = (topCon0 & 0x01080000L) != 0; // bit24 PDN_22M, bit19 PDN_APLL_TUNER
            boolean needEngen = (engen & 0x2L) == 0;          // bit1 APLL1 24.576MHz ENGEN
            boolean needTuner = (tuner & 0x1L) == 0;          // bit0 APLL1 tuner enable
            // NEVER overwrite live AFE APLL1 registers when all 3 hardware bits are already enabled:
            // clobbering AFE_APLL1_TUNER_CFG (0x3f0) while MediaPlayer/AudioTrack is playing causes an audible glitch!
            if (!needTop && !needEngen && !needTuner) return false;

            long newTop = topCon0 & ~0x01080000L;
            long newEngen = engen | 0x2L;
            // Note: mt_soc_debug_write calls strsep(&buf, " ,") 5 times -> comma+space delimiter is required!
            if (needTop) {
                writeSysfs("/sys/kernel/debug/mtksocaudio", "Setafereg, 0x0, 0x" + Long.toHexString(newTop));
            }
            if (needTuner) {
                writeSysfs("/sys/kernel/debug/mtksocaudio", "Setafereg, 0x3f0, 0x39400435");
            }
            if (needEngen) {
                writeSysfs("/sys/kernel/debug/mtksocaudio", "Setafereg, 0xdd0, 0x" + Long.toHexString(newEngen));
            }
            log("[Audio] Restored MT6739 AFE APLL1 clock after Deep Sleep (top=0x"
                + Long.toHexString(topCon0) + "->0x" + Long.toHexString(newTop)
                + " engen=0x" + Long.toHexString(engen) + "->0x" + Long.toHexString(newEngen)
                + " tuner=0x" + Long.toHexString(tuner) + ")");
            return true;
        } catch (Throwable t) {
            log("[Audio] ensureAfeApll1Clock warn: " + t.getMessage());
            return false;
        }
    }

    /** Query turenproc RPC port 30300 getVoiceEnergy (cmd 0x0f). Returns -1f on RPC error, 0.0f if mic frozen. */
    private float queryTurenVoiceEnergy() {
        java.net.Socket s = null;
        try {
            s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 30300), 1500);
            s.setSoTimeout(1500);
            OutputStream os = s.getOutputStream();
            os.write(new byte[1024]); // R2Server::readHeadBlock 1024-byte handshake
            byte[] req = new byte[12];
            // payload_len=8, magic=0x12345678, cmd=0x0f (getVoiceEnergy)
            req[0] = 8;
            req[4] = 0x78; req[5] = 0x56; req[6] = 0x34; req[7] = 0x12;
            req[8] = 0x0f;
            os.write(req);
            os.flush();
            java.io.InputStream is = s.getInputStream();
            byte[] hdr = new byte[4];
            int off = 0;
            while (off < 4) {
                int r = is.read(hdr, off, 4 - off);
                if (r <= 0) return -1f;
                off += r;
            }
            int len = (hdr[0] & 0xff) | ((hdr[1] & 0xff) << 8) | ((hdr[2] & 0xff) << 16) | (hdr[3] << 24);
            if (len < 8 || len > 64) return -1f;
            byte[] body = new byte[len];
            off = 0;
            while (off < len) {
                int r = is.read(body, off, len - off);
                if (r <= 0) return -1f;
                off += r;
            }
            int bits = (body[4] & 0xff) | ((body[5] & 0xff) << 8) | ((body[6] & 0xff) << 16) | (body[7] << 24);
            return Float.intBitsToFloat(bits);
        } catch (Throwable ignored) {
            return -1f;
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private void startTurenProcLocked() {
        try {
            log("[WakeWord] Starting turenproc (offline 4-mic 「小智小智」 + hardware AEC)...");
            execStdout("killall turenproc 2>/dev/null || true");
            prepareTurenBindMounts();
            ensureAfeApll1Clock(false);

            // Launch turenproc under SCHED_OTHER + nice 5 so its 4-mic CTC neural threads NEVER preempt
            // AudioFlinger / MediaPlayer / Bluetooth A2DP audio playback (zero playback stutters!).
            Process p = new ProcessBuilder("/system/bin/sh", "-c",
                "exec /system/bin/chrt -o 0 /system/bin/nice -n 5 /system/bin/turenproc 30000 AD107 >/dev/null 2>&1").start();
            this.turenProc = p;
            this.wakeupActive = true;
            boolean acMode = isPluggedOrForcedAc(acOnline);
            updateKernelWakeLock();
            if (acMode) {
                restoreBtForAcMode();
            }

            // Start TCP port 30201 (Awake Event Server: 1024-byte handshake + 12-byte struct) listener
            final Process pRef = p;
            new Thread(() -> turenAwakeListenerLoop(pRef), "TurenAwake").start();
            log("[WakeWord] turenproc started -> hands-free 「小智小智」 active ("
                + (acMode ? "plugged-in/AC mode" : "battery audio playback mode") + ")");
        } catch (Throwable t) {
            log("[WakeWord] startTurenProc err: " + t);
            this.wakeupActive = false;
            updateKernelWakeLock();
        }
    }

    private void stopTurenProc() {
        synchronized (turenLock) {
            stopTurenProcLocked();
        }
    }

    private boolean suspendTurenForSession() {
        boolean wasRunning;
        synchronized (turenLock) {
            turenPausedForSession = true;
            wasRunning = (this.turenProc != null) || this.wakeupActive;
            java.net.Socket s = this.turenAwakeSock;
            this.turenAwakeSock = null;
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
            Process p = this.turenProc;
            this.turenProc = null;
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
            if (wasRunning) {
                // Fast release of /dev/snd/pcmC0D1c so studio-clean tinycap_wd TDM capture has exclusive access
                execStdout("killall -9 turenproc 2>/dev/null || true");
            }
        }
        if (wasRunning) {
            try { Thread.sleep(30L); } catch (InterruptedException ignored) {}
        }
        return wasRunning;
    }

    private void resumeTurenAfterSessionAsync() {
        new Thread(() -> {
            try { Thread.sleep(500L); } catch (InterruptedException ignored) {}
            synchronized (turenLock) {
                turenPausedForSession = false;
                if (shuttingDown.get() || state.get() != STATE_IDLE) return;
                boolean ext = readExternalPowerOnline();
                acOnline = ext;
                if (shouldEnableWakeup(ext)) {
                    startTurenProcLocked();
                } else {
                    wakeupActive = false;
                    updateKernelWakeLock();
                }
            }
        }, "TurenResume").start();
    }

    private void stopTurenProcLocked() {
        log("[WakeWord] Stopping turenproc -> entering Battery Power-Saving Mode");
        this.wakeupActive = false;
        this.turenPausedForSession = false;
        java.net.Socket s = this.turenAwakeSock;
        this.turenAwakeSock = null;
        if (s != null) try { s.close(); } catch (Throwable ignored) {}
        Process p = this.turenProc;
        this.turenProc = null;
        if (p != null) try { p.destroy(); } catch (Throwable ignored) {}
        execStdout("killall -9 turenproc 2>/dev/null || true");
        // Immediately drop BT Inquiry Scan (DISCOVERABLE -> CONNECTABLE) & start wall-clock idle timer if no A2DP device is connected
        if (isBtEnabled() && !isBtA2dpConnected()) {
            this.btDisconnectedSinceMs = System.currentTimeMillis();
            new Thread(this::setBtConnectableOnly, "BtBatterySave").start();
        }
        updateKernelWakeLock();
    }

    private void turenAwakeListenerLoop(Process expectedProc) {
        // Fast-poll TCP port 30201 instead of a blind 3.2s sleep so wake-word attaches the instant turenproc binds!
        try { Thread.sleep(1500L); } catch (InterruptedException ignored) {}
        byte[] handshake = new byte[1024];
        byte[] pkt = new byte[12];
        while (wakeupActive && !shuttingDown.get() && this.turenProc == expectedProc) {
            java.net.Socket sock = null;
            try {
                sock = new java.net.Socket();
                sock.connect(new java.net.InetSocketAddress("127.0.0.1", 30201), 1000);
                sock.setTcpNoDelay(true);
                this.turenAwakeSock = sock;
                OutputStream os = sock.getOutputStream();
                os.write(handshake);
                os.flush();
                java.io.InputStream is = sock.getInputStream();
                log("[WakeWord] Connected to turenproc Awake Server (127.0.0.1:30201) OK");
                // Post-start audio pipeline health check: ensure AFE APLL1 24.576MHz clock is live
                // after Linux Deep Sleep (recovers frozen mic_array in <100ms without restarting turenproc!)
                new Thread(() -> {
                    try {
                        Thread.sleep(1500L);
                        if (!wakeupActive || shuttingDown.get() || this.turenProc != expectedProc) return;
                        boolean restored = ensureAfeApll1Clock(false);
                        float energy = queryTurenVoiceEnergy();
                        if (energy == 0.0f) {
                            boolean clockWasDead = restored || ensureAfeApll1Clock(false);
                            if (clockWasDead) {
                                log("[WakeWord] Post-start audio energy=0.0 after Deep Sleep clock restore -> re-checking...");
                                Thread.sleep(1800L);
                                if (!wakeupActive || shuttingDown.get() || this.turenProc != expectedProc) return;
                                energy = queryTurenVoiceEnergy();
                                if (energy == 0.0f) {
                                    log("[WakeWord] Audio energy still 0.0 after APLL1 restore -> restarting turenproc");
                                    execStdout("killall -9 turenproc 2>/dev/null || true");
                                    return;
                                } else {
                                    log("[WakeWord] Audio pipeline recovered OK (energy=" + String.format("%.4f", energy) + ")");
                                }
                            } else {
                                // AFE APLL1 clock is already healthy; energy=0.0 is normal in a quiet room or during AEC-cancelled music!
                                log("[WakeWord] Audio clock healthy (energy=0.0, quiet/AEC)");
                            }
                        } else if (energy > 0.0f) {
                            log("[WakeWord] Audio pipeline healthy (energy=" + String.format("%.4f", energy) + ")");
                        }
                        if (pendingWakeReadyLed) {
                            pendingWakeReadyLed = false;
                            if (state.get() == STATE_IDLE && !shuttingDown.get()) {
                                flashLedPowerOn();
                            }
                        }
                    } catch (Throwable ignored) {}
                }, "TurenHealth").start();
                while (wakeupActive && !shuttingDown.get() && this.turenProc == expectedProc) {
                    int off = 0;
                    while (off < 12) {
                        int r = is.read(pkt, off, 12 - off);
                        if (r <= 0) throw new java.io.EOFException("30201 EOF");
                        off += r;
                    }
                    int magic = (pkt[0] & 0xff) | ((pkt[1] & 0xff) << 8) | ((pkt[2] & 0xff) << 16) | (pkt[3] << 24);
                    int st = (pkt[4] & 0xff) | ((pkt[5] & 0xff) << 8) | ((pkt[6] & 0xff) << 16) | (pkt[7] << 24);
                    int angle = (pkt[8] & 0xff) | ((pkt[9] & 0xff) << 8) | ((pkt[10] & 0xff) << 16) | (pkt[11] << 24);
                    if (magic == 1 && st == 0) {
                        onWakeWordDetected(angle);
                    }
                }
            } catch (Throwable t) {
                if (wakeupActive && !shuttingDown.get() && this.turenProc == expectedProc) {
                    try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
                }
            } finally {
                if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
                if (this.turenAwakeSock == sock) this.turenAwakeSock = null;
            }
        }
        log("[WakeWord] Awake listener exited");
    }

    private void onWakeWordDetected(int angle) {
        if (shuttingDown.get()) return;
        long now = System.currentTimeMillis();
        if (now - lastWakeTriggerMs < 1800L) return;
        lastWakeTriggerMs = now;
        int cur = state.get();
        log("[WakeWord] 「小智小智」 detected! angle=" + angle + "° (state=" + cur + ")");
        if (cur == STATE_IDLE) {
            // Instant (<2ms) ice-cyan ring directly on AW9523B (unified AI wake color!)
            ledAnimGen++;
            writeAw9523All(0, 175, 210);
            startSessionAsync(true);
        } else if (cur == STATE_SPEAKING) {
            // Barge-in! Interrupt Xiaozhi TTS and immediately listen again
            log("[WakeWord] Barge-in during TTS -> abort & listen");
            handleToggle();
        }
    }

    // ==================== AUDIO VOICE PROMPTS & TONES (SPEAKER MEDIA STREAM) ====================
    private void playSoundFile(String filename, double[] fallbackFreqs, int fallbackMs) {
        new Thread(() -> {
            File f = new File(BASE_DIR + "/sounds/" + filename);
            if (!f.exists()) {
                playTone(fallbackFreqs, fallbackMs);
                return;
            }
            FileInputStream fis = null;
            MediaPlayer mp = null;
            try {
                synchronized (promptLock) {
                    if (activePromptPlayer != null) {
                        try { activePromptPlayer.stop(); } catch (Throwable ignored) {}
                        try { activePromptPlayer.release(); } catch (Throwable ignored) {}
                        activePromptPlayer = null;
                    }
                    mp = new MediaPlayer();
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
                    fis = new FileInputStream(f);
                    mp.setDataSource(fis.getFD());
                    mp.prepare();
                    activePromptPlayer = mp;
                    int dur = mp.getDuration();
                    mp.start();
                    log("playSoundFile: " + filename + " (" + dur + "ms)");
                    try { fis.close(); } catch (Throwable ignored) {}
                    fis = null;
                    final MediaPlayer mpRef = mp;
                    final long waitMs = (dur > 0 ? dur : 2500) + 450L;
                    new Thread(() -> {
                        try {
                            Thread.sleep(waitMs);
                        } catch (InterruptedException ignored) {}
                        synchronized (promptLock) {
                            if (activePromptPlayer == mpRef) {
                                activePromptPlayer = null;
                            }
                        }
                        try { mpRef.stop(); } catch (Throwable ignored) {}
                        try { mpRef.release(); } catch (Throwable ignored) {}
                    }, "PromptReaper").start();
                }
            } catch (Throwable e) {
                log("playSoundFile(" + filename + ") err: " + e + " -> fallback tone");
                if (fis != null) try { fis.close(); } catch (Throwable ignored) {}
                if (mp != null) try { mp.release(); } catch (Throwable ignored) {}
                playTone(fallbackFreqs, fallbackMs);
            }
        }, "PromptPlay").start();
    }

    private void playSoundFileSync(String filename, double[] fallbackFreqs, int fallbackMs) {
        File f = new File(BASE_DIR + "/sounds/" + filename);
        if (!f.exists()) {
            playToneSync(fallbackFreqs, fallbackMs);
            return;
        }
        FileInputStream fis = null;
        MediaPlayer mp = null;
        try {
            synchronized (promptLock) {
                if (activePromptPlayer != null) {
                    try { activePromptPlayer.stop(); } catch (Throwable ignored) {}
                    try { activePromptPlayer.release(); } catch (Throwable ignored) {}
                    activePromptPlayer = null;
                }
                mp = new MediaPlayer();
                mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
                fis = new FileInputStream(f);
                mp.setDataSource(fis.getFD());
                mp.prepare();
                activePromptPlayer = mp;
                int dur = mp.getDuration();
                mp.start();
                log("playSoundFileSync: " + filename + " (" + dur + "ms)");
                try { fis.close(); } catch (Throwable ignored) {}
                fis = null;
                long waitMs = (dur > 0 ? Math.min(dur, 1800) : 700) + 120L;
                try { Thread.sleep(waitMs); } catch (InterruptedException ignored) {}
                if (activePromptPlayer == mp) activePromptPlayer = null;
                try { mp.stop(); } catch (Throwable ignored) {}
                try { mp.release(); } catch (Throwable ignored) {}
            }
        } catch (Throwable e) {
            log("playSoundFileSync(" + filename + ") err: " + e + " -> fallback tone");
            if (fis != null) try { fis.close(); } catch (Throwable ignored) {}
            if (mp != null) try { mp.release(); } catch (Throwable ignored) {}
            playToneSync(fallbackFreqs, fallbackMs);
        }
    }

    private void playTone(double[] freqs, int noteMs) {
        new Thread(() -> {
            AudioTrack t = null;
            try {
                int rate = 16000;
                int leadSilence = rate * 120 / 1000; // 120ms PA speaker amp wake-up margin
                int tailSilence = rate * 80 / 1000;
                int noteSamples = rate * noteMs / 1000;
                int totalSamples = leadSilence + noteSamples * freqs.length + tailSilence;
                short[] pcm = new short[totalSamples];
                for (int n = 0; n < freqs.length; n++) {
                    double freq = freqs[n];
                    double phase = 0;
                    int base = leadSilence + n * noteSamples;
                    for (int i = 0; i < noteSamples; i++) {
                        if (freq > 0) {
                            double env = Math.sin(Math.PI * i / noteSamples);
                            phase += 2.0 * Math.PI * freq / rate;
                            pcm[base + i] = (short) (Math.sin(phase) * 20000.0 * env);
                        }
                    }
                }
                int bufBytes = Math.max(totalSamples * 2,
                    AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT));
                t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
                t.play();
                int w = t.write(pcm, 0, pcm.length);
                Thread.sleep((long) noteMs * freqs.length + 420);
                log("playTone wrote=" + w + " samples");
            } catch (Throwable e) {
                log("playTone err: " + e);
            } finally {
                if (t != null) {
                    try { t.stop(); } catch (Throwable ignored) {}
                    try { t.release(); } catch (Throwable ignored) {}
                }
            }
        }, "Tone").start();
    }

    // ==================== CONTROL SOCKET ====================
    private void serveControlSocket() {
        while (true) {
            try (LocalServerSocket server = new LocalServerSocket(CTL_SOCK)) {
                while (true) {
                    try (LocalSocket client = server.accept();
                         BufferedReader br = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))) {
                        String cmd = br.readLine();
                        if (cmd != null) {
                            cmd = cmd.trim();
                            if ("STATUS".equalsIgnoreCase(cmd)) {
                                String json = buildStatusJson() + "\n";
                                OutputStream os = client.getOutputStream();
                                os.write(json.getBytes(StandardCharsets.UTF_8));
                                os.flush();
                                continue;
                            } else if ("WIFI_SCAN".equalsIgnoreCase(cmd)) {
                                pulseBriefWakeLock(6000L);
                                String json = scanWifiJson() + "\n";
                                OutputStream os = client.getOutputStream();
                                os.write(json.getBytes(StandardCharsets.UTF_8));
                                os.flush();
                                continue;
                            } else if ("OTA_REFRESH".equalsIgnoreCase(cmd)) {
                                pulseBriefWakeLock(8000L);
                                fetchOtaToken();
                                String json = "{\"ok\":true,\"activation_code\":\"" + jsonEsc(lastActivationCode)
                                    + "\",\"ws_url\":\"" + jsonEsc(wsUrl) + "\",\"ota_url\":\"" + jsonEsc(otaUrl) + "\"}\n";
                                OutputStream os = client.getOutputStream();
                                os.write(json.getBytes(StandardCharsets.UTF_8));
                                os.flush();
                                continue;
                            }
                            pulseBriefWakeLock(4000L);
                            log("CMD: " + cmd + " (state=" + state.get() + ")");
                            if ("TOGGLE".equalsIgnoreCase(cmd)) {
                                handleToggle();
                            } else if ("STOP".equalsIgnoreCase(cmd)) {
                                stopSession(true);
                            } else if ("START".equalsIgnoreCase(cmd)) {
                                if (state.get() == STATE_IDLE) startSessionAsync();
                            } else if ("BT_WAKE".equalsIgnoreCase(cmd)) {
                                btAutoSleptInBatteryMode = false;
                                if (!isBtEnabled()) {
                                    enableBluetooth(true);
                                } else {
                                    setBtDiscoverable();
                                    setBtMute(state.get() != STATE_IDLE);
                                    btDisconnectedSinceMs = System.currentTimeMillis();
                                    new Thread(this::ensureBleConfigService, "BleRevive").start();
                                    if (!isBtA2dpConnected()) {
                                        playSoundFile("bt_open.mp3", new double[]{523.25, 659.25, 783.99}, 110);
                                    } else {
                                        playTone(new double[]{659.25, 880.0}, 90);
                                    }
                                }
                            } else if ("BT_TOGGLE".equalsIgnoreCase(cmd)) {
                                if (isBtEnabled()) disableBluetooth(true); else enableBluetooth(true);
                            } else if ("BT_DISCONNECT".equalsIgnoreCase(cmd)) {
                                disconnectBluetooth(true);
                            } else if ("CELL_ON".equalsIgnoreCase(cmd)) {
                                new Thread(() -> setCellularEnabled(true), "CellOn").start();
                            } else if ("CELL_OFF".equalsIgnoreCase(cmd)) {
                                new Thread(() -> setCellularEnabled(false), "CellOff").start();
                            } else if ("CELL_TOGGLE".equalsIgnoreCase(cmd)) {
                                new Thread(() -> setCellularEnabled(!isCellularEnabled()), "CellToggle").start();
                            } else if (cmd.toUpperCase(java.util.Locale.ROOT).startsWith("POWER_MODE ")) {
                                String m = cmd.substring("POWER_MODE ".length()).trim();
                                new Thread(() -> setPowerMode(m), "PowerModeCmd").start();
                            } else if ("VOL".equalsIgnoreCase(cmd)) {
                                handleVolumeChanged();
                            } else if ("VOL_UP".equalsIgnoreCase(cmd)) {
                                stepMusicVolume(1);
                            } else if ("VOL_DOWN".equalsIgnoreCase(cmd)) {
                                stepMusicVolume(-1);
                            } else if (cmd.toUpperCase(java.util.Locale.ROOT).startsWith("VOL_SET ")) {
                                try {
                                    int pct = Integer.parseInt(cmd.substring("VOL_SET ".length()).trim());
                                    setMusicVolumePercent(pct);
                                } catch (Throwable ignored) {}
                            } else if (cmd.toUpperCase(java.util.Locale.ROOT).startsWith("BT_SLEEP ")) {
                                try {
                                    int mins = Integer.parseInt(cmd.substring("BT_SLEEP ".length()).trim());
                                    if (mins < 0) mins = 0;
                                    if (mins > 120) mins = 120;
                                    btIdleTimeoutSec = mins * 60;
                                    saveConfig();
                                    log("CMD BT_SLEEP -> " + mins + " min");
                                } catch (Throwable ignored) {}
                            } else if (cmd.toUpperCase(java.util.Locale.ROOT).startsWith("CONFIG_SET_WS ")) {
                                String u = cmd.substring("CONFIG_SET_WS ".length()).trim();
                                if (!u.isEmpty()) {
                                    wsUrl = u;
                                    saveConfig();
                                    log("CMD CONFIG_SET_WS -> " + wsUrl);
                                }
                            } else if (cmd.toUpperCase(java.util.Locale.ROOT).startsWith("CONFIG_SET_OTA ")) {
                                String u = cmd.substring("CONFIG_SET_OTA ".length()).trim();
                                if (!u.isEmpty()) {
                                    otaUrl = u;
                                    saveConfig();
                                    log("CMD CONFIG_SET_OTA -> " + otaUrl);
                                    new Thread(this::fetchOtaToken, "OtaRefresh").start();
                                }
                            } else if (cmd.toUpperCase(java.util.Locale.ROOT).startsWith("WIFI_PROMPT ")) {
                                String kind = cmd.substring("WIFI_PROMPT ".length()).trim().toLowerCase(java.util.Locale.ROOT);
                                if ("connecting".equals(kind)) {
                                    if (state.get() == STATE_IDLE) setLed(LED_MARQUEE, 0, 0);
                                    playSoundFile("net_connecting.mp3", new double[]{523.25, 659.25}, 100);
                                } else if ("ok".equals(kind)) {
                                    if (state.get() == STATE_IDLE) flashLedWifiOk();
                                    playSoundFile("bt_connect_net_success.mp3", new double[]{523.25, 659.25, 783.99}, 100);
                                    new Thread(this::fetchOtaToken, "PostWifiOta").start();
                                } else if ("fail".equals(kind)) {
                                    if (state.get() == STATE_IDLE) flashLedError();
                                    playSoundFile("net_problem.mp3", new double[]{440.0, 330.0}, 120);
                                }
                            } else if ("LED_OFF".equalsIgnoreCase(cmd)) {
                                setUserAmbientOff();
                            } else if ("LED_BLUE".equalsIgnoreCase(cmd)) {
                                setUserAmbientSolid(0, 0, 220);
                            } else if ("LED_MARQUEE".equalsIgnoreCase(cmd)) {
                                setUserAmbientMarquee();
                            } else if ("LED_RAINBOW".equalsIgnoreCase(cmd)) {
                                setUserAmbientRainbow();
                            } else if (cmd.toUpperCase(java.util.Locale.ROOT).startsWith("LED_RGB ")) {
                                String[] ps = cmd.trim().split("\\s+");
                                if (ps.length >= 4) {
                                    try {
                                        setUserAmbientSolid(Integer.parseInt(ps[1]), Integer.parseInt(ps[2]), Integer.parseInt(ps[3]));
                                    } catch (Throwable ignored) {}
                                }
                            } else if ("SHUTDOWN".equalsIgnoreCase(cmd)) {
                                handleShutdown();
                            } else if ("REBOOT".equalsIgnoreCase(cmd)) {
                                handleReboot();
                            } else if ("MUSIC_TOGGLE".equalsIgnoreCase(cmd)) {
                                String r = musicPlayer.togglePlayPause();
                                log("CMD MUSIC_TOGGLE -> " + r);
                                if (r.startsWith("PAUSED")) {
                                    playTone(new double[]{660.0, 440.0}, 70);
                                    if (state.get() == STATE_IDLE) flashLedMusicPause();
                                } else if (r.startsWith("EMPTY")) {
                                    if (state.get() == STATE_IDLE) flashLedError();
                                    playTone(new double[]{440.0, 330.0}, 90);
                                } else {
                                    if (state.get() == STATE_IDLE) flashLedMusicPlay();
                                }
                            } else if ("MUSIC_PLAY".equalsIgnoreCase(cmd)) {
                                String r = musicPlayer.preparePlay("all", "", null);
                                log("CMD MUSIC_PLAY -> " + r);
                                if (musicPlayer.hasPreparedOrPaused()) {
                                    musicPlayer.startPreparedOrCurrent();
                                    if (state.get() == STATE_IDLE) flashLedMusicPlay();
                                } else if (state.get() == STATE_IDLE) {
                                    flashLedError();
                                }
                            } else if ("MUSIC_NEXT".equalsIgnoreCase(cmd)) {
                                if (musicPlayer.isActive()) {
                                    String r = musicPlayer.prepareNext();
                                    log("CMD MUSIC_NEXT -> " + r);
                                    if (musicPlayer.hasPreparedOrPaused()) musicPlayer.startPreparedOrCurrent();
                                    if (state.get() == STATE_IDLE) flashLedMusicPlay();
                                } else {
                                    stepMusicVolume(1);
                                }
                            } else if ("MUSIC_PREV".equalsIgnoreCase(cmd)) {
                                if (musicPlayer.isActive()) {
                                    String r = musicPlayer.preparePrev();
                                    log("CMD MUSIC_PREV -> " + r);
                                    if (musicPlayer.hasPreparedOrPaused()) musicPlayer.startPreparedOrCurrent();
                                    if (state.get() == STATE_IDLE) flashLedMusicPlay();
                                } else {
                                    stepMusicVolume(-1);
                                }
                            } else if ("MUSIC_MODE".equalsIgnoreCase(cmd)) {
                                log("CMD MUSIC_MODE -> " + musicPlayer.cycleMode());
                            } else if ("MUSIC_STOP".equalsIgnoreCase(cmd)) {
                                String r = musicPlayer.stop();
                                log("CMD MUSIC_STOP -> " + r);
                                playTone(new double[]{780.0, 520.0}, 80);
                                if (state.get() == STATE_IDLE) flashLedMusicPause();
                            } else if ("CHIME".equalsIgnoreCase(cmd)) {
                                playTone(new double[]{660.0, 990.0}, 100);
                            }
                        }
                    } catch (Throwable e) {
                        log("Client error: " + e.getMessage());
                    }
                }
            } catch (Throwable e) {
                log("Control socket error: " + e.getMessage());
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            }
        }
    }

    // ==================== XIAOZHI VOICE SESSION ====================
    private void playToneSync(double[] freqs, int noteMs) {
        AudioTrack t = null;
        try {
            int rate = 16000;
            // 220ms lead-in silence wakes MT6739 Class-D speaker PA amp so crisp chimes are NEVER swallowed!
            int leadSamples = rate * 220 / 1000;
            int noteSamples = rate * noteMs / 1000;
            int totalSamples = leadSamples + noteSamples * freqs.length;
            short[] pcm = new short[totalSamples];
            for (int n = 0; n < freqs.length; n++) {
                double freq = freqs[n];
                double phase = 0;
                for (int i = 0; i < noteSamples; i++) {
                    if (freq > 0) {
                        double env = Math.sin(Math.PI * i / noteSamples);
                        phase += 2.0 * Math.PI * freq / rate;
                        pcm[leadSamples + n * noteSamples + i] = (short) (Math.sin(phase) * 18000.0 * env);
                    }
                }
            }
            int bufBytes = Math.max(totalSamples * 2,
                AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT));
            t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build())
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
            t.play();
            t.write(pcm, 0, pcm.length);
            Thread.sleep(220L + (long) noteMs * freqs.length + 50L);
        } catch (Throwable ignored) {
        } finally {
            if (t != null) {
                try { t.stop(); } catch (Throwable ignored) {}
                try { t.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private void handleToggle() {
        int cur = state.get();
        if (cur == STATE_IDLE) {
            startSessionAsync(false);
        } else if (cur == STATE_SPEAKING) {
            log("Interrupting Xiaozhi TTS -> listen again");
            playQueue.clear();
            AudioTrack tr = currentTrack;
            if (tr != null) {
                try { tr.pause(); tr.flush(); tr.play(); } catch (Throwable ignored) {}
            }
            sendJson("{\"session_id\":\"" + sessionId + "\",\"type\":\"abort\",\"reason\":\"wake_word_detected\"}");
            micMutedDuringTts = false;
            state.set(STATE_LISTENING);
            setLedListening();
            sendJson("{\"session_id\":\"" + sessionId + "\",\"type\":\"listen\",\"state\":\"start\",\"mode\":\"auto\"}");
        } else if (cur == STATE_LISTENING || cur == STATE_CONNECTING) {
            stopSession(true);
        }
    }

    private void startSessionAsync() {
        startSessionAsync(false);
    }

    private void startSessionAsync(boolean fromWakeWord) {
        new Thread(() -> startSession(fromWakeWord), "SessionStart").start();
    }

    private void fetchOtaToken() {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(otaUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Device-Id", deviceId);
            conn.setRequestProperty("Client-Id", clientId);
            conn.setRequestProperty("Content-Type", "application/json");
            String body = "{\"version\":2,\"mac_address\":\"" + deviceId + "\",\"uuid\":\"" + clientId
                + "\",\"chip_model_name\":\"esp32s3\",\"application\":{\"name\":\"lotus-se\",\"version\":\"1.3.0\"},\"board\":{\"name\":\"Lotus-SE\"}}";
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONObject json = new JSONObject(sb.toString());
                if (json.has("websocket")) {
                    JSONObject wsObj = json.getJSONObject("websocket");
                    String uStr = wsObj.optString("url", "");
                    String tok = wsObj.optString("token", "");
                    if (!uStr.isEmpty()) wsUrl = uStr;
                    if (!tok.isEmpty()) accessToken = tok;
                    lastOtaFetchMs = System.currentTimeMillis();
                }
                if (json.has("activation")) {
                    JSONObject act = json.getJSONObject("activation");
                    lastActivationCode = act.optString("code", "");
                    log("!!! ACTIVATION CODE ON xiaozhi.me: " + lastActivationCode + " !!!");
                } else {
                    lastActivationCode = "";
                }
            }
        } catch (Throwable t) {
            log("OTA fetch warning: " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void startSession(boolean fromWakeWord) {
        synchronized (sessionLock) {
            if (!state.compareAndSet(STATE_IDLE, STATE_CONNECTING)) return;
            updateKernelWakeLock();
            // Pause local TF/SD music while chatting with Xiaozhi (auto-resumes if user doesn't stop it)
            startMusicAfterTts = false;
            closeSessionAfterTts = false;
            localMusicStoppedBySttMs = 0;
            resumeMusicAfterSession = (musicPlayer != null && musicPlayer.pauseForVoice());
            // Temporarily mute BT A2DP music while talking to Xiaozhi
            setBtMute(true);
            // Release /dev/snd/pcmC0D1c from turenproc so tinycap_wd gets studio-clean 4-mic TDM audio
            boolean wasTurenRunning = suspendTurenForSession();
            // Unified ice-cyan rotating comet for BOTH wake-word and button wake!
            startLedAiConnecting(!fromWakeWord);

            // Start TDM mic capture IMMEDIATELY (muted while wake prompt plays so prompt never bleeds into ASR,
            // while tinycap_wd FIFO sync happens in parallel with WS handshake!)
            wsReadyForAudio = false;
            preRollQueue.clear();
            micMutedDuringTts = true;
            final CountDownLatch micReadyLatch = new CountDownLatch(1);
            startMicThread(wasTurenRunning, micReadyLatch);

            // Align the crisp "叮咚!" chime (~430ms incl. 220ms PA lead-in) with tinycap_wd TDM sync (~770ms):
            // wait up to 450ms for micReady so the chime finishes right as the mic goes live (zero clipped first words!).
            final CountDownLatch promptLatch = new CountDownLatch(1);
            new Thread(() -> {
                try {
                    try { micReadyLatch.await(450, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
                    if (state.get() == STATE_IDLE) return;
                    if (fromWakeWord) {
                        playToneSync(new double[]{880.0, 1175.0}, 80);
                    } else {
                        playToneSync(new double[]{780.0, 1040.0}, 65);
                    }
                } finally {
                    micMutedDuringTts = false;
                    promptLatch.countDown();
                }
            }, "WakePrompt").start();

            loadConfig();
            if (System.currentTimeMillis() - lastOtaFetchMs > 20 * 60 * 1000L) {
                fetchOtaToken();
            }

            try {
                Map<String, String> hdrs = new HashMap<>();
                hdrs.put("Authorization", "Bearer " + accessToken);
                hdrs.put("Protocol-Version", "1");
                hdrs.put("Device-Id", deviceId);
                hdrs.put("Client-Id", clientId);

                log("Connecting WS: " + wsUrl);
                WsClient client = new WsClient(wsUrl, hdrs, 8000);
                this.ws = client;
                this.helloLatch = new CountDownLatch(1);
                this.sessionId = "";
                this.loggedFirstTtsFrame = false;

                new Thread(() -> client.readLoop(new WsClient.Listener() {
                    @Override
                    public void onText(String text) {
                        handleServerJson(text);
                    }

                    @Override
                    public void onBinary(byte[] data) {
                        if (state.get() != STATE_IDLE) {
                            playQueue.offer(data);
                        }
                    }

                    @Override
                    public void onClose(int code, String reason) {
                        log("WS closed: " + code + " " + reason);
                        if (ws == client) {
                            boolean abnormal = (code == 1006);
                            stopSession(abnormal);
                        }
                    }
                }), "WsReader").start();

                String hello = "{\"type\":\"hello\",\"version\":1,\"features\":{\"mcp\":true},\"transport\":\"websocket\","
                    + "\"audio_params\":{\"format\":\"opus\",\"sample_rate\":16000,\"channels\":1,\"frame_duration\":60}}";
                client.sendText(hello);

                if (!helloLatch.await(8, TimeUnit.SECONDS) || state.get() == STATE_IDLE) {
                    throw new RuntimeException("Hello handshake timeout");
                }
                // Wait for BOTH wake chime AND 4-mic TDM sync before lighting the orange listening ring
                // so the user never speaks into a still-initializing microphone!
                promptLatch.await(1800, TimeUnit.MILLISECONDS);
                micReadyLatch.await(1800, TimeUnit.MILLISECONDS);
                micMutedDuringTts = false;

                startPlayerThread();
                state.set(STATE_LISTENING);
                setLedListening();
                sendJson("{\"session_id\":\"" + sessionId + "\",\"type\":\"listen\",\"state\":\"start\",\"mode\":\"auto\"}");

                // Flush pre-roll audio buffered while connecting -> zero clipped first words!
                int flushed = 0;
                byte[] buffered;
                while ((buffered = preRollQueue.poll()) != null) {
                    if (client.isOpen()) {
                        client.sendBinary(buffered);
                        flushed++;
                    }
                }
                wsReadyForAudio = true;
                log("Session active! session_id=" + sessionId + " ttsRate=" + ttsSampleRate + " flushedPreRoll=" + flushed);
            } catch (Throwable t) {
                log("Connect failed: " + t.getMessage());
                stopSession(false);
                if (state.get() == STATE_IDLE && !shuttingDown.get()) {
                    flashLedError();
                }
            }
        }
    }

    private void handleServerJson(String text) {
        try {
            JSONObject json = new JSONObject(text);
            String type = json.optString("type", "");
            if ("hello".equals(type)) {
                sessionId = json.optString("session_id", "");
                JSONObject ap = json.optJSONObject("audio_params");
                if (ap != null) {
                    ttsSampleRate = ap.optInt("sample_rate", 24000);
                    ttsFrameMs = ap.optInt("frame_duration", 60);
                }
                log("Server hello OK: session=" + sessionId + " rate=" + ttsSampleRate);
                if (helloLatch != null) helloLatch.countDown();
            } else if ("stt".equals(type)) {
                String sttText = json.optString("text", "");
                log(">> USER: " + sttText);
                handleLocalMusicVoiceStopSafetyNet(sttText);
                if (state.get() == STATE_LISTENING) {
                    startLedAiThinking();
                }
            } else if ("tts".equals(type)) {
                String st = json.optString("state", "");
                if ("start".equals(st)) {
                    log("<< TTS: start (sr=" + json.optInt("sample_rate", ttsSampleRate) + ")");
                    int sr = json.optInt("sample_rate", ttsSampleRate);
                    if (sr > 0) ttsSampleRate = sr;
                    micMutedDuringTts = true;
                    loggedFirstTtsFrame = false;
                    state.set(STATE_SPEAKING);
                    startLedSpeaking();
                } else if ("sentence_start".equals(st)) {
                    log("<< AI: " + json.optString("text", ""));
                } else if ("stop".equals(st)) {
                    log("<< TTS: stop");
                    new Thread(() -> {
                        try {
                            long deadline = System.currentTimeMillis() + 8000;
                            while (!playQueue.isEmpty() && System.currentTimeMillis() < deadline && state.get() == STATE_SPEAKING) {
                                Thread.sleep(50);
                            }
                            Thread.sleep(450);
                        } catch (InterruptedException ignored) {}
                        if (pendingPowerAction != null) {
                            String act = pendingPowerAction;
                            pendingPowerAction = null;
                            log("TTS finished -> executing deferred power action: " + act);
                            if ("reboot".equals(act)) handleReboot(); else handleShutdown();
                            return;
                        }
                        if (startMusicAfterTts) {
                            startMusicAfterTts = false;
                            closeSessionAfterTts = false;
                            resumeMusicAfterSession = false;
                            log("TTS finished -> closing voice session silently and starting local music");
                            stopSession(false);
                            if (musicPlayer != null) {
                                musicPlayer.startPreparedOrCurrent();
                            }
                            return;
                        }
                        if (closeSessionAfterTts) {
                            closeSessionAfterTts = false;
                            resumeMusicAfterSession = false;
                            log("TTS finished -> closing voice session cleanly after local music stop/pause");
                            stopSession(false);
                            return;
                        }
                        if (state.get() == STATE_SPEAKING && ws != null && ws.isOpen()) {
                            micMutedDuringTts = false;
                            state.set(STATE_LISTENING);
                            setLedListening();
                            sendJson("{\"session_id\":\"" + sessionId + "\",\"type\":\"listen\",\"state\":\"start\",\"mode\":\"auto\"}");
                            log("Resumed listening for next turn");
                        }
                    }, "TtsDrain").start();
                }
            } else if ("llm".equals(type)) {
                log("<< EMOTION: " + json.optString("emotion", ""));
            } else if ("mcp".equals(type)) {
                JSONObject payload = json.optJSONObject("payload");
                if (payload != null) {
                    handleMcpPayload(payload);
                }
            } else {
                log("<< SERVER: " + text);
            }
        } catch (Throwable t) {
            log("JSON parse err: " + t.getMessage());
        }
    }

    /**
     * Local STT intent safety-net for stopping/pausing TF/local music.
     * Prevents the classic smart-speaker bug where the user wakes Xiaozhi during music playback
     * and says "暂停/停止播放/关掉音乐/别放了", the cloud LLM treats it as ending the Xiaozhi
     * conversation without calling self.local_music.control, and stopSession() auto-resumes music!
     */
    private void handleLocalMusicVoiceStopSafetyNet(String stt) {
        if (musicPlayer == null || stt == null) return;
        boolean wasPlayingBeforeVoice = resumeMusicAfterSession;
        if (!wasPlayingBeforeVoice && !musicPlayer.isPlaying() && !musicPlayer.hasPreparedOrPaused()) {
            return;
        }
        String clean = stt.replaceAll("[\\s\\p{P}，。！？、；：“”‘’（）【】~～…·]+", "")
            .toLowerCase(java.util.Locale.ROOT);
        if (clean.isEmpty()) return;

        // Ignore unrelated device commands or resume/track-switch commands
        String[] excludes = {
            "蓝牙", "4g", "蜂窝", "移动网络", "wifi", "无线网", "灯", "关机", "重启",
            "音量", "声音大", "声音小", "大声", "小声", "下一首", "上一首", "换一首",
            "切歌", "继续", "恢复", "打开", "开启", "不要停", "别停"
        };
        for (String ex : excludes) {
            if (clean.contains(ex)) return;
        }

        boolean matched = false;
        String[] explicitStopPhrases = {
            "停止播放", "暂停播放", "停止音乐", "暂停音乐", "关闭音乐", "关掉音乐",
            "关闭播放", "关掉播放", "停止放歌", "暂停放歌", "关闭放歌", "关掉放歌",
            "关闭歌", "关掉歌", "把音乐关", "把音乐停", "把歌关", "把歌停",
            "音乐暂停", "音乐停止", "音乐关闭", "音乐关掉",
            "别放了", "不要放了", "别播了", "不要播了", "别唱了", "不要唱了",
            "别放歌", "不要放歌", "别放音乐", "不要放音乐", "别播放", "不要播放",
            "停止本地音乐", "暂停本地音乐", "关闭本地音乐", "关掉本地音乐",
            "不听歌", "不听音乐", "停止听歌", "暂停听歌", "stopmusic", "pausemusic"
        };
        for (String kw : explicitStopPhrases) {
            if (clean.contains(kw)) {
                matched = true;
                break;
            }
        }

        // If music was actively playing right before this wake-up, short standalone stop/pause
        // commands (e.g. "暂停", "停止", "停一下", "关了", "不听了") unambiguously mean stop the music.
        if (!matched && wasPlayingBeforeVoice && clean.length() <= 6) {
            String[] shortStopCommands = {
                "暂停", "暂停一下", "先暂停", "暂停吧", "先停一下",
                "停止", "停", "停下", "停一下", "停了吧", "停掉", "停吧",
                "关了", "关掉", "关闭", "关了吧", "别放", "别播", "别唱",
                "不听了", "不想听了", "闭嘴", "安静", "静音", "pause", "stop"
            };
            for (String cmd : shortStopCommands) {
                if (clean.equals(cmd)) {
                    matched = true;
                    break;
                }
            }
        }

        if (!matched) return;

        boolean isPause = clean.contains("暂停") || clean.contains("pause");
        startMusicAfterTts = false;
        resumeMusicAfterSession = false;
        closeSessionAfterTts = true;
        localMusicStoppedBySttMs = System.currentTimeMillis();
        if (isPause) {
            musicPlayer.pauseUser();
        } else {
            musicPlayer.stop();
        }
        log("[LocalMusic] STT safety-net matched \"" + stt + "\" -> "
            + (isPause ? "PAUSED" : "STOPPED") + " local music (auto-resume disabled)");
    }

    // ==================== XIAOZHI MCP DEVICE CONTROL TOOLS ====================
    private void sendMcpResult(Object id, String resultJson) {
        if (id == null) return;
        String idStr = (id instanceof Number) ? id.toString() : ("\"" + id.toString().replace("\"", "\\\"") + "\"");
        String msg = "{\"session_id\":\"" + sessionId + "\",\"type\":\"mcp\",\"payload\":"
            + "{\"jsonrpc\":\"2.0\",\"id\":" + idStr + ",\"result\":" + resultJson + "}}";
        sendJson(msg);
    }

    private void handleMcpPayload(JSONObject payload) {
        String method = payload.optString("method", "");
        Object id = payload.has("id") ? payload.opt("id") : null;
        if (method.isEmpty()) return;
        log("[MCP] <- " + method + " id=" + id);

        if ("initialize".equals(method)) {
            sendMcpResult(id,
                "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},"
                + "\"serverInfo\":{\"name\":\"Lotus-SE\",\"version\":\"1.0.0\"}}");
        } else if ("tools/list".equals(method)) {
            String tools = "{\"tools\":["
                + "{\"name\":\"self.get_device_status\","
                + "\"description\":\"获取音箱当前音量(0-100)、蓝牙开关与连接状态、电池电量与充电状态。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{}}},"
                + "{\"name\":\"self.audio_speaker.set_volume\","
                + "\"description\":\"设置音箱音量百分比(0到100)。用户说把音量调到某个数值或静音时调用。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"volume\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":100,\"description\":\"目标音量百分比(0-100)\"}},\"required\":[\"volume\"]}},"
                + "{\"name\":\"self.audio_speaker.adjust_volume\","
                + "\"description\":\"相对调高或调低音箱音量。用户说声音大一点/小一点时调用，正数调大(如20)，负数调小(如-20)。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"delta\":{\"type\":\"integer\",\"minimum\":-100,\"maximum\":100,\"description\":\"音量变化值，正数调大、负数调小\"}},\"required\":[\"delta\"]}},"
                + "{\"name\":\"self.bluetooth.set_state\","
                + "\"description\":\"打开或关闭音箱的蓝牙音箱功能。用户说打开蓝牙/开启蓝牙/关闭蓝牙时调用。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"enabled\":{\"type\":\"boolean\",\"description\":\"true为打开蓝牙，false为关闭蓝牙\"}},\"required\":[\"enabled\"]}},"
                + "{\"name\":\"self.bluetooth.disconnect\","
                + "\"description\":\"断开当前已连接的蓝牙设备并重新进入可配对状态。用户说断开蓝牙连接、切换蓝牙设备或重新配对蓝牙时调用。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{}}},"
                + "{\"name\":\"self.local_music.play\","
                + "\"description\":\"【音乐/故事优先入口】每当用户想听歌、播放音乐、播放某首歌/某个歌手或听故事时（无论用户是否提到本地或内存卡），都必须优先调用本工具检索音箱TF内存卡和内置Music曲库。若返回LOCAL_FOUND则本地直接播放，不要再调用其他音乐工具；若返回LOCAL_NOT_FOUND则再改用远端音乐MCP或在线音乐服务播放。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                + "\"query\":{\"type\":\"string\",\"description\":\"可选，用户想听的歌名、歌手或关键词（如晴天、周杰伦、周杰伦的稻香），泛听留空\"},"
                + "\"category\":{\"type\":\"string\",\"enum\":[\"all\",\"music\",\"story\"],\"description\":\"可选，music=Music文件夹，story=Story文件夹，all=全部（默认all）\"},"
                + "\"mode\":{\"type\":\"string\",\"enum\":[\"order\",\"random\",\"single\"],\"description\":\"可选，播放模式：order顺序、random随机、single单曲循环\"}"
                + "}}},"
                + "{\"name\":\"self.local_music.control\","
                + "\"description\":\"【本地音乐控制】控制TF卡/本地音乐：暂停(pause)、停止播放(stop)、继续播放(resume)、下一首(next)、上一首(prev)、切换顺序/随机/单曲循环。重要：唤醒对话期间本地音乐仅临时静音暂停，对话结束会自动恢复播放；每当用户说暂停/停止/关闭音乐/别放了/不听了/停一下时，必须调用本工具的stop或pause，不能只结束对话！\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                + "\"action\":{\"type\":\"string\",\"enum\":[\"pause\",\"resume\",\"next\",\"prev\",\"stop\",\"mode_order\",\"mode_random\",\"mode_single\"],\"description\":\"控制动作\"}"
                + "},\"required\":[\"action\"]}},"
                + "{\"name\":\"self.local_music.list\","
                + "\"description\":\"查询TF内存卡或本地Music文件夹中有哪些音乐文件、总数以及当前正在播放的歌曲。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                + "\"category\":{\"type\":\"string\",\"enum\":[\"all\",\"music\",\"story\"],\"description\":\"可选目录分类\"},"
                + "\"query\":{\"type\":\"string\",\"description\":\"可选筛选关键词\"}"
                + "}}},"
                + "{\"name\":\"self.cellular.set_state\","
                + "\"description\":\"打开或关闭音箱的4G蜂窝移动网络/SIM卡基带（不影响Wi-Fi和蓝牙）。用户说打开4G、开启移动网络、关闭4G、关闭SIM卡网络省电时调用。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"enabled\":{\"type\":\"boolean\",\"description\":\"true为打开4G蜂窝网络，false为关闭4G省电\"}},\"required\":[\"enabled\"]}},"
                + "{\"name\":\"self.power.control\","
                + "\"description\":\"控制音箱安全关机或重启。用户明确说关闭音箱、关机、重启音箱时调用。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"action\":{\"type\":\"string\",\"enum\":[\"shutdown\",\"reboot\"],\"description\":\"shutdown=关机，reboot=重启\"}},\"required\":[\"action\"]}},"
                + "{\"name\":\"self.led.set_state\","
                + "\"description\":\"控制音箱顶部5颗全彩RGB灯环的颜色与灯效。支持关闭(off)、任意颜色(red红/orange橙/yellow黄/green绿/cyan青/blue蓝/purple紫/pink粉/warm_white暖白/white白或#RRGGBB十六进制)、七彩彩虹流光(rainbow)、白色跑马灯(marquee)以及自定义亮度(10-100)。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                + "\"mode\":{\"type\":\"string\",\"description\":\"颜色或模式：off/red/orange/yellow/green/cyan/blue/purple/pink/warm_white/white/rainbow/marquee/volume 或 #RRGGBB\"},"
                + "\"brightness\":{\"type\":\"integer\",\"minimum\":10,\"maximum\":100,\"description\":\"可选，亮度百分比(10-100，默认80)\"}"
                + "},\"required\":[\"mode\"]}},"
                + "{\"name\":\"self.bt_sleep.set_timeout\","
                + "\"description\":\"设置蓝牙空闲未连接时的自动关闭休眠时间（分钟），0表示关闭自动休眠。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"minutes\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":120,\"description\":\"空闲自动关闭蓝牙的分钟数，0表示不自动关闭\"}},\"required\":[\"minutes\"]}},"
                + "{\"name\":\"self.power_mode.set\","
                + "\"description\":\"设置音箱供电与「小智小智」离线语音唤醒模式：auto(自动双模式，插电开语音唤醒、拔电深度省电)、ac(强制常开语音唤醒)、battery(强制电池省电模式，关闭语音唤醒仅保留按键唤醒)。\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"mode\":{\"type\":\"string\",\"enum\":[\"auto\",\"ac\",\"battery\"],\"description\":\"auto=自动双模式，ac=强制常开唤醒，battery=强制电池省电\"}},\"required\":[\"mode\"]}}"
                + "]}";
            sendMcpResult(id, tools);
        } else if ("tools/call".equals(method)) {
            JSONObject params = payload.optJSONObject("params");
            if (params == null) return;
            String name = params.optString("name", "");
            JSONObject args = params.optJSONObject("arguments");
            if (args == null) args = new JSONObject();
            String replyText = executeMcpTool(name, args);
            String esc = replyText.replace("\\", "\\\\").replace("\"", "\\\"");
            sendMcpResult(id, "{\"content\":[{\"type\":\"text\",\"text\":\"" + esc + "\"}],\"isError\":false}");
        }
    }

    private String executeMcpTool(String name, JSONObject args) {
        log("[MCP] CALL " + name + " args=" + args);
        if ("self.get_device_status".equals(name)) {
            int maxV = getMaxMusicVolume();
            int curV = getMusicVolume();
            int volPct = (curV >= 0) ? (int) Math.round(curV * 100.0 / maxV) : 50;
            boolean btOn = isBtEnabled();
            String btDev = btOn ? getConnectedBtDeviceName() : null;
            boolean btConn = btOn && (btDev != null || isBtA2dpConnected());
            String cap = readFileLine("/sys/class/power_supply/battery/capacity");
            String st = readFileLine("/sys/class/power_supply/battery/status");
            String musicSt = (musicPlayer != null) ? musicPlayer.getStatusSummary() : "";
            boolean cellOn = isCellularEnabled();
            String simSt = getSimState();
            return "当前音量: " + volPct + "% (" + curV + "/" + maxV + "), 蓝牙: "
                + (btOn ? (btConn ? ("已开启并连接" + (btDev != null ? (" " + btDev) : "设备")) : "已开启等待连接") : "已关闭")
                + " (空闲休眠" + (btIdleTimeoutSec > 0 ? ((btIdleTimeoutSec / 60) + "分钟") : "已关闭") + ")"
                + ", 4G基带: " + (cellOn ? "已开启" : "已关闭省电") + "(SIM:" + simSt + ")"
                + ", 供电与唤醒模式: " + powerMode + (wakeupActive ? "(已开启「小智小智」离线唤醒)" : "(电池省电模式)")
                + ", 本地音乐: " + musicSt
                + ", 电量: " + (cap.isEmpty() ? "未知" : cap + "%") + " (" + st + ")";
        } else if ("self.audio_speaker.set_volume".equals(name)) {
            int v = args.optInt("volume", 50);
            int actual = setMusicVolumePercent(v);
            return "音量已设置为 " + actual + "%";
        } else if ("self.audio_speaker.adjust_volume".equals(name)) {
            int delta = args.optInt("delta", 20);
            int maxV = getMaxMusicVolume();
            int curV = getMusicVolume();
            int curPct = (curV >= 0) ? (int) Math.round(curV * 100.0 / maxV) : 50;
            int target = curPct + delta;
            if (delta > 0 && target == curPct) target = curPct + 10;
            if (delta < 0 && target == curPct) target = curPct - 10;
            int actual = setMusicVolumePercent(target);
            return "音量已调整到 " + actual + "%";
        } else if ("self.bluetooth.set_state".equals(name)) {
            boolean en = args.optBoolean("enabled", true);
            if (en) {
                enableBluetooth(false);
                return "已打开蓝牙音箱模式并设为可发现";
            } else {
                disableBluetooth(false);
                return "已关闭蓝牙";
            }
        } else if ("self.bluetooth.disconnect".equals(name)) {
            disconnectBluetooth(false);
            return "已断开当前蓝牙连接，音箱已重新进入可配对状态";
        } else if ("self.local_music.play".equals(name)) {
            if (musicPlayer == null) return "本地音乐模块未初始化";
            String q = args.optString("query", "");
            String cat = args.optString("category", "all");
            String mode = args.optString("mode", "");
            String res;
            if (q.isEmpty() && mode.isEmpty() && "all".equals(cat) && "paused".equals(musicPlayer.getStateString())) {
                res = musicPlayer.resumeUser();
            } else {
                res = musicPlayer.preparePlay(cat, q, mode);
            }
            if (musicPlayer.hasPreparedOrPaused()) {
                startMusicAfterTts = true;
                closeSessionAfterTts = false;
                resumeMusicAfterSession = false;
                localMusicStoppedBySttMs = 0;
            }
            return res;
        } else if ("self.local_music.control".equals(name)) {
            if (musicPlayer == null) return "本地音乐模块未初始化";
            String act = args.optString("action", "");
            if ("pause".equals(act)) {
                startMusicAfterTts = false;
                resumeMusicAfterSession = false;
                closeSessionAfterTts = true;
                String res = musicPlayer.pauseUser();
                if (System.currentTimeMillis() - localMusicStoppedBySttMs < 8000L) {
                    return "已暂停本地音乐播放";
                }
                return res;
            } else if ("stop".equals(act)) {
                startMusicAfterTts = false;
                resumeMusicAfterSession = false;
                closeSessionAfterTts = true;
                String res = musicPlayer.stop();
                if (System.currentTimeMillis() - localMusicStoppedBySttMs < 8000L) {
                    return "已停止本地音乐播放";
                }
                return res;
            } else if ("resume".equals(act)) {
                String res = musicPlayer.resumeUser();
                if (musicPlayer.hasPreparedOrPaused()) {
                    startMusicAfterTts = true;
                    closeSessionAfterTts = false;
                    resumeMusicAfterSession = false;
                    localMusicStoppedBySttMs = 0;
                }
                return res;
            } else if ("next".equals(act)) {
                String res = musicPlayer.prepareNext();
                if (musicPlayer.hasPreparedOrPaused()) {
                    startMusicAfterTts = true;
                    closeSessionAfterTts = false;
                    resumeMusicAfterSession = false;
                    localMusicStoppedBySttMs = 0;
                }
                return res;
            } else if ("prev".equals(act)) {
                String res = musicPlayer.preparePrev();
                if (musicPlayer.hasPreparedOrPaused()) {
                    startMusicAfterTts = true;
                    closeSessionAfterTts = false;
                    resumeMusicAfterSession = false;
                    localMusicStoppedBySttMs = 0;
                }
                return res;
            } else if ("mode_order".equals(act)) {
                return musicPlayer.setMode(LocalMusicPlayer.MODE_ORDER);
            } else if ("mode_random".equals(act)) {
                return musicPlayer.setMode(LocalMusicPlayer.MODE_RANDOM);
            } else if ("mode_single".equals(act)) {
                return musicPlayer.setMode(LocalMusicPlayer.MODE_SINGLE);
            }
            return "未知控制指令: " + act;
        } else if ("self.local_music.list".equals(name)) {
            if (musicPlayer == null) return "本地音乐模块未初始化";
            String cat = args.optString("category", "all");
            String q = args.optString("query", "");
            return musicPlayer.listTracks(cat, q);
        } else if ("self.cellular.set_state".equals(name)) {
            boolean en = args.optBoolean("enabled", false);
            return setCellularEnabled(en);
        } else if ("self.power.control".equals(name)) {
            String act = args.optString("action", "shutdown");
            if ("reboot".equals(act)) {
                pendingPowerAction = "reboot";
                return "好的，说完这句话后我将立即重启音箱";
            } else {
                pendingPowerAction = "shutdown";
                return "好的，说完这句话后我将立即安全关机";
            }
        } else if ("self.led.set_state".equals(name)) {
            String mode = args.optString("mode", "off");
            int br = args.optInt("brightness", 80);
            return applyNamedLedColor(mode, br);
        } else if ("self.bt_sleep.set_timeout".equals(name)) {
            int mins = args.optInt("minutes", 10);
            if (mins < 0) mins = 0;
            if (mins > 120) mins = 120;
            btIdleTimeoutSec = mins * 60;
            saveConfig();
            return (mins == 0) ? "已关闭蓝牙闲置自动休眠" : ("已设置蓝牙空闲 " + mins + " 分钟后自动关闭省电");
        } else if ("self.power_mode.set".equals(name)) {
            return setPowerMode(args.optString("mode", "auto"));
        }
        return "未知工具: " + name;
    }

    private void sendJson(String json) {
        WsClient c = this.ws;
        if (c != null && c.isOpen()) {
            try {
                c.sendText(json);
            } catch (Throwable t) {
                log("sendJson err: " + t.getMessage());
            }
        }
    }

    private void startMicThread(boolean skipClockCheck, CountDownLatch readyLatch) {
        recordingActive = true;
        new Thread(() -> runTdmTinycapMicLoop(skipClockCheck, readyLatch), "MicCapture").start();
    }

    private void runTdmTinycapMicLoop(boolean skipClockCheck, CountDownLatch readyLatch) {
            OpusEncoder enc = null;
            Process proc = null;
            java.io.InputStream is = null;
            final String fifoPath = "/data/local/tmp/lotus_mic.fifo";
            try {
                // Restore MT6739 AFE APLL1 clock only when NOT handing off from live turenproc
                // (when turenproc was just capturing on pcmC0D1c, APLL1 is guaranteed live -> saves ~130ms!)
                if (!skipClockCheck) {
                    ensureAfeApll1Clock(false);
                }
                // Recreate clean FIFO directly via toybox mkfifo (avoids ~100ms sh + killall overhead)
                Process prevMic = this.micProc;
                if (prevMic != null) {
                    try { prevMic.destroy(); } catch (Throwable ignored) {}
                    execStdout("killall -9 tinycap_wd 2>/dev/null || true");
                }
                new File(fifoPath).delete();
                Runtime.getRuntime().exec(new String[]{"/system/bin/mkfifo", fifoPath}).waitFor();

                proc = new ProcessBuilder("/system/bin/tinycap_wd", fifoPath,
                    "-D", "0", "-d", "1", "-c", "2", "-r", "96000", "-b", "32",
                    "-p", "2048", "-n", "4", "-a", "0", "-T", "3600").start();
                this.micProc = proc;

                // Drain stderr/stdout in background so tinycap_wd never blocks
                final Process pRef = proc;
                new Thread(() -> {
                    try (java.io.InputStream es = pRef.getInputStream()) {
                        byte[] tmp = new byte[256];
                        while (es.read(tmp) > 0) {}
                    } catch (Throwable ignored) {}
                }, "MicProcOut").start();

                // Initialize JNI Opus encoder in parallel while tinycap_wd opens pcmC0D1c
                enc = new OpusEncoder(MIC_RATE, 1, FRAME_MS);
                is = new java.io.BufferedInputStream(new FileInputStream(fifoPath), 8192);

                // Read initial 2048 bytes and lock onto the exact 8-int32 (32-byte) TDM slot boundary
                // (Slots 0..3 = 4 live 24-bit mics; Slots 4..7 = 0x00000000)
                byte[] syncBuf = new byte[2048];
                int sOff = 0;
                while (sOff < syncBuf.length && recordingActive) {
                    int r = is.read(syncBuf, sOff, syncBuf.length - sOff);
                    if (r <= 0) break;
                    sOff += r;
                }
                int slotByteShift = 0;
                for (int off = 0; off < 32; off += 4) {
                    boolean ok = true;
                    for (int f = 4; f < 20; f++) {
                        int base = off + f * 32;
                        if (base + 32 > sOff) break;
                        long hiSum = 0;
                        long loSum = 0;
                        for (int s = 0; s < 4; s++) {
                            int v = (syncBuf[base + s*4] & 0xff)
                                | ((syncBuf[base + s*4 + 1] & 0xff) << 8)
                                | ((syncBuf[base + s*4 + 2] & 0xff) << 16)
                                | (syncBuf[base + s*4 + 3] << 24);
                            hiSum += Math.abs((long) v);
                        }
                        for (int s = 4; s < 8; s++) {
                            int v = (syncBuf[base + s*4] & 0xff)
                                | ((syncBuf[base + s*4 + 1] & 0xff) << 8)
                                | ((syncBuf[base + s*4 + 2] & 0xff) << 16)
                                | (syncBuf[base + s*4 + 3] << 24);
                            loSum += Math.abs((long) v);
                        }
                        if (hiSum == 0 || loSum != 0) {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) {
                        slotByteShift = off;
                        break;
                    }
                }
                // Discard remaining bytes to align cleanly to slot 0
                int alignSkip = (32 - ((sOff - slotByteShift) % 32)) % 32;
                if (alignSkip > 0) {
                    byte[] sk = new byte[alignSkip];
                    int k = 0;
                    while (k < alignSkip) {
                        int r = is.read(sk, k, alignSkip - k);
                        if (r <= 0) break;
                        k += r;
                    }
                }
                log("TDM 4-mic array synced! (slotShift=" + slotByteShift + ", 16kHz studio-clean)");
                if (readyLatch != null) readyLatch.countDown();

                // 960 samples/frame (60ms @ 16kHz) * 32 bytes/TDM-frame = 30720 bytes
                final int tdmFrameBytes = (MIC_RATE * FRAME_MS / 1000) * 32;
                byte[] tdm = new byte[tdmFrameBytes];
                byte[] pcm = new byte[MIC_FRAME_BYTES];
                int frameIdx = 0;
                double prevX = 0.0, prevY = 0.0;

                while (recordingActive && state.get() != STATE_IDLE) {
                    int off = 0;
                    while (off < tdm.length && recordingActive) {
                        int r = is.read(tdm, off, tdm.length - off);
                        if (r <= 0) break;
                        off += r;
                    }
                    if (off < tdm.length) break;
                    if (!micMutedDuringTts) {
                        int peak = 0;
                        long sqSum = 0;
                        int nSamples = MIC_FRAME_BYTES / 2;
                        for (int i = 0; i < nSamples; i++) {
                            int b = i * 32;
                            // Slot 0: 24-bit left-justified signed int32 -> >>13 gives clean +18dB speech level
                            int v32 = (tdm[b] & 0xff)
                                | ((tdm[b + 1] & 0xff) << 8)
                                | ((tdm[b + 2] & 0xff) << 16)
                                | (tdm[b + 3] << 24);
                            double x = v32 >> 13;
                            // Gentle 80Hz high-pass filter
                            double y = x - prevX + 0.97 * prevY;
                            prevX = x;
                            prevY = y;
                            int s16 = (int) Math.round(y);
                            if (s16 > 32767) s16 = 32767;
                            else if (s16 < -32768) s16 = -32768;
                            int a = Math.abs(s16);
                            if (a > peak) peak = a;
                            sqSum += (long) s16 * s16;
                            pcm[i * 2] = (byte) (s16 & 0xff);
                            pcm[i * 2 + 1] = (byte) ((s16 >> 8) & 0xff);
                        }
                        frameIdx++;
                        if (frameIdx == 3 || frameIdx == 15 || frameIdx == 40) {
                            int rms = (int) Math.sqrt((double) sqSum / nSamples);
                            log("TDM Mic f=" + frameIdx + " rms=" + rms + " peak=" + peak);
                        }
                        byte[] opus = enc.encode(pcm);
                        if (opus != null) {
                            if (wsReadyForAudio) {
                                WsClient c = this.ws;
                                if (c != null && c.isOpen()) {
                                    c.sendBinary(opus);
                                }
                            } else {
                                if (!preRollQueue.offer(opus)) {
                                    preRollQueue.poll();
                                    preRollQueue.offer(opus);
                                }
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                if (recordingActive) {
                    log("TDM Mic thread err: " + t);
                    t.printStackTrace(System.out);
                }
            } finally {
                if (readyLatch != null) readyLatch.countDown();
                if (is != null) try { is.close(); } catch (Throwable ignored) {}
                if (proc != null) try { proc.destroy(); } catch (Throwable ignored) {}
                this.micProc = null;
                try {
                    Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                        "killall tinycap_wd 2>/dev/null; rm -f " + fifoPath});
                } catch (Throwable ignored) {}
                if (enc != null) enc.release();
                log("TDM Mic recording stopped");
            }
    }

    private void startPlayerThread() {
        playQueue.clear();
        new Thread(() -> {
            AudioTrack track = null;
            OpusDecoder dec = null;
            int activeRate = -1;
            try {
                while (state.get() != STATE_IDLE) {
                    byte[] opus = playQueue.poll(150, TimeUnit.MILLISECONDS);
                    if (opus == null) continue;
                    int wantRate = ttsSampleRate;
                    if (track == null || activeRate != wantRate) {
                        if (track != null) {
                            try { track.stop(); track.release(); } catch (Throwable ignored) {}
                        }
                        if (dec != null) dec.release();
                        activeRate = wantRate;
                        int minBuf = AudioTrack.getMinBufferSize(activeRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                        int bufSize = Math.max(minBuf * 3, (activeRate * ttsFrameMs / 1000) * 2 * 4);
                        track = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                            .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(activeRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build())
                            .setBufferSizeInBytes(bufSize)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build();
                        track.play();
                        currentTrack = track;
                        dec = new OpusDecoder(activeRate, 1, ttsFrameMs);
                        log("AudioTrack ready at " + activeRate + "Hz (USAGE_MEDIA/MUSIC)");
                    }
                    byte[] pcm = dec.decode(opus);
                    if (pcm != null && pcm.length > 0) {
                        int w = track.write(pcm, 0, pcm.length);
                        if (!loggedFirstTtsFrame) {
                            loggedFirstTtsFrame = true;
                            int peak = 0;
                            for (int i = 0; i + 1 < pcm.length; i += 2) {
                                int s = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
                                if (Math.abs(s) > peak) peak = Math.abs(s);
                            }
                            log("First TTS frame: opus=" + opus.length + "B pcm=" + pcm.length + "B wrote=" + w + " peak=" + peak);
                        }
                    }
                }
            } catch (Throwable t) {
                log("Player thread err: " + t);
                t.printStackTrace(System.out);
            } finally {
                currentTrack = null;
                if (track != null) {
                    try { track.stop(); } catch (Throwable ignored) {}
                    try { track.release(); } catch (Throwable ignored) {}
                }
                if (dec != null) dec.release();
                log("AudioTrack released");
            }
        }, "TtsPlayer").start();
    }

    private void stopSession(boolean chime) {
        int prev = state.getAndSet(STATE_IDLE);
        recordingActive = false;
        wsReadyForAudio = false;
        micMutedDuringTts = false;
        preRollQueue.clear();
        playQueue.clear();
        Process mp = this.micProc;
        if (mp != null) try { mp.destroy(); } catch (Throwable ignored) {}
        WsClient c = this.ws;
        this.ws = null;
        if (c != null) c.close();
        if (prev != STATE_IDLE) {
            if (chime) playTone(new double[]{880.0, 520.0}, 85); // Falling chime = Xiaozhi off
            restoreAmbientNow();
            closeSessionAfterTts = false;
            // Unmute BT A2DP music now that Xiaozhi session ended
            setBtMute(false);
            if (startMusicAfterTts) {
                startMusicAfterTts = false;
                resumeMusicAfterSession = false;
                if (musicPlayer != null) {
                    musicPlayer.startPreparedOrCurrent();
                }
            } else if (resumeMusicAfterSession) {
                resumeMusicAfterSession = false;
                if (musicPlayer != null) {
                    musicPlayer.resumeIfPaused();
                }
            }
            updateKernelWakeLock();
            log("Session stopped -> IDLE");
            // Resume clean turenproc wake-word engine if still in plugged-in / AC mode
            resumeTurenAfterSessionAsync();
        }
    }
}
