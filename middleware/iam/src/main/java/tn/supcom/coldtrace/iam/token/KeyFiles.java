package tn.supcom.coldtrace.iam.token;

import tn.supcom.coldtrace.core.token.Pem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.HexFormat;

/**
 * The IAM's RSA key pair, kept as PEM files in a directory (a Docker volume): created on the first start, reused after,
 * so tokens stay valid across restarts. The private key never leaves this directory; the public key is served at
 * GET /auth/public-key for the services that check tokens. The PEM format itself is shared code (middleware/core).
 */
public final class KeyFiles {

    public static final String PRIVATE = "private.pem";
    public static final String PUBLIC = "public.pem";

    private KeyFiles() {
    }

    public static KeyPair loadOrCreate(Path dir) throws IOException, GeneralSecurityException {
        Path priv = dir.resolve(PRIVATE);
        Path pub = dir.resolve(PUBLIC);
        if (Files.exists(priv) && Files.exists(pub)) {
            return new KeyPair(Pem.readPublic(Files.readString(pub)), Pem.readPrivate(Files.readString(priv)));
        }
        Files.createDirectories(dir);
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair pair = g.generateKeyPair();
        Files.writeString(priv, Pem.privateKey(pair.getPrivate()), StandardCharsets.US_ASCII);
        try {
            Files.setPosixFilePermissions(priv, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // not a POSIX file system (tests on Windows): nothing to restrict
        }
        Files.writeString(pub, Pem.publicKey(pair.getPublic()), StandardCharsets.US_ASCII);
        return pair;
    }

    /** A short id of the public key ("kid"), so a service can tell which key signed a token after a key change. */
    public static String keyId(PublicKey key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getEncoded());
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
