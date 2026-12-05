package ssatr.tracker;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import ssatr.tracker.Model.DirectionDetail;
import ssatr.tracker.Model.LineInfo;
import ssatr.tracker.Model.Stop;
import ssatr.tracker.Model.Vehicle;

/**
 * Urmărirea unei linii, pe un sens, față de o stație.
 *
 * Ține ultima poziție a fiecărui vehicul de pe linie (cheia: id), proiectată pe traseu,
 * și o viteză medie observată. La cerere (tick) alege autobuzul care urmează să ajungă
 * în stație: cel mai apropiat dintre cele care nu au trecut încă de ea.
 *
 * Nu este thread-safe: se folosește doar de pe firul "tracker" al aplicației.
 */
final class Tracker {

    /** viteza comercială presupusă (cu tot cu opriri) până avem măsurători: ~16 km/h */
    static final double DEFAULT_SPEED = 4.5;
    static final double MIN_SPEED = 2.5;
    static final double MAX_SPEED = 12.0;
    /** un vehicul mai departe de traseu (depou, ocolire) nu se urmărește */
    static final double MAX_OFFSET_M = 120;
    /** de la această distanță autobuzul se consideră „în stație” */
    static final double AT_STOP_M = 40;
    /** pozițiile mai vechi de atât se ignoră */
    static final Duration MAX_POSITION_AGE = Duration.ofMinutes(3);
    /** un vehicul de la care nu a mai venit nimic de atâta timp este scos (retras, la depou) */
    static final Duration VEHICLE_TIMEOUT = Duration.ofMinutes(3);

    /** Ultima stare cunoscută a unui vehicul. */
    static final class Track {
        final int id;
        String label;
        String tripId;
        Instant timestamp;   // momentul raportării (UTC)
        Instant seenAt;      // momentul primirii, ceasul nostru
        double along;
        double offset;
        // m/s, medie exponențială de-a lungul traseului; pornește de la DEFAULT_SPEED, ca
        // o singură măsurătoare (o porțiune liberă, un semafor) să nu schimbe brusc ETA
        double speed = DEFAULT_SPEED;
        int dirScore;        // pentru vehiculele fără trip_id: >0 dacă merg în sensul nostru

        Track(int id) {
            this.id = id;
        }
    }

    /** Autobuzul ales: cât mai are până în stație. */
    record Candidate(Track track, double distanceM, int etaS, int stopsAway, double speed) {
    }

    final LineInfo line;
    final DirectionDetail direction;
    final int stopIndex;
    final Stop stop;
    final int walkSeconds;

    private final Route route;
    private final double[] stopAlong;
    private final Map<Integer, Track> tracks = new HashMap<>();

    Tracker(LineInfo line, DirectionDetail direction, int stopIndex, int walkSeconds) {
        this.line = line;
        this.direction = direction;
        this.stopIndex = stopIndex;
        this.stop = direction.stops().get(stopIndex);
        this.walkSeconds = walkSeconds;

        List<double[]> shape = direction.shape();
        if (shape.size() < 2) {
            // fără traseu: linia poligonală prin stații
            shape = new ArrayList<>();
            for (Stop s : direction.stops()) shape.add(new double[] {s.lat(), s.lon()});
        }
        route = new Route(shape);

        // stațiile sunt în ordinea parcurgerii: fiecare se caută după precedenta
        stopAlong = new double[direction.stops().size()];
        double min = 0;
        for (int i = 0; i < stopAlong.length; i++) {
            Stop s = direction.stops().get(i);
            stopAlong[i] = route.project(s.lat(), s.lon(), min, Double.NaN).along();
            min = stopAlong[i];
        }
    }

    double targetAlong() {
        return stopAlong[stopIndex];
    }

    /** O poziție nouă (din RabbitMQ sau din /api/live). */
    void onVehicle(Vehicle v, Instant now) {
        if (v.routeId() != line.routeId()) return;
        if (v.tripId() != null && !v.tripId().equals(direction.tripId())) {
            tracks.remove(v.id());   // pe celălalt sens (sau a întors la capăt)
            return;
        }
        if (Duration.between(v.timestamp(), now).compareTo(MAX_POSITION_AGE) > 0) return;

        Track t = tracks.get(v.id());
        if (t != null && !v.timestamp().isAfter(t.timestamp)) return;   // duplicat sau mai vechi

        Route.Projection p = route.project(v.lat(), v.lon(), 0, t == null ? Double.NaN : t.along);
        if (p.offset() > MAX_OFFSET_M) {
            tracks.remove(v.id());
            return;
        }
        if (t == null) {
            t = new Track(v.id());
            tracks.put(v.id(), t);
        } else {
            double dt = (v.timestamp().toEpochMilli() - t.timestamp.toEpochMilli()) / 1000.0;
            double d = p.along() - t.along;
            if (dt >= 5) {
                double observed = d / dt;
                if (observed >= -1 && observed <= 25) {   // altfel: salt (GPS, întoarcere la capăt)
                    observed = Math.max(0, observed);
                    t.speed = 0.7 * t.speed + 0.3 * observed;
                }
                if (Math.abs(d) > 20) t.dirScore = Math.max(-3, Math.min(3, t.dirScore + (d > 0 ? 1 : -1)));
            }
        }
        t.label = v.label();
        t.tripId = v.tripId();
        t.timestamp = v.timestamp();
        t.seenAt = now;
        t.along = p.along();
        t.offset = p.offset();
    }

    private boolean onOurDirection(Track t) {
        if (t.tripId != null) return t.tripId.equals(direction.tripId());
        return t.dirScore > 0;   // fără trip_id: doar dacă l-am văzut înaintând pe traseul nostru
    }

    /** Vehiculele de pe sensul nostru, cunoscute acum. */
    int vehicleCount() {
        return (int) tracks.values().stream().filter(this::onOurDirection).count();
    }

    /** Autobuzul care urmează să ajungă în stație, sau null dacă nu vine niciunul. */
    Candidate next(Instant now) {
        tracks.values().removeIf(t -> Duration.between(t.seenAt, now).compareTo(VEHICLE_TIMEOUT) > 0);

        Candidate best = null;
        for (Track t : tracks.values()) {
            if (!onOurDirection(t)) continue;
            double remaining = targetAlong() - t.along;
            if (remaining < -AT_STOP_M) continue;   // a trecut de stație
            remaining = Math.max(0, remaining);
            if (best != null && remaining >= best.distanceM()) continue;

            double speed = Math.max(MIN_SPEED, Math.min(MAX_SPEED, t.speed));
            // ETA față de acum: poziția e de la momentul raportării, de atunci autobuzul a mai mers
            double sinceReport = Math.max(0, (now.toEpochMilli() - t.timestamp.toEpochMilli()) / 1000.0);
            int eta = remaining <= AT_STOP_M ? 0 : (int) Math.max(0, Math.round(remaining / speed - sinceReport));

            int stops = 0;
            for (int i = 0; i <= stopIndex; i++) if (stopAlong[i] > t.along + AT_STOP_M) stops++;

            best = new Candidate(t, remaining, eta, stops, speed);
        }
        return best;
    }

    /** Vehiculul în care a urcat utilizatorul: cel cu eticheta trimisă de placă, altfel cel mai aproape de stație. */
    Track boardedVehicle(String label) {
        Track closest = null;
        for (Track t : tracks.values()) {
            if (t.label != null && t.label.equals(label)) return t;
            double d = Math.abs(targetAlong() - t.along);
            if (onOurDirection(t) && (closest == null || d < Math.abs(targetAlong() - closest.along))) closest = t;
        }
        return closest;
    }
}
