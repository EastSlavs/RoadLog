package app.roadlog.tracks;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
import com.amap.api.maps.CoordinateConverter;
import com.amap.api.maps.Projection;
import com.amap.api.maps.TextureMapView;
import com.amap.api.maps.model.BitmapDescriptor;
import com.amap.api.maps.model.BitmapDescriptorFactory;
import com.amap.api.maps.model.Circle;
import com.amap.api.maps.model.CircleOptions;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.LatLngBounds;
import com.amap.api.maps.model.Marker;
import com.amap.api.maps.model.MarkerOptions;
import com.amap.api.maps.model.Polyline;
import com.amap.api.maps.model.PolylineOptions;

import java.util.ArrayList;
import java.util.List;

final class AmapTripMap extends FrameLayout implements TripMap {
    private static final int CHUNK_POINTS = 256;
    private static final LatLng CHINA = new LatLng(34.3, 105.5);

    private final TextureMapView engine;
    private final AMap map;
    private final CoordinateConverter converter;
    private final Ui ui;
    private final TextView mapStatus;
    private final boolean live;
    private final List<TrackPoint> points = new ArrayList<>();
    private final List<LatLng> positions = new ArrayList<>();
    private final List<LatLng> activePoints = new ArrayList<>();
    private final Runnable loadTimeout = this::showLoadTimeout;
    private Polyline activeLine;
    private Polyline activeOutline;
    private Marker current;
    private Marker rough;
    private Circle accuracy;
    private Marker selectionMarker;
    private RouteHit.Match selected;
    private Listener inspector;
    private LocationCapture.Reading preview;
    private LatLng previewPosition;
    private boolean follow;
    private boolean fitWhenReady;
    private boolean loaded;
    private boolean resumed;
    private boolean closed;

    AmapTripMap(Context context, AmapSettings settings, boolean live, Runnable retry) {
        super(context);
        this.live = live;
        follow = live;
        ui = new Ui(context);
        settings.initializeMap(context.getApplicationContext());
        converter = new CoordinateConverter(context.getApplicationContext()).from(CoordinateConverter.CoordType.GPS);

        engine = new TextureMapView(context);
        AMap initialized;
        try {
            engine.onCreate(new Bundle());
            initialized = engine.getMap();
            if (initialized == null) throw new IllegalStateException("Map initialization returned no map");
            initialized.getUiSettings().setZoomControlsEnabled(false);
            initialized.getUiSettings().setTiltGesturesEnabled(false);
            initialized.getUiSettings().setRotateGesturesEnabled(false);
            initialized.getUiSettings().setScaleControlsEnabled(true);
            initialized.setMapType(AMap.MAP_TYPE_NORMAL);
            initialized.moveCamera(CameraUpdateFactory.newLatLngZoom(CHINA, 4));
        } catch (RuntimeException | LinkageError ex) {
            engine.onDestroy();
            throw ex;
        }
        map = initialized;
        engine.setContentDescription(live ? "高德行程地图" : "高德行程地图，点路线查看速度");
        addView(engine, new LayoutParams(Ui.MATCH, Ui.MATCH));
        mapStatus = ui.text("正在加载高德底图", 12, Ui.MAP_INK, true);
        mapStatus.setBackground(ui.ripple(Ui.MAP_SURFACE, Ui.RADIUS, 0));
        ui.padding(mapStatus, 9, 8, 9, 8);
        mapStatus.setOnClickListener(v -> retry.run());
        LayoutParams label = new LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP | Gravity.START);
        label.setMargins(ui.dp(8), ui.dp(8), ui.dp(55), 0);
        addView(mapStatus, label);

