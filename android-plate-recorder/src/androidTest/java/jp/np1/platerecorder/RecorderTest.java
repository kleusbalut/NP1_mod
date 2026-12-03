package jp.np1.platerecorder;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.*;
import android.location.Location;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.*;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.*;

@RunWith(AndroidJUnit4.class)
public class RecorderTest {
    final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    PlateEngine.Hit hit() {
        PlateEngine.Hit h = new PlateEngine.Hit(new RectF(.4f, .4f, .6f, .55f), .93f);
        h.number = "1234";
        h.region = "品川";
        h.classification = "300";
        h.kana = "あ";
        h.confidence = .95f;
        return h;
    }

    @Test
    public void plateHistoryUsesJapaneseSlotsTimesAndDetectorCrop() throws Exception {
        long at = java.time.Instant.parse("2026-11-30T15:00:01Z").toEpochMilli();
        try (android.database.MatrixCursor cursor =
                new android.database.MatrixCursor(
                        new String[] {
                            "event",
                            "at",
                            "payload",
                            "receiver",
                            "sent",
                            "name",
                            "error",
                            "first_at"
                        })) {
            for (String number : new String[] {"187", "3351"}) {
                org.json.JSONObject reading = new org.json.JSONObject().put("number", number);
                cursor.addRow(
                        new Object[] {
                            "test",
                            at,
                            new org.json.JSONObject().put("reading", reading).toString(),
                            null,
                            0,
                            null,
                            null,
                            at - 2000
                        });
            }
            assertTrue(cursor.moveToFirst());
            RecorderStore.Row shortPlate = new RecorderStore.Row(cursor);
            assertEquals("・1 87", shortPlate.number());
            assertEquals("11/30 23:59:59〜12/01 00:00:01", Screen.interval(shortPlate));
            assertEquals("2026年11月30日(月)", Screen.DAY.format(Screen.firstSeen(shortPlate)));
            assertTrue(cursor.moveToNext());
            assertEquals("33-51", new RecorderStore.Row(cursor).number());
        }
        Bitmap frame = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
        frame.eraseColor(android.graphics.Color.BLACK);
        Paint paint = new Paint();
        paint.setColor(android.graphics.Color.WHITE);
        new Canvas(frame).drawRect(80, 80, 160, 120, paint);
        java.io.ByteArrayOutputStream jpeg = new java.io.ByteArrayOutputStream();
        assertTrue(frame.compress(Bitmap.CompressFormat.JPEG, 95, jpeg));
        frame.recycle();
        Bitmap crop =
                VehicleThumbnail.crop(
                        jpeg.toByteArray(), new org.json.JSONArray(new int[] {480, 360, 480, 180}));
        assertNotNull(crop);
        assertEquals(80, crop.getWidth());
        assertEquals(40, crop.getHeight());
        assertTrue(android.graphics.Color.red(crop.getPixel(40, 20)) > 240);
        crop.recycle();
    }

    @Test
    public void trackingAndZoom() {
        Tracker tracker = new Tracker();
        Tracker.Track a = tracker.update(Collections.singletonList(hit()), 0).get(0);
        assertFalse(a.ready());
        assertSame(a, tracker.update(Collections.singletonList(hit()), 250).get(0));
        assertTrue(a.ready());
        a.saved = true;
        a.persisted = a.snapshot();
        assertFalse(tracker.update(Collections.singletonList(hit()), 500).get(0).ready());
        assertNotSame(a, tracker.update(Collections.singletonList(hit()), 5000).get(0));
        assertEquals(new Rect(320, 180, 960, 540), CaptureActivity.zoomCrop(1280, 720, 2));
    }

