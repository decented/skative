import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.HexFormat;
import java.util.Properties;

/**
 * Read-only rehearsal on an offline restore. Always open the keystore beside
 * the restored properties, even if storeFile still names the live machine.
 */
class VerifyReleaseKey {
    static final String CERT = "ffe7b27f28c46ad870af0caa9d7e983e61780859aac4b250483125468b63073a";

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Supply one restored directory");
        Path root = Path.of(args[0]).toRealPath();
        Properties config = new Properties();
        try (InputStream in = Files.newInputStream(localFile(root, "keystore.properties"))) {
            config.load(in);
        }
        Path file = localFile(root, Path.of(config.getProperty("storeFile")).getFileName().toString());
        KeyStore store = KeyStore.getInstance(file.toFile(), config.getProperty("storePassword").toCharArray());
        String alias = config.getProperty("keyAlias");
        var cert = store.getCertificate(alias);
        if (cert == null) throw new IllegalStateException("Missing signing certificate");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
        if (!CERT.equals(digest)) throw new IllegalStateException("Wrong release certificate");

        // No APK, reusable signature or private key is written or printed.
        byte[] challenge = new byte[32];
        new SecureRandom().nextBytes(challenge);
        Signature proof = Signature.getInstance("SHA256withRSA");
        proof.initSign((PrivateKey) store.getKey(alias, config.getProperty("keyPassword").toCharArray()));
        proof.update(challenge);
        byte[] result = proof.sign();
        proof.initVerify(cert);
        proof.update(challenge);
        if (!proof.verify(result)) throw new IllegalStateException("Signing proof failed");
        System.out.println("Signing proof passed for Skative certificate SHA-256 " + digest);
    }

    private static Path localFile(Path root, String name) throws Exception {
        Path file = root.resolve(name);
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file) || !file.toRealPath().getParent().equals(root)) {
            throw new IllegalStateException("Expected a regular file inside the supplied directory");
        }
        return file;
    }
}
