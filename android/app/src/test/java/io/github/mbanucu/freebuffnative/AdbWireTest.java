package io.github.mbanucu.freebuffnative;

import static org.junit.Assert.assertEquals;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;

import org.junit.Test;

/**
 * The byte-level contract of the ADB client: one message header, the byte-sum
 * check, and Android's public key struct. No socket and no device.
 */
public final class AdbWireTest {

    @Test
    public void messagesCarryTheComplementMagicAndTheByteSum() {
        byte[] payload = "host::\u0000".getBytes(StandardCharsets.UTF_8);

        byte[] message = AdbClient.message(
                AdbClient.A_CNXN, AdbClient.VERSION, AdbClient.MAX_DATA, payload);

        ByteBuffer buffer = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(AdbClient.A_CNXN, buffer.getInt());
        assertEquals(AdbClient.VERSION, buffer.getInt());
        assertEquals(AdbClient.MAX_DATA, buffer.getInt());
        assertEquals(payload.length, buffer.getInt());
        assertEquals(AdbClient.checksum(payload), buffer.getInt());
        assertEquals(AdbClient.A_CNXN ^ 0xffffffff, buffer.getInt());
        assertEquals(AdbClient.HEADER + payload.length, message.length);
    }

    @Test
    public void theCheckSumsBytesNotAReversedWord() {
        assertEquals(0x1fe, AdbClient.checksum(new byte[] {(byte) 0xff, (byte) 0xff}));
        assertEquals(2, AdbClient.checksum(new byte[] {0x01, 0x00, 0x01}));
        assertEquals(0, AdbClient.checksum(new byte[0]));
    }

    @Test
    public void publicKeyUsesTheAndroidStruct() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) pair.getPublic();
        BigInteger modulus = publicKey.getModulus();

        byte[] encoded = AdbKey.androidPublicKey(publicKey);

        assertEquals(4 + 4 + 256 + 256 + 4, encoded.length);
        ByteBuffer buffer = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0, buffer.getInt());
        int n0inv = buffer.getInt();
        byte[] modulusLittle = new byte[256];
        buffer.get(modulusLittle);
        byte[] rrLittle = new byte[256];
        buffer.get(rrLittle);
        assertEquals(65537, buffer.getInt());

        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger product = modulus.mod(two32)
                .multiply(BigInteger.valueOf(n0inv & 0xffffffffL)).mod(two32);
        assertEquals("n0inv must be -1/n mod 2^32", two32.subtract(BigInteger.ONE), product);

        assertEquals(modulus, new BigInteger(1, reversed(modulusLittle)));
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(modulus),
                new BigInteger(1, reversed(rrLittle)));
    }

    private static byte[] reversed(byte[] little) {
        byte[] big = new byte[little.length];
        for (int i = 0; i < little.length; i++) {
            big[i] = little[little.length - 1 - i];
        }
        return big;
    }
}
