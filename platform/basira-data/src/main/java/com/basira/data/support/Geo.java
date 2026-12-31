package com.basira.data.support;

import java.util.List;

/**
 * 经纬度范围条件。范围跨越 180° 经线时（最小经度大于最大经度，例如 170 到 -170）拆成两段。
 * 启用 PostGIS 时用生成列 {@code geom} 的 GiST 索引（{@code &&} 包围盒相交），否则用 lat/lng 比较。
 */
public final class Geo {

    private Geo() {
    }

    /** 校验范围：纬度最小值不大于最大值；经度允许跨越 180° 经线。 */
    public static boolean valid(double minLng, double minLat, double maxLng, double maxLat) {
        return minLat <= maxLat && Math.abs(minLat) <= 90 && Math.abs(maxLat) <= 90 && Math.abs(minLng) <= 180
                && Math.abs(maxLng) <= 180;
    }

    /**
     * @param alias 表别名（可为空）
     * @return 带括号的条件，参数追加到 {@code args}
     */
    public static String bbox(String alias, boolean postgis, double minLng, double minLat, double maxLng, double maxLat,
                              List<Object> args) {
        String p = alias == null || alias.isEmpty() ? "" : alias + ".";
        double[][] ranges = minLng <= maxLng ? new double[][] {{minLng, maxLng}} : new double[][] {{minLng, 180}, {-180, maxLng}};
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < ranges.length; i++) {
            if (i > 0) {
                sb.append(" OR ");
            }
            if (postgis) {
                sb.append(p).append("geom && ST_MakeEnvelope(?, ?, ?, ?, 4326)");
                args.add(ranges[i][0]);
                args.add(minLat);
                args.add(ranges[i][1]);
                args.add(maxLat);
            } else {
                sb.append("(").append(p).append("lng BETWEEN ? AND ? AND ").append(p).append("lat BETWEEN ? AND ?)");
                args.add(ranges[i][0]);
                args.add(ranges[i][1]);
                args.add(minLat);
                args.add(maxLat);
            }
        }
        return sb.append(")").toString();
    }
}
