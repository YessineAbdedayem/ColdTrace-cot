package tn.supcom.coldtrace.tests.support;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Real MQTT publishing and subscribing with Eclipse Paho, replacing the old mosquitto_pub calls.
 * Plain transport reaches the site brokers; the TLS transport reaches the cloud broker and trusts
 * only the development CA (see {@link DevCa}). The brokers are published on loopback by the test
 * Compose files so the client can connect from the host.
 */
public final class Mqtt implements AutoCloseable {

    private final MqttClient client;
    private final List<MqttMessage> received = new CopyOnWriteArrayList<>();
    private final List<String> receivedTopics = new CopyOnWriteArrayList<>();

    private Mqtt(MqttClient client) {
        this.client = client;
    }

    /** Connects to a plain-MQTT broker (tcp://host:port). */
    public static Mqtt plain(String host, int port) {
        return connect("tcp://" + host + ":" + port, null, null, null);
    }

    /** Connects to the TLS cloud broker (ssl://host:port) with a username and password. */
    public static Mqtt tls(String host, int port, String user, String pass) {
        return connect("ssl://" + host + ":" + port, user, pass, DevCa.mqttSocketFactory());
    }

    private static Mqtt connect(String uri, String user, String pass, javax.net.ssl.SSLSocketFactory ssl) {
        try {
            String clientId = "coldtrace-tests-" + Long.toHexString(System.nanoTime());
            MqttClient c = new MqttClient(uri, clientId, new MemoryPersistence());
            MqttConnectOptions opts = new MqttConnectOptions();
            opts.setCleanSession(true);
            opts.setConnectionTimeout(15);
            opts.setAutomaticReconnect(false);
            if (user != null) {
                opts.setUserName(user);
                opts.setPassword(pass.toCharArray());
            }
            if (ssl != null) {
                opts.setSocketFactory(ssl);
            }
            Mqtt wrapper = new Mqtt(c);
            c.setCallback(new MqttCallback() {
                @Override
                public void connectionLost(Throwable cause) {
                }

                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    wrapper.receivedTopics.add(topic);
                    wrapper.received.add(message);
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                }
            });
            c.connect(opts);
            return wrapper;
        } catch (Exception e) {
            throw new RuntimeException("MQTT connect to " + uri + " failed: " + e.getMessage(), e);
        }
    }

    public void publish(String topic, String payload) {
        try {
            MqttMessage m = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
            m.setQos(1);
            client.publish(topic, m);
        } catch (Exception e) {
            throw new RuntimeException("MQTT publish to " + topic + " failed: " + e.getMessage(), e);
        }
    }

    public void subscribe(String topicFilter) {
        try {
            client.subscribe(topicFilter, 1);
        } catch (Exception e) {
            throw new RuntimeException("MQTT subscribe to " + topicFilter + " failed: " + e.getMessage(), e);
        }
    }

    public List<String> payloads() {
        return received.stream().map(m -> new String(m.getPayload(), StandardCharsets.UTF_8)).toList();
    }

    public List<String> topics() {
        return List.copyOf(receivedTopics);
    }

    public void clearReceived() {
        received.clear();
        receivedTopics.clear();
    }

    @Override
    public void close() {
        try {
            if (client.isConnected()) {
                client.disconnect();
            }
            client.close();
        } catch (Exception ignored) {
            // closing a test client never fails the test
        }
    }
}
