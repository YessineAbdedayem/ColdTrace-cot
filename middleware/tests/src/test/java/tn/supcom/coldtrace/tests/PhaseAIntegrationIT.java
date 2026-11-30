package tn.supcom.coldtrace.tests;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.WaitUntilState;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tn.supcom.coldtrace.tests.support.Compose;
import tn.supcom.coldtrace.tests.support.DevCa;
import tn.supcom.coldtrace.tests.support.Env;
import tn.supcom.coldtrace.tests.support.Jsons;
import tn.supcom.coldtrace.tests.support.Mongo;
import tn.supcom.coldtrace.tests.support.Mqtt;
import tn.supcom.coldtrace.tests.support.Rest;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Isolated real MQTT / MongoDB / WildFly tests, port of phase-a-integration.cjs. The 14 failure and
 * business scenarios run in the same deliberate order as before (shared state: a second gateway and
 * sensor are registered partway through). Telemetry is published with Paho instead of mosquitto_pub:
 * directly to the cloud broker (TLS) to stand in for a gateway, or to the second site broker (plain)
 * to traverse the real node-red-two gateway. MongoDB is queried through mongosh in the mongo container.
 *
 * The Compose project is brought up and torn down by CI around the phasea tag; this suite drives the
 * per-service stop/start/restart and the model-tests container, as the script did.
 */
@Tag("phasea")
@TestMethodOrder(OrderAnnotation.class)
class PhaseAIntegrationIT {

    private static Compose compose;
    private static Mongo mongo;
    private static Rest rest;
    private static Mqtt cloud;      // TLS cloud broker, stands in for a gateway's output
    private static Mqtt siteTwo;    // plain second site broker, traverses node-red-two
    private static Path output;
    private static String admin;
    private static String operator;
    private static String quality;
    private static int httpsPort;

    @BeforeAll
    static void setUp() throws Exception {
        Path root = Env.repoRoot();
        httpsPort = Env.getInt("HOSTING_HTTPS_PORT", 14443);
        String project = Env.get("PHASE_A_PROJECT", "coldtrace-phase-a-check");
        List<Path> files = List.of(
                root.resolve("frontends/front-office/tests/hosting.compose.yml"),
                root.resolve("frontends/front-office/tests/phase-a.compose.yml"));
        Map<String, String> env = Map.of(
                "HOSTING_CERTS_DIR", DevCa.certsDir().toString(),
                "HOSTING_TLS_PASSWORD", Env.require("HOSTING_TLS_PASSWORD"),
                "HOSTING_HTTPS_PORT", String.valueOf(httpsPort),
                "PHASE_A_PASSWORD", Env.require("PHASE_A_PASSWORD"),
                "SITE_BROKER_PORT_HOST", Env.get("SITE_BROKER_PORT_HOST", "11883"),
                "CLOUD_BROKER_PORT_HOST", Env.get("CLOUD_BROKER_PORT_HOST", "18883"),
                "SITE_TWO_PORT_HOST", Env.get("SITE_TWO_PORT_HOST", "11884"));
        compose = new Compose(root, project, files, env);
        mongo = new Mongo(compose);
        output = root.resolve("middleware/api/target/phase-a-evidence");
        Files.createDirectories(output);

        JsonObject config = Jsons.object(compose.compose("config", "--format", "json"));
        assertEquals(project, config.getString("name"));
        assertEquals("coldtrace-phase-a-wildfly",
                config.getJsonObject("services").getJsonObject("wildfly").getString("image"));

        rest = new Rest("https://www.coldtrace.test:" + httpsPort);
        Rest.waitFor(() -> rest.request("/api/health").statusCode() == 200, "WildFly deployment", 180);
        Rest.waitFor(() -> {
            try {
                login();
                return true;
            } catch (Exception e) {
                return false;
            }
        }, "IAM login", 120);
        Rest.waitFor(() -> apiArray("/api/sensors").stream().allMatch(s -> s.asJsonObject().containsKey("latest")
                && !Jsons.isNull(s.asJsonObject(), "latest")), "ten live sensors", 90);

        cloud = Mqtt.tls("127.0.0.1", Integer.parseInt(env.get("CLOUD_BROKER_PORT_HOST")), "site01",
                Env.get("MQTT_PASSWORD", "integration-only-pass"));
        siteTwo = Mqtt.plain("127.0.0.1", Integer.parseInt(env.get("SITE_TWO_PORT_HOST")));
    }

