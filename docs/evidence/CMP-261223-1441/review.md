# CMP-261223-1441 検分記録（独立レビュー）

- 実施: 2026-12-25 UTC。実装者（殿）とは別の文脈のサブエージェントに、差分とプラグインのバイトコードを読ませて判定させた（読み取りのみ）。
- 対象: PR #6196（squash 36ef0b67）・PR #6323（squash 7aba581a）の `backend/build.gradle.kts` の dependencyCheck ブロックと `.github/workflows/security-scan.yml`。PR #6435 はこの指摘を受けた修正を含む。

## 判定: 合格

確認できた点:

1. `data.directory` は `layout.projectDirectory`（= `backend/`）基準の絶対パス `$GITHUB_WORKSPACE/backend/.gradle/dependency-check-data` になり、actions/cache の `path: backend/.gradle/dependency-check-data`（ワークスペース相対。`defaults.run.working-directory` の影響を受けない）と一致する。明示した値はプラグインの `Settings.KEYS.DATA_DIRECTORY` にそのまま渡る（既定は `<GradleUserHome>/dependency-check-data/11.0`）。`.gradle/` は backend/.gitignore の対象。
2. `outputDirectory = layout.buildDirectory.dir("reports/dependency-check")` は upload-artifact の path（`backend/build/reports/dependency-check/dependency-check-report.{html,json}`）と一致する。
3. `skipTestGroups = false` にしてもテスト用構成は走査されない。`AbstractAnalyze.shouldProcess` は `isCanBeResolved && shouldBeScanned(c) && !(shouldBeSkipped(c) || shouldBeSkippedAsTest(c))` で、`scanConfigurations = listOf("runtimeClasspath")` により `testRuntimeClasspath` などは最初の条件で外れる。正規表現 `((^|[a-z0-9_])T|(^|_)t)est([A-Z0-9_]|$)` が `getHierarchy()` の `testAndDevelopmentOnly` に一致する点も確認。
4. Kotlin DSL の代入（`DirectoryProperty`・`Property<String>`・`Property<Boolean>`）は正しい型。configuration cache を壊す使い方ではない。

## 指摘と対応

- [軽微] コメントの継承関係の書き方が不正確（ログの `-->` 連結をそのまま写していた）。→ PR #6435 で「runtimeClasspath は developmentOnly を、developmentOnly は testAndDevelopmentOnly を継承する」に直した。
- [軽微・将来のリスク] developmentOnly / testAndDevelopmentOnly に宣言した依存（devtools など）は runtimeClasspath に入るので走査される。現状は宣言なし。→ PR #6435 でコメントに明記した。
- 確認できなかった点: Maven Central が 429 を返し、javap に使ったクラス群が 13.1.0 であるとは MANIFEST から断定できない（実装は 13.x と整合）。実際の動作は下の実機記録（real-scan.md）で確認した。
