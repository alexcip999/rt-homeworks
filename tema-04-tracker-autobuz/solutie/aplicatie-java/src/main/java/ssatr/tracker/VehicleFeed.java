package ssatr.tracker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import ssatr.tracker.Model.Vehicle;

/**
 * Pozițiile vehiculelor din RabbitMQ: o coadă proprie, temporară, legată de
 * exchange-ul fanout cluj.vehicles. Așa primim toată flota, indiferent câți
 * colegi sunt conectați (spre deosebire de coada comună ctp.cluj.vehicles).
 */
final class VehicleFeed implements AutoCloseable {

    private final Config cfg;
    private final Consumer<Vehicle> sink;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong received = new AtomicLong();
    private Connection connection;

    VehicleFeed(Config cfg, Consumer<Vehicle> sink) {
        this.cfg = cfg;
        this.sink = sink;
    }

    void start() throws IOException, TimeoutException {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Config.RABBIT_HOST);
        f.setPort(Config.RABBIT_PORT);
        f.setUsername(cfg.rabbitUser);
        f.setPassword(cfg.rabbitPass);
        // la o cădere de rețea clientul se reconectează și redeclară coada și legătura
        f.setAutomaticRecoveryEnabled(true);
        f.setTopologyRecoveryEnabled(true);

        connection = f.newConnection(Config.STUDENT + "-tracker");
        Channel ch = connection.createChannel();
        ch.exchangeDeclare(Config.EXCHANGE, "fanout");        // nedurabil, exact ca pe server
        String queue = ch.queueDeclare().getQueue();           // exclusivă, ștearsă la deconectare
        ch.queueBind(queue, Config.EXCHANGE, "");
        ch.basicConsume(queue, true, (tag, msg) -> {
            received.incrementAndGet();
            try {
                Vehicle v = Vehicle.fromJson(json.readTree(msg.getBody()));
                if (v != null) sink.accept(v);
            } catch (IOException e) {
                // un mesaj stricat nu oprește consumatorul
            }
        }, tag -> { });
        System.out.println("RabbitMQ: coada " + queue + " legată de " + Config.EXCHANGE);
    }

    long received() {
        return received.get();
    }

    @Override
    public void close() {
        try {
            if (connection != null) connection.close();
        } catch (IOException | RuntimeException e) {
            // la oprire nu mai contează
        }
    }
}
