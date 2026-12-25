# 事後検分 CMP-261224-0405（テストの分割の重み表の再生成）

2026-12-25、締め作業の担当と戦役の統括（どちらも実装者とは別のエージェント）が、差分と CI の記録を読んで確かめた。[#6246](https://github.com/Mannschaft2026/mannschaft/pull/6246) の PR 上にはマージ前のレビューの記録が無いため、本書がその代わりである。テストは実行し直していない。

## 確かめたこと

- `shard-weights.properties` と `shard-context-groups.properties` の先頭の記録は、どちらも計測元が backend-nightly-full の run 51191403487。項目の重複は無い。
- `ExtendedScopeViewIT` の変更は、テストが共有 DB に足した権限を元の状態へ戻す後始末だけで、期待値と本体コードは変えていない。権限の行が元から在った場合は既定値を戻し、無かった場合だけ消す。種まきをやり直しても、最初に見た状態を保つ。
- #6246 の head の CI（[run 51473155764](https://github.com/Mannschaft2026/mannschaft/actions/runs/51473155764)）の `verifyShardCoverage` は、未掲載 59 件（上限 100）、予測 max/avg 比 1.0000（上限 1.10）。上限値は変えていない。

## 経緯の注記

- 同じ内容の重み表は、#6246 より先に [#6225](https://github.com/Mannschaft2026/mannschaft/pull/6225) のマージ（2026-12-24 01:39 UTC）で main に入っていた。#6246 のマージで main に加わった差分は `ExtendedScopeViewIT` の後始末だけである。
- 手編集が無いことは PR 本文の記載による。再生成し直しての突き合わせはしていない。
- その後の main のテスト増で未掲載は再び上限を超え、CMP-261225-0858 が扱う。
