package jp.np1.platerecorder;

import android.content.Context;
import android.graphics.Canvas;
import android.view.*;
import android.widget.*;

/** Pins the current day as the user scrolls through recognition records. */
final class HistoryScroll extends ScrollView {
    static final Object DAY_HEADING = new Object();

    HistoryScroll(Context context) {
        super(context);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        int top = getScrollY();
        if (top <= 0 || getChildCount() == 0) return;
        ViewGroup list = (ViewGroup) getChildAt(0);
        View heading = null;
        int y = top;
        for (int i = 0; i < list.getChildCount(); i++) {
            View item = list.getChildAt(i);
            if (item.getTag() != DAY_HEADING) continue;
            if (item.getTop() <= top) heading = item;
            else {
                if (heading != null) y = Math.min(top, item.getTop() - heading.getHeight());
                break;
            }
        }
        if (heading == null) return;
        canvas.save();
        canvas.translate(0, y);
        heading.draw(canvas);
        canvas.restore();
    }
}
