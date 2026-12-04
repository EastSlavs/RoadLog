package app.roadlog.tracks;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class BackupCodec {
    private static final String FORMAT = "roadlog-trip-backup";
    private static final int ORIGINAL_VERSION = 1;
    private static final int NAMED_TRIP_VERSION = 2;
    private static final long MAX_TRIP_MS = 10L * 366 * 86_400_000;
    private static final long MAX_TIMESTAMP = 32_503_680_000_000L;
    private static final long MAX_COMPRESSED = 512L * 1024 * 1024;
    private static final long MAX_EXPANDED = 6L * 1024 * 1024 * 1024;
    private static final int MAX_POINTS = 30_000_000;
    private static final Pattern FILE_NAME =
            Pattern.compile("RoadLog-[0-9]{8}-[0-9]{6}-[0-9a-f]{8}\\.json\\.gz");

    record ImportResult(int added, int existing, int modes) {}

    private final RideStore store;

    BackupCodec(RideStore store) {
        this.store = store;
    }

    static String newName() {
        return "RoadLog-" + Formatting.date(System.currentTimeMillis(), "yyyyMMdd-HHmmss")
                + "-" + UUID.randomUUID().toString().substring(0, 8) + ".json.gz";
    }

    static boolean isBackupName(String name) {
        return FILE_NAME.matcher(name).matches();
    }

    int writeTo(File output) throws IOException {
        List<Trip> trips = store.history();
        int version = trips.stream().anyMatch(trip -> !trip.customName().isEmpty())
                ? NAMED_TRIP_VERSION : ORIGINAL_VERSION;
        try (JsonWriter writer = new JsonWriter(new OutputStreamWriter(new GZIPOutputStream(
                new BufferedOutputStream(new FileOutputStream(output), 65_536), 65_536), StandardCharsets.UTF_8))) {
            writer.beginObject();
            writer.name("format").value(FORMAT);
            writer.name("version").value(version);
            writer.name("createdAt").value(System.currentTimeMillis());
            writer.name("modes").beginArray();
            for (String mode : store.modes()) writer.value(mode);
            writer.endArray();
            writer.name("trips").beginArray();
            for (Trip trip : trips) writeTrip(writer, trip, version);
            writer.endArray();
            writer.endObject();
        }
        return trips.size();
    }

    private void writeTrip(JsonWriter writer, Trip trip, int version) throws IOException {
        writer.beginObject();
        writer.name("id").value(trip.id());
        writer.name("mode").value(trip.mode());
        if (version == NAMED_TRIP_VERSION) writer.name("name").value(trip.customName());
        writer.name("startedAt").value(trip.startedAt());
        writer.name("endedAt").value(trip.endedAt());
        writer.name("elapsedMs").value(trip.elapsedMs());
        writer.name("pointCount").value(trip.pointCount());
        writer.name("interrupted").value(trip.state() == Trip.INTERRUPTED);
        writer.name("points").beginArray();
        try (Cursor cursor = store.openPoints(trip.id(), 0)) {
            while (cursor.moveToNext()) {
                TrackPoint point = RideStore.readPoint(cursor);
                writer.beginArray();
                writer.value(point.offsetMs()).value(point.latitude()).value(point.longitude());
                writer.value(point.speedMps()).value(point.accuracyM()).value(point.speedAccuracyMps());
                writer.value(point.distanceM()).value(point.gapBefore());
                writer.endArray();
            }
        }
        writer.endArray();
        writer.endObject();
    }

    ImportResult restore(InputStream input) throws IOException {
        SQLiteDatabase db = store.getWritableDatabase();
        try (JsonReader reader = new JsonReader(new InputStreamReader(
                new LimitedInput(new GZIPInputStream(new LimitedInput(
                        new BufferedInputStream(input, 65_536), MAX_COMPRESSED), 65_536), MAX_EXPANDED),
                StandardCharsets.UTF_8))) {
            reader.beginObject();
            expect(reader, "format");
            require(FORMAT.equals(reader.nextString()), "文件不是行程轨迹备份");
            expect(reader, "version");
            int version = reader.nextInt();
            require(version == ORIGINAL_VERSION || version == NAMED_TRIP_VERSION, "此备份版本暂不支持");
            expect(reader, "createdAt");
            reader.nextLong();
            db.beginTransactionNonExclusive();
            try {
                int modes = readModes(reader, db);
                expect(reader, "trips");
                int added = 0;
                int existing = 0;
                reader.beginArray();
                while (reader.hasNext()) {
                    if (readTrip(reader, db, version)) added++;
                    else existing++;
                }
                reader.endArray();
                reader.endObject();
                require(reader.peek() == JsonToken.END_DOCUMENT, "备份文件末尾有多余数据");
                db.setTransactionSuccessful();
                return new ImportResult(added, existing, modes);
            } finally {
                db.endTransaction();
            }
        } catch (IllegalStateException | IllegalArgumentException ex) {
            throw new IOException("备份格式错误或文件已损坏", ex);
        }
    }

    private static int readModes(JsonReader reader, SQLiteDatabase db) throws IOException {
        expect(reader, "modes");
        reader.beginArray();
        int count = 0;
        while (reader.hasNext()) {
            String mode = reader.nextString();
            require(RideStore.isModeName(mode), "备份中的出行方式无效");
            if (RideStore.insertMode(db, mode)) count++;
        }
        reader.endArray();
        return count;
    }

    private static boolean readTrip(JsonReader reader, SQLiteDatabase db, int version) throws IOException {
        reader.beginObject();
        expect(reader, "id");
        String id = reader.nextString();
        require(UUID.fromString(id).toString().equals(id), "备份中的行程编号无效");
        expect(reader, "mode");
        String mode = reader.nextString();
        require(RideStore.isModeName(mode), "备份中的出行方式无效");
        String customName = "";
        if (version == NAMED_TRIP_VERSION) {
            expect(reader, "name");
            customName = reader.nextString();
            require(Trip.isCustomName(customName), "备份中的行程名称无效");
        }
        expect(reader, "startedAt");
        long startedAt = reader.nextLong();
        expect(reader, "endedAt");
        long endedAt = reader.nextLong();
        expect(reader, "elapsedMs");
        long elapsed = reader.nextLong();
        require(startedAt >= 0 && startedAt <= MAX_TIMESTAMP && elapsed >= 0
                && elapsed <= MAX_TRIP_MS && endedAt == startedAt + elapsed, "备份中的行程时间无效");
        expect(reader, "pointCount");
        int expected = reader.nextInt();
        require(expected >= 0 && expected <= MAX_POINTS, "备份中的轨迹点数量无效");
        expect(reader, "interrupted");
        int state = reader.nextBoolean() ? Trip.INTERRUPTED : Trip.COMPLETE;
        boolean duplicate = RideStore.containsTrip(db, id);
        if (!duplicate) {
            // The modes array defines the picker; a trip can reference a removed mode.
            RideStore.insertTrip(db, new Trip(id, mode, startedAt, endedAt, elapsed, 0, 0, state, customName));
        }

        expect(reader, "points");
        reader.beginArray();
        long previous = -1;
        double distance = 0;
        int count = 0;
        while (reader.hasNext()) {
            require(count < expected, "备份的轨迹点数量不一致");
            TrackPoint p = readPoint(reader);
            require(p.offsetMs() > previous && p.offsetMs() <= elapsed, "备份中的采样时间无效");
            require((count > 0 || !p.gapBefore()) && (count > 0 && !p.gapBefore() || p.distanceM() == 0),
                    "备份中的轨迹分段无效");
            if (!duplicate) RideStore.insertPoint(db, id, count, p);
            distance += p.distanceM();
            previous = p.offsetMs();
            count++;
        }
        reader.endArray();
        reader.endObject();
        require(count == expected, "备份的轨迹点数量不一致");
        if (!duplicate) RideStore.updateSummary(db,
                new Trip(id, mode, startedAt, endedAt, elapsed, distance, count, state, customName));
        return !duplicate;
    }

    private static TrackPoint readPoint(JsonReader reader) throws IOException {
        reader.beginArray();
        long offset = reader.nextLong();
        double lat = reader.nextDouble();
        double lon = reader.nextDouble();
        double speed = reader.nextDouble();
        double accuracy = reader.nextDouble();
        double speedAccuracy = reader.nextDouble();
        double step = reader.nextDouble();
        boolean gap = reader.nextBoolean();
        reader.endArray();
        require(Geo.validCoordinates(lat, lon)
                && unknownOrInRange(speed, 160) && unknownOrInRange(accuracy, 1_000)
                && unknownOrInRange(speedAccuracy, 160) && step >= 0 && step <= 10_000,
                "备份中的轨迹点无效");
        return new TrackPoint(offset, lat, lon, speed, accuracy, speedAccuracy, step, gap);
    }

    private static boolean unknownOrInRange(double value, double max) {
        return value == TrackPoint.UNKNOWN || (value >= 0 && value <= max);
    }

    private static void expect(JsonReader reader, String field) throws IOException {
        require(field.equals(reader.nextName()), "备份文件缺少所需字段");
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) throw new IOException(message);
    }

    static void checkFileSize(long size) throws IOException {
        if (size <= 0) throw new IOException("备份文件为空");
        if (size > MAX_COMPRESSED) throw new IOException("备份文件超过 512 MB");
    }

    static void copy(InputStream input, OutputStream output) throws IOException {
        copyWithLimit(input, output, MAX_COMPRESSED);
    }

    private static void copyWithLimit(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[65_536];
        int read;
        long size = 0;
        while ((read = input.read(buffer)) != -1) {
            size += read;
            if (size > limit) throw new IOException("备份文件超过 512 MB");
            output.write(buffer, 0, read);
        }
    }

    private static final class LimitedInput extends FilterInputStream {
        private long remaining;

        LimitedInput(InputStream input, long limit) {
            super(input);
            remaining = limit;
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            if (value != -1) consume(1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = in.read(buffer, offset, length);
            if (count > 0) consume(count);
            return count;
        }

        private void consume(int count) throws IOException {
            remaining -= count;
            if (remaining < 0) throw new IOException("备份文件超出大小限制");
        }
    }
}
