package ssatr.tracker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import ssatr.tracker.Model.DirectionDetail;
import ssatr.tracker.Model.DirectionInfo;
import ssatr.tracker.Model.LineInfo;
import ssatr.tracker.Model.Stop;
import ssatr.tracker.Model.Vehicle;

/** Clientul API-ului REST CTP Cluj live: liniile, traseele cu stații și (o dată, la pornire) flota. */
final class CtpApi {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String apiKey;

    CtpApi(String apiKey) {
        this.apiKey = apiKey;
    }

    List<LineInfo> lines() throws IOException, InterruptedException {
        List<LineInfo> out = new ArrayList<>();
        for (JsonNode l : get("/api/lines").path("lines")) {
            List<DirectionInfo> dirs = new ArrayList<>();
            for (JsonNode d : l.path("directions")) {
                dirs.add(new DirectionInfo(d.path("trip_id").asText(), d.path("direction_id").asInt(),
                        d.path("headsign").asText()));
            }
            out.add(new LineInfo(l.path("route_id").asInt(), l.path("line").asText(), l.path("name").asText(),
                    l.path("type").asText(), dirs));
        }
        return out;
    }

    List<DirectionDetail> line(int routeId) throws IOException, InterruptedException {
        List<DirectionDetail> out = new ArrayList<>();
        for (JsonNode d : get("/api/line?route_id=" + routeId).path("directions")) {
            List<double[]> shape = new ArrayList<>();
            for (JsonNode pt : d.path("shape")) {
                shape.add(new double[] {pt.get(0).asDouble(), pt.get(1).asDouble()});
            }
            List<Stop> stops = new ArrayList<>();
            for (JsonNode s : d.path("stops")) {
                stops.add(new Stop(s.path("id").asInt(), s.path("name").asText(), s.path("lat").asDouble(),
                        s.path("lon").asDouble()));
            }
            out.add(new DirectionDetail(d.path("trip_id").asText(), d.path("direction_id").asInt(),
                    d.path("headsign").asText(), shape, stops));
        }
        return out;
    }

    /** Vehiculele în circulație acum: doar pentru a nu porni urmărirea „orb”. */
    List<Vehicle> live() throws IOException, InterruptedException {
        List<Vehicle> out = new ArrayList<>();
        for (JsonNode n : get("/api/live").path("live")) {
            Vehicle v = Vehicle.fromJson(n);
            if (v != null) out.add(v);
        }
        return out;
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(Config.API_BASE + path))
                .header("X-API-Key", apiKey)
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("GET " + path + ": HTTP " + resp.statusCode() + " " + resp.body());
        }
        return json.readTree(resp.body());
    }
}
