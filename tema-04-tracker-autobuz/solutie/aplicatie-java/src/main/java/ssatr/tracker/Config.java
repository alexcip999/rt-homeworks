package ssatr.tracker;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Setările aplicației. Cele publice sunt constante; cheia API și contul RabbitMQ
 * se citesc din variabile de mediu sau din tracker.properties (ignorat de git).
 */
public final class Config {

    public static final String STUDENT = "constantin-alexandru";

    public static final String API_BASE = "https://control.aut.utcluj.ro/publictransport";

    public static final String RABBIT_HOST = "control.aut.utcluj.ro";
    public static final int RABBIT_PORT = 11156;
    public static final String EXCHANGE = "cluj.vehicles";

    public static final String MQTT_BROKER = "tcp://control.aut.utcluj.ro:11188";

    /** ssatr/STUDENT/devices/DEVICE/KIND */
    public static String deviceTopic(String deviceId, String kind) {
        return "ssatr/" + STUDENT + "/devices/" + deviceId + "/" + kind;
    }

    public final String apiKey;
    public final String rabbitUser;
    public final String rabbitPass;
    /** null: placa se descoperă după mesajele "status" */
    public final String deviceId;

    private Config(String apiKey, String rabbitUser, String rabbitPass, String deviceId) {
        this.apiKey = apiKey;
        this.rabbitUser = rabbitUser;
        this.rabbitPass = rabbitPass;
        this.deviceId = deviceId;
    }

    public static Config load() throws IOException {
        Properties p = new Properties();
        Path file = Path.of("tracker.properties");
        if (Files.exists(file)) {
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            }
        }
        Config c = new Config(
                value("CTP_API_KEY", p, "api.key"),
                value("RABBIT_USER", p, "rabbit.user"),
                value("RABBIT_PASS", p, "rabbit.pass"),
                value("TRACKER_DEVICE", p, "device.id"));
        if (c.apiKey == null || c.rabbitUser == null || c.rabbitPass == null) {
            throw new IOException("lipsesc cheia API sau contul RabbitMQ: copiați tracker.properties.example "
                    + "în tracker.properties (în " + Path.of("").toAbsolutePath() + ") și completați-l, "
                    + "sau setați CTP_API_KEY, RABBIT_USER, RABBIT_PASS");
        }
        return c;
    }

    private static String value(String env, Properties p, String key) {
        String v = System.getenv(env);
        if (v == null || v.isBlank()) v = p.getProperty(key);
        return v == null || v.isBlank() ? null : v.trim();
    }
}
