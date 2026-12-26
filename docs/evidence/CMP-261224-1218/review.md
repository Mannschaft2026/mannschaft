# CMP-261224-1218 検分記録（実装 PR #6304）

- 検分日: 2026-12-26（UTC）
- 検分者: Claude（書いた側と別の独立エージェント。読み取り専用。殿の見立ては渡さず差分と目的だけを渡した）。Codex は OpenAI 組織の設定（月額 API クレジット特典の組織は Codex 不可）で起動できず、マスターの承認を得て Claude 検分で代替した。
- 対象: `git diff ffa476916^1 ffa476916`（#6304 のマージ差分、46 ファイル、PR head af4dc3104）
- 観点: `.claude/commands/検分.md` の品質ゲート。認可の取りこぼし、変えてはいけない箇所、新しい判定と受信者解決 SQL、マイグレーション、403/404、テストの実効性、FE。

## 総合判定
条件付き合格（重大・中の指摘なし。軽微 3 件。条件の「ビルドとテストが緑」は、PR head af4dc3104 の CI 全チェック成功（2026-12-24 23:14Z に最後の Test (shard 5) が success）とマージキューの通過で満たした）

## 問題なしとした点
- ffa476916 時点で MANAGE_CONTENT を判定に使う箇所を全部見た。ブログ各ガード、BlogMediaAcl、BlogPostService、掲載申請、Digest、TeamPageService:516、AnnouncementRangeTemplateAuthorizer、BroadcastAudienceResolver、通知 Listener は新しい判定へ移った。残る BulletinAccessGuard:191,213 と TeamPageService:425 は DEPUTY の権限グループだけを数える経路で問題なし。
- SEND_NOTIFICATION（意図的な DEPUTY 既定付与）は変わっていない。
- `hasAdminOrDelegatedPermissionInScope` は旧判定から role_permissions の分岐を除いただけで、チームと組織の列の取り違えなし。
- V309.20261224133512 は順序・冪等性に問題なし。V70.017 は未改変でチェックサムを保つ。
- 403/404 は従来のコードのままで、存在の漏えいは悪化していない。
- FE の `canPublishToBlog` は BE と既存のブログ導線の判定に一致し、権限読み込み前・失敗時は非表示（安全側）。

## 軽微な指摘（追補で対応）
1. 組織スコープの新クエリ（UserRoleRepository の `countDeputyAdminWithDelegatedPermissionInOrganization` / `findDelegatedDeputyAdminUserIdsByOrganizationId`）を、DEPUTY×MANAGE_CONTENT の既定行がある状態で試す IT が無い（チームだけ）。MEMBER が DEPUTY 向け権限グループを持つ場合の DB 試験も無い。SQL 自体は目視で正しい。
2. teams/[slug]/timeline-digest.vue のコメント「権限の取得もゲートが ok になってから行う」に対し、`useRoleAccess` の既定 watchScope=true により slug 切替時はゲート前に `/me/permissions` を呼ぶ。初回は問題なく、既存ページと同じ書き方で悪化ではない。`{ watchScope: false }` で揃えられる。
3. authz_patrol/delegated_contracts.tsv の種類・根拠列が一部ずれ（:42、:83/:96）。試験の判定には使われない列。:42 の ROLE 行はチームの個別紹介削除の回帰を巡回試験では捕まえない（ManageContentDelegationIT が受け持つ。以前から）。

## 実機確認との突き合わせ
実機確認（2026-12-25、e76151a99）で、組織の委任なし副管理者がブログ作成・編集・公開・削除・設定・ダイジェスト公開・範囲テンプレートで 403/404 になること、掲載申請の通知が委任なし副管理者に届かないことを確認した（指摘 1 の経路の実 DB での裏付け。ただし既定行が消えた後の DB での確認）。
