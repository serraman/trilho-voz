package pt.jorge.trilho.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Análise do percurso: viragens, bifurcações, cruzamentos (vindos do OpenStreetMap)
 * e subidas/descidas.
 */
public final class Route {

    /** Cruzamento vindo do mapa: posição e pontos ~15 m ao longo de cada caminho que dele sai. */
    public static final class JunctionIn {
        public final double lat, lon;
        public final List<double[]> branches;
        public JunctionIn(double lat, double lon, List<double[]> branches) {
            this.lat = lat; this.lon = lon; this.branches = branches;
        }
    }

    /** Cruzamento que fica no percurso. */
    public static final class Junction {
        public double d, lat, lon;
        public boolean left, right;      // há caminhos laterais à esquerda / direita
        public double angle;             // viragem do percurso neste cruzamento
        public final List<Double> side = new ArrayList<>(); // ângulos dos caminhos laterais
    }

    public enum Kind { TURN, FORK }

    public static final class Event {
        public double d, lat, lon, angle;
        public Kind kind;
        public int side;                // +1 direita, -1 esquerda
        public boolean atJunction;
        // estado dos avisos (usado pelo Navigator)
        boolean far, near, now, straight;
    }

    public static final class Climb {
        public double start, end, grade; // grade em % (positivo sobe, negativo desce)
        boolean said;
        public boolean up() { return grade > 0; }
    }

    public final Track track;     // reamostrado a 5 m
    public final Track original;
    public final boolean hasMap;  // há dados de cruzamentos
    public final List<Junction> junctions = new ArrayList<>();
    public final List<Event> events = new ArrayList<>();
    public final List<Climb> climbs = new ArrayList<>();

    public static final double STEP = 5;

    public Route(Track original, List<JunctionIn> js) {
        this.original = original;
        this.track = original.resample(STEP);
        this.hasMap = js != null && !js.isEmpty();
        if (hasMap) buildJunctions(js);
        buildEvents();
        buildClimbs();
    }

    public double length() { return track.length(); }

    // ------------------------------------------------------------ cruzamentos

