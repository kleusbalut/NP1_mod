# Androidプレートレコーダー連携のNP1実機投入

2026-12-02、`feat/android-plate-recorder` のコミット `6dcfa3f` からクリーンビルドしたNP1CCを対象NP1へ投入した。Androidアプリ本体をNP1へ導入したものではなく、スマホから送信されたナンバー、認識車両画像、位置情報をNP1CCの履歴へ統合するWeb/API側の更新である。

## 投入範囲

- `GET /api/v1/plate/mobile/receiver` による送信先NP1識別
- `POST /api/v1/plate/mobile/records` による画像付き認識履歴の受信・マージ
- NP1CCのナンバー履歴画面で、本体カメラとスマホ由来の記録を同じ地図・一覧・画像表示で確認するUI
- NP1CC Web/API、読取専用ブローカー、OTA guardが利用するNCCバイナリのみを更新
- rootfs、dm-verity対象、純正バイナリ、純正設定、Windows側Wi-Fi設定は未変更

## 投入手順と復旧

- `tools/build.ps1 -SkipInstall` でフロントエンド、ネイティブ補助、Goテスト/Vet、Linux ARM64成果物を一括生成した。
- `tools/deploy.py --action web-worker-update` と `tools/device/web-worker-update.sh` を使用した。
- 全成果物のADB同期が一時領域で停止したため、永続領域へ変更する前に中断した。その後、NCC本体と実行・ロック・検証・復旧スクリプトだけの最小バンドルを個別SHA-256付きで再転送した。
- 旧NCCは `recovery/web-worker-20261202T060634Z/` に退避されている。更新後検証に失敗した場合は同スクリプトが自動復旧する。
- 永続配置と実行中NCCのSHA-256は、更新前の `cd41e359a896163ecb1f27bc77bd1e9765b6169d4c7c49aa05d7116e5b711df9` から、更新後の `5b90b904a4c276cf61440e9d0ef9f8163ff8613b459eefe626b0f3f4ca921f0a` へ変わり、両配置が一致した。

## 検証結果

- フロントエンド製品ビルド、NCC自己診断、Go単体テスト、`go vet ./...`：成功
- postboot回帰テスト：181件成功
- HTTP/HTTPS、Webパスワード不要セッション、NP1CC UI shell：成功
- 製品ビルド上で「ナンバー」画面を開き、モバイル受信先APIを確認するPlaywright smoke：1件成功
- モバイル受信先APIの実機read-back：32桁receiver IDを確認（値は記録しない）
- 前方・車内カメラ：両方で実JPEG取得成功
- SD録画：MP4先頭100バイトのRange応答 `206` と `ftyp` を確認
- バックアップ：秘匿情報を含まないことを確認
- プレート認識、AP、モデム、ネイティブworker：更新前後でPIDとInvocation IDが一致
- 純正Communication、DriveRec、ImageRecog、Voice、QMMF：更新前後でPIDとInvocation IDが一致し、カメラ・SD実データ経路も成功
- NP1CC本体、ブローカー、OTA guard：更新後もactive/running、NCCは再起動0回・終了ステータス0

開発サーバ専用fixtureを含む全Playwrightスイートを製品配信UIへ向けた実行は、製品ビルドに存在しない `/src/` importへ到達するため合否判定から除外した。実機については上記の製品UI smokeとハードウェア検証を合格条件とした。
