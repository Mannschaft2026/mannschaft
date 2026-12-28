# CI の Gradle 依存キャッシュと、その検証・取り直し

対象: `.github/scripts/verify-gradle-dependency-cache.sh`（Backend CI の各 shard・ArchUnit・Non-JST、OpenAPI / ER drift-check が通る）と、その振る舞いを確かめるテスト `.github/scripts/test_verify_gradle_dependency_cache.py`。台帳 CMP-261120-1042（検証の導入）・CMP-261223-1751（429 対策）・CMP-261224-0936（残りの根治とミラーの扱い）。

## キャッシュがどこから来るか

`gradle/actions/setup-gradle` のキャッシュキーは `gradle-home-v1|<OS>|<ジョブ ID>[<matrix などの hash>]-<commit SHA>` で、restore-key は「同じジョブの同じ matrix」→「同じジョブ」→「OS だけ一致（どのジョブでもよい）」の順に前方一致で探す。Gradle の版はキーに含まれない。

GitHub Actions のキャッシュは ref ごとに区切られ、ある実行が読めるのは**自分の ref と既定ブランチ（main）のキャッシュだけ**である。

| 実行 | 書き込む場所 | 読める場所 |
|---|---|---|
| PR（`refs/pull/N/merge`） | その PR の ref（detect だけが書く） | その PR の ref と main |
| merge queue（`gh-readonly-queue/main/pr-N-…`） | その列の ref（detect だけが書く。列ごとに一意で、他から読まれない） | その列の ref と main |
| main への push | main | main |

Backend CI は main への push では起動しないので、**main に shard のキャッシュは無い**。main のキャッシュを書くのは push で走る ER Diagram Drift Check（`cache-read-only: ${{ github.event_name != 'push' }}`）だけである。

この書き手は、push の実行を取り消さない（`cancel-in-progress` は push と workflow_dispatch のとき false。main での workflow_dispatch も同じ concurrency group に入り、実行中の push を取り消せてしまうため除く。CMP-261224-0936）。以前は続けて push されると実行中のものが取り消され、2026-12-23〜24 は push の実行の約 3 割が取り消されていた。その間は、依存を上げた直後のキャッシュが main に書かれないまま残る。保留中の実行は GitHub の concurrency により最新の 1 件にまとめられるので、実行が溜まり続けることはない。

detect は main や同じ ref のキャッシュを復元し、依存整合性検証、build-logic のテスト、`verifyShardCoverage --build-cache`（コンパイルを含む）の後に setup-gradle の post で保存する。`needs: detect` の shard・ArchUnit・Non-JST 等はその ref のキャッシュを復元できる。ただし移行期に以前の shard キャッシュが残る場合や再実行時は、同一ジョブのキャッシュが優先されるため、detect の成果の復元は保証されない。各ジョブは引き続き依存を検証し、コンパイル結果が無い場合は再コンパイルする。別の PR や列には共有されない。`workflow_dispatch` は読み取り専用である。

## 検証スクリプトの手順

1. `--offline` で、本体と `build-logic` の全クラスパスを解決し、jar の実在を確かめる（init script `gradle-resolve-all.init.gradle`）。通れば終わり。
2. `modules-2` を**残したまま** online で解決する。Gradle やプラグインを上げた直後に、新しい版の依存がキャッシュに無いだけなら、ここで差分だけを取得して通る。
3. 2 が **jar 欠落の印**で落ちたときだけ「壊れたキャッシュ」と見なし、`modules-2` を捨てて online で取り直す。印は次の 2 つ。
   - Gradle の `Could not find xxx.jar (g:a:v)`（メタデータはあるのに jar が無い。Gradle は欠けた jar を取り直さない）。
   - init script の実在検査が出す `依存ファイルが実在しません`。

   依存宣言の誤り（`Could not find g:a:v.` のように座標ごと見つからない）や 404 など、それ以外の失敗では捨てずに止める。

   例外として、POM は公開されているのに jar が無い依存（分類子の誤りなど）は、Gradle が jar 欠落と同じ文を出す。そのため区別できず、捨てて取り直したうえで失敗する。失敗は正しく報告されるので、これは許容する。捨てても直らないうえ、全 shard が約 1.2GB を取り直してレート制限を招くからである（CMP-261224-0936）。
4. 2・3 の online 解決は、一時的な障害のときだけやり直す。一時的な障害は次の 2 つ。
   - 出力に `Received status code 429|5xx from server` がある。
   - 状態コードを伴わない接続断・タイムアウト（`Read timed out`・`Connect timed out`・`Connection reset`・`Remote host terminated the handshake`）。

   やり直しは、指数の間隔（既定 20・40・80 秒）に 0〜20 秒のゆらぎを足して、最大 4 回まで試す。ゆらぎで shard ごとに再試行の時刻をずらす。

   同じ出力に jar 欠落の印もあれば、修復（手順 3）を優先する。やり直しても一時的な障害が続くとき、およびそれ以外の理由で落ちたときはジョブを失敗させる（握りつぶさない）。

