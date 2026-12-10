"""Synchronous client for the Jetion camera's UDP settings protocol."""

import secrets
import socket
import struct
import time


class SettingsError(Exception):
    """The camera could not be reached or did not send a usable reply."""


class SettingsClient:
    """Send one request per call. A successful write only confirms an ACK."""

    def __init__(self, host, port=50000, timeout=2.0):
        if not isinstance(host, str) or not host or "\0" in host:
            raise ValueError("camera host must be a nonempty string")
        if type(port) is not int or not 1 <= port <= 65535:
            raise ValueError("port must be an integer from 1 to 65535")
        if type(timeout) not in (int, float) or not 0 < timeout <= 3600:
            raise ValueError("timeout must be greater than 0 and at most 3600 seconds")
        self.address = (host, port)
        self.timeout = timeout

    def _request(self, command, operation, payload=b""):
        sequence = secrets.randbits(32)
        packet = b"SETCMD" + struct.pack("<IHH", sequence, command, len(payload)) + payload
        reply_prefix = b"RETCMD" + struct.pack("<IH", sequence, command)
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as conn:
                conn.settimeout(self.timeout)
                conn.connect(self.address)
                deadline = time.monotonic() + self.timeout
                conn.send(packet)
                while True:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise TimeoutError
                    conn.settimeout(remaining)
                    reply = conn.recv(65535)
                    if reply.startswith(reply_prefix):
                        return reply
        except TimeoutError:
            raise SettingsError(f"{operation}: timed out waiting for a matching camera reply") from None
        except OSError:
            raise SettingsError(f"{operation}: UDP communication with the camera failed") from None

    def list_resolutions(self):
        """Return the camera's advertised (width, height) pairs in wire order."""
        reply = self._request(9, "List resolutions")
        # Byte 12 is not interpreted by Android; the length starts at byte 13.
        if len(reply) < 16 or int.from_bytes(reply[13:15], "little") != len(reply) - 15:
            raise SettingsError("List resolutions: invalid camera reply length")
        count = reply[15]
        records = reply[16:]
        if len(records) != count * 5:
            raise SettingsError("List resolutions: camera reply does not match its record count")
        resolutions = {}
        for width, height, _ in struct.iter_unpack("<HHB", records):
            if not width or not height:
                raise SettingsError("List resolutions: camera reply contains a zero dimension")
            resolutions[(width, height)] = None
        return list(resolutions)

    def set_resolution(self, width, height):
        if any(type(value) is not int or not 1 <= value <= 65535 for value in (width, height)):
            raise ValueError("width and height must be integers from 1 to 65535")
        self._request(8, "Set resolution", struct.pack("<HHB", width, height, 20))
        return True

    def set_wifi_name(self, name):
        self._request(1, "Set Wi-Fi name", _printable_ascii(name, "Wi-Fi name", 1, 32))
        return True

    def set_wifi_password(self, password):
        self._request(2, "Set Wi-Fi password", _printable_ascii(password, "Wi-Fi password", 8, 63))
        return True

    def clear_wifi_password(self):
        self._request(3, "Clear Wi-Fi password")
        return True

    def restart(self):
        self._request(4, "Restart camera")
        return True


def _printable_ascii(value, label, minimum, maximum):
    if (
        not isinstance(value, str)
        or not minimum <= len(value) <= maximum
        or any(not " " <= char <= "~" for char in value)
    ):
        raise ValueError(f"{label} must be {minimum}–{maximum} printable ASCII characters")
    return value.encode("ascii")
