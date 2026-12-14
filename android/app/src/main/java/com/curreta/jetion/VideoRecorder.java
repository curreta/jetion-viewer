package com.curreta.jetion;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Encodes displayed bitmaps without taking ownership of them. */
final class VideoRecorder {
    interface Listener {
        void onFinished(boolean saved);
    }

    private static final String TAG = "VideoRecorder";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int FPS = 20;
    private static final long FRAME_INTERVAL_NS = TimeUnit.SECONDS.toNanos(1) / FPS;
    private static final long EOS_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);
    private static final int[][] SIZE_CAPS = {{1280, 720}, {854, 480}, {640, 360}, {426, 240}};

    private record Frame(Bitmap bitmap, long timeNs) {}

    private final Context context;
    private final Listener listener;
    private final Object lock = new Object();
    private Frame first;
    private Frame pending;
    private boolean finishing;
    private long finishNs;

    private VideoRecorder(Context context, Bitmap firstFrame, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        first = new Frame(firstFrame, System.nanoTime());
    }

    static VideoRecorder start(Context context, Bitmap firstFrame, Listener listener) {
        VideoRecorder recorder = new VideoRecorder(context, firstFrame, listener);
        new Thread(recorder::run, TAG).start();
        return recorder;
    }

    void offer(Bitmap bitmap) {
        synchronized (lock) {
            if (!finishing) {
                pending = new Frame(bitmap, System.nanoTime());
                lock.notifyAll();
            }
        }
    }

    void finish() {
        synchronized (lock) {
            if (finishing) {
                return;
            }
            finishNs = System.nanoTime();
            finishing = true;
            lock.notifyAll();
        }
    }

    private Frame nextFrame(long lastDrawNs) throws InterruptedException {
        synchronized (lock) {
            while (true) {
                if (pending == null) {
                    if (finishing) {
                        return null;
                    }
                    lock.wait();
                    continue;
                }
                long remainingNs = FRAME_INTERVAL_NS - (System.nanoTime() - lastDrawNs);
                if (remainingNs <= 0) {
                    Frame frame = pending;
                    pending = null;
                    return frame;
                }
                TimeUnit.NANOSECONDS.timedWait(lock, remainingNs);
            }
        }
    }

    private void run() {
        boolean saved = false;
        try {
            save();
            saved = true;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "Recording interrupted", error);
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Recording failed", error);
        } finally {
            synchronized (lock) {
                finishing = true;
                pending = null;
            }
            first = null;
            listener.onFinished(saved);
        }
    }

    private void save() throws IOException, InterruptedException {
        ContentResolver resolver = context.getContentResolver();
        Uri uri = null;
        boolean published = false;
        try {
            boolean finalized = false;
            try (Encoding encoding = openEncoder(first.bitmap())) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME, "Jetion-" + UUID.randomUUID() + ".mp4");
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Jetion");
                values.put(MediaStore.Video.Media.IS_PENDING, 1);
                uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IOException("Cannot create pending video");
                }
                try (ParcelFileDescriptor file = resolver.openFileDescriptor(uri, "rw")) {
                    if (file == null) {
                        throw new IOException("Cannot open pending video");
                    }
                    MediaMuxer muxer = new MediaMuxer(file.getFileDescriptor(),
                            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                    try {
                        Output output = new Output(encoding.codec, muxer);
                        try {
                            encode(encoding, output);
                        } finally {
                            // Stop explicitly even on failure so release can still free the muxer
                            // if native stop throws (for example, when no samples were written).
                            if (output.started) {
                                muxer.stop();
                            }
                        }
                    } finally {
                        muxer.release();
                    }
                }
                finalized = true;
            } catch (RuntimeException | Error error) {
                // Once the MP4 and descriptor are closed, only encoder teardown can fail here.
                if (!finalized) {
                    throw error;
                }
                Log.w(TAG, "Cannot release video encoder after finalizing video", error);
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Video.Media.IS_PENDING, 0);
            if (resolver.update(uri, ready, null, null) != 1) {
                throw new IOException("Cannot publish video");
            }
            published = true;
        } finally {
            if (uri != null && !published) {
                try {
                    if (resolver.delete(uri, null, null) != 1) {
                        Log.w(TAG, "Pending video was not deleted");
                    }
                } catch (RuntimeException error) {
                    Log.w(TAG, "Cannot delete pending video", error);
                }
            }
        }
    }

    private void encode(Encoding encoding, Output output)
            throws IOException, InterruptedException {
        Frame frame = first;
        first = null;
        long originNs = frame.timeNs();
        long lastUs = -1;
        do {
            output.drain(false);
            long timestampUs = Math.max(lastUs + 1,
                    TimeUnit.NANOSECONDS.toMicros(frame.timeNs() - originNs));
            long drawNs = System.nanoTime();
            encoding.input.draw(frame.bitmap(), TimeUnit.MICROSECONDS.toNanos(timestampUs));
            lastUs = timestampUs;
            output.drain(false);
            frame = null;
            frame = nextFrame(drawNs);
        } while (frame != null);
        long stopUs;
        synchronized (lock) {
            stopUs = TimeUnit.NANOSECONDS.toMicros(finishNs - originNs);
        }
        encoding.codec.signalEndOfInputStream();
        output.drain(true);
        output.endTrack(stopUs);
    }

    private static Encoding openEncoder(Bitmap frame) throws IOException {
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        Exception lastFailure = null;
        for (int[] cap : SIZE_CAPS) {
            int maxWidth = frame.getWidth() >= frame.getHeight() ? cap[0] : cap[1];
            int maxHeight = frame.getWidth() >= frame.getHeight() ? cap[1] : cap[0];
            double scale = Math.min(1, Math.min((double) maxWidth / frame.getWidth(),
                    (double) maxHeight / frame.getHeight()));
            for (MediaCodecInfo codec : codecs) {
                if (!codec.isEncoder() || codec.isAlias()) {
                    continue;
                }
                MediaCodecInfo.CodecCapabilities capabilities;
                try {
                    capabilities = codec.getCapabilitiesForType(MIME);
                } catch (IllegalArgumentException unsupportedType) {
                    continue;
                }
                boolean surfaceInput = false;
                for (int color : capabilities.colorFormats) {
                    if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                        surfaceInput = true;
                        break;
                    }
                }
                if (!surfaceInput) {
                    continue;
                }
                MediaCodecInfo.VideoCapabilities video = capabilities.getVideoCapabilities();
                int width = alignedSize(frame.getWidth() * scale, video.getWidthAlignment(),
                        video.getSupportedWidths().getLower(), maxWidth);
                int height = alignedSize(frame.getHeight() * scale, video.getHeightAlignment(),
                        video.getSupportedHeights().getLower(), maxHeight);
                if (width > maxWidth || height > maxHeight
                        || !video.areSizeAndRateSupported(width, height, FPS)) {
                    continue;
                }
                MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE,
                        video.getBitrateRange().clamp(Math.max(500_000, width * height * 4)));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                try {
                    return new Encoding(codec.getName(), format, width, height);
                } catch (IOException | RuntimeException error) {
                    lastFailure = error;
                }
            }
        }
        throw new IOException("No usable H.264 surface encoder", lastFailure);
    }

    private static int alignedSize(double target, int alignment, int minimum, int cap) {
        int nearest = (int) Math.round(target / alignment) * alignment;
        int lower = (minimum + alignment - 1) / alignment * alignment;
        return Math.max(lower, Math.min(nearest, cap / alignment * alignment));
    }

    private static final class Encoding implements AutoCloseable {
        final MediaCodec codec;
        private Surface surface;
        private EncoderInput input;

        Encoding(String name, MediaFormat format, int width, int height) throws IOException {
            codec = MediaCodec.createByCodecName(name);
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                surface = codec.createInputSurface();
                codec.start();
                input = new EncoderInput(surface, width, height);
            } catch (RuntimeException | Error error) {
                try {
                    close();
                } catch (RuntimeException | Error cleanup) {
                    error.addSuppressed(cleanup);
                }
                throw error;
            }
        }

        @Override
        public void close() {
            try {
                if (input != null) {
                    input.close();
                }
            } finally {
                try {
                    if (surface != null) {
                        surface.release();
                    }
                } finally {
                    codec.release();
                }
            }
        }
    }

    private static final class Output {
        private final MediaCodec codec;
        private final MediaMuxer muxer;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private int track = -1;
        private boolean started;
        private long firstUs;
        private long lastUs = -1;
        private long samples;

        Output(MediaCodec codec, MediaMuxer muxer) {
            this.codec = codec;
            this.muxer = muxer;
        }

        void drain(boolean finishing) throws IOException {
            long startedNs = System.nanoTime();
            for (int polled = 0; finishing || polled < 64; polled++) {
                long remainingNs = EOS_TIMEOUT_NS - (System.nanoTime() - startedNs);
                if (finishing && remainingNs <= 0) {
                    throw new IOException("Timed out waiting for encoder EOS");
                }
                int index = codec.dequeueOutputBuffer(info,
                        finishing ? Math.min(10_000, TimeUnit.NANOSECONDS.toMicros(remainingNs)) : 0);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!finishing) {
                        return;
                    }
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (track >= 0) {
                        throw new IOException("Encoder changed output format twice");
                    }
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    started = true;
                } else if (index >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            write(index);
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false);
                    }
                    if (eos) {
                        if (!finishing) {
                            throw new IOException("Unexpected encoder EOS");
                        }
                        return;
                    }
                }
            }
        }

        void endTrack(long stopUs) throws IOException {
            if (samples < 2 || lastUs < 1_000) {
                throw new IOException("Recording is too short");
            }
            // MP4 uses an explicit empty EOS sample to set the last frame's duration.
            // Use the same zero as the written samples, with one frame as the minimum tail.
            long endUs = Math.max(stopUs - firstUs,
                    lastUs + TimeUnit.NANOSECONDS.toMicros(FRAME_INTERVAL_NS));
            info.set(0, 0, endUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            muxer.writeSampleData(track, ByteBuffer.allocateDirect(0), info);
        }

        private void write(int index) throws IOException {
            ByteBuffer buffer = codec.getOutputBuffer(index);
            if (track < 0 || buffer == null || info.offset < 0
                    || info.size > buffer.capacity() - info.offset) {
                throw new IOException("Invalid encoded video sample");
            }
            if (samples == 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) {
                    throw new IOException("Video does not start with a key frame");
                }
                firstUs = info.presentationTimeUs;
            }
            long timestampUs = info.presentationTimeUs - firstUs;
            if (timestampUs <= lastUs) {
                throw new IOException("Non-increasing video timestamp");
            }
            buffer.limit(info.offset + info.size);
            buffer.position(info.offset);
            info.presentationTimeUs = timestampUs;
            info.flags &= ~MediaCodec.BUFFER_FLAG_END_OF_STREAM;
            muxer.writeSampleData(track, buffer, info);
            lastUs = timestampUs;
            samples++;
        }
    }
}
