import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Minimal pure-JDK APK Signature Scheme v2 signer (RSASSA-PKCS1-v1_5 with SHA-256, algo 0x0103).
 */
public class ApkV2Signer {
    private static final int APK_SIG_SCHEME_V2_BLOCK_ID = 0x7109871A;
    private static final int SIG_RSA_PKCS1_V1_5_WITH_SHA256 = 0x0103;
    private static final int CHUNK_SIZE = 1024 * 1024; // 1 MiB
    private static final byte[] APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".getBytes();
    private static final int EOCD_SIG = 0x06054B50;
    private static final int EOCD_CD_OFFSET_FIELD = 16;

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            System.err.println("Usage: ApkV2Signer <in.apk> <out.apk> <keystore.p12> <storepass> <alias>");
            System.exit(1);
        }
        Path inApk = Path.of(args[0]);
        Path outApk = Path.of(args[1]);
        Path ksPath = Path.of(args[2]);
        char[] pass = args[3].toCharArray();
        String alias = args[4];

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var is = Files.newInputStream(ksPath)) {
            ks.load(is, pass);
        }
        PrivateKey privateKey = (PrivateKey) ks.getKey(alias, pass);
        Certificate cert = ks.getCertificate(alias);
        PublicKey publicKey = cert.getPublicKey();
        if (privateKey == null || cert == null) {
            throw new IllegalStateException("Key/certificate not found for alias: " + alias);
        }

        byte[] apk = Files.readAllBytes(inApk);
        int eocdOff = findEocd(apk);
        if (eocdOff < 0) {
            throw new IllegalStateException("EOCD not found");
        }
        ByteBuffer eocdBuf = ByteBuffer.wrap(apk).order(ByteOrder.LITTLE_ENDIAN);
        int cdSize = eocdBuf.getInt(eocdOff + 12);
        int cdOff = eocdBuf.getInt(eocdOff + EOCD_CD_OFFSET_FIELD);
        if (cdOff + cdSize != eocdOff) {
            throw new IllegalStateException("Unexpected CD layout: cdOff=" + cdOff + " cdSize=" + cdSize + " eocdOff=" + eocdOff);
        }

        // Section 1: [0, cdOff)
        // Section 2: [cdOff, eocdOff)
        // Section 3: [eocdOff, apk.length) with cdOffset set to APK Signing Block start (= cdOff)
        byte[] eocdForHash = Arrays.copyOfRange(apk, eocdOff, apk.length);
        ByteBuffer.wrap(eocdForHash).order(ByteOrder.LITTLE_ENDIAN).putInt(EOCD_CD_OFFSET_FIELD, cdOff);

        byte[] rootDigest = computeContentDigestSha256(
                new byte[][]{
                        Arrays.copyOfRange(apk, 0, cdOff),
                        Arrays.copyOfRange(apk, cdOff, eocdOff),
                        eocdForHash
                }
        );

        // signedData = len-prefixed(digests) + len-prefixed(certificates) + len-prefixed(additionalAttributes)
        byte[] digestPair = concat(
                u32le(SIG_RSA_PKCS1_V1_5_WITH_SHA256),
                lenPrefixed(rootDigest)
        );
        byte[] digests = lenPrefixed(digestPair);
        byte[] certificates = lenPrefixed(cert.getEncoded());
        byte[] additionalAttrs = new byte[0];
        byte[] signedData = concat(
                lenPrefixed(digests),
                lenPrefixed(certificates),
                lenPrefixed(additionalAttrs)
        );

        // Sign signedData with SHA256withRSA
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(privateKey);
        sig.update(signedData);
        byte[] sigBytes = sig.sign();

        byte[] signaturePair = concat(
                u32le(SIG_RSA_PKCS1_V1_5_WITH_SHA256),
                lenPrefixed(sigBytes)
        );
        byte[] signatures = lenPrefixed(signaturePair);
        byte[] publicKeyBytes = publicKey.getEncoded();

        byte[] signer = concat(
                lenPrefixed(signedData),
                lenPrefixed(signatures),
                lenPrefixed(publicKeyBytes)
        );
        byte[] signers = lenPrefixed(signer);
        byte[] v2Value = lenPrefixed(signers);

        byte[] signingBlock = buildApkSigningBlock(APK_SIG_SCHEME_V2_BLOCK_ID, v2Value);

        // Assemble final APK: [before CD] + [signingBlock] + [CD] + [EOCD with updated cdOff]
        byte[] finalEocd = Arrays.copyOfRange(apk, eocdOff, apk.length);
        ByteBuffer.wrap(finalEocd).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(EOCD_CD_OFFSET_FIELD, cdOff + signingBlock.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream(apk.length + signingBlock.length);
        out.write(apk, 0, cdOff);
        out.write(signingBlock);
        out.write(apk, cdOff, eocdOff - cdOff);
        out.write(finalEocd);
        Files.write(outApk, out.toByteArray());

        System.out.println("Signed v2 APK: " + outApk + " (" + out.size() + " bytes, sigBlock=" + signingBlock.length + " bytes)");
        System.out.println("  origCdOff=" + cdOff + " newCdOff=" + (cdOff + signingBlock.length) + " cdSize=" + cdSize);
    }

    private static int findEocd(byte[] apk) {
        int maxSearch = Math.min(apk.length - 22, 65535);
        for (int i = apk.length - 22; i >= apk.length - 22 - maxSearch; i--) {
            if ((apk[i] & 0xFF) == (EOCD_SIG & 0xFF)
                    && (apk[i + 1] & 0xFF) == ((EOCD_SIG >>> 8) & 0xFF)
                    && (apk[i + 2] & 0xFF) == ((EOCD_SIG >>> 16) & 0xFF)
                    && (apk[i + 3] & 0xFF) == ((EOCD_SIG >>> 24) & 0xFF)) {
                int commentLen = ((apk[i + 20] & 0xFF) | ((apk[i + 21] & 0xFF) << 8));
                if (i + 22 + commentLen == apk.length) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static byte[] computeContentDigestSha256(byte[][] sections) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        List<byte[]> chunkDigests = new ArrayList<>();
        for (byte[] sec : sections) {
            int off = 0;
            while (off < sec.length) {
                int len = Math.min(CHUNK_SIZE, sec.length - off);
                md.reset();
                md.update((byte) 0xA5);
                md.update(u32le(len));
                md.update(sec, off, len);
                chunkDigests.add(md.digest());
                off += len;
            }
        }
        md.reset();
        md.update((byte) 0x5A);
        md.update(u32le(chunkDigests.size()));
        for (byte[] d : chunkDigests) {
            md.update(d);
        }
        return md.digest();
    }

    private static byte[] buildApkSigningBlock(int id, byte[] value) {
        // ID-value pair: uint64 length (4 + value.length) + uint32 id + value
        byte[] pair = concat(
                u64le(4L + value.length),
                u32le(id),
                value
        );
        // size_of_block = len(pairs) + 8 (trailing size) + 16 (magic)
        long sizeOfBlock = pair.length + 8L + 16L;
        return concat(
                u64le(sizeOfBlock),
                pair,
                u64le(sizeOfBlock),
                APK_SIG_BLOCK_MAGIC
        );
    }

    private static byte[] lenPrefixed(byte[] data) {
        return concat(u32le(data.length), data);
    }

    private static byte[] u32le(int v) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
    }

    private static byte[] u64le(long v) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array();
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }
}
