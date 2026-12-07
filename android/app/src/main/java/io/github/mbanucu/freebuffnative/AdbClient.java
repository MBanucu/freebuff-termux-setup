package io.github.mbanucu.freebuffnative;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;

/**
 * A minimal ADB client, used from inside the app.
 *
 * <p>It speaks the ADB transport over a TCP socket to adbd: it announces a
 * host connection, signs the authentication token with the app's key (asking
 * for the on-device authorisation prompt when the key is new), then opens a
 * {@code shell:} stream and reads the command output.
 *
 * <p>The class is deliberately small. It does not manage devices, sync files or
 * forward ports; it exists so the setup app can answer "is adb reachable and is
 * this device available" and run one repair command without a Termux shell.
 */
final class AdbClient implements Closeable {

    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_WRTE = 0x45545257;
    static final int A_CLSE = 0x45534c43;

    static final int AUTH_TOKEN = 1;
    static final int AUTH_SIGNATURE = 2;
    static final int AUTH_RSA_PUBLIC = 3;

    static final int VERSION = 0x01000000;
    static final int MAX_DATA = 4096;

    /** Header size of one ADB message. */
    static final int HEADER = 24;

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final KeyPair key;
    private boolean sentSignature;
    private int nextLocalId = 1;

    private AdbClient(Socket socket, KeyPair key)
            throws IOException, java.security.GeneralSecurityException {
        this.socket = socket;
        this.key = key;
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
        handshake();
    }

    /**
     * Connects to adbd and completes the authentication handshake.
     *
     * @param host the adbd host, usually {@code 127.0.0.1}
     * @param port the adb TCP port, usually 5555
     * @param key the app's ADB key pair
     * @param timeoutMillis socket timeout, including a first-time authorisation
     * @return the connected client
     */
    static AdbClient connect(String host, int port, KeyPair key, int timeoutMillis)
            throws IOException, java.security.GeneralSecurityException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), timeoutMillis);
        socket.setSoTimeout(timeoutMillis);
        try {
            return new AdbClient(socket, key);
        } catch (IOException | RuntimeException failed) {
            socket.close();
            throw failed;
        }
    }

    private void handshake() throws IOException, java.security.GeneralSecurityException {
        send(A_CNXN, VERSION, MAX_DATA, "host::\u0000".getBytes(StandardCharsets.UTF_8));
        while (true) {
            Packet packet = read();
            if (packet.command == A_CNXN) {
                return;
            }
            if (packet.command != A_AUTH || packet.arg0 != AUTH_TOKEN) {
                continue;
            }
            if (!sentSignature) {
                send(A_AUTH, AUTH_SIGNATURE, 0, sign(packet.data));
                sentSignature = true;
            } else {
                send(A_AUTH, AUTH_RSA_PUBLIC, 0, AdbKey.publicKeyPayload(key));
            }
        }
    }

    private byte[] sign(byte[] token) throws java.security.GeneralSecurityException {
        Signature signature = Signature.getInstance("SHA1withRSA");
        signature.initSign(key.getPrivate());
        signature.update(token);
        return signature.sign();
    }

    /**
     * Runs one shell command and returns everything it printed.
     *
     * @param command the command, run by {@code sh}
     * @return stdout and stderr joined as UTF-8
     */
    String exec(String command) throws IOException {
        int local = nextLocalId++;
        send(A_OPEN, local, 0, ("shell:" + command + "\u0000")
                .getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        while (true) {
            Packet packet = read();
            if (packet.command == A_WRTE) {
                output.write(packet.data);
                send(A_OKAY, local, packet.arg0, new byte[0]);
            } else if (packet.command == A_CLSE) {
                return output.toString("UTF-8");
            }
        }
    }

    private void send(int command, int arg0, int arg1, byte[] data) throws IOException {
        write(out, message(command, arg0, arg1, data));
    }

    private Packet read() throws IOException {
        byte[] header = new byte[HEADER];
        in.readFully(header);
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = buffer.getInt();
        int arg0 = buffer.getInt();
        int arg1 = buffer.getInt();
        int length = buffer.getInt();
        buffer.getInt();
        int magic = buffer.getInt();
        if (magic != (command ^ 0xffffffff)) {
            throw new IOException("bad ADB magic " + Integer.toHexString(magic));
        }
        if (length < 0 || length > 1024 * 1024) {
            throw new IOException("bad ADB payload length " + length);
        }
        byte[] data = new byte[length];
        if (length > 0) {
            try {
                in.readFully(data);
            } catch (EOFException ended) {
                throw new IOException("adbd closed the connection", ended);
            }
        }
        return new Packet(command, arg0, arg1, data);
    }

    static byte[] message(int command, int arg0, int arg1, byte[] data) {
        byte[] payload = data == null ? new byte[0] : data;
        ByteBuffer buffer = ByteBuffer.allocate(HEADER + payload.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(command);
        buffer.putInt(arg0);
        buffer.putInt(arg1);
        buffer.putInt(payload.length);
        buffer.putInt(checksum(payload));
        buffer.putInt(command ^ 0xffffffff);
        buffer.put(payload);
        return buffer.array();
    }

    /** The ADB data check is the sum of the payload bytes, not a CRC. */
    static int checksum(byte[] data) {
        int sum = 0;
        for (byte value : data) {
            sum += value & 0xff;
        }
        return sum;
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing a dead socket is not an error worth surfacing.
        }
    }

    private static void write(OutputStream out, byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    /** One ADB message. */
    static final class Packet {

        final int command;
        final int arg0;
        final int arg1;
        final byte[] data;

        Packet(int command, int arg0, int arg1, byte[] data) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }
}
