package io.github.mbanucu.freebuffnative;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.util.Arrays;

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

    static final int VERSION = 0x01000001;
    static final int MAX_DATA = 256 * 1024;

    /** Header size of one ADB message. */
    static final int HEADER = 24;

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final KeyPair key;
    private boolean sentSignature;
    private boolean sentPublicKey;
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
        } catch (IOException | RuntimeException | java.security.GeneralSecurityException failed) {
            socket.close();
            throw failed;
        }
    }

    private void handshake() throws IOException, java.security.GeneralSecurityException {
        send(A_CNXN, VERSION, MAX_DATA, "host::\u0000".getBytes(StandardCharsets.UTF_8));
        while (true) {
            Packet packet;
            try {
                packet = read();
            } catch (EOFException closed) {
                // adbd drops the connection instead of asking again when the
                // prompt is dismissed; either way the key was not granted.
                throw sentPublicKey ? new NotAuthorizedException() : closed;
            }
            if (packet.command == A_CNXN) {
                return;
            }
            if (packet.command != A_AUTH || packet.arg0 != AUTH_TOKEN) {
                continue;
            }
            switch (authStep(sentSignature, sentPublicKey)) {
                case SIGNATURE:
                    send(A_AUTH, AUTH_SIGNATURE, 0, sign(packet.data));
                    sentSignature = true;
                    break;
                case PUBLIC_KEY:
                    send(A_AUTH, AUTH_RSA_PUBLIC, 0, AdbKey.publicKeyPayload(key));
                    sentPublicKey = true;
                    break;
                default:
                    throw new NotAuthorizedException();
            }
        }
    }

    /** What the client has left to answer when adbd asks for a key again. */
    enum AuthStep {
        /** Sign the token with the app's key. */
        SIGNATURE,
        /** Offer the public key so the device can prompt for it. */
        PUBLIC_KEY,
        /** adbd asked twice more, so the prompt was dismissed or declined. */
        DECLINED
    }

    /**
     * Chooses the answer to an {@code A_AUTH} token from what was sent already.
     *
     * <p>adbd asks once for a signature and once more for the public key; a
     * third request means the user dismissed the prompt or pressed Cancel,
     * because a pending prompt keeps adbd quiet.
     *
     * @param sentSignature whether the signature went out
     * @param sentPublicKey whether the public key went out
     * @return the step to run
     */
    static AuthStep authStep(boolean sentSignature, boolean sentPublicKey) {
        if (!sentSignature) {
            return AuthStep.SIGNATURE;
        }
        return sentPublicKey ? AuthStep.DECLINED : AuthStep.PUBLIC_KEY;
    }

    /**
     * The device did not grant this key, so the authorisation prompt was
     * dismissed or answered with Cancel.
     */
    static final class NotAuthorizedException extends IOException {
        NotAuthorizedException() {
            super("the device did not grant the adb key");
        }
    }

    /** A SHA-1 DigestInfo with room for a 20-byte digest. */
    private static final byte[] SHA1_DIGEST_INFO = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
            0x05, 0x00, 0x04, 0x14,
    };

    private byte[] sign(byte[] token) throws java.security.GeneralSecurityException {
        return signToken((RSAPrivateKey) key.getPrivate(), token);
    }

    /**
     * Signs an authentication token the way the adb client does.
     *
     * <p>adbd sends a 20-byte token and compares it with the digest carried by
     * the signature, without hashing it again. A plain {@code SHA1withRSA}
     * signature hashes the token a second time, so adbd cannot match it and
     * asks for authorisation on every connection, even for a key it has already
     * stored. Here the token itself is wrapped in a SHA-1 DigestInfo and raised
     * to the private exponent.
     *
     * @param privateKey the app's signing key
     * @param token the token from the device
     * @return the PKCS#1 v1.5 signature, as wide as the modulus
     */
    static byte[] signToken(RSAPrivateKey privateKey, byte[] token)
            throws java.security.GeneralSecurityException {
        int size = (privateKey.getModulus().bitLength() + 7) / 8;
        int padding = size - 3 - SHA1_DIGEST_INFO.length - token.length;
        if (padding < 8) {
            throw new java.security.SignatureException("key too small for an adb token");
        }
        byte[] block = new byte[size];
        block[1] = 1;
        Arrays.fill(block, 2, 2 + padding, (byte) 0xff);
        System.arraycopy(SHA1_DIGEST_INFO, 0, block, 3 + padding, SHA1_DIGEST_INFO.length);
        System.arraycopy(token, 0, block, 3 + padding + SHA1_DIGEST_INFO.length, token.length);

        byte[] signature = new BigInteger(1, block)
                .modPow(privateKey.getPrivateExponent(), privateKey.getModulus())
                .toByteArray();
        byte[] result = new byte[size];
        int length = Math.min(signature.length, size);
        System.arraycopy(signature, signature.length - length, result, size - length, length);
        return result;
    }

    /**
     * Runs one shell command and returns everything it printed.
     *
     * <p>Only packets that carry this stream's id are consumed: a late write or
     * close from the previous command would otherwise end this one early and
     * return empty output.
     *
     * @param command the command, run by {@code sh}
     * @return stdout and stderr joined as UTF-8
     * @throws IOException when adbd refuses the stream or the socket fails
     */
    String exec(String command) throws IOException {
        int local = nextLocalId++;
        send(A_OPEN, local, 0, ("shell:" + command + "\u0000")
                .getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        boolean opened = false;
        while (true) {
            Packet packet = read();
            if (!forStream(packet, local)) {
                continue;
            }
            if (packet.command == A_OKAY) {
                opened = true;
            } else if (packet.command == A_WRTE) {
                opened = true;
                output.write(packet.data);
                send(A_OKAY, local, packet.arg0, new byte[0]);
            } else if (packet.command == A_CLSE) {
                if (!opened) {
                    throw new IOException("adbd refused the shell stream");
                }
                return output.toString("UTF-8");
            }
        }
    }

    /**
     * Whether a packet from adbd belongs to the stream we opened locally.
     *
     * <p>adbd fills {@code arg0} with its own stream id and puts our id in
     * {@code arg1}; only the latter identifies the command being run.
     *
     * @param packet a packet read from adbd
     * @param localId the id this client put in {@code A_OPEN}
     * @return true for an OKAY, WRTE or CLSE belonging to that stream
     */
    static boolean forStream(Packet packet, int localId) {
        if (packet.arg1 != localId) {
            return false;
        }
        return packet.command == A_OKAY
                || packet.command == A_WRTE
                || packet.command == A_CLSE;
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
