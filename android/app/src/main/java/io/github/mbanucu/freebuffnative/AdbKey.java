package io.github.mbanucu.freebuffnative;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * The RSA key this app presents to adbd.
 *
 * <p>ADB authorises a host by its public key. Android keeps the accepted keys
 * on the device; a new key makes adbd show the "Allow USB debugging?" prompt
 * once. The key pair therefore has to survive restarts, or every run would ask
 * again, so it lives in the app's private files.
 *
 * <p>This class also encodes the public key in ADB's own binary format, which
 * is what an {@code A_AUTH} public-key packet carries.
 */
final class AdbKey {

    private static final String PRIVATE = "adb-key.pk8";
    private static final String PUBLIC = "adb-key.pub";

    /** 2048-bit modulus, counted in 32-bit words as adbd's parser expects. */
    private static final int MODULUS_WORDS = 2048 / 32;

    private AdbKey() {
    }

    /**
     * Loads the stored key pair, generating it on first use.
     *
     * <p>Reads and writes go through plain streams rather than
     * {@code java.nio.file}, which only exists from API 26 while the app runs on
     * API 24. A stored pair that cannot be parsed is replaced: adbd asks once
     * more, which is better than a permanent crypto error.
     */
    static KeyPair load(Context context) throws GeneralSecurityException, IOException {
        File directory = context.getFilesDir();
        File privateFile = new File(directory, PRIVATE);
        File publicFile = new File(directory, PUBLIC);
        if (privateFile.isFile() && publicFile.isFile()) {
            try {
                KeyFactory factory = KeyFactory.getInstance("RSA");
                PrivateKey key = factory.generatePrivate(
                        new PKCS8EncodedKeySpec(read(privateFile)));
                PublicKey certificate = factory.generatePublic(
                        new X509EncodedKeySpec(read(publicFile)));
                return new KeyPair(certificate, key);
            } catch (GeneralSecurityException | IOException unusable) {
                // Half-written or foreign files; generate a fresh pair below.
            }
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        write(privateFile, pair.getPrivate().getEncoded());
        write(publicFile, pair.getPublic().getEncoded());
        return pair;
    }

    private static byte[] read(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** Writes through a sibling file so a crash never leaves half a key. */
    private static void write(File file, byte[] bytes) throws IOException {
        File temporary = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(bytes);
            out.getFD().sync();
        }
        if (!temporary.renameTo(file)) {
            temporary.delete();
            throw new IOException("cannot replace " + file.getName());
        }
    }

    /**
     * The ADB public key payload for {@code A_AUTH} type 3.
     *
     * <p>adbd base64-decodes the first token of the payload and reads the
     * {@code RSAPublicKey} struct from it: a padding word, {@code n0inv}, the
     * modulus and the Montgomery R² parameter as little-endian 32-bit words, and
     * the exponent.
     *
     * @param key the key pair
     * @return the payload adbd expects for AUTH_TYPE_RSA_PUBLIC
     */
    static byte[] publicKeyPayload(KeyPair key) {
        RSAPublicKey publicKey = (RSAPublicKey) key.getPublic();
        byte[] encoded = androidPublicKey(publicKey);
        String text = Base64.encodeToString(encoded, Base64.NO_WRAP) + " freebuff-setup";
        return authPayload(text);
    }

    /**
     * Terminates an AUTH public-key payload with NUL.
     *
     * <p>adbd reads the payload as a C string ({@code std::string(data)}), and
     * AOSP's own client sends {@code key.size() + 1}; a newline terminator makes
     * adbd read past the packet, so the key it stores is not the one that was
     * signed and every later connection asks for authorisation again.
     *
     * @param text the base64 key and its {@code user@host} suffix
     * @return the text followed by a single NUL byte
     */
    static byte[] authPayload(String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[body.length + 1];
        System.arraycopy(body, 0, payload, 0, body.length);
        return payload;
    }

    /**
     * Encodes a key in Android's {@code RSAPublicKey} binary format.
     *
     * @param key the public key
     * @return the 524-byte struct
     */
    static byte[] androidPublicKey(RSAPublicKey key) {
        BigInteger modulus = key.getModulus();
        BigInteger exponent = key.getPublicExponent();
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = two32.subtract(modulus.mod(two32).modInverse(two32)).mod(two32);
        BigInteger r = BigInteger.ONE.shiftLeft(2048);
        BigInteger rr = r.shiftLeft(2048).mod(modulus);

        ByteBuffer buffer = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        // The struct's first word is the modulus length in 32-bit words, which
        // adbd's android_pubkey_decode checks before it reads the key. A zero
        // there makes the key undecodable: adbd cannot match a later signature
        // against it, so every connection asks for authorisation again.
        buffer.putInt(MODULUS_WORDS);
        buffer.putInt(n0inv.intValue());
        buffer.put(toLittleEndian(modulus, 256));
        buffer.put(toLittleEndian(rr, 256));
        buffer.putInt(exponent.intValue());
        return buffer.array();
    }

    private static byte[] toLittleEndian(BigInteger value, int size) {
        byte[] big = value.toByteArray();
        int start = big.length > size ? big.length - size : 0;
        int length = big.length - start;
        byte[] little = new byte[size];
        for (int i = 0; i < length; i++) {
            little[i] = big[big.length - 1 - i];
        }
        return little;
    }
}
