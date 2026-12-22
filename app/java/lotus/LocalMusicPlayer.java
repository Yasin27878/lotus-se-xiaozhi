package lotus;

import android.media.AudioAttributes;
import android.media.MediaPlayer;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * Local TF/SD card & internal storage music player for Lotus SE.
 * Compatible with official Ad107System folder conventions (/Music, /Story, or full card)
 * and supports Android 8.1 native MediaPlayer formats without requiring MainLooper.
 */
public class LocalMusicPlayer {
    public interface PromptCallback {
        void playPrompt(String filename, double[] fallbackFreqs, int fallbackMs);
        void onLog(String msg);
        void onPlaybackStateChanged(boolean playing);
    }

    public static final String MODE_ORDER = "order";
    public static final String MODE_RANDOM = "random";
    public static final String MODE_SINGLE = "single";

    private static final int ST_STOPPED = 0;
    private static final int ST_PLAYING = 1;
    private static final int ST_PAUSED = 2;

    private static final Set<String> AUDIO_EXTS = new HashSet<>(Arrays.asList(
        ".mp3", ".wav", ".flac", ".m4a", ".aac", ".ogg", ".opus", ".amr", ".mid", ".midi", ".wma", ".ape"
    ));

    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
        "android", "lost.dir", "system volume information", "$recycle.bin", ".trashes", "sharedpreferences"
    ));

    private final PromptCallback cb;
    private final Object lock = new Object();
    private final Random rng = new Random();

    private MediaPlayer mp;
    private int playState = ST_STOPPED;
    private String playMode = MODE_ORDER;
    private List<File> playlist = new ArrayList<>();
    private int currentIndex = -1;
    private File preparedFile = null;
    private boolean playingFromTf = false;
    private volatile String lastTfRoot = null;
    private volatile long trackStartMs = 0;

    public LocalMusicPlayer(PromptCallback cb) {
        this.cb = cb;
        this.lastTfRoot = findRemovableStorageRoot();
        startWatcherThread();
    }

    private void log(String msg) {
        if (cb != null) cb.onLog("[LocalMusic] " + msg);
    }

    /**
     * Find mounted removable TF card / USB OTG root path.
     * Checks /proc/mounts and /mnt/media_rw + /storage directly (works cleanly as root without AMS).
     */
    public String findRemovableStorageRoot() {
        // 1. Parse /proc/mounts for removable volumes under /mnt/media_rw/ or /storage/
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/mounts"), StandardCharsets.UTF_8))) {
            String line;
            String fallback = null;
            while ((line = br.readLine()) != null) {
                String[] parts = line.split("\\s+");
                if (parts.length < 3) continue;
                String mpPath = parts[1];
                String fsType = parts[2];
                if (mpPath.startsWith("/mnt/media_rw/")) {
                    String name = mpPath.substring("/mnt/media_rw/".length());
                    if (!name.isEmpty() && !name.contains("/")) {
                        File dir = new File(mpPath);
                        if (dir.isDirectory() && dir.canRead()) {
                            return mpPath;
                        }
                    }
                } else if (mpPath.startsWith("/storage/") && !mpPath.equals("/storage/emulated")
                        && !mpPath.equals("/storage/self") && !mpPath.equals("/storage/sdcard0")) {
                    if (!"tmpfs".equals(fsType)) {
                        File dir = new File(mpPath);
                        if (dir.isDirectory() && dir.canRead()) {
                            fallback = mpPath;
                        }
                    }
                }
            }
            if (fallback != null) return fallback;
        } catch (Throwable ignored) {}

        // 2. Fallback scan of /storage/* excluding emulated/self/sdcard0
        File stDir = new File("/storage");
        File[] children = stDir.listFiles();
        if (children != null) {
            for (File c : children) {
                String n = c.getName();
                if ("emulated".equals(n) || "self".equals(n) || "sdcard0".equals(n)) continue;
                if (c.isDirectory() && c.canRead()) {
                    String[] sub = c.list();
                    if (sub != null) return c.getAbsolutePath();
                }
            }
        }
        return null;
    }

    private File findSubDirIgnoreCase(File root, String... names) {
        if (root == null || !root.isDirectory()) return null;
        File[] list = root.listFiles();
        if (list == null) return null;
        for (String want : names) {
            for (File f : list) {
                if (f.isDirectory() && f.getName().equalsIgnoreCase(want)) {
                    return f;
                }
            }
        }
        return null;
    }

    private boolean isAudioFile(File f) {
        if (f == null || !f.isFile()) return false;
        String name = f.getName();
        if (name.startsWith(".") || name.startsWith("._")) return false; // skip macOS AppleDouble & hidden files
        if (f.length() < 1024) return false;
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        String ext = name.substring(dot).toLowerCase(Locale.ROOT);
        return AUDIO_EXTS.contains(ext);
    }

    private void collectAudioRecursive(File dir, List<File> out, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 5 || out.size() >= 2000) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File f : files) {
            if (out.size() >= 2000) break;
            String n = f.getName();
            if (n.startsWith(".")) continue;
            if (f.isDirectory()) {
                if (!SKIP_DIRS.contains(n.toLowerCase(Locale.ROOT))) {
                    collectAudioRecursive(f, out, depth + 1);
                }
            } else if (isAudioFile(f)) {
                out.add(f);
            }
        }
    }

    private static class ScanResult {
        List<File> files = new ArrayList<>();
        String sourceLabel = "";
        boolean fromTf = false;
    }

    private ScanResult scanAudio(String category) {
        ScanResult sr = new ScanResult();
        String cat = (category == null || category.trim().isEmpty()) ? "all" : category.trim().toLowerCase(Locale.ROOT);
        String tfRoot = findRemovableStorageRoot();
        if (tfRoot != null) {
            File tfDir = new File(tfRoot);
            if ("music".equals(cat)) {
                File mDir = findSubDirIgnoreCase(tfDir, "Music", "音乐");
                if (mDir != null) collectAudioRecursive(mDir, sr.files, 0);
                if (sr.files.isEmpty()) collectAudioRecursive(tfDir, sr.files, 0);
                sr.sourceLabel = "TF卡Music文件夹";
            } else if ("story".equals(cat)) {
                File sDir = findSubDirIgnoreCase(tfDir, "Story", "故事");
                if (sDir != null) collectAudioRecursive(sDir, sr.files, 0);
                sr.sourceLabel = "TF卡Story文件夹";
            } else {
                // Prioritize Music, then Story, then rest of TF card (deduped)
                Set<String> seen = new HashSet<>();
                List<File> ordered = new ArrayList<>();
                File mDir = findSubDirIgnoreCase(tfDir, "Music", "音乐");
                File sDir = findSubDirIgnoreCase(tfDir, "Story", "故事");
                if (mDir != null) collectAudioRecursive(mDir, ordered, 0);
                if (sDir != null) collectAudioRecursive(sDir, ordered, 0);
                collectAudioRecursive(tfDir, ordered, 0);
                for (File f : ordered) {
                    if (seen.add(f.getAbsolutePath())) sr.files.add(f);
                }
                sr.sourceLabel = "TF卡";
            }
            if (!sr.files.isEmpty()) {
                sr.fromTf = true;
                return sr;
            }
        }

        // Fallback to internal storage /sdcard/Music (and /sdcard/Story)
        File intRoot = new File("/sdcard");
        if ("story".equals(cat)) {
            File sDir = findSubDirIgnoreCase(intRoot, "Story", "故事");
            if (sDir != null) collectAudioRecursive(sDir, sr.files, 0);
            sr.sourceLabel = "内置Story文件夹";
        } else {
            File mDir = findSubDirIgnoreCase(intRoot, "Music", "音乐");
            if (mDir != null) collectAudioRecursive(mDir, sr.files, 0);
            if ("all".equals(cat)) {
                File sDir = findSubDirIgnoreCase(intRoot, "Story", "故事");
                if (sDir != null) collectAudioRecursive(sDir, sr.files, 0);
            }
            sr.sourceLabel = "内置Music文件夹";
        }
        sr.fromTf = false;
        return sr;
    }

    public static String displayName(File f) {
        if (f == null) return "";
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        return (dot > 0) ? n.substring(0, dot) : n;
    }

    private static String modeLabel(String mode) {
        if (MODE_RANDOM.equals(mode)) return "随机播放";
        if (MODE_SINGLE.equals(mode)) return "单曲循环";
        return "顺序播放";
    }

    private static String normalizeSearch(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
            .replaceAll("[《》<>\"'“”‘’()（）\\[\\]【】·.,，。!?！？\\-_]+", " ")
            .replaceAll("\\s+", " ")
            .trim();
    }

    private List<File> matchTracksByQuery(List<File> allFiles, String rawQuery) {
        String q = normalizeSearch(rawQuery);
        // Strip generic suffixes like "的歌", "歌曲", "音乐", "的音乐"
        q = q.replaceAll("(的歌|的音乐|歌曲|音乐|故事)$", "").trim();
        if (q.isEmpty()) return allFiles;

        // 1. Direct normalized substring match against filename or "parent filename"
        List<File> direct = new ArrayList<>();
        String qCompact = q.replace(" ", "");
        for (File f : allFiles) {
            String fn = normalizeSearch(displayName(f));
            String parent = (f.getParentFile() != null) ? normalizeSearch(f.getParentFile().getName()) : "";
            String combined = (parent + " " + fn).trim();
            if (fn.contains(q) || combined.contains(q)
                    || fn.replace(" ", "").contains(qCompact)
                    || combined.replace(" ", "").contains(qCompact)) {
                direct.add(f);
            }
        }
        if (!direct.isEmpty()) return direct;

        // 2. Tokenized ALL-token match (handles "周杰伦 晴天" matching "晴天 - 周杰伦.flac" or "周杰伦/晴天.mp3")
        String[] rawTokens = q.replace("的", " ").trim().split("\\s+");
        List<String> tokens = new ArrayList<>();
        for (String t : rawTokens) {
            if (!t.isEmpty()) tokens.add(t);
        }
        if (tokens.size() >= 2) {
            List<File> allTok = new ArrayList<>();
            for (File f : allFiles) {
                String fn = normalizeSearch(displayName(f)).replace(" ", "");
                String parent = (f.getParentFile() != null) ? normalizeSearch(f.getParentFile().getName()).replace(" ", "") : "";
                String combined = parent + fn;
                boolean ok = true;
                for (String t : tokens) {
                    if (!combined.contains(t)) { ok = false; break; }
                }
                if (ok) allTok.add(f);
            }
            if (!allTok.isEmpty()) return allTok;

            // 3. If user said "<artist> 的 <song>", allow matching the exact <song> part alone
            //    (e.g. "周杰伦的晴天" matches "晴天.mp3", while "周杰伦的稻香" won't falsely match "周杰伦 - 晴天.mp3")
            String songPart = tokens.get(tokens.size() - 1);
            if (songPart.length() >= 2) {
                List<File> songMatch = new ArrayList<>();
                for (File f : allFiles) {
                    String fn = normalizeSearch(displayName(f)).replace(" ", "");
                    if (fn.contains(songPart)) songMatch.add(f);
                }
                if (!songMatch.isEmpty()) return songMatch;
            }
        }
        return Collections.emptyList();
    }

    public String preparePlay(String category, String query, String mode) {
        synchronized (lock) {
            if (mode != null && !mode.trim().isEmpty()) {
                String m = mode.trim().toLowerCase(Locale.ROOT);
                if (MODE_RANDOM.equals(m) || MODE_SINGLE.equals(m) || MODE_ORDER.equals(m)) {
                    this.playMode = m;
                }
            }
            String q = (query != null) ? query.trim() : "";
            ScanResult sr = scanAudio(category);
            if (sr.files.isEmpty()) {
                if (!q.isEmpty()) {
                    return "LOCAL_NOT_FOUND: 本地TF卡/内置曲库暂无音乐，未找到「" + q
                        + "」。请自动改用远端音乐MCP或在线音乐能力为用户播放「" + q + "」，不要直接拒绝。";
                }
                return "LOCAL_NOT_FOUND: 本地TF卡/内置曲库暂无音乐文件。请自动改用远端音乐MCP或在线音乐能力为用户播放音乐；如果远端也没有音乐能力，再提示用户将音乐放入TF卡的Music文件夹。";
            }

            List<File> matched = sr.files;
            if (!q.isEmpty()) {
                List<File> filtered = matchTracksByQuery(sr.files, q);
                if (filtered.isEmpty()) {
                    return "LOCAL_NOT_FOUND: 本地" + sr.sourceLabel + "（共" + sr.files.size()
                        + "首）中未找到「" + q + "」。请自动改用远端音乐MCP或在线音乐能力为用户播放「" + q + "」。";
                }
                matched = filtered;
            }

            this.playlist = new ArrayList<>(matched);
            this.playingFromTf = sr.fromTf;
            if (MODE_RANDOM.equals(this.playMode) && q.isEmpty()) {
                this.currentIndex = rng.nextInt(this.playlist.size());
            } else {
                this.currentIndex = 0;
            }
            this.preparedFile = this.playlist.get(this.currentIndex);
            log("Prepared track [" + (currentIndex + 1) + "/" + playlist.size() + "]: " + preparedFile.getAbsolutePath() + " mode=" + playMode);
            return "LOCAL_FOUND: 已在" + sr.sourceLabel + "找到并即将播放《" + displayName(preparedFile) + "》（第 "
                + (currentIndex + 1) + "/" + playlist.size() + " 首，" + modeLabel(playMode)
                + "）。本地播放器已接管播放，请简短回复确认即可，不要再调用其他音乐播放工具。";
        }
    }

    public String prepareNext() {
        synchronized (lock) {
            if (playlist.isEmpty()) {
                return preparePlay("all", "", playMode);
            }
            if (MODE_RANDOM.equals(playMode) && playlist.size() > 1) {
                int next = rng.nextInt(playlist.size());
                if (next == currentIndex) next = (next + 1) % playlist.size();
                currentIndex = next;
            } else {
                currentIndex = (currentIndex + 1) % playlist.size();
            }
            preparedFile = playlist.get(currentIndex);
            log("Prepared NEXT [" + (currentIndex + 1) + "/" + playlist.size() + "]: " + preparedFile.getName());
            return "即将播放下一首《" + displayName(preparedFile) + "》（第 " + (currentIndex + 1) + "/" + playlist.size() + " 首）";
        }
    }

    public String preparePrev() {
        synchronized (lock) {
            if (playlist.isEmpty()) {
                return preparePlay("all", "", playMode);
            }
            currentIndex = (currentIndex - 1 + playlist.size()) % playlist.size();
            preparedFile = playlist.get(currentIndex);
            log("Prepared PREV [" + (currentIndex + 1) + "/" + playlist.size() + "]: " + preparedFile.getName());
            return "即将播放上一首《" + displayName(preparedFile) + "》（第 " + (currentIndex + 1) + "/" + playlist.size() + " 首）";
        }
    }

    public String setMode(String mode) {
        synchronized (lock) {
            if (MODE_RANDOM.equals(mode) || MODE_SINGLE.equals(mode) || MODE_ORDER.equals(mode)) {
                this.playMode = mode;
                log("Play mode -> " + mode);
                return "本地音乐已切换为" + modeLabel(mode);
            }
            return "不支持的播放模式: " + mode;
        }
    }

    public String listTracks(String category, String query) {
        ScanResult sr = scanAudio(category);
        String tfRoot = findRemovableStorageRoot();
        StringBuilder sb = new StringBuilder();
        sb.append("存储状态: ").append(tfRoot != null ? ("TF卡已挂载(" + tfRoot + ")") : "未插TF卡，使用内置存储").append("；");
        synchronized (lock) {
            if (playState == ST_PLAYING && currentIndex >= 0 && currentIndex < playlist.size()) {
                sb.append("当前正在播放: 《").append(displayName(playlist.get(currentIndex))).append("》(").append(modeLabel(playMode)).append(")；");
            } else if (playState == ST_PAUSED && currentIndex >= 0 && currentIndex < playlist.size()) {
                sb.append("当前已暂停: 《").append(displayName(playlist.get(currentIndex))).append("》；");
            } else {
                sb.append("当前未在播放；");
            }
        }
        if (sr.files.isEmpty()) {
            sb.append("未找到音频文件（请将音乐放到TF卡的 Music 文件夹或 Story 文件夹中）。");
            return sb.toString();
        }
        String q = (query != null) ? query.trim().toLowerCase(Locale.ROOT) : "";
        List<File> shown = new ArrayList<>();
        for (File f : sr.files) {
            if (q.isEmpty() || displayName(f).toLowerCase(Locale.ROOT).contains(q)) {
                shown.add(f);
            }
        }
        sb.append(sr.sourceLabel).append("共找到 ").append(shown.size()).append(" 首");
        if (!shown.isEmpty()) {
            sb.append("：");
            int limit = Math.min(shown.size(), 25);
            for (int i = 0; i < limit; i++) {
                if (i > 0) sb.append("、");
                sb.append(displayName(shown.get(i)));
            }
            if (shown.size() > limit) {
                sb.append(" 等共 ").append(shown.size()).append(" 首");
            }
        }
        return sb.toString();
    }

    public String getStatusSummary() {
        String tfRoot = findRemovableStorageRoot();
        synchronized (lock) {
            String tfStr = (tfRoot != null) ? "TF卡已插入" : "未插TF卡";
            if (playState == ST_PLAYING && currentIndex >= 0 && currentIndex < playlist.size()) {
                return tfStr + "，正在播放《" + displayName(playlist.get(currentIndex)) + "》(" + modeLabel(playMode) + ")";
            } else if (playState == ST_PAUSED && currentIndex >= 0 && currentIndex < playlist.size()) {
                return tfStr + "，已暂停《" + displayName(playlist.get(currentIndex)) + "》";
            }
            return tfStr + "，未播放";
        }
    }

    public String getStateString() {
        synchronized (lock) {
            if (playState == ST_PLAYING) return "playing";
            if (playState == ST_PAUSED) return "paused";
            return "stopped";
        }
    }

    public String getCurrentTitle() {
        synchronized (lock) {
            if (currentIndex >= 0 && currentIndex < playlist.size()) {
                return displayName(playlist.get(currentIndex));
            }
            return "";
        }
    }

    public String getPlayMode() {
        synchronized (lock) {
            return playMode;
        }
    }

    public String cycleMode() {
        synchronized (lock) {
            if (MODE_ORDER.equals(playMode)) playMode = MODE_RANDOM;
            else if (MODE_RANDOM.equals(playMode)) playMode = MODE_SINGLE;
            else playMode = MODE_ORDER;
            log("Cycle mode -> " + playMode);
            return modeLabel(playMode);
        }
    }

    public boolean isTfMounted() {
        return lastTfRoot != null || findRemovableStorageRoot() != null;
    }

    public boolean isPlaying() {
        synchronized (lock) {
            return playState == ST_PLAYING;
        }
    }

    public boolean isActive() {
        synchronized (lock) {
            return playState == ST_PLAYING || playState == ST_PAUSED;
        }
    }

    public String togglePlayPause() {
        synchronized (lock) {
            if (playState == ST_PLAYING && mp != null) {
                try { mp.pause(); } catch (Throwable ignored) {}
                playState = ST_PAUSED;
                log("Toggle -> PAUSED");
                if (cb != null) cb.onPlaybackStateChanged(false);
                return "PAUSED";
            } else if (playState == ST_PAUSED && mp != null) {
                try {
                    mp.start();
                    playState = ST_PLAYING;
                    log("Toggle -> RESUMED");
                    if (cb != null) cb.onPlaybackStateChanged(true);
                    return "RESUMED";
                } catch (Throwable t) {
                    log("Toggle resume err, restarting track: " + t);
                }
            }
        }
        String r = preparePlay("all", "", null);
        if (hasPreparedOrPaused()) {
            startPreparedOrCurrent();
            return "STARTED: " + r;
        }
        return "EMPTY: " + r;
    }

    public boolean hasPreparedOrPaused() {
        synchronized (lock) {
            return preparedFile != null || (playState == ST_PAUSED && mp != null);
        }
    }

    public void startPreparedOrCurrent() {
        File toPlay = null;
        synchronized (lock) {
            if (preparedFile != null) {
                toPlay = preparedFile;
                preparedFile = null;
            } else if (playState == ST_PAUSED && mp != null) {
                try {
                    mp.start();
                    playState = ST_PLAYING;
                    log("Resumed paused track");
                    if (cb != null) cb.onPlaybackStateChanged(true);
                    return;
                } catch (Throwable t) {
                    log("Resume failed, reopening: " + t);
                    if (currentIndex >= 0 && currentIndex < playlist.size()) {
                        toPlay = playlist.get(currentIndex);
                    }
                }
            } else if (currentIndex >= 0 && currentIndex < playlist.size()) {
                toPlay = playlist.get(currentIndex);
            }
        }
        if (toPlay != null) {
            playFileNow(toPlay);
        }
    }

    private void playFileNow(File f) {
        new Thread(() -> {
            synchronized (lock) {
                releasePlayerLocked();
                if (f == null || !f.exists()) {
                    log("Track file missing: " + f);
                    playState = ST_STOPPED;
                    return;
                }
                FileInputStream fis = null;
                try {
                    MediaPlayer p = new MediaPlayer();
                    p.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
                    fis = new FileInputStream(f);
                    p.setDataSource(fis.getFD());
                    p.prepare();
                    p.start();
                    try { fis.close(); } catch (Throwable ignored) {}
                    fis = null;
                    this.mp = p;
                    this.playState = ST_PLAYING;
                    this.trackStartMs = System.currentTimeMillis();
                    log("Playing: " + f.getName() + " (" + (p.getDuration() / 1000) + "s)");
                    if (cb != null) cb.onPlaybackStateChanged(true);
                } catch (Throwable t) {
                    log("playFileNow(" + f.getName() + ") err: " + t);
                    if (fis != null) try { fis.close(); } catch (Throwable ignored) {}
                    releasePlayerLocked();
                    playState = ST_STOPPED;
                    if (cb != null) cb.onPlaybackStateChanged(false);
                }
            }
        }, "LocalMusicPlay").start();
    }

    public boolean pauseForVoice() {
        synchronized (lock) {
            if (playState == ST_PLAYING && mp != null) {
                try {
                    mp.pause();
                    playState = ST_PAUSED;
                    log("Paused local music for Xiaozhi voice session");
                    if (cb != null) cb.onPlaybackStateChanged(false);
                    return true;
                } catch (Throwable t) {
                    log("pauseForVoice warn: " + t);
                }
            }
            return false;
        }
    }

    public String pauseUser() {
        synchronized (lock) {
            preparedFile = null;
            if (playState == ST_PLAYING && mp != null) {
                try { mp.pause(); } catch (Throwable ignored) {}
                playState = ST_PAUSED;
                log("Paused by user");
                if (cb != null) cb.onPlaybackStateChanged(false);
                return "已暂停本地音乐播放";
            } else if (playState == ST_PAUSED) {
                return "本地音乐已经是暂停状态";
            }
            return "当前没有正在播放的本地音乐";
        }
    }

    public String resumeUser() {
        synchronized (lock) {
            if (playState == ST_PAUSED && mp != null) {
                String name = (currentIndex >= 0 && currentIndex < playlist.size()) ? displayName(playlist.get(currentIndex)) : "本地音乐";
                return "即将继续播放《" + name + "》";
            }
            if (playState == ST_PLAYING && currentIndex >= 0 && currentIndex < playlist.size()) {
                return "正在播放《" + displayName(playlist.get(currentIndex)) + "》";
            }
            return preparePlay("all", "", playMode);
        }
    }

    public void resumeIfPaused() {
        synchronized (lock) {
            if (playState == ST_PAUSED && mp != null) {
                try {
                    mp.start();
                    playState = ST_PLAYING;
                    log("Auto-resumed local music after voice session");
                    if (cb != null) cb.onPlaybackStateChanged(true);
                } catch (Throwable t) {
                    log("resumeIfPaused warn: " + t);
                }
            }
        }
    }

    public String stop() {
        synchronized (lock) {
            preparedFile = null;
            boolean wasActive = (playState != ST_STOPPED);
            releasePlayerLocked();
            playState = ST_STOPPED;
            log("Stopped local music");
            if (cb != null) cb.onPlaybackStateChanged(false);
            return wasActive ? "已停止本地音乐播放" : "当前没有正在播放的本地音乐";
        }
    }

    private void releasePlayerLocked() {
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
            mp = null;
        }
    }

    /**
     * Lightweight pure-procfs check for removable TF card mount point (zero VFAT disk I/O or SELinux
     * directory traversal while music is actively streaming).
     */
    private String findMountedTfFromProcMounts() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/mounts"), StandardCharsets.UTF_8))) {
            String line;
            String fallback = null;
            while ((line = br.readLine()) != null) {
                String[] parts = line.split("\\s+");
                if (parts.length < 3) continue;
                String mpPath = parts[1];
                String fsType = parts[2];
                if (mpPath.startsWith("/mnt/media_rw/")) {
                    String name = mpPath.substring("/mnt/media_rw/".length());
                    if (!name.isEmpty() && !name.contains("/")) {
                        return mpPath;
                    }
                } else if (mpPath.startsWith("/storage/") && !mpPath.equals("/storage/emulated")
                        && !mpPath.equals("/storage/self") && !mpPath.equals("/storage/sdcard0")) {
                    if (!"tmpfs".equals(fsType)) {
                        fallback = mpPath;
                    }
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void startWatcherThread() {
        new Thread(() -> {
            long lastTfCheckMs = System.currentTimeMillis();
            while (true) {
                try {
                    boolean activePlaying = isPlaying();
                    Thread.sleep(activePlaying ? 800L : 3500L);

                    // 1. Every ~4s: monitor TF card hot-plug / unplug via pure /proc/mounts (zero SD I/O while playing!)
                    long now = System.currentTimeMillis();
                    if (now - lastTfCheckMs >= 4000L) {
                        lastTfCheckMs = now;
                        String curTf = findMountedTfFromProcMounts();
                        if (curTf != null && lastTfRoot == null) {
                            log("TF card INSERTED at " + curTf);
                            if (cb != null) cb.playPrompt("sdcard_in.mp3", new double[]{523.25, 783.99}, 100);
                        } else if (curTf == null && lastTfRoot != null) {
                            log("TF card REMOVED (was " + lastTfRoot + ")");
                            boolean shouldStop;
                            synchronized (lock) {
                                shouldStop = playingFromTf && (playState != ST_STOPPED);
                            }
                            if (shouldStop) stop();
                            if (cb != null) cb.playPrompt("sdcard_out.mp3", new double[]{783.99, 523.25}, 100);
                        }
                        lastTfRoot = curTf;
                    }

                    // 2. Detect track completion and auto-advance to next track!
                    File nextToPlay = null;
                    synchronized (lock) {
                        if (playState == ST_PLAYING && mp != null) {
                            long elapsed = System.currentTimeMillis() - trackStartMs;
                            if (elapsed > 1500) {
                                boolean playing = false;
                                int dur = 0;
                                int pos = 0;
                                try {
                                    playing = mp.isPlaying();
                                    dur = mp.getDuration();
                                    pos = mp.getCurrentPosition();
                                } catch (Throwable ignored) {}
                                if (!playing || (dur > 1000 && pos >= dur - 350)) {
                                    if (!playlist.isEmpty()) {
                                        if (MODE_SINGLE.equals(playMode)) {
                                            // Keep same index
                                        } else if (MODE_RANDOM.equals(playMode) && playlist.size() > 1) {
                                            int next = rng.nextInt(playlist.size());
                                            if (next == currentIndex) next = (next + 1) % playlist.size();
                                            currentIndex = next;
                                        } else {
                                            currentIndex = (currentIndex + 1) % playlist.size();
                                        }
                                        nextToPlay = playlist.get(currentIndex);
                                        playState = ST_STOPPED; // avoid duplicate trigger while playFileNow runs
                                        log("Track finished -> auto-advancing to [" + (currentIndex + 1) + "/" + playlist.size() + "] " + nextToPlay.getName());
                                    } else {
                                        releasePlayerLocked();
                                        playState = ST_STOPPED;
                                        if (cb != null) cb.onPlaybackStateChanged(false);
                                    }
                                }
                            }
                        }
                    }
                    if (nextToPlay != null) {
                        playFileNow(nextToPlay);
                    }
                } catch (Throwable t) {
                    log("Watcher warn: " + t.getMessage());
                }
            }
        }, "LocalMusicWatcher").start();
    }
}
