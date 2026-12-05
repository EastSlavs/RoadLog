package app.roadlog.tracks;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.ArrayList;
import java.util.List;

final class DelayedGpsStore {
    private DelayedGpsStore() {}

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE delayed_gps (trip_id TEXT NOT NULL REFERENCES trips(id) ON DELETE CASCADE,"
                + " offset_ms INTEGER NOT NULL, latitude REAL NOT NULL, longitude REAL NOT NULL,"
                + " accuracy_m REAL NOT NULL, speed_mps REAL NOT NULL, speed_accuracy_mps REAL NOT NULL,"
                + " PRIMARY KEY(trip_id, offset_ms)) WITHOUT ROWID");
    }

    static void stage(SQLiteDatabase db, String tripId, GpsFilter.Fix fix) {
        db.execSQL("INSERT OR IGNORE INTO delayed_gps"
                + " (trip_id, offset_ms, latitude, longitude, accuracy_m, speed_mps, speed_accuracy_mps)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)", new Object[]{tripId, fix.offsetMs(), fix.latitude(),
                fix.longitude(), fix.accuracyM(), fix.speedMps(), fix.speedAccuracyMps()});
    }

    // The caller commits the new sequence, summary and removal of staged rows in one transaction.
    static Trip merge(SQLiteDatabase db, Trip trip) {
        String[] id = {trip.id()};
        List<DelayedGps.Patch> patches = new ArrayList<>();
        try (Cursor delayed = db.rawQuery("SELECT offset_ms, latitude, longitude, accuracy_m, speed_mps,"
                + " speed_accuracy_mps FROM delayed_gps WHERE trip_id=? ORDER BY offset_ms", id)) {
            if (!delayed.moveToFirst()) return trip;
            int limit = LocationCapture.trackAccuracyLimit(trip.mode());
            try (Cursor rows = db.rawQuery("SELECT offset_ms, latitude, longitude, speed_mps, accuracy_m,"
                    + " speed_accuracy_mps, distance_m, gap_before, gps_origin, seq"
                    + " FROM points WHERE trip_id=? ORDER BY seq", id)) {
                TrackPoint left = null;
                boolean leftGps = false;
                while (!delayed.isAfterLast() && rows.moveToNext()) {
                    TrackPoint right = RideStore.readPoint(rows);
                    boolean rightGps = rows.getInt(8) != 0;
                    if (delayed.getLong(0) < right.offsetMs()) {
                        List<GpsFilter.Fix> candidates = new ArrayList<>();
                        do {
                            candidates.add(new GpsFilter.Fix(delayed.getLong(0), delayed.getDouble(1),
                                    delayed.getDouble(2), delayed.getDouble(3), delayed.getDouble(4),
                                    delayed.getDouble(5)));
                        } while (delayed.moveToNext() && delayed.getLong(0) < right.offsetMs());
                        DelayedGps.Patch patch = DelayedGps.patch(rows.getInt(9), left, leftGps,
                                right, rightGps, candidates, limit);
                        if (patch != null) patches.add(patch);
                    }
                    left = right;
                    leftGps = rightGps;
                }
            }
        }

        int points = trip.pointCount();
        double distance = trip.distanceM();
        for (int index = patches.size() - 1; index >= 0; index--) {
            DelayedGps.Patch patch = patches.get(index);
            int sequence = patch.sequence();
            int added = patch.inserted().size();
            // Move the suffix through unused negative keys to avoid primary-key collisions.
            db.execSQL("UPDATE points SET seq=-1-seq WHERE trip_id=? AND seq>=?",
                    new Object[]{trip.id(), sequence});
            db.execSQL("UPDATE points SET seq=-1-seq+? WHERE trip_id=? AND seq<0",
                    new Object[]{added, trip.id()});
            for (TrackPoint point : patch.inserted()) {
                RideStore.insertPoint(db, trip.id(), sequence++, point, true);
            }
            db.execSQL("UPDATE points SET distance_m=?, gap_before=? WHERE trip_id=? AND seq=?",
                    new Object[]{patch.right().distanceM(), patch.right().gapBefore() ? 1 : 0, trip.id(), sequence});
            points += added;
            distance += patch.extraDistance();
        }
        db.delete("delayed_gps", "trip_id=?", id);
        return new Trip(trip.id(), trip.mode(), trip.startedAt(), trip.endedAt(), trip.elapsedMs(),
                distance, points, trip.state(), trip.customName());
    }
}
