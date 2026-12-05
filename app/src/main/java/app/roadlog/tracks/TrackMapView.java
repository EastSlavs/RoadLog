package app.roadlog.tracks;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

final class TrackMapView extends View implements TripMap {

    private static final double MIN_ZOOM = 1;
    private static final double MAX_ZOOM = 19;
    private static final int BASE = 0xFFEAE9E2;
    private static final int GRID = 0xFFDADBD4;

    private final TileStore tiles;
    private final List<TrackPoint> points = new ArrayList<>();
    private final List<RouteHit.Position> projected = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path routePath = new Path();
    private final Path gapPath = new Path();
    private final RectF bounds = new RectF();
    private final float density;
    private final float tileSize;
    private final DashPathEffect dashes;
    private final GestureDetector gesture;
    private final ScaleGestureDetector scaler;
    private final boolean live;
    private final MapSource source;
    private Listener inspection;
    private RouteHit.Match selected;
    private LocationCapture.Reading preview;
    private boolean interacting;
    private boolean fitWhenReady;
    private boolean follow;
    private boolean slowMapRetryScheduled;
    private double centerX = 0.5;
    private double centerY = 0.5;
    private double zoom = 16;
    private double minX;
    private double minY;
    private double maxX;
    private double maxY;

    TrackMapView(Context context, TileStore tiles, boolean live) {
        super(context);
        this.tiles = tiles;
        this.live = live;
        this.follow = live;
        this.source = MapSource.load(context);
        if (live) zoom = MIN_ZOOM;
        density = getResources().getDisplayMetrics().density;
        tileSize = dp(256);
        dashes = new DashPathEffect(new float[]{dp(8), dp(6)}, 0);
        setContentDescription(live ? "当前行程地图" : "行程地图，点路线查看速度");
        setFocusable(true);
        setClickable(true);
        gesture = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent event) {
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent down, MotionEvent event, float dx, float dy) {
                if (!scaler.isInProgress() && (live || !points.isEmpty())) {
                    follow = false;
                    centerX += dx / worldSize();
                    centerY = clip(centerY + dy / worldSize(), 0, 1);
                    invalidate();
                }
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent event) {
                performClick();
                onMapTap(event.getX(), event.getY());
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent event) {
                zoomAt(zoom + 1, event.getX(), event.getY());
                return true;
            }
        });
        scaler = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                zoomAt(zoom + Math.log(detector.getScaleFactor()) / Math.log(2),
                        detector.getFocusX(), detector.getFocusY());
                return true;
            }
        });
        scaler.setQuickScaleEnabled(false);
    }

    @Override
    public View view() {
        return this;
    }

    @Override
    public void setInspectionListener(Listener listener) {
        inspection = listener;
    }

    @Override
    public void showPosition(LocationCapture.Reading reading) {
        if (!live || java.util.Objects.equals(preview, reading)) return;
        boolean firstPosition = preview == null;
        preview = reading;
        if (reading != null && follow) moveToPreview(firstPosition && points.isEmpty());
        invalidate();
    }

    @Override
    public void append(List<TrackPoint> additional) {
        boolean firstTrack = points.isEmpty();
        for (TrackPoint point : additional) {
            double x = Geo.worldX(point.longitude());
            double y = Geo.worldY(point.latitude());
            if (projected.isEmpty()) {
                minX = maxX = x;
                minY = maxY = y;
            } else {
                x = Geo.closestWorldX(x, projected.get(projected.size() - 1).x());
                minX = Math.min(minX, x);
                minY = Math.min(minY, y);
                maxX = Math.max(maxX, x);
                maxY = Math.max(maxY, y);
            }
            projected.add(new RouteHit.Position(x, y));
            points.add(point);
        }
        if (follow && !projected.isEmpty()) {
            if (firstTrack) zoom = 16;
            moveToLast();
        }
        invalidate();
    }

    @Override
    public void fit() {
        if (points.isEmpty()) return;
        if (getWidth() == 0 || getHeight() == 0) {
            fitWhenReady = true;
            return;
        }
        follow = false;
        centerX = (minX + maxX) / 2;
        centerY = (minY + maxY) / 2;
        double spanX = Math.max(1e-10, maxX - minX);
        double spanY = Math.max(1e-10, maxY - minY);
        float maxWidth = Math.max(dp(44), getWidth() - dp(82));
        float maxHeight = Math.max(dp(44), getHeight() - dp(84));
        double fitScale = Math.min(maxWidth / spanX, maxHeight / spanY) / tileSize;
        zoom = clip(Math.log(fitScale) / Math.log(2), MIN_ZOOM, 17.6);
        invalidate();
    }

    @Override
    public void fitOrFollow() {
        if (!live) {
            fit();
            return;
        }
        follow = true;
        if (preview != null) moveToPreview(projected.isEmpty());
        else if (!projected.isEmpty()) moveToLast();
        else {
            centerX = 0.5;
            centerY = 0.5;
            zoom = MIN_ZOOM;
        }
        invalidate();
    }

    private void moveToPreview(boolean adjustZoom) {
        centerX = Geo.closestWorldX(Geo.worldX(preview.fix().longitude()), centerX);
        centerY = Geo.worldY(preview.fix().latitude());
        if (adjustZoom) {
            zoom = preview.hasAccuracy() && preview.fix().accuracyM() <= 200 ? 16 : 12;
        }
    }

    @Override
    public void zoomBy(double delta) {
        zoomAt(zoom + delta, getWidth() / 2f, getHeight() / 2f);
    }

    private void zoomAt(double newZoom, float focusX, float focusY) {
        if (!live && points.isEmpty()) return;
        follow = false;
        double oldSize = worldSize();
        zoom = clip(newZoom, MIN_ZOOM, MAX_ZOOM);
        double scaleDifference = 1 / oldSize - 1 / worldSize();
        centerX += (focusX - getWidth() / 2.0) * scaleDifference;
        centerY = clip(centerY + (focusY - getHeight() / 2.0) * scaleDifference, 0, 1);
        invalidate();
    }

    private void moveToLast() {
        RouteHit.Position last = projected.get(projected.size() - 1);
        centerX = last.x();
        centerY = last.y();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (fitWhenReady) {
            fitWhenReady = false;
            fit();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            interacting = true;
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        scaler.onTouchEvent(event);
        gesture.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            interacting = false;
            getParent().requestDisallowInterceptTouchEvent(false);
            invalidate();
        }
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    private void onMapTap(float sx, float sy) {
        if (inspection == null || points.isEmpty()) return;
        double size = worldSize();
        double shift = routeShift();
        double x = centerX + (sx - getWidth() / 2.0) / size - shift;
        double y = centerY + (sy - getHeight() / 2.0) / size;
        RouteHit.Selection hit = RouteHit.select(points, projected::get, selected, x, y,
                dp(25) / size, dp(4) / size);
        if (hit == null) return;
        selected = hit.match();
        inspection.inspect(Geo.inspect(points, selected.from(), selected.to(), selected.fraction()), hit.multipleVisits());
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        tiles.attach(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        tiles.detach(this);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(BASE);
        if (!live && points.isEmpty()) {
            drawHint(canvas, "这次行程没有可用轨迹", getHeight() / 2f);
            return;
        }
        boolean sawTile = drawTiles(canvas);
        if (!points.isEmpty()) drawRoute(canvas);
        if (preview != null) drawPreview(canvas);
        if (!sawTile) drawHint(canvas, "正在加载底图", dp(27));
    }

    private boolean drawTiles(Canvas canvas) {
        int level = (int) Math.floor(zoom);
        int count = 1 << level;
        double size = worldSize();
        double tilePx = size / count;
        double left = centerX * size - getWidth() / 2.0;
        double top = centerY * size - getHeight() / 2.0;
        int firstX = (int) Math.floor(left / tilePx);
        int lastX = (int) Math.floor((left + getWidth()) / tilePx);
        int firstY = Math.max(0, (int) Math.floor(top / tilePx));
        int lastY = Math.min(count - 1, (int) Math.floor((top + getHeight()) / tilePx));
        boolean available = false;
        String failure = null;
        for (int y = firstY; y <= lastY; y++) {
            for (int x = firstX; x <= lastX; x++) {
                TileStore.Tile key = new TileStore.Tile(source, level, Math.floorMod(x, count), y);
                Bitmap value = tiles.cached(key);
                float l = (float) Math.floor(x * tilePx - left);
                float t = (float) Math.floor(y * tilePx - top);
                float r = (float) Math.ceil((x + 1) * tilePx - left);
                float b = (float) Math.ceil((y + 1) * tilePx - top);
                bounds.set(l, t, r, b);
                paint.setStyle(Paint.Style.FILL);
                if (value != null) {
                    paint.setColor(Color.WHITE);
                    canvas.drawBitmap(value, null, bounds, paint);
                    available = true;
                } else {
                    paint.setColor(GRID);
                    canvas.drawRect(l, t, r, t + dp(0.5f), paint);
                    canvas.drawRect(l, t, l + dp(0.5f), b, paint);
                    if (!interacting) tiles.load(key);
                    if (failure == null) failure = tiles.failure(key);
                }
            }
        }
        if (!available && failure != null) {
            drawHint(canvas, "底图：" + failure, dp(29));
            if (!slowMapRetryScheduled) {
                slowMapRetryScheduled = true;
                postDelayed(() -> {
                    slowMapRetryScheduled = false;
                    if (isAttachedToWindow()) invalidate();
                }, 36_000);
            }
            return true;
        }
        return available;
    }

    private void drawPreview(Canvas canvas) {
        double size = worldSize();
        double x = Geo.closestWorldX(Geo.worldX(preview.fix().longitude()), centerX);
        double y = Geo.worldY(preview.fix().latitude());
        float sx = screenX(x, 0, size);
        float sy = screenY(y, size);
        if (preview.hasAccuracy()) {
            double latitude = Math.max(-85, Math.min(85, preview.fix().latitude()));
            double metersPerWorld = 2 * Math.PI * Geo.EARTH_RADIUS_M * Math.cos(Math.toRadians(latitude));
            float radius = (float) (preview.fix().accuracyM() * size / metersPerWorld);
            if (radius > dp(8)) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Ui.PREVIEW_FILL);
                canvas.drawCircle(sx, sy, radius, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(1));
                paint.setColor(Ui.PREVIEW_STROKE);
                canvas.drawCircle(sx, sy, radius, paint);
            }
        }
        marker(canvas, sx, sy, dp(6), Ui.PREVIEW_POSITION);
    }

    private void drawRoute(Canvas canvas) {
        double shift = routeShift();
        double scale = worldSize();
        routePath.reset();
        gapPath.reset();
        RouteHit.Position first = projected.get(0);
        float lastX = screenX(first.x(), shift, scale);
        float lastY = screenY(first.y(), scale);
        routePath.moveTo(lastX, lastY);
        for (int i = 1; i < projected.size(); i++) {
            RouteHit.Position current = projected.get(i);
            float x = screenX(current.x(), shift, scale);
            float y = screenY(current.y(), scale);
            if (points.get(i).gapBefore()) {
                gapPath.moveTo(lastX, lastY);
                gapPath.lineTo(x, y);
                routePath.moveTo(x, y);
            } else {
                routePath.lineTo(x, y);
            }
            lastX = x;
            lastY = y;
        }
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(dp(7.5f));
        paint.setColor(Ui.ROUTE_OUTLINE);
        canvas.drawPath(routePath, paint);
        paint.setStrokeWidth(dp(4.5f));
        paint.setColor(Ui.ROUTE_COLOR);
        canvas.drawPath(routePath, paint);
        paint.setStrokeWidth(dp(3));
        paint.setColor(Ui.ROUTE_GAP);
        paint.setPathEffect(dashes);
        canvas.drawPath(gapPath, paint);
        paint.setPathEffect(null);
        marker(canvas, screenX(first.x(), shift, scale), screenY(first.y(), scale), dp(5.5f), Ui.ROUTE_START);
        if (projected.size() > 1) marker(canvas, lastX, lastY, dp(6), live ? Ui.ROUTE_COLOR : Ui.ROUTE_END);
        if (selected != null) {
            RouteHit.Position a = projected.get(selected.from());
            RouteHit.Position b = projected.get(selected.to());
            marker(canvas, screenX(interpolate(a.x(), b.x(), selected.fraction()), shift, scale),
                    screenY(interpolate(a.y(), b.y(), selected.fraction()), scale), dp(8), Ui.MAP_INK);
        }
    }

    private void marker(Canvas canvas, float x, float y, float radius, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(x, y, radius + dp(2), paint);
        if (color == Ui.ROUTE_COLOR) {
            paint.setColor(Ui.ROUTE_OUTLINE);
            canvas.drawCircle(x, y, radius + dp(1), paint);
        }
        paint.setColor(color);
        canvas.drawCircle(x, y, radius, paint);
    }

    private void drawHint(Canvas canvas, String message, float y) {
        paint.setStyle(Paint.Style.FILL);
        paint.setTextSize(dp(12));
        paint.setTextAlign(Paint.Align.CENTER);
        float w = paint.measureText(message);
        float cx = getWidth() / 2f;
        paint.setColor(Ui.MAP_SURFACE);
        bounds.set(cx - w / 2 - dp(12), y - dp(15), cx + w / 2 + dp(12), y + dp(13));
        canvas.drawRoundRect(bounds, dp(7), dp(7), paint);
        paint.setColor(Ui.MAP_INK);
        canvas.drawText(message, cx, y + dp(4), paint);
    }

    private double routeShift() {
        return Math.rint(centerX - (minX + maxX) / 2);
    }

    private double worldSize() {
        return tileSize * Math.pow(2, zoom);
    }

    private float screenX(double x, double shift, double size) {
        return (float) ((x + shift - centerX) * size + getWidth() / 2.0);
    }

    private float screenY(double y, double size) {
        return (float) ((y - centerY) * size + getHeight() / 2.0);
    }

    private float dp(float value) {
        return density * value;
    }

    private static double interpolate(double a, double b, double fraction) {
        return a + (b - a) * fraction;
    }

    private static double clip(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
