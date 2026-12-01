package jp.np1.platerecorder;

import android.content.Context;
import android.graphics.*;
import android.util.LruCache;
import android.widget.ImageView;

import org.json.JSONArray;

import java.util.concurrent.*;

/** Request a thumbnail only when its history row is drawn on screen. */
final class VehicleThumbnail extends ImageView {
    private static final LruCache<String, Bitmap> cache = new LruCache<>(48);
    private static final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private final RecorderStore.Row row;
    private boolean started;

    VehicleThumbnail(Context context, RecorderStore.Row row) {
        super(context);
        this.row = row;
        setScaleType(ScaleType.CENTER_CROP);
    }

    protected void onDraw(Canvas canvas) {
        if (!started) {
            started = true;
            Bitmap ready = cache.get(row.event);
            if (ready != null) setImageBitmap(ready);
            else
                decoder.execute(
                        () -> {
                            byte[] bytes = RecorderStore.get(getContext()).image(row.event);
                            BitmapFactory.Options options = new BitmapFactory.Options();
                            options.inSampleSize = 4;
                            Bitmap full =
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
                            if (full == null) return;
                            JSONArray box = row.payload.optJSONArray("box");
                            int w = full.getWidth(), h = full.getHeight();
                            int size =
                                    Math.min(
                                            Math.min(w, h),
                                            Math.max(48, box.optInt(2) * w / 1920 * 5));
                            float centerX = (box.optInt(0) + box.optInt(2) * .5f) * w / 1920;
                            float centerY =
                                    (box.optInt(1) + box.optInt(3) * .5f) * h / 1080 - size * .18f;
                            int
                                    x =
                                            Math.max(
                                                    0,
                                                    Math.min(
                                                            w - size,
                                                            Math.round(centerX - size / 2f))),
                                    y =
                                            Math.max(
                                                    0,
                                                    Math.min(
                                                            h - size,
                                                            Math.round(centerY - size / 2f)));
                            Bitmap stamp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
                            new Canvas(stamp)
                                    .drawBitmap(
                                            full,
                                            new Rect(x, y, x + size, y + size),
                                            new Rect(0, 0, 96, 96),
                                            new Paint(Paint.FILTER_BITMAP_FLAG));
                            full.recycle();
                            cache.put(row.event, stamp);
                            post(() -> setImageBitmap(stamp));
                        });
        }
        super.onDraw(canvas);
    }
}
