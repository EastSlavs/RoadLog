# Stop confirmation integration check

This standalone instrumentation test is intended for a disposable Android emulator,
with the app installed and precise/background location and notification permissions granted.
It uses the same build approach as the background check in `../background/`: compile
against the app's classes.jar and android.jar, create a DEX and instrumentation APK,
and sign it with the same test certificate as the test installation. The target app
requires the mock location app-op for the test.

Run:

    adb shell am instrument -w -r app.roadlog.tracks.v11.stopchecks/app.roadlog.tracks.StopConfirmationCheck

The test verifies actual UI clicks, cancellation without stopping GPS, notification
confirmation, reopening the activity, confirmed saving, and stale notification isolation.
Expected result: STOP_CONFIRMATION_OK.
