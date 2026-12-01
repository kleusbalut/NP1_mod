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
        super(c, "recorder.db", null, 1);
    }

    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
                "CREATE TABLE receiver(id TEXT PRIMARY KEY, name TEXT NOT NULL, origin TEXT NOT"
                        + " NULL)");
        db.execSQL(
                "CREATE TABLE observation(event TEXT PRIMARY KEY, at INTEGER NOT NULL, payload TEXT"
                    + " NOT NULL, jpeg BLOB NOT NULL, receiver TEXT, sent INTEGER NOT NULL DEFAULT"
                    + " 0, error TEXT)");
        db.execSQL("CREATE INDEX chronology ON observation(at DESC)");
        db.execSQL("CREATE INDEX outbox ON observation(receiver,sent,at)");
    }

    public void onUpgrade(SQLiteDatabase db, int from, int to) {
        throw new IllegalStateException("Unknown database version");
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
        final long at;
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

        String number() {
            String n = reading.optString("number");
            return n.length() == 4
                    ? n.substring(0, 2) + "-" + n.substring(2)
                    : "・・・・".substring(n.length()) + n;
        }
    }

    List<Row> recent(int limit, int offset) {
        ArrayList<Row> out = new ArrayList<>();
        try (Cursor c =
                getReadableDatabase()
                        .rawQuery(
                                "SELECT event,at,payload,receiver,sent,name,error FROM observation"
                                        + " o LEFT JOIN receiver r ON r.id=o.receiver ORDER BY at"
                                        + " DESC,event LIMIT ? OFFSET ?",
                                new String[] {"" + limit, "" + offset})) {
            while (c.moveToNext()) out.add(new Row(c));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return out;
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
        String event = UUID.randomUUID().toString().replace("-", "");
        int x = Math.min(1919, Math.round(h.box.left * 1920)),
                y = Math.min(1079, Math.round(h.box.top * 1080));
        int w = Math.max(1, Math.round(h.box.right * 1920) - x),
                height = Math.max(1, Math.round(h.box.bottom * 1080) - y);
        JSONObject data =
                new JSONObject()
                        .put("at", Instant.ofEpochMilli(at).toString())
                        .put("event", event)
                        .put("reading", reading)
                        .put("box", new JSONArray(new int[] {x, y, w, height}))
                        .put("sightings", track.agreement);
        if (loc != null) {
            JSONObject position =
                    new JSONObject()
                            .put("at", Instant.ofEpochMilli(loc.getTime()).toString())
                            .put("lat", loc.getLatitude())
                            .put("lon", loc.getLongitude());
            if (loc.hasAccuracy()) position.put("accuracyM", loc.getAccuracy());
            data.put("location", position);
        }
        ByteArrayOutputStream photo = new ByteArrayOutputStream();
        if (!frame.compress(Bitmap.CompressFormat.JPEG, 82, photo))
            throw new IOException("画像を保存できません");
        ContentValues v = new ContentValues();
        v.put("event", event);
        v.put("at", at);
        v.put("payload", data.toString());
        v.put("jpeg", photo.toByteArray());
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
            return new JSONObject(c.getString(0))
                    .put("receiver", id)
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
