package ssatr.tracker;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

/**
 * Legătura MQTT cu placa.
 *
 * Primește:  ssatr/STUDENT/devices/+/status  "deviceId;timestamp;mod;led;eta;statii"
 *            ssatr/STUDENT/devices/+/events  "deviceId;timestamp;BOARDED;eticheta" sau "deviceId;timestamp;CANCEL"
 * Trimite:   ssatr/STUDENT/devices/DEVICE/commands  TRACK / BUS / NOBUS / STOP
 *
 * Mesajele primite se predau listener-ului pe firul clientului MQTT: listener-ul
 * nu trebuie să publice de acolo (Paho se poate bloca), ci să mute lucrul pe alt fir.
 */
final class BoardLink implements AutoCloseable {

    interface Listener {
        void onStatus(String deviceId, String mode, String led, int etaS, int stops);

        void onBoarded(String deviceId, Instant when, String label);

        void onCancel(String deviceId, Instant when);
    }

    private final MqttClient client;
    private final Listener listener;
    private final Map<String, Instant> lastSeen = new ConcurrentHashMap<>();

    BoardLink(Listener listener) throws MqttException {
        this.listener = listener;
        String id = Config.STUDENT + "-tracker-app-" + UUID.randomUUID().toString().substring(0, 8);
        client = new MqttClient(Config.MQTT_BROKER, id, new MemoryPersistence());
    }

    void connect() throws MqttException {
        client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                // abonarea se reface la fiecare (re)conectare (sesiune curată)
                try {
                    client.subscribe("ssatr/" + Config.STUDENT + "/devices/+/status", 1);
                    client.subscribe("ssatr/" + Config.STUDENT + "/devices/+/events", 1);
                } catch (MqttException e) {
                    System.out.println("[mqtt] abonarea a eșuat: " + e.getMessage());
                }
                if (reconnect) System.out.println("[mqtt] reconectat la " + serverURI);
            }

            @Override
            public void connectionLost(Throwable cause) {
                System.out.println("[mqtt] conexiune pierdută (" + cause.getMessage() + "), reîncerc");
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                handle(topic, new String(message.getPayload(), StandardCharsets.UTF_8));
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
            }
        });
        MqttConnectOptions o = new MqttConnectOptions();
        o.setAutomaticReconnect(true);
        o.setCleanSession(true);
        o.setConnectionTimeout(10);
        client.connect(o);
        System.out.println("MQTT: conectat la " + Config.MQTT_BROKER);
    }

    private void handle(String topic, String text) {
        String kind = topic.substring(topic.lastIndexOf('/') + 1);
        String[] f = text.trim().split(";");
        if (f.length < 3) return;
        String dev = f[0];
        lastSeen.put(dev, Instant.now());
        try {
            if (kind.equals("status") && f.length >= 6) {
                listener.onStatus(dev, f[2], f[3], Integer.parseInt(f[4]), Integer.parseInt(f[5]));
            } else if (kind.equals("events")) {
                Instant when = Instant.ofEpochMilli(Long.parseLong(f[1]));
                if (f[2].equals("BOARDED")) listener.onBoarded(dev, when, f.length > 3 ? f[3] : "");
                else if (f[2].equals("CANCEL")) listener.onCancel(dev, when);
            }
        } catch (NumberFormatException e) {
            System.out.println("[mqtt] mesaj greșit pe " + topic + ": " + text);
        }
    }

    /** Placa care și-a publicat cel mai recent statusul, dacă a făcut-o în ultimele 60 s. */
    String recentDevice() {
        Instant limit = Instant.now().minus(Duration.ofSeconds(60));
        return lastSeen.entrySet().stream()
                .filter(e -> e.getValue().isAfter(limit))
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null);
    }

    void send(String deviceId, String command) {
        try {
            MqttMessage m = new MqttMessage(command.getBytes(StandardCharsets.UTF_8));
            m.setQos(1);
            client.publish(Config.deviceTopic(deviceId, "commands"), m);
        } catch (MqttException e) {
            System.out.println("[mqtt] nu am putut trimite \"" + command + "\": " + e.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            if (client.isConnected()) client.disconnect(2000);
            client.close();
        } catch (MqttException e) {
            // la oprire nu mai contează
        }
    }
}
