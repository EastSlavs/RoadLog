package app.roadlog.tracks;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.URI;

record MapSource(String template, String credit) {
    static final MapSource OPEN_STREET_MAP = new MapSource(
            "https://tile.openstreetmap.org/{z}/{x}/{y}.png", "© OpenStreetMap 贡献者");

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("map_source", Context.MODE_PRIVATE);
    }

    static MapSource load(Context context) {
        SharedPreferences prefs = preferences(context);
        return new MapSource(prefs.getString("template", OPEN_STREET_MAP.template()),
                prefs.getString("credit", OPEN_STREET_MAP.credit()));
    }

    void save(Context context) {
        preferences(context).edit().putString("template", template).putString("credit", credit).apply();
    }

    String tileUrl(int zoom, int x, int y) {
        return template.replace("{z}", Integer.toString(zoom))
                .replace("{x}", Integer.toString(x))
                .replace("{y}", Integer.toString(y));
    }

    static MapSource validate(String template, String credit) {
        String address = template.trim();
        String attribution = credit.trim();
        if (address.length() > 2_048 || !address.contains("{z}") || !address.contains("{x}")
                || !address.contains("{y}")) {
            throw new IllegalArgumentException("请输入含有 {z}、{x}、{y} 的 HTTPS 瓦片地址");
        }
        if (attribution.isEmpty() || attribution.length() > 60
                || attribution.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请输入底图提供方的署名（最多 60 字）");
        }
        MapSource source = new MapSource(address, attribution);
        URI test = URI.create(source.tileUrl(15, 10, 100));
        if (!"https".equalsIgnoreCase(test.getScheme()) || test.getHost() == null
                || test.getUserInfo() != null || test.getFragment() != null) {
            throw new IllegalArgumentException("底图必须使用有效的 HTTPS 地址");
        }
        if (OPEN_STREET_MAP.template().equals(address)) return OPEN_STREET_MAP;
        return source;
    }
}
