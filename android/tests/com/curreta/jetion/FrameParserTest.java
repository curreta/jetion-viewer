package com.curreta.jetion;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Standalone checks; run com.curreta.jetion.FrameParserTest with a JDK. */
public final class FrameParserTest {
    private static final byte[] SOI = {(byte) 0xff, (byte) 0xd8};
    private static final byte[] EOI = {(byte) 0xff, (byte) 0xd9};
    private static final byte[] MINIMAL = join(SOI, EOI);
    private static final byte[] JPEG = join(SOI, ascii("image"), EOI);
    private static final int MAX_PAYLOAD = 8 * 1024 * 1024;

    public static void main(String[] args) {
        fragmentedAndCoalescedFrames();
        markersInsidePayload();
        invalidHeadersAndTrailer();
        rejectedJpegs();
        unmaskBeforeTrimming();
        sizeLimitAndLargeAppend();
        largeJunkWithSplitStart();
        eofRecovery();
        System.out.println("FrameParser: 8 parity checks passed");
    }

    private static void fragmentedAndCoalescedFrames() {
        byte[] other = join(SOI, ascii("second"), EOI);
        byte[] wire = join(ascii("junkBoundary"), frame(JPEG, 0),
                frame(frame(MINIMAL, 0), 1), frame(other, 0));
        Check check = new Check();
        byte[] reused = new byte[16];
        Arrays.fill(reused, (byte) 'x');
        for (byte value : wire) {
            reused[0] = value;
            check.parser.feed(reused, 1, check.frames::add);
        }
        check.expect(JPEG, other);
        check.finish();
        check.expect();
        check.feed(wire);
        check.expect(JPEG, other);
    }

    private static void markersInsidePayload() {
        byte[] outer = join(SOI, frame(JPEG, 0), ascii("BoundaryE"), new byte[512], EOI);
        byte[] wire = frame(outer, 0);
        Check check = new Check();
        int split = wire.length / 2;
        check.parser.feed(wire, split, check.frames::add);
        check.expect();
        check.feed(Arrays.copyOfRange(wire, split, wire.length));
        check.expect(outer);
    }

    private static void invalidHeadersAndTrailer() {
        Check check = new Check();
        byte[] truncated = frame(JPEG, 0);
        truncated = Arrays.copyOf(truncated, truncated.length - 4);
        check.feed(join(header(0xffffffff, 0), header(MAX_PAYLOAD + 1, 1),
                header(3, 0), truncated, frame(JPEG, 0)));
        check.expect(JPEG);
    }

    private static void rejectedJpegs() {
        Check check = new Check();
        // Reject the bad SOI without waiting for the claimed length.
        check.feed(join(header(4096, 0), ascii("NO"), frame(JPEG, 0)));
        check.expect(JPEG);
        check.feed(join(frame(join(SOI, ascii("no EOI"), new byte[2]), 0),
                frame(join(JPEG, new byte[] {0, 1, 0}), 0), frame(MINIMAL, 0)));
        check.expect(MINIMAL);
    }

    private static void unmaskBeforeTrimming() {
        Check check = new Check();
        check.feed(join(frame(MINIMAL, 0), frame(join(MINIMAL, new byte[1]), 0),
                frame(join(MINIMAL, new byte[7]), 0), frame(join(JPEG, new byte[17]), 0)));
        check.expect(MINIMAL, MINIMAL, MINIMAL, JPEG);
    }

    private static void sizeLimitAndLargeAppend() {
        byte[] maximum = new byte[MAX_PAYLOAD];
        System.arraycopy(SOI, 0, maximum, 0, SOI.length);
        System.arraycopy(EOI, 0, maximum, maximum.length - EOI.length, EOI.length);
        byte[] wire = join(frame(maximum, 0), frame(MINIMAL, 0));
        Check check = new Check();
        int split = 73;
        check.parser.feed(wire, split, check.frames::add);
        check.expect();
        check.feed(Arrays.copyOfRange(wire, split, wire.length));
        check.expect(maximum, MINIMAL);
    }

    private static void largeJunkWithSplitStart() {
        Check check = new Check();
        check.feed(join(new byte[2 * 64 * 1024], ascii("Bound")));
        check.expect();
        byte[] wire = frame(JPEG, 0);
        check.feed(Arrays.copyOfRange(wire, 5, wire.length));
        check.expect(JPEG);
    }

    private static void eofRecovery() {
        Check check = new Check();
        check.feed(join(header(4096, 0), SOI, ascii("truncated"), frame(JPEG, 0),
                frame(MINIMAL, 0), ascii("BoundaryS")));
        check.expect();
        check.finish();
        check.expect(JPEG, MINIMAL);
        check.finish();
        check.expect();
        check.feed(frame(MINIMAL, 0));
        check.expect(MINIMAL);
    }

    private static byte[] header(int size, int kind) {
        byte[] header = new byte[32];
        header[0] = 0x10;
        header[1] = (byte) kind;
        header[2] = 0x2a;
        for (int i = 0; i < 4; i++) {
            header[4 + i] = (byte) (size >>> (8 * i));
        }
        return join(ascii("BoundaryS"), header);
    }

    private static byte[] frame(byte[] payload, int kind) {
        byte[] encoded = payload.clone();
        if (kind == 0) {
            encoded[encoded.length / 2] ^= (byte) 0xff;
        }
        return join(header(encoded.length, kind), encoded, ascii("BoundaryE"));
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] join(byte[]... parts) {
        int size = 0;
        for (byte[] part : parts) {
            size += part.length;
        }
        byte[] joined = new byte[size];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, joined, offset, part.length);
            offset += part.length;
        }
        return joined;
    }

    private static final class Check {
        final FrameParser parser = new FrameParser();
        final List<byte[]> frames = new ArrayList<>();

        void feed(byte[] bytes) {
            parser.feed(bytes, bytes.length, frames::add);
        }

        void finish() {
            parser.finish(frames::add);
        }

        void expect(byte[]... expected) {
            if (frames.size() != expected.length) {
                throw new AssertionError("Expected " + expected.length + " frames, got " + frames.size());
            }
            for (int i = 0; i < expected.length; i++) {
                if (!Arrays.equals(expected[i], frames.get(i))) {
                    throw new AssertionError("Frame " + i + " differs");
                }
            }
            frames.clear();
        }
    }
}
