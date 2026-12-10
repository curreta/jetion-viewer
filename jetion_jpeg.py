#!/usr/bin/env -S uv run
# /// script
# requires-python = ">=3.11"
# dependencies = []
# ///
"""Read JPEGs from a Jetion camera over TCP without sending a request.

Examples (from the repository root):
    uv run jetion_jpeg.py -o snapshot.jpg
    uv run jetion_jpeg.py > snapshot.jpg
    uv run jetion_jpeg.py --stream > frames.mjpg
"""

import argparse
from contextlib import closing
import os
from pathlib import Path
import socket
import sys
import time


START = b"BoundaryS"
END = b"BoundaryE"
HEADER_SIZE = 32
SOI = b"\xff\xd8"
EOI = b"\xff\xd9"
CHUNK_SIZE = 64 * 1024
MAX_PAYLOAD = 8 * 1024 * 1024


class FrameParser:
    """Extract kind-0 JPEGs, buffering at most a bounded frame and one chunk."""

    def __init__(self, max_payload=MAX_PAYLOAD):
        self.max_payload = max_payload
        self.buffer = bytearray()

    def feed(self, data):
        """Yield the JPEGs completed by these bytes, in wire order."""
        data = memoryview(data)
        for offset in range(0, len(data), CHUNK_SIZE):
            self.buffer.extend(data[offset:offset + CHUNK_SIZE])
            yield from self._frames(final=False)

    def finish(self):
        """On EOF or timeout, salvage frames after any truncated candidate."""
        yield from self._frames(final=True)

    def _frames(self, final):
        buf = self.buffer
        header = len(START)
        payload_start = header + HEADER_SIZE
        while True:
            start = buf.find(START)
            if start == -1:
                if final:
                    buf.clear()
                else:
                    # Keep enough bytes to recognize a start split across reads.
                    del buf[:max(0, len(buf) - (header - 1))]
                return
            del buf[:start]
            if len(buf) < payload_start:
                if final:
                    buf.clear()
                return

            kind = buf[header + 1]
            size = int.from_bytes(buf[header + 4:header + 8], "little")
            if size > self.max_payload or (kind == 0 and size < 4):
                del buf[:header]
                continue
            # For JPEG sizes >= 4, the changed midpoint cannot be in the SOI.
            if kind == 0 and len(buf) >= payload_start + 2 and not buf.startswith(
                SOI, payload_start
            ):
                del buf[:header]
                continue

            payload_end = payload_start + size
            frame_end = payload_end + len(END)
            if len(buf) < frame_end:
                if not final:
                    # An apparent start in the payload may be real JPEG data.
                    return
                del buf[:header]
                continue
            if not buf.startswith(END, payload_end):
                del buf[:header]
                continue

            jpeg = None
            if kind == 0:
                payload = buf[payload_start:payload_end]
                payload[size // 2] ^= 0xff
                # The midpoint is based on the wire length, including any padding.
                image = payload.rstrip(b"\0") if payload[-1] == 0 else payload
                if image.startswith(SOI) and image.endswith(EOI):
                    jpeg = bytes(image)
            del buf[:frame_end]
            if jpeg is not None:
                yield jpeg


class CameraError(Exception):
    pass


def receive_frames(host, port, timeout):
    """Yield JPEGs until EOF; close the iterator if stopping early."""
    endpoint = f"{host}:{port}"
    try:
        conn = socket.create_connection((host, port), timeout=timeout)
    except OSError as exc:
        raise CameraError(
            f"could not connect to {endpoint}: {exc}; check the camera connection "
            "and --host/--port"
        ) from exc

    parser = FrameParser()
    seen_frame = False
    with conn:
        deadline = time.monotonic() + timeout
        while True:
            try:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError
                conn.settimeout(remaining)
                data = conn.recv(CHUNK_SIZE)
            except TimeoutError:
                yield from parser.finish()
                raise CameraError(
                    f"timed out waiting for a JPEG from {endpoint} after {timeout:g}s; "
                    "check that the camera is streaming or increase --timeout"
                ) from None
            except OSError as exc:
                raise CameraError(f"read from {endpoint} failed: {exc}") from exc

            for jpeg in parser.feed(data) if data else parser.finish():
                seen_frame = True
                yield jpeg
                deadline = time.monotonic() + timeout
            if not data:
                if not seen_frame:
                    raise CameraError(f"{endpoint} closed before sending a valid JPEG")
                return


def camera_port(text):
    port = int(text)
    if not 1 <= port <= 65535:
        raise argparse.ArgumentTypeError("port must be between 1 and 65535")
    return port


def timeout_seconds(text):
    seconds = float(text)
    if not 0 < seconds <= 3600:
        raise argparse.ArgumentTypeError("timeout must be between 0 (exclusive) and 3600 seconds")
    return seconds


def main(argv=None):
    cli = argparse.ArgumentParser(
        description="Read JPEGs from a Jetion camera over TCP.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "Examples (from the repository root):\n"
            "  uv run jetion_jpeg.py -o snapshot.jpg\n"
            "  uv run jetion_jpeg.py > snapshot.jpg\n"
            "  uv run jetion_jpeg.py --stream > frames.mjpg"
        ),
    )
    cli.add_argument("--host", default="192.168.10.123", help="camera host (default: %(default)s)")
    cli.add_argument("--port", type=camera_port, default=7060, help="TCP port (default: %(default)s)")
    cli.add_argument(
        "--timeout", type=timeout_seconds, default=5.0, metavar="SECONDS",
        help="seconds allowed to connect or wait for each JPEG (default: %(default)s)",
    )
    output = cli.add_mutually_exclusive_group()
    output.add_argument(
        "-o", "--output", type=Path, metavar="PATH",
        help="write one JPEG to PATH instead of stdout",
    )
    output.add_argument(
        "--stream", action="store_true",
        help="write concatenated JPEGs to stdout until EOF",
    )
    args = cli.parse_args(argv)

    try:
        with closing(receive_frames(args.host, args.port, args.timeout)) as frames:
            for jpeg in frames:
                if args.output is not None:
                    args.output.write_bytes(jpeg)
                else:
                    sys.stdout.buffer.write(jpeg)
                    sys.stdout.buffer.flush()
                if not args.stream:
                    break
    except (CameraError, OSError) as exc:
        if isinstance(exc, BrokenPipeError) and args.output is None:
            # Avoid a second flush error at interpreter shutdown.
            with open(os.devnull, "wb") as sink:
                os.dup2(sink.fileno(), sys.stdout.fileno())
        else:
            print(f"{cli.prog}: {exc}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
