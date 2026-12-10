#!/usr/bin/env -S uv run
# /// script
# requires-python = ">=3.11"
# dependencies = ["PySide6-Essentials"]
# ///
"""View the Jetion camera with uv run jetion_viewer.py.

Snapshot or S saves the displayed frame as an original JPEG in the current directory.
Q, Esc, or closing the window quits.
"""

import argparse
from contextlib import closing
from datetime import datetime
from itertools import count
from pathlib import Path
from queue import Empty, Queue
import sys
from threading import Event, Lock, Thread

from PySide6.QtCore import QRect, Qt, QTimer
from PySide6.QtGui import QColor, QImage, QKeySequence, QPainter, QShortcut
from PySide6.QtWidgets import (
    QApplication, QComboBox, QDialog, QGridLayout, QGroupBox, QHBoxLayout, QLabel,
    QLineEdit, QMainWindow, QMessageBox, QPushButton, QVBoxLayout, QWidget,
)

from jetion_jpeg import CameraError, receive_frames
from jetion_settings import SettingsClient, SettingsError


class LatestFrame:
    """One pending JPEG and a persistent end-of-stream status."""

    def __init__(self):
        self.lock = Lock()
        self.jpeg = None
        self.ended = None

    def take(self):
        with self.lock:
            jpeg, self.jpeg = self.jpeg, None
            return jpeg, self.ended


def read_camera(host, port, timeout, handoff, stop):
    # The reader is a daemon so quitting never waits for a blocked network call.
    ended = "Stream ended"
    try:
        with closing(receive_frames(host, port, timeout)) as frames:
            for jpeg in frames:
                if stop.is_set():
                    return
                with handoff.lock:
                    handoff.jpeg = jpeg
    except CameraError as exc:
        if stop.is_set():
            return
        print(f"Camera: {exc}", file=sys.stderr)
        ended = "Camera error (see terminal)"
    with handoff.lock:
        handoff.ended = ended


def save_snapshot(jpeg):
    stem = datetime.now().strftime("jetion-%Y%m%d-%H%M%S-%f")
    for attempt in count():
        suffix = f"-{attempt}" if attempt else ""
        path = Path(f"{stem}{suffix}.jpg")
        try:
            file = path.open("xb")
        except FileExistsError:
            continue
        with file:
            file.write(jpeg)
        return path


def run_setting(host, operation, args, results):
    try:
        result = getattr(SettingsClient(host), operation)(*args)
    except SettingsError:
        results.put(("unacknowledged", None))
    except ValueError:
        results.put(("invalid", None))
    except Exception:
        # Never show or log a backend exception that could contain credentials.
        results.put(("error", None))
    else:
        results.put(("ok", result))


def valid_wifi_text(text, minimum, maximum):
    return minimum <= len(text) <= maximum and all(" " <= char <= "~" for char in text)


