package tn.supcom.coldtrace.core.token;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PemTest {

    static KeyPair keys;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        keys = g.generateKeyPair();
    }

    @Test
    void bothKeysSurviveTheRoundTrip() throws Exception {
        String pub = Pem.publicKey(keys.getPublic());
        String priv = Pem.privateKey(keys.getPrivate());
        assertTrue(pub.startsWith("-----BEGIN PUBLIC KEY-----\n"));
        assertTrue(priv.startsWith("-----BEGIN PRIVATE KEY-----\n"));
        assertArrayEquals(keys.getPublic().getEncoded(), Pem.readPublic(pub).getEncoded());
        assertArrayEquals(keys.getPrivate().getEncoded(), Pem.readPrivate(priv).getEncoded());
    }

    @Test
    void windowsLineEndingsAreAccepted() throws Exception {
        String pub = Pem.publicKey(keys.getPublic()).replace("\n", "\r\n");
        assertArrayEquals(keys.getPublic().getEncoded(), Pem.readPublic(pub).getEncoded());
    }

    @Test
    void garbageIsRefused() {
        assertThrows(GeneralSecurityException.class, () -> Pem.readPublic("-----BEGIN PUBLIC KEY-----\n%%%\n"));
    }
}
