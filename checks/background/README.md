# Background recording integration check

This is a standalone Android instrumentation program for a disposable API 35 emulator.
It creates a mock GPS provider, forces screen-off/idle state, and deliberately blocks
individual recorder threads. It is not included in the production APK.
The check also delivers an out-of-order batch through the registered Android GPS
PendingIntent. It verifies ordered persistence, deduplication, distance, the
remaining unsampled interval and the diagnostic saved alongside the trip.

1. Build the app and install it on an emulator (if the optional Amap dependency has
   ARM-only native libraries, remove the lib/ entries from the emulator-only APK,
   align it, and sign it with the test key). Use the same test signing certificate
   for the app and the instrumentation APK. Do not use production signing secrets.
2. Compile BackgroundCheck.java against platform android.jar and the app's release
   compile classes.jar. Run d8 with min-api 26. Package its classes.dex and the
   supplied AndroidManifest.xml using aapt, zipalign, and apksigner.
3. Use adb to grant ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION,
   ACCESS_BACKGROUND_LOCATION, and POST_NOTIFICATIONS to app.roadlog.tracks.v11;
   set its android:mock_location app-op to allow, enable location, and place the
   app on the emulator deviceidle allowlist.
4. Install the instrumentation APK, run:

   adb shell am instrument -w -r app.roadlog.tracks.v11.backgroundchecks/app.roadlog.tracks.BackgroundCheck

   Expected: BACKGROUND_CHECK_OK. The check releases its simulated blocks, stops the
   trip, removes its test provider and resets forced idle/battery state on completion.

Mock fixes verify app execution and data persistence, not real satellite reception,
hardware suspend behavior, or a particular manufacturer's background restrictions.
