package pt.jorge.trilho.core;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/** Linha do percurso: pontos, altitudes (NaN se não houver) e distância acumulada. */
public final class Track {
    public final String name;
    public final double[] lat, lon, ele, cum;
    public final boolean hasEle;

    public Track(String name, double[] lat, double[] lon, double[] ele) {
        this.name = name;
        this.lat = lat;
        this.lon = lon;
        this.ele = ele;
        int n = lat.length;
        cum = new double[n];
        for (int i = 1; i < n; i++) cum[i] = cum[i - 1] + Geo.dist(lat[i - 1], lon[i - 1], lat[i], lon[i]);
        int withEle = 0;
        for (double e : ele) if (!Double.isNaN(e)) withEle++;
        hasEle = n > 0 && withEle >= n * 0.8;
    }

    public int size() { return lat.length; }

    public double length() { return cum.length == 0 ? 0 : cum[cum.length - 1]; }

    // ---------------------------------------------------------------- GPX

    public static Track parseGpx(InputStream in) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Exception ignored) {}
        try { f.setExpandEntityReferences(false); } catch (Exception ignored) {}
        DocumentBuilder b = f.newDocumentBuilder();
        Document doc = b.parse(in);

        String name = firstText(doc, "trk", "name");
        if (name == null) name = firstText(doc, "rte", "name");
        if (name == null) name = firstText(doc, "metadata", "name");

        NodeList pts = doc.getElementsByTagNameNS("*", "trkpt");
        if (pts.getLength() < 2) pts = doc.getElementsByTagNameNS("*", "rtept");
        if (pts.getLength() < 2) pts = doc.getElementsByTagNameNS("*", "wpt");
        if (pts.getLength() < 2) throw new Exception("O ficheiro não tem pontos de percurso.");

        List<double[]> list = new ArrayList<>();
        for (int i = 0; i < pts.getLength(); i++) {
            Element e = (Element) pts.item(i);
            try {
                double la = Double.parseDouble(e.getAttribute("lat").trim());
                double lo = Double.parseDouble(e.getAttribute("lon").trim());
                double el = Double.NaN;
                NodeList ee = e.getElementsByTagNameNS("*", "ele");
                if (ee.getLength() > 0) {
                    try { el = Double.parseDouble(ee.item(0).getTextContent().trim()); } catch (Exception ignored) {}
                }
                if (!list.isEmpty()) {
                    double[] p = list.get(list.size() - 1);
                    if (Geo.dist(p[0], p[1], la, lo) < 0.5) continue; // pontos repetidos
                }
                list.add(new double[]{la, lo, el});
            } catch (NumberFormatException ignored) {}
        }
        if (list.size() < 2) throw new Exception("O ficheiro não tem pontos de percurso válidos.");
        double[] la = new double[list.size()], lo = new double[list.size()], el = new double[list.size()];
        for (int i = 0; i < list.size(); i++) {
            la[i] = list.get(i)[0];
            lo[i] = list.get(i)[1];
            el[i] = list.get(i)[2];
        }
        return new Track(name == null ? "Percurso" : name.trim(), la, lo, el);
    }

    private static String firstText(Document doc, String parent, String child) {
        NodeList ps = doc.getElementsByTagNameNS("*", parent);
        for (int i = 0; i < ps.getLength(); i++) {
            NodeList cs = ((Element) ps.item(i)).getElementsByTagNameNS("*", child);
            if (cs.getLength() > 0) {
                String t = cs.item(0).getTextContent();
                if (t != null && !t.trim().isEmpty()) return t;
            }
        }
        return null;
    }

    // ---------------------------------------------------------- reamostrar

    /** Novo percurso com um ponto a cada `step` metros (altitudes interpoladas e preenchidas). */
    public Track resample(double step) {
        double total = length();
        int n = Math.max(2, (int) Math.floor(total / step) + 1);
        double[] la = new double[n + 1], lo = new double[n + 1], el = new double[n + 1];
        double[] filled = fillEle();
        int seg = 0;
        int count = 0;
        for (int k = 0; k <= n; k++) {
            double d = Math.min(k * step, total);
            if (k == n) d = total;
            while (seg < size() - 2 && cum[seg + 1] < d) seg++;
            double segLen = cum[seg + 1] - cum[seg];
            double t = segLen <= 0 ? 0 : (d - cum[seg]) / segLen;
            t = Math.max(0, Math.min(1, t));
            la[count] = lat[seg] + (lat[seg + 1] - lat[seg]) * t;
            lo[count] = lon[seg] + (lon[seg + 1] - lon[seg]) * t;
            el[count] = filled == null ? Double.NaN : filled[seg] + (filled[seg + 1] - filled[seg]) * t;
            count++;
            if (d >= total) break;
        }
        double[] a = new double[count], b = new double[count], c = new double[count];
        System.arraycopy(la, 0, a, 0, count);
        System.arraycopy(lo, 0, b, 0, count);
        System.arraycopy(el, 0, c, 0, count);
        Track t = new Track(name, a, b, c);
        return t;
    }

    private double[] fillEle() {
        if (!hasEle) return null;
        double[] e = ele.clone();
        int n = e.length;
        int first = -1;
        for (int i = 0; i < n; i++) if (!Double.isNaN(e[i])) { first = i; break; }
        if (first < 0) return null;
        for (int i = 0; i < first; i++) e[i] = e[first];
        double last = e[first];
        for (int i = first; i < n; i++) {
            if (Double.isNaN(e[i])) e[i] = last; else last = e[i];
        }
        return e;
    }

    // ------------------------------------------------------------ projeção

    /** Resultado de projetar uma posição no percurso. */
    public static final class Proj {
        public double along;   // distância ao longo do percurso (m)
        public double cross;   // distância da posição ao percurso (m)
        public double lat, lon; // ponto mais próximo no percurso
        public int seg;
    }

    /** Ponto mais próximo do percurso entre as distâncias `from` e `to` (metros ao longo). */
    public Proj project(double plat, double plon, double from, double to) {
        Proj best = null;
        double coslat = Math.cos(Math.toRadians(plat));
        double k = Math.PI / 180 * Geo.R;
        int i0 = Math.max(0, indexAt(Math.max(0, from)) - 1);
        for (int i = i0; i < size() - 1; i++) {
            if (cum[i] > to) break;
            if (cum[i + 1] < from) continue;
            double ax = (lon[i] - plon) * coslat * k, ay = (lat[i] - plat) * k;
            double bx = (lon[i + 1] - plon) * coslat * k, by = (lat[i + 1] - plat) * k;
            double dx = bx - ax, dy = by - ay;
            double len2 = dx * dx + dy * dy;
            double t = len2 <= 0 ? 0 : -(ax * dx + ay * dy) / len2;
            t = Math.max(0, Math.min(1, t));
            double qx = ax + dx * t, qy = ay + dy * t;
            double d = Math.sqrt(qx * qx + qy * qy);
            if (best == null || d < best.cross) {
                if (best == null) best = new Proj();
                best.cross = d;
                best.along = cum[i] + (cum[i + 1] - cum[i]) * t;
                best.lat = lat[i] + (lat[i + 1] - lat[i]) * t;
                best.lon = lon[i] + (lon[i + 1] - lon[i]) * t;
                best.seg = i;
            }
        }
        return best;
    }

    public Proj project(double plat, double plon) {
        return project(plat, plon, -1, Double.MAX_VALUE);
    }

    /** Todas as passagens do percurso a menos de `thr` metros, entre `from` e `to` (uma por passagem). */
    public java.util.List<Proj> candidates(double plat, double plon, double from, double to, double thr) {
        // mínimos locais da distância ao longo do percurso (cada passagem dá pelo menos um)
        java.util.List<Proj> segs = new java.util.ArrayList<>();
        int i0 = Math.max(0, indexAt(Math.max(0, from)) - 1);
        for (int i = i0; i < size() - 1; i++) {
            if (cum[i] > to) break;
            if (cum[i + 1] < from) continue;
            double len = cum[i + 1] - cum[i];
            double eps = Math.min(1e-6, len / 4);
            Proj p = project(plat, plon, cum[i] + eps, cum[i + 1] - eps);
            if (p != null) segs.add(p);
        }
        java.util.List<Proj> out = new java.util.ArrayList<>();
        for (int k = 0; k < segs.size(); k++) {
            Proj p = segs.get(k);
            if (p.cross > thr) continue;
            boolean minL = k == 0 || p.cross <= segs.get(k - 1).cross;
            boolean minR = k == segs.size() - 1 || p.cross < segs.get(k + 1).cross;
            if (minL && minR) out.add(p);
        }
        return out;
    }

    /**
     * Primeira passagem do percurso (a partir de `from`) que fica a menos de `thr` metros.
     * Serve para percursos de ida e volta ou circulares, que passam duas vezes no mesmo sítio.
     */
    public Proj projectFirst(double plat, double plon, double thr, double from) {
        Proj first = null;
        double stepD = 50;
        for (double a = Math.max(0, from); a < length(); a += stepD) {
            Proj p = project(plat, plon, a, a + stepD);
            if (p != null && p.cross <= thr) {
                // refinar à volta desta passagem
                Proj q = project(plat, plon, a - 60, a + stepD + 60);
                first = q != null ? q : p;
                break;
            }
        }
        return first;
    }

    /** Índice do ponto (num percurso reamostrado) mais perto da distância `d`. */
    public int indexAt(double d) {
        int lo = 0, hi = size() - 1;
        while (lo < hi) {
            int mid = (lo + hi) / 2;
            if (cum[mid] < d) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Rumo do percurso entre as distâncias d1 e d2. */
    public double bearingBetween(double d1, double d2) {
        int i = indexAt(Math.max(0, d1)), j = indexAt(Math.min(length(), d2));
        if (i == j) {
            if (j < size() - 1) j++; else if (i > 0) i--;
        }
        return Geo.bearing(lat[i], lon[i], lat[j], lon[j]);
    }
}
