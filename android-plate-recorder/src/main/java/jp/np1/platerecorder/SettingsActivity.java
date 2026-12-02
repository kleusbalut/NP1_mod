package jp.np1.platerecorder;

import android.app.*;
import android.os.Bundle;
import android.widget.*;

import java.util.concurrent.*;

public class SettingsActivity extends Screen {
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    LinearLayout body, targets;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout top = line();
        pad(top, 16, 8);
        top.addView(iconAction(R.drawable.ic_back, "前の画面に戻る", this::finish), d(42), d(42));
        TextView title = label("設定", 22, INK);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        pad(title, 12, 0);
        top.addView(title);
        root.addView(top);
        ScrollView scroll = new ScrollView(this);
        root.addView(scroll);
        body = column();
        pad(body, 16, 8);
        scroll.addView(body);
        LinearLayout content = body;
        body = column();
        pad(body, 16, 14);
        body.setBackground(shape(PANEL, 16, LINE));
        content.addView(body, -1, -2);
        body.addView(label("送信先の NP1", 18, INK));
        TextView help = label("撮影時に選んだNP1へ、車両画像と認識結果をまとめて送ります。", 13, MUTED);
        pad(help, 0, 8);
        body.addView(help);
        targets = column();
        body.addView(targets);
        body.addView(action("＋  NP1を登録", this::pair));
        body.addView(
                action(
                        "端末のみの履歴を選択中のNP1へ送る",
                        () -> {
                            String id = RecorderStore.selected(this);
                            if (id.isEmpty()) {
                                toast("先に送信先を選んでください");
                                return;
                            }
                            new AlertDialog.Builder(this)
                                    .setMessage("端末のみに保存した履歴と車両画像を、選択中のNP1に送りますか？")
                                    .setPositiveButton(
                                            "送信",
                                            (dialog, which) -> {
                                                int n = db.assign(id);
                                                UploadJob.schedule(this);
                                                toast(n + "件を送信待ちにしました");
                                            })
                                    .setNegativeButton("キャンセル", null)
                                    .show();
                        }));
        body = column();
        pad(body, 16, 12);
        body.setBackground(shape(PANEL, 16, LINE));
        LinearLayout.LayoutParams section = new LinearLayout.LayoutParams(-1, -2);
        section.topMargin = d(12);
        content.addView(body, section);
        Switch debug = new Switch(this);
        debug.setText("デバッグ表示");
        debug.setTextColor(INK);
        pad(debug, 0, 12);
        debug.setChecked(getSharedPreferences("recorder", 0).getBoolean("debug", false));
        debug.setOnCheckedChangeListener(
                (v, on) ->
                        getSharedPreferences("recorder", 0).edit().putBoolean("debug", on).apply());
        body.addView(debug);
        body.addView(label("認識画面にFPS、推論時間、入力サイズ、追跡数を表示します。", 13, MUTED));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    void refresh() {
        targets.removeAllViews();
        String selected = RecorderStore.selected(this);
        RadioGroup group = new RadioGroup(this);
        targets.addView(group);
        choice(group, "端末のみに保存", "", selected);
        for (RecorderStore.Destination d : db.destinations())
            choice(
                    group,
                    d.name + "  ·  " + d.id.substring(0, 8) + "\n" + d.origin,
                    d.id,
                    selected);
    }

    void choice(RadioGroup group, String name, String id, String selected) {
        RadioButton b = new RadioButton(this);
        b.setText(name);
        b.setTextColor(INK);
        pad(b, 6, 6);
        group.addView(b);
        b.setChecked(id.equals(selected));
        b.setOnClickListener(v -> RecorderStore.select(this, id));
    }

    void pair() {
        LinearLayout form = column();
        pad(form, 22, 8);
        EditText name = new EditText(this), address = new EditText(this);
        name.setSingleLine();
        address.setSingleLine();
        name.setHint("登録名（例：自家用車）");
        address.setHint("http:// または https://");
        address.setInputType(17);
        form.addView(name);
        form.addView(address);
        TextView status = label("", 13, MUTED);
        form.addView(status);
        AlertDialog dialog =
                new AlertDialog.Builder(this)
                        .setTitle("NP1を登録")
                        .setView(form)
                        .setNegativeButton("閉じる", null)
                        .setPositiveButton("接続して登録", null)
                        .create();
        dialog.show();
        dialog.getButton(-1)
                .setOnClickListener(
                        v -> {
                            String title = name.getText().toString().trim(),
                                    url = address.getText().toString().trim();
                            if (title.isEmpty()) {
                                name.setError("登録名を入力してください");
                                return;
                            }
                            dialog.getButton(-1).setEnabled(false);
                            status.setText("受信機を確認中…");
                            worker.execute(
                                    () -> {
                                        try {
                                            UploadJob.Endpoint server = new UploadJob.Endpoint(url);
                                            String id = server.receiver();
                                            runOnUiThread(
                                                    () -> {
                                                        if (!dialog.isShowing()) return;
                                                        db.pair(
                                                                new RecorderStore.Destination(
                                                                        id, title, server.origin));
                                                        RecorderStore.select(this, id);
                                                        UploadJob.schedule(this);
                                                        refresh();
                                                        dialog.dismiss();
                                                    });
                                        } catch (Exception e) {
                                            runOnUiThread(
                                                    () -> {
                                                        if (dialog.isShowing()) {
                                                            status.setText(
                                                                    "接続できません · " + e.getMessage());
                                                            dialog.getButton(-1).setEnabled(true);
                                                        }
                                                    });
                                        }
                                    });
                        });
    }

    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
