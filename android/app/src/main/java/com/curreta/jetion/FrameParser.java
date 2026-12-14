package com.curreta.jetion;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.Consumer;

/** Extracts kind-0 JPEGs from the Jetion TCP stream. */
public final class FrameParser {
    private static final byte[] START = "BoundaryS".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] END = "BoundaryE".getBytes(StandardCharsets.US_ASCII);
    private static final int PAYLOAD_OFFSET = START.length + 32;
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final int MAX_PAYLOAD = 8 * 1024 * 1024;
    private static final int MAX_BUFFER = PAYLOAD_OFFSET + MAX_PAYLOAD + END.length + CHUNK_SIZE;

    private byte[] buffer = new byte[4096];
    private int first;
    private int limit;

    /** Consumes the first {@code length} bytes and emits complete JPEGs in wire order. */
    public void feed(byte[] bytes, int length, Consumer<byte[]> onFrame) {
        if (length < 0 || length > bytes.length) {
            throw new IndexOutOfBoundsException("length: " + length);
        }
        for (int offset = 0; offset < length;) {
            int count = Math.min(CHUNK_SIZE, length - offset);
            append(bytes, offset, count);
            offset += count;
            frames(false, onFrame);
        }
    }

    /** On EOF or timeout, recovers complete frames after a truncated candidate. */
    public void finish(Consumer<byte[]> onFrame) {
        frames(true, onFrame);
    }

    private void append(byte[] bytes, int offset, int count) {
        if (first == limit) {
            first = limit = 0;
        }
        if (buffer.length - limit < count) {
            int held = limit - first;
            if (held + count > buffer.length) {
                byte[] larger = new byte[Math.min(MAX_BUFFER,
                        Math.max(held + count, buffer.length * 2))];
                System.arraycopy(buffer, first, larger, 0, held);
                buffer = larger;
            } else {
                System.arraycopy(buffer, first, buffer, 0, held);
            }
            first = 0;
            limit = held;
        }
        System.arraycopy(bytes, offset, buffer, limit, count);
        limit += count;
    }

    private void frames(boolean finalRead, Consumer<byte[]> onFrame) {
        while (true) {
            int start = first;
            while (start <= limit - START.length && !matches(start, START)) {
                start++;
            }
            if (start > limit - START.length) {
                first = finalRead ? limit : Math.max(first, limit - (START.length - 1));
                return;
            }
            first = start;
            int payloadStart = start + PAYLOAD_OFFSET;
            if (limit < payloadStart) {
                if (finalRead) {
                    first = limit;
                }
                return;
            }

            boolean jpeg = buffer[start + START.length + 1] == 0;
            int sizeOffset = start + START.length + 4;
            int size = (buffer[sizeOffset] & 0xff)
                    | ((buffer[sizeOffset + 1] & 0xff) << 8)
                    | ((buffer[sizeOffset + 2] & 0xff) << 16)
                    | ((buffer[sizeOffset + 3] & 0xff) << 24);
            // The wire size is unsigned; a negative int is always over the limit.
            if (size < 0 || size > MAX_PAYLOAD || (jpeg && size < 4)) {
                first += START.length;
                continue;
            }
            if (jpeg && limit >= payloadStart + 2
                    && (buffer[payloadStart] != (byte) 0xff
                    || buffer[payloadStart + 1] != (byte) 0xd8)) {
                first += START.length;
                continue;
            }

            int payloadEnd = payloadStart + size;
            int frameEnd = payloadEnd + END.length;
            if (limit < frameEnd) {
                if (!finalRead) {
                    // A start marker inside this candidate may be real payload data.
                    return;
                }
                first += START.length;
                continue;
            }
            if (!matches(payloadEnd, END)) {
                first += START.length;
                continue;
            }

            first = frameEnd;
            if (jpeg) {
                // Unmask using the wire size before removing padding.
                buffer[payloadStart + size / 2] ^= (byte) 0xff;
                int imageEnd = payloadEnd;
                while (imageEnd > payloadStart && buffer[imageEnd - 1] == 0) {
                    imageEnd--;
                }
                if (imageEnd >= payloadStart + 4 && buffer[imageEnd - 2] == (byte) 0xff
                        && buffer[imageEnd - 1] == (byte) 0xd9) {
                    onFrame.accept(Arrays.copyOfRange(buffer, payloadStart, imageEnd));
                }
            }
        }
    }

    private boolean matches(int offset, byte[] marker) {
        for (int i = 0; i < marker.length; i++) {
            if (buffer[offset + i] != marker[i]) {
                return false;
            }
        }
        return true;
    }
}
