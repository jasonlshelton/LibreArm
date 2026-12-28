# LibreArm for Android

An Android port of [LibreArm](https://github.com/ptylr/LibreArm) by Paul Taylor, based on version 1.7.1. It takes readings from a QardioArm over Bluetooth, with no Qardio account or server, and can save them to Health Connect.

It has the same features as the iPhone app, except the optional coffee purchase.

## Requirements

- Android 8.0 or newer with Bluetooth LE
- Health Connect, if you want readings saved (built into Android 14 and newer)
- JDK 17 and the Android SDK, to build it

## Build

```bash
cd android
./gradlew testDebugUnitTest assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

## Pairing the cuff

The cuff refuses new phones until it's in pairing mode.

1. Open LibreArm with the cuff awake and nearby.
2. Push a pin into the cuff's small LED hole until it flashes green a few times.
3. Tap **Retry Connection** and accept the pairing request.

This may unpair the cuff from other phones.

## Differences from the iPhone app

- Health Connect has its own limits, so it may reject a very high reading. The app still shows the reading and says it wasn't saved.
- The connection timeout waits while a pairing request is on screen.

## License

[MIT](../LICENSE), copyright Paul Taylor. LibreArm is not a medical device and is not affiliated with Qardio, Inc.
