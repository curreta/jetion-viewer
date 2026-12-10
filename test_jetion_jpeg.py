"""Run from the repo root: python3 -B -m unittest test_jetion_jpeg -v."""

import base64
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import unittest

import jetion_jpeg


# A 16x16 grayscale JPEG; the tests need no encoder or image library.
JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAgAAAQABAAD//gAQTGF2YzYwLjMxLjEwMgD/2wBDAAgEBAQEBAUFBQUF"
    "BQYGBgYGBgYGBgYGBgYHBwcICAgHBwcGBgcHCAgICAkJCQgICAgJCQoKCgwMCwsODg4RERT/"
    "xABKAAEAAAAAAAAAAAAAAAAAAAAAAQEAAAAAAAAAAAAAAAAAAAAAEAEAAAAAAAAAAAAAAAAA"
    "AAAAEQEAAAAAAAAAAAAAAAAAAAAA/8AAEQgAEAAQAwEiAAIRAAMRAP/aAAwDAQACEQMRAD8A"
    "AA//2Q=="
)


def comment_jpeg(comment):
    return (
        JPEG[:2] + b"\xff\xfe" + (len(comment) + 2).to_bytes(2, "big") + comment + JPEG[2:]
    )


def header(length, kind=0):
    return b"\x10" + bytes([kind]) + b"\x2a\x00" + length.to_bytes(4, "little") + bytes(24)


