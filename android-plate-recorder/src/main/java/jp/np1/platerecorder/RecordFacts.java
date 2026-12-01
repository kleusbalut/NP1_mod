package jp.np1.platerecorder;

import android.content.Context;
import android.view.*;

/** Wrap whole metadata fields at the edge of the history rail, like NP1CC's plate-meta. */
final class RecordFacts extends ViewGroup {
    private final int gap;

    RecordFacts(Context context) {
        super(context);
        gap = Math.round(8 * getResources().getDisplayMetrics().density);
    }

    private int arrange(int width, boolean place) {
        int x = 0, y = 0, lineHeight = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View field = getChildAt(i);
            if (!place)
                field.measure(
                        MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int w = field.getMeasuredWidth(), h = field.getMeasuredHeight();
            if (x > 0 && x + w > width) {
                x = 0;
                y += lineHeight + gap / 4;
                lineHeight = 0;
            }
            if (place) field.layout(x, y, x + w, y + h);
            x += w + gap;
            lineHeight = Math.max(lineHeight, h);
        }
        return y + lineHeight;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(width, resolveSize(arrange(width, false), heightSpec));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        arrange(r - l, true);
    }
}
