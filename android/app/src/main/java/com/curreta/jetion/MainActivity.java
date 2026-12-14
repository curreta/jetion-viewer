package com.curreta.jetion;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String TAG = "Jetion-viewer";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Executor SNAPSHOTS = Executors.newSingleThreadExecutor();

    // Saves can outlive the activity during rotation. These fields are main-thread only.
    private static boolean saving;
    private static int saveResult;
    private static Recording recording;
    private static int videoResult;
    private static WeakReference<MainActivity> visible = new WeakReference<>(null);

    private enum State { CONNECTING, LIVE, UNREACHABLE, LOST }

    private record Frame(Bitmap bitmap, byte[] jpeg) {}

    private final Object frameLock = new Object();
    private final Object recordingOwner = new Object();
    private final Runnable presentFrame = this::presentLatestFrame;
    // Guarded by frameLock. Only the newest unpresented frame is kept.
    private Attempt active;
    private Frame pending;
    private boolean framePosted;

    // Main thread only. Updated in the same turn as the preview.
    private Bitmap displayedBitmap;
    private byte[] displayedJpeg;
    private State state = State.CONNECTING;
    private boolean returningFromWifi;
    private ImageView feed;
    private TextView status;
    private View statusDot;
    private ProgressBar progress;
    private LinearLayout help;
    private Button snapshot;
    private Button recordButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindow();
        buildScreen();
        renderState();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = new WeakReference<>(this);
        returningFromWifi = false;
        connect();
        showSaveResult();
        showVideoResult();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (returningFromWifi) {
            // Some devices return from Settings without stopping this activity.
            returningFromWifi = false;
            connect();
        }
    }

    @Override
    protected void onPause() {
        finishOwnedRecording();
        updateRecording();
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (visible.get() == this) {
            visible.clear();
        }
        disconnect();
        super.onStop();
    }

    @SuppressWarnings("deprecation") // Edge-to-edge fallback for API 29.
    private void configureWindow() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attrs);
        }
    }

    private void buildScreen() {
        Configuration config = getResources().getConfiguration();
        boolean rail = config.orientation == Configuration.ORIENTATION_LANDSCAPE
                && config.screenWidthDp >= 480;
        int gap = dp(12);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(rail ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        root.setBackgroundColor(color(R.color.viewer_background));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = safeInsets(insets);
            view.setPadding(safe.left + gap, safe.top + gap, safe.right + gap, safe.bottom + gap);
            return insets;
        });

        TextView title = text(20, R.color.viewer_text);
        title.setText(R.string.viewer_title);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setAccessibilityHeading(true);
        if (!rail) {
            LinearLayout.LayoutParams titleParams = wrap();
            titleParams.setMarginStart(dp(4));
            titleParams.bottomMargin = gap;
            root.addView(title, titleParams);
        }

        feed = new ImageView(this);
        feed.setScaleType(ImageView.ScaleType.FIT_CENTER);
        feed.setBackground(shape(R.color.viewer_feed, 12));
        feed.setClipToOutline(true);
        feed.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (rail) {
            root.addView(feed, new LinearLayout.LayoutParams(0, match(), 1));
        } else {
            root.addView(feed, new LinearLayout.LayoutParams(match(), 0, 1));
        }

        ScrollView panel = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                if (!rail && MeasureSpec.getMode(heightSpec) == MeasureSpec.AT_MOST) {
                    // Keep the preview usable when larger text makes the controls taller.
                    heightSpec = MeasureSpec.makeMeasureSpec(
                            MeasureSpec.getSize(heightSpec) * 2 / 3, MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        panel.setFillViewport(rail);
        LinearLayout.LayoutParams panelParams;
        if (rail) {
            int railDp = Math.min(config.screenWidthDp / 2 - 12,
                    config.fontScale > 1.3f ? 280 : 224);
            panelParams = new LinearLayout.LayoutParams(dp(railDp), match());
            panelParams.setMarginStart(gap);
        } else {
            panelParams = new LinearLayout.LayoutParams(match(), LinearLayout.LayoutParams.WRAP_CONTENT);
            panelParams.topMargin = gap;
        }
        root.addView(panel, panelParams);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        if (rail) {
            controls.setGravity(Gravity.CENTER_VERTICAL);
        }
        controls.setPadding(dp(4), 0, dp(4), 0);
        panel.addView(controls);
        if (rail) {
            LinearLayout.LayoutParams titleParams = wrap();
            titleParams.bottomMargin = gap;
            controls.addView(title, titleParams);
        }

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams statusParams = wrap();
        statusParams.bottomMargin = dp(8);
        controls.addView(statusRow, statusParams);

        android.widget.FrameLayout indicator = new android.widget.FrameLayout(this);
        indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        LinearLayout.LayoutParams indicatorParams = new LinearLayout.LayoutParams(dp(16), dp(16));
        indicatorParams.setMarginEnd(dp(6));
        statusRow.addView(indicator, indicatorParams);
        statusDot = new View(this);
        indicator.addView(statusDot, new android.widget.FrameLayout.LayoutParams(dp(8), dp(8),
                Gravity.CENTER));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        progress.setIndeterminateTintList(ColorStateList.valueOf(color(R.color.viewer_accent)));
        indicator.addView(progress, new android.widget.FrameLayout.LayoutParams(match(), match()));

        status = text(14, R.color.viewer_text);
        status.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusRow.addView(status, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        help = new LinearLayout(this);
        help.setOrientation(LinearLayout.VERTICAL);
        TextView instruction = text(14, R.color.viewer_muted);
        instruction.setText(R.string.wifi_help);
        help.addView(instruction, wrap());
        LinearLayout actions = new LinearLayout(this);
        boolean stack = rail || config.screenWidthDp < 320 || config.fontScale > 1.3f;
        actions.setOrientation(stack ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionParams = wrap();
        actionParams.topMargin = dp(8);
        help.addView(actions, actionParams);
        Button retry = button(R.string.retry, false);
        Button wifi = button(R.string.wifi_settings, false);
        retry.setOnClickListener(view -> connect());
        wifi.setOnClickListener(view -> openWifiSettings());
        if (stack) {
            actions.addView(retry, wrap());
            LinearLayout.LayoutParams wifiParams = wrap();
            wifiParams.topMargin = dp(6);
            actions.addView(wifi, wifiParams);
        } else {
            LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            retryParams.setMarginEnd(dp(8));
            actions.addView(retry, retryParams);
            actions.addView(wifi, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        }
        LinearLayout.LayoutParams helpParams = wrap();
        helpParams.bottomMargin = dp(8);
        controls.addView(help, helpParams);

        snapshot = button(R.string.snapshot, true);
        snapshot.setOnClickListener(view -> saveSnapshot());
        recordButton = button(R.string.record, false);
        recordButton.setOnClickListener(view -> toggleRecording());
        LinearLayout capture = new LinearLayout(this);
        capture.setOrientation(stack ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        controls.addView(capture, wrap());
        if (stack) {
            capture.addView(snapshot, wrap());
            LinearLayout.LayoutParams recordParams = wrap();
            recordParams.topMargin = dp(6);
            capture.addView(recordButton, recordParams);
        } else {
            LinearLayout.LayoutParams snapshotParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            snapshotParams.setMarginEnd(dp(8));
            capture.addView(snapshot, snapshotParams);
            capture.addView(recordButton, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        }
        setContentView(root);
        root.requestApplyInsets();
    }

    @SuppressWarnings("deprecation") // The typed Insets API starts at 30.
    private static Insets safeInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            return insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        }
        Insets bars = insets.getStableInsets();
        if (insets.getDisplayCutout() == null) {
            return bars;
        }
        var cutout = insets.getDisplayCutout();
        return Insets.max(bars, Insets.of(cutout.getSafeInsetLeft(), cutout.getSafeInsetTop(),
                cutout.getSafeInsetRight(), cutout.getSafeInsetBottom()));
    }

    private TextView text(int size, int tint) {
        TextView view = new TextView(this);
        view.setTextSize(size);
        view.setTextColor(color(tint));
        return view;
    }

    private Button button(int label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setLetterSpacing(0);
        button.setMinimumHeight(dp(48));
        button.setMinHeight(dp(48));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        button.setStateListAnimator(null);
        button.setBackgroundResource(primary ? R.drawable.button_primary : R.drawable.button_secondary);
        button.setTextColor(getColorStateList(primary ? R.color.snapshot_text : R.color.action_text));
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int color(int res) {
        return getColor(res);
    }

    private GradientDrawable shape(int fill, int radius) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(color(fill));
        result.setCornerRadius(dp(radius));
        return result;
    }

    private static int match() {
        return LinearLayout.LayoutParams.MATCH_PARENT;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(match(), LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private void openWifiSettings() {
        try {
            returningFromWifi = true;
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        } catch (ActivityNotFoundException | SecurityException failure) {
            returningFromWifi = false;
            Toast.makeText(this, R.string.wifi_settings_error, Toast.LENGTH_LONG).show();
        }
    }

    private final class Attempt implements CameraSession.Listener {
        private final CameraSession session = new CameraSession(
                getApplicationContext(), BuildConfig.CAMERA_HOST, this);

        @Override
        public void onFrame(Bitmap bitmap, byte[] jpeg) {
            synchronized (frameLock) {
                if (active != this) {
                    bitmap.recycle();
                    return;
                }
                dropPendingFrame();
                pending = new Frame(bitmap, jpeg);
                if (!framePosted) {
                    framePosted = true;
                    MAIN.postDelayed(presentFrame, 16);
                }
            }
        }

        @Override
        public void onEnded() {
            MAIN.post(() -> connectionEnded(this));
        }
    }

    private void connect() {
        disconnect();
        state = State.CONNECTING;
        renderState();
        Attempt next = new Attempt();
        synchronized (frameLock) {
            active = next;
        }
        next.session.start();
    }

    private void disconnect() {
        finishOwnedRecording();
        Attempt previous;
        synchronized (frameLock) {
            previous = active;
            active = null;
            MAIN.removeCallbacks(presentFrame);
            framePosted = false;
            dropPendingFrame();
        }
        if (previous != null) {
            previous.session.close();
        }
        feed.setImageDrawable(null);
        displayedBitmap = null;
        displayedJpeg = null;
    }

    private void dropPendingFrame() {
        // These bitmaps have never reached the ImageView; displayed ones must not be recycled here.
        if (pending != null) {
            pending.bitmap().recycle();
            pending = null;
        }
    }

    private void presentLatestFrame() {
        Frame frame;
        synchronized (frameLock) {
            frame = pending;
            pending = null;
            framePosted = false;
        }
        if (frame == null) {
            return;
        }
        feed.setImageBitmap(frame.bitmap());
        displayedBitmap = frame.bitmap();
        displayedJpeg = frame.jpeg();
        if (isRecordingHere()) {
            recording.recorder.offer(displayedBitmap);
        }
        if (state != State.LIVE) {
            state = State.LIVE;
            renderState();
        }
    }

    private void connectionEnded(Attempt ended) {
        synchronized (frameLock) {
            if (active != ended) {
                return;
            }
        }
        boolean wasLive = state == State.LIVE;
        disconnect();
        state = wasLive ? State.LOST : State.UNREACHABLE;
        renderState();
    }

    private void renderState() {
        boolean connecting = state == State.CONNECTING;
        progress.setVisibility(connecting ? View.VISIBLE : View.GONE);
        statusDot.setVisibility(connecting ? View.GONE : View.VISIBLE);
        help.setVisibility(state == State.UNREACHABLE || state == State.LOST ? View.VISIBLE : View.GONE);
        updateRecording();
        updateSnapshot();
    }

    private static final class Recording implements VideoRecorder.Listener {
        // An opaque token identifies which preview owns the recording without retaining an Activity.
        private final Object owner;
        private VideoRecorder recorder;
        private boolean finishing;

        Recording(Object owner) {
            this.owner = owner;
        }

        @Override
        public void onFinished(boolean saved) {
            MAIN.post(() -> {
                if (recording != this) {
                    return;
                }
                recording = null;
                videoResult = saved ? R.string.video_saved : R.string.video_failed;
                MainActivity foreground = visible.get();
                if (foreground != null) {
                    foreground.updateRecording();
                    foreground.showVideoResult();
                }
            });
        }
    }

    private boolean isRecordingHere() {
        return recording != null && recording.owner == recordingOwner && !recording.finishing;
    }

    private void toggleRecording() {
        if (isRecordingHere()) {
            finishOwnedRecording();
        } else if (recording == null && state == State.LIVE && displayedBitmap != null) {
            Recording next = new Recording(recordingOwner);
            try {
                next.recorder = VideoRecorder.start(getApplicationContext(), displayedBitmap, next);
                recording = next;
            } catch (RuntimeException failure) {
                Log.w(TAG, "Could not start recording", failure);
                videoResult = R.string.video_failed;
                showVideoResult();
            }
        }
        updateRecording();
    }

    private void finishOwnedRecording() {
        if (isRecordingHere()) {
            recording.finishing = true;
            recording.recorder.finish();
        }
    }

    private void updateRecording() {
        boolean recordingHere = isRecordingHere();
        int statusLabel = switch (state) {
            case CONNECTING -> R.string.connecting;
            case LIVE -> recordingHere ? R.string.recording : R.string.live;
            case UNREACHABLE -> R.string.unreachable;
            case LOST -> R.string.connection_lost;
        };
        if (!status.getText().equals(getText(statusLabel))) {
            status.setText(statusLabel);
            statusDot.setBackground(shape(state == State.LIVE && !recordingHere
                    ? R.color.viewer_live : R.color.viewer_warning, 4));
        }
        int buttonLabel = recordingHere ? R.string.stop
                : recording != null && recording.finishing ? R.string.saving : R.string.record;
        if (!recordButton.getText().equals(getText(buttonLabel))) {
            recordButton.setText(buttonLabel);
        }
        recordButton.setEnabled(recordingHere
                || (recording == null && state == State.LIVE && displayedBitmap != null));
    }

    private void showVideoResult() {
        if (videoResult != 0) {
            Toast.makeText(this, videoResult, Toast.LENGTH_LONG).show();
            videoResult = 0;
        }
    }

    private void updateSnapshot() {
        snapshot.setText(saving ? R.string.saving : R.string.snapshot);
        snapshot.setEnabled(state == State.LIVE && displayedJpeg != null && !saving);
    }

    private void saveSnapshot() {
        if (state != State.LIVE || displayedJpeg == null || saving) {
            return;
        }
        byte[] jpeg = displayedJpeg;
        ContentResolver resolver = getApplicationContext().getContentResolver();
        saving = true;
        updateSnapshot();
        SNAPSHOTS.execute(() -> {
            int result = writeSnapshot(resolver, jpeg) ? R.string.snapshot_saved : R.string.snapshot_failed;
            MAIN.post(() -> {
                saving = false;
                saveResult = result;
                MainActivity foreground = visible.get();
                if (foreground != null) {
                    foreground.updateSnapshot();
                    foreground.showSaveResult();
                }
            });
        });
    }

    private void showSaveResult() {
        if (saveResult != 0) {
            Toast.makeText(this, saveResult, Toast.LENGTH_LONG).show();
            saveResult = 0;
        }
    }

    private static boolean writeSnapshot(ContentResolver resolver, byte[] jpeg) {
        String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "Jetion-" + timestamp + ".jpg");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Jetion");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        Uri item = null;
        boolean published = false;
        try {
            item = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    values);
            if (item == null) {
                throw new IOException("Could not create gallery entry");
            }
            try (OutputStream output = resolver.openOutputStream(item, "w")) {
                if (output == null) {
                    throw new IOException("Could not open gallery entry");
                }
                output.write(jpeg);
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(item, values, null, null) != 1) {
                throw new IOException("Could not publish gallery entry");
            }
            published = true;
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "Snapshot save failed", failure);
        } finally {
            if (!published && item != null) {
                try {
                    resolver.delete(item, null, null);
                } catch (RuntimeException failure) {
                    Log.w(TAG, "Could not remove incomplete snapshot", failure);
                }
            }
        }
        return published;
    }
}
