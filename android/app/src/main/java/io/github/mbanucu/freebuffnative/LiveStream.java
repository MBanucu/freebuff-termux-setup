package io.github.mbanucu.freebuffnative;

import android.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The loopback socket a Termux command writes its output to.
 *
 * <p>A command started with {@code RUN_COMMAND} runs in Termux's process; it
 * cannot paint this app's views. The wrapper therefore opens
 * {@code /dev/tcp/127.0.0.1/<port>} and {@code tee}s the pseudo terminal into
 * it. This class listens on that port, decodes the bytes as UTF-8 and hands
 * them to the page, and writes typed keys back to the same socket, which the
 * wrapper made the program's stdin.
 *
 * <p>Loopback only: no remote host is contacted, and INTERNET is present for
 * exactly this socket.
 */
final class LiveStream implements Closeable {

    private static final String TAG = "FreebuffSetup";

    private final AtomicReference<Socket> connection = new AtomicReference<>();
    /** Writes are network I/O; the UI thread only enqueues them. */
    private final ExecutorService writes = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "freebuff-live-write");
        thread.setDaemon(true);
        return thread;
    });
    private ServerSocket server;
    private volatile boolean closed;
    private Consumer<String> onText;
    private Runnable onClosed;

    /**
     * Starts listening and returns the port the command has to connect to.
     *
     * <p>The port is chosen by the kernel and bound to 127.0.0.1, so it is not
     * reachable from another device and cannot collide with a fixed port.
     */
    int open(Consumer<String> onText) throws IOException {
        if (server != null) {
            throw new IllegalStateException("already open");
        }
        this.onText = onText;
        server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        Thread pump = new Thread(this::accept, "freebuff-live");
        pump.setDaemon(true);
        pump.start();
        return server.getLocalPort();
    }

    private void accept() {
        try {
            Socket socket = server.accept();
            socket.setTcpNoDelay(true);
            connection.set(socket);
            Log.i(TAG, "terminal stream connected");
            try (Reader reader = new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.UTF_8)) {
                char[] buffer = new char[4096];
                int read;
                while (!closed && (read = reader.read(buffer)) != -1) {
                    Consumer<String> listener = onText;
                    if (listener != null && read > 0) {
                        listener.accept(new String(buffer, 0, read));
                    }
                }
            }
        } catch (IOException ended) {
            if (!closed) {
                Log.w(TAG, "terminal stream ended: " + ended.getMessage());
            }
        } finally {
            connection.set(null);
            if (!closed && onClosed != null) {
                onClosed.run();
            }
        }
    }

    /** Queues typed keys for the program's stdin; written off the UI thread. */
    void send(byte[] bytes) {
        if (closed || bytes == null || bytes.length == 0) {
            return;
        }
        try {
            writes.execute(() -> write(bytes));
        } catch (RuntimeException closing) {
            // The activity closed between the check and the enqueue.
        }
    }

    private void write(byte[] bytes) {
        Socket socket = connection.get();
        if (socket == null || closed) {
            return;
        }
        try {
            socket.getOutputStream().write(bytes);
            socket.getOutputStream().flush();
        } catch (IOException gone) {
            connection.compareAndSet(socket, null);
            closeQuietly(socket);
        }
    }

    /** Called once, off the UI thread, when the command's side disconnects. */
    void setOnClosed(Runnable callback) {
        onClosed = callback;
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(server);
        server = null;
        Socket socket = connection.getAndSet(null);
        closeQuietly(socket);
        writes.shutdownNow();
        onText = null;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Nothing to do: the stream is going away either way.
        }
    }
}
