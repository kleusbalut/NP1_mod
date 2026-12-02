package jp.np1.platerecorder;

import static org.junit.Assert.*;

import android.Manifest;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.view.*;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.*;
import org.junit.runner.RunWith;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

@RunWith(AndroidJUnit4.class)
public class CameraTest {
    final Instrumentation instrument = InstrumentationRegistry.getInstrumentation();

    void awaitOnScreen(BooleanSupplier condition) {
        long deadline = SystemClock.elapsedRealtime() + 20000;
        AtomicBoolean ready = new AtomicBoolean();
        do {
            instrument.runOnMainSync(() -> ready.set(condition.getAsBoolean()));
            if (ready.get()) return;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        fail("screen condition timed out");
    }

    void touches(View view, long down, int action, float span, int count) {
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = i;
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = view.getWidth() / 2f + (i == 0 ? -span : span);
            coords[i].y = view.getHeight() / 2f;
            coords[i].pressure = 1;
            coords[i].size = 1;
        }
        MotionEvent e =
                MotionEvent.obtain(
                        down,
                        SystemClock.uptimeMillis(),
                        action,
                        count,
                        properties,
                        coords,
                        0,
                        0,
                        1,
                        1,
                        0,
                        0,
                        InputDevice.SOURCE_TOUCHSCREEN,
                        0);
        view.dispatchTouchEvent(e);
        e.recycle();
    }

    // Feed two labelled frames through the camera texture in a disposable emulator.
    @Test
    public void replayIntoPreview() throws Exception {
        String expected = InstrumentationRegistry.getArguments().getString("expectedNumber");
        org.junit.Assume.assumeNotNull(expected);
        Context ctx = instrument.getTargetContext();
        org.junit.Assume.assumeTrue(
                ctx.checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED);
        String old = RecorderStore.selected(ctx);
        String receiver = InstrumentationRegistry.getArguments().getString("receiverUrl");
        if (receiver != null) {
            UploadJob.Endpoint endpoint = new UploadJob.Endpoint(receiver);
            String id = endpoint.receiver();
            RecorderStore.get(ctx).pair(new RecorderStore.Destination(id, "検証用NP1", receiver));
            RecorderStore.select(ctx, id);
        }
        CaptureActivity a =
                (CaptureActivity)
                        instrument.startActivitySync(
                                new Intent(ctx, CaptureActivity.class)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        android.view.Surface[] producer = {null};
        long start = System.currentTimeMillis();
        try {
            awaitOnScreen(() -> a.analysisFps > 0);
            instrument.runOnMainSync(
                    () -> {
                        try {
                            a.camera.stopPreview();
                            a.camera.setPreviewTexture(null);
                        } catch (java.io.IOException e) {
                            throw new AssertionError(e);
                        }
                        a.generation++;
                        producer[0] = new android.view.Surface(a.preview.getSurfaceTexture());
                    });
            awaitOnScreen(() -> !a.busy);
            for (int i = 0; i < 2; i++) {
                android.graphics.Bitmap source =
                        android.graphics.BitmapFactory.decodeFile(
                                new java.io.File(ctx.getFilesDir(), "replay" + i + ".jpg")
                                        .toString());
                assertNotNull(source);
                java.util.concurrent.atomic.AtomicLong before =
                        new java.util.concurrent.atomic.AtomicLong();
                instrument.runOnMainSync(() -> before.set(a.processedFrames));
                android.graphics.Canvas canvas = producer[0].lockCanvas(null);
                canvas.drawBitmap(
                        source,
                        null,
                        new android.graphics.Rect(0, 0, canvas.getWidth(), canvas.getHeight()),
                        new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
                producer[0].unlockCanvasAndPost(canvas);
                source.recycle();
                awaitOnScreen(() -> a.processedFrames > before.get() && !a.busy);
            }
            awaitOnScreen(
                    () -> {
                        List<RecorderStore.Row> newest = a.db.recent(3, 0);
                        return newest.stream()
                                .anyMatch(
                                        r ->
                                                r.at >= start
                                                        && r.reading
                                                                .optString("number")
                                                                .equals(expected));
                    });
            android.os.SystemClock.sleep(500);
            android.graphics.Bitmap shot = instrument.getUiAutomation().takeScreenshot();
            try (java.io.FileOutputStream out =
                    ctx.openFileOutput("qa-replay.png", Context.MODE_PRIVATE)) {
                assertTrue(shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out));
            }
            shot.recycle();
        } finally {
            if (producer[0] != null) producer[0].release();
            instrument.runOnMainSync(a::finish);
            RecorderStore.select(ctx, old);
        }
    }

    @Test
    public void pinchChangesPreviewAndLiveAnalysis() {
        Context ctx = instrument.getTargetContext();
        Assume.assumeTrue(
                ctx.checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED);
        boolean old = ctx.getSharedPreferences("recorder", 0).getBoolean("debug", false);
        ctx.getSharedPreferences("recorder", 0).edit().putBoolean("debug", true).commit();
        CaptureActivity a =
                (CaptureActivity)
                        instrument.startActivitySync(
                                new Intent(ctx, CaptureActivity.class)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            awaitOnScreen(
                    () ->
                            a.debug.getVisibility() == View.VISIBLE
                                    && a.analysisFps > 0
                                    && a.fps > 0);
            instrument.runOnMainSync(
                    () -> {
                        long down = SystemClock.uptimeMillis();
                        touches(a.viewport, down, MotionEvent.ACTION_DOWN, 40, 1);
                        touches(
                                a.viewport,
                                down,
                                MotionEvent.ACTION_POINTER_DOWN
                                        | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                                40,
                                2);
                        for (int span = 42; span <= 140; span += 4) {
                            SystemClock.sleep(18);
                            touches(a.viewport, down, MotionEvent.ACTION_MOVE, span, 2);
                        }
                        touches(
                                a.viewport,
                                down,
                                MotionEvent.ACTION_POINTER_UP
                                        | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                                140,
                                2);
                        touches(a.viewport, down, MotionEvent.ACTION_UP, 140, 1);
                    });
            assertTrue("pinch scale " + a.zoom, a.zoom > 1.3f);
            awaitOnScreen(
                    () ->
                            a.zoom > 1.3f
                                    && a.preview.getScaleX() == a.zoom
                                    && a.debug
                                            .getText()
                                            .toString()
                                            .contains("入力 " + a.visibleCrop().width() + " × "));
            instrument.runOnMainSync(() -> a.zoomLabel.performClick());
            awaitOnScreen(
                    () ->
                            a.zoom == 1
                                    && a.debug
                                            .getText()
                                            .toString()
                                            .contains("入力 " + a.visibleCrop().width() + " × "));
            instrument.runOnMainSync(() -> a.state.performClick());
            awaitOnScreen(() -> a.paused && a.camera == null);
        } finally {
            instrument.runOnMainSync(a::finish);
            ctx.getSharedPreferences("recorder", 0).edit().putBoolean("debug", old).commit();
        }
    }
}
