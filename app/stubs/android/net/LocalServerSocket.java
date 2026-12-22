package android.net;
import java.io.Closeable;
import java.io.IOException;
public class LocalServerSocket implements Closeable {
    public LocalServerSocket(String name) throws IOException {}
    public LocalSocket accept() throws IOException { return null; }
    public void close() throws IOException {}
}