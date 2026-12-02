package jp.np1.platerecorder;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.*;
import android.location.Location;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import androidx.exifinterface.media.ExifInterface;

import java.io.*;
import java.time.*;
import java.time.format.*;
import java.util.Locale;

/** Metadata and upright pixels read from one user-selected document. */
final class ImportPhoto implements AutoCloseable {
    final Bitmap image;
    final long taken;
    final Location gps;

    ImportPhoto(Bitmap image, long taken, Location gps) {
        this.image = image;
        this.taken = taken;
        this.gps = gps;
    }

    static ImportPhoto open(Context context, Uri uri) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        Uri media = uri;
        if (Build.VERSION.SDK_INT >= 29 && DocumentsContract.isDocumentUri(context, uri)) {
            try {
                Uri equivalent = MediaStore.getMediaUri(context, uri);
                if (equivalent != null) media = equivalent;
            } catch (RuntimeException ignored) {
                /* Some document providers have no MediaStore entry. */
            }
        }
        ExifInterface exif = null;
        if (Build.VERSION.SDK_INT >= 29
                && "media".equals(media.getAuthority())
                && context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION)
                        == PackageManager.PERMISSION_GRANTED)
            exif = metadata(resolver, MediaStore.setRequireOriginal(media));
        if (exif == null) exif = metadata(resolver, uri);
        long taken = captureTime(exif, dateTaken(resolver, media));
        double[] coordinates = exif == null ? null : exif.getLatLong();
        Location gps = null;
        if (coordinates != null && valid(coordinates[0], coordinates[1])) {
            gps = new Location("photo-exif");
            gps.setLatitude(coordinates[0]);
            gps.setLongitude(coordinates[1]);
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try (InputStream input = resolver.openInputStream(uri)) {
            BitmapFactory.decodeStream(input, null, opts);
        }
        int longest = Math.max(opts.outWidth, opts.outHeight);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) throw new IOException("画像形式を読み取れません");
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = 1;
        while (longest / opts.inSampleSize > 3200) opts.inSampleSize *= 2;
        Bitmap decoded;
        try (InputStream input = resolver.openInputStream(uri)) {
            decoded = BitmapFactory.decodeStream(input, null, opts);
        }
        if (decoded == null) throw new IOException("写真を開けません");
        int w = decoded.getWidth(), h = decoded.getHeight();
        float scale =
                (float)
                        Math.min(
                                1,
                                Math.min(
                                        1920d / Math.max(w, h),
                                        Math.sqrt(1800000d / ((double) w * h))));
        Matrix transform = new Matrix();
        transform.setScale(exif != null && exif.isFlipped() ? -scale : scale, scale);
        if (exif != null) transform.postRotate(exif.getRotationDegrees());
        Bitmap upright = Bitmap.createBitmap(decoded, 0, 0, w, h, transform, true);
        if (decoded != upright) decoded.recycle();
        return new ImportPhoto(upright, taken, gps);
    }

    private static ExifInterface metadata(ContentResolver resolver, Uri uri) {
        try (InputStream input = resolver.openInputStream(uri)) {
            return input == null ? null : new ExifInterface(input);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private static long dateTaken(ContentResolver resolver, Uri uri) {
        if (!"content".equals(uri.getScheme())) return 0;
        try (Cursor c =
                resolver.query(
                        uri,
                        new String[] {MediaStore.Images.ImageColumns.DATE_TAKEN},
                        null,
                        null,
                        null)) {
            int column =
                    c == null ? -1 : c.getColumnIndex(MediaStore.Images.ImageColumns.DATE_TAKEN);
            if (column >= 0 && c.moveToFirst()) return c.getLong(column);
        } catch (RuntimeException ignored) {
            /* Optional provider column. */
        }
        return 0;
    }

    static long captureTime(ExifInterface exif, long mediaTime) {
        if (exif == null) return Math.max(0, mediaTime);
        String raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
        LocalDateTime local = null;
        if (raw != null)
            try {
                local =
                        LocalDateTime.parse(
                                raw.trim(),
                                DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
                                        .withResolverStyle(ResolverStyle.STRICT));
                String sub = exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL);
                if (sub != null && sub.matches("[0-9]+"))
                    local = local.withNano(Integer.parseInt((sub + "000000000").substring(0, 9)));
                String offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL);
                if (offset != null)
                    return local.toInstant(ZoneOffset.of(offset.trim())).toEpochMilli();
            } catch (DateTimeException ignored) {
                /* Fall through to other capture timestamps. */
            }
        Long utc = exif.getGpsDateTime();
        if (utc != null && utc > 0) return utc;
        if (mediaTime > 0) return mediaTime;
        return local == null ? 0 : local.atZone(Screen.JST).toInstant().toEpochMilli();
    }

    static boolean valid(double lat, double lon) {
        return Double.isFinite(lat)
                && Math.abs(lat) <= 90
                && Double.isFinite(lon)
                && Math.abs(lon) <= 180;
    }

    public void close() {
        image.recycle();
    }
}
