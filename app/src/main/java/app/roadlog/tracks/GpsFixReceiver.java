package app.roadlog.tracks;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Parcelable;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

public final class GpsFixReceiver extends BroadcastReceiver {
    private static final String ACTION = "app.roadlog.tracks.GPS_FIX";

    static PendingIntent pending(Context context, String tripId, int flags) {
        Intent intent = new Intent(context, GpsFixReceiver.class).setAction(ACTION)
                .setData(Uri.fromParts("roadlog-gps", tripId, null));
        int mutability = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        return PendingIntent.getBroadcast(context, 0, intent, flags | mutability);
    }

    static void cancel(Context context, String tripId) {
        try {
            PendingIntent delivery = pending(context, tripId, PendingIntent.FLAG_NO_CREATE);
            if (delivery == null) return;
            try {
                context.getSystemService(LocationManager.class).removeUpdates(delivery);
            } finally {
                delivery.cancel();
            }
        } catch (RuntimeException ex) {
            Log.w("RoadLogLocation", "Could not unregister GPS broadcast", ex);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (!ACTION.equals(intent.getAction()) || intent.getData() == null) return;
        String tripId = intent.getData().getSchemeSpecificPart();
        RecorderService recorder = RecorderService.gpsRecorder(tripId);
        if (recorder == null) {
            if (tripId != null) cancel(context, tripId);
            return;
        }

        // Use the complete batch when present. KEY_LOCATION_CHANGED also contains its last fix.
        List<Location> locations = new ArrayList<>();
        Parcelable[] batch = intent.getParcelableArrayExtra(LocationManager.KEY_LOCATIONS);
        if (batch != null) {
            for (Parcelable item : batch) {
                if (item instanceof Location location) locations.add(location);
            }
        } else {
            Location location = intent.getParcelableExtra(LocationManager.KEY_LOCATION_CHANGED);
            if (location != null) locations.add(location);
        }
        if (!locations.isEmpty()) recorder.deliverGpsBroadcast(locations);
        if (Build.VERSION.SDK_INT >= 31 && intent.hasExtra(LocationManager.KEY_FLUSH_COMPLETE)) {
            recorder.gpsFlushComplete(intent.getIntExtra(LocationManager.KEY_FLUSH_COMPLETE, -1));
        }
    }
}