    private void buildJunctions(List<JunctionIn> js) {
        double total = track.length();
        List<Junction> raw = new ArrayList<>();
        // grelha dos pontos do percurso (~35 m) para encontrar depressa os cruzamentos perto do trilho
        java.util.HashMap<Long, List<Integer>> grid = new java.util.HashMap<>();
        for (int i = 0; i < track.size(); i++) {
            grid.computeIfAbsent(cell(track.lat[i], track.lon[i], 0, 0), k -> new ArrayList<>()).add(i);
        }
        List<Track.Proj> found = new ArrayList<>();
        for (JunctionIn j : js) {
            found.clear();
            List<Double> alongs = new ArrayList<>();
            for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) {
                List<Integer> l = grid.get(cell(j.lat, j.lon, a, b));
                if (l == null) continue;
                for (int i : l) {
                    if (Geo.dist(j.lat, j.lon, track.lat[i], track.lon[i]) < 20) alongs.add(track.cum[i]);
                }
            }
            if (alongs.isEmpty()) continue;
            Collections.sort(alongs);
            double start = alongs.get(0), prev = start;
            for (int k = 1; k <= alongs.size(); k++) {
                if (k == alongs.size() || alongs.get(k) - prev > 50) {
                    Track.Proj p = track.project(j.lat, j.lon, start - 10, prev + 10);
                    if (p != null) found.add(p);
                    if (k < alongs.size()) start = alongs.get(k);
                }
                if (k < alongs.size()) prev = alongs.get(k);
            }
            for (Track.Proj p : found) addJunction(raw, j, p, total);
        }
        Collections.sort(raw, (a, b) -> Double.compare(a.d, b.d));
        mergeJunctions(raw);
    }

    private static long cell(double lat, double lon, int da, int db) {
        long a = (long) Math.floor(lat * 3000) + da;
        long b = (long) Math.floor(lon * 2500) + db;
        return (a << 32) ^ (b & 0xffffffffL);
    }

    private void addJunction(List<Junction> raw, JunctionIn j, Track.Proj p, double total) {
        {
            if (p == null || p.cross > 12) return;
            if (p.along < 10 || p.along > total - 10) return;
            double bin = track.bearingBetween(p.along - 20, p.along);
            double bout = track.bearingBetween(p.along, p.along + 20);
            int n = j.branches.size();
            if (n < 3) return;
            double[] bb = new double[n];
            for (int i = 0; i < n; i++) bb[i] = Geo.bearing(j.lat, j.lon, j.branches.get(i)[0], j.branches.get(i)[1]);
            int inIdx = -1, outIdx = -1;
            double best = 999;
            for (int i = 0; i < n; i++) {
                double a = Math.abs(Geo.angleDiff((bin + 180) % 360, bb[i]));
                if (a < best) { best = a; inIdx = i; }
            }
            best = 999;
            for (int i = 0; i < n; i++) {
                if (i == inIdx) continue;
                double a = Math.abs(Geo.angleDiff(bout, bb[i]));
                if (a < best) { best = a; outIdx = i; }
            }
            Junction J = new Junction();
            J.d = p.along; J.lat = j.lat; J.lon = j.lon;
            J.angle = Geo.angleDiff(bin, bout);
            for (int i = 0; i < n; i++) {
                if (i == inIdx || i == outIdx) continue;
                double rel = Geo.angleDiff(bin, bb[i]);
                // caminho lateral praticamente igual à entrada ou à saída: ignorar
                if (Math.abs(Geo.angleDiff(bb[i], bb[inIdx])) < 20) continue;
                if (outIdx >= 0 && Math.abs(Geo.angleDiff(bb[i], bb[outIdx])) < 20) continue;
                J.side.add(rel);
                if (rel > 15 && rel < 170) J.right = true;
                if (rel < -15 && rel > -170) J.left = true;
            }
            if (J.side.isEmpty()) return;
            raw.add(J);
        }
    }

    private void mergeJunctions(List<Junction> raw) {
        // juntar cruzamentos muito próximos (ex.: dois nós do mesmo cruzamento)
        for (Junction J : raw) {
            if (!junctions.isEmpty()) {
                Junction last = junctions.get(junctions.size() - 1);
                if (J.d - last.d < 12) {
                    last.left |= J.left;
                    last.right |= J.right;
                    last.side.addAll(J.side);
                    continue;
                }
            }
            junctions.add(J);
        }
    }

    // --------------------------------------------------------------- viragens

    private void buildEvents() {
        Track t = track;
        int n = t.size();
        List<Event> list = new ArrayList<>();

        // 1) cruzamentos com viragem ou bifurcação
        for (Junction J : junctions) {
            double a = J.angle;
            if (Math.abs(a) >= 35) {
                list.add(event(Kind.TURN, J.d, a, true));
            } else {
                // bifurcação: outro caminho também quase em frente
                Double fork = null;
                for (double rel : J.side) {
                    if (Math.abs(rel) < 50 && (fork == null || Math.abs(rel - a) < Math.abs(fork - a))) fork = rel;
                }
                if (fork != null) {
                    Event e = event(Kind.FORK, J.d, a, true);
                    e.side = a >= fork ? 1 : -1;
                    list.add(e);
                }
            }
        }

        // 2) viragens pela forma da linha
        int W = 5; // 25 m
        double[] delta = new double[n];
        for (int k = W; k < n - W; k++) {
            double bi = Geo.bearing(t.lat[k - W], t.lon[k - W], t.lat[k], t.lon[k]);
            double bo = Geo.bearing(t.lat[k], t.lon[k], t.lat[k + W], t.lon[k + W]);
            delta[k] = Geo.angleDiff(bi, bo);
        }
        double minAngle = hasMap ? 50 : 40;
        List<Event> geo = new ArrayList<>();
        int k = W;
        while (k < n - W) {
            if (Math.abs(delta[k]) >= minAngle * 0.8) {
                int best = k;
                int sign = delta[k] > 0 ? 1 : -1;
                int m = k;
                while (m < n - W && delta[m] * sign > 0 && m - k < 20) {
                    if (Math.abs(delta[m]) > Math.abs(delta[best])) best = m;
                    m++;
                }
                int W2 = 6;
                int i0 = Math.max(0, best - W2), i1 = Math.min(n - 1, best + W2);
                double a = Geo.angleDiff(
                        Geo.bearing(t.lat[i0], t.lon[i0], t.lat[best], t.lon[best]),
                        Geo.bearing(t.lat[best], t.lon[best], t.lat[i1], t.lon[i1]));
                if (Math.abs(a) >= minAngle) geo.add(event(Kind.TURN, t.cum[best], a, false));
                k = Math.max(m, best + 4);
            } else {
                k++;
            }
        }
        for (Event g : geo) {
            boolean covered = false;
            for (Junction J : junctions) if (Math.abs(J.d - g.d) < 30) { covered = true; break; }
            for (Event e : list) if (Math.abs(e.d - g.d) < 30) { covered = true; break; }
            if (!covered) list.add(g);
        }

        Collections.sort(list, (a, b) -> Double.compare(a.d, b.d));
        for (Event e : list) {
            if (!events.isEmpty() && e.d - events.get(events.size() - 1).d < 15) continue;
            if (e.d < 15 || e.d > length() - 10) continue;
            events.add(e);
        }
    }

    private Event event(Kind kind, double d, double angle, boolean atJ) {
        Event e = new Event();
        e.kind = kind;
        e.d = d;
        e.angle = angle;
        e.side = angle >= 0 ? 1 : -1;
        e.atJunction = atJ;
        int i = track.indexAt(d);
        e.lat = track.lat[i];
        e.lon = track.lon[i];
        return e;
    }

    // ------------------------------------------------------- subidas/descidas

    private void buildClimbs() {
        Track t = track;
        if (!t.hasEle) return;
        int n = t.size();
        if (n < 20) return;
        // suavizar altitudes (janela de ±20 m)
        double[] e = new double[n];
        int H = 4;
        for (int i = 0; i < n; i++) {
            double s = 0; int c = 0;
            for (int j = Math.max(0, i - H); j <= Math.min(n - 1, i + H); j++) { s += t.ele[j]; c++; }
            e[i] = s / c;
        }
        // inclinação em % com janela de 50 m
        int G = 5;
        double[] g = new double[n];
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - G), b = Math.min(n - 1, i + G);
            double len = t.cum[b] - t.cum[a];
            g[i] = len <= 0 ? 0 : (e[b] - e[a]) / len * 100;
        }
        findSegments(g, e, 6, 1);   // subidas >= 6 %
        findSegments(g, e, 8, -1);  // descidas >= 8 %
        Collections.sort(climbs, (a, b) -> Double.compare(a.start, b.start));
    }

    private void findSegments(double[] g, double[] e, double thr, int sign) {
        Track t = track;
        int n = g.length;
        List<int[]> segs = new ArrayList<>();
        int i = 0;
        while (i < n) {
            if (g[i] * sign >= thr) {
                int j = i;
                int gap = 0;
                int lastGood = i;
                while (j < n && gap <= 3) {
                    if (g[j] * sign >= thr * 0.7) { lastGood = j; gap = 0; } else gap++;
                    j++;
                }
                segs.add(new int[]{i, lastGood});
                i = lastGood + 1;
            } else i++;
        }
        // juntar segmentos separados por menos de 30 m
        List<int[]> merged = new ArrayList<>();
        for (int[] s : segs) {
            if (!merged.isEmpty()) {
                int[] last = merged.get(merged.size() - 1);
                if (t.cum[s[0]] - t.cum[last[1]] < 30) { last[1] = s[1]; continue; }
            }
            merged.add(s);
        }
        for (int[] s : merged) {
            double len = t.cum[s[1]] - t.cum[s[0]];
            double dh = e[s[1]] - e[s[0]];
            if (len < 40 || Math.abs(dh) < 4) continue;
            double grade = dh / len * 100;
            if (grade * sign < thr * 0.8) continue;
            Climb c = new Climb();
            c.start = t.cum[s[0]];
            c.end = t.cum[s[1]];
            c.grade = grade;
            climbs.add(c);
        }
    }

    /** Último cruzamento até à distância d (ou null). */
    public Junction lastJunctionBefore(double d) {
        Junction r = null;
        for (Junction J : junctions) { if (J.d <= d) r = J; else break; }
        return r;
    }

    /** Quantos cruzamentos com caminho do lado `side` há entre `from` e `to`. */
    public int junctionsWithSide(double from, double to, int side) {
        int c = 0;
        for (Junction J : junctions) {
            if (J.d <= from || J.d >= to) continue;
            if (side > 0 ? J.right : J.left) c++;
        }
        return c;
    }
}
