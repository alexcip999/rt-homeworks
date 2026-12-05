package ssatr.tracker;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

/** Datele din API-ul REST și din RabbitMQ. */
final class Model {

    private Model() {
    }

    /** O linie din /api/lines. line ("24B") nu este unic; routeId este. */
    record LineInfo(int routeId, String line, String name, String type, List<DirectionInfo> directions) {
    }

    /** Un sens al liniei. */
    record DirectionInfo(String tripId, int directionId, String headsign) {
    }

    record Stop(int id, String name, double lat, double lon) {
    }

    /** Un sens din /api/line?route_id=N: traseul și stațiile, în ordinea parcurgerii. */
    record DirectionDetail(String tripId, int directionId, String headsign, List<double[]> shape, List<Stop> stops) {
    }

    /** O poziție a unui vehicul (un mesaj din cluj.vehicles sau un element din /api/live). */
    record Vehicle(int id, String label, int routeId, String tripId, String line,
                   double lat, double lon, double speed, Instant timestamp) {

        /** null dacă lipsește un câmp fără de care poziția nu se poate folosi. */
        static Vehicle fromJson(JsonNode n) {
            if (!n.hasNonNull("id") || !n.hasNonNull("route_id") || !n.hasNonNull("lat")
                    || !n.hasNonNull("lon") || !n.hasNonNull("timestamp")) {
                return null;
            }
            Instant ts;
            try {
                ts = Instant.parse(n.get("timestamp").asText());
            } catch (DateTimeParseException e) {
                return null;
            }
            String trip = n.hasNonNull("trip_id") ? n.get("trip_id").asText() : null;
            if (trip != null && trip.isBlank()) trip = null;
            return new Vehicle(n.get("id").asInt(), n.path("label").asText("?"), n.get("route_id").asInt(), trip,
                    n.path("line").asText("?"), n.get("lat").asDouble(), n.get("lon").asDouble(),
                    n.path("speed").asDouble(0), ts);
        }
    }
}
