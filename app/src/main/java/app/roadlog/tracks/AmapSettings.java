package app.roadlog.tracks;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import com.amap.api.location.AMapLocationClient;
import com.amap.api.maps.MapsInitializer;

import java.util.Arrays;

record AmapSettings(String key, boolean useMap, boolean useLocation) {
    private static final String PREFS = "amap";

    static AmapSettings load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return new AmapSettings(prefs.getString("key", ""), prefs.getBoolean("map", false),
                prefs.getBoolean("location", false));
    }

    void save(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("key", key).putBoolean("map", useMap).putBoolean("location", useLocation).apply();
    }

    static boolean available() {
        return Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")
                || Arrays.asList(Build.SUPPORTED_ABIS).contains("armeabi-v7a");
    }

    boolean mapEnabled() {
        return useMap && !key.isEmpty() && available();
    }

    boolean locationEnabled() {
        return useLocation && !key.isEmpty() && available();
    }

    void initializeMap(Context context) {
        MapsInitializer.updatePrivacyShow(context, true, true);
        MapsInitializer.updatePrivacyAgree(context, true);
        MapsInitializer.setApiKey(key);
        MapsInitializer.setProtocol(MapsInitializer.HTTPS);
    }

    void initializeLocation(Context context) {
        AMapLocationClient.updatePrivacyShow(context, true, true);
        AMapLocationClient.updatePrivacyAgree(context, true);
        AMapLocationClient.setApiKey(key);
    }
}
