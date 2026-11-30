package tn.supcom.coldtrace.tests.support;

import jakarta.json.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Callable;

/**
 * HTTPS client for the ColdTrace virtual hosts, trusting the development CA. It mirrors the routing
 * the former hosting-smoke.cjs used: /api and /ws go to api.&lt;domain&gt;, /auth to iam.&lt;domain&gt;,
 * everything else to the front-office (www). The host names resolve to the server through /etc/hosts
 * (CI) or the local hosts file, exactly as before.
 */
public final class Rest {

    private final String base;    // www.<domain>[:port]
    private final String api;     // api.<domain>[:port]
    private final String iam;     // iam.<domain>[:port]
    private final String admin;   // admin.<domain>[:port]
    private final String bare;    // <domain>[:port]
    private final HttpClient client;

    public Rest(String frontOfficeUrl) {
        URI front = URI.create(frontOfficeUrl);
        String scheme = front.getScheme();
        String site = front.getHost().replaceFirst("^www\\.", "");
        String port = front.getPort() == -1 ? "" : ":" + front.getPort();
        this.base = scheme + "://www." + site + port;
        this.api = scheme + "://api." + site + port;
        this.iam = scheme + "://iam." + site + port;
        this.admin = scheme + "://admin." + site + port;
        this.bare = scheme + "://" + site + port;
        this.client = HttpClient.newBuilder()
                .sslContext(DevCa.sslContext())
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public String base() {
        return base;
    }

    public String api() {
        return api;
    }

    public String iam() {
        return iam;
    }

    public String admin() {
        return admin;
    }

    public String bare() {
        return bare;
    }

    public HttpClient client() {
        return client;
    }

    private String hostFor(String route) {
        if (route.startsWith("/api") || route.startsWith("/ws")) {
            return api;
        }
        if (route.startsWith("/auth")) {
            return iam;
        }
        return base;
    }

    public HttpResponse<byte[]> request(String route) {
        return request(route, null, "GET", null);
    }

    public HttpResponse<byte[]> request(String route, String token) {
        return request(route, token, "GET", null);
    }

    public HttpResponse<byte[]> request(String route, String token, String method, String jsonBody) {
        return send(hostFor(route) + route, token, method, jsonBody);
    }

    /** A request to an absolute URL (for the bare and admin hosts and preflight checks). */
    public HttpResponse<byte[]> send(String url, String token, String method, String jsonBody) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10));
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            HttpRequest.BodyPublisher body;
            if (jsonBody != null) {
                b.header("Content-Type", "application/json");
                body = HttpRequest.BodyPublishers.ofString(jsonBody);
            } else {
                body = HttpRequest.BodyPublishers.noBody();
            }
            b.method(method, body);
            return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception e) {
            throw new RuntimeException(method + " " + url + " failed: " + e.getMessage(), e);
        }
    }

    public String body(HttpResponse<byte[]> r) {
        return new String(r.body(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** A CORS preflight (OPTIONS) from a given Origin. */
    public HttpResponse<byte[]> preflight(String url, String origin, String method, String headers) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Origin", origin)
                    .header("Access-Control-Request-Method", method)
                    .header("Access-Control-Request-Headers", headers)
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception e) {
            throw new RuntimeException("OPTIONS " + url + " failed: " + e.getMessage(), e);
        }
    }

    /** Logs in through the IAM host and returns the access token. */
    public String login(String username, String password) {
        HttpResponse<byte[]> r = request("/auth/login", null, "POST",
                "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
        if (r.statusCode() != 200) {
            throw new RuntimeException("login " + username + " -> " + r.statusCode() + " " + body(r));
        }
        JsonObject json = Jsons.object(body(r));
        return json.getString("accessToken");
    }

    /** Polls until the supplier returns a truthy value, up to the given number of one-second attempts. */
    public static <T> T waitFor(Callable<T> fn, String description, int attempts) {
        for (int i = 0; i < attempts; i++) {
            try {
                T v = fn.call();
                if (v != null && !(v instanceof Boolean b && !b)) {
                    return v;
                }
            } catch (Exception ignored) {
                // keep polling
            }
            sleep(1000);
        }
        throw new RuntimeException("Timed out: " + description);
    }

    public static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}
