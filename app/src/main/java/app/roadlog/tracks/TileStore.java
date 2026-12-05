package app.roadlog.tracks;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.http.HttpResponseCache;
import android.os.SystemClock;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URL;
import java.util.HashSet;
import javax.net.ssl.SSLException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class TileStore {
    record Tile(MapSource source, int zoom, int x, int y) {}
    private record Failure(String detail, long retryAt) {}

    private static final int MAX_TILE_BYTES = 2 * 1024 * 1024;
    private static final long RETRY_MS = 35_000;

    private final LruCache<Tile, Bitmap> bitmaps = new LruCache<Tile, Bitmap>(24 * 1024 * 1024) {
        @Override
        protected int sizeOf(Tile key, Bitmap bitmap) {
            return bitmap.getAllocationByteCount();
        }
    };
    private final LruCache<Tile, Failure> failures = new LruCache<>(512);
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            4, 4, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<>(72));
    private final Set<Tile> pending = new HashSet<>();
    private final CopyOnWriteArrayList<WeakReference<TrackMapView>> listeners = new CopyOnWriteArrayList<>();

    TileStore(Context context) {
        workers.allowCoreThreadTimeOut(true);
        try {
            if (HttpResponseCache.getInstalled() == null) {
                HttpResponseCache.install(new File(context.getCacheDir(), "map-http"), 64L * 1024 * 1024);
            }
        } catch (IOException ignored) {
            // Map rendering can continue if the cache is temporarily unavailable.
        }
    }

    void attach(TrackMapView view) {
        listeners.add(new WeakReference<>(view));
    }

    void detach(TrackMapView view) {
        listeners.removeIf(ref -> ref.get() == null || ref.get() == view);
    }

    Bitmap cached(Tile key) {
        return bitmaps.get(key);
    }

    String failure(Tile key) {
        Failure failure = failures.get(key);
        return failure != null && SystemClock.elapsedRealtime() < failure.retryAt() ? failure.detail() : null;
    }

    void retryFailures(MapSource source) {
        for (Tile tile : failures.snapshot().keySet()) {
            if (tile.source().equals(source)) failures.remove(tile);
        }
    }

    void load(Tile key) {
        if (bitmaps.get(key) != null || failure(key) != null) return;
        synchronized (pending) {
            if (!pending.add(key)) return;
        }
        try {
            workers.execute(() -> fetch(key));
        } catch (RejectedExecutionException ex) {
            synchronized (pending) {
                pending.remove(key);
            }
        }
    }

    private void fetch(Tile key) {
        try {
            Bitmap value;
            try {
                value = download(key, false);
            } catch (IOException original) {
                try {
                    value = download(key, true);
                } catch (IOException ignored) {
                    throw original;
                }
            }
            bitmaps.put(key, value);
            failures.remove(key);
        } catch (IOException | RuntimeException ex) {
            failures.put(key, new Failure(failureMessage(ex), SystemClock.elapsedRealtime() + RETRY_MS));
        } finally {
            synchronized (pending) {
                pending.remove(key);
            }
            for (WeakReference<TrackMapView> ref : listeners) {
                TrackMapView view = ref.get();
                if (view != null) view.postInvalidate();
            }
        }
    }

    private static Bitmap download(Tile tile, boolean offlineCacheOnly) throws IOException {
        URL url = new URL(tile.source().tileUrl(tile.zoom(), tile.x(), tile.y()));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(6_500);
        connection.setReadTimeout(8_000);
        connection.setUseCaches(true);
        connection.setRequestProperty("User-Agent", "RoadLog/1.13 (Android; app.roadlog.tracks.v11)");
        connection.setRequestProperty("Accept", "image/png,image/jpeg,image/webp");
        if (offlineCacheOnly) connection.setRequestProperty("Cache-Control", "only-if-cached, max-stale=604800");
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + status);
            if (connection.getContentLength() > MAX_TILE_BYTES) throw new IOException("地图图片过大");
            try (InputStream in = connection.getInputStream()) {
                byte[] data = readTile(in);
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, options);
                if (options.outWidth < 128 || options.outWidth > 1_024
                        || options.outHeight < 128 || options.outHeight > 1_024) throw new IOException("返回的地图图片无效");
                options.inJustDecodeBounds = false;
                Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                if (bitmap == null) throw new IOException("返回的地图图片无效");
                return bitmap;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String failureMessage(Exception ex) {
        if (ex instanceof UnknownHostException) return "域名解析失败";
        if (ex instanceof SSLException) return "HTTPS 校验失败";
        if (ex instanceof SocketTimeoutException) return "连接或下载超时";
        if (ex instanceof ConnectException) return "连接失败";
        String message = ex.getMessage();
        if (message != null && message.matches("HTTP [0-9]{3}")) return message;
        if ("地图图片过大".equals(message) || "返回的地图图片无效".equals(message)) return message;
        return "下载失败";
    }

    private static byte[] readTile(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32_768);
        byte[] buffer = new byte[8_192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (out.size() + read > MAX_TILE_BYTES) throw new IOException("地图图片过大");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}
