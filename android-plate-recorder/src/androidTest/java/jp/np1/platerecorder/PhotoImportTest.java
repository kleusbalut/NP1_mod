package jp.np1.platerecorder;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.*;
import android.location.Location;
import android.net.Uri;
import android.os.*;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;

import java.io.*;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;

@RunWith(AndroidJUnit4.class)
public class PhotoImportTest {
    final Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test
    public void choosesOnlyNearbyValidFixes() throws Exception {
        long at = Instant.parse("2026-01-04T05:00:00Z").toEpochMilli();
        JSONArray points = new JSONArray();
        for (int offset : new int[] {-31, 33}) points.put(point(at, offset, 30));
        assertNull(UploadJob.Endpoint.nearest(points, at));
        points.put(point(at, 0, 94));
        points.put(point(at, -30, 21));
        points.put(point(at, 2, 30));
        points.put(point(at, 9, 31));
        Location best = UploadJob.Endpoint.nearest(points, at);
        assertEquals(30, best.getLatitude(), 0);
        assertEquals(at + 2000, best.getTime());
    }

    private JSONObject point(long at, int offset, double lat) throws JSONException {
        return new JSONObject()
                .put("at", Instant.ofEpochMilli(at + offset * 1000L).toString())
                .put("lat", lat)
                .put("lon", 135);
    }

    // Opt-in against a test NP1CC with a retained fix within 30 seconds of trackTime.
    @Test
    public void importsWithRecordedPositionAndSendsEstimatedFix() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String url = args.getString("receiverUrl"), time = args.getString("trackTime");
        Assume.assumeNotNull(url, time, args.getString("expectedNumber"));
        UploadJob.Endpoint server = new UploadJob.Endpoint(url);
        String id = server.receiver();
        long at = Instant.parse(time).toEpochMilli();
        try {
            server.recordedPosition("wrong-receiver", at);
            fail("different receiver supplied a trace");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("異なります"));
        }
        Location fix = server.recordedPosition(id, at);
        assertNotNull(fix);
        assertTrue(Math.abs(fix.getTime() - at) <= 30000);
        RecorderStore db = RecorderStore.get(ctx);
        String key = UUID.randomUUID().toString();
        try (ImportPhoto photo =
                        ImportPhoto.open(
                                ctx, Uri.fromFile(new File(ctx.getFilesDir(), "replay1.jpg")));
                PlateEngine engine = new PlateEngine(ctx.getAssets())) {
            List<PlateEngine.Hit> hits = engine.analyze(photo.image);
            hits.removeIf(h -> h.number.isEmpty());
            assertFalse(hits.isEmpty());
            db.savePhoto(id, key, hits, photo.image, at, false, fix);
            db.savePhoto(id, key, hits, photo.image, at, false, fix);
        }
        String event =
                UUID.nameUUIDFromBytes(
                                (key + "/0").getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString()
                        .replace("-", "");
        JSONObject packet = db.packet(event, id);
        assertFalse(packet.has("importedPhoto"));
        assertEquals(1, packet.getInt("sightings"));
        assertTrue(packet.getJSONObject("location").getBoolean("estimated"));
        RecorderStore.Destination receiver = new RecorderStore.Destination(id, "テスト", url);
        server.send(db, receiver, event);
        JSONObject saved = null;
        JSONArray rows =
                server.request("/api/v1/plate/records", null, null).getJSONArray("records");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (row.getJSONObject("record").getString("id").equals("mob-" + event)) saved = row;
        }
        assertNotNull(saved);
        assertTrue(saved.getBoolean("imageAvailable"));
        JSONObject position = saved.getJSONObject("record").getJSONObject("location");
        assertTrue(position.getBoolean("estimated"));
        assertEquals(fix.getLatitude(), position.getDouble("lat"), 1e-8);
        assertEquals(fix.getTime(), Instant.parse(position.getString("at")).toEpochMilli());
        db.result(event, null);
    }

    @Test
    public void uprightImageAndJstCaptureTime() throws Exception {
        File file = File.createTempFile("orientation", ".jpg", ctx.getCacheDir());
        try {
            Bitmap b = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888);
            try (FileOutputStream out = new FileOutputStream(file)) {
                b.compress(Bitmap.CompressFormat.JPEG, 90, out);
            }
            b.recycle();
            ExifInterface e = new ExifInterface(file);
            e.setAttribute(ExifInterface.TAG_ORIENTATION, "6");
            e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:01:01 00:01:00");
            e.setLatLong(35.5, 135.25);
            e.saveAttributes();
            try (ImportPhoto photo = ImportPhoto.open(ctx, Uri.fromFile(file))) {
                assertEquals(90, photo.image.getWidth());
                assertEquals(160, photo.image.getHeight());
                assertEquals(Instant.parse("2025-12-31T15:01:00Z").toEpochMilli(), photo.taken);
                assertEquals(35.5, photo.gps.getLatitude(), .000001);
            }
            e.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+02:00");
            e.saveAttributes();
            assertEquals(
                    Instant.parse("2025-12-31T22:01:00Z").toEpochMilli(),
                    ImportPhoto.captureTime(new ExifInterface(file), 0));
        } finally {
            file.delete();
        }
    }

    @Test
    public void readsBatchAndLeavesMissingLocationEmpty() throws Exception {
        String expected = InstrumentationRegistry.getArguments().getString("expectedNumber");
        Assume.assumeNotNull(expected);
        File dir = ctx.getCacheDir(),
                a = File.createTempFile("gps", ".jpg", dir),
                b = File.createTempFile("without", ".jpg", dir);
        try {
            for (File f : Arrays.asList(a, b)) {
                Files.copy(
                        new File(ctx.getFilesDir(), "replay1.jpg").toPath(),
                        f.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                ExifInterface e = new ExifInterface(f);
                e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:01:02 03:04:05");
                if (f.equals(a)) e.setLatLong(35.0, 135.0);
                e.saveAttributes();
            }
            PhotoBatch job =
                    PhotoBatch.create(
                            new ArrayList<>(
                                    Arrays.asList(
                                            Uri.fromFile(a),
                                            Uri.fromFile(b),
                                            Uri.fromFile(new File(dir, "missing-photo.jpg")))),
                            "",
                            null);
            job.start(ctx);
            long until = SystemClock.elapsedRealtime() + 20000;
            while (job.running && SystemClock.elapsedRealtime() < until) SystemClock.sleep(25);
            Bundle result = job.snapshot();
            assertTrue(result.getBoolean("done"));
            assertEquals(3, result.getInt("processed"));
            assertEquals(1, result.getInt("exif"));
            assertEquals(1, result.getInt("unlocated"));
            assertEquals(1, result.getInt("failed"));
            assertTrue(result.getInt("plates") >= 2);
            String batch = result.getString("batch");
            for (int i = 0; i < 2; i++) {
                String id =
                        UUID.nameUUIDFromBytes(
                                        (batch + "/" + i + "/0")
                                                .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                                .toString()
                                .replace("-", "");
                try (android.database.Cursor c =
                        RecorderStore.get(ctx)
                                .getReadableDatabase()
                                .rawQuery(
                                        "SELECT payload FROM observation WHERE event=?",
                                        new String[] {id})) {
                    assertTrue(c.moveToFirst());
                    JSONObject obs = new JSONObject(c.getString(0));
                    assertEquals(1, obs.getInt("sightings"));
                    assertEquals(expected, obs.getJSONObject("reading").getString("number"));
                    assertEquals(i == 0, obs.has("location"));
                }
            }
        } finally {
            a.delete();
            b.delete();
        }
    }
}