回数と間隔は環境変数 `GRADLE_RESOLVE_MAX_ATTEMPTS`（1 以上の整数）・`GRADLE_RESOLVE_BACKOFF_BASE_SECONDS`（0 以上の整数）で変えられる。不正な値なら、Gradle を呼ばずに失敗させる。テストは `GRADLEW`・`SLEEP_CMD` で Gradle と待機を偽装する。

## 2026-12-23 の事故（CMP-261223-1751）

- 03:59 に Gradle 9.9.4 へ移行した（#6175）。新しい kotlin-dsl は `org.jetbrains.kotlin:*:2.4.21` を使う。
- 05:29 の main の ER drift-check（run 51256679277、#6191）は、9.9.4 以前のキャッシュを復元し、offline で不足 → 旧手順で `modules-2` を丸ごと捨てて取り直し → 429 で失敗した。それでも setup-gradle は終了時にキャッシュを保存するため、main には kotlin 2.4.21 の無い（しかも取り直し途中の）キャッシュが残った。
- 05:37 の merge queue（run 51257955820、PR #6014）では、全 shard と ArchUnit がこのキャッシュを復元し、旧手順のまま一斉に `modules-2`（約 1.2GB）を捨てて全依存を取り直した。shard 5 が 429 で落ち、`fail-fast` で他の shard も止まった。
- 07:42 の main の ER drift-check が成功して完全なキャッシュを保存するまで、列は同じ危険を抱えていた。

根本は、**版の差分だけが足りない状態を「壊れた」と同一視して全依存を捨てていた**ことである。9 ジョブ前後が同時に全依存を取り直すので、Maven Central / Gradle Plugin Portal のレート制限に当たる。手順 2 で差分（今回なら kotlin 2.4.21 系の数十件）だけを取るようにし、それでも当たる 429 は手順 4 で間隔を空けてやり直す。

## 2026-12-24 の事故（CMP-261224-0936）

- 2026-12-23T22:32Z の merge queue（run 51454074871、PR #6239）の Non-JST timezone contract が 429 で落ちた。
- 列の先に、依存を上げる #6137（junit-bom 6.1.3。build-logic のテスト依存）が入っていた。そのため main のキャッシュには新しい版がまだ無く、全ジョブの offline 検証が `No cached version … available for offline mode` で落ちた。
- これは #6214 より前の旧手順で走っていたため、各ジョブが `modules-2` を丸ごと捨てて全依存を取り直し、429 を招いた。同じ実行の shard 0 は取り直しに成功している。
- 原因は CMP-261223-1751 と同じで、#6214 で直っている。#6214 のマージ（2026-12-24T18:51Z）後の Backend CI・drift-check の失敗ジョブに、429/5xx によるものは無かった。手順 2（不足分だけの取得）は、実際の CI で 3 回動いて成功した。
- 残っていた次の 2 つは、上の手順 3・4 と書き手の取り消し停止で直した。
  - #6214 の検分で出た軽微な指摘: 理由を問わず全破棄に進む、429 の判定、設定値。
  - main のキャッシュの書き手が取り消されること。

## ミラーの扱い（2026-12-25 マスター判断）

依存のミラー（Google の Maven Central ミラーなど）は、CI でもローカル開発環境でも**公式にしない**。

- 理由 1: 上の手順で、429 になる機会はほぼ消えた。
- 理由 2: 信頼する取得元を増やすと、サプライチェーンの面で確かめることが増える（[`docs/security/04_dependency_and_supply_chain.md`](../security/04_dependency_and_supply_chain.md)）。

ローカル開発環境で Maven Central が 429 を返し続けて作業が止まったときは、各自の Gradle ユーザーホームに一時的な init script を置いて回避してよい。

- 置き場所は `~/.gradle/init.d/`。リポジトリには入れない。
- 済んだら必ず消す。
- CI には持ち込まない。

## 採らなかった案

- **Gradle の版をキャッシュキーに含める**: 版を上げた直後に、どのジョブも古いキャッシュを一切復元できなくなり、全ジョブが空の状態から全依存を取りに行く。429 を招く同時取得をむしろ確実に起こすので採らない。古いキャッシュを復元して差分だけ取る方が、取得量がはるかに少ない。
- **依存取得専用の新しいジョブを置く**: 既存の detect が後続ジョブより先に検査とコンパイルを行うため、新しいランナー枠を増やさず detect の終了時に保存する。キャッシュのアップロード時間は detect の完了まで加算される。

## 確かめ方

```bash
python3 .github/scripts/test_verify_gradle_dependency_cache.py
```

Backend CI の detect ジョブが毎回このテストを実行する。テストは 2026-12-23 の失敗（offline で不足 → online で 429 が 2 回 → 成功）を再現し、`modules-2` を捨てずに通ることを確かめる。
