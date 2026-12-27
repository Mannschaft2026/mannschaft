# CMP-261223-1441 実機記録（GitHub Actions 上の実スキャン）

モックなしで、本物の GitHub Actions ランナー・本物の NVD API（差し替え後の Secret `NVD_API_KEY`）でワークフロー `security-scan.yml` を workflow_dispatch で実行した記録。

| run | ref / head | 結果の要点 |
|---|---|---|
| 51189170784・50746276876 | 差し替え前 | 旧キーで `Invalid API Key`（13.1.0）/ 同じ NVD 取得で NPE。解析に到達せず |
| 51326592999 | 修正ブランチ | 新キー未有効化で `Invalid API Key: 8FC6C-*****-E670D` |
| 51341674326 | 修正ブランチ | キー有効化後。NVD 全件取得→`Found 0 vulnerabilities`・`BUILD SUCCESSFUL`。**後にレポートで `Dependencies Scanned: 0` と判明（走査0件）** |
| 51346331263 | 修正ブランチ | NVD キャッシュが当たり約1分。レポート Artifact を保存（`owasp-report-36`、`Dependencies Scanned: 0`） |
| 51691172193 | 修正ブランチ（一時的に `--info`） | `'runtimeClasspath --> runtimeOnly --> implementation --> developmentOnly --> testAndDevelopmentOnly' is considered a test configuration: true` を確認（0件の原因） |
| 51694462533 | 61a61b27（`skipTestGroups = false`） | `Found 2032 vulnerabilities in project app`、CVSS 7.0 の閾値で `dependencyCheckAnalyze` が失敗（設計どおり）。`owasp-report-38` |
| 51846025940 | **main b1eb69db**（PR #6196・#6323 マージ後） | `Cache not found for input keys: nvd-Linux-2026-W52` → 約17分の全件取得 → `Found 2032 vulnerabilities`、CVSS 7.0 で失敗（`BUILD FAILED in 17m 1s`）。`owasp-report-39`。actions/cache の一体型はジョブ失敗時に保存しないため、キャッシュが一度も保存されないことが判明 → PR #6435 |
| 51877210047 | 60839ade（PR #6435） | `Cache not found` → 取得ステップ `BUILD SUCCESSFUL in 18m 12s` → `Cache saved with key: nvd-Linux-2026-W52` → 解析は `Found 2032 vulnerabilities` で失敗。解析が失敗してもキャッシュが保存された |
| 51880282024 | 60839ade（PR #6435） | `Cache restored from key: nvd-Linux-2026-W52` → 取得 `BUILD SUCCESSFUL in 1m 11s` → 保存は skipped（同じキー）→ 解析は同じく CVSS 7.0 で失敗 |

## 受け入れ条件との対応

- NVD キャッシュの経路がプラグインの data.directory と一致し、キャッシュが当たる: run 51880282024（復元・取得1分11秒）。
- キー差し替え後、解析と CVSS 7.0 の失敗閾値の判定まで到達する: run 51846025940（main）・51694462533・51877210047・51880282024。
- 差し替えはマスターが行い、回避策は取っていない（キー無効の間は失敗のまま報告した）。

## 残る事項

- 本物の脆弱性（CVSS 7.0 以上を含む）により、週次スキャンは依存を更新するまで赤になる。対応は台帳 CMP-261225-2113。
