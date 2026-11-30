package tn.supcom.coldtrace.tests;

import jakarta.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tn.supcom.coldtrace.tests.support.Env;
import tn.supcom.coldtrace.tests.support.Jsons;
import tn.supcom.coldtrace.tests.support.Mqtt;
import tn.supcom.coldtrace.tests.support.Rest;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioral replacement for gateway-contract.test.js. Instead of executing the Node-RED "Check and
 * clean" function source in a VM, this publishes raw sensor messages to the real site broker and
 * observes what the running gateway forwards to the cloud broker: clean readings are forwarded with
 * the standard shape, and bad messages never reach the cloud. Requires the hosting stack (site broker,
 * node-red gateway and cloud broker).
 */
@Tag("hosting")
class GatewayContractIT {

    private static Mqtt site;    // publish raw sensor messages here (plain, site broker)
    private static Mqtt cloud;   // observe forwarded, cleaned readings here (TLS, cloud broker)

    @BeforeAll
    static void connect() {
        site = Mqtt.plain(Env.get("SITE_BROKER_HOST_ADDR", "127.0.0.1"),
                Env.getInt("SITE_BROKER_PORT_HOST", 1883));
        cloud = Mqtt.tls(Env.get("CLOUD_BROKER_HOST_ADDR", "127.0.0.1"),
                Env.getInt("CLOUD_BROKER_PORT_HOST", 8883),
                Env.get("MQTT_USER", "backend"), Env.get("MQTT_PASSWORD", "integration-only-pass"));
        cloud.subscribe("coldtrace/site01/+/telemetry");
    }

    @AfterAll
    static void disconnect() {
        if (site != null) {
            site.close();
        }
        if (cloud != null) {
            cloud.close();
        }
    }

    private void publishRaw(String sensorId, String json) {
        site.publish("coldtrace/site01/" + sensorId + "/telemetry", json);
    }

    private Optional<JsonObject> forwarded(java.util.function.Predicate<JsonObject> match) {
        return cloud.payloads().stream()
                .map(p -> {
                    try {
                        return Jsons.object(p);
                    } catch (Exception e) {
                        return null;
                    }
                })
                .filter(o -> o != null && match.test(o))
                .findFirst();
    }

    @Test
    void preservesIdentifiedDelayedTimeAndOptionalReadings() {
        publishRaw("GC01", "{\"v\":1,\"msgId\":\"gc-boot-1\",\"seq\":1,"
                + "\"ts\":\"2026-01-01T00:00:00.000Z\",\"door\":true}");
        JsonObject msg = Rest.waitFor(
                () -> forwarded(o -> "gc-boot-1".equals(Jsons.str(o, "msgId"))).orElse(null),
                "gateway forwards identified reading", 30);
        assertEquals("2026-01-01T00:00:00.000Z", Jsons.str(msg, "ts"));
        assertEquals("gc-boot-1", Jsons.str(msg, "msgId"));
        assertEquals(1, msg.getInt("seq"));
        assertFalse(msg.containsKey("temperature"), "no temperature was sent");
        assertTrue(msg.getBoolean("doorOpen"));
    }

    @Test
    void labelsLegacyIdentityAndClockFallback() {
        publishRaw("GC02", "{\"temperature\":2.5}");
        JsonObject msg = Rest.waitFor(
                () -> forwarded(o -> "GC02".equals(Jsons.str(o, "sensorId"))).orElse(null),
                "gateway forwards legacy reading", 30);
        assertEquals("gateway", Jsons.str(msg, "tsSource"));
        assertEquals("legacy_timestamp", Jsons.str(msg, "identitySource"));
    }

    @Test
    void rejectsBadVersionFutureRangeAndSequence() {
        // One distinct sensor id per bad message, so absence from the cloud is unambiguous.
        List<String> bad = List.of(
                "{\"v\":99,\"temperature\":2}",
                "{\"ts\":" + (System.currentTimeMillis() + 3600000) + ",\"temperature\":2}",
                "{\"temperature\":90}",
                "{\"temperature\":2,\"seq\":-1}",
                "{\"temperature\":2,\"msgId\":\"bad id\"}");
        for (int i = 0; i < bad.size(); i++) {
            publishRaw("GCBAD" + i, bad.get(i));
        }
        // Give the gateway time to process, then confirm none of them were forwarded.
        Rest.sleep(4000);
        for (int i = 0; i < bad.size(); i++) {
            final String sensor = "GCBAD" + i;
            assertTrue(forwarded(o -> sensor.equals(Jsons.str(o, "sensorId"))).isEmpty(),
                    "bad message for " + sensor + " must not reach the cloud");
        }
        // Sanity: a good message from a fresh sensor still gets through, proving the pipe is live.
        publishRaw("GCOK", "{\"v\":1,\"msgId\":\"gc-ok\",\"temperature\":2.4}");
        assertNotNull(Rest.waitFor(() -> forwarded(o -> "gc-ok".equals(Jsons.str(o, "msgId"))).orElse(null),
                "good control message is forwarded", 30));
    }
}