class SettingsDialog(QDialog):
    RECONNECT = "If disconnected, reconnect to the camera’s Wi-Fi, then reopen the viewer."
    INVALID = {
        "set_resolution": "The selected resolution is not valid.",
        "set_wifi_name": "Use 1–32 printable ASCII characters for the Wi-Fi name.",
        "set_wifi_password": "Use 8–63 printable ASCII characters for the Wi-Fi password.",
    }

    def __init__(self, host, parent=None):
        super().__init__(parent)
        self.host = host
        self.operation = None
        self.results = Queue(maxsize=1)
        self.setWindowTitle("Camera settings")
        self.resize(510, 320)

        self.resolution = QComboBox()
        self.resolution.setAccessibleName("Resolution")
        self.resolution.setPlaceholderText("Select a resolution")
        self.resolution.setMinimumContentsLength(16)
        self.resolution.currentIndexChanged.connect(self.update_controls)
        self.refresh = QPushButton("Refresh")
        self.refresh.clicked.connect(self.load_resolutions)
        self.apply = QPushButton("Apply resolution")
        self.apply.clicked.connect(self.apply_resolution)
        self.video_group = QGroupBox("Video")
        video = QHBoxLayout(self.video_group)
        video.addWidget(self.resolution, 1)
        video.addWidget(self.refresh)
        video.addWidget(self.apply)

        self.wifi_name = QLineEdit()
        self.wifi_password = QLineEdit()
        self.wifi_password.setEchoMode(QLineEdit.EchoMode.Password)
        self.wifi_password.setInputMethodHints(
            Qt.InputMethodHint.ImhHiddenText | Qt.InputMethodHint.ImhSensitiveData
            | Qt.InputMethodHint.ImhNoPredictiveText
        )
        name_label = QLabel("New &name:")
        name_label.setBuddy(self.wifi_name)
        password_label = QLabel("New &password:")
        password_label.setBuddy(self.wifi_password)
        set_name = QPushButton("Set name…")
        set_name.clicked.connect(self.change_name)
        set_password = QPushButton("Set password…")
        set_password.clicked.connect(self.change_password)
        clear_password = QPushButton("Clear password…")
        clear_password.clicked.connect(self.clear_password)
        self.wifi_group = QGroupBox("Camera Wi-Fi")
        wifi = QGridLayout(self.wifi_group)
        wifi.addWidget(name_label, 0, 0)
        wifi.addWidget(self.wifi_name, 0, 1)
        wifi.addWidget(set_name, 0, 2)
        wifi.addWidget(password_label, 1, 0)
        wifi.addWidget(self.wifi_password, 1, 1)
        wifi.addWidget(set_password, 1, 2)
        wifi.addWidget(clear_password, 2, 2)

        self.status = QLabel()
        self.status.setWordWrap(True)
        self.status.setMinimumHeight(self.status.fontMetrics().lineSpacing() * 2)
        self.restart = QPushButton("Restart camera…")
        self.restart.clicked.connect(self.restart_camera)
        self.close_button = QPushButton("Close")
        self.close_button.clicked.connect(self.reject)
        actions = QHBoxLayout()
        actions.addWidget(self.restart)
        actions.addStretch()
        actions.addWidget(self.close_button)

        layout = QVBoxLayout(self)
        layout.addWidget(self.video_group)
        layout.addWidget(self.wifi_group)
        layout.addStretch()
        layout.addWidget(self.status)
        layout.addLayout(actions)
        for button in self.findChildren(QPushButton):
            button.setAutoDefault(False)
        self.close_button.setFocus()

        self.poll_timer = QTimer(self)
        self.poll_timer.timeout.connect(self.finish_operation)
        self.load_resolutions()

    def update_controls(self):
        ready = self.operation is None
        self.video_group.setEnabled(ready)
        self.wifi_group.setEnabled(ready)
        self.restart.setEnabled(ready)
        self.close_button.setEnabled(ready)
        self.apply.setEnabled(ready and self.resolution.currentIndex() >= 0)

    def start_operation(self, operation, status, *args):
        if self.operation is not None:
            return
        self.operation = operation
        self.status.setText(status)
        self.update_controls()
        Thread(target=run_setting, args=(self.host, operation, args, self.results),
               daemon=True).start()
        self.poll_timer.start(40)

    def finish_operation(self):
        try:
            outcome, result = self.results.get_nowait()
        except Empty:
            return
        self.poll_timer.stop()
        operation = self.operation
        self.operation = None
        if outcome == "ok":
            if operation == "list_resolutions":
                for width, height in result:
                    self.resolution.addItem(f"{width} × {height}", (width, height))
                self.resolution.setCurrentIndex(-1)
                message = "" if result else "The camera reported no resolutions."
            elif operation == "set_resolution":
                message = "Camera acknowledged the resolution request."
            else:
                message = f"Camera acknowledged the request. {self.RECONNECT}"
        elif outcome == "invalid":
            message = self.INVALID.get(operation, "The camera settings request is not valid.")
        elif operation == "list_resolutions":
            message = "Could not load resolutions. Check the camera connection."
        elif outcome == "unacknowledged":
            message = "No acknowledgment from the camera. The change may still have taken effect."
            if operation != "set_resolution":
                message += f" {self.RECONNECT}"
        else:
            message = "Could not complete the camera settings request."
        self.status.setText(message)
        self.update_controls()

    def load_resolutions(self):
        if self.operation is not None:
            return
        self.resolution.clear()
        self.start_operation("list_resolutions", "Loading resolutions…")

    def apply_resolution(self):
        dimensions = self.resolution.currentData()
        if dimensions is not None:
            self.start_operation("set_resolution", "Sending resolution request…", *dimensions)

    def confirm(self, title, question):
        answer = QMessageBox.question(
            self, title, f"{question}\n\nYou may need to reconnect to the camera’s Wi-Fi.",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.Cancel,
            QMessageBox.StandardButton.Cancel,
        )
        return answer == QMessageBox.StandardButton.Yes

    def change_name(self):
        name = self.wifi_name.text()
        if not valid_wifi_text(name, 1, 32):
            self.status.setText(self.INVALID["set_wifi_name"])
            self.wifi_name.setFocus()
        elif self.confirm("Change Wi-Fi name", "Change the camera’s Wi-Fi name?"):
            self.start_operation("set_wifi_name", "Sending Wi-Fi name request…", name)

    def change_password(self):
        password = self.wifi_password.text()
        if not valid_wifi_text(password, 8, 63):
            self.status.setText(self.INVALID["set_wifi_password"])
            self.wifi_password.setFocus()
        elif self.confirm("Change Wi-Fi password", "Change the camera’s Wi-Fi password?"):
            self.wifi_password.setText("")
            self.start_operation("set_wifi_password", "Sending Wi-Fi password request…", password)
        else:
            self.wifi_password.setText("")

    def clear_password(self):
        if self.confirm("Clear Wi-Fi password", "Remove password protection from the camera’s Wi-Fi?"):
            self.wifi_password.setText("")
            self.start_operation("clear_wifi_password", "Sending clear password request…")

    def restart_camera(self):
        if self.confirm("Restart camera", "Restart the camera now?"):
            self.start_operation("restart", "Sending restart request…")

    def reject(self):
        if self.operation is None:
            self.wifi_password.setText("")
            super().reject()

    def closeEvent(self, event):
        if self.operation is not None:
            event.ignore()
        else:
            super().closeEvent(event)


