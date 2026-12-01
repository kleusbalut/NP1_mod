# LED虹色再点灯とbroker再起動の修正

2026年11月30日の実機ログでは、`np1-control-broker.service` が128MBのcgroup上限に達してOOM終了していた。brokerとLED workerが共有する `/run/np1-control` が再起動時に作り直され、ナンバー通知終了後の消灯保持ファイルも失われた。その後LED workerが再起動し、`autostart:false` で保存されていた古い虹色プリセットを通常表示として読み込んだため、操作していないのに虹色が再点灯した。

対策は次の通り。

- brokerの `MemoryLimit` を128MBから256MBへ拡張する。実機は約2.7GB搭載、調査時の空き利用可能量は約700MBで、システム全体ではなく128MBのサービス単位上限だけが不足していた。
- `RuntimeDirectoryPreserve=restart` により、自動再起動では `/run/np1-control` とrevisionに紐づく消灯保持情報を保存する。
- ナンバー通知はLED workerの準備前に消灯保持を作る。準備または一時フレーム作成に失敗しても、保存済み通常プリセットを露出させない。

通常LED設定を明示的に更新するとrevisionが変わるため、従来どおり消灯保持は解除される。通知中の虹色・単色設定と、画面連動LEDのフレーム処理も維持する。

## 実機検証

2026年12月1日23時49分（JST）に `100.111.243.72` のNP1へv0.6.4最小更新を適用した。初回転送では、端末の旧ADBが実行ビットを保持しないため置換前検査で安全停止した。端末はv0.6.3のままで純正・認識サービスも不変だった。ステージ内容のSHA-256検証後に実行権限を設定するよう更新手順を修正し、再適用した。

- 端末バイナリのSHA-256は配布物の `cd41e359a896163ecb1f27bc77bd1e9765b6169d4c7c49aa05d7116e5b711df9` と一致した。
- `MemoryLimit=268435456`、`RuntimeDirectoryPreserve=restart` をread-backした。
- 更新でbrokerを再起動した後も `/run/np1-control/led-notification-idle.json` のrevision 30が残った。保存された通常設定はrainbowのままだが、`autostart:false` と同revisionの消灯保持が優先される。
- 5分間30秒間隔で監視し、brokerはPID 18028、`NRestarts=0`、使用メモリ約29～31MBを維持した。更新後のkernel OOMログと対象サービスのwarningログは0件だった。
- Communication、DriveRec、ImageRecog、Voice、QMMF、ナンバー認識は更新前後でPIDとInvocationIDが一致し、すべてactiveを維持した。
- HTTP/HTTPS、パスワードなしセッション、前方/車内カメラJPEG、録画フック、OTA guard、バックアップ秘匿、パストラバーサル拒否を実機確認した。SDカードは未装着のためSD range試験だけSKIPとした。
