package android.os;
public class Parcel {
    public static Parcel obtain() { return new Parcel(); }
    public void writeInterfaceToken(String interfaceName) {}
    public void writeInt(int val) {}
    public void readException() {}
    public void recycle() {}
}