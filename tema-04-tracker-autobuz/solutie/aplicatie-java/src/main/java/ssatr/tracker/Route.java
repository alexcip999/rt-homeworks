package ssatr.tracker;

import java.util.List;

/**
 * Traseul unui sens, ca linie poligonală, cu distanța cumulată de la capăt.
 *
 * Un punct (vehicul sau stație) se proiectează pe cel mai apropiat segment: rezultă
 * distanța de-a lungul traseului (along) și cât de departe e punctul de traseu (offset).
 * Diferența de along dintre vehicul și stație este distanța pe care o mai are de mers
 * autobuzul, mult mai realistă decât distanța în linie dreaptă.
 *
 * Pe distanțe de câțiva km, coordonatele se pot trata local ca plane (proiecție
 * echirectangulară), cu o eroare neglijabilă.
 */
final class Route {

    private static final double EARTH_R = 6_371_000.0;

    record Projection(double along, double offset) {
    }

    private final double[] lat;
    private final double[] lon;
    private final double[] cum;   // cum[i] = distanța de la primul punct la punctul i, în m

    Route(List<double[]> points) {
        if (points.size() < 2) throw new IllegalArgumentException("traseul are mai puțin de două puncte");
        int n = points.size();
        lat = new double[n];
        lon = new double[n];
        cum = new double[n];
        for (int i = 0; i < n; i++) {
            lat[i] = points.get(i)[0];
            lon[i] = points.get(i)[1];
            if (i > 0) cum[i] = cum[i - 1] + distance(lat[i - 1], lon[i - 1], lat[i], lon[i]);
        }
    }

    double length() {
        return cum[cum.length - 1];
    }

    /** Proiecția pe tot traseul: segmentul cel mai apropiat. */
    Projection project(double la, double lo) {
        return project(la, lo, 0, Double.NaN);
    }

    /**
     * Proiecția, cu două corecturi pentru trasee care trec de două ori pe aceeași stradă
     * (bucle la capete, dus-întors pe aceeași arteră):
     * - doar segmentele de după minAlong (stațiile sunt în ordine, deci fiecare stație
     *   se caută după cea precedentă);
     * - dintre segmentele aproape la fel de apropiate (cel mult 30 m în plus), cel mai
     *   apropiat de hint (poziția anterioară a vehiculului), dacă există.
     */
    Projection project(double la, double lo, double minAlong, double hint) {
        int segs = lat.length - 1;
        double[] along = new double[segs];
        double[] offset = new double[segs];
        double best = Double.MAX_VALUE;
        for (int i = 0; i < segs; i++) {
            if (cum[i + 1] < minAlong) {
                offset[i] = Double.MAX_VALUE;
                continue;
            }
            // coordonate locale în metri, cu originea în începutul segmentului
            double k = Math.cos(Math.toRadians(lat[i]));
            double bx = Math.toRadians(lon[i + 1] - lon[i]) * k * EARTH_R;
            double by = Math.toRadians(lat[i + 1] - lat[i]) * EARTH_R;
            double px = Math.toRadians(lo - lon[i]) * k * EARTH_R;
            double py = Math.toRadians(la - lat[i]) * EARTH_R;
            double len2 = bx * bx + by * by;
            double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, (px * bx + py * by) / len2));
            along[i] = Math.max(minAlong, cum[i] + t * (cum[i + 1] - cum[i]));
            offset[i] = Math.hypot(px - t * bx, py - t * by);
            best = Math.min(best, offset[i]);
        }
        int pick = -1;
        for (int i = 0; i < segs; i++) {
            if (Double.isNaN(hint)) {
                if (offset[i] == best) {   // fără hint: chiar segmentul cel mai apropiat
                    pick = i;
                    break;
                }
            } else if (offset[i] <= best + 30
                    && (pick < 0 || Math.abs(along[i] - hint) < Math.abs(along[pick] - hint))) {
                pick = i;
            }
        }
        return new Projection(along[pick], offset[pick]);
    }

    /** Distanța pe sferă (haversine), în metri. */
    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_R * Math.asin(Math.sqrt(a));
    }
}
