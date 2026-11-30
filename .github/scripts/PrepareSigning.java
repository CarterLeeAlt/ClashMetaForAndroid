import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Properties;

/** Prepare release signing from Actions secrets, validating identity before compilation. */
class PrepareSigning {
    private static final String CERTIFICATE_SHA256 =
        "23491b7fd24b0584845573beebeb39cce4bf1e4b7e290a2c70a61c63b0b96750";

    private static String secret(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing GitHub Actions secret: " + name);
        }
        return value;
    }

    public static void main(String[] args) throws Exception {
        String encodedStore = secret("SIGNING_KEYSTORE_BASE64");
        String storePassword = secret("SIGNING_STORE_PASSWORD");
        String alias = secret("SIGNING_KEY_ALIAS");
        String keyPassword = secret("SIGNING_KEY_PASSWORD");

        byte[] storeBytes;
        try {
            storeBytes = Base64.getDecoder().decode(encodedStore.strip());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("SIGNING_KEYSTORE_BASE64 is not valid Base64", error);
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        try {
            store.load(new ByteArrayInputStream(storeBytes), storePassword.toCharArray());
        } catch (java.io.IOException error) {
            throw new IllegalArgumentException(
                "Cannot open the keystore; check SIGNING_KEYSTORE_BASE64 and SIGNING_STORE_PASSWORD", error);
        }
        if (!store.isKeyEntry(alias)) {
            throw new IllegalArgumentException("SIGNING_KEY_ALIAS does not identify a private-key entry");
        }
        try {
            if (!(store.getKey(alias, keyPassword.toCharArray()) instanceof PrivateKey)) {
                throw new IllegalArgumentException("The signing entry is not a private key");
            }
        } catch (java.security.UnrecoverableKeyException error) {
            throw new IllegalArgumentException("Cannot unlock the private key; check SIGNING_KEY_PASSWORD", error);
        }
        String certificate = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(store.getCertificate(alias).getEncoded()));
        if (!CERTIFICATE_SHA256.equals(certificate)) {
            throw new IllegalArgumentException("Unexpected release certificate SHA-256: " + certificate);
        }

        Path keystore = Path.of(".signing", "ci-release.p12");
        Path properties = Path.of("signing.properties");
        if (Files.exists(keystore) || Files.exists(properties)) {
            throw new IllegalStateException("Signing output already exists; use a clean build workspace");
        }
        Properties values = new Properties();
        values.setProperty("keystore.path", keystore.toString().replace('\\', '/'));
        values.setProperty("keystore.password", storePassword);
        values.setProperty("key.alias", alias);
        values.setProperty("key.password", keyPassword);
        Files.createDirectories(keystore.getParent());
        Files.write(keystore, storeBytes, StandardOpenOption.CREATE_NEW);
        try (var output = Files.newOutputStream(properties, StandardOpenOption.CREATE_NEW)) {
            values.store(output, "Generated release signing configuration");
        }
        System.out.println("Release signing verified. Certificate SHA-256: " + certificate);
    }
}
