package ssatr.tracker;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import ssatr.tracker.Model.DirectionDetail;
import ssatr.tracker.Model.LineInfo;
import ssatr.tracker.Model.Vehicle;

/**
 * Tracker personal de autobuz: aplicația Java.
 *
 * Fire de execuție:
 * - main:        meniul din consolă (alegerea liniei, a sensului și a stației);
 * - stdin:       citește liniile tastate și le pune în coada input;
 * - tracker:     singurul fir care atinge starea urmăririi (Tracker): pozițiile din
 *                RabbitMQ, mesajele plăcii și calculul periodic (la TICK) se execută
 *                toate aici, unul după altul, deci fără sincronizare;
 * - RabbitMQ și Paho: firele bibliotecilor; doar predau lucrul firului tracker.
 */
public final class TrackerApp implements BoardLink.Listener {

    /** perioada calculului și a mesajului BUS / NOBUS către placă */
    static final Duration TICK = Duration.ofSeconds(10);

    private static final String END = "\u0000END";   // urmărirea s-a încheiat de pe placă
    private static final String EOF = "\u0000EOF";   // stdin închis
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");

    record Selection(LineInfo line, DirectionDetail direction, int stopIndex, int walkSeconds) {
    }

    private final Config cfg;
    private final CtpApi api;
    private final BlockingQueue<String> input = new LinkedBlockingQueue<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tracker");
        t.setDaemon(true);
        return t;
    });
    private BoardLink board;
    private VehicleFeed feed;

    // folosite doar pe firul tracker
    private Tracker tracker;
    private String device;
    private ScheduledFuture<?> tick;
    private Instant trackSentAt = Instant.EPOCH;
    private String boardMode = "?";
    private String boardLed = "?";
    private int boardEta = -1;
    // pentru oprirea cu Ctrl+C (alt fir)
    private volatile String activeDevice;

    private TrackerApp(Config cfg) {
        this.cfg = cfg;
        this.api = new CtpApi(cfg.apiKey);
    }

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
        Config cfg;
        try {
            cfg = Config.load();
        } catch (IOException e) {
            System.out.println("Eroare: " + e.getMessage());
            System.exit(1);
            return;
        }
        new TrackerApp(cfg).run();
        System.exit(0);
    }

    private void run() throws Exception {
        System.out.println("=== Tracker personal de autobuz (" + Config.STUDENT + ") ===");
        List<LineInfo> lines = new ArrayList<>(api.lines());
        lines.sort(Comparator.comparingInt((LineInfo l) -> number(l.line())).thenComparing(LineInfo::line));
        System.out.println("API: " + lines.size() + " linii");

        board = new BoardLink(this);
        board.connect();
        feed = new VehicleFeed(cfg, v -> worker.execute(() -> {
            if (tracker != null) tracker.onVehicle(v, Instant.now());
        }));
        feed.start();
        startInputReader();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            String dev = activeDevice;   // Ctrl+C în timpul urmăririi: placa nu rămâne pornită
            if (dev != null) board.send(dev, "STOP");
        }));

        try {
            while (true) {
                Selection s = choose(lines);
                if (s == null) break;
                String dev = chooseDevice();
                if (dev == null) continue;
                List<Vehicle> seed = seed();
                worker.submit(() -> startTracking(s, dev, seed)).get();
                if (!trackingLoop()) break;
            }
        } finally {
            worker.submit(() -> stopTracking("ieșire din aplicație", true)).get();
            feed.close();
            board.close();
            worker.shutdown();
        }
    }

    // ---------------------------------------------------------------- meniul

    private Selection choose(List<LineInfo> lines) throws InterruptedException {
        while (true) {
            String s = ask("\nLinia (de ex. 24B), 'l' = lista liniilor, 'q' = ieșire: ");
            if (s == null || s.equalsIgnoreCase("q")) return null;
            if (s.isEmpty()) continue;
            if (s.equalsIgnoreCase("l")) {
                listLines(lines);
                continue;
            }
            List<LineInfo> match = lines.stream().filter(l -> l.line().equalsIgnoreCase(s)).toList();
            if (match.isEmpty()) {
                System.out.println("Nu există linia \"" + s + "\".");
                continue;
            }
            LineInfo line = match.get(0);
            if (match.size() > 1) {   // numărul liniei nu e unic (de ex. două linii 12)
                for (int i = 0; i < match.size(); i++) {
                    System.out.printf("  %d) %s  %s (%s)%n", i + 1, match.get(i).line(), match.get(i).name(), match.get(i).type());
                }
                int i = askIndex("Care dintre ele? ", match.size());
                if (i < 0) continue;
                line = match.get(i);
            }

            List<DirectionDetail> dirs;
            try {
                dirs = api.line(line.routeId());
            } catch (IOException e) {
                System.out.println("Nu am putut citi traseul: " + e.getMessage());
                continue;
            }
            dirs = dirs.stream().filter(d -> !d.stops().isEmpty()).toList();
            if (dirs.isEmpty()) {
                System.out.println("Linia nu are stații în API.");
                continue;
            }
            System.out.println("Linia " + line.line() + ": " + line.name() + " (" + line.type() + ")");
            for (int i = 0; i < dirs.size(); i++) {
                DirectionDetail d = dirs.get(i);
                System.out.printf("  %d) spre %s (%d stații, de la %s)%n", i + 1, d.headsign(), d.stops().size(),
                        d.stops().get(0).name());
            }
            int di = askIndex("Sensul: ", dirs.size());
            if (di < 0) continue;
            DirectionDetail dir = dirs.get(di);

            for (int i = 0; i < dir.stops().size(); i++) {
                System.out.printf("  %2d) %s%n", i + 1, dir.stops().get(i).name());
            }
            int si = askIndex("Stația ta: ", dir.stops().size());
            if (si < 0) continue;

            int walk = askInt("Câte minute faci până la stație? [5]: ", 5, 0, 60);
            return new Selection(line, dir, si, walk * 60);
        }
    }

    private static void listLines(List<LineInfo> lines) {
        Map<String, List<String>> byType = new TreeMap<>();
        for (LineInfo l : lines) byType.computeIfAbsent(l.type(), k -> new ArrayList<>()).add(l.line());
        byType.forEach((type, names) -> System.out.println(type + ": " + String.join(" ", names)));
    }

    private String chooseDevice() throws InterruptedException {
        if (cfg.deviceId != null) return cfg.deviceId;
        String d = board.recentDevice();
        if (d == null) {
            System.out.println("Aștept statusul plăcii (cel mult 30 s)...");
            for (int i = 0; i < 30 && d == null; i++) {
                Thread.sleep(1000);
                d = board.recentDevice();
            }
        }
        if (d == null) {
            String typed = ask("Nu a răspuns nicio placă. ID-ul plăcii (esp32-xxxxxx), Enter = renunț: ");
            return typed == null || typed.isEmpty() ? null : typed;
        }
        System.out.println("Placa: " + d);
        return d;
    }

    /** Flota de acum, din API, ca urmărirea să nu aștepte un minut până se adună pozițiile din RabbitMQ. */
    private List<Vehicle> seed() {
        try {
            return api.live();
        } catch (IOException e) {
            System.out.println("(/api/live indisponibil: " + e.getMessage() + "; aștept pozițiile din RabbitMQ)");
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    /** true: înapoi la meniu; false: ieșire. */
    private boolean trackingLoop() throws Exception {
        System.out.println("Comenzi: 'stop' = opresc urmărirea, 'q' = ieșire.");
        System.out.println("Pe placă: apăsare scurtă pe BOOT = am urcat, apăsare lungă (≥ 1,5 s) = renunț.");
        while (true) {
            String l = input.take();
            if (l.equals(END)) return true;
            if (l.equals(EOF)) return false;
            switch (l.trim().toLowerCase()) {
                case "stop" -> {
                    worker.submit(() -> stopTracking("urmărire oprită din aplicație", true)).get();
                    return true;
                }
                case "q" -> {
                    return false;
                }
                case "" -> { }
                default -> System.out.println("Comenzi: 'stop', 'q'.");
            }
        }
    }

    // ---------------------------------------------------------------- firul tracker

    private void startTracking(Selection s, String dev, List<Vehicle> seed) {
        tracker = new Tracker(s.line(), s.direction(), s.stopIndex(), s.walkSeconds());
        device = dev;
        activeDevice = dev;
        boardMode = "?";
        boardLed = "?";
        Instant now = Instant.now();
        for (Vehicle v : seed) tracker.onVehicle(v, now);
        System.out.printf("Urmăresc linia %s spre %s, stația %s (%.1f km de la capăt), %d min de mers pe jos.%n",
                s.line().line(), s.direction().headsign(), tracker.stop.name(), tracker.targetAlong() / 1000,
                s.walkSeconds() / 60);
        sendTrack();
        tick = worker.scheduleAtFixedRate(this::tick, 1, TICK.toSeconds(), TimeUnit.SECONDS);
    }

    private void sendTrack() {
        String stopName = tracker.stop.name().replace(';', ',');
        board.send(device, "TRACK;" + tracker.line.line() + ";" + tracker.walkSeconds + ";" + stopName);
        trackSentAt = Instant.now();
    }

    private void tick() {
        try {
            if (tracker == null) return;
            Tracker.Candidate c = tracker.next(Instant.now());
            String what;
            if (c == null) {
                board.send(device, "NOBUS");
                what = "nu vine niciun autobuz spre stație";
            } else {
                board.send(device, String.format("BUS;%d;%d;%d;%s", c.etaS(), Math.round(c.distanceM()), c.stopsAway(),
                        c.track().label));
                what = String.format("vehicul %s: %d stații, %.2f km, ~%d min (%.0f km/h)", c.track().label, c.stopsAway(),
                        c.distanceM() / 1000, Math.round(c.etaS() / 60.0), c.speed() * 3.6);
            }
            System.out.printf("[%s] %s → %s | %s | pe sens: %d vehicule | RabbitMQ: %d mesaje | placa: %s/%s%s%n",
                    LocalTime.now().format(HMS), tracker.line.line(), tracker.stop.name(), what, tracker.vehicleCount(),
                    feed.received(), boardMode, boardLed, boardEta >= 0 ? " eta " + boardEta + " s" : "");
        } catch (RuntimeException e) {
            // o excepție ar opri definitiv execuția periodică
            System.out.println("eroare la calcul: " + e);
        }
    }

    private void stopTracking(String reason, boolean sendStop) {
        if (tracker == null) return;
        tick.cancel(false);
        if (sendStop) board.send(device, "STOP");
        tracker = null;
        activeDevice = null;
        System.out.println(reason);
    }

    // ---------------------------------------------------------------- mesajele plăcii (firul Paho)

    @Override
    public void onStatus(String dev, String mode, String led, int etaS, int stops) {
        worker.execute(() -> {
            if (!dev.equals(device)) return;
            boardMode = mode;
            boardLed = led;
            boardEta = etaS;
            if (tracker != null && mode.equals("IDLE")
                    && Duration.between(trackSentAt, Instant.now()).compareTo(Duration.ofSeconds(15)) > 0) {
                System.out.println("Placa nu urmărește nimic (a repornit?): retrimit TRACK.");
                sendTrack();
            }
        });
    }

    @Override
    public void onBoarded(String dev, Instant when, String label) {
        worker.execute(() -> {
            if (tracker == null || !dev.equals(device)) {
                System.out.println("[" + dev + "] confirmare de urcare ignorată: nu urmăresc nimic pe această placă.");
                return;
            }
            Tracker.Track t = tracker.boardedVehicle(label);
            String vehicle = t == null ? "necunoscut" : t.label;
            long dist = t == null ? -1 : Math.round(Math.abs(tracker.targetAlong() - t.along));
            System.out.printf("%n*** CONFIRMARE de pe placă: ai urcat în %s spre %s, vehiculul %s, la %s (stația %s). ***%n",
                    tracker.line.line(), tracker.direction.headsign(), vehicle,
                    when.atZone(ZoneId.systemDefault()).toLocalTime().format(HMS), tracker.stop.name());
            if (t != null) System.out.println("    Ultima poziție cunoscută a vehiculului: la " + dist + " m de stație.");
            log(when, vehicle, dist);
            stopTracking("Drum bun! Urmărire încheiată.", false);
            input.add(END);
        });
    }

    @Override
    public void onCancel(String dev, Instant when) {
        worker.execute(() -> {
            if (tracker == null || !dev.equals(device)) return;
            stopTracking("\nUrmărire anulată de pe placă (apăsare lungă).", false);
            input.add(END);
        });
    }

    private void log(Instant when, String vehicle, long dist) {
        try {
            Path f = Path.of("data", "calatorii.csv");
            Files.createDirectories(f.getParent());
            if (!Files.exists(f)) Files.writeString(f, "moment;placa;linia;sens;statia;vehicul;distanta_m\n");
            String row = String.join(";", when.toString(), device, tracker.line.line(), tracker.direction.headsign(),
                    tracker.stop.name(), vehicle, Long.toString(dist)) + "\n";
            Files.writeString(f, row, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.out.println("nu am putut scrie în data/calatorii.csv: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- consola

    private void startInputReader() {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(System.in))) {
                String line;
                while ((line = r.readLine()) != null) input.add(line);
            } catch (IOException e) {
                // stdin închis
            }
            input.add(EOF);
        }, "stdin");
        t.setDaemon(true);
        t.start();
    }

    /** O linie tastată, fără spații la capete; null la EOF. */
    private String ask(String prompt) throws InterruptedException {
        System.out.print(prompt);
        System.out.flush();
        while (true) {
            String l = input.take();
            if (l.equals(EOF)) return null;
            if (!l.equals(END)) return l.trim();
        }
    }

    /** Un număr între 1 și n, întors ca index (0 … n-1); -1 pentru Enter (înapoi). */
    private int askIndex(String prompt, int n) throws InterruptedException {
        while (true) {
            String s = ask(prompt);
            if (s == null || s.isEmpty()) return -1;
            try {
                int i = Integer.parseInt(s);
                if (i >= 1 && i <= n) return i - 1;
            } catch (NumberFormatException e) {
                // cerem din nou
            }
            System.out.println("Scrieți un număr între 1 și " + n + " (Enter = înapoi).");
        }
    }

    private int askInt(String prompt, int def, int min, int max) throws InterruptedException {
        while (true) {
            String s = ask(prompt);
            if (s == null || s.isEmpty()) return def;
            try {
                int v = Integer.parseInt(s);
                if (v >= min && v <= max) return v;
            } catch (NumberFormatException e) {
                // cerem din nou
            }
            System.out.println("Scrieți un număr între " + min + " și " + max + ".");
        }
    }

    private static int number(String line) {
        String digits = line.replaceAll("\\D", "");
        return digits.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(digits);
    }
}
