# CMP-261014-1428 探索確認（finalize の未終了クラス要約）

実施: 2026-12-31、手元の Linux コンテナ（Python 3.13.18）。対象は origin/main `85efe08b` の `backend/scripts/run-ci-tests-with-observability.sh --finalize` と `ci_open_classes.py`（実装 PR #6971 のマージ後と同じ内容）。
`class-progress.log` を手で組み立て、単体試験で扱っていない入力と状況を `CI_DIAGNOSTIC_DIR=<dir> bash run-ci-tests-with-observability.sh --finalize failure` に与えて、終了コード・標準出力・標準エラー・所要時間を見た。

**この確認が示すのは、手元で与えた入力に対するスクリプトの動作までである。**
GitHub runner が出力行をどう解釈するか（workflow command・annotation の表示）は実際の Actions では確かめていない。job timeout・cancel・runner の喪失で finalize が走るかも、ここでは保証しない。
大きいログは所要時間だけを測り、メモリ使用量は測っていない。試していない入力で不具合が無いことは示さない。

## 結果

本行の受け入れ条件に反する不具合は見つからなかった。下の「気づいた点」は、実際の出力元では起きない入力か、本行より前からの動作である。

| # | 与えた入力・状況 | 観測した結果（終了コードは特記が無ければ 0、標準エラーは空） |
|---|---|---|
| 1a | 全件終了済みの 2／20／100 MiB のログ（14,945／148,367／737,405 行）の末尾に未終了 1 件 | どれも `open=1, :test x.Stuck`。0.15／0.91／4.56 秒。inconsistent=0 |
| 1b | 未終了 30,000 件 | 古い順の 20 件と他 N 件。本文 341 文字。0.32 秒 |
| 2a | 未終了 25 件 | `open=25`、C00〜C19 と `他 5 件`（本文 274 文字） |
| 2b | 600 文字超の名前を持つ未終了 25 件 | 本文 3,693 文字（4,096 以内） |
| 2c | 最も古い名前が 1 万文字、次が `x.Short` | `open=2, 他 2 件` |
| 3a | 名前に `::error::`・`::add-mask::`・`%0A`・`##[error]`・`,`・非 ASCII・ESC・NUL・`;`・`$()`・バッククォート（11 件とも開始のみ） | 許可文字だけの 2 件（`x.A::error::pwned`、`::add-mask::x`）を表示し、他 9 件は件数だけ。`hidden=9` |
| 3b | ログに改行で独立した `::error::…`・`##[error]…`・`::stop-commands::…` の行。task 名に `::`・`%0A` | 独立した行は出力に現れず `inconsistent=4`。`:te::st x.T` は表示、`%0A` を含む task は件数だけ |
| 3c | CRLF の開始行、U+2028 と CR を含む名前 | 3 行とも照合せず `inconsistent=3`、warning なし |
| 3e | `LC_ALL=C`・`PYTHONIOENCODING=ascii` と非 ASCII の名前 | 失敗せず、非 ASCII の名前は件数だけ |
| 4a | ログ無し・宙づりの symlink | `observed=0 open=0` |
| 4b | ログがディレクトリ・循環 symlink・読み取り権限なし（uid 65534 で実行） | `[ci-open-classes] error=1` だけ |
| 5 | 末尾を 1／8／25／60 バイト欠く、多バイト文字の途中で切る、途中に NUL 4,096 バイト、2 行が改行なしで連結 | 欠けた・壊れた行は集合を変えず `inconsistent=1`、該当クラスは未終了のまま |
| 6 | finalize を 2 回（failure の後に cancelled） | 標準出力は同一。`result.json` の差は `testStepOutcome` と `finalizedAtEpoch` だけ。ファイルは増えない |
| 7a | 別スレッドが終了行を 2 回に分けて追記している最中に finalize を 5 回 | 5 回とも完走。`open` は 18,871→15,002 と減り、書きかけの 1 行は `inconsistent=1` |
| 7b | 追記を止めた後、finalize を 2 本同時 | 同じ出力。`result.json` は JSON として読めた |
| 8 | 偽の Gradle が 2 つの並行ループで開始・終了を追記し、各 2 件を残して `exit 1`（本体を通しで実行してから `--finalize failure`） | `open=4`、`observed=600 … inconsistent=0` |

注入の入力（3a）の出力そのもの:

```
::warning title=ci-open-classes::open=11, :test x.A::error::pwned, :test ::add-mask::x, 他 9 件
[ci-open-classes] observed=11 open=11 hidden=9 inconsistent=0
```

`:` は許可文字なので、本文に `::` を含む名前が出る。行は `::warning` で始まるため、途中の `::` は本文の一部になる想定だが、runner 上では確かめていない。

## 気づいた点（修正していない）

1. 最も古い名前だけで本文の上限を超えると、後ろの短い名前も出ず件数だけになる（2c）。名前は古い順の先頭から詰めるため。4,000 文字級のクラス名は現実には無い。
2. 終了行の `elapsedMs` が全角数字でも終了行として受け付ける（`elapsedMs=１２` で `open=0`）。日時の欄は半角に限っている。出力元は数値を半角で書く。
3. `result.json` が壊れていると finalize は終了コード 1 で、標準エラーに例外が出る。`write_result` の本行より前からの動作で、要約の行はその前に出る。
