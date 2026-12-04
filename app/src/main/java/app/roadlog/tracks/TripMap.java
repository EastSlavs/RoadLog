package app.roadlog.tracks;

import android.view.View;

import java.util.List;

interface TripMap {
    interface Listener {
        void inspect(Geo.Inspection item, boolean multipleVisits);
    }

    View view();
    void setInspectionListener(Listener listener);
    void showPosition(LocationCapture.Reading reading);
    void append(List<TrackPoint> points);
    void fit();
    void fitOrFollow();
    void zoomBy(double delta);
    default void resume() {}
    default void pause() {}
    default void close() {}
}
