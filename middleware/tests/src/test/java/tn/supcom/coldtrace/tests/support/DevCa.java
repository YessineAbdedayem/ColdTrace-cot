package tn.supcom.coldtrace.tests.support;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;

/**
 * Trust for the disposable development certificate authority, so the Java test client behaves like
 * the former NODE_EXTRA_CA_CERTS setting: both the HTTPS client (HttpClient) and the MQTT client
 * (Paho, ssl://) accept the stack's self-signed certificates and nothing else.
 *
 * The CA lives in the directory named by HOSTING_CERTS_DIR (the same one CI generates); for a plain
 * local run it falls back to gateway-iot/certs.
 */
public final class DevCa {

    private DevCa() {
    }

    /** Directory holding ca.crt (and, for the brokers, cloud-broker.crt). */
    public static Path certsDir() {
        String dir = System.getenv("HOSTING_CERTS_DIR");
        if (dir != null && !dir.isBlank()) {
            return Path.of(dir);
        }
        return Env.repoRoot().resolve("gateway-iot/certs");
    }

    public static Path caFile() {
        return certsDir().resolve("ca.crt");
    }

    /** A trust store containing only the development CA. */
    public static KeyStore trustStore() {
        try (InputStream in = Files.newInputStream(caFile())) {
            Certificate ca = CertificateFactory.getInstance("X.509").generateCertificate(in);
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setCertificateEntry("coldtrace-dev-ca", ca);
            return ks;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot load development CA from " + caFile(), e);
        }
    }

    /** An SSLContext that trusts only the development CA. */
    public static SSLContext sslContext() {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trustStore());
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(null, null);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot build SSLContext for the development CA", e);
        }
    }

    /**
     * Socket factory for Paho's ssl:// transport. Paho v3 verifies the certificate chain against this
     * trust material but does not check the host name, so the test can reach the cloud broker on a
     * loopback-published port while still rejecting any certificate the development CA did not sign.
     */
    public static SSLSocketFactory mqttSocketFactory() {
        return sslContext().getSocketFactory();
    }
}
