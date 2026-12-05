# 録画設定が未保存の端末への新規導入修正（2026-12-05）

## 症状

NP1CCが未導入で、録画エンコーダー設定を一度も保存していない端末へ `install.sh` を実行すると、次のどちらかで失敗し、自動で巻き戻された。

1. `np1-control-ota-guard.service` が `Failed to set up mount namespacing` で起動しない。
2. 上記を回避しても、`verify.sh` が `H.264 recorder hook was not loaded` で失敗する。待ち時間を480秒まで延ばしても通らない。

## 原因

1. ota-guardのunitは `/run/np1-control` を `ReadWritePaths` に指定する。このディレクトリはbrokerの `RuntimeDirectory` が作るが、新規導入ではota-guardがbrokerより先に起動する。systemdは前処理の `mkdir` より前に名前空間を作るため、ディレクトリがないと起動できない。
2. 録画フックが反映状態（`sources`）を書くのは、設定ファイル `recorder-hook/config` を読めたときだけである。このファイルは所有者が録画設定を保存したときにだけ作られ、形式上generation 0は無効値である。一方、読み戻し側は未保存の場合も「generation 0・sources 3」を要求していた。そのため、未保存の端末では読み戻しが成功しない。既存端末の更新では保存済みの設定があったため、この問題は表に出なかった。

## 対策

- `install.sh`、`install-owner-recovery.sh`、起動時のota-guardブロックで、ota-guardの起動前に `/run/np1-control` を0755で作成する。0755はbrokerの `RuntimeDirectoryMode` と同じで、nccユーザーが中の実行ファイルを読める。`install.sh` は `umask 077` で動くため、モードを明示する。
- 録画設定が未保存の場合、読み戻しはジャンプ・GOT・`MPS_StreamBuffer` vtableの書き換えが実行中のDriveRecに入っていることと、反映状態がgeneration 0のままであることを合格条件にする。この場合、フックは純正のエンコーダー設定を変更しない。保存済みの場合の判定は従来どおり。

## 検証

- `go test ./internal/adapters/`、`go vet ./internal/adapters/`、postbootの単体テストが成功した。
- フルビルド（ネイティブヘルパー・録画フック・注入器を含む）が成功した。
- 録画設定が未保存の対象端末で新規導入が `NCC_EXIT_STATUS=0` で完了し、`hookLoaded:true` を確認した。
- Web・broker・ota-guard・native・modem・plate・tailscale・uplinkは稼働中で、再起動は0回。
- 前方・車内カメラのJPEG取得に成功した。
- 純正Communication・DriveRec・ImageRecog・Voice・QMMFは、導入前後でPIDとInvocation IDが同一。
- 本体の再起動後の確認は未実施。
