package jp.np1.platerecorder;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import android.graphics.*;
import android.location.Location;

import org.json.*;

import java.io.*;
import java.time.Instant;
import java.util.*;

final class RecorderStore extends SQLiteOpenHelper {
    private static RecorderStore instance;

    static synchronized RecorderStore get(Context c) {
        if (instance == null) instance = new RecorderStore(c.getApplicationContext());
        return instance;
    }

    private RecorderStore(Context c) {
        super(c, "recorder.db", null, 2);
    }

    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
                "CREATE TABLE receiver(id TEXT PRIMARY KEY, name TEXT NOT NULL, origin TEXT NOT"
                        + " NULL)");
        db.execSQL(
                "CREATE TABLE observation(event TEXT PRIMARY KEY, at INTEGER NOT NULL, payload TEXT"
                    + " NOT NULL, jpeg BLOB NOT NULL, receiver TEXT, sent INTEGER NOT NULL DEFAULT"
                    + " 0, error TEXT, first_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX chronology ON observation(first_at DESC)");
        db.execSQL("CREATE INDEX outbox ON observation(receiver,sent,at)");
    }

    public void onUpgrade(SQLiteDatabase db, int from, int to) {
        if (from == 1 && to == 2) {
            db.execSQL("ALTER TABLE observation ADD COLUMN first_at INTEGER NOT NULL DEFAULT 0");
            db.execSQL("UPDATE observation SET first_at=at");
            db.execSQL("DROP INDEX chronology");
            db.execSQL("CREATE INDEX chronology ON observation(first_at DESC)");
        } else throw new IllegalStateException("Unknown database version");
    }

    static final class Destination {
        final String id, name, origin;

        Destination(String id, String name, String origin) {
            this.id = id;
            this.name = name;
            this.origin = origin;
        }
    }

    List<Destination> destinations() {
        List<Destination> out = new ArrayList<>();
        try (Cursor c =
                getReadableDatabase()
                        .rawQuery("SELECT id,name,origin FROM receiver ORDER BY name,id", null)) {
            while (c.moveToNext())
                out.add(new Destination(c.getString(0), c.getString(1), c.getString(2)));
        }
        return out;
    }

    void pair(Destination d) {
        ContentValues v = new ContentValues();
        v.put("id", d.id);
        v.put("name", d.name);
        v.put("origin", d.origin);
        getWritableDatabase().replaceOrThrow("receiver", null, v);
    }

    static String selected(Context c) {
        return c.getSharedPreferences("recorder", 0).getString("target", "");
    }

    static void select(Context c, String id) {
        c.getSharedPreferences("recorder", 0).edit().putString("target", id).apply();
    }

    static final class Row {
        final String event, receiver, name, error;
        final long at, firstAt;
        final JSONObject payload, reading;
        final boolean sent, rejected;

        Row(Cursor c) throws JSONException {
            event = c.getString(0);
            at = c.getLong(1);
            payload = new JSONObject(c.getString(2));
            reading = payload.getJSONObject("reading");
            receiver = c.getString(3);
            sent = c.getInt(4) == 1;
            rejected = c.getInt(4) < 0;
            name = c.getString(5);
            error = c.getString(6);
            firstAt = c.getLong(7);
        }

        String status() {
            return receiver == null
                    ? "端末のみ"
                    : (name == null ? "NP1" : name)
                            + " · "
                            + (sent
                                    ? "送信済み"
                                    : rejected ? "送信不可" : error == null ? "送信待ち" : "再試行待ち");
        }

        String locationLabel() {
            JSONObject location = payload.optJSONObject("location");
            if (location == null) return "位置なし";
            if (location.optBoolean("estimated")) return "NP1履歴（推定）";
            return payload.optBoolean("importedPhoto") ? "写真GPS" : "位置あり";
        }

        String number() {
            String n = reading.optString("number");
            if (n.isEmpty() || n.length() > 4) return "";
            String padded = "・・・・".substring(n.length()) + n;
            return padded.substring(0, 2) + (n.length() == 4 ? "-" : " ") + padded.substring(2);
        }
    }

    List<Row> recent(int limit, int offset) {
        ArrayList<Row> out = new ArrayList<>();
        try (Cursor c =
                getReadableDatabase()
                        .rawQuery(
                                "SELECT event,at,payload,receiver,sent,name,error,first_at FROM"
                                    + " observation o LEFT JOIN receiver r ON r.id=o.receiver ORDER"
                                    + " BY first_at DESC,event LIMIT ? OFFSET ?",
                                new String[] {"" + limit, "" + offset})) {
            while (c.moveToNext()) out.add(new Row(c));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    int countBetween(long start, long end) {
        return (int)
                android.database.DatabaseUtils.longForQuery(
                        getReadableDatabase(),
                        "SELECT COUNT(*) FROM observation WHERE first_at >= ? AND first_at < ?",
                        new String[] {Long.toString(start), Long.toString(end)});
    }

    static String same(String a, String b) {
        return a.equals(b) ? a : "";
    }

    void save(String target, Tracker.Track track, Bitmap frame, long at, Location loc)
            throws Exception {
        PlateEngine.Hit h = track.hit, p = track.previous;
        JSONObject reading =
                new JSONObject()
                        .put("region", same(h.region, p.region))
                        .put("class", same(h.classification, p.classification))
                        .put("kana", same(h.kana, p.kana))
                        .put("number", h.number)
                        .put("confidence", Math.min(h.confidence, p.confidence));
        insert(
                target,
                UUID.randomUUID().toString().replace("-", ""),
                h.box,
                reading,
                encode(frame),
                at,
                at - (track.seen - track.agreementStart),
                track.agreement,
                loc,
                false,
                false);
    }

    int savePhoto(
            String target,
            String photoKey,
            List<PlateEngine.Hit> hits,
            Bitmap frame,
            long at,
            boolean importTime,
            Location loc)
            throws Exception {
        byte[] jpeg = encode(frame);
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            for (int i = 0; i < hits.size(); i++) {
                PlateEngine.Hit h = hits.get(i);
                String event =
                        UUID.nameUUIDFromBytes(
                                        (photoKey + "/" + i)
                                                .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                                .toString()
                                .replace("-", "");
                if (android.database.DatabaseUtils.longForQuery(
                                database,
                                "SELECT COUNT(*) FROM observation WHERE event=?",
                                new String[] {event})
                        != 0) continue;
                JSONObject reading =
                        new JSONObject()
                                .put("number", h.number)
                                .put("region", h.region)
                                .put("kana", h.kana)
                                .put("class", h.classification)
                                .put("confidence", h.confidence);
                insert(target, event, h.box, reading, jpeg, at, at, 1, loc, true, importTime);
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
        return hits.size();
    }

    private static byte[] encode(Bitmap frame) throws IOException {
        ByteArrayOutputStream photo = new ByteArrayOutputStream();
        if (!frame.compress(Bitmap.CompressFormat.JPEG, 82, photo))
            throw new IOException("画像を保存できません");
        return photo.toByteArray();
    }

    private void insert(
            String target,
            String event,
            RectF box,
            JSONObject reading,
            byte[] jpeg,
            long at,
            long firstAt,
            int sightings,
            Location loc,
            boolean photoImport,
            boolean importTime)
            throws Exception {
        int x = Math.min(1919, Math.round(box.left * 1920)),
                y = Math.min(1079, Math.round(box.top * 1080));
        int w = Math.max(1, Math.round(box.right * 1920) - x),
                height = Math.max(1, Math.round(box.bottom * 1080) - y);
        JSONObject data =
                new JSONObject()
                        .put("at", Instant.ofEpochMilli(at).toString())
                        .put("event", event)
                        .put("reading", reading)
                        .put("box", new JSONArray(new int[] {x, y, w, height}))
                        .put("sightings", sightings);
        if (photoImport) data.put("importedPhoto", true);
        if (importTime) data.put("importTime", true);
        if (loc != null) {
            JSONObject position =
                    new JSONObject()
                            .put("at", Instant.ofEpochMilli(loc.getTime()).toString())
                            .put("lat", loc.getLatitude())
                            .put("lon", loc.getLongitude());
            if ("np1-track".equals(loc.getProvider())) position.put("estimated", true);
            if (loc.hasAccuracy()) position.put("accuracyM", loc.getAccuracy());
            data.put("location", position);
        }
        ContentValues v = new ContentValues();
        v.put("event", event);
        v.put("at", at);
        v.put("first_at", firstAt);
        v.put("payload", data.toString());
        v.put("jpeg", jpeg);
        if (!target.isEmpty()) v.put("receiver", target);
        getWritableDatabase().insertOrThrow("observation", null, v);
    }

    byte[] image(String event) {
        try (Cursor c =
                getReadableDatabase()
                        .rawQuery(
                                "SELECT jpeg FROM observation WHERE event=?",
                                new String[] {event})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException("記録がありません");
            return c.getBlob(0);
        }
    }

    List<String> pending(String id, int limit) {
        List<String> events = new ArrayList<>();
        try (Cursor c =
                getReadableDatabase()
                        .rawQuery(
                                "SELECT event FROM observation WHERE receiver=? AND sent=0 ORDER BY"
                                        + " at LIMIT ?",
                                new String[] {id, "" + limit})) {
            while (c.moveToNext()) events.add(c.getString(0));
        }
        return events;
    }

    JSONObject packet(String event, String id) throws JSONException {
        try (Cursor c =
                getReadableDatabase()
                        .rawQuery(
                                "SELECT payload,jpeg FROM observation WHERE event=? AND receiver=?"
                                        + " AND sent=0",
                                new String[] {event, id})) {
            if (!c.moveToFirst()) throw new IllegalStateException("送信待ち記録が見つかりません");
            JSONObject wire = new JSONObject(c.getString(0));
            wire.remove("importTime");
            wire.remove("importedPhoto");
            return wire.put("receiver", id)
                    .put(
                            "jpeg",
                            android.util.Base64.encodeToString(
                                    c.getBlob(1), android.util.Base64.NO_WRAP));
        }
    }

    void result(String event, String error) {
        ContentValues v = new ContentValues();
        v.put("sent", error == null ? 1 : 0);
        v.put("error", error);
        getWritableDatabase().update("observation", v, "event=?", new String[] {event});
    }

    void rejected(String event, String error) {
        ContentValues v = new ContentValues();
        v.put("sent", -1);
        v.put("error", error);
        getWritableDatabase().update("observation", v, "event=?", new String[] {event});
    }

    int assign(String target) {
        ContentValues v = new ContentValues();
        v.put("receiver", target);
        return getWritableDatabase().update("observation", v, "receiver IS NULL", null);
    }
}
