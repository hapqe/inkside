package me.hapke.inkside;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** The network between a device and the computer, as bad as asked for. */
final class ChaosProxy implements AutoCloseable {
    enum Net {
        GOOD, SLOW,
        /** Connections break after a random number of bytes, going up or coming down. */
        FLAKY,
        /** The computer gets the request and does the work, the answer is lost. */
        DEAF,
        /** Nothing gets through; what is open breaks. */
        DOWN
    }

    final ServerSocket server;
    volatile int upstream;
    volatile Net net = Net.GOOD;
    final AtomicLong up = new AtomicLong(), down = new AtomicLong(), conns = new AtomicLong(), broken = new AtomicLong();
    /** Requests that change something on the computer, or fetch a file: what an agreed state has none of. */
    final AtomicLong transfers = new AtomicLong();
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final Random rnd;

    ChaosProxy(int upstream, long seed) throws Exception {
        this.upstream = upstream;
        rnd = new Random(seed);
        server = new ServerSocket(0, 200, java.net.InetAddress.getLoopbackAddress());
        thread(() -> {
            while (!server.isClosed()) {
                Socket s = server.accept();
                conns.incrementAndGet();
                thread(() -> serve(s));
            }
        });
    }

    interface Job {
        void run() throws Exception;
    }

    static void thread(Job j) {
        Thread t = new Thread(() -> {
            try {
                j.run();
            } catch (Exception ignored) {
            }
        }, "proxy");
        t.setDaemon(true);
        t.start();
    }

    int port() {
        return server.getLocalPort();
    }

    int openNow() {
        return open.size() / 2;
    }

    void set(Net n) {
        net = n;
        if (n == Net.DOWN) cutAll();
    }

    void cutAll() {
        for (Socket s : open) cut(s);
    }

    private void cut(Socket s) {
        try {
            s.setSoLinger(true, 0);
        } catch (Exception ignored) {
        }
        try {
            s.close();
        } catch (Exception ignored) {
        }
        open.remove(s);
    }

    private synchronized int random(int n) {
        return rnd.nextInt(n);
    }

    private void serve(Socket c) throws Exception {
        if (net == Net.DOWN) {
            cut(c);
            return;
        }
        Socket h = new Socket();
        try {
            h.connect(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), upstream), 3000);
        } catch (Exception e) {
            cut(c);
            return;
        }
        open.add(c);
        open.add(h);
        int cutUp = net == Net.FLAKY && random(3) == 0 ? random(8000) : Integer.MAX_VALUE;
        int cutDown = net == Net.FLAKY && random(3) == 0 ? random(8000) : net == Net.DEAF && random(2) == 0 ? 0 : Integer.MAX_VALUE;
        thread(() -> pump(c, h, true, cutUp));
        pump(h, c, false, cutDown);
    }

    private void pump(Socket from, Socket to, boolean isUp, int cutAfter) {
        long n = 0;
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] b = new byte[16384];
            int k;
            while ((k = in.read(b)) >= 0) {
                if (net == Net.SLOW) Thread.sleep(5 + random(40));
                if (isUp) {
                    String head = new String(b, 0, Math.min(k, 60), java.nio.charset.StandardCharsets.ISO_8859_1);
                    if (head.startsWith("POST /file") || head.startsWith("POST /fs") || head.startsWith("GET /file")) transfers.incrementAndGet();
                }
                if (n + k > cutAfter) {
                    out.write(b, 0, (int) Math.max(0, cutAfter - n));
                    broken.incrementAndGet();
                    break;
                }
                out.write(b, 0, k);
                n += k;
                (isUp ? up : down).addAndGet(k);
            }
        } catch (Exception ignored) {
        }
        cut(from);
        cut(to);
    }

    @Override
    public void close() throws Exception {
        server.close();
        for (Socket s : open) cut(s);
    }
}
