# CMP-261224-1219 検分記録（実装 PR #5707）

- 検分日: 2026-12-26（UTC）
- 検分者: Claude（書いた側と別の独立エージェント。読み取り専用）。Codex は OpenAI 組織の設定（月額 API クレジット特典の組織は Codex 不可）で起動できず、マスターの承認を得て Claude 検分で代替した。
- 対象: `git diff b82e53aa8^1 b82e53aa8`（#5707 のマージ差分、115 ファイル、PR head 958027d01）
- 観点: `.claude/commands/検分.md` の品質ゲート。権限グループの変更系操作がすべてスコープ ADMIN 専用か、DEPUTY_ADMIN の自己昇格経路が残っていないか、存在の漏えい、スコープの取り違え、既存データ、FE、テストの実効性。

## 総合判定
合格（重大・中の指摘なし。軽微 4 件、修正は任意）

## 要点
- `PermissionGroupService.requireMutationAuthority` は `checkScopeAdminOnly` だけを呼ぶ（殿が main で裏取り: PermissionGroupService.java:692-694）。作成・更新・複製・削除・一括割当・単件追加・単件解除がすべてこれを通り、割当系は対象を読む前に判定する。
- 変更系の呼び出し元は TeamController・OrganizationController・AdminPermissionGroupController の 3 つだけ。ロール変更・除名・ブロック・招待・アーカイブ復元からも DEPUTY が権限を付ける経路は見つからない。
- スコープはグループ自身の team_id / organization_id から決まり、チーム ADMIN が組織のグループを触ると 404。
- `PermissionGroupAdminOnlyMutationContractIT` が TEAM・ORGANIZATION × 委任なし・委任済み DEPUTY で全変更操作の 403 と DB・実効権限の不変を検証している。

## 軽微な指摘
1. 設計書 F01.2 02_api_design.md:33,38 の一覧取得が「ADMIN」のまま（実装と FE は DEPUTY の閲覧も許す）。DELETE 行の「論理削除」も実装（物理削除）とずれ（以前から）。
2. V309.20261223035435 の背景コメントの ADMIN 専用権限の件数（5）が実際（6）と違う。
3. Flyway の major V309 が main の既存 V309（#4559）と重複（out-of-order: true のため動作影響なし）。
4. TeamController / OrganizationController の一覧 GET のコメントが古い。MemberTable.vue:230 付近に処理を伴わない古い JSDoc。

## 残るリスク
- 割当を持つ DEPUTY は自分のロール変更・割当外しもできない（仕様どおりと読める）。
- アーカイブ復元で権限グループ割当を戻す処理は未実装。将来入れる時は ADMIN 判定が必要。

実機確認（2026-12-25、e76151a99）では D1・D2（MANAGE_CONTENT 保持）・MEMBER・他チーム ADMIN の作成・更新・自分への割当が 403/404、ADMIN は成功した。
