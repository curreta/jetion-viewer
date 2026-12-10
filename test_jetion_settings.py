"""Run from the repo root: python3 -B -m unittest test_jetion_settings -v."""

from concurrent.futures import ThreadPoolExecutor
import socket
import unittest
from unittest.mock import patch

import jetion_settings

SettingsClient = jetion_settings.SettingsClient
SettingsError = jetion_settings.SettingsError


SEQ = 0x12345678
REQUEST = bytes.fromhex("53 45 54 43 4d 44 78 56 34 12")
REPLY = bytes.fromhex("52 45 54 43 4d 44 78 56 34 12")
# The 31-byte payload from the camera, including the duplicate VGA record.
MODES = bytes.fromhex(
    "06 80 02 e0 01 1e 40 01 f0 00 1e 20 03 58 02 1e "
    "00 04 00 03 1e 00 05 d0 02 1e 80 02 e0 01 1e"
)
LIST_ACK = REPLY + b"\x09\x00"


class SettingsClientTests(unittest.TestCase):
    def exchange(self, expected, replies, method, *args, timeout=0.5, check_no_retry=False):
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as camera:
            camera.bind(("127.0.0.1", 0))
            camera.settimeout(2)
            client = SettingsClient(*camera.getsockname(), timeout=timeout)

            def respond():
                data, address = camera.recvfrom(65535)
                self.assertEqual(data, expected)
                for reply in replies:
                    camera.sendto(reply, address)
                if check_no_retry:
                    camera.settimeout(0.25)
                    with self.assertRaises(TimeoutError):
                        camera.recvfrom(65535)

            with ThreadPoolExecutor(max_workers=1) as pool:
                server = pool.submit(respond)
                try:
                    with patch.object(jetion_settings.secrets, "randbits", return_value=SEQ):
                        return getattr(client, method)(*args)
                finally:
                    server.result()

    def test_all_write_packets_and_acknowledgments(self):
        for method, args, command, body in (
            ("set_wifi_name", ("Jetion Test",), b"\x01\x00", b"\x0b\x00Jetion Test"),
            ("set_wifi_password", ("word 123!",), b"\x02\x00", b"\x09\x00word 123!"),
            ("clear_wifi_password", (), b"\x03\x00", b"\x00\x00"),
            ("restart", (), b"\x04\x00", b"\x00\x00"),
            ("set_resolution", (800, 600), b"\x08\x00", b"\x05\x00\x20\x03\x58\x02\x14"),
        ):
            with self.subTest(method=method):
                result = self.exchange(REQUEST + command + body, [REPLY + command], method, *args)
                self.assertIs(result, True)

    def test_lists_live_fixture_in_camera_order_and_ignores_stale_replies(self):
        replies = [
            b"unrecognized",
            REPLY[:6] + b"\x00\x00\x00\x00" + b"\x09\x00",
            REPLY + b"\x08\x00",
            LIST_ACK + b"\x00\x1f\x00" + MODES,
        ]
        result = self.exchange(REQUEST + b"\x09\x00\x00\x00", replies, "list_resolutions")
        self.assertEqual(result, [(640, 480), (320, 240), (800, 600), (1024, 768), (1280, 720)])

    def test_ignores_reserved_byte_and_handles_empty_list(self):
        reply = LIST_ACK + b"\xff\x01\x00\x00"
        self.assertEqual(
            self.exchange(REQUEST + b"\x09\x00\x00\x00", [reply], "list_resolutions"), []
        )

    def test_rejects_malformed_matching_resolution_replies(self):
        for body in (
            b"",
            b"\x00\x00\x1f" + MODES,  # wrong byte order for length
            b"\x00\x1f\x00" + MODES[:-1],
            b"\x00\x1f\x00" + MODES + b"\x00",
            b"\x00\x1f\x00" + b"\x05" + MODES[1:],
            b"\x00\x06\x00\x01\x00\x00\xe0\x01\x1e",  # zero width
        ):
            with self.subTest(body=body):
                with self.assertRaisesRegex(SettingsError, "List resolutions:"):
                    self.exchange(
                        REQUEST + b"\x09\x00\x00\x00", [LIST_ACK + body], "list_resolutions"
                    )

    def test_write_times_out_without_retry_or_disclosing_password(self):
        password = "never log me"
        with self.assertRaisesRegex(SettingsError, "timed out") as error:
            self.exchange(
                REQUEST + b"\x02\x00\x0c\x00" + password.encode(),
                [], "set_wifi_password", password, timeout=0.1, check_no_retry=True,
            )
        self.assertNotIn(password, str(error.exception))

    def test_wrong_replies_do_not_extend_the_deadline(self):
        with (
            patch.object(jetion_settings.socket, "socket") as socket_factory,
            patch.object(jetion_settings.time, "monotonic", side_effect=[10, 10, 10.1, 10.6]),
        ):
            conn = socket_factory.return_value.__enter__.return_value
            conn.recv.return_value = b"wrong packet"
            with self.assertRaisesRegex(SettingsError, "timed out"):
                SettingsClient("127.0.0.1", timeout=0.5).list_resolutions()
            self.assertEqual(conn.send.call_count, 1)
            self.assertEqual(conn.recv.call_count, 2)

    def test_rejects_invalid_input_without_opening_a_socket(self):
        client = SettingsClient("127.0.0.1")
        invalid = {
            "set_wifi_name": [("",), ("x" * 33,), ("caf\u00e9",), ("bad\tname",), (b"name",)],
            "set_wifi_password": [
                ("x" * 7,), ("x" * 64,), ("hidden\x00password",), ("caf\u00e9secret",),
            ],
            "set_resolution": [(0, 480), (640, 65536), (True, 480), (640, 480.0)],
        }
        with patch.object(jetion_settings.socket, "socket") as socket_factory:
            for method, cases in invalid.items():
                for args in cases:
                    with self.subTest(method=method, args=args), self.assertRaises(ValueError):
                        getattr(client, method)(*args)
            socket_factory.assert_not_called()

    def test_constructor_validates_address_and_timeout(self):
        for host, port, timeout in (
            ("", 50000, 1), ("127.0.0.1", 0, 1), ("127.0.0.1", 65536, 1),
            ("127.0.0.1", 50000, 0), ("127.0.0.1", 50000, float("inf")),
            ("127.0.0.1", 50000, float("nan")),
        ):
            with self.subTest(host=host, port=port, timeout=timeout):
                with self.assertRaises(ValueError):
                    SettingsClient(host, port, timeout)


if __name__ == "__main__":
    unittest.main()
