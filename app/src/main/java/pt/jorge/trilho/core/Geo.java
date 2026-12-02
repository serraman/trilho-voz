package pt.jorge.trilho.core;

/** Contas de geografia simples (distâncias em metros, rumos em graus). */
public final class Geo {
    private Geo() {}

    public static final double R = 6371000.0;

    public static double dist(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    /** Rumo de 1 para 2, 0 = norte, 90 = este. */
    public static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        double b = Math.toDegrees(Math.atan2(y, x));
        return (b + 360) % 360;
    }

    /** Diferença de rumo de a para b em [-180, 180); positivo = para a direita. */
    public static double angleDiff(double a, double b) {
        double d = ((b - a) % 360 + 540) % 360 - 180;
        return d;
    }

    public static String cardinal(double b) {
        String[] n = {"norte", "nordeste", "este", "sudeste", "sul", "sudoeste", "oeste", "noroeste"};
        int i = (int) Math.round(((b % 360) + 360) % 360 / 45.0) % 8;
        return n[i];
    }
}