class Preview(QWidget):
    def __init__(self):
        super().__init__()
        self.image = QImage()
        self.setAccessibleName("Camera preview")
        self.setMinimumSize(280, 160)

    def paintEvent(self, event):
        with QPainter(self) as painter:
            painter.fillRect(self.rect(), QColor("#171717"))
            if not self.image.isNull():
                size = self.image.size().scaled(self.size(), Qt.AspectRatioMode.KeepAspectRatio)
                target = QRect(0, 0, size.width(), size.height())
                target.moveCenter(self.rect().center())
                painter.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
                painter.drawImage(target, self.image)


class Viewer(QMainWindow):
    def __init__(self, host, port, timeout):
        super().__init__()
        self.setWindowTitle("Jetion Camera")
        self.resize(640, 400)
        self.host = host
        self.handoff = LatestFrame()
        self.stop = Event()
        self.displayed_jpeg = None

        self.preview = Preview()
        self.setCentralWidget(self.preview)

        self.status = QLabel("Connecting to camera…")
        self.snapshot = QPushButton("Snapshot")
        self.snapshot.setEnabled(False)
        self.snapshot.setShortcut(QKeySequence("S"))
        self.snapshot.setToolTip("Save the displayed JPEG (S)")
        self.snapshot.clicked.connect(self.take_snapshot)
        self.settings = QPushButton("Settings…")
        self.settings.clicked.connect(self.open_settings)
        self.statusBar().addWidget(self.status, 1)
        self.statusBar().addPermanentWidget(self.snapshot)
        self.statusBar().addPermanentWidget(self.settings)

        for key in ("Q", "Esc"):
            shortcut = QShortcut(QKeySequence(key), self)
            shortcut.activated.connect(self.close)

        self.poll_timer = QTimer(self)
        self.poll_timer.timeout.connect(self.update_preview)
        self.poll_timer.start(16)
        Thread(target=read_camera, args=(host, port, timeout, self.handoff, self.stop),
               daemon=True).start()

    def open_settings(self):
        dialog = SettingsDialog(self.host, self)
        dialog.exec()
        dialog.deleteLater()

    def update_preview(self):
        jpeg, ended = self.handoff.take()
        if jpeg is not None:
            image = QImage.fromData(jpeg, "JPEG")
            if not image.isNull():
                self.displayed_jpeg = jpeg
                self.preview.image = image
                self.preview.update()
                self.snapshot.setEnabled(True)
                self.status.setText("Live")
        if ended is not None:
            self.status.setText(ended)
            self.poll_timer.stop()

    def take_snapshot(self):
        if self.displayed_jpeg is None:
            return
        try:
            path = save_snapshot(self.displayed_jpeg)
        except OSError as exc:
            print(f"Snapshot: {exc}", file=sys.stderr)
            self.statusBar().showMessage("Could not save snapshot", 3000)
        else:
            print(f"Saved {path}")
            self.statusBar().showMessage(f"Saved {path.name}", 3000)

    def closeEvent(self, event):
        self.poll_timer.stop()
        self.stop.set()
        super().closeEvent(event)


def main(argv=None):
    cli = argparse.ArgumentParser(
        description="View a Jetion camera's JPEG stream.",
        epilog="Snapshot or S saves the displayed JPEG in the current directory. "
               "Q, Esc, or window close quits.",
    )
    cli.add_argument("--host", default="192.168.10.123", help="camera host (default: %(default)s)")
    cli.add_argument("--port", type=int, default=7060, help="TCP port (default: %(default)s)")
    cli.add_argument("--timeout", type=float, default=5.0, metavar="SECONDS",
                     help="connect and frame timeout (default: %(default)s seconds)")
    args = cli.parse_args(argv)
    if not 1 <= args.port <= 65535:
        cli.error("--port must be between 1 and 65535")
    if not 0 < args.timeout <= 3600:
        cli.error("--timeout must be greater than 0 and at most 3600 seconds")

    app = QApplication([sys.argv[0]])
    window = Viewer(args.host, args.port, args.timeout)
    window.show()
    try:
        return app.exec()
    finally:
        window.stop.set()


if __name__ == "__main__":
    sys.exit(main())
