package app.roadlog.tracks;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

/** A system-owned wake-up check, only for an explicitly started trip. */
public final class RecordingWakeReceiver extends BroadcastReceiver {
    private static final String ACTION = "app.roadlog.tracks.RECORDING_CHECK";

    static PendingIntent pending(Context context, String tripId, int flags) {
        return PendingIntent.getBroadcast(context, 0,
                new Intent(context, RecordingWakeReceiver.class).setAction(ACTION)
                        .setData(Uri.fromParts("roadlog-check", tripId, null)),
                flags | PendingIntent.FLAG_IMMUTABLE);
    }

    static void cancel(Context context, String tripId) {
        try {
            PendingIntent delivery = pending(context, tripId, PendingIntent.FLAG_NO_CREATE);
            if (delivery == null) return;
            try {
                context.getSystemService(AlarmManager.class).cancel(delivery);
            } finally {
                delivery.cancel();
            }
        } catch (RuntimeException ex) {
            Log.w("RoadLogLocation", "Cannot cancel recording wake check", ex);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!ACTION.equals(intent.getAction()) || intent.getData() == null) return;
        String tripId = intent.getData().getSchemeSpecificPart();
        RecorderService recorder = RecorderService.currentRecorder(tripId);
        if (recorder != null) recorder.onWakeCheck();
        // No active recorder: this one-shot expires without restarting tracking.
    }
}
