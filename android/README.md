# Jetion Viewer for Android

Jetion Viewer shows the live feed from a Jetion Wi-Fi borescope and saves
snapshots and videos. It requires Android 10 or newer (API 29+) and does not
expose camera settings.

## Install from GitHub

When an APK is available on
[GitHub Releases](https://github.com/curreta/jetion-viewer/releases), download it
to your phone and open it to install. If prompted, allow installs from the app
you used to open the APK. You don't need Google Play.

The GitHub release APK is signed separately from local debug builds. If
you're replacing a previously installed debug build, uninstall it first:
Android won't update an app signed with a different key.

## Build and install for development

Install Android SDK Platform 36 and use JDK 17 or 21. The pinned Gradle wrapper
(8.14.3) does not support running on JDK 25. Point `JAVA_HOME` to the supported
JDK and make the Android SDK available through `ANDROID_HOME` or Android
Studio's SDK setup.

From the repository root:

```sh
cd android
./gradlew :app:assembleDebug
```

Or open `android/` in Android Studio, select JDK 17 or 21 as the Gradle JDK,
and build the `app` debug variant.

The APK is `app/build/outputs/apk/debug/app-debug.apk` relative to `android/`.
Copy it to your phone and open it to install it. If prompted, allow installs
from the app you used to open the APK. Alternatively, with Android SDK Platform
Tools and USB debugging enabled, run this from `android/`:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`assembleDebug` builds only a debug-signed APK. No release signing key or
configuration is committed to this repository.

## Connect to the camera

1. Turn on the borescope and join its Wi-Fi in Android settings. If Android
   says the network has no internet, choose to stay connected.
2. Open Jetion Viewer. If it cannot connect or loses the feed, use
   **Wi-Fi settings** to check or rejoin the camera network, then tap **Retry**.
3. Tap **Snapshot** while viewing the feed. Snapshots are saved to
   `Pictures/Jetion` and appear in your photo gallery.

Tap **Record** while viewing the live feed, then tap **Stop** to finish. Videos
are saved as silent MP4 files in `Movies/Jetion`. Recording finishes
automatically if the feed is lost, you leave the viewer, or you rotate the device.

The default camera endpoint is `192.168.10.123:7060` (TCP). If your camera uses
a different address, rebuild with a numeric IPv4 address (not a hostname).
For example, from `android/`:

```sh
./gradlew :app:assembleDebug -PjetionCameraHost=192.168.10.124
```

Install the rebuilt APK to use the new address. The port stays `7060`.

## Test the frame parser

From `android/`, with the JDK's `javac` and `java` on `PATH`, run:

```sh
(
  classes=$(mktemp -d) || exit 1
  trap 'rm -rf "$classes"' EXIT
  javac --release 17 -d "$classes" \
    app/src/main/java/com/curreta/jetion/FrameParser.java \
    tests/com/curreta/jetion/FrameParserTest.java &&
    java -cp "$classes" com.curreta.jetion.FrameParserTest
)
```

The parser test needs no Android SDK, Gradle, or camera. An emulator can check
installation, launch, and the UI. To verify real camera operation, use a physical
Android device on the borescope's Wi-Fi and check live video, reconnection after
leaving and rejoining Wi-Fi, and that a snapshot appears in `Pictures/Jetion`.
