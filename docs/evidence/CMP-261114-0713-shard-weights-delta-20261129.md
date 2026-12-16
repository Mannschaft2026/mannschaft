# 接続終了テストの重みとruntime証拠ZIPの互換修正

PR #4529 のCI `46205822810` は、実行対象3,450クラスのうち重み未掲載が101件で、既存上限100件を超えて停止した。未登録だった当PRの接続終了テスト1クラスへ、過去CIの個別SUCCESS実測0.607秒を追加する。既存3,349キーの値・閾値・対象試験は変更しない。

## 実測の来歴

- 対象: `com.mannschaft.app.config.websocket.TerminalCloseSubProtocolWebSocketHandlerTest`、通常 `:test`。
- [CI run 44983888358](https://github.com/Mannschaft2026/mannschaft/actions/runs/44983888358)、attempt 1、shard 3、job `137114564048`。
- PR head `f8f3fba39e93e1093f8a28febca89ad4c375a7c6`、実checkout `ecdbbfa978fa83254f2957640088c68c8202f83c`。
- artifact `14748029815` / `backend-runtime-diag-pr-4529-shard-3-attempt-1`、51,987 bytes。
- ZIP SHA256: `1c8b5503b89f93681f1bd99724a47533a4c95c82263ec75e5478cb2a1a249ba2`。API digestと一致し、既存safe_zipのパス・型・重複・許可名・容量検査を通過。
- member `class-progress.log`、304,666 bytes、SHA256 `9aa9a0d9e9658cc277b9603ef3ec06e1859750b0cc2fccd331ecd11a436afab2`。
- START/END各1回、他shardとの重複なし。START `2026-11-22T08:44:05.763918401Z`、END `2026-11-22T08:44:06.369054066Z`、`elapsedMs=607 result=SUCCESS`。
- 対象test blob `699bbdd52879c0ff055a081ea5a658bf4e8ecf37`、production handler blob `0f6de6156d66dcad3dab4b0fba282bbb247c3e8d` は、上記head・実checkout・採択前7d752d2cで同一。

whole runとshard 3は別テストの失敗によりfailure。ここでは個別クラスのSUCCESSとclass-suite実時間だけを採択する。JUnit XMLのsuite.time、全run成功、現source全体の成功へ読み替えない。直前の同一compiled inventoryを前提とすると未掲載は100件となり、次CIのverifyShardCoverageで全プロファイルと偏りを検証する。

## 正規の補助memberを受け入れる

現在のCIはArchUnit検証の `archunit-execution.json` をruntime証拠ZIPへ収録するが、重み再生成の許可リストが追従していなかった。この固定名だけを任意の補助memberとして許可する。重み計算には使わず、既存ZIP・member上限と未知名・重複・パストラバーサル拒否を維持する。補助memberの有無で重みが変わらない回帰と、同memberに対する危険入力拒否を追加した。
