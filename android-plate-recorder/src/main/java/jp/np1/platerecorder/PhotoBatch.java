package jp.np1.platerecorder;

import android.content.Context;
import android.location.Location;
import android.net.Uri;
import android.os.Bundle;

import java.util.*;

/** One import owns its choice of trace source, upload destination and retry identities. */
final class PhotoBatch {
    final Bundle state;
    volatile boolean running, stop;

    PhotoBatch(Bundle saved) {
        state = new Bundle(saved);
    }

    static PhotoBatch create(
            ArrayList<Uri> photos, String target, RecorderStore.Destination fallback) {
        Bundle b = new Bundle();
        b.putParcelableArrayList("photos", photos);
        b.putString("batch", UUID.randomUUID().toString());
        b.putLong("started", System.currentTimeMillis());
        b.putString("target", target);
        if (fallback != null) {
            b.putString("origin", fallback.origin);
            b.putString("receiver", fallback.id);
        }
        return new PhotoBatch(b);
    }

    synchronized Bundle snapshot() {
        return new Bundle(state);
    }

    void start(Context context) {
        if (running || state.getBoolean("done")) return;
        running = true;
        new Thread(() -> run(context.getApplicationContext()), "plate-photo-import").start();
    }

    private void run(Context context) {
        ArrayList<Uri> photos = state.getParcelableArrayList("photos");
        String target = state.getString("target"),
                key = state.getString("batch"),
                receiver = state.getString("receiver");
        RecorderStore db = RecorderStore.get(context);
        try (PlateEngine engine = new PlateEngine(context.getAssets())) {
            UploadJob.Endpoint endpoint =
                    receiver == null ? null : new UploadJob.Endpoint(state.getString("origin"));
            for (int index = state.getInt("processed"); index < photos.size() && !stop; index++) {
                int records = 0;
                String outcome = "failed", warning = null;
                boolean lookupFailed = false, timeMissing = false;
                try (ImportPhoto photo = ImportPhoto.open(context, photos.get(index))) {
                    List<PlateEngine.Hit> hits = engine.analyze(photo.image);
                    hits.removeIf(h -> h.number.isEmpty());
                    if (hits.isEmpty()) outcome = "unread";
                    else {
                        timeMissing = photo.taken <= 0;
                        long at = timeMissing ? state.getLong("started") : photo.taken;
                        Location loc = photo.gps;
                        if (loc != null) loc.setTime(at);
                        else if (endpoint != null && !timeMissing) {
                            try {
                                loc = endpoint.recordedPosition(receiver, at);
                            } catch (Exception e) {
                                lookupFailed = true;
                                warning = "NP1履歴を取得できません · " + message(e);
                            }
                        }
                        records =
                                db.savePhoto(
                                        target,
                                        key + "/" + index,
                                        hits,
                                        photo.image,
                                        at,
                                        timeMissing,
                                        loc);
                        outcome = loc == null ? "unlocated" : photo.gps != null ? "exif" : "track";
                        if (!target.isEmpty()) UploadJob.schedule(context);
                    }
                } catch (Exception e) {
                    warning = "写真を取り込めません · " + message(e);
                }
                synchronized (this) {
                    state.putInt("processed", index + 1);
                    add(outcome, 1);
                    add("plates", records);
                    if (lookupFailed) add("lookupFailed", 1);
                    if (timeMissing) add("noTime", 1);
                    if (warning != null) state.putString("warning", warning);
                }
            }
        } catch (Exception e) {
            synchronized (this) {
                state.putString("warning", message(e));
            }
        } finally {
            synchronized (this) {
                state.putBoolean("done", true);
                running = false;
            }
        }
    }

    private static String message(Exception e) {
        return e.getLocalizedMessage() == null
                ? e.getClass().getSimpleName()
                : e.getLocalizedMessage();
    }

    private void add(String key, int delta) {
        state.putInt(key, state.getInt(key) + delta);
    }
}
