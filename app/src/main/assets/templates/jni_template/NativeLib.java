// Java 调用示例（仅供参考，实际使用需在 Android Studio 项目中集成）
public class NativeLib {
    static {
        System.loadLibrary("{{LIB_NAME}}");
    }

    public native int nativeAdd(int a, int b);
    public native int nativeMul(int a, int b);
    public native String nativeVersion();
}