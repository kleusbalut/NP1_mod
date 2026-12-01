package jp.np1.platerecorder;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

abstract class Screen extends Activity {
    static final int BG = 0xff111318,
            PANEL = 0xff1b1f26,
            LINE = 0xff2d333c,
            INK = 0xffe6e9ee,
            MUTED = 0xffa2acbb,
            ACCENT = 0xff8cabff,
            MINT = 0xff6fcf9f;
    static final float RAIL = 1f / 2.25f;
    static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    static final DateTimeFormatter DAY = format("yyyy年M月d日(E)"),
            TIME = format("MM/dd HH:mm:ss"),
            CLOCK = format("HH:mm:ss");

    private static DateTimeFormatter format(String pattern) {
        return DateTimeFormatter.ofPattern(pattern, Locale.JAPAN).withZone(JST);
    }

    static Instant firstSeen(RecorderStore.Row r) {
        return Instant.ofEpochMilli(r.firstAt);
    }

    static String interval(RecorderStore.Row r) {
        Instant start = firstSeen(r), end = Instant.ofEpochMilli(r.at);
        String time = TIME.format(start);
        if (time.equals(TIME.format(end))) return time;
        return time + "〜" + (DAY.format(start).equals(DAY.format(end)) ? CLOCK : TIME).format(end);
    }

    int dayTotal(RecorderStore.Row row) {
        LocalDate day = firstSeen(row).atZone(JST).toLocalDate();
        return db.countBetween(
                day.atStartOfDay(JST).toInstant().toEpochMilli(),
                day.plusDays(1).atStartOfDay(JST).toInstant().toEpochMilli());
    }

    LinearLayout root;
    RecorderStore db;

