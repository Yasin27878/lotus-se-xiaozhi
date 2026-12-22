package lotus;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

public class WsClient {
    public interface Listener {
        void onText(String text);
        void onBinary(byte[] data);
        void onClose(int code, String reason);
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom rng = new SecureRandom();
    private volatile boolean open = true;
    private final Object writeLock = new Object();

    public WsClient(String urlStr, Map<String, String> headers, int timeoutMs) throws Exception {
        URI uri = new URI(urlStr);
        boolean secure = "wss".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort();
        if (port <= 0) port = secure ? 443 : 80;
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();

        if (secure) {
            SSLSocket ssl = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
            ssl.connect(new InetSocketAddress(host, port), timeoutMs);
            try {
                SSLParameters params = ssl.getSSLParameters();
                params.setServerNames(java.util.Collections.singletonList(new SNIHostName(host)));
                ssl.setSSLParameters(params);
            } catch (Throwable ignored) {}
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            ssl.setSoTimeout(0);
            this.socket = ssl;
        } else {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            this.socket = s;
        }
        this.socket.setTcpNoDelay(true);
        this.in = new BufferedInputStream(socket.getInputStream(), 16384);
        this.out = socket.getOutputStream();

        byte[] keyBytes = new byte[16];
        rng.nextBytes(keyBytes);
        String wsKey = android.util.Base64.encodeToString(keyBytes, android.util.Base64.NO_WRAP);

        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host);
        if ((secure && port != 443) || (!secure && port != 80)) req.append(":").append(port);
        req.append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        req.append("\r\n");
        out.write(req.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();

        // Read HTTP response headers
        String statusLine = readHttpLine();
        if (statusLine == null || !statusLine.contains(" 101 ")) {
            closeQuietly();
            throw new IOException("WebSocket handshake failed: " + statusLine);
        }
        while (true) {
            String line = readHttpLine();
            if (line == null || line.isEmpty()) break;
        }
    }

    private String readHttpLine() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) return bos.size() == 0 ? null : new String(bos.toByteArray(), StandardCharsets.UTF_8);
            if (b == '\n' && prev == '\r') {
                byte[] arr = bos.toByteArray();
                return new String(arr, 0, Math.max(0, arr.length - 1), StandardCharsets.UTF_8);
            }
            bos.write(b);
            prev = b;
        }
    }

    public boolean isOpen() {
        return open && !socket.isClosed();
    }

    public void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] data) throws IOException {
        sendFrame(0x2, data);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        if (!open) throw new IOException("WebSocket closed");
        int len = payload.length;
        byte[] mask = new byte[4];
        rng.nextBytes(mask);

        synchronized (writeLock) {
            out.write(0x80 | (opcode & 0x0f));
            if (len < 126) {
                out.write(0x80 | len);
            } else if (len < 65536) {
                out.write(0x80 | 126);
                out.write((len >> 8) & 0xff);
                out.write(len & 0xff);
            } else {
                out.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) {
                    out.write((int) (((long) len >> (i * 8)) & 0xff));
                }
            }
            out.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            out.write(masked);
            out.flush();
        }
    }

    public void readLoop(Listener listener) {
        ByteArrayOutputStream frag = new ByteArrayOutputStream();
        int fragOpcode = -1;
        int closeCode = 1006;
        String closeReason = "";
        try {
            while (open) {
                int b0 = in.read();
                if (b0 < 0) { closeReason = "EOF(b0)"; break; }
                int b1 = in.read();
                if (b1 < 0) { closeReason = "EOF(b1)"; break; }

                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = ((in.read() & 0xff) << 8) | (in.read() & 0xff);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xff);
                }
                byte[] mask = null;
                if (masked) {
                    mask = readFully(4);
                }
                byte[] payload = readFully((int) len);
                if (masked && mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }

                if (opcode == 0x8) { // Close
                    if (payload.length >= 2) {
                        closeCode = ((payload[0] & 0xff) << 8) | (payload[1] & 0xff);
                        if (payload.length > 2) {
                            closeReason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                        }
                    } else {
                        closeCode = 1005;
                    }
                    break;
                } else if (opcode == 0x9) { // Ping -> Pong
                    try { sendFrame(0xA, payload); } catch (IOException ignored) {}
                } else if (opcode == 0xA) { // Pong
                    // ignore
                } else {
                    if (opcode != 0x0) {
                        frag.reset();
                        fragOpcode = opcode;
                    }
                    frag.write(payload);
                    if (fin) {
                        byte[] msg = frag.toByteArray();
                        frag.reset();
                        if (fragOpcode == 0x1) {
                            listener.onText(new String(msg, StandardCharsets.UTF_8));
                        } else if (fragOpcode == 0x2) {
                            listener.onBinary(msg);
                        }
                    }
                }
            }
        } catch (IOException e) {
            closeReason = e.getMessage() != null ? e.getMessage() : "IO error";
        } finally {
            open = false;
            closeQuietly();
            listener.onClose(closeCode, closeReason);
        }
    }

    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        return buf;
    }

    public void close() {
        if (!open) return;
        open = false;
        try {
            sendFrame(0x8, new byte[]{0x03, (byte) 0xe8}); // 1000 Normal Closure
        } catch (Throwable ignored) {}
        closeQuietly();
    }

    private void closeQuietly() {
        try { socket.close(); } catch (Throwable ignored) {}
    }
}
