package pt.jorge.trilho;

import org.junit.Test;
import static org.junit.Assert.*;
import pt.jorge.trilho.core.*;
import java.io.*;
import java.util.*;

public class LocalTest {
    static final double LAT0 = 38.75, LON0 = -9.25;
    static double[] off(double north, double east) {
        double lat = LAT0 + north / 111195.0;
        double lon = LON0 + east / (111195.0 * Math.cos(Math.toRadians(LAT0)));
        return new double[]{lat, lon};
    }
    static List<double[]> br(double n, double e, double[][] dirs) {
        List<double[]> l = new ArrayList<>();
        for (double[] d : dirs) l.add(off(n + d[0] * 15, e + d[1] * 15));
        return l;
    }

    @Test
    public void percursoSimulado() throws Exception {
        // trilho: norte 600 m, este 300 m (a subir), depois curva à esquerda (norte) 400 m
        StringBuilder g = new StringBuilder("<?xml version=\"1.0\"?><gpx xmlns=\"http://www.topografix.com/GPX/1/1\"><trk><name>Teste</name><trkseg>");
        List<double[]> pts = new ArrayList<>();
        for (int n = 0; n <= 600; n += 10) pts.add(new double[]{n, 0, 50});
        for (int e = 10; e <= 300; e += 10) pts.add(new double[]{600, e, 50 + (e >= 100 && e <= 250 ? (e - 100) * 0.1 : (e > 250 ? 15 : 0))});
        for (int n = 610; n <= 1000; n += 10) pts.add(new double[]{n, 300, 65});
        for (double[] p : pts) {
            double[] ll = off(p[0], p[1]);
            g.append(String.format(Locale.ROOT, "<trkpt lat=\"%.7f\" lon=\"%.7f\"><ele>%.1f</ele></trkpt>", ll[0], ll[1], p[2]));
        }
        g.append("</trkseg></trk></gpx>");
        Track tr = Track.parseGpx(new ByteArrayInputStream(g.toString().getBytes("UTF-8")));
        System.out.println("Nome=" + tr.name + " pontos=" + tr.size() + " comp=" + Math.round(tr.length()) + " ele=" + tr.hasEle);

        boolean withMap = true;
        List<Route.JunctionIn> js = new ArrayList<>();
        if (withMap) {
            double[] j1 = off(300, 0); js.add(new Route.JunctionIn(j1[0], j1[1], br(300, 0, new double[][]{{1,0},{-1,0},{0,-1}}))); // só esquerda
            double[] j2 = off(500, 0); js.add(new Route.JunctionIn(j2[0], j2[1], br(500, 0, new double[][]{{1,0},{-1,0},{0,1}}))); // direita
            double[] j3 = off(600, 0); js.add(new Route.JunctionIn(j3[0], j3[1], br(600, 0, new double[][]{{1,0},{-1,0},{0,1},{0,-1}}))); // cruzamento
            double[] j4 = off(600, 150); js.add(new Route.JunctionIn(j4[0], j4[1], br(600, 150, new double[][]{{0,1},{0,-1},{-1,0}}))); // lateral direita (sul)
        }
        Route r = new Route(tr, js);
        System.out.println("Cruzamentos no percurso:");
        for (Route.Junction J : r.junctions) System.out.printf(Locale.ROOT, "  d=%.0f ang=%.0f L=%b R=%b%n", J.d, J.angle, J.left, J.right);
        System.out.println("Eventos:");
        for (Route.Event e : r.events) System.out.printf(Locale.ROOT, "  d=%.0f %s ang=%.0f lado=%d cruz=%b%n", e.d, e.kind, e.angle, e.side, e.atJunction);
        System.out.println("Subidas:");
        for (Route.Climb c : r.climbs) System.out.printf(Locale.ROOT, "  %.0f-%.0f %.1f%%%n", c.start, c.end, c.grade);

        final long[] T = {0};
        List<String> said = new ArrayList<>();
        Navigator nav = new Navigator(r, s -> { said.add(s); System.out.printf("[%4ds] %s%n", T[0] / 1000, s); });
        Random rnd = new Random(1);
        // caminho do utilizador: começa 80 m a sul-oeste, vai ao início, segue; no cruzamento a 600 m segue em frente (erro) 120 m, volta
        List<double[]> walk = new ArrayList<>();
        for (int i = 80; i >= 0; i -= 3) walk.add(new double[]{-i, -i * 0.3});
        for (double n = 0; n <= 600; n += 3) walk.add(new double[]{n, 0});
        for (double n = 603; n <= 720; n += 3) walk.add(new double[]{n, 0}); // erro
        for (double n = 720; n >= 600; n -= 3) walk.add(new double[]{n, 0}); // volta
        for (double e = 0; e <= 300; e += 3) walk.add(new double[]{600, e});
        for (double n = 600; n >= 560; n -= 3) walk.add(new double[]{n, 300}); // sentido contrário? (fora)
        for (double n = 560; n <= 600; n += 3) walk.add(new double[]{n, 300});
        for (double n = 603; n <= 1000; n += 3) walk.add(new double[]{n, 300});
        double[] prev = null;
        for (double[] w : walk) {
            double[] ll = off(w[0] + rnd.nextGaussian() * 3, w[1] + rnd.nextGaussian() * 3);
            nav.onFix(ll[0], ll[1], 6, Double.NaN, T[0]);
            T[0] += 2000;
        }
        System.out.println("Resumo final: " + nav.summary());
        System.out.println(Navigator.fmt(1234) + " | " + Navigator.fmt(1000) + " | " + Navigator.fmt(12345) + " | " + Navigator.fmt(47));
    
        String all = String.join("\n", said);
        assertTrue(all, all.contains("Siga em frente durante 600 metros"));
        assertTrue(all, all.contains("vire na segunda à direita"));
        assertTrue(all, all.contains("vire na próxima à direita"));
        assertTrue(all, all.contains("Vire agora à direita"));
        assertTrue(all, all.contains("Volte atrás até ao último cruzamento"));
        assertTrue(all, all.contains("Voltou ao percurso"));
        assertTrue(all, all.contains("Subida nos próximos 150 metros"));
        assertTrue(all, all.contains("Chegou ao fim do percurso"));
    }
}
