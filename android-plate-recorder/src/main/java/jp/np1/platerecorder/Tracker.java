package jp.np1.platerecorder;

import android.graphics.RectF;

import java.util.*;

final class Tracker {
    static final class Track {
        final int id;
        RectF box;
        long seen, agreementStart;
        int agreement;
        boolean saved;
        PlateEngine.Hit previous, hit;

        Track(int id) {
            this.id = id;
        }

        boolean ready() {
            return !saved && agreement >= 2;
        }

        String state() {
            return saved ? "記録済み" : agreement > 0 ? "照合中" : "追跡中";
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
                if (overlap <= top) continue;
                if (track.saved
                        && !hit.number.isEmpty()
                        && !track.previous.number.equals(hit.number)) continue;
                best = track;
                top = overlap;
            }
            if (best == null) {
                best = new Track(++sequence);
                active.add(best);
            }
            best.seen = now;
            best.box = new RectF(hit.box);
            if (!best.saved) {
                best.agreement =
                        !hit.number.isEmpty()
                                ? (best.hit != null && hit.number.equals(best.hit.number)
                                        ? best.agreement + 1
                                        : 1)
                                : 0;
                if (best.agreement <= 1) best.agreementStart = now;
                best.previous = best.hit;
            }
            best.hit = hit;
            visible.add(best);
        }
        return visible;
    }
}
