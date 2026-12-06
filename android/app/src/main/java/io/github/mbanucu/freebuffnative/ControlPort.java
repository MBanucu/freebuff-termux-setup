package io.github.mbanucu.freebuffnative;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The second loopback socket: how the app tells Termux the terminal's size.
 *
 * <p>{@code script} owns the pseudo terminal, so this app cannot call
 * {@code ioctl(TIOCSWINSZ)} on it. The command side runs a small reader that
 * receives {@code cols rows} lines and applies them with {@code stty}; this
 * class is the writing end. One line is queued per resize; a keyboard opening
 * or a rotation makes the grid narrower or shorter and the TUI redraws.
 */
final class ControlPort implements Closeable {

    private final ServerSocket server;
    private final Thread acceptor;
    /** Socket writes are network I/O, which StrictMode forbids on the UI thread. */
    private final ExecutorService writes = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "freebuff-control-write");
        thread.setDaemon(true);
        return thread;
    });
    private Socket client;
    private String latest;
    private volatile boolean closed;

    ControlPort() throws IOException {
        server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        acceptor = new Thread(this::accept, "freebuff-control");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return server.getLocalPort();
    }

    private void accept() {
        try {
            Socket socket = server.accept();
            socket.setTcpNoDelay(true);
            synchronized (this) {
                if (closed) {
                    socket.close();
                    return;
                }
                client = socket;
                // A resize can arrive before the command connects; keep the
                // latest grid and apply it as soon as there is a socket.
                if (latest != null) {
                    try {
                        writes.execute(this::flush);
                    } catch (RuntimeException closing) {
                        // Closing raced the accept; the socket is already gone.
                    }
                }
            }
        } catch (IOException ended) {
            // The activity is closing, or nobody connected; both are final.
        }
    }

    /** Queues one grid size; called from the UI thread, written off it. */
    void resize(int columns, int rows) {
        if (closed || columns <= 0 || rows <= 0) {
            return;
        }
        synchronized (this) {
            latest = columns + " " + rows + "\n";
        }
        try {
            writes.execute(this::flush);
        } catch (RuntimeException closing) {
            // The activity closed between the check and the enqueue.
        }
    }

    private synchronized void flush() {
        Socket socket = client;
        String line = latest;
        if (socket == null || line == null || closed) {
            return;
        }
        latest = null;
        try {
            OutputStream out = socket.getOutputStream();
            out.write(line.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException gone) {
            client = null;
            closeQuietly(socket);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        closeQuietly(server);
        Socket socket = client;
        client = null;
        closeQuietly(socket);
        writes.shutdownNow();
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Closing a loopback socket has nothing left to fail.
        }
    }
}