def wire_frame(payload, kind=0):
    encoded = bytearray(payload)
    if kind == 0:
        encoded[len(encoded) // 2] ^= 0xff
    return b"BoundaryS" + header(len(encoded), kind) + encoded + b"BoundaryE"


class ParserTests(unittest.TestCase):
    def test_fragmented_junk_and_frames_with_ignored_kind_1(self):
        other = comment_jpeg(b"second frame")
        wire = b"junkBoundary" + wire_frame(JPEG) + wire_frame(JPEG, kind=1) + wire_frame(other)
        parser = jetion_jpeg.FrameParser()
        frames = [frame for byte in wire for frame in parser.feed(bytes([byte]))]
        self.assertEqual(frames, [JPEG, other])
        self.assertEqual(list(parser.finish()), [])

    def test_delimiters_inside_jpeg_are_not_frame_boundaries(self):
        jpeg = comment_jpeg(wire_frame(JPEG) + b"BoundaryE" + b"!" * 512)
        # Stop after the embedded frame but before the enclosing frame is complete.
        wire = wire_frame(jpeg)
        parser = jetion_jpeg.FrameParser()
        self.assertEqual(list(parser.feed(wire[:len(wire) // 2])), [])
        self.assertEqual(list(parser.feed(wire[len(wire) // 2:])), [jpeg])

    def test_recovers_from_invalid_headers_trailers_and_jpegs(self):
        parser = jetion_jpeg.FrameParser(max_payload=512)
        oversized = b"BoundaryS" + header(0xffffffff)
        truncated = wire_frame(JPEG)[:-30]  # the next frame invalidates its trailer
        invalid_soi = wire_frame(b"NO" + JPEG[2:])
        invalid_eoi = wire_frame(JPEG[:-2] + b"NO")
        wire = oversized + truncated + invalid_soi + invalid_eoi + wire_frame(JPEG)
        self.assertEqual(list(parser.feed(wire)), [JPEG])

    def test_recovers_from_unfinished_candidate_at_eof(self):
        parser = jetion_jpeg.FrameParser()
        incomplete = b"BoundaryS" + header(4096) + b"\xff\xd8truncated"
        self.assertEqual(list(parser.feed(incomplete + wire_frame(JPEG))), [])
        self.assertEqual(list(parser.finish()), [JPEG])

    def test_validates_eoi_after_unmasking_midpoint(self):
        minimal = b"\xff\xd8\xff\xd9"
        parser = jetion_jpeg.FrameParser()
        self.assertEqual(list(parser.feed(wire_frame(minimal))), [minimal])

    def test_trims_zero_padding_after_unmasking_the_full_payload(self):
        minimal = b"\xff\xd8\xff\xd9"
        for jpeg, padding in ((JPEG, 17), (minimal, 1), (minimal, 7)):
            with self.subTest(jpeg_bytes=len(jpeg), padding=padding):
                parser = jetion_jpeg.FrameParser()
                self.assertEqual(list(parser.feed(wire_frame(jpeg + bytes(padding)))), [jpeg])

    def test_rejects_missing_eoi_or_a_nonzero_suffix(self):
        for payload in (JPEG[:-2] + b"\0\0", JPEG + b"\0\x01\0"):
            with self.subTest(tail=payload[-5:]):
                parser = jetion_jpeg.FrameParser()
                self.assertEqual(list(parser.feed(wire_frame(payload))), [])

    def test_discards_large_junk_and_keeps_split_start(self):
        parser = jetion_jpeg.FrameParser()
        self.assertEqual(list(parser.feed(b"x" * (2 * jetion_jpeg.CHUNK_SIZE) + b"Bound")), [])
        self.assertEqual(list(parser.feed(wire_frame(JPEG)[5:])), [JPEG])


class CliTests(unittest.TestCase):
    def run_cli(self, port, *args):
        return subprocess.run(
            [
                sys.executable, str(Path(jetion_jpeg.__file__).resolve()),
                "--host", "127.0.0.1", "--port", str(port), *args,
            ],
            capture_output=True, timeout=5, check=False,
        )

    def camera(self, chunks, *args, silent=False):
        with socket.socket() as listener, ThreadPoolExecutor(max_workers=1) as pool:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            listener.settimeout(5)

            def send():
                conn, _ = listener.accept()
                with conn:
                    conn.settimeout(5)
                    for chunk in chunks:
                        conn.sendall(chunk)
                    if not silent:
                        conn.shutdown(socket.SHUT_WR)
                    self.assertEqual(conn.recv(1), b"", "camera client must not send a request")

            server = pool.submit(send)
            result = self.run_cli(listener.getsockname()[1], *args)
            server.result()
        return result

    def assert_success(self, result, stdout):
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stderr, b"")
        self.assertEqual(result.stdout, stdout)

    def test_one_frame_to_stdout_by_default(self):
        data = wire_frame(JPEG) + wire_frame(comment_jpeg(b"not requested"))
        self.assert_success(self.camera([data]), JPEG)

    def test_one_frame_to_path(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory, "frame.jpg")
            data = wire_frame(JPEG + bytes(17))
            self.assert_success(self.camera([data], "--output", str(path)), b"")
            self.assertEqual(path.read_bytes(), JPEG)

    def test_stream_fragmented_and_coalesced_frames(self):
        other = comment_jpeg(b"second")
        first_wire = wire_frame(JPEG)
        chunks = [
            b"junk" + first_wire[:5], first_wire[5:19], first_wire[19:-3],
            first_wire[-3:] + wire_frame(JPEG, kind=1) + wire_frame(other),
        ]
        self.assert_success(self.camera(chunks, "--stream"), JPEG + other)

    def test_recovers_at_read_deadline_when_camera_stays_connected(self):
        incomplete = b"BoundaryS" + header(4096) + b"\xff\xd8truncated"
        self.assert_success(
            self.camera([incomplete + wire_frame(JPEG)], "--timeout", "0.2", silent=True),
            JPEG,
        )

    def test_eof_without_a_valid_jpeg(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory, "frame.jpg")
            result = self.camera([wire_frame(JPEG, kind=1)], "-o", str(path))
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stdout, b"")
            self.assertIn(b"closed before sending a valid JPEG", result.stderr)
            self.assertFalse(path.exists())

    def test_silent_camera_times_out(self):
        result = self.camera([], "--timeout", "0.2", silent=True)
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, b"")
        self.assertIn(b"timed out waiting for a JPEG", result.stderr)

    def test_connection_failure(self):
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            result = self.run_cli(listener.getsockname()[1])
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, b"")
        self.assertIn(b"could not connect to 127.0.0.1", result.stderr)

    def test_output_error_stays_on_stderr(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory, "missing", "frame.jpg")
            result = self.camera([wire_frame(JPEG)], "-o", str(path))
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, b"")
        self.assertIn(b"frame.jpg", result.stderr)


if __name__ == "__main__":
    unittest.main()
