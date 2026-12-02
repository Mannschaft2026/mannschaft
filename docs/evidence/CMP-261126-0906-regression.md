# CMP-261126-0906 回帰の red / green 証跡

実装 PR: [#4931](https://github.com/Mannschaft2026/mannschaft/pull/4931)（merged 2026-11-28、merge commit `53c1b5c338ae804c5f2691ce6a01d5b10dac954b`、head `f28c45666fdced9776643a1c3845a05748d5eff4`）

発端: PR #4891 の Backend CI shard 2（job 139365598816）で、同じ JVM の後続 IT が落ちた。

## red（修正前）

- origin/main のまま同じ JVM（`-Pmax.parallel.forks=1 -Pfork.every=0`）で `DuplicateNameHttpConflictRedIT` → `OrgMemberProfileViewContractIT` を走らせると、61 件中 3 件が落ちた（AC-06 ほか）。
- 原因: `DuplicateNameHttpConflictRedIT` が roles 表に誤った priority（99）を commit したまま残し、後続 IT で SUPPORTER が MEMBER 以上と誤判定された。
- 番人 `RolesPriorityLiteralGuardTest` は、修正前のコードで 9 か所を検出して落ちた。

## green（修正後）

- 同じ条件（`-Pmax.parallel.forks=1 -Pfork.every=0`）で全件緑。
- 番人 `RolesPriorityLiteralGuardTest` は 5/5 緑。
- PR #4931 の CI は全緑で merge queue を通過した。

## 回帰テスト

- `RolesPriorityLiteralGuardTest`: roles への priority 直書きを SQL と JPA の両経路で検出する。`KNOWN_VIOLATIONS` には陳腐化防止と `@Transactional` の検査が付く。
- `RoleSeedSupportIT`: 汚染行を commit してから `hasRoleOrAbove` の判定まで確かめる。

## 実機E2E・アリシゼーションを行わない理由

テスト基盤（`backend/src/test` と `TEST_CONVENTION.md`）だけの変更で、本番コードにも画面にも変更がない。scope は `test-only` で、実機・探索は `not-applicable`（完了証拠ゲートの規則どおり）。

## 前提

roles への書き込みの共通ヘルパーは CMP-261125-0612（PR #4860）で先にマージ済み。旧案の PR #4923 は #4860 と重複したため閉じた。