    @Test
    public void laterFieldsImproveOneStoredEvent() throws Exception {
        Tracker tracker = new Tracker();
        RecorderStore db = RecorderStore.get(context);
        Bitmap frame = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888);
        long start = System.currentTimeMillis();
        Tracker.Track t = null;
        for (int i = 0; i < 5; i++) {
            PlateEngine.Hit h = hit();
            if (i < 2 || i == 4) {
                h.region = "";
                h.classification = "";
                h.kana = "";
                h.confidence = .80f;
            } else h.kana = "Y";
            t = tracker.update(Collections.singletonList(h), 200L * i).get(0);
            frame.eraseColor(i == 2 ? Color.WHITE : Color.BLACK);
            if (t.photo == h && t.jpeg == null) t.jpeg = RecorderStore.encode(frame);
            if (t.ready()) db.save("", t, frame, start + 200L * i, null);
        }
        RecorderStore.Row row = db.recent(1, 0).get(0);
        assertEquals(t.event, row.event);
        assertEquals("Y", row.reading.getString("kana"));
        assertEquals("品川", row.reading.getString("region"));
        assertEquals("300", row.reading.getString("class"));
        assertEquals(.95, row.reading.getDouble("confidence"), .001);
        byte[] image = db.image(t.event);
        Bitmap best = BitmapFactory.decodeByteArray(image, 0, image.length);
        assertTrue(Color.red(best.getPixel(5, 5)) > 245);
        db.delivery(t.event, 0, 1, null);
        assertFalse(db.recent(1, 0).get(0).sent);
        best.recycle();
        frame.recycle();
    }

    @Test
    public void laterFieldsSurviveAFrameWithoutMainNumber() {
        Tracker tracker = new Tracker();
        PlateEngine.Hit initial = hit();
        initial.region = initial.classification = initial.kana = "";
        Tracker.Track track = tracker.update(Collections.singletonList(initial), 0).get(0);
        PlateEngine.Hit confirmed = hit();
        confirmed.region = confirmed.classification = confirmed.kana = "";
        tracker.update(Collections.singletonList(confirmed), 200);
        track.saved = true;
        track.persisted = track.snapshot();

        for (int i = 0; i < 2; i++) {
            PlateEngine.Hit details = hit();
            details.number = "";
            details.region = "相模";
            details.classification = "341";
            details.kana = "つ";
            tracker.update(Collections.singletonList(details), 400 + 200L * i);
        }

        assertEquals("相模", track.region.value());
        assertEquals("341", track.classification.value());
        assertEquals("つ", track.kana.value());
        assertTrue(track.ready());
    }

    @Test
    public void optionalVotesImmediatelyBeforeTheNumberAreRetained() {
        Tracker tracker = new Tracker();
        PlateEngine.Hit early = hit();
        early.number = "";
        early.region = early.classification = "";
        early.kana = "す";
        early.kanaText = true;
        tracker.update(Collections.singletonList(early), 0);

        PlateEngine.Hit numbered = hit();
        numbered.region = numbered.classification = numbered.kana = "";
        Tracker.Track track = tracker.update(Collections.singletonList(numbered), 200).get(0);
        tracker.update(Collections.singletonList(numbered), 400);

        assertEquals("す", track.kanaValue());
        assertTrue(track.ready());
        assertFalse(track.photo.number.isEmpty());
    }

    @Test
    public void independentReadersCanFillOneUnopposedFieldFrame() {
        Tracker tracker = new Tracker();
        PlateEngine.Hit first = hit();
        first.region = "";
        first.classificationProof = true;
        Tracker.Track track = tracker.update(Collections.singletonList(first), 0).get(0);

        PlateEngine.Hit second = hit();
        second.region = "";
        second.classification = "";
        tracker.update(Collections.singletonList(second), 200);

        assertEquals("300", track.classification.value());
        assertTrue(track.ready());
    }

    @Test
    public void oneCompleteTextReadFillsButConflictingTextReadsAbstain() {
        Tracker.Track track = new Tracker.Track(1);
        PlateEngine.Hit first = hit();
        first.region = first.classification = first.kana = "";
        PlateEngine.Hit text = hit();
        text.region = text.kana = "";
        text.classification = "530";
        text.classificationText = true;
        track.observe(first, 0);
        track.observe(first, 200);
        track.observe(text, 400);
        assertEquals("530", track.classification.value());

        PlateEngine.Hit conflict = hit();
        conflict.region = conflict.kana = "";
        conflict.classification = "580";
        conflict.classificationText = true;
        track.observe(conflict, 600);
        assertEquals("", track.classification.value());
    }

    @Test
    public void independentProofOutweighsRepeatedUnprovenGuesses() {
        Tracker.Votes votes = new Tracker.Votes();
        votes.add("め", false, false);
        votes.add("め", false, false);
        votes.add("ぬ", true, true);
        assertEquals("ぬ", votes.value());

        votes.add("み", true, true);
        assertEquals("", votes.value());

        votes.add("ぬ", true, true);
        assertEquals("ぬ", votes.value());
    }

    @Test
    public void repeatedAuxClassCorrectsOnlyAnUnprovenConflict() {
        Tracker.Track blank = new Tracker.Track(0);
        for (int i = 1; i <= 2; i++) {
            PlateEngine.Hit auxiliary = hit();
            auxiliary.classification = "";
            auxiliary.classificationAux = "541";
            blank.observe(auxiliary, i * 200L);
        }
        assertEquals("", blank.classificationValue());
        PlateEngine.Hit accepted = hit();
        accepted.classification = "";
        accepted.classificationAux = "541";
        blank.observe(accepted, 600L);
        assertEquals("541", blank.classificationValue());
        assertSame(accepted, blank.photo);

        Tracker.Track track = new Tracker.Track(1);
        PlateEngine.Hit text = hit();
        text.classification = "581";
        text.classificationText = true;
        track.observe(text, 0);
        for (int i = 1; i <= 3; i++) {
            PlateEngine.Hit auxiliary = hit();
            auxiliary.classification = "";
            auxiliary.classificationAux = "541";
            track.observe(auxiliary, i * 200L);
        }
        assertEquals("541", track.classificationValue());

        Tracker.Track proven = new Tracker.Track(2);
        text = hit();
        text.classification = "581";
        text.classificationProof = true;
        proven.observe(text, 0);
        for (int i = 1; i <= 4; i++) {
            PlateEngine.Hit auxiliary = hit();
            auxiliary.classification = "";
            auxiliary.classificationAux = "541";
            proven.observe(auxiliary, i * 200L);
        }
        assertEquals("581", proven.classificationValue());

    }

    @Test
    public void kanaAuxRequiresThreeVotesAndOnlyReplacesUnprovenPrimary() {
        Tracker.Track track = new Tracker.Track(3);
        for (int i = 0; i < 2; i++) {
            PlateEngine.Hit auxiliary = hit();
            auxiliary.kana = "";
            auxiliary.kanaAux = "ぬ";
            track.observe(auxiliary, i * 200L);
        }
        assertEquals("", track.kanaValue());
        PlateEngine.Hit third = hit();
        third.kana = "";
        third.kanaAux = "ぬ";
        track.observe(third, 400);
        assertEquals("ぬ", track.kanaValue());
        assertSame(third, track.photo);

        PlateEngine.Hit primary = hit();
        primary.kana = "め";
        primary.kanaText = true;
        track.observe(primary, 600);
        assertEquals("ぬ", track.kanaValue());

        Tracker.Track proven = new Tracker.Track(4);
        primary = hit();
        primary.kana = "め";
        primary.kanaProof = true;
        proven.observe(primary, 0);
        for (int i = 1; i <= 4; i++) {
            PlateEngine.Hit auxiliary = hit();
            auxiliary.kana = "";
            auxiliary.kanaAux = "ぬ";
            proven.observe(auxiliary, i * 200L);
        }
        assertEquals("め", proven.kanaValue());
    }

    @Test
    public void persistedOptionalFieldSurvivesLaterAbstention() {
        Tracker.Track track = new Tracker.Track(1);
        PlateEngine.Hit first = hit();
        first.kanaText = true;
        PlateEngine.Hit second = hit();
        second.kana = "";
        track.observe(first, 0);
        track.observe(second, 200);
        track.markPersisted();
        assertEquals(first.kana, track.kanaValue());

        PlateEngine.Hit conflict = hit();
        conflict.kana = "Y";
        conflict.kanaText = true;
        track.observe(conflict, 400);
        assertEquals("", track.kana.value());
        assertEquals(first.kana, track.kanaValue());
        assertEquals(track.persisted, track.snapshot());
    }

    @Test
    public void lexiconCtcKeepsNonGreedyWholeWordCandidate() throws Exception {
        org.json.JSONArray dictionary = new org.json.JSONArray(new String[] {"", "相", "模", "多"});
        // Greedy path is ambiguous at the first glyph, but the complete-word
        // posterior still favors 相模 over 多摩 when CTC paths are summed.
        float[] p = {
            .05f, .46f, .01f, .45f,
            .82f, .08f, .02f, .08f,
            .04f, .01f, .94f, .01f,
            .90f, .03f, .04f, .03f,
        };
        PlateEngine.LexMatch match =
                PlateEngine.scoreLexicon(
                        new PlateEngine.TextOutput(p, 4),
                        dictionary,
                        Arrays.asList("相模", "多模"));
        assertEquals("相模", match.text);
        assertTrue(match.posterior > .5f);
        assertTrue(match.likelihood > 0);
    }

    @Test
    public void bundledModelsRunWithoutNetwork() throws Exception {
        try (PlateEngine engine = new PlateEngine(context.getAssets())) {
            Bitmap blank = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888);
            assertTrue(engine.analyze(blank).isEmpty());
            blank.recycle();
        }
    }

    // Opt-in replay uses two independently labelled private frames supplied by the operator.
    @Test
    public void labelledReplay() throws Exception {
        String expected = InstrumentationRegistry.getArguments().getString("expectedNumber");
        Assume.assumeNotNull(expected);
        Tracker tracker = new Tracker();
        try (PlateEngine engine = new PlateEngine(context.getAssets())) {
            for (int i = 0; i < 2; i++) {
                Bitmap frame =
                        BitmapFactory.decodeFile(
                                new File(context.getFilesDir(), "replay" + i + ".jpg").toString());
                assertNotNull(frame);
                List<Tracker.Track> tracks = tracker.update(engine.analyze(frame), 100 * i);
                boolean found = false;
                for (Tracker.Track track : tracks)
                    if (track.hit.number.equals(expected) && track.ready() == (i == 1))
                        found = true;
                assertTrue("expected reading and tracking state in frame " + i, found);
                frame.recycle();
            }
        }
    }

    // Optional local NP1CC run through its normal session, receiver, import and list routes.
    @Test
    public void imageAndIdempotentDelivery() throws Exception {
        String url = InstrumentationRegistry.getArguments().getString("receiverUrl");
        Assume.assumeNotNull(url);
        UploadJob.Endpoint server = new UploadJob.Endpoint(url);
        String id = server.receiver();
        RecorderStore db = RecorderStore.get(context);
        RecorderStore.Destination target =
                new RecorderStore.Destination(id, "検証用NP1", server.origin);
        db.pair(target);
        Tracker tracker = new Tracker();
        tracker.update(Collections.singletonList(hit()), 0);
        Tracker.Track track = tracker.update(Collections.singletonList(hit()), 100).get(0);
        Bitmap frame = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888);
        frame.eraseColor(0xff758c83);
        long now = System.currentTimeMillis();
        Location loc = new Location("test");
        loc.setLatitude(35);
        loc.setLongitude(135);
        loc.setTime(now);
        db.save(id, track, frame, now, loc);
        frame.recycle();
        RecorderStore.Row row = db.recent(1, 0).get(0);
        try {
            server.send(
                    db,
                    new RecorderStore.Destination("invalid", "別のNP1", server.origin),
                    row.event);
            fail("different receiver accepted");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("異なります"));
        }
        server.send(db, target, row.event);
        server.send(db, target, row.event);
        org.json.JSONArray records =
                server.request("/api/v1/plate/records", null, null).getJSONArray("records");
        int matches = 0;
        for (int i = 0; i < records.length(); i++) {
            org.json.JSONObject item = records.getJSONObject(i), r = item.getJSONObject("record");
            if (!r.getString("id").equals("mob-" + row.event)) continue;
            matches++;
            assertTrue(item.getBoolean("imageAvailable"));
            assertEquals("android", r.getString("source"));
            try (java.io.InputStream in =
                    new java.net.URL(
                                    url
                                            + "/api/v1/plate/records/"
                                            + r.getString("imageId")
                                            + "/image")
                            .openStream()) {
                Bitmap restored = BitmapFactory.decodeStream(in);
                assertNotNull(restored);
                assertEquals(640, restored.getWidth());
                restored.recycle();
            }
        }
        assertEquals(1, matches);
        db.result(row.event, null);
        assertTrue(db.recent(1, 0).get(0).sent);
    }
}
