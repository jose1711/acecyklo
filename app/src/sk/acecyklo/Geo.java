package sk.acecyklo;

/** Web Mercator in normalized coordinates 0..1 and a fast distance. */
final class Geo {
    private Geo() {}

    static double x(double lon) { return (lon + 180.0) / 360.0; }

    static double y(double lat) {
        if (lat > 85.05) lat = 85.05;
        if (lat < -85.05) lat = -85.05;
        double r = Math.toRadians(lat);
        return (1.0 - Math.log(Math.tan(r) + 1.0 / Math.cos(r)) / Math.PI) / 2.0;
    }

    static double lon(double x) { return x * 360.0 - 180.0; }

    static double lat(double y) {
        double n = Math.PI - 2.0 * Math.PI * y;
        return Math.toDegrees(Math.atan(0.5 * (Math.exp(n) - Math.exp(-n))));
    }

    /** Metres per pixel at the given latitude and zoom (256 px tiles). */
    static double mpp(double lat, int zoom) {
        return 156543.03392 * Math.cos(Math.toRadians(lat)) / (1 << zoom);
    }

    /** Equirectangular approximation in metres - good enough for short distances. */
    static double fastDist(double lat1, double lon1, double lat2, double lon2) {
        double k = Math.cos(Math.toRadians((lat1 + lat2) * 0.5));
        double dx = (lon2 - lon1) * k, dy = lat2 - lat1;
        return Math.sqrt(dx * dx + dy * dy) * 111195.0;
    }
}