    @AfterAll
    static void tearDown() {
        try {
            if (compose != null) {
                Files.writeString(output.resolve("stack.log"),
                        compose.compose("logs", "--no-color", "wildfly", "node-red-two"));
            }
        } catch (Exception ignored) {
        }
        if (cloud != null) {
            cloud.close();
        }
        if (siteTwo != null) {
            siteTwo.close();
        }
    }

    // ---- scenarios, in the original execution order --------------------------------------------

    @Test
    @Order(1)
    void normalIngestion() {
        publish("phase-normal", "{}");
        Rest.waitFor(() -> mongo.countByMsgId("phase-normal") == 1, "normal event persisted", 90);
        JsonObject row = Jsons.object(mongo.eval("db.measurements.findOne({msgId:\"phase-normal\"})"));
        assertTrue(row.containsKey("ingestedAt") && row.containsKey("ts"));
        assertEquals("complete", Jsons.str(row, "ingestionStatus"));
        assertEquals(10, apiArray("/api/sensors").size());
    }

    @Test
    @Order(2)
    void browserCompatibility() throws Exception {
        try (Playwright playwright = Playwright.create()) {
            String spki = webCertSpki();
            BrowserType.LaunchOptions launch = new BrowserType.LaunchOptions().setHeadless(true).setArgs(List.of(
                    "--no-proxy-server",
                    "--host-resolver-rules=MAP *.coldtrace.test 127.0.0.1",
                    "--ignore-certificate-errors-spki-list=" + spki));
            String exe = System.getenv("BROWSER_EXECUTABLE");
            if (exe != null && !exe.isBlank()) {
                launch.setExecutablePath(Path.of(exe));
            }
            Browser browser = playwright.chromium().launch(launch);
            try {
                Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1440, 900)).newPage();
                java.util.List<String> errors = new java.util.ArrayList<>();
                page.onPageError(errors::add);
                String front = "https://www.coldtrace.test:" + httpsPort;
                page.navigate(front, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                page.locator("#login-user").fill("operateur");
                page.locator("#login-password").fill(Env.require("PHASE_A_PASSWORD"));
                page.locator("#login-submit").click();
                page.waitForFunction("() => document.querySelectorAll('.tile').length === 10 && "
                                + "document.querySelector('#chip-ws.ok') && document.querySelector('#chip-api.ok')",
                        null, new Page.WaitForFunctionOptions().setTimeout(60000));
                assertEquals(3, page.locator(".site").count());
                com.microsoft.playwright.Locator t = page.locator(".tile").filter(new com.microsoft.playwright.Locator.FilterOptions()
                        .setHas(page.locator(".tile-id", new Page.LocatorOptions().setHasText(Pattern.compile("^S04$")))));
                t.locator("[data-fault=\"door_open\"]").click();
                com.microsoft.playwright.Locator row = page.locator("#open-incidents .incident.m-door")
                        .filter(new com.microsoft.playwright.Locator.FilterOptions()
                                .setHas(page.locator(".who", new Page.LocatorOptions().setHasText(Pattern.compile("^S04$")))));
                row.waitFor(new com.microsoft.playwright.Locator.WaitForOptions().setTimeout(20000));
                row.locator(".btn-ack").click();
                row.locator("textarea").fill("Phase A isolated browser validation");
                row.getByRole(AriaRole.BUTTON, new com.microsoft.playwright.Locator.GetByRoleOptions()
                        .setName("Confirmer").setExact(true)).click();
                page.waitForFunction("() => [...document.querySelectorAll('.incident.m-door')].some(r => "
                                + "r.querySelector('.who').textContent === 'S04' && r.classList.contains('acknowledged'))",
                        null, new Page.WaitForFunctionOptions().setTimeout(20000));
                t.locator("[data-fault=\"none\"]").click();
                row.waitFor(new com.microsoft.playwright.Locator.WaitForOptions()
                        .setState(com.microsoft.playwright.options.WaitForSelectorState.DETACHED).setTimeout(25000));
                page.screenshot(new Page.ScreenshotOptions().setPath(output.resolve("pwa.png")).setFullPage(true));
                assertTrue(errors.isEmpty(), "browser page errors: " + errors);
            } finally {
                browser.close();
            }
        }
    }

    @Test
    @Order(3)
    void readersCannotMutate() {
        for (String token : List.of(operator, quality)) {
            for (String[] call : List.of(
                    new String[]{"/api/sites", "POST", "{\"id\":\"forbidden\",\"name\":\"x\"}"},
                    new String[]{"/api/sites/site01", "PUT", "{\"name\":\"x\"}"},
                    new String[]{"/api/sites/site01", "DELETE", null},
                    new String[]{"/api/sensors", "POST", "{}"},
                    new String[]{"/api/sensors/S01", "PUT", "{\"active\":false}"},
                    new String[]{"/api/sensors/S01", "DELETE", null},
                    new String[]{"/api/thresholds/cold", "PUT", "{\"temperatureMax\":9}"})) {
                assertEquals(403, rest.request(call[0], token, call[1], call[2]).statusCode(), call[0]);
            }
        }
        assertEquals(401, rest.request("/api/sites", null, "POST", "{}").statusCode());
        assertEquals(200, rest.request("/api/sites", quality).statusCode());
        assertEquals(403, rest.request("/api/ingestion", quality).statusCode());
    }

    @Test
    @Order(4)
    void duplicateIdentity() {
        String event = "{\"ts\":\"" + Instant.now() + "\",\"temperature\":2.6}";
        for (int i = 0; i < 4; i++) {
            publish("phase-duplicate", event);
        }
        Rest.waitFor(() -> mongo.countByMsgId("phase-duplicate") == 1, "duplicate deduplication", 90);
        Rest.sleep(1500);
        assertEquals(1, mongo.countByMsgId("phase-duplicate"));
    }

    @Test
    @Order(5)
    void mongoOutageDurability() {
        compose.compose("stop", "mongo");
        try {
            for (int i = 0; i < 12; i++) {
                publish("phase-outage-" + i, "{\"ts\":\"" + Instant.now().minusSeconds(120) + "\"}");
            }
            Rest.waitFor(() -> apiObject("/api/ingestion").getInt("pending") >= 12, "observable pending queue", 90);
            int pending = apiObject("/api/ingestion").getInt("pending");
            compose.compose("restart", "wildfly");
            long onDisk = Long.parseLong(compose.exec("wildfly", "sh", "-c",
                    "find /ingestion -maxdepth 1 -name '*.evt' | wc -l").trim());
            assertTrue(onDisk >= 12, "durable queue across restart");
            compose.compose("start", "mongo");
            Rest.waitFor(() -> {
                login();
                return apiObject("/api/ingestion").getInt("pending") == 0;
            }, "queue recovery after MongoDB returns", 180);
            for (int i = 0; i < 12; i++) {
                assertEquals(1, mongo.countByMsgId("phase-outage-" + i));
            }
            assertEquals(0, mongo.countDocuments("{msgId:/^phase-outage-/,liveEligible:true}"));
        } finally {
            compose.compose("start", "mongo");
        }
    }

    @Test
    @Order(6)
    void backendRestartRecoversSubscription() {
        compose.compose("stop", "wildfly");
        publish("phase-backend-restart", "{}");
        compose.compose("start", "wildfly");
        Rest.waitFor(() -> {
            login();
            return mongo.countByMsgId("phase-backend-restart") == 1;
        }, "backend restart delivery", 180);
    }

    @Test
    @Order(7)
    void dynamicRegistration() {
        assertEquals(404, rest.request("/api/sites", admin, "POST",
                "{\"id\":\"site04\",\"name\":\"Virtual second gateway\",\"location\":\"Test only\",\"defaultProfile\":\"phase\"}")
                .statusCode(), "unknown referenced profile is rejected");
        apiOk("/api/thresholds/phase", "PUT",
                "{\"temperatureMin\":0,\"temperatureMax\":4,\"humidityMin\":20,\"humidityMax\":90}");
        apiOk("/api/sites", "POST",
                "{\"id\":\"site04\",\"name\":\"Virtual second gateway\",\"location\":\"Test only\",\"defaultProfile\":\"phase\"}");
        apiOk("/api/sensors", "POST",
                "{\"id\":\"V01\",\"siteId\":\"site04\",\"name\":\"Dynamically registered\",\"type\":\"temperature\"}");
        assertEquals(409, rest.request("/api/sites", admin, "POST",
                "{\"id\":\"site04\",\"name\":\"duplicate\"}").statusCode());
        siteTwo.publish("coldtrace/site04/V01/telemetry",
                "{\"ts\":" + System.currentTimeMillis() + ",\"msgId\":\"phase-dynamic\",\"seq\":1,\"temperature\":2.5}");
        Rest.waitFor(() -> {
            JsonObject v01 = apiObject("/api/sensors/V01");
            return v01.containsKey("latest") && !Jsons.isNull(v01, "latest")
                    && v01.getJsonObject("latest").getJsonNumber("temperature").doubleValue() == 2.5;
        }, "second gateway dynamic sensor", 90);
        assertEquals(1, apiArray("/api/sensors?siteId=site04").size());
        assertEquals(1, mongo.countByMsgId("phase-dynamic"));
    }

    @Test
    @Order(8)
    void outOfOrderHistory() {
        String newer = Instant.now().toString();
        publish("phase-newer", "{\"ts\":\"" + newer + "\",\"temperature\":5}", "V01", "site04");
        Rest.waitFor(() -> apiArray("/api/incidents?status=open&limit=200").stream().anyMatch(i ->
                "V01".equals(Jsons.str(i.asJsonObject(), "sensorId"))
                        && "temperature".equals(Jsons.str(i.asJsonObject(), "metric"))), "temperature incident", 90);
        publish("phase-older", "{\"ts\":\"" + Instant.now().minusSeconds(60) + "\",\"temperature\":2}", "V01", "site04");
        Rest.waitFor(() -> mongo.countByMsgId("phase-older") == 1, "old event stored", 90);
        assertEquals(5, apiObject("/api/sensors/V01").getJsonObject("lastMeasurement").getJsonNumber("temperature").intValue());
        assertTrue(apiArray("/api/incidents?status=open&limit=200").stream().anyMatch(i ->
                "V01".equals(Jsons.str(i.asJsonObject(), "sensorId"))
                        && "temperature".equals(Jsons.str(i.asJsonObject(), "metric"))));
        assertEquals("false", mongo.eval("db.measurements.findOne({msgId:\"phase-older\"}).liveEligible"));
    }

    @Test
    @Order(9)
    void replayedHistory() {
        for (int i = 0; i < 3; i++) {
            publish("phase-replayed-" + i, "{\"ts\":\"" + Instant.now() + "\",\"temperature\":2,\"replayed\":true}", "V01", "site04");
        }
        Rest.waitFor(() -> mongo.countByMsgId("phase-replayed-2") == 1, "replayed history", 90);
        assertTrue(apiArray("/api/incidents?status=open&limit=200").stream().anyMatch(i ->
                "V01".equals(Jsons.str(i.asJsonObject(), "sensorId"))
                        && "temperature".equals(Jsons.str(i.asJsonObject(), "metric"))));
        assertEquals(0, mongo.countDocuments("{msgId:/^phase-replayed-/,liveEligible:true}"));
    }

    @Test
    @Order(10)
    void configurableThresholds() {
        JsonObject old = apiArray("/api/incidents?status=open&limit=200").stream().map(JsonValue::asJsonObject)
                .filter(i -> "V01".equals(Jsons.str(i, "sensorId")) && "temperature".equals(Jsons.str(i, "metric")))
                .findFirst().orElseThrow();
        apiOk("/api/thresholds/phase", "PUT", "{\"temperatureMax\":6}");
        assertEquals(4, apiArray("/api/incidents?status=open&limit=200").stream().map(JsonValue::asJsonObject)
                .filter(i -> old.getString("id").equals(Jsons.str(i, "id"))).findFirst().orElseThrow()
                .getInt("thresholdMax"));
        for (int i = 0; i < 3; i++) {
            publish("phase-recover-" + i, "{\"temperature\":2.5}", "V01", "site04");
            Rest.sleep(100);
        }
        Rest.waitFor(() -> apiArray("/api/incidents?status=open&limit=200").stream()
                .noneMatch(i -> old.getString("id").equals(Jsons.str(i.asJsonObject(), "id"))),
                "three normal readings close once", 90);
        apiOk("/api/thresholds/phase", "PUT", "{\"temperatureMax\":2}");
        publish("phase-threshold", "{\"temperature\":2.5}", "V01", "site04");
        Rest.waitFor(() -> apiArray("/api/incidents?status=open&limit=200").stream().map(JsonValue::asJsonObject)
                .anyMatch(i -> "V01".equals(Jsons.str(i, "sensorId")) && "temperature".equals(Jsons.str(i, "metric"))
                        && i.getInt("thresholdMax") == 2), "new configured threshold", 90);
        assertEquals(400, rest.request("/api/thresholds/phase", admin, "PUT",
                "{\"temperatureMin\":10,\"temperatureMax\":2}").statusCode());
    }

    @Test
    @Order(11)
    void freshnessAndDisabled() {
        Rest.waitFor(() -> "offline".equals(Jsons.str(apiObject("/api/sensors/V01"), "status")),
                "offline after event-time deadline", 30);
        assertTrue(Jsons.isNull(apiObject("/api/sensors/V01"), "latest"));
        publish("phase-delayed", "{\"ts\":\"" + Instant.now().minusSeconds(300) + "\",\"temperature\":1}", "V01", "site04");
        Rest.waitFor(() -> mongo.countByMsgId("phase-delayed") == 1, "historical backfill", 90);
        assertEquals("offline", Jsons.str(apiObject("/api/sensors/V01"), "status"));
        apiOk("/api/sensors/V01", "PUT", "{\"active\":false}");
        publish("phase-disabled", "{\"temperature\":1}", "V01", "site04");
        Rest.waitFor(() -> mongo.countByMsgId("phase-disabled") == 1, "disabled sensor history", 90);
        assertEquals("disabled", Jsons.str(apiObject("/api/sensors/V01"), "status"));
    }

    @Test
    @Order(12)
    void quarantine() {
        int before = apiObject("/api/ingestion").getInt("quarantined");
        publish("bad-json", "not-json");
        publish("phase-version", "{\"v\":99}");
        publish("phase-unknown", "{}", "UNKNOWN", "site01");
        publish("phase-future", "{\"ts\":\"" + Instant.now().plusSeconds(3600) + "\"}");
        publish("phase-range", "{\"temperature\":200}");
        Rest.waitFor(() -> apiObject("/api/ingestion").getInt("quarantined") >= before + 5, "quarantine counter", 90);
        List<String> reasons = apiArray("/api/ingestion/quarantine").stream()
                .map(r -> Jsons.str(r.asJsonObject(), "reason")).toList();
        assertTrue(reasons.contains("unknown_sensor") && reasons.contains("future_timestamp")
                && reasons.contains("invalid_json"));
        assertEquals(0, mongo.countByMsgId("phase-unknown"));
    }

    @Test
    @Order(13)
    void gatewayAndCloudOutage() {
        compose.compose("stop", "cloud-broker");
        Rest.sleep(2500);
        for (int i = 0; i < 5; i++) {
            siteTwo.publish("coldtrace/site04/V01/telemetry",
                    "{\"msgId\":\"phase-gateway-" + i + "\",\"ts\":" + System.currentTimeMillis() + ",\"temperature\":1}");
        }
        Rest.sleep(6500);
        compose.compose("restart", "node-red-two");
        Rest.sleep(2500);
        compose.compose("start", "cloud-broker");
        Rest.waitFor(() -> mongo.countDocuments("{msgId:/^phase-gateway-/}") == 5, "gateway disk replay", 90);
        assertEquals(0, mongo.countDocuments("{msgId:/^phase-gateway-/,liveEligible:true}"));
        Rest.waitFor(() -> apiArray("/api/gateways").stream().map(JsonValue::asJsonObject)
                .anyMatch(g -> "site04".equals(Jsons.str(g, "siteId")) && "online".equals(Jsons.str(g, "status"))),
                "second gateway reconnected", 90);
    }

    @Test
    @Order(14)
    void mlopsContract() throws Exception {
        String result = compose.compose("run", "--rm", "--no-deps", "--build", "model-tests");
        Files.writeString(output.resolve("mlops-tests.txt"), result);
        assertTrue(Pattern.compile("passed").matcher(result).find(), "pytest reported passed");
    }

    // ---- helpers --------------------------------------------------------------------------------

    private static void login() {
        String password = Env.require("PHASE_A_PASSWORD");
        admin = rest.login("admin", password);
        operator = rest.login("operateur", password);
        quality = rest.login("qualite", password);
    }

    /** Publishes telemetry to the cloud broker (TLS), standing in for a gateway's forwarded output. */
    private void publish(String id, String body) {
        publish(id, body, "S01", "site01");
    }

    private void publish(String id, String body, String sensor, String site) {
        String payload;
        if (body.startsWith("{")) {
            // Merge defaults the way the old JS object-spread did: fields in body override the defaults.
            // A JsonObjectBuilder replaces on a repeated name, so there are never duplicate keys.
            jakarta.json.JsonObjectBuilder b = jakarta.json.Json.createObjectBuilder()
                    .add("v", 1).add("msgId", id).add("ts", Instant.now().toString()).add("temperature", 2.5);
            Jsons.object(body).forEach(b::add);
            payload = b.build().toString();
        } else {
            payload = body; // raw, e.g. "not-json"
        }
        // site04 publishes as the site04 user; everything else as site01 (which also serves site02/site03).
        if ("site04".equals(site)) {
            try (Mqtt s = Mqtt.tls("127.0.0.1", Env.getInt("CLOUD_BROKER_PORT_HOST", 18883), "site04",
                    Env.get("MQTT_PASSWORD", "integration-only-pass"))) {
                s.publish("coldtrace/" + site + "/" + sensor + "/telemetry", payload);
            }
        } else {
            cloud.publish("coldtrace/" + site + "/" + sensor + "/telemetry", payload);
        }
    }

    private static JsonArray apiArray(String route) {
        HttpResponse<byte[]> r = rest.request(route, admin);
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300, route + " -> " + r.statusCode());
        return Jsons.array(rest.body(r));
    }

    private static JsonObject apiObject(String route) {
        HttpResponse<byte[]> r = rest.request(route, admin);
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300, route + " -> " + r.statusCode());
        return Jsons.object(rest.body(r));
    }

    private static void apiOk(String route, String method, String body) {
        HttpResponse<byte[]> r = rest.request(route, admin, method, body);
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300,
                route + " -> " + r.statusCode() + " " + rest.body(r));
    }

    private static String webCertSpki() throws Exception {
        try (var in = Files.newInputStream(DevCa.certsDir().resolve("web.crt"))) {
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
            byte[] der = cert.getPublicKey().getEncoded(); // SubjectPublicKeyInfo (SPKI), DER
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(der);
            return Base64.getEncoder().encodeToString(sha);
        }
    }
}
