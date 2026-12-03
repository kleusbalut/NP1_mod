package jp.np1.platerecorder;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.*;

import androidx.test.platform.app.InstrumentationRegistry;

import org.json.*;
import org.junit.*;

import java.io.*;
import java.util.*;

// Opt-in: each directory contains consecutive video frames of one encounter.
public class FieldReplayTest {
    @Test
    public void recordedEncounters() throws Exception {
        String stage = InstrumentationRegistry.getArguments().getString("fieldStage");
        Assume.assumeNotNull(stage);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File root =
                new File(
                        context.getFilesDir(),
                        InstrumentationRegistry.getArguments()
                                .getString("fieldDirectory", "field-replay"));
        File[] groups = root.listFiles(File::isDirectory);
        assertNotNull(groups);
        Arrays.sort(groups);
        RecorderStore db = RecorderStore.get(context);
        try (PlateEngine engine = new PlateEngine(context.getAssets());
                PrintWriter output = new PrintWriter(new File(root, stage + ".jsonl"), "UTF-8")) {
            for (File group : groups) {
                Tracker tracker = new Tracker();
                Map<PlateEngine.Hit, Integer> positions = new IdentityHashMap<>();
                File[] images = group.listFiles((dir, name) -> name.endsWith(".jpg"));
                assertNotNull(images);
                Arrays.sort(images);
                JSONArray saves = new JSONArray(), frames = new JSONArray();
                for (int i = 0; i < images.length; i++) {
                    Bitmap frame = BitmapFactory.decodeFile(images[i].toString());
                    assertNotNull(frame);
                    long now = i * 200L;
                    JSONArray reads = new JSONArray();
                    for (Tracker.Track t : tracker.update(engine.analyze(frame), now)) {
                        PlateEngine.Hit h = t.hit;
                        positions.put(h, i);
                        reads.put(
                                new JSONObject()
                                        .put("track", t.id)
                                        .put("number", h.number)
                                        .put("region", h.region)
                                        .put("class", h.classification)
                                        .put("classAux", h.classificationAux)
                                        .put("classAuxConfidence", h.classificationAuxConfidence)
                                        .put("kana", h.kana)
                                        .put("kanaAux", h.kanaAux)
                                        .put("kanaAuxConfidence", h.kanaAuxConfidence)
                                        .put(
                                                "box",
                                                new JSONArray(
                                                        new double[] {
                                                            h.box.left,
                                                            h.box.top,
                                                            h.box.width(),
                                                            h.box.height()
                                                        })));
                        if (!stage.equals("baseline")
                                && t.photo == h
                                && t.jpeg == null
                                && !t.number.isEmpty()) t.jpeg = RecorderStore.encode(frame);
                        if (t.ready()) {
                            db.save("", t, frame, System.currentTimeMillis(), null);
                            t.saved = true;
                            boolean baseline = stage.equals("baseline");
                            String query =
                                    "SELECT event,at,payload,receiver,sent,NULL,error,first_at FROM"
                                        + " observation "
                                            + (baseline
                                                    ? "ORDER BY rowid DESC LIMIT 1"
                                                    : "WHERE event=?");
                            RecorderStore.Row row;
                            try (android.database.Cursor c =
                                    db.getReadableDatabase()
                                            .rawQuery(
                                                    query,
                                                    baseline ? null : new String[] {t.event})) {
                                assertTrue(c.moveToFirst());
                                row = new RecorderStore.Row(c);
                            }
                            saves.put(
                                    new JSONObject()
                                            .put("track", t.id)
                                            .put("i", i)
                                            .put("reading", row.reading)
                                            .put(
                                                    "photoFrame",
                                                    baseline ? i : positions.get(t.photo))
                                            .put("box", row.payload.getJSONArray("box")));
                        }
                    }
                    frames.put(reads);
                    frame.recycle();
                }
                output.println(
                        new JSONObject()
                                .put("id", group.getName())
                                .put("frames", frames)
                                .put("saves", saves));
                output.flush();
            }
        }
    }
}
