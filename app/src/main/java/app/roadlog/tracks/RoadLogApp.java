package app.roadlog.tracks;

import android.app.Application;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class RoadLogApp extends Application {
    final ExecutorService reads = Executors.newSingleThreadExecutor();
    final ExecutorService transfers = Executors.newSingleThreadExecutor();
    RideStore store;
    TileStore tiles;
    Trip interruptedRecording;
    volatile boolean activityVisible;
    volatile boolean restoring;

    @Override
    public void onCreate() {
        super.onCreate();
        store = new RideStore(this);
        interruptedRecording = store.recoverAfterProcessExit();
        tiles = new TileStore(this);
    }
}
