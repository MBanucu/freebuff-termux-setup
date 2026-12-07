package io.github.mbanucu.freebuffnative;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;
import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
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
    public void theAuthPayloadEndsWithNulNotANewline() {
        byte[] payload = AdbKey.authPayload("QUJD freebuff-setup");

        assertEquals("QUJD freebuff-setup",
                new String(payload, 0, payload.length - 1, StandardCharsets.UTF_8));
        assertEquals(0, payload[payload.length - 1]);
        assertFalse(new String(payload, StandardCharsets.UTF_8).contains("\n"));
    }

    @Test
    public void packetsBelongOnlyToTheStreamNamedByTheirRemoteId() {
        assertTrue(AdbClient.forStream(
                new AdbClient.Packet(AdbClient.A_WRTE, 9, 3, new byte[0]), 3));
        assertTrue(AdbClient.forStream(
                new AdbClient.Packet(AdbClient.A_OKAY, 9, 3, new byte[0]), 3));
        assertFalse(AdbClient.forStream(
                new AdbClient.Packet(AdbClient.A_CLSE, 9, 4, new byte[0]), 3));
        assertFalse(AdbClient.forStream(
                new AdbClient.Packet(AdbClient.A_CNXN, 0, 3, new byte[0]), 3));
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
        // adbd's android_pubkey_decode rejects a key whose length word is not
        // 64, and an undecodable key can never verify a later signature.
        assertEquals(64, buffer.getInt());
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

    @Test
    public void theSignatureCarriesTheTokenInsteadOfItsHash() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        byte[] token = "0123456789abcdefghij".getBytes(StandardCharsets.US_ASCII);

        byte[] signature = AdbClient.signToken((RSAPrivateKey) pair.getPrivate(), token);

        RSAPublicKey publicKey = (RSAPublicKey) pair.getPublic();
        byte[] block = new BigInteger(1, signature)
                .modPow(publicKey.getPublicExponent(), publicKey.getModulus())
                .toByteArray();
        // Strip the sign byte BigInteger may add, then rebuild the 256-byte block.
        byte[] encoded = new byte[256];
        int length = Math.min(block.length, 256);
        System.arraycopy(block, block.length - length, encoded, 256 - length, length);

        assertEquals(0, encoded[0]);
        assertEquals(1, encoded[1]);
        byte[] digestInfo = Arrays.copyOfRange(encoded, encoded.length - 35, encoded.length);
        // adbd compares the token it sent with the digest in the signature, so
        // the token itself has to follow the SHA-1 DigestInfo header.
        assertEquals("3021300906052b0e03021a05000414",
                bytesToHex(Arrays.copyOfRange(digestInfo, 0, 15)));
        assertEquals(bytesToHex(token), bytesToHex(Arrays.copyOfRange(digestInfo, 15, 35)));
    }

    @Test
    public void aSecondKeyRequestMeansThePromptWasDismissed() {
        assertEquals(AdbClient.AuthStep.SIGNATURE, AdbClient.authStep(false, false));
        assertEquals(AdbClient.AuthStep.PUBLIC_KEY, AdbClient.authStep(true, false));
        // adbd only asks again after the prompt was dismissed or declined.
        assertEquals(AdbClient.AuthStep.DECLINED, AdbClient.authStep(true, true));
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(String.format("%02x", b));
        }
        return out.toString();
    }

    private static byte[] reversed(byte[] little) {
        byte[] big = new byte[little.length];
        for (int i = 0; i < little.length; i++) {
            big[i] = little[little.length - 1 - i];
        }
        return big;
    }
}
