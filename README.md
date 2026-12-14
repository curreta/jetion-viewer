# Jetion Viewer

Watch a Jetion Wi-Fi borescope on your computer without the phone app. Tested on
one Jetion Wi-Fi borescope; other Jetion models and cameras are unverified.

## Get started

1. Install [uv](https://docs.astral.sh/uv/getting-started/installation/).
2. Clone the repo while you're online, or download and unzip it from GitHub.
   Open a terminal in the resulting folder.

   ```sh
   git clone https://github.com/curreta/jetion-viewer.git
   cd jetion-viewer
   ```

3. While you still have internet, run `uv run jetion_viewer.py --help` to let
   uv fetch the viewer's dependencies. Then turn on the borescope and manually
   join its Wi-Fi from your computer's network settings. Stay connected even
   if the network has no internet.
4. Start the viewer:

   ```sh
   uv run jetion_viewer.py
   ```

The default camera address is `192.168.10.123` (TCP port `7060`). If your camera
uses a different address, add `--host YOUR_CAMERA_IP`.

**Snapshot** (or `S`) saves the displayed JPEG in the current directory.
**Settings…** lets you change resolution, change the camera's Wi-Fi name or
password, clear the password, or restart the camera. Restarting or changing
Wi-Fi settings can disconnect you. If the feed stops, rejoin the camera's Wi-Fi
(using the new name or password if changed), then close and reopen the viewer.
If a settings request times out, check whether it applied before retrying.

## Android

For Android 10 or newer, get the APK when available from
[GitHub Releases](https://github.com/curreta/jetion-viewer/releases).
See the [Android README](android/README.md) for installation and use.

## Command line

```sh
uv run jetion_jpeg.py -o snapshot.jpg
uv run jetion_jpeg.py --stream > frames.mjpg
```

The first command saves one JPEG. The second writes consecutive JPEGs until
the stream ends or you stop it with `Ctrl+C`.

Run the local checks with Python 3.11 or newer; no camera is needed:

```sh
python3 -B -m unittest discover -v
```