    int railInset() {
        return getResources().getConfiguration().screenWidthDp >= 1100 ? 16 : 8;
    }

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
        TextView v = label(s, 14, ACCENT);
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
        View rule = new View(this);
        rule.setBackgroundColor(LINE);
        rail.addView(rule, -1, d(1));
        for (int i = 0; i < 4; i++) {
            String name = new String[] {"カメラ", "地図", "取込", "設定"}[i];
            int iconId =
                    new int[] {
                                R.drawable.ic_camera,
                                R.drawable.ic_map,
                                R.drawable.ic_image,
                                R.drawable.ic_settings
                            }
                            [i];
            Class<?> target =
                    new Class<?>[] {
                                CaptureActivity.class,
                                HistoryActivity.class,
                                PhotoImportActivity.class,
                                SettingsActivity.class
                            }
                            [i];
            boolean active = i == (map ? 1 : 0);
            int color = active ? ACCENT : MUTED;
            LinearLayout cell = column();
            View indicator = new View(this);
            if (active) indicator.setBackgroundColor(ACCENT);
            cell.addView(indicator, -1, d(2));
            LinearLayout tab = line();
            tab.setGravity(Gravity.CENTER);
            tab.addView(icon(iconId, color), d(16), d(16));
            TextView title = label(name, 12, color);
            title.setPadding(d(5), 0, 0, 0);
            tab.addView(title);
            cell.addView(tab, -1, -1);
            cell.setFocusable(true);
            cell.setSelected(active);
            cell.setContentDescription(i == 2 ? "写真を取り込む" : name);
            cell.setOnClickListener(v -> openScreen(target));
            weight(nav, cell, 1);
        }
        rail.addView(nav, -1, d(44));
    }

    void dayLabel(LinearLayout parent, String day, int total) {
        LinearLayout header = line();
        pad(header, 10, 9);
        TextView date = label(day, 13, INK);
        date.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(date, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(label(total + " 件", 12, MUTED));
        LinearLayout section = column();
        section.setTag(HistoryScroll.DAY_HEADING);
        section.setBackgroundColor(PANEL);
        section.addView(header);
        View rule = new View(this);
        rule.setBackgroundColor(LINE);
        section.addView(rule, -1, d(1));
        parent.addView(section);
    }

    void emptyHistory(LinearLayout parent) {
        LinearLayout empty = column();
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(d(8), d(22), d(8), d(14));
        ImageView scanner = icon(R.drawable.ic_scan, ACCENT);
        scanner.setBackground(shape(0xff222c47, 14, 0));
        pad(scanner, 11, 11);
        empty.addView(scanner, d(46), d(46));
        TextView text = label("まだ記録がありません", 14, MUTED);
        text.setPadding(0, d(12), 0, 0);
        empty.addView(text);
        parent.addView(empty, -1, -2);
    }

    LinearLayout recordCard(RecorderStore.Row r, boolean selected) {
        LinearLayout card = line();
        int railWidth =
                Math.round(
                        getResources().getConfiguration().screenWidthDp
                                * (this instanceof CaptureActivity ? .37f : RAIL));
        boolean compact = railWidth < 490;
        int plateWidth = Math.min(132, Math.max(76, Math.round(railWidth * .265f)));
        pad(card, compact ? 7 : 12, compact ? 6 : 10);
        card.setBackground(shape(PANEL, 8, selected ? ACCENT : LINE));
        card.addView(new PlateBadge(this, r), d(plateWidth), d(plateWidth / 2f));
        VehicleThumbnail crop = new VehicleThumbnail(this, r);
        crop.setContentDescription(r.number() + " の切り抜き画像を開く");
        crop.setOnClickListener(v -> detail(r));
        crop.setBackground(shape(PANEL, 5, 0));
        crop.setClipToOutline(true);
        LinearLayout.LayoutParams photoSize =
                new LinearLayout.LayoutParams(d(plateWidth * .58f), d(plateWidth / 2f));
        photoSize.leftMargin = d(compact ? 4 : 6);
        card.addView(crop, photoSize);

        LinearLayout meta = column();
        meta.setPadding(d(compact ? 7 : 14), 0, 0, 0);
        RecordFacts facts = new RecordFacts(this);
        int fontSize = compact ? 11 : 12;
        facts.addView(
                label(
                        interval(r) + (r.payload.optBoolean("importTime") ? "（取込時刻）" : ""),
                        fontSize,
                        MUTED));
        facts.addView(label(r.payload.optInt("sightings") + "回検出", fontSize, MUTED));
        facts.addView(
                label(
                        "精度 " + Math.round(r.reading.optDouble("confidence") * 100) + "%",
                        fontSize,
                        MUTED));
        boolean hasFix = r.payload.optJSONObject("location") != null;
        facts.addView(label(r.locationLabel(), fontSize, hasFix ? MUTED : 0xffe2b56c));
        meta.addView(facts, -1, -2);

        LinearLayout image = line();
        image.setMinimumHeight(d(compact ? 28 : 32));
        image.setFocusable(true);
        image.setContentDescription("画像を見る");
        image.setOnClickListener(v -> detail(r));
        image.addView(icon(R.drawable.ic_image, ACCENT), d(14), d(14));
        TextView link = label("画像を見る", 12, ACCENT);
        link.setTypeface(Typeface.DEFAULT_BOLD);
        link.setPadding(d(5), 0, 0, 0);
        image.addView(link);
        meta.addView(image);
        card.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        return card;
    }

    void detail(RecorderStore.Row r) {
        LinearLayout body = column();
        pad(body, 16, 12);
        body.setBackground(shape(PANEL, 12, LINE));
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout header = line();
        TextView title =
                label(
                        (r.reading.optString("region")
                                        + " "
                                        + r.reading.optString("class")
                                        + " "
                                        + r.reading.optString("kana")
                                        + " "
                                        + r.number())
                                .trim(),
                        20,
                        INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(action("閉じる", dialog::dismiss));
        body.addView(header);
        LinearLayout images = line();
        ImageView photo = new ImageView(this);
        photo.setContentDescription("撮影画像");
        byte[] bytes = db.image(r.event);
        org.json.JSONArray box = r.payload.optJSONArray("box");
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inMutable = true;
        Bitmap full = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        Bitmap crop = VehicleThumbnail.crop(bytes, box);
        if (full != null && crop != null) {
            Canvas canvas = new Canvas(full);
            canvas.scale(full.getWidth() / 1920f, full.getHeight() / 1080f);
            Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setColor(0xffe8590c);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(4);
            canvas.drawRect(
                    box.optInt(0) - 2,
                    box.optInt(1) - 2,
                    box.optInt(0) + box.optInt(2) + 2,
                    box.optInt(1) + box.optInt(3) + 2,
                    stroke);
        }
        photo.setImageBitmap(full);
        weight(images, photo, 2.5f);
        if (crop != null) {
            LinearLayout inset = column();
            inset.setGravity(Gravity.CENTER);
            pad(inset, 8, 0);
            inset.addView(label("検出部分", 12, MUTED));
            ImageView enlarged = new ImageView(this);
            enlarged.setContentDescription("プレートの切り抜き");
            enlarged.setImageBitmap(crop);
            inset.addView(enlarged, -1, d(95));
            weight(images, inset, 1);
        }
        body.addView(
                images, -1, d(Math.min(330, getResources().getConfiguration().screenHeightDp / 2)));
        Instant captured = Instant.ofEpochMilli(r.at);
        TextView info =
                label(
                        DAY.format(captured)
                                + " "
                                + CLOCK.format(captured)
                                + (r.payload.optBoolean("importTime") ? "（取込時刻）" : "")
                                + "   ·   "
                                + r.status()
                                + (r.error != null ? "\n" + r.error : ""),
                        13,
                        MUTED);
        pad(info, 0, 6);
        body.addView(info);
        dialog.setContentView(body);
        Window window = dialog.getWindow();
        window.setBackgroundDrawableResource(android.R.color.transparent);
        window.getDecorView()
                .setSystemUiVisibility(getWindow().getDecorView().getSystemUiVisibility());
        window.setLayout(
                Math.min(d(960), Math.round(root.getWidth() * .90f)),
                WindowManager.LayoutParams.WRAP_CONTENT);
        dialog.show();
    }

    void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
