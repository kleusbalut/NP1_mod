package jp.np1.platerecorder;

import android.content.Context;
import android.graphics.*;
import android.view.View;

/** 2:1 Japanese plate; all coordinates are relative to the 132 dp NP1CC badge. */
final class PlateBadge extends View {
    private static final int TEXT = 0xff1f3a2c, MISSING = 0xffb0bbb1;
    private static final Typeface DIGITS = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private static final float[] CENTERS = {36, 58, 76, 94, 116};
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final String region, classification, kana, serial;

    PlateBadge(Context context, RecorderStore.Row row) {
        super(context);
        region = row.reading.optString("region");
        classification = row.reading.optString("class");
        kana = row.reading.optString("kana");
        serial = row.number();
        setContentDescription((region + " " + classification + " " + kana + " " + serial).trim());
    }

    private String field(String value, String missing) {
        pen.setColor(value.isEmpty() ? MISSING : TEXT);
        pen.setTypeface(value.isEmpty() ? Typeface.DEFAULT : Typeface.DEFAULT_BOLD);
        return value.isEmpty() ? missing : value;
    }

    private float fieldWidth(String text, int missingSlots) {
        pen.setTypeface(Typeface.DEFAULT_BOLD);
        return text.isEmpty() ? missingSlots * 13.8f : pen.measureText(text);
    }

    private void drawUpper(Canvas canvas, String text, int missingSlots, float left, float width) {
        String glyph = field(text, "？");
        if (!text.isEmpty()) canvas.drawText(text, left + width / 2, 21, pen);
        else
            for (int i = 0; i < missingSlots; i++)
                canvas.drawText(glyph, left + (i + .5f) * width / missingSlots, 21, pen);
    }

    @Override
    protected void onDraw(Canvas c) {
        c.save();
        c.scale(getWidth() / 132f, getHeight() / 66f);
        pen.setColor(0xff3d5a46);
        c.drawRoundRect(0, 0, 132, 66, 6.6f, 6.6f, pen);
        pen.setColor(0xffe9ede5);
        c.drawRoundRect(1.6f, 1.6f, 130.4f, 64.4f, 5, 5, pen);
        pen.setColor(0xffc5cdc4);
        c.drawCircle(21, 9.5f, 3, pen);
        c.drawCircle(111, 9.5f, 3, pen);
        pen.setTextSize(13.2f);
        pen.setTextAlign(Paint.Align.CENTER);
        float areaWidth = fieldWidth(region, 2), classWidth = fieldWidth(classification, 3);
        float total = areaWidth + 3 + classWidth;
        c.save();
        c.translate(66, 0);
        c.scale(Math.min(1, 90 / total), 1);
        drawUpper(c, region, 2, -total / 2, areaWidth);
        drawUpper(c, classification, 3, -total / 2 + areaWidth + 3, classWidth);
        c.restore();
        pen.setTextSize(14.5f);
        c.drawText(field(kana, "？"), 17, 48, pen);
        pen.setColor(TEXT);
        pen.setTypeface(DIGITS);
        pen.setTextSize(34.3f);
        for (int i = 0; i < serial.length(); i++) {
            if (serial.charAt(i) == '・') c.drawCircle(CENTERS[i], 39, 3.3f, pen);
            else c.drawText(serial, i, i + 1, CENTERS[i], 51, pen);
        }
        c.restore();
    }
}
