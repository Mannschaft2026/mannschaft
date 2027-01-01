# CI 実測 CMP-261224-2242（FE 型検査の OOM 根治＝型検査の分割）

実装は [#6497](https://github.com/Mannschaft2026/mannschaft/pull/6497)（head `077d76214cc1bfaacbbece1bb2e2dd49652a6e68`、マージ `ed86f94d66`、2026-12-27T07:46Z）。先行の [#6299](https://github.com/Mannschaft2026/mannschaft/pull/6299)（2026-12-24T20:14Z マージ）は牧場素材台帳の型の膨張を除いて一括の typecheck を 8192MB 上限で通したが、余裕は約 300MB だった。

画面の無い型検査（CI）の変更のため、実機は型検査が実際に動く GitHub Actions の実行機での実測とした（画面を持たない CI 基盤の変更を CI 実行機で確かめた先例 CMP-261111-0508 に倣う。この戦役でこの読み替えの裁可は受けていない）。

## 1. 実装 PR の head での実測（run 51972010317、Frontend — CI (PR Check)、success）

各分割のジョブの要約表（`--trace-gc` の全 GC 後の最大生存ヒープ）。上限は 8192MB、7割は 5734MB。

| 分割 | 結果 | 最大生存ヒープ(MB) | 上限比 | 最大RSS(MB) | 時間(s) |
|---|---|---|---|---|---|
| app-1 | 成功 | 4555 | 55.6% | 5893 | 78.5 |
| unit-1 | 成功 | 4485 | 54.7% | 5488 | 97.5 |
| unit-2 | 成功 | 4472 | 54.6% | 5609 | 99.1 |
| unit-3 | 成功 | 4660 | 56.9% | 5435 | 71.2 |
| e2e | 成功 | 2173 | 26.5% | 4812 | 50.6 |

- 全分割が7割以下。集約ジョブ `Type check` も success
- 番人の試験 `node --test scripts/typecheck/guard.test.mjs` は Install ジョブで `# pass 32` / `# fail 0`。番人（漏れ・余分・二重所属・.vue 欠落など）も合格

## 2. マージ後の main での観測（筋書きなし）

マージ後の main の push で起動した Frontend CI を、そのまま観測した。

- run 52079185554（2026-12-27T08:07Z、`15004dfe90`）、run 52139510707（2026-12-27T16:43Z、`815045a801`）、run 52210966522（2026-12-28T02:38Z、`a8420462db`）: 5分割と集約 `Type check` がすべて success
- run 52284710969（2026-12-28T11:23Z、`ace8154dfe`）: `Type check (unit-3)` が `tests/unit/components/TeamSidebarKb.spec.ts(41,5): error TS1117` で failure（分割の結果は「失敗: exit code 2（型エラーなど）」、最大生存ヒープ 4682MB）。OOM ではなく、分割した型検査が main に入った型エラーを検出した例。原因の型エラーは #6643 で修正された
- 観測した範囲で、型検査がヒープ上限で落ちた run は無い

## 残課題

- 検分の推奨3点（番人の検出の拡大、unit 分割のヒープの性質の文書化、集約ジョブの依存の切り出し）は CMP-261229-1338（P4）
