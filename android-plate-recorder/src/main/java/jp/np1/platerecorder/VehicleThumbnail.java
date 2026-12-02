package jp.np1.platerecorder;

import android.content.Context;
import android.graphics.*;
import android.util.LruCache;
import android.widget.ImageView;

import org.json.JSONArray;

import java.io.IOException;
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
        setScaleType(ScaleType.FIT_CENTER);
    }

    protected void onDraw(Canvas canvas) {
        if (!started) {
            started = true;
            String key = row.event + "/" + row.payload.optInt("revision");
            Bitmap ready = cache.get(key);
            if (ready != null) showCrop(ready);
            else
                decoder.execute(
                        () -> {
                            byte[] bytes = RecorderStore.get(getContext()).image(row.event);
                            Bitmap stamp = crop(bytes, row.payload.optJSONArray("box"));
                            if (stamp == null) return;
                            cache.put(key, stamp);
                            post(() -> showCrop(stamp));
                        });
        }
        super.onDraw(canvas);
    }

    private void showCrop(Bitmap crop) {
        setImageBitmap(crop);
        android.view.ViewGroup.LayoutParams p = getLayoutParams();
        int height = Math.max(1, Math.round(p.width * crop.getHeight() / (float) crop.getWidth()));
        if (height < p.height) {
            p.height = height;
            setLayoutParams(p);
        }
    }

    // NP1CC boxes use 1920 × 1080 coordinates regardless of the JPEG dimensions.
    static Bitmap crop(byte[] jpeg, JSONArray box) {
        if (box == null || box.length() != 4) return null;
        try {
            BitmapRegionDecoder region =
                    BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.length, false);
            if (region == null) return null;
            try {
                float sx = region.getWidth() / 1920f, sy = region.getHeight() / 1080f;
                Rect rect =
                        new Rect(
                                (int) Math.floor(box.optInt(0) * sx),
                                (int) Math.floor(box.optInt(1) * sy),
                                (int) Math.ceil((box.optInt(0) + box.optInt(2)) * sx),
                                (int) Math.ceil((box.optInt(1) + box.optInt(3)) * sy));
                if (!rect.intersect(0, 0, region.getWidth(), region.getHeight())) return null;
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize =
                        Math.max(
                                1,
                                Integer.highestOneBit(Math.max(rect.width(), rect.height()) / 256));
                return region.decodeRegion(rect, options);
            } finally {
                region.recycle();
            }
        } catch (IOException e) {
            return null;
        }
    }
}
