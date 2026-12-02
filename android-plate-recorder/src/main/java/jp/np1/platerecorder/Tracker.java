package jp.np1.platerecorder;

import android.graphics.RectF;

import java.util.*;

final class Tracker {
    static final class Track {
        final int id;
        RectF box;
        long seen, agreementStart, lastRead;
        int agreement;
        boolean saved;
        PlateEngine.Hit hit, photo;
        byte[] jpeg;
        String number = "", persisted = "";
        final String event = UUID.randomUUID().toString().replace("-", "");
        final Votes region = new Votes(), classification = new Votes(), kana = new Votes();
        float confidence;
        long firstAt;
        int photoVersion;

        void observe(PlateEngine.Hit current, long now) {
            hit = current;
            if (current.number.isEmpty() && (saved || now - lastRead <= 650)) return;
            if (!current.number.isEmpty()) lastRead = now;
            if (current.number.isEmpty() || !current.number.equals(number)) {
                number = current.number;
                agreement = 0;
                agreementStart = now;
                region.clear();
                classification.clear();
                kana.clear();
                photo = null;
                jpeg = null;
                confidence = 0;
            }
            if (number.isEmpty()) return;
            agreement++;
            confidence = Math.max(confidence, current.confidence);
            region.add(current.region);
            classification.add(current.classification);
            kana.add(current.kana);
            if (photo == null || quality(current) > quality(photo)) {
                photo = current;
                photoVersion++;
                jpeg = null;
            }
        }

        private int quality(PlateEngine.Hit h) {
            int fields =
                    (h.region.isEmpty() ? 0 : 1)
                            + (h.classification.isEmpty() ? 0 : 1)
                            + (h.kana.isEmpty() ? 0 : 1);
            int confirmed =
                    (matches(h.region, region) ? 1 : 0)
                            + (matches(h.classification, classification) ? 1 : 0)
                            + (matches(h.kana, kana) ? 1 : 0);
            return confirmed * 4000000
                    + fields * 1000000
                    + Math.round(h.confidence * 100) * 1000
                    + Math.min(999, Math.round(h.box.width() * 1000));
        }

        private boolean matches(String value, Votes votes) {
            return !value.isEmpty() && value.equals(votes.value());
        }

        String snapshot() {
            return region.value()
                    + "|"
                    + classification.value()
                    + "|"
                    + kana.value()
                    + "|"
                    + Math.round(confidence * 100)
                    + "|"
                    + photoVersion;
        }

        Track(int id) {
            this.id = id;
        }

        boolean ready() {
            return agreement >= 2 && (!saved || !snapshot().equals(persisted));
        }

        String state() {
            return saved ? "記録済み" : agreement > 0 ? "照合中" : "追跡中";
        }
    }

    static final class Votes {
        final Map<String, Integer> counts = new HashMap<>();
        int total;

        void clear() {
            counts.clear();
            total = 0;
        }

        void add(String value) {
            if (value.isEmpty()) return;
            counts.put(value, counts.getOrDefault(value, 0) + 1);
            total++;
        }

        String value() {
            for (Map.Entry<String, Integer> e : counts.entrySet())
                if (e.getValue() >= 2 && 3L * e.getValue() >= 2L * total) return e.getKey();
            return "";
        }
    }

    private final List<Track> active = new ArrayList<>();
    private int sequence;

    void reset() {
        active.clear();
    }

    List<Track> update(List<PlateEngine.Hit> hits, long now) {
        active.removeIf(t -> now - t.seen > 1800);
        List<Track> visible = new ArrayList<>();
        for (PlateEngine.Hit hit : hits) {
            Track best = null;
            float top = .12f;
            for (Track track : active) {
                if (visible.contains(track)) continue;
                float overlap = PlateEngine.iou(track.box, hit.box);
                if (overlap <= top
                        && hit.number.equals(track.number)
                        && !hit.number.isEmpty()
                        && now - track.seen <= 450) {
                    float dx =
                            Math.abs(hit.box.centerX() - track.box.centerX()) / track.box.width();
                    float dy =
                            Math.abs(hit.box.centerY() - track.box.centerY()) / track.box.height();
                    float scale = hit.box.width() / track.box.width();
                    if (dx < 1.8f && dy < .85f && scale > .65f && scale < 1.55f)
                        overlap = Math.max(overlap, .23f - .035f * dx - .045f * dy);
                }
                if (overlap <= top) continue;
                if (track.saved && !hit.number.isEmpty() && !track.number.equals(hit.number))
                    continue;
                best = track;
                top = overlap;
            }
            if (best == null) {
                best = new Track(++sequence);
                active.add(best);
            }
            best.seen = now;
            best.box = new RectF(hit.box);
            best.observe(hit, now);
            visible.add(best);
        }
        return visible;
    }
}
