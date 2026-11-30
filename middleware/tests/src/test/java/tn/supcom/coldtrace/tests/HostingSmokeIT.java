package tn.supcom.coldtrace.tests;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tn.supcom.coldtrace.tests.support.DevCa;
import tn.supcom.coldtrace.tests.support.Env;
import tn.supcom.coldtrace.tests.support.Jsons;
import tn.supcom.coldtrace.tests.support.Rest;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Real HTTPS checks against the ColdTrace WildFly: one server, one virtual host per name. Port of the
 * former hosting-smoke.cjs. The names must resolve to the server (hosts file, or /etc/hosts in CI) and
 * the client trusts the development CA ({@link DevCa}).
 *
 * Mutating checks (controls, acknowledgements) run only when HOSTING_MUTATIONS=1 and operate solely on
 * the disposable data of hosting.compose.yml.
 */
@Tag("hosting")
class HostingSmokeIT {

    private final Rest rest = new Rest(Env.get("FRONT_OFFICE_URL", "https://www.coldtrace.test"));
    private final Path frontRoot = Env.repoRoot().resolve("frontends/front-office");
    private final Path adminRoot = Env.repoRoot().resolve("frontends/back-office");

    @Test
    void platform() throws Exception {
        Rest.waitFor(() -> rest.request("/").statusCode() == 200, "frontend startup", 90);

        List<String> assets = List.of("/", "/index.html", "/monitor.js", "/monitor.css", "/reports.js",
                "/notify.js", "/pwa.js", "/sw.js", "/vendor/chart.umd.min.js",
                "/manifest.webmanifest", "/icons/icon-192.png", "/icons/icon-512.png",
                "/icons/maskable-512.png", "/icons/apple-touch-icon.png");
        for (String asset : assets) {
            HttpResponse<byte[]> r = rest.request(asset);
            assertEquals(200, r.statusCode(), asset);
            assertTrue(header(r, "cache-control").matches(".*(no-cache|no-store).*"), "cache on " + asset);
            assertTrue(header(r, "strict-transport-security").matches(".*max-age=\\d+.*"), "HSTS on " + asset);
            assertEquals("nosniff", header(r, "x-content-type-options"), asset);
            Path local = frontRoot.resolve(asset.equals("/") ? "index.html" : asset.substring(1));
            assertArrayEquals(Files.readAllBytes(local), r.body(), asset);
        }
        assertTrue(header(rest.request("/manifest.webmanifest"), "content-type").contains("application/manifest+json"));
        assertTrue(header(rest.request("/sw.js"), "content-type").contains("javascript"));
        assertEquals("/", header(rest.request("/sw.js"), "service-worker-allowed"));

        for (String asset : List.of("/missing.js", "/missing-route", "/README.md", "/Dockerfile",
                "/wildfly/frontend.properties", "/.env", "/tests/pwa-browser.cjs", "/icons/")) {
            int status = rest.request(asset).statusCode();
            boolean ok = asset.equals("/icons/") ? (status == 403 || status == 404) : status == 404;
            assertTrue(ok, "No fallback, listing or source exposure: " + asset + " (" + status + ")");
        }

        // The bare domain also lands on the front-office (default host); the back-office has its own host.
        assertEquals(200, rest.send(rest.bare() + "/", null, "GET", null).statusCode());
        HttpResponse<byte[]> admin = rest.send(rest.admin() + "/", null, "GET", null);
        assertEquals(200, admin.statusCode());
        assertTrue(rest.body(admin).contains("ColdTrace Back Office"));
        for (String asset : List.of("/admin.js", "/admin.css", "/sw.js", "/manifest.webmanifest")) {
            HttpResponse<byte[]> r = rest.send(rest.admin() + asset, null, "GET", null);
            assertEquals(200, r.statusCode(), "back-office " + asset);
            assertArrayEquals(Files.readAllBytes(adminRoot.resolve(asset.substring(1))), r.body(), "back-office " + asset);
        }
        assertEquals(200, rest.send(rest.admin() + "/icons/icon-192.png", null, "GET", null).statusCode(), "back-office icon");
        assertTrue(header(rest.send(rest.admin() + "/manifest.webmanifest", null, "GET", null), "content-type")
                .contains("application/manifest+json"), "back-office manifest type");
        assertEquals("/", header(rest.send(rest.admin() + "/sw.js", null, "GET", null), "service-worker-allowed"));
        assertEquals(404, rest.send(rest.admin() + "/README.md", null, "GET", null).statusCode(), "back-office README not served");

        // CORS: the front-office may call the API and the login server; a foreign site may not.
        for (String[] t : List.of(
                new String[]{rest.api() + "/api/sensors", "GET", "authorization"},
                new String[]{rest.iam() + "/auth/login", "POST", "content-type"})) {
            HttpResponse<byte[]> ok = rest.preflight(t[0], rest.base(), t[1], t[2]);
            assertEquals(200, ok.statusCode(), "CORS preflight " + t[0]);
            assertNotNull(ok.headers().firstValue("access-control-allow-origin").orElse(null),
                    "CORS allowed from the front-office: " + t[0]);
            HttpResponse<byte[]> evil = rest.preflight(t[0], "https://evil.example", t[1], t[2]);
            assertNull(evil.headers().firstValue("access-control-allow-origin").orElse(null),
                    "CORS refused from a foreign site: " + t[0]);
        }
        System.out.println("PASS static assets, bytes, MIME, headers, hosts (www, bare, admin), CORS and protected paths");

        if ("1".equals(System.getenv("HOSTING_STATIC_ONLY"))) {
            return;
        }

        Rest.waitFor(() -> rest.request("/api/health").statusCode() == 200, "API startup", 90);
        assertEquals(401, rest.request("/api/sensors").statusCode());
        assertEquals(401, rest.request("/api/sensors", "invalid").statusCode());
        String password = Env.require("PWA_TEST_PASSWORD");
        String user = Env.get("PWA_TEST_USER", "operateur");
        String token = Rest.waitFor(() -> {
            try {
                return rest.login(user, password);
            } catch (Exception e) {
                return null;
            }
        }, "IAM login", 90);

        assertEquals(200, rest.request("/auth/me", token).statusCode());
        JsonArray sensors = Jsons.array(rest.body(rest.request("/api/sensors", token)));
        assertEquals(10, sensors.size());
        assertEquals(3, siteIds(sensors).size());
        Rest.waitFor(() -> Jsons.array(rest.body(rest.request("/api/sensors", token))).stream()
                .allMatch(s -> hasLatestTs(s.asJsonObject())), "live readings from MQTT", 90);
        JsonArray before = Jsons.array(rest.body(rest.request("/api/sensors", token)));
        assertTrue(before.stream().allMatch(s -> {
            JsonObject latest = s.asJsonObject().getJsonObject("latest");
            return latest.containsKey("temperature") && latest.containsKey("humidity");
        }));
        Rest.waitFor(() -> Jsons.array(rest.body(rest.request("/api/sensors", token))).stream()
                .anyMatch(s -> !sameLatestTs(s.asJsonObject(), before)), "fresh temperature and humidity updates", 90);
        assertEquals(200, rest.request("/api/incidents?status=open", token).statusCode());
        assertEquals(200, rest.request("/api/gateways", token).statusCode());
        System.out.println("PASS real IAM login, auth forwarding, 401s, ten live sensors, three sites, incidents and gateways");

        if (!"1".equals(System.getenv("HOSTING_MUTATIONS"))) {
            return;
        }
        mutations(token, user, password);
    }

