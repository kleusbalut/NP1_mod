package jp.np1.platerecorder;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;

import java.util.*;

public class PhotoImportActivity extends Screen {
    private static final int PICK = 1, LOCATION_PERMISSION = 2;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private ArrayList<Uri> chosen = new ArrayList<>();
    private PhotoBatch batch;
    private int mode = -1, deviceIndex;
    private LinearLayout body;
    private List<RecorderStore.Destination> devices;
    private int displayedProgress = -1;
    private boolean displayedStop;
    private final Runnable progress = this::renderProgress;

    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        devices = db.destinations();
        for (int i = 0; i < devices.size(); i++)
            if (devices.get(i).id.equals(RecorderStore.selected(this))) deviceIndex = i;
        if (saved != null) {
            chosen = saved.getParcelableArrayList("chosen");
            if (chosen == null) chosen = new ArrayList<>();
            mode = saved.getInt("mode", -1);
            for (int i = 0; i < devices.size(); i++)
                if (devices.get(i).id.equals(saved.getString("device"))) deviceIndex = i;
        }
        batch = (PhotoBatch) getLastNonConfigurationInstance();
        if (batch == null && saved != null && saved.containsKey("job"))
            batch = new PhotoBatch(saved.getBundle("job"));
        LinearLayout bar = line();
        pad(bar, 12, 4);
        bar.addView(iconAction(R.drawable.ic_back, "戻る", this::onBackPressed), d(44), d(44));
        TextView title = label("写真の取り込み", 20, INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        pad(title, 12, 0);
        bar.addView(title);
        root.addView(bar);
        ScrollView scroller = new ScrollView(this);
        root.addView(scroller, -1, -1);
        FrameLayout wrap = new FrameLayout(this);
        scroller.addView(wrap);
        body = column();
        pad(body, 16, 12);
        int width = Math.min(640, getResources().getConfiguration().screenWidthDp);
        wrap.addView(
                body,
                new FrameLayout.LayoutParams(
                        d(width), -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        if (batch == null) form();
        else batch.start(this);
    }

    private void form() {
        body.removeAllViews();
        TextView select =
                action(chosen.isEmpty() ? "端末の写真を選ぶ" : chosen.size() + "枚を選択中　·　選び直す", this::pick);
        select.setBackground(shape(PANEL, 8, LINE));
        body.addView(select, -1, d(52));
        if (chosen.isEmpty()) {
            TextView hint = label("写真を複数選んで、写っているナンバーをまとめて認識できます。", 14, MUTED);
            pad(hint, 4, 12);
            body.addView(hint);
            return;
        }
        TextView heading = label("写真に位置情報がない場合", 15, INK);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        pad(heading, 2, 12);
        body.addView(heading);
        RadioGroup group = new RadioGroup(this);
        group.setBackground(shape(PANEL, 8, LINE));
        body.addView(group);
        RadioButton photo = option(group, "位置なしで記録", 0);
        RadioButton trace = option(group, "NP1の走行履歴から補う", 1);
        trace.setEnabled(!devices.isEmpty());
        if (mode == 0) photo.setChecked(true);
        else if (mode == 1 && !devices.isEmpty()) trace.setChecked(true);
        if (mode == 1 && devices.isEmpty()) mode = -1;
        if (devices.isEmpty()) {
            TextView hint = label("NP1の走行履歴を使うには、設定でNP1を登録してください。", 13, MUTED);
            pad(hint, 4, 8);
            body.addView(hint);
        }
        if (mode == 1) {
            TextView source = label("位置履歴を参照するNP1", 13, MUTED);
            pad(source, 2, 8);
            body.addView(source);
            Spinner spinner = new Spinner(this);
            List<String> names = new ArrayList<>();
            for (RecorderStore.Destination d : devices)
                names.add(d.name + "　" + d.id.substring(0, 8));
            ArrayAdapter<String> options =
                    new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
            options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spinner.setAdapter(options);
            spinner.setSelection(deviceIndex);
            spinner.setContentDescription("位置履歴を参照するNP1");
            spinner.setOnItemSelectedListener(
                    new AdapterView.OnItemSelectedListener() {
                        public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                            deviceIndex = pos;
                        }

                        public void onNothingSelected(AdapterView<?> p) {}
                    });
            body.addView(spinner, -1, d(44));
        }
        String target = RecorderStore.selected(this), name = "この端末のみ";
        for (RecorderStore.Destination d : devices) if (d.id.equals(target)) name = d.name;
        TextView note =
                label(
                        "写真のGPSを優先します。"
                                + (mode == 1 ? "撮影時刻の前後30秒に測位点があれば、最も近い点を使います。" : "")
                                + "\n保存先　"
                                + name,
                        13,
                        MUTED);
        pad(note, 2, 10);
        body.addView(note);
        TextView begin = action("取り込み開始", this::authorize);
        begin.setBackground(shape(0xff222c47, 8, LINE));
        begin.setEnabled(mode >= 0);
        begin.setAlpha(mode >= 0 ? 1 : .55f);
        body.addView(begin);
    }

    private RadioButton option(RadioGroup group, String caption, int value) {
        RadioButton r = new RadioButton(this);
        r.setText(caption);
        r.setTextColor(INK);
        r.setMinHeight(d(46));
        group.addView(r);
        r.setOnClickListener(
                v -> {
                    mode = value;
                    form();
                });
        return r;
    }

    void pick() {
        Intent picker =
                new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("image/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(picker, PICK);
        } catch (ActivityNotFoundException e) {
            toast("この端末で写真選択画面を開けません");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK || result != RESULT_OK || data == null) return;
        LinkedHashSet<Uri> uris = new LinkedHashSet<>();
        if (data.getData() != null) uris.add(data.getData());
        if (data.getClipData() != null)
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri uri = data.getClipData().getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
        if (!uris.isEmpty()) {
            chosen = new ArrayList<>(uris);
            mode = -1;
            batch = null;
            form();
        }
    }

    private void authorize() {
        if (batch != null || mode < 0 || chosen.isEmpty()) return;
        if (Build.VERSION.SDK_INT >= 29
                && checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[] {Manifest.permission.ACCESS_MEDIA_LOCATION}, LOCATION_PERMISSION);
        } else startBatch();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != LOCATION_PERMISSION || results.length == 0) return;
        if (results[0] != PackageManager.PERMISSION_GRANTED) toast("写真から読み取れる位置情報だけを使用します");
        startBatch();
    }

    void startBatch() {
        if (batch != null || mode < 0 || chosen.isEmpty()) return;
        batch =
                PhotoBatch.create(
                        chosen,
                        RecorderStore.selected(this),
                        mode == 1 ? devices.get(deviceIndex) : null);
        chosen = new ArrayList<>();
        displayedProgress = -1;
        batch.start(this);
        renderProgress();
    }

    private void renderProgress() {
        ui.removeCallbacks(progress);
        if (batch == null) return;
        Bundle state = batch.snapshot();
        int count = state.getParcelableArrayList("photos").size(),
                processed = state.getInt("processed");
        boolean done = state.getBoolean("done");
        if (!done && displayedProgress == processed && displayedStop == batch.stop) {
            ui.postDelayed(progress, 450);
            return;
        }
        displayedProgress = processed;
        displayedStop = batch.stop;
        body.removeAllViews();
        TextView title =
                label(done ? (processed == count ? "取り込み完了" : "取り込みを終了") : "写真を認識中", 18, INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(title);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(count);
        bar.setProgress(processed);
        body.addView(bar, -1, d(20));
        TextView tally =
                label(
                        processed + " / " + count + " 枚　·　ナンバー " + state.getInt("plates") + " 件",
                        16,
                        INK);
        pad(tally, 0, 8);
        body.addView(tally);
        TextView details =
                label(
                        "写真GPS "
                                + state.getInt("exif")
                                + " 枚　 NP1履歴 "
                                + state.getInt("track")
                                + " 枚　 位置なし "
                                + state.getInt("unlocated")
                                + " 枚"
                                + "\n認識なし "
                                + state.getInt("unread")
                                + " 枚　 読み込み失敗 "
                                + state.getInt("failed")
                                + " 枚"
                                + (state.getInt("noTime") > 0
                                        ? "\n撮影時刻不明 " + state.getInt("noTime") + " 枚（取込時刻で保存）"
                                        : "")
                                + (state.getInt("lookupFailed") > 0
                                        ? "\nNP1履歴の取得失敗 " + state.getInt("lookupFailed") + " 枚"
                                        : "")
                                + (state.containsKey("warning")
                                        ? "\n" + state.getString("warning")
                                        : ""),
                        13,
                        MUTED);
        pad(details, 0, 8);
        body.addView(details);
        if (done) {
            body.addView(
                    action(
                            "地図で履歴を見る",
                            () -> {
                                openScreen(HistoryActivity.class);
                                finish();
                            }));
            body.addView(
                    action(
                            "別の写真を取り込む",
                            () -> {
                                batch = null;
                                chosen.clear();
                                mode = -1;
                                form();
                                pick();
                            }));
        } else {
            body.addView(
                    action(
                            batch.stop ? "中止中" : "ここまでで中止",
                            () -> {
                                batch.stop = true;
                                renderProgress();
                            }));
            ui.postDelayed(progress, 450);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (batch != null) renderProgress();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(progress);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (batch != null && batch.running) {
            new AlertDialog.Builder(this)
                    .setMessage("処理中の写真まで取り込みますか？")
                    .setPositiveButton("ここまでで中止", (dlg, w) -> batch.stop = true)
                    .setNegativeButton("続ける", null)
                    .show();
        } else super.onBackPressed();
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        return batch;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putParcelableArrayList("chosen", chosen);
        out.putInt("mode", mode);
        if (!devices.isEmpty()) out.putString("device", devices.get(deviceIndex).id);
        if (batch != null) out.putBundle("job", batch.snapshot());
    }
}