        map.setOnMapLoadedListener(() -> {
            if (closed) return;
            loaded = true;
            removeCallbacks(loadTimeout);
            mapStatus.setVisibility(View.GONE);
            if (fitWhenReady) fit();
        });
        map.setOnMapTouchListener(event -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) requestDisallowInterceptTouchEvent(true);
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_POINTER_DOWN) follow = false;
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                requestDisallowInterceptTouchEvent(false);
            }
        });
        map.setOnMapClickListener(this::inspect);
        map.setOnMarkerClickListener(marker -> {
            inspect(marker.getPosition());
            return true;
        });
    }

    @Override
    public View view() {
        return this;
    }

    @Override
    public void setInspectionListener(Listener listener) {
        inspector = listener;
    }

    @Override
    public void showPosition(LocationCapture.Reading reading) {
        if (!live || closed || java.util.Objects.equals(preview, reading)) return;
        boolean first = previewPosition == null;
        preview = reading;
        if (reading == null) {
            previewPosition = null;
            if (rough != null) rough.setVisible(false);
            if (accuracy != null) accuracy.setVisible(false);
            if (follow && !positions.isEmpty()) recenter(positions.get(positions.size() - 1), false);
            return;
        }
        GpsFilter.Fix fix = reading.fix();
        previewPosition = position(fix.latitude(), fix.longitude());
        if (rough == null) rough = marker(previewPosition, Ui.PREVIEW_POSITION, 6, 12);
        else {
            rough.setPosition(previewPosition);
            rough.setVisible(true);
        }
        if (reading.hasAccuracy()) {
            if (accuracy == null) {
                accuracy = map.addCircle(new CircleOptions().center(previewPosition).radius(fix.accuracyM())
                        .strokeWidth(ui.dp(1)).strokeColor(Ui.PREVIEW_STROKE).fillColor(Ui.PREVIEW_FILL));
            } else {
                accuracy.setCenter(previewPosition);
                accuracy.setRadius(fix.accuracyM());
                accuracy.setVisible(true);
            }
        } else if (accuracy != null) accuracy.setVisible(false);
        if (follow) map.moveCamera(first && positions.isEmpty()
                ? CameraUpdateFactory.newLatLngZoom(previewPosition,
                        reading.hasAccuracy() && fix.accuracyM() <= 200 ? 16 : 12)
                : CameraUpdateFactory.newLatLng(previewPosition));
    }

    @Override
    public void append(List<TrackPoint> additional) {
        if (closed || additional.isEmpty()) return;
        boolean first = positions.isEmpty();
        for (TrackPoint point : additional) appendPoint(point);
        LatLng last = positions.get(positions.size() - 1);
        if (positions.size() > 1) {
            if (current == null) current = marker(last, live ? Ui.ROUTE_COLOR : Ui.ROUTE_END, 6, 10);
            else current.setPosition(last);
        }
        if (follow && preview == null) recenter(last, first);
    }

    private void appendPoint(TrackPoint point) {
        LatLng next = position(point.latitude(), point.longitude());
        if (positions.isEmpty()) {
            marker(next, Ui.ROUTE_START, 5, 9);
        } else {
            LatLng previous = positions.get(positions.size() - 1);
            if (point.gapBefore() || activePoints.size() >= CHUNK_POINTS) {
                activePoints.clear();
                activeLine = null;
                activeOutline = null;
                if (point.gapBefore()) {
                    map.addPolyline(new PolylineOptions().add(previous, next).width(ui.dp(3))
                            .color(Ui.ROUTE_GAP).setDottedLine(true).zIndex(3));
                } else {
                    activePoints.add(previous);
                }
            }
        }
        activePoints.add(next);
        if (activePoints.size() >= 2) {
            if (activeLine == null) {
                activeOutline = map.addPolyline(new PolylineOptions().addAll(activePoints)
                        .width(ui.dp(7.5f)).color(Ui.ROUTE_OUTLINE).zIndex(4));
                activeLine = map.addPolyline(new PolylineOptions().addAll(activePoints)
                        .width(ui.dp(4.5f)).color(Ui.ROUTE_COLOR).zIndex(5));
            } else {
                activeOutline.setPoints(new ArrayList<>(activePoints));
                activeLine.setPoints(new ArrayList<>(activePoints));
            }
        }
        positions.add(next);
        points.add(point);
    }

    private LatLng position(double latitude, double longitude) {
        LatLng raw = new LatLng(latitude, longitude);
        if (!CoordinateConverter.isAMapDataAvailable(latitude, longitude)) return raw;
        LatLng standard = converter.coord(raw).convert();
        return standard == null ? raw : standard;
    }

    @Override
    public void fit() {
        if (closed || positions.isEmpty()) return;
        follow = false;
        if (getWidth() < ui.dp(90) || getHeight() < ui.dp(90)) {
            fitWhenReady = true;
            return;
        }
        fitWhenReady = false;
        LatLng first = positions.get(0);
        if (positions.size() == 1 || positions.stream().allMatch(first::equals)) {
            recenter(first, true);
            return;
        }
        LatLngBounds.Builder bounds = LatLngBounds.builder();
        for (LatLng p : positions) bounds.include(p);
        map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds.build(), getWidth(), getHeight(), ui.dp(39)));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (fitWhenReady) post(this::fit);
    }

    @Override
    public void fitOrFollow() {
        if (closed) return;
        if (!live) {
            fit();
            return;
        }
        follow = true;
        if (previewPosition != null) recenter(previewPosition, false);
        else if (!positions.isEmpty()) recenter(positions.get(positions.size() - 1), false);
        else map.moveCamera(CameraUpdateFactory.newLatLngZoom(CHINA, 4));
    }

    private void recenter(LatLng point, boolean zoom) {
        map.moveCamera(zoom ? CameraUpdateFactory.newLatLngZoom(point, 16) : CameraUpdateFactory.newLatLng(point));
    }

    @Override
    public void zoomBy(double delta) {
        if (closed) return;
        follow = false;
        map.moveCamera(CameraUpdateFactory.zoomBy((float) delta));
    }

    private void inspect(LatLng at) {
        if (closed || inspector == null || points.isEmpty()) return;
        Projection projection = map.getProjection();
        Point touch = projection.toScreenLocation(at);
        if (touch == null) return;
        RouteHit.Selection hit = RouteHit.select(points, i -> {
            Point pixel = projection.toScreenLocation(positions.get(i));
            return pixel == null ? null : new RouteHit.Position(pixel.x, pixel.y);
        }, selected, touch.x, touch.y, ui.dp(25), ui.dp(4));
        if (hit == null) return;
        selected = hit.match();
        LatLng a = positions.get(selected.from());
        LatLng b = positions.get(selected.to());
        double f = selected.fraction();
        LatLng along = new LatLng(a.latitude + (b.latitude - a.latitude) * f,
                a.longitude + (b.longitude - a.longitude) * f);
        if (selectionMarker == null) selectionMarker = marker(along, Ui.MAP_INK, 8, 15);
        else selectionMarker.setPosition(along);
        inspector.inspect(Geo.inspect(points, selected.from(), selected.to(), f), hit.multipleVisits());
    }

    private Marker marker(LatLng at, int color, int radiusDp, int z) {
        float radius = ui.dp(radiusDp);
        int size = ui.dp((radiusDp + 2) * 2);
        Bitmap image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Canvas canvas = new Canvas(image);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint);
        if (color == Ui.ROUTE_COLOR) {
            paint.setColor(Ui.ROUTE_OUTLINE);
            canvas.drawCircle(size / 2f, size / 2f, radius + ui.dp(1), paint);
        }
        paint.setColor(color);
        canvas.drawCircle(size / 2f, size / 2f, radius, paint);
        BitmapDescriptor icon = BitmapDescriptorFactory.fromBitmap(image);
        return map.addMarker(new MarkerOptions().position(at).icon(icon).anchor(0.5f, 0.5f).zIndex(z));
    }

    private void showLoadTimeout() {
        if (closed || loaded) return;
        mapStatus.setText("高德底图加载超时 · 点此重试");
        mapStatus.setVisibility(View.VISIBLE);
    }

    @Override
    public void resume() {
        if (closed || resumed) return;
        resumed = true;
        engine.onResume();
        if (!loaded) postDelayed(loadTimeout, 15_000);
    }

    @Override
    public void pause() {
        if (!resumed) return;
        resumed = false;
        removeCallbacks(loadTimeout);
        engine.onPause();
    }

    @Override
    public void close() {
        if (closed) return;
        pause();
        closed = true;
        removeCallbacks(loadTimeout);
        engine.onDestroy();
    }
}
