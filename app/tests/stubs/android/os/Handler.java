package android.os;

/** Desktop stand-in for the tests: posted work runs at once, on the posting thread. */
public class Handler {
    public Handler(Looper looper) {}

    public final boolean post(Runnable r) {
        r.run();
        return true;
    }
}
