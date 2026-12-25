# CI の Gradle 依存キャッシュと、その検証・取り直し

対象: `.github/scripts/verify-gradle-dependency-cache.sh`（Backend CI の各 shard・ArchUnit・Non-JST、OpenAPI / ER drift-check が通る）と、その振る舞いを確かめるテスト `.github/scripts/test_verify_gradle_dependency_cache.py`。台帳 CMP-261120-1042（検証の導入）と CMP-261223-1751（429 対策）。

## キャッシュがどこから来るか

`gradle/actions/setup-gradle` のキャッシュキーは `gradle-home-v1|<OS>|<ジョブ ID>[<matrix などの hash>]-<commit SHA>` で、restore-key は「同じジョブの同じ matrix」→「同じジョブ」→「OS だけ一致（どのジョブでもよい）」の順に前方一致で探す。Gradle の版はキーに含まれない。

GitHub Actions のキャッシュは ref ごとに区切られ、ある実行が読めるのは**自分の ref と既定ブランチ（main）のキャッシュだけ**である。

| 実行 | 書き込む場所 | 読める場所 |
|---|---|---|
| PR（`refs/pull/N/merge`） | その PR の ref（shard 0 だけが書く） | その PR の ref と main |
| merge queue（`gh-readonly-queue/main/pr-N-…`） | その列の ref（列ごとに一意で、他から読まれない） | その列の ref と main |
| main への push | main | main |

Backend CI は main への push では起動しないので、**main に shard のキャッシュは無い**。main のキャッシュを書くのは push で走る ER Diagram Drift Check（`cache-read-only: ${{ github.event_name != 'push' }}`）だけである。したがって merge queue の shard は、毎回 OS だけ一致する restore-key で「main の ER drift-check のキャッシュ」を復元する。shard 0 だけが書き込める設定（`cache-read-only: ${{ matrix.shard != 0 }}`）は、同じ PR の再実行には効くが、他の PR や列には効かない。

## 検証スクリプトの手順

1. `--offline` で、本体と `build-logic` の全クラスパスを解決し、jar の実在を確かめる（init script `gradle-resolve-all.init.gradle`）。通れば終わり。
2. `modules-2` を**残したまま** online で解決する。Gradle やプラグインを上げた直後に、新しい版の依存がキャッシュに無いだけなら、ここで差分だけを取得して通る。
3. 2 が 429/5xx **以外**で落ちたときだけ「壊れたキャッシュ」（メタデータはあるのに jar が無い。Gradle は欠けた jar を取り直さない）と見なし、`modules-2` を捨てて online で取り直す。
4. 2・3 の online 解決は、出力に `Received status code 429|5xx from server` があるときだけ、指数の間隔（既定 20・40・80 秒）に 0〜20 秒のゆらぎを足して、最大 4 回まで試す。ゆらぎで shard ごとに再試行の時刻をずらす。やり直しても 429/5xx が続くとき、および 404 など他の理由で落ちたときはジョブを失敗させる（握りつぶさない）。

回数と間隔は環境変数 `GRADLE_RESOLVE_MAX_ATTEMPTS`・`GRADLE_RESOLVE_BACKOFF_BASE_SECONDS` で変えられる。テストは `GRADLEW`・`SLEEP_CMD` で Gradle と待機を偽装する。

## 2026-12-23 の事故（CMP-261223-1751）

- 03:59 に Gradle 9.9.4 へ移行した（#6175）。新しい kotlin-dsl は `org.jetbrains.kotlin:*:2.4.21` を使う。
- 05:29 の main の ER drift-check（run 51256679277、#6191）は、9.9.4 以前のキャッシュを復元し、offline で不足 → 旧手順で `modules-2` を丸ごと捨てて取り直し → 429 で失敗した。それでも setup-gradle は終了時にキャッシュを保存するため、main には kotlin 2.4.21 の無い（しかも取り直し途中の）キャッシュが残った。
- 05:37 の merge queue（run 51257955820、PR #6014）では、全 shard と ArchUnit がこのキャッシュを復元し、旧手順のまま一斉に `modules-2`（約 1.2GB）を捨てて全依存を取り直した。shard 5 が 429 で落ち、`fail-fast` で他の shard も止まった。
- 07:42 の main の ER drift-check が成功して完全なキャッシュを保存するまで、列は同じ危険を抱えていた。

根本は、**版の差分だけが足りない状態を「壊れた」と同一視して全依存を捨てていた**ことである。9 ジョブ前後が同時に全依存を取り直すので、Maven Central / Gradle Plugin Portal のレート制限に当たる。手順 2 で差分（今回なら kotlin 2.4.21 系の数十件）だけを取るようにし、それでも当たる 429 は手順 4 で間隔を空けてやり直す。

## 採らなかった案

- **Gradle の版をキャッシュキーに含める**: 版を上げた直後に、どのジョブも古いキャッシュを一切復元できなくなり、全ジョブが空の状態から全依存を取りに行く。429 を招く同時取得をむしろ確実に起こすので採らない。古いキャッシュを復元して差分だけ取る方が、取得量がはるかに少ない。
- **shard より前に依存を一度だけ取得するジョブを置く**: 列の ref に書いたキャッシュは同じ実行の shard から読めるが、毎回の実行で直列のジョブとキャッシュのアップロード（約 1.2GB）が増え、壁時計が延びる。差分だけを取る手順 2 で、取得量は一度だけ取る場合と同程度まで減るので採らない。

## 確かめ方

```bash
python3 .github/scripts/test_verify_gradle_dependency_cache.py
```

Backend CI の detect ジョブが毎回このテストを実行する。テストは 2026-12-23 の失敗（offline で不足 → online で 429 が 2 回 → 成功）を再現し、`modules-2` を捨てずに通ることを確かめる。
