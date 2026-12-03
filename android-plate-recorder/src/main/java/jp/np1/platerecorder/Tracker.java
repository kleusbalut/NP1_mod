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
        String persistedRegion = "", persistedClassification = "", persistedKana = "";
        final String event = UUID.randomUUID().toString().replace("-", "");
        final Votes region = new Votes(), classification = new Votes(), kana = new Votes();
        float confidence;
        long firstAt;
        int photoVersion;

        void observe(PlateEngine.Hit current, long now) {
            hit = current;
            if (current.number.isEmpty() && !number.isEmpty()) {
                // Keep harvesting optional fields after the main number has
                // been established.  OCR can lose a digit transiently even
                // while a later view makes the upper row or kana clearer.
                region.add(current.region, current.regionProof, current.regionText);
                classification.add(
                        current.classification,
                        current.classificationProof,
                        current.classificationText);
                kana.add(current.kana, current.kanaProof, current.kanaText);
                if ((!current.region.isEmpty()
                                || !current.classification.isEmpty()
                                || !current.kana.isEmpty())
                        && (photo == null || quality(current) > quality(photo))) {
                    photo = current;
                    photoVersion++;
                    jpeg = null;
                }
                return;
            }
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
            region.add(current.region, current.regionProof, current.regionText);
            classification.add(
                    current.classification,
                    current.classificationProof,
                    current.classificationText);
            kana.add(current.kana, current.kanaProof, current.kanaText);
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
            return regionValue()
                    + "|"
                    + classificationValue()
                    + "|"
                    + kanaValue()
                    + "|"
                    + Math.round(confidence * 100)
                    + "|"
                    + photoVersion;
        }

        private String retained(Votes votes, String persistedValue) {
            String current = votes.value();
            return current.isEmpty() ? persistedValue : current;
        }

        String regionValue() {
            return retained(region, persistedRegion);
        }

        String classificationValue() {
            return retained(classification, persistedClassification);
        }

        String kanaValue() {
            return retained(kana, persistedKana);
        }

        void markPersisted() {
            String value = region.value();
            if (!value.isEmpty()) persistedRegion = value;
            value = classification.value();
            if (!value.isEmpty()) persistedClassification = value;
            value = kana.value();
            if (!value.isEmpty()) persistedKana = value;
            persisted = snapshot();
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
        final Set<String> proven = new HashSet<>();
        final Set<String> strongText = new HashSet<>();
        int total;

        void clear() {
            counts.clear();
            proven.clear();
            strongText.clear();
            total = 0;
        }

        void add(String value, boolean proof, boolean text) {
            if (value.isEmpty()) return;
            counts.put(value, counts.getOrDefault(value, 0) + 1);
            if (proof) proven.add(value);
            if (text) strongText.add(value);
            total++;
        }

        String value() {
            // Agreement between independent readers is stronger evidence than
            // repeated guesses from one reader on adjacent video frames.
            // Prefer a sole independently-proven value, but abstain when the
            // independent readers themselves disagree.
            String provenValue = "";
            int provenCount = 0, secondCount = 0;
            for (String value : proven) {
                if (!counts.containsKey(value)) continue;
                int count = counts.get(value);
                if (count > provenCount) {
                    secondCount = provenCount;
                    provenCount = count;
                    provenValue = value;
                } else if (count > secondCount) {
                    secondCount = count;
                }
            }
            if (!provenValue.isEmpty()
                    && (proven.size() == 1 || provenCount >= 2 && provenCount > secondCount))
                return provenValue;
            if (proven.size() > 1) return "";
            for (Map.Entry<String, Integer> e : counts.entrySet())
                if ((e.getValue() >= 2 && 3L * e.getValue() >= 2L * total)
                        || (counts.size() == 1
                                && (proven.contains(e.getKey())
                                        || strongText.contains(e.getKey())))) return e.getKey();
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
