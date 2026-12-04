package app.roadlog.tracks;

import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;

import com.amap.api.location.AMapLocation;
import com.amap.api.location.AMapLocationClient;
import com.amap.api.location.AMapLocationClientOption;

final class AmapFixes implements AutoCloseable {
    interface Listener {
        void onReading(LocationCapture.Reading reading);
        void onError(String detail);
    }

    private final AMapLocationClient client;

    AmapFixes(Context context, AmapSettings settings, long startedElapsedNanos,
              Listener listener) throws Exception {
        settings.initializeLocation(context);
        AMapLocationClientOption.setLocationProtocol(AMapLocationClientOption.AMapLocationProtocol.HTTPS);
        client = new AMapLocationClient(Looper.myLooper(), context);
        try {
            client.setLocationOption(new AMapLocationClientOption()
                    .setLocationMode(AMapLocationClientOption.AMapLocationMode.Hight_Accuracy)
                    .setInterval(1_000)
                    .setNeedAddress(false)
                    .setLocationCacheEnable(false)
                    .setOffset(false));
            client.setLocationListener(location -> onLocation(location, startedElapsedNanos, listener));
            client.startLocation();
        } catch (RuntimeException | LinkageError ex) {
            close();
            throw ex;
        }
    }

    private static void onLocation(AMapLocation location, long startedElapsedNanos, Listener listener) {
        if (location == null) return;
        int error = location.getErrorCode();
        if (error != 0) {
            listener.onError(switch (error) {
                case 4 -> "高德定位联网失败（4）";
                case 7 -> "高德 Key 鉴权失败（7）";
                default -> "高德定位错误（" + error + "）";
            });
            return;
        }
        if (!AMapLocation.COORD_TYPE_WGS84.equalsIgnoreCase(location.getCoordType())) {
            listener.onError("高德返回了其他坐标系，仍在使用系统定位");
            return;
        }

        int type = location.getLocationType();
        boolean satellite = type == AMapLocation.LOCATION_TYPE_GPS;
        long elapsedNanos = location.getElapsedRealtimeNanos();
        if (elapsedNanos <= 0) {
            long ageMs = System.currentTimeMillis() - location.getTime();
            if (ageMs > GpsFilter.GAP_MS || ageMs < -1_000) return;
            elapsedNanos = SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000;
        }
        boolean previewOnly = type != AMapLocation.LOCATION_TYPE_GPS
                && type != AMapLocation.LOCATION_TYPE_WIFI
                && type != AMapLocation.LOCATION_TYPE_AMAP;
        listener.onReading(new LocationCapture.Reading(LocationCapture.Source.AMAP,
                new GpsFilter.Fix((elapsedNanos - startedElapsedNanos) / 1_000_000,
                        location.getLatitude(), location.getLongitude(),
                        location.getAccuracy(),
                        satellite && location.hasSpeed() ? location.getSpeed() : TrackPoint.UNKNOWN,
                        satellite && location.hasSpeedAccuracy() ? location.getSpeedAccuracyMetersPerSecond()
                                : TrackPoint.UNKNOWN), previewOnly));
    }

    @Override
    public void close() {
        try {
            client.stopLocation();
        } finally {
            client.onDestroy();
        }
    }
}