    private void mutations(String token, String user, String password) throws Exception {
        String quality = rest.login("qualite", password);
        assertEquals(403, rest.request("/api/dev/faults", quality, "POST",
                "{\"sensorId\":\"S01\",\"fault\":\"door_open\"}").statusCode());

        boolean[] eventSeen = {false};
        String wsUrl = rest.api().replaceFirst("^http", "ws") + "/ws/alerts?access_token="
                + java.net.URLEncoder.encode(token, java.nio.charset.StandardCharsets.UTF_8);
        java.net.http.WebSocket socket = null;
        try {
            socket = rest.client().newWebSocketBuilder()
                    .buildAsync(java.net.URI.create(wsUrl), new java.net.http.WebSocket.Listener() {
                        @Override
                        public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket ws,
                                                                               CharSequence data, boolean last) {
                            eventSeen[0] = true;
                            ws.request(1);
                            return null;
                        }
                    }).get(15, java.util.concurrent.TimeUnit.SECONDS);

            assertEquals(200, rest.request("/api/dev/faults", token, "POST",
                    "{\"sensorId\":\"S01\",\"fault\":\"door_open\"}").statusCode());
            JsonObject incident = Rest.waitFor(() -> Jsons.array(rest.body(
                            rest.request("/api/incidents?status=open&limit=200", token))).stream()
                    .map(javax -> javax.asJsonObject())
                    .filter(i -> "S01".equals(Jsons.str(i, "sensorId")) && "door".equals(Jsons.str(i, "metric")))
                    .findFirst().orElse(null), "door incident", 90);
            Rest.waitFor(() -> eventSeen[0], "live WebSocket event", 90);
            HttpResponse<byte[]> ack = rest.request("/api/incidents/" + incident.getString("id") + "/ack",
                    token, "POST", "{\"comment\":\"Isolated hosting integration check\"}");
            assertEquals(200, ack.statusCode());
            assertEquals(user, Jsons.str(Jsons.object(rest.body(ack)), "acknowledgedBy"));
            assertEquals(200, rest.request("/api/dev/faults", token, "POST",
                    "{\"sensorId\":\"S01\",\"fault\":\"none\"}").statusCode());
            Rest.waitFor(() -> Jsons.array(rest.body(rest.request("/api/incidents?status=open&limit=200", token)))
                    .stream().noneMatch(i -> incident.getString("id").equals(Jsons.str(i.asJsonObject(), "id"))),
                    "incident recovery", 90);
            System.out.println("PASS quality rejection, authorized controls, real WebSocket event, acknowledgement and recovery");
        } catch (AssertionError | Exception e) {
            fail("mutation checks failed: " + e.getMessage());
        } finally {
            if (socket != null) {
                socket.abort();
            }
            rest.request("/api/dev/faults", token, "POST", "{\"sensorId\":\"S01\",\"fault\":\"none\"}");
        }
    }

    private static String header(HttpResponse<byte[]> r, String name) {
        return r.headers().firstValue(name).orElse("");
    }

    private static Set<String> siteIds(JsonArray sensors) {
        return sensors.stream().map(s -> s.asJsonObject().getString("siteId")).collect(Collectors.toSet());
    }

    private static boolean hasLatestTs(JsonObject sensor) {
        JsonObject latest = sensor.containsKey("latest") && !Jsons.isNull(sensor, "latest")
                ? sensor.getJsonObject("latest") : null;
        return latest != null && latest.containsKey("ts") && !Jsons.isNull(latest, "ts");
    }

    private static boolean sameLatestTs(JsonObject sensor, JsonArray before) {
        String id = sensor.getString("id");
        String nowTs = latestTs(sensor);
        return before.stream().map(s -> s.asJsonObject())
                .filter(s -> id.equals(s.getString("id")))
                .findFirst().map(old -> java.util.Objects.equals(nowTs, latestTs(old)))
                .orElse(false);
    }

    private static String latestTs(JsonObject sensor) {
        if (!sensor.containsKey("latest") || Jsons.isNull(sensor, "latest")) {
            return null;
        }
        JsonObject latest = sensor.getJsonObject("latest");
        return latest.containsKey("ts") ? Jsons.str(latest, "ts") : null;
    }
}
