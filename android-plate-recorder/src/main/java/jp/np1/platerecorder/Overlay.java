package jp.np1.platerecorder;

import android.content.Context;
import android.graphics.*;
import android.view.View;

import java.util.*;

final class Overlay extends View {
    static final class Mark {
        final RectF box;
        final String label;
        final boolean saved;

        Mark(Tracker.Track t) {
            box = new RectF(t.box);
            saved = t.saved;
            String n = t.saved ? t.previous.number : t.hit.number;
            label = "#" + t.id + "  " + t.state() + (n.isEmpty() ? "" : "   " + n);
        }
    }

    private List<Mark> marks = Collections.emptyList();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    Overlay(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
    }

    void show(List<Mark> values) {
        marks = values;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        for (Mark m : marks) {
            float x = m.box.left * getWidth(),
                    y = m.box.top * getHeight(),
                    r = m.box.right * getWidth(),
                    b = m.box.bottom * getHeight();
            float arm = Math.min(16 * density, Math.min((r - x) / 3, (b - y) / 3));
            int color = m.saved ? Screen.MINT : 0xffffc375;
            paint.setColor(color);
            paint.setStrokeWidth(2 * density);
            paint.setStyle(Paint.Style.STROKE);
            c.drawLines(
                    new float[] {
                        x, y + arm, x, y, x, y, x + arm, y, r - arm, y, r, y, r, y, r, y + arm, x,
                        b - arm, x, b, x, b, x + arm, b, r - arm, b, r, b, r, b - arm, r, b
                    },
                    paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setTextSize(12 * density);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            float width = paint.measureText(m.label) + 12 * density,
                    left = Math.max(0, Math.min(x, getWidth() - width)),
                    top = Math.max(0, y - 23 * density);
            paint.setColor(0xe8182729);
            c.drawRoundRect(
                    left, top, left + width, top + 21 * density, 4 * density, 4 * density, paint);
            paint.setColor(color);
            c.drawText(m.label, left + 6 * density, top + 15 * density, paint);
        }
    }
}
