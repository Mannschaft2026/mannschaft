# CMP-261223-1441 探索記録（保守担当の目線でレポートを開く）

画面の導線が無い CI の変更なので、保守担当が週次スキャンの結果を受け取ったときに見るもの（Artifact のレポート）を実際に開き、「何を調べた結果なのか」を確かめた。決めたシナリオの合否ではなく、出力物そのものを観察した。

## 観察1: 修正前のレポート（`owasp-report-36`、run 51346331263）

- HTML: `Dependencies Scanned: 0 (0 unique)`、JSON の `dependencies` も0件。NVD データ自体は取得できていた（`NVD API Last Checked 2026-12-23T13:37:32Z`）。
- ジョブは緑・「脆弱性0件」だったが、何も照合していなかった。CI の緑だけでは検出できない欠陥で、これが原因調査（run 51691172193）と PR #6323 につながった。

## 観察2: 修正後・main のレポート（`owasp-report-39`、run 51846025940、main b1eb69db）

- HTML: `Dependencies Scanned: 390 (388 unique)`。JSON の `dependencies` 388 件（`projectInfo.name` = `root project 'app'`、エンジン 13.1.0）。
- 脆弱性: 延べ 2032 件、CVE 189 種類、脆弱性のある依存 94 件。CVSS 7.0 以上の CVE 97 種類、9.0 以上 31 種類。
- テスト専用の依存（JUnit・Mockito・Testcontainers・AssertJ・spring-boot-test 等）は含まれない。名前で引っかかった `archunit-1.3.0.jar` は spring-modulith-core の推移依存（`implementation` の constraints で版固定）、`h2-2.3.232.jar` は `runtimeOnly`（openapi-gen プロファイル用）で、どちらも本番の runtimeClasspath に実際に載る依存だった（`backend/build-logic/src/main/kotlin/mannschaft.backend-conventions.gradle.kts`）。
- 気づき: h2 が本番の実行時クラスパスに載っている点は、脆弱性の精査とあわせて CMP-261225-2113 で扱う。

## 観察3: キャッシュの挙動（PR #6435）

- 解析が失敗する週でも `Cache saved with key: nvd-Linux-2026-W52`（run 51877210047）、次の実行で復元され取得が 18分 → 1分11秒（run 51880282024）。
