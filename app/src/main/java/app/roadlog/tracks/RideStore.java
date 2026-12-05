package app.roadlog.tracks;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.SQLException;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class RideStore extends SQLiteOpenHelper {
    static final List<String> BUILT_IN = Collections.unmodifiableList(
            Arrays.asList("步行", "骑行", "开车", "地铁", "公交"));

    private static final String[] TRIP_COLUMNS = {
            "id", "mode", "started_at", "ended_at", "elapsed_ms", "distance_m", "point_count", "state", "custom_name"
    };
    private static final String[] POINT_COLUMNS = {
            "offset_ms", "latitude", "longitude", "speed_mps", "accuracy_m",
            "speed_accuracy_mps", "distance_m", "gap_before"
    };

    RideStore(Context context) {
        super(context, "rides.sqlite", null, 3);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE modes (name TEXT PRIMARY KEY NOT NULL)");
        db.execSQL("CREATE TABLE trips (id TEXT PRIMARY KEY NOT NULL, mode TEXT NOT NULL,"
                + " started_at INTEGER NOT NULL, ended_at INTEGER NOT NULL, elapsed_ms INTEGER NOT NULL,"
                + " distance_m REAL NOT NULL, point_count INTEGER NOT NULL, state INTEGER NOT NULL,"
                + " custom_name TEXT NOT NULL DEFAULT '', diagnosis TEXT NOT NULL DEFAULT '')");
        db.execSQL("CREATE INDEX trip_dates ON trips(started_at DESC)");
        db.execSQL("CREATE TABLE points (trip_id TEXT NOT NULL REFERENCES trips(id) ON DELETE CASCADE,"
                + " seq INTEGER NOT NULL, offset_ms INTEGER NOT NULL, latitude REAL NOT NULL,"
                + " longitude REAL NOT NULL, speed_mps REAL NOT NULL, accuracy_m REAL NOT NULL,"
                + " speed_accuracy_mps REAL NOT NULL, distance_m REAL NOT NULL, gap_before INTEGER NOT NULL,"
                + " gps_origin INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(trip_id, seq)) WITHOUT ROWID");
        DelayedGpsStore.create(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE trips ADD COLUMN custom_name TEXT NOT NULL DEFAULT ''");
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE trips ADD COLUMN diagnosis TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE points ADD COLUMN gps_origin INTEGER NOT NULL DEFAULT 0");
            DelayedGpsStore.create(db);
        }
    }

    Trip recoverAfterProcessExit() {
        SQLiteDatabase db = getWritableDatabase();
        List<Trip> active = new ArrayList<>();
        try (Cursor cursor = db.query("trips", TRIP_COLUMNS, "state = ?",
                new String[] {Integer.toString(Trip.RECORDING)}, null, null, "started_at DESC, id")) {
            while (cursor.moveToNext()) active.add(readTrip(cursor));
        }
        Trip latest = null;
        for (Trip trip : active) {
            Trip saved = finishRecording(trip, trip.elapsedMs(), Trip.INTERRUPTED, diagnosis(trip.id()));
            if (latest == null) latest = saved;
        }
        return latest;
    }

    List<String> modes() {
        List<String> result = new ArrayList<>(BUILT_IN);
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT name FROM modes ORDER BY rowid", null)) {
            while (cursor.moveToNext()) result.add(cursor.getString(0));
        }
        return result;
    }

    boolean addMode(String name) {
        if (!isModeName(name)) throw new IllegalArgumentException("出行方式可输入 1–12 个字");
        return insertMode(getWritableDatabase(), name);
    }

    void removeMode(String name) {
        if (BUILT_IN.contains(name)) return;
        getWritableDatabase().delete("modes", "name = ?", new String[] {name});
    }

    static boolean isModeName(String name) {
        return name != null && !name.isEmpty() && name.equals(name.trim())
                && name.codePointCount(0, name.length()) <= 12
                && name.codePoints().noneMatch(Character::isISOControl);
    }

    static boolean insertMode(SQLiteDatabase db, String name) {
        if (BUILT_IN.contains(name)) return false;
        ContentValues values = new ContentValues();
        values.put("name", name);
        return db.insertWithOnConflict("modes", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1;
    }

    Trip start(String id, String mode, long startedAt) {
        Trip trip = new Trip(id, mode, startedAt, 0, 0, 0, 0, Trip.RECORDING);
        insertTrip(getWritableDatabase(), trip);
        return trip;
    }

    Trip addPoint(Trip trip, TrackPoint point, boolean gps) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            insertPoint(db, trip.id(), trip.pointCount(), point, gps);
            Trip updated = trip.withPoint(point);
            updateSummary(db, updated);
            db.setTransactionSuccessful();
            return updated;
        } finally {
            db.endTransaction();
        }
    }

    Trip checkpoint(Trip trip, long elapsedMs, int state) {
        long elapsed = Math.max(elapsedMs, trip.elapsedMs());
        long endedAt = state == Trip.RECORDING ? 0 : trip.startedAt() + elapsed;
        Trip updated = new Trip(trip.id(), trip.mode(), trip.startedAt(), endedAt, elapsed,
                trip.distanceM(), trip.pointCount(), state, trip.customName());
        if (updateSummary(getWritableDatabase(), updated) != 1) {
            throw new IllegalStateException("Trip no longer exists");
        }
        return updated;
    }

    Trip finishRecording(Trip trip, long elapsedMs, int state, String diagnosis) {
        SQLiteDatabase db = getWritableDatabase();
        Trip saved;
        db.beginTransactionNonExclusive();
        try {
            Trip merged = DelayedGpsStore.merge(db, trip);
            saved = checkpoint(merged, elapsedMs, state);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        int added = saved.pointCount() - trip.pointCount();
        if (!diagnosis.isEmpty() || added > 0) {
            String suffix = added > 0 ? "\n按实测时间补收入轨 " + added + " 个 GPS 点" : "";
            saveDiagnosis(trip.id(), diagnosis + suffix);
        }
        return saved;
    }

    void saveDiagnosis(String tripId, String text) {
        ContentValues values = new ContentValues();
        values.put("diagnosis", text);
        try {
            getWritableDatabase().update("trips", values, "id=?", new String[]{tripId});
        } catch (SQLException ex) {
            // Optional diagnostics must not interrupt position capture or undo a saved route.
            Log.w("RoadLogLocation", "Could not persist recording diagnostics", ex);
        }
    }

    String diagnosis(String tripId) {
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT diagnosis FROM trips WHERE id=?",
                new String[]{tripId})) {
            return cursor.moveToFirst() ? cursor.getString(0) : "";
        }
    }

    boolean renameTrip(String id, String customName) {
        if (!Trip.isCustomName(customName)) throw new IllegalArgumentException("Invalid trip name");
        ContentValues values = new ContentValues();
        values.put("custom_name", customName);
        return getWritableDatabase().update("trips", values, "id = ? AND state <> 0", new String[] {id}) == 1;
    }

    boolean deleteTrip(String id) {
        return getWritableDatabase().delete("trips", "id = ? AND state <> 0", new String[] {id}) == 1;
    }

    List<Trip> history() {
        List<Trip> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query("trips", TRIP_COLUMNS, "state <> 0",
                null, null, null, "started_at DESC, id")) {
            while (cursor.moveToNext()) result.add(readTrip(cursor));
        }
        return result;
    }

    Trip latest() {
        try (Cursor cursor = getReadableDatabase().query("trips", TRIP_COLUMNS, "state <> 0",
                null, null, null, "started_at DESC, id", "1")) {
            return cursor.moveToFirst() ? readTrip(cursor) : null;
        }
    }

    Trip trip(String id) {
        try (Cursor cursor = getReadableDatabase().query("trips", TRIP_COLUMNS, "id = ?",
                new String[] {id}, null, null, null)) {
            return cursor.moveToFirst() ? readTrip(cursor) : null;
        }
    }

    List<TrackPoint> points(String id, int from) {
        List<TrackPoint> result = new ArrayList<>();
        try (Cursor cursor = openPoints(id, from)) {
            while (cursor.moveToNext()) result.add(readPoint(cursor));
        }
        return result;
    }

    Cursor openPoints(String id, int from) {
        return getReadableDatabase().query("points", POINT_COLUMNS, "trip_id = ? AND seq >= ?",
                new String[] {id, Integer.toString(from)}, null, null, "seq");
    }

    static boolean containsTrip(SQLiteDatabase db, String id) {
        try (Cursor cursor = db.rawQuery("SELECT 1 FROM trips WHERE id = ?", new String[] {id})) {
            return cursor.moveToFirst();
        }
    }

    static void insertTrip(SQLiteDatabase db, Trip trip) {
        ContentValues values = summary(trip);
        values.put("id", trip.id());
        values.put("mode", trip.mode());
        values.put("started_at", trip.startedAt());
        values.put("custom_name", trip.customName());
        db.insertOrThrow("trips", null, values);
    }

    static int updateSummary(SQLiteDatabase db, Trip trip) {
        return db.update("trips", summary(trip), "id = ?", new String[] {trip.id()});
    }

    static void insertPoint(SQLiteDatabase db, String id, int sequence, TrackPoint point) {
        insertPoint(db, id, sequence, point, false);
    }

    static void insertPoint(SQLiteDatabase db, String id, int sequence, TrackPoint point, boolean gps) {
        ContentValues values = new ContentValues();
        values.put("trip_id", id);
        values.put("seq", sequence);
        values.put("offset_ms", point.offsetMs());
        values.put("latitude", point.latitude());
        values.put("longitude", point.longitude());
        values.put("speed_mps", point.speedMps());
        values.put("accuracy_m", point.accuracyM());
        values.put("speed_accuracy_mps", point.speedAccuracyMps());
        values.put("distance_m", point.distanceM());
        values.put("gap_before", point.gapBefore() ? 1 : 0);
        values.put("gps_origin", gps ? 1 : 0);
        db.insertOrThrow("points", null, values);
    }

    static TrackPoint readPoint(Cursor cursor) {
        return new TrackPoint(cursor.getLong(0), cursor.getDouble(1), cursor.getDouble(2), cursor.getDouble(3),
                cursor.getDouble(4), cursor.getDouble(5), cursor.getDouble(6), cursor.getInt(7) != 0);
    }

    private static Trip readTrip(Cursor cursor) {
        return new Trip(cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getLong(3),
                cursor.getLong(4), cursor.getDouble(5), cursor.getInt(6), cursor.getInt(7), cursor.getString(8));
    }

    private static ContentValues summary(Trip trip) {
        ContentValues values = new ContentValues();
        values.put("ended_at", trip.endedAt());
        values.put("elapsed_ms", trip.elapsedMs());
        values.put("distance_m", trip.distanceM());
        values.put("point_count", trip.pointCount());
        values.put("state", trip.state());
        return values;
    }
}
