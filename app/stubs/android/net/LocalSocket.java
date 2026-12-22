package android.net;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
public class LocalSocket implements Closeable {
    public LocalSocket() {}
    public void connect(LocalSocketAddress endpoint) throws IOException {}
    public void setSoTimeout(int n) throws IOException {}
    public InputStream getInputStream() throws IOException { return null; }
    public OutputStream getOutputStream() throws IOException { return null; }
    public void close() throws IOException {}
}
