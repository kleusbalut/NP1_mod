package jp.np1.platerecorder;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.*;

abstract class Screen extends Activity {
    static final int BG = 0xff101b20,
            PANEL = 0xff192a30,
            LINE = 0xff30434a,
            INK = 0xfff1f5ef,
            MUTED = 0xffa3b9ba,
            MINT = 0xff79e5bf,
            PAPER = 0xfff3f4e8,
            GREEN = 0xff214e3a;
    LinearLayout root;
    RecorderStore db;

    int d(float v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    public void onCreate(Bundle state) {
        super.onCreate(state);
        db = RecorderStore.get(this);
        root = column();
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);
        setContentView(root);
    }

    LinearLayout column() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    LinearLayout line() {
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    TextView label(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    GradientDrawable shape(int fill, int radius, int border) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(d(radius));
        if (border != 0) g.setStroke(d(1), border);
        return g;
    }

    void pad(View v, int h, int y) {
        v.setPadding(d(h), d(y), d(h), d(y));
    }

    void weight(LinearLayout row, View v, float weight) {
        row.addView(v, new LinearLayout.LayoutParams(0, -1, weight));
    }

    TextView action(String s, Runnable run) {
        TextView v = label(s, 14, MINT);
        v.setGravity(Gravity.CENTER);
        pad(v, 10, 0);
        v.setMinHeight(d(44));
        v.setFocusable(true);
        v.setOnClickListener(w -> run.run());
        return v;
    }

    void immersive() {
        getWindow()
                .getDecorView()
                .setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    void openScreen(Class<?> type) {
        if (getClass() != type)
            startActivity(new Intent(this, type).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    ImageView icon(int resource, int color) {
        ImageView v = new ImageView(this);
        v.setImageResource(resource);
        v.setColorFilter(color);
        return v;
    }

    ImageButton iconAction(int resource, String description, Runnable onClick) {
        ImageButton v = new ImageButton(this);
        v.setImageResource(resource);
        v.setColorFilter(INK);
        v.setContentDescription(description);
        v.setOnClickListener(w -> onClick.run());
        v.setBackground(shape(PANEL, 12, LINE));
        pad(v, 11, 11);
        return v;
    }

    void railNav(LinearLayout rail, boolean map) {
        LinearLayout nav = line();
        LinearLayout modes = line();
        pad(modes, 3, 3);
        modes.setBackground(shape(0xff0b1518, 14, LINE));
        nav.addView(modes, new LinearLayout.LayoutParams(0, d(41), 1));
        for (int i = 0; i < 2; i++) {
            boolean isMap = i == 1, active = isMap == map;
            String name = isMap ? "地図" : "カメラ";
            LinearLayout tab = line();
            tab.setGravity(Gravity.CENTER);
            tab.setFocusable(true);
            tab.setSelected(active);
            tab.setContentDescription(name);
            tab.setOnClickListener(
                    v -> openScreen(isMap ? HistoryActivity.class : CaptureActivity.class));
            int color = active ? 0xff12362c : MUTED;
            if (active) tab.setBackground(shape(MINT, 11, 0));
            tab.addView(
                    icon(isMap ? R.drawable.ic_map : R.drawable.ic_camera, color), d(16), d(16));
            TextView title = label(name, 12, color);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setPadding(d(5), 0, 0, 0);
            tab.addView(title);
            weight(modes, tab, 1);
        }
        LinearLayout.LayoutParams gear = new LinearLayout.LayoutParams(d(41), d(41));
        gear.leftMargin = d(8);
        nav.addView(
                iconAction(R.drawable.ic_settings, "設定", () -> openScreen(SettingsActivity.class)),
                gear);
        rail.addView(nav);
    }

    TextView railHeading(LinearLayout rail, String title) {
        LinearLayout row = line();
        row.setPadding(0, d(17), 0, d(9));
        TextView heading = label(title, 20, INK);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        TextView count = label("", 12, MINT);
        count.setTypeface(Typeface.MONOSPACE);
        row.addView(count);
        rail.addView(row);
        return count;
    }

    void dayLabel(LinearLayout parent, String day) {
        TextView date = label(day, 11, MUTED);
        date.setLetterSpacing(.06f);
        date.setPadding(d(2), d(9), 0, d(2));
        parent.addView(date);
    }

    void emptyHistory(LinearLayout parent) {
        LinearLayout empty = column();
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(d(8), d(22), d(8), d(14));
        ImageView scanner = icon(R.drawable.ic_scan, MINT);
        scanner.setBackground(shape(0xff1b3533, 14, 0));
        pad(scanner, 11, 11);
        empty.addView(scanner, d(46), d(46));
        TextView text = label("まだ記録がありません", 14, MUTED);
        text.setPadding(0, d(12), 0, 0);
        empty.addView(text);
        parent.addView(empty, -1, -2);
    }

    LinearLayout recordCard(RecorderStore.Row r, boolean selected) {
        LinearLayout card = line();
        pad(card, 10, 8);
        card.setBackground(shape(selected ? 0xff23403e : PANEL, 12, selected ? MINT : LINE));
        LinearLayout plate = column();
        plate.setGravity(Gravity.CENTER);
        plate.setBackground(shape(PAPER, 5, 0));
        pad(plate, 5, 3);
        TextView upper =
                label(
                        (r.reading.optString("region") + " " + r.reading.optString("class")).trim(),
                        11,
                        GREEN);
        LinearLayout lower = line();
        TextView kana = label(r.reading.optString("kana") + " ", 12, GREEN);
        TextView number = label(r.number(), 22, GREEN);
        number.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        upper.setGravity(Gravity.CENTER);
        lower.setGravity(Gravity.CENTER);
        plate.addView(upper);
        lower.addView(kana);
        lower.addView(number);
        plate.addView(lower);
        FrameLayout plateFrame = new FrameLayout(this);
        plateFrame.addView(plate, -1, -1);
        for (int gravity : new int[] {Gravity.LEFT, Gravity.RIGHT}) {
            View bolt = new View(this);
            bolt.setBackground(shape(0xff9daf9f, 2, 0));
            FrameLayout.LayoutParams at =
                    new FrameLayout.LayoutParams(d(3), d(3), gravity | Gravity.TOP);
            at.setMargins(d(6), d(6), d(6), 0);
            plateFrame.addView(bolt, at);
        }
        card.addView(plateFrame, d(105), d(50));
        LinearLayout meta = column();
        pad(meta, 8, 0);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        meta.addView(
                label(
                        new SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(new Date(r.at)),
                        15,
                        INK));
        TextView status = label(r.status(), 11, MUTED);
        status.setSingleLine();
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setPadding(0, d(3), 0, 0);
        meta.addView(status);
        card.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        if (getResources().getConfiguration().screenWidthDp * .37 >= 270) {
            VehicleThumbnail thumbnail = new VehicleThumbnail(this, r);
            thumbnail.setBackground(shape(0xff2e4347, 7, 0));
            thumbnail.setClipToOutline(true);
            card.addView(thumbnail, d(40), d(46));
        }
        return card;
    }

    void detail(RecorderStore.Row r) {
        LinearLayout body = column();
        pad(body, 16, 10);
        ImageView photo = new ImageView(this);
        photo.setAdjustViewBounds(true);
        byte[] bytes = db.image(r.event);
        photo.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.length));
        body.addView(photo, -1, d(165));
        TextView info =
                label(
                        DateFormat.getDateTimeInstance().format(new Date(r.at))
                                + "   ·   "
                                + r.status()
                                + (r.error != null ? "\n" + r.error : ""),
                        13,
                        MUTED);
        pad(info, 0, 6);
        body.addView(info);
        new AlertDialog.Builder(this)
                .setTitle(
                        (r.reading.optString("region")
                                        + " "
                                        + r.reading.optString("class")
                                        + " "
                                        + r.reading.optString("kana")
                                        + " "
                                        + r.number())
                                .trim())
                .setView(body)
                .setPositiveButton("閉じる", null)
                .show();
    }

    void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
