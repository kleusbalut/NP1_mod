package jp.np1.platerecorder;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.hardware.Camera;
import android.location.*;
import android.os.*;
import android.view.*;
import android.widget.*;

import java.util.*;
import java.util.concurrent.*;

@SuppressWarnings("deprecation")
public class CaptureActivity extends Screen
        implements TextureView.SurfaceTextureListener, LocationListener {
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    final Tracker tracker = new Tracker();
    FrameLayout stage, viewport;
    TextureView preview;
    Overlay overlay;
    TextView state, zoomLabel, debug, heading, destination;
    LinearLayout cards;
    Camera camera;
    PlateEngine engine;
    int width = 1280, height = 720, trackedGeneration = -1;
    volatile int generation;
    boolean resumed, busy, requested, paused, debugOn;
    float zoom = 1;
    long rateAt, analysisAt, frames, analyses, lastRefresh, processedFrames;
    float fps, analysisFps;
    Location fix;
    float pinchStartSpan, pinchStartZoom;
    int firstFinger = -1, secondFinger = -1;
    Bitmap captureBuffer, cropBuffer;

    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        immersive();
        LinearLayout split = line();
        root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        stage = new FrameLayout(this);
        stage.setBackgroundColor(0xff070f12);
        weight(split, stage, .63f);
        viewport = new FrameLayout(this);
        stage.addView(viewport, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        viewport.addView(preview, -1, -1);
        overlay = new Overlay(this);
        viewport.addView(overlay, -1, -1);
        state = tag("カメラ準備中", Gravity.TOP | Gravity.LEFT);
        zoomLabel = tag("1.0×", Gravity.BOTTOM | Gravity.RIGHT);
        state.setTextColor(MINT);
        zoomLabel.setContentDescription("ズーム倍率・タップで1倍");
        debug = tag("", Gravity.BOTTOM | Gravity.LEFT);
        debug.setTypeface(Typeface.MONOSPACE);
        debug.setVisibility(View.GONE);
        state.setOnClickListener(
                v -> {
                    if (!allowed(Manifest.permission.CAMERA)) {
                        permissions();
                        return;
                    }
                    if (camera == null && !paused) {
                        startCamera();
                        return;
                    }
                    paused = !paused;
                    if (paused) {
                        closeCamera();
                        state.setText("▶  認識を再開");
                    } else startCamera();
                });
        zoomLabel.setOnClickListener(v -> zoomTo(1));
        viewport.setOnTouchListener(this::pinch);
        stage.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (r - l != or - ol || b - t != ob - ot) fit();
                });
        LinearLayout rail = column();
        pad(rail, 12, 10);
        weight(split, rail, .37f);
        railNav(rail, false);
        heading = railHeading(rail, "検出履歴");
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        rail.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        cards = column();
        scroll.addView(cards);
        LinearLayout footer = line();
        pad(footer, 10, 0);
        footer.setBackground(shape(0xff1b302f, 12, 0));
        footer.addView(icon(R.drawable.ic_device, MINT), d(18), d(18));
        destination = label("", 12, INK);
        pad(destination, 8, 0);
        destination.setSingleLine();
        destination.setEllipsize(android.text.TextUtils.TruncateAt.END);
        footer.addView(destination, new LinearLayout.LayoutParams(0, -2, 1));
        footer.addView(icon(R.drawable.ic_chevron, MUTED), d(16), d(16));
        footer.setOnClickListener(v -> openScreen(SettingsActivity.class));
        footer.setContentDescription("送信先を選ぶ");
        LinearLayout.LayoutParams bottom = new LinearLayout.LayoutParams(-1, d(40));
        bottom.topMargin = d(6);
        rail.addView(footer, bottom);
    }

    TextView tag(String s, int gravity) {
        TextView v = label(s, 12, INK);
        pad(v, 12, 7);
        v.setBackground(shape(0xe017262b, 16, 0));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, gravity);
        lp.setMargins(d(12), d(12), d(12), d(12));
        stage.addView(v, lp);
        return v;
    }

    void fit() {
        if (stage.getWidth() == 0 || stage.getHeight() == 0) return;
        float s = Math.max(stage.getWidth() / (float) width, stage.getHeight() / (float) height);
        preview.setLayoutParams(
                new FrameLayout.LayoutParams(
                        Math.round(width * s), Math.round(height * s), Gravity.CENTER));
    }

    boolean pinch(View view, MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_POINTER_DOWN
                && firstFinger < 0
                && event.getPointerCount() == 2) {
            firstFinger = event.getPointerId(0);
            secondFinger = event.getPointerId(1);
            pinchStartSpan =
                    (float)
                            Math.hypot(
                                    event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
            pinchStartZoom = zoom;
        } else if (action == MotionEvent.ACTION_MOVE && firstFinger >= 0 && pinchStartSpan > 0) {
            int a = event.findPointerIndex(firstFinger), b = event.findPointerIndex(secondFinger);
            if (a >= 0 && b >= 0) {
                float span =
                        (float)
                                Math.hypot(
                                        event.getX(a) - event.getX(b),
                                        event.getY(a) - event.getY(b));
                zoomTo(pinchStartZoom * span / pinchStartSpan);
            }
        } else if (action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_UP
                || (action == MotionEvent.ACTION_POINTER_UP
                        && (event.getPointerId(event.getActionIndex()) == firstFinger
                                || event.getPointerId(event.getActionIndex()) == secondFinger))) {
            firstFinger = secondFinger = -1;
        }
        return true;
    }

    void zoomTo(float value) {
        float next = Math.max(1, Math.min(4, value));
        if (Math.abs(next - zoom) < .001f) return;
        zoom = next;
        generation++;
        overlay.show(Collections.emptyList());
        preview.setScaleX(zoom);
        preview.setScaleY(zoom);
        zoomLabel.setText(String.format(Locale.ROOT, "%.1f×", zoom));
    }

    static Rect zoomCrop(int w, int h, float zoom) {
        int cw = Math.max(1, Math.round(w / zoom)), ch = Math.max(1, Math.round(h / zoom));
        int x = (w - cw) / 2, y = (h - ch) / 2;
        return new Rect(x, y, x + cw, y + ch);
    }

    Rect visibleCrop() {
        // The camera texture covers the pane, then the pinch scales it about the same center.
        float ratio = stage.getWidth() / (float) Math.max(1, stage.getHeight());
        int visibleWidth = Math.min(width, Math.round(height * ratio));
        int visibleHeight = Math.min(height, Math.round(width / ratio));
        Rect r = zoomCrop(Math.max(1, visibleWidth), Math.max(1, visibleHeight), zoom);
        r.offset((width - visibleWidth) / 2, (height - visibleHeight) / 2);
        return r;
    }

    boolean allowed(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    void permissions() {
        requested = true;
        requestPermissions(
                new String[] {
                    Manifest.permission.CAMERA,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                },
                1);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (resumed) {
            startCamera();
            locate();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        debugOn = getSharedPreferences("recorder", 0).getBoolean("debug", false);
        debug.setVisibility(debugOn ? View.VISIBLE : View.GONE);
        String selected = RecorderStore.selected(this);
        destination.setText("保存先　この端末");
        for (RecorderStore.Destination d : db.destinations())
            if (d.id.equals(selected)) destination.setText("送信先　" + d.name);

        refresh(false);
        if (!allowed(Manifest.permission.CAMERA) && !requested) permissions();
        else {
            startCamera();
            locate();
        }
        UploadJob.schedule(this);
    }

    void locate() {
        LocationManager lm = getSystemService(LocationManager.class);
        for (String provider : new String[] {"gps", "network"})
            try {
                if (lm.isProviderEnabled(provider))
                    lm.requestLocationUpdates(provider, 2000, 1, this);
            } catch (SecurityException | IllegalArgumentException ignored) {
            }
    }

    public void onLocationChanged(Location l) {
        fix = l;
    }

    public void onStatusChanged(String p, int status, Bundle extras) {}

    public void onProviderEnabled(String p) {}

    public void onProviderDisabled(String p) {}

    @Override
    protected void onPause() {
        resumed = false;
        closeCamera();
        getSystemService(LocationManager.class).removeUpdates(this);
        super.onPause();
    }

    protected void onDestroy() {

        worker.execute(
                () -> {
                    if (engine != null) engine.close();
                    if (captureBuffer != null) captureBuffer.recycle();
                    if (cropBuffer != null) cropBuffer.recycle();
                });
        worker.shutdown();
        super.onDestroy();
    }

    public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) {
        startCamera();
    }

    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) {}

    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        closeCamera();
        return true;
    }

    void startCamera() {
        if (!resumed || paused || camera != null || !preview.isAvailable()) return;
        if (!allowed(Manifest.permission.CAMERA)) {
            state.setText("カメラを許可");
            return;
        }
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            int index = 0;
            for (; index < Camera.getNumberOfCameras(); index++) {
                Camera.getCameraInfo(index, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) break;
            }
            camera = Camera.open(index);
            Camera.Parameters p = camera.getParameters();
            Camera.Size size =
                    Collections.min(
                            p.getSupportedPreviewSizes(),
                            Comparator.comparingDouble(
                                    s -> Math.abs(s.width - 1280) + Math.abs(s.height - 720) * 2));
            p.setPreviewSize(size.width, size.height);
            if (p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO))
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            camera.setParameters(p);
            int rotation =
                    (info.orientation
                                    - 90 * getWindowManager().getDefaultDisplay().getRotation()
                                    + 360)
                            % 360;
            camera.setDisplayOrientation(rotation);
            width = rotation % 180 == 0 ? size.width : size.height;
            height = rotation % 180 == 0 ? size.height : size.width;
            float sampling = Math.min(1, 1280f / Math.max(width, height));
            width = Math.round(width * sampling);
            height = Math.round(height * sampling);
            fit();
            camera.setPreviewTexture(preview.getSurfaceTexture());
            camera.startPreview();
            generation++;
            frames = analyses = 0;
            fps = analysisFps = 0;
            rateAt = analysisAt = SystemClock.elapsedRealtime();
            state.setText("●  認識準備中");
        } catch (Exception e) {
            closeCamera();
            state.setText("カメラを再試行");
            toast("カメラを開始できません · " + e.getMessage());
        }
    }

    void closeCamera() {
        generation++;
        if (camera != null) {
            camera.release();
            camera = null;
        }
        if (overlay != null) overlay.show(Collections.emptyList());
    }

    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        if (camera == null || !resumed || paused) return;
        long now = SystemClock.elapsedRealtime();
        frames++;
        if (now - rateAt >= 1000) {
            fps = frames * 1000f / (now - rateAt);
            frames = 0;
            rateAt = now;
        }
        if (busy || firstFinger >= 0 || stage.getWidth() == 0 || stage.getHeight() == 0) return;
        int gen = generation;
        long at = System.currentTimeMillis();
        // View scale clips the texture at its parent. getBitmap reads the underlying unscaled
        // texture.
        Rect region = visibleCrop();
        captureBuffer = buffer(captureBuffer, width, height);
        if (preview.getBitmap(captureBuffer) == null) return;
        Bitmap frame;
        if (region.width() == width && region.height() == height) frame = captureBuffer;
        else {
            cropBuffer = buffer(cropBuffer, region.width(), region.height());
            new Canvas(cropBuffer)
                    .drawBitmap(
                            captureBuffer,
                            region,
                            new Rect(0, 0, region.width(), region.height()),
                            null);
            frame = cropBuffer;
        }
        Location location =
                fix != null && Math.abs(fix.getTime() - at) <= 30000 ? new Location(fix) : null;
        String target = RecorderStore.selected(this);
        busy = true;
        worker.execute(
                () -> {
                    try {
                        if (engine == null) engine = new PlateEngine(getAssets());
                        if (trackedGeneration != gen) {
                            tracker.reset();
                            trackedGeneration = gen;
                        }
                        List<Tracker.Track> tracks = tracker.update(engine.analyze(frame), now);
                        List<Overlay.Mark> marks = new ArrayList<>();
                        boolean added = false;
                        for (Tracker.Track t : tracks) {
                            // A frame already captured belongs to its original viewport and
                            // receiver.
                            if (t.ready() && gen == generation) {
                                db.save(target, t, frame, at, location);
                                t.saved = true;
                                added = true;
                                if (!target.isEmpty()) UploadJob.schedule(this);
                            }
                            marks.add(new Overlay.Mark(t));
                        }
                        boolean changed = added;
                        long det = engine.detectMs, ocr = engine.ocrMs;
                        runOnUiThread(
                                () -> {
                                    busy = false;
                                    if (!resumed || generation != gen) return;
                                    long end = SystemClock.elapsedRealtime();
                                    analyses++;
                                    processedFrames++;
                                    if (end - analysisAt >= 1000) {
                                        analysisFps = analyses * 1000f / (end - analysisAt);
                                        analysisAt = end;
                                        analyses = 0;
                                    }
                                    overlay.show(marks);
                                    state.setText("●  認識中    Ⅱ");
                                    if (debugOn)
                                        debug.setText(
                                                String.format(
                                                        Locale.ROOT,
                                                        "CAM %.1f FPS   解析 %.1f FPS\n"
                                                                + "検出 %d ms   OCR %d ms\n"
                                                                + "入力 %d × %d   追跡 %d   累計 %d",
                                                        fps,
                                                        analysisFps,
                                                        det,
                                                        ocr,
                                                        region.width(),
                                                        region.height(),
                                                        marks.size(),
                                                        processedFrames));
                                    if (changed || end - lastRefresh > 5000) {
                                        refresh(changed);
                                        lastRefresh = end;
                                    }
                                });
                    } catch (Exception e) {
                        runOnUiThread(
                                () -> {
                                    busy = false;
                                    if (resumed && gen == generation) {
                                        closeCamera();
                                        state.setText("認識を再試行");
                                        toast("認識を続行できません · " + e.getMessage());
                                    }
                                });
                    }
                });
    }

    private static Bitmap buffer(Bitmap current, int width, int height) {
        if (current != null && current.getWidth() == width && current.getHeight() == height)
            return current;
        if (current != null) current.recycle();
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }

    void refresh(boolean animate) {
        cards.removeAllViews();
        List<RecorderStore.Row> rows = db.recent(24, 0);
        heading.setText(
                rows.size() == 24 ? "24+" : String.format(Locale.ROOT, "%02d", rows.size()));
        if (rows.isEmpty()) emptyHistory(cards);
        String day = "";
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("M月d日  EEEE", Locale.JAPAN);
        for (RecorderStore.Row row : rows) {
            String date = fmt.format(new Date(row.at));
            if (!date.equals(day)) {
                dayLabel(cards, date);
                day = date;
            }
            LinearLayout card = recordCard(row, false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = d(5);
            cards.addView(card, lp);
            card.setOnClickListener(v -> detail(row));
            if (animate && row == rows.get(0)) {
                card.setAlpha(0);
                card.setTranslationX(-d(32));
                card.animate().alpha(1).translationX(0).setDuration(360).start();
            }
        }
    }
}
