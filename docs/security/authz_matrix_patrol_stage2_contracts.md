# 認可の機械巡回試験 第2段の契約表（資源隊・主体隊へ渡す材料）

> 戦役: CMP-261216-0851「認可の根治 第一陣」の第2段（実在資源を作って叩く／主体に SUPPORTER・GUEST・委譲権限つき DEPUTY_ADMIN を加える）。
> 第1段の説明は [`authz_matrix_patrol.md`](authz_matrix_patrol.md)、物見隊の実測は `authz_matrix_patrol_stage2_survey.md`（PR #5966。本書作成時点で main 未マージ）。
> 本書は**文書だけ**。製品コード・試験コード・例外台帳・Gradle は変えていない。

## 0. 前提と読み方

| 項 | 内容 |
|---|---|
| 調べた版 | `origin/main` の `75450110c8`（2026-12-17） |
| 確定と未確認 | コードまたは正本の file:line で確かめたものだけを確定として書く。推測・未読は「未確認」と明記する |
| 行の数え方の注意 | 物見隊の実測（`c4d3630846`）時点の分類台帳は **625 行・DELEGATED 61 行**。その後 `d253c2fded`（PR #5934、画面→API 抽出の是正）で分類台帳が **988 行・DELEGATED 115 行**に増えた（61 行のうち 60 行は DELEGATED のまま。`PUT /api/v1/organizations/{slug}/member-subtab-visibility` の 1 行は main の台帳では DELEGATED でない／分類替え）。巡回は `PatrolRow#loadClassification`（`PatrolRow.java`）で台帳の**全行**を読むので、第2段の実装が相手にするのは 988 行。**本書は main の 988 行を対象にする**（依頼の「61 行」「624 行」はこの差を含めて読み替える） |
| パスの起点 | 本体は `backend/src/main/java/com/mannschaft/app/`、試験は `backend/src/test/java/com/mannschaft/app/`。表中で省略することがある |
| 判定 API の種類 | **A** = `AccessControlService#checkPermission`/`hasPermission`（`role/service/DefaultAccessControlService.java:801,820` → `RoleService#resolveEffectivePermissions` `role/service/RoleService.java:874`）。**B** = `hasAdminOrPermissionInScope`/`checkAdminOrHasPermissionInScope`/`checkAdminOrHasPermission`（`DefaultAccessControlService.java:629,674,723`）。意味の違いは §2.1 |

---

## 1. 委譲（DELEGATED）区分の契約表（AC-8 前半・AC-16 の材料）

### 1.1 要点（件数）

- DELEGATED は **115 行**（GET 9・書き込み 106）。全行の権限名と許可経路を §1.4 に載せた。
- 判定 API の種類: **A 59 行**、**B 54 行**、**混在 2 行**（一斉配信 broadcast のチーム版・組織版。チャネルごとに作成先の門へ委ねる）。権限名に依存しない DELEGATED 行は 0。
- **ADMIN でも権限表（`role_permissions`）が要る**（A で、ADMIN ロールの OR 経路が無い）のは **24 行**: `MANAGE_FRIEND_TEAMS` 14 行、`MANAGE_ORG_AFFILIATION` 9 行、`PROXY_CONSENT_APPROVE` 1 行。物見隊 §C の「ADMIN でも 403」はこの型。
- A でも前段に ADMIN ロールの判定がある（ADMIN は権限表なしで通る）のは 35 行: 掲示板 `MANAGE_CONTENT` 21 行（`isAdmin` の後に `roleService.hasPermission`）、ウィジェット表示設定 2、招待再発行 `INVITE_MEMBERS` 6＋会員招待 1、activity-sync-preview 2、予定コメント削除 1、タイムライン 2。
- B の 54 行: 確認通知 `SEND_NOTIFICATION` 30、ブログ `MANAGE_CONTENT` 12、アンケート `MANAGE_SURVEYS` 8、お知らせ範囲テンプレート 2、ダイジェスト公開 1（`BLOG_WRITE_PERMISSION`＝`MANAGE_CONTENT`）、チームメンバー紹介の削除 1。

### 1.2 DEPUTY_ADMIN 自体（委譲権限なし）に許可がある契約

主体隊の「権限なし DEPUTY_ADMIN」が**拒否されないのが正しい**行。巡回で「DEPUTY_ADMIN（権限なし）は拒否」を一律に期待してはならない。

| 契約 | 行 | 許可の根拠 | 権限名が効く主体 |
|---|---|---|---|
| T6 タイムライン新規投稿（TEAM・ORG） | `POST /api/v1/timeline/posts` | `TimelinePostService.java:487-501` `checkCanCreateInManagedScope`: `isAdminOrAbove` なら return | MEMBER だけ `MANAGE_POSTS` が要る。SUPPORTER・GUEST は §4 |
| T8 タイムライン投稿の更新 | `PATCH /api/v1/timeline/posts/{id}` | `TimelinePostAccessGuard.java:47-70`: 他人の投稿は `checkCanManage`＝`isAdminOrAbove` | なし（DEPUTY は権限不要）。資格が仕様と違う件は CMP-261216-0924 |
| 予定の活動連携プレビュー（チーム・組織） | `POST /api/v1/{teams/{teamPublicId}\|organizations/{orgPublicId}}/schedules/{scheduleId}/activity-sync-preview` | `ScheduleService.java:731-741` `checkScheduleManagementAccess`: `isAdminOrAbove` なら通す | MEMBER は `MANAGE_SCHEDULES` が要る |
| お知らせ範囲テンプレート（チーム・組織） | `POST /api/v1/{teams/{teamId}\|organizations/{orgId}}/announcement-templates` | `social/announcement/AnnouncementRangeTemplateAuthorizer.java:40-50`: `isAdminOrAbove` で通す | 組織でグループ項目を含むときだけ `MANAGE_CONTENT` |
| チームメンバー紹介の削除（組織ページ分岐） | `DELETE /api/v1/team/members/{id}` | `member/service/TeamPageService.java:464-472`: 組織ページは `isAdminOrAbove` | チームの個別紹介は `MANAGE_CONTENT`（B） |
| 一斉配信（チーム・組織）の SCHEDULE・TIMELINE_POST チャネル | `POST /api/v1/{teams/{teamId}\|organizations/{orgId}}/broadcast` | チャネルごとに作成先の門へ委ねる（上の T6・予定の門） | BLOG_POST チャネルだけ `MANAGE_CONTENT`。SURVEY・BULLETIN・TODO チャネルは権限名の判定を検出しなかった（未確認: 呼び出しグラフの取りこぼしの可能性） |

加えて、本番の seed では **DEPUTY_ADMIN に `is_default=1` が付いている権限が 2 つある**（`MANAGE_CONTENT` B276 baseline:30831、`SEND_NOTIFICATION` :30846）。B 型（`hasAdminOrPermissionInScope`）の DEPUTY 経路は `role_permissions.is_default=1` も見る（`role/repository/UserRoleRepository.java:897-941`）ので、**権限グループを持たない DEPUTY_ADMIN でも、本番の seed を入れた DB では確認通知 30 行・ブログ 12 行（ほか B 型の `MANAGE_CONTENT` 行）が通る**。一方 A 型（`RoleService#resolveEffectivePermissions`）の DEPUTY は**権限グループだけ**を見る（`RoleService.java:943-945`）ので、同じ `MANAGE_CONTENT` でも掲示板（A 型）は権限グループが無いと通らない。主体隊はこの非対称を期待値に入れること（§2.1）。

> **CMP-261224-1218（2026-12-24）以後**: `MANAGE_CONTENT` の DEPUTY_ADMIN 既定付与は V309 で取り除き、`MANAGE_CONTENT` を見る判定は `hasAdminOrDelegatedPermissionInScope`（権限グループの委任だけ）に変えた。上の段落と下の表の「ブログの B 型は権限グループ無しの DEPUTY でも通る」は当時の状態で、現在は拒否する（試験資源 `delegated_contracts.tsv` は `DENY`）。`SEND_NOTIFICATION` の既定付与は変えていない。

### 1.3 「権限以外の許可経路」の主なもの

| 経路 | 行 | 根拠 |
|---|---|---|
| 作成者本人 | アンケートの督促・更新・削除・公開・締切・設問追加（`SurveyAccessGuard#canManage` 作成者 OR ADMIN OR `MANAGE_SURVEYS` の DEPUTY）、予定コメント削除（投稿者本人）、確認通知の下書き（作成者本人の行しか引かない） | `survey/service/SurveyAccessGuard.java:85-173`、`schedule/service/ScheduleCommentAccessGuard.java`、`notification/confirmable/service/ConfirmableNotificationDraftService.java:138-144` |
| 作成者本人（**ただし個人記事だけ**） | ブログ記事の書き込み 12 行。チーム・組織の記事は作者でも MEMBER は通さない（台帳の rationale「作成者または isScopeManager」は不正確） | `cms/service/BlogPostViewAccessGuard.java:91-103` |
| ADMIN ロール（無条件） | B 型の全行、A 型でも前段に `isAdmin`/`isAdminOrAbove` を置く行 | §1.1 |
| SYSTEM_ADMIN の免除 | 代理入力同意の承認 `PATCH /proxy-input-consents/{id}/approve` | `proxy/service/ProxyInputConsentService.java` |

### 1.4 DELEGATED 全 115 行

列: 種類（A/B/混在）・権限名・権限以外の許可経路（`[認可]`＝門、`[可視性(不在扱い)]`＝見えなければ不在と同じ応答、`[絞り込み]`＝行を絞るだけ）・根拠（先頭 2 件）。

| メソッド | パス | 種類 | 権限名 | 権限以外の許可経路・効き方 | 根拠 |
|---|---|---|---|---|---|
| POST | `/api/v1/bulletin/categories` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| DELETE | `/api/v1/bulletin/categories/{categoryId}` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| PUT | `/api/v1/bulletin/categories/{categoryId}` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| DELETE | `/api/v1/bulletin/replies/{replyId}` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| DELETE | `/api/v1/bulletin/threads/{threadId}` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/bulletin/threads/{threadId}/archive` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| PATCH | `/api/v1/bulletin/threads/{threadId}/lock` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| PATCH | `/api/v1/bulletin/threads/{threadId}/pin` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| PATCH | `/api/v1/bulletin/threads/{threadId}/priority` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders/{folderId}` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders/{folderId}` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| PATCH | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/threads/{threadId}/folder` | A | MANAGE_CONTENT;MANAGE_SURVEYS | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/categories` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/categories/{categoryId}` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/categories/{categoryId}` | A | MANAGE_CONTENT | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/archive` | A | MANAGE_CONTENT;MANAGE_SURVEYS | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/lock` | A | MANAGE_CONTENT;MANAGE_SURVEYS | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/pin` | A | MANAGE_CONTENT;MANAGE_SURVEYS | [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(MANAGE_CONTENT)。DEPUTY は権限グループのみ・MEMBER は MEMBER の role_permissions/グループで通り得る（A 意味論）。DEPUTY 素は不可。VILLAGE/PERSONAL は判定しない。他人の返信/スレッド削除は本人なら権限不要（B6/B18/B32/B48）。全体に在籍（読… | bulletin/service/BulletinAccessGuard.java:191；bulletin/service/BulletinAccessGuard.java:65(定数) |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies/{replyId}` | A | MANAGE_SURVEYS;MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND ／ [認可/A/MANAGE_CONTENT] requireManageContent: isAdmin(ADMIN 無条件・:187)→roleService.hasPermission(M… | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/chat/channels/{channelId}/membership-invite` | A | INVITE_MEMBERS | [認可/A/INVITE_MEMBERS] canIssueWithRole: ロール名 ADMIN は無条件（:30）／DEPUTY_ADMIN は hasPermission(INVITE_MEMBERS)（グループのみ）／他は不可 | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| POST | `/api/v1/blog/media/upload-url` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） ／ [認可/B/MANAGE_CONTENT] TEAM/ORG のメディア: ADMIN か MANAGE_CONTENT の DEPUTY のみ（親チーム上限 AN… | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| POST | `/api/v1/blog/media/{mediaId}/complete` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] TEAM/ORG のメディア: ADMIN か MANAGE_CONTENT の DEPUTY のみ（親チーム上限 AND）。PERSONAL は本人のみ（:182）。作成者でもチーム記事には不可 ／ [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403… | common/ScopeContentAccessGate.java:316；cms/service/BlogMediaAclService.java:188 |
| POST | `/api/v1/blog/posts` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] requireScopeManager: 本文で teamId/orgId を指定したときだけ ADMIN か MANAGE_CONTENT の DEPUTY を要求（親チーム上限 AND）。個人ブログ（スコープ指定なし）は権限名に依存しない | common/ScopeContentAccessGate.java:316；cms/service/BlogPostService.java:488 |
| DELETE | `/api/v1/blog/posts/{id}` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PUT | `/api/v1/blog/posts/{id}` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PATCH | `/api/v1/blog/posts/{id}/auto-save` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| POST | `/api/v1/blog/posts/{id}/duplicate` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| GET | `/api/v1/blog/posts/{id}/edit-source` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| DELETE | `/api/v1/blog/posts/{id}/preview-token` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| POST | `/api/v1/blog/posts/{id}/preview-token` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PATCH | `/api/v1/blog/posts/{id}/public-visible` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） ／ [認可/B/MANAGE_CONTENT] canWriteViaGate: TEAM/ORG 記事は ADMIN か MANAGE_CONTENT の DEPUT… | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PATCH | `/api/v1/blog/posts/{id}/publish` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PUT | `/api/v1/dashboard/organization/{orgPublicId}/widget-visibility` | A | DASHBOARD_WIDGET_VISIBILITY_MANAGE | [認可/A/DASHBOARD_WIDGET_VISIBILITY_MANAGE] checkUpdatePermission: isAdmin（:363 ADMIN 無条件）→ isSystemAdmin（:366）→ checkPermission。DEPUTY はグループのみ、MEMBER は role_permissions/グループで通り得る。前段 checkMembershipForWrite | dashboard/service/DashboardWidgetVisibilityService.java:369；dashboard/service/DashboardWidgetVisibilityService.java:69(定数) |
| PUT | `/api/v1/dashboard/team/{teamPublicId}/widget-visibility` | A | DASHBOARD_WIDGET_VISIBILITY_MANAGE | [認可/A/DASHBOARD_WIDGET_VISIBILITY_MANAGE] checkUpdatePermission: isAdmin（:363 ADMIN 無条件）→ isSystemAdmin（:366）→ checkPermission。DEPUTY はグループのみ、MEMBER は role_permissions/グループで通り得る。前段 checkMembershipForWrite | dashboard/service/DashboardWidgetVisibilityService.java:369；dashboard/service/DashboardWidgetVisibilityService.java:69(定数) |
| POST | `/api/v1/timeline-digest/{id}/publish` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] ダイジェストの実スコープで ADMIN か MANAGE_CONTENT の DEPUTY のみ（作成者経路なし） | digest/service/DigestGenerationService.java:185；digest/service/DigestGenerationService.java:68(定数) |
| DELETE | `/api/v1/team/members/{id}` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] TEAM の個別紹介は ADMIN か MANAGE_CONTENT の DEPUTY。ORG ページは checkPageAdminOrNotFound＝isAdminOrAbove（:452。DEPUTY 素で可・権限名に依存しない）。不許可は 404 | member/service/TeamPageService.java:468 |
| PUT | `/api/v1/organizations/{orgId}/confirmable-notification-settings` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationSettingsController.java:80；notification/confirmable/controller/OrgConfirmableNotificationSettingsController.java:47(定数) |
| POST | `/api/v1/organizations/{orgId}/confirmable-notification-templates` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationTemplateController.java:90；notification/confirmable/controller/OrgConfirmableNotificationTemplateController.java:58(定数) |
| DELETE | `/api/v1/organizations/{orgId}/confirmable-notification-templates/{templateId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| PUT | `/api/v1/organizations/{orgId}/confirmable-notification-templates/{templateId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| POST | `/api/v1/organizations/{orgId}/confirmable-notifications` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationController.java:89；notification/confirmable/controller/OrgConfirmableNotificationController.java:70(定数) |
| GET | `/api/v1/organizations/{orgId}/confirmable-notifications/drafts` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:108；notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:45(定数) |
| POST | `/api/v1/organizations/{orgId}/confirmable-notifications/drafts` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:108；notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:45(定数) |
| GET | `/api/v1/organizations/{orgId}/confirmable-notifications/drafts/{draftId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:108；notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:45(定数) |
| PUT | `/api/v1/organizations/{orgId}/confirmable-notifications/drafts/{draftId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:108；notification/confirmable/controller/OrgConfirmableNotificationDraftController.java:45(定数) |
| POST | `/api/v1/organizations/{orgId}/confirmable-notifications/recipient-preview` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableNotificationController.java:104；notification/confirmable/controller/OrgConfirmableNotificationController.java:70(定数) |
| PATCH | `/api/v1/organizations/{orgId}/confirmable-notifications/{notificationId}/cancel` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| POST | `/api/v1/organizations/{orgId}/confirmable-notifications/{notificationId}/resend-reminder` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| POST | `/api/v1/organizations/{orgId}/confirmable-recipient-groups` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableRecipientGroupController.java:52；notification/confirmable/controller/OrgConfirmableRecipientGroupController.java:41(定数) |
| DELETE | `/api/v1/organizations/{orgId}/confirmable-recipient-groups/{groupId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableRecipientGroupController.java:88；notification/confirmable/controller/OrgConfirmableRecipientGroupController.java:41(定数) |
| PUT | `/api/v1/organizations/{orgId}/confirmable-recipient-groups/{groupId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/OrgConfirmableRecipientGroupController.java:75；notification/confirmable/controller/OrgConfirmableRecipientGroupController.java:41(定数) |
| PUT | `/api/v1/teams/{teamId}/confirmable-notification-settings` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationSettingsController.java:82；notification/confirmable/controller/TeamConfirmableNotificationSettingsController.java:49(定数) |
| POST | `/api/v1/teams/{teamId}/confirmable-notification-templates` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationTemplateController.java:93；notification/confirmable/controller/TeamConfirmableNotificationTemplateController.java:60(定数) |
| DELETE | `/api/v1/teams/{teamId}/confirmable-notification-templates/{templateId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| PUT | `/api/v1/teams/{teamId}/confirmable-notification-templates/{templateId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| POST | `/api/v1/teams/{teamId}/confirmable-notifications` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationController.java:90；notification/confirmable/controller/TeamConfirmableNotificationController.java:72(定数) |
| GET | `/api/v1/teams/{teamId}/confirmable-notifications/drafts` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:108；notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:45(定数) |
| POST | `/api/v1/teams/{teamId}/confirmable-notifications/drafts` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:108；notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:45(定数) |
| GET | `/api/v1/teams/{teamId}/confirmable-notifications/drafts/{draftId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:108；notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:45(定数) |
| PUT | `/api/v1/teams/{teamId}/confirmable-notifications/drafts/{draftId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:108；notification/confirmable/controller/TeamConfirmableNotificationDraftController.java:45(定数) |
| POST | `/api/v1/teams/{teamId}/confirmable-notifications/recipient-preview` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableNotificationController.java:105；notification/confirmable/controller/TeamConfirmableNotificationController.java:72(定数) |
| PATCH | `/api/v1/teams/{teamId}/confirmable-notifications/{notificationId}/cancel` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| POST | `/api/v1/teams/{teamId}/confirmable-notifications/{notificationId}/resend-reminder` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] requireSendPermission: ADMIN か SEND_NOTIFICATION の DEPUTY のみ。資源の実スコープとパスを突合。拒否は関係者 403／部外者 404 | notification/confirmable/service/ConfirmableScopeAuthorizer.java:61；notification/confirmable/service/ConfirmableScopeAuthorizer.java:35(定数) |
| POST | `/api/v1/teams/{teamId}/confirmable-recipient-groups` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableRecipientGroupController.java:55；notification/confirmable/controller/TeamConfirmableRecipientGroupController.java:43(定数) |
| DELETE | `/api/v1/teams/{teamId}/confirmable-recipient-groups/{groupId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableRecipientGroupController.java:92；notification/confirmable/controller/TeamConfirmableRecipientGroupController.java:43(定数) |
| PUT | `/api/v1/teams/{teamId}/confirmable-recipient-groups/{groupId}` | B | SEND_NOTIFICATION | [認可/B/SEND_NOTIFICATION] checkAdminOrHasPermissionInScope: ADMIN か SEND_NOTIFICATION の DEPUTY のみ（Controller 直） | notification/confirmable/controller/TeamConfirmableRecipientGroupController.java:79；notification/confirmable/controller/TeamConfirmableRecipientGroupController.java:43(定数) |
| PATCH | `/api/v1/proxy-input-consents/{id}/approve` | A | PROXY_CONSENT_APPROVE | [認可/A/PROXY_CONSENT_APPROVE] SYSTEM_ADMIN は免除（:158）。それ以外は checkPermission（ADMIN も権限表が要る）。自己承認は常に拒否（:152） | proxy/service/ProxyInputConsentService.java:159 |
| GET | `/api/v1/organizations/{slug}/invite-reissue-requests` | A | INVITE_MEMBERS | [認可/A/INVITE_MEMBERS] canIssueWithRole: ロール名 ADMIN は無条件（:30）／DEPUTY_ADMIN は hasPermission(INVITE_MEMBERS)（グループのみ）／他は不可 | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| POST | `/api/v1/organizations/{slug}/invite-reissue-requests/{id}/decline` | A | INVITE_MEMBERS | [認可/A/INVITE_MEMBERS] canIssueWithRole: ロール名 ADMIN は無条件（:30）／DEPUTY_ADMIN は hasPermission(INVITE_MEMBERS)（グループのみ）／他は不可 | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| POST | `/api/v1/organizations/{slug}/invite-reissue-requests/{id}/reissue` | A | INVITE_MEMBERS | [認可/A/INVITE_MEMBERS] canIssueWithRole: ロール名 ADMIN は無条件（:30）／DEPUTY_ADMIN は hasPermission(INVITE_MEMBERS)（グループのみ）／他は不可 | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| GET | `/api/v1/teams/{slug}/invite-reissue-requests` | A | INVITE_MEMBERS | [認可/A/INVITE_MEMBERS] canIssueWithRole: ロール名 ADMIN は無条件（:30）／DEPUTY_ADMIN は hasPermission(INVITE_MEMBERS)（グループのみ）／他は不可 | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| POST | `/api/v1/teams/{slug}/invite-reissue-requests/{id}/decline` | A | INVITE_MEMBERS | [認可/A/INVITE_MEMBERS] canIssueWithRole: ロール名 ADMIN は無条件（:30）／DEPUTY_ADMIN は hasPermission(INVITE_MEMBERS)（グループのみ）／他は不可 | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| POST | `/api/v1/teams/{slug}/invite-reissue-requests/{id}/reissue` | A | INVITE_MEMBERS | [認可/A/INVITE_MEMBERS] canIssueWithRole: ロール名 ADMIN は無条件（:30）／DEPUTY_ADMIN は hasPermission(INVITE_MEMBERS)（グループのみ）／他は不可 | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| POST | `/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/activity-sync-preview` | A | MANAGE_SCHEDULES | [認可/A/MANAGE_SCHEDULES] checkManagementScopeAccess: SYSTEM_ADMIN（:719）／isAdminOrAbove（:733。ADMIN・DEPUTY は権限名なしで可）／実効ロール MEMBER かつ hasPermission(MANAGE_SCHEDULES) | schedule/service/ScheduleService.java:737；schedule/service/ScheduleService.java:77(定数) |
| DELETE | `/api/v1/schedules/{scheduleId}/comments/{commentId}` | A | DELETE_OTHERS_CONTENT | [認可/A/DELETE_OTHERS_CONTENT] canDeleteComment: 投稿者本人／isModerator（予定作成者・SYSTEM_ADMIN・実効ロール ADMIN :330-341）／TEAM 予定のみ hasPermission(DELETE_OTHERS_CONTENT)。DEPUTY はグループのみ・MEMBER は role_permissions でも通り得る。ORG 予定は権限名を見ない | schedule/service/ScheduleCommentAccessGuard.java:288；schedule/service/ScheduleCommentAccessGuard.java:55(定数) |
| POST | `/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/activity-sync-preview` | A | MANAGE_SCHEDULES | [認可/A/MANAGE_SCHEDULES] checkManagementScopeAccess: SYSTEM_ADMIN（:719）／isAdminOrAbove（:733。ADMIN・DEPUTY は権限名なしで可）／実効ロール MEMBER かつ hasPermission(MANAGE_SCHEDULES) | schedule/service/ScheduleService.java:737；schedule/service/ScheduleService.java:77(定数) |
| POST | `/api/v1/organizations/{orgId}/announcement-templates` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] checkWritable: まず isAdminOrAbove（:40。DEPUTY 素で可）。グループ項目を含む ORG テンプレートのときだけ ADMIN か MANAGE_CONTENT の DEPUTY（GROUP_ITEMS_PERMISSION）。TEAM でグループ項目は 400 | social/announcement/AnnouncementRangeTemplateAuthorizer.java:44；social/announcement/AnnouncementRangeTemplateAuthorizer.java:23(定数) |
| POST | `/api/v1/organizations/{orgId}/broadcast` | 混在 | MANAGE_CONTENT;MANAGE_SCHEDULES;MANAGE_SURVEYS;MANAGE_POSTS | チャネル別に作成先の門に委ねる（AnnouncementBroadcastService:100 adapter.createContent）: BLOG_POST→BlogPostService#createPost の requireScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）／SCHEDULE→ScheduleService の checkManagementScopeAccess（ADMIN・DEPUTY 素で可、MEMBER は MANAGE_SCHEDULE… | social/announcement/audience/BroadcastAudienceResolver.java:568；social/announcement/audience/BroadcastAudienceResolver.java:71(定数) |
| DELETE | `/api/v1/teams/{id}/friend-feed/forwards/{forwardId}` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし） | social/service/FriendContentForwardService.java:372；social/service/FriendContentForwardService.java:75(定数) |
| POST | `/api/v1/teams/{id}/friend-feed/{postId}/forward` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし） | social/service/FriendContentForwardService.java:372；social/service/FriendContentForwardService.java:75(定数) |
| POST | `/api/v1/teams/{id}/friend-folders` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendFolderService.java:337；social/service/TeamFriendFolderService.java:57(定数) |
| DELETE | `/api/v1/teams/{id}/friend-folders/{folderId}` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendFolderService.java:337；social/service/TeamFriendFolderService.java:57(定数) |
| PUT | `/api/v1/teams/{id}/friend-folders/{folderId}` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendFolderService.java:337；social/service/TeamFriendFolderService.java:57(定数) |
| POST | `/api/v1/teams/{id}/friend-folders/{folderId}/members` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendFolderService.java:337；social/service/TeamFriendFolderService.java:57(定数) |
| DELETE | `/api/v1/teams/{id}/friend-folders/{folderId}/members/{teamFriendId}` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendFolderService.java:337；social/service/TeamFriendFolderService.java:57(定数) |
| GET | `/api/v1/teams/{id}/friend-forward-exports` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし） | social/service/FriendContentForwardService.java:372；social/service/FriendContentForwardService.java:75(定数) |
| POST | `/api/v1/teams/{id}/friends/follow` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る） ／ [認可/A/MANAGE_FRIEND_TEAMS] resolveTarget: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendsService.java:501；social/service/TeamFriendsService.java:65(定数) |
| POST | `/api/v1/teams/{id}/friends/follow-operations` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] resolveTarget: checkPermission のみ（ADMIN も権限表が要る） ／ [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendFollowBySlugService.java:55；social/service/TeamFriendFollowBySlugService.java:29(定数) |
| DELETE | `/api/v1/teams/{id}/friends/follow/{targetTeamId}` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] unfollow: checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendsService.java:286；social/service/TeamFriendsService.java:65(定数) |
| POST | `/api/v1/teams/{teamId}/announcement-templates` | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] checkWritable: まず isAdminOrAbove（:40。DEPUTY 素で可）。グループ項目を含む ORG テンプレートのときだけ ADMIN か MANAGE_CONTENT の DEPUTY（GROUP_ITEMS_PERMISSION）。TEAM でグループ項目は 400 | social/announcement/AnnouncementRangeTemplateAuthorizer.java:44；social/announcement/AnnouncementRangeTemplateAuthorizer.java:23(定数) |
| POST | `/api/v1/teams/{teamId}/broadcast` | 混在 | MANAGE_CONTENT;MANAGE_SCHEDULES;MANAGE_SURVEYS;MANAGE_POSTS | チャネル別に作成先の門に委ねる（AnnouncementBroadcastService:100 adapter.createContent）: BLOG_POST→BlogPostService#createPost の requireScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）／SCHEDULE→ScheduleService の checkManagementScopeAccess（ADMIN・DEPUTY 素で可、MEMBER は MANAGE_SCHEDULE… | social/announcement/audience/BroadcastAudienceResolver.java:568；social/announcement/audience/BroadcastAudienceResolver.java:71(定数) |
| GET | `/api/v1/teams/{teamId}/friend-feed` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] requireManageFriendTeams: checkPermission のみ（ADMIN も権限表が要る）。前段に親チーム上限 | social/service/FriendFeedService.java:229；social/service/FriendFeedService.java:55(定数) |
| GET | `/api/v1/teams/{teamId}/friends/incoming` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendIncomingFollowFacade.java:26 |
| GET | `/api/v1/teams/{teamId}/friends/pending` | A | MANAGE_FRIEND_TEAMS | [認可/A/MANAGE_FRIEND_TEAMS] checkPermission のみ（ADMIN も権限表が要る） | social/service/TeamFriendPendingFollowFacade.java:26 |
| POST | `/api/v1/surveys/{surveyId}/remind` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] 作成者本人（:90）／ADMIN か MANAGE_SURVEYS の DEPUTY。前段で他人の下書きは不在 | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| GET | `/api/v1/surveys/{surveyId}/results/team-breakdown` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] ADMIN か MANAGE_SURVEYS の DEPUTY のみ（作成者経路なし）。親チーム上限 AND | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| DELETE | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] canManage: 作成者本人（:151）／ADMIN か MANAGE_SURVEYS の DEPUTY。前段で他人の下書きは不在扱い | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| PATCH | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] canManage: 作成者本人（:151）／ADMIN か MANAGE_SURVEYS の DEPUTY。前段で他人の下書きは不在扱い | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| POST | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/close` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] canManage: 作成者本人（:151）／ADMIN か MANAGE_SURVEYS の DEPUTY。前段で他人の下書きは不在扱い | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| POST | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/publish` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] canManage: 作成者本人（:151）／ADMIN か MANAGE_SURVEYS の DEPUTY。前段で他人の下書きは不在扱い | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| POST | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/questions` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] canManage: 作成者本人（:151）／ADMIN か MANAGE_SURVEYS の DEPUTY。前段で他人の下書きは不在扱い | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| GET | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/respondents` | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/B/MANAGE_SURVEYS] 作成者本人／ADMIN か MANAGE_SURVEYS の DEPUTY／結果閲覧者（survey_result_viewers）＝全件。それ以外の MEMBER は ALL_MEMBERS 公開かつ母集団内な… | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| GET | `/api/v1/teams/{teamSlug}/org-affiliation-restrictions` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| DELETE | `/api/v1/teams/{teamSlug}/org-affiliation-restrictions/{restrictionId}` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| GET | `/api/v1/teams/{teamSlug}/org-applications` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| POST | `/api/v1/teams/{teamSlug}/org-applications` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| DELETE | `/api/v1/teams/{teamSlug}/org-applications/{membershipId}` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| GET | `/api/v1/teams/{teamSlug}/org-invites` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| POST | `/api/v1/teams/{teamSlug}/org-invites/{membershipId}/accept` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| POST | `/api/v1/teams/{teamSlug}/org-invites/{membershipId}/reject` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| DELETE | `/api/v1/teams/{teamSlug}/organizations/{orgSlug}` | A | MANAGE_ORG_AFFILIATION | [認可/A/MANAGE_ORG_AFFILIATION] requireOperator: checkPermission のみ（ADMIN も権限表が要る。OR 経路なし）。読みは親チーム上限 AND（requireOperatorForRead） | team/service/TeamAffiliationAccessGuard.java:44；team/service/TeamAffiliationAccessGuard.java:30(定数) |
| POST | `/api/v1/timeline/posts` | A | MANAGE_POSTS | [認可/A/MANAGE_POSTS] checkCanCreateInManagedScope（TEAM/ORG のみ）: isAdminOrAbove（ADMIN・DEPUTY 素で可）／MEMBER は MANAGE_POSTS 必要／SUPPORTER・GUEST は拒否しない。配下配信指定時だけ checkAdminOrAbove | timeline/service/TimelinePostService.java:496 |
| PATCH | `/api/v1/timeline/posts/{id}` | A | MANAGE_POSTS | [認可/A/MANAGE_POSTS] checkCanEdit: 本人の投稿なら isAdminOrAbove（ADMIN・DEPUTY 素で可）か非 MEMBER（SUPPORTER 等）なら権限不要、MEMBER だけ MANAGE_POSTS。本人でなければ checkCanManage＝isAdminOrAbove（DEPUTY 素で可・権限名なし） | timeline/service/TimelinePostAccessGuard.java:68；timeline/service/TimelinePostAccessGuard.java:35(定数) |

---

## 2. 権限名で判定する行の全洗い出し

### 2.1 判定の意味論（確定）

| API | ADMIN | DEPUTY_ADMIN | MEMBER | SUPPORTER・GUEST | 根拠 |
|---|---|---|---|---|---|
| A: `checkPermission`/`hasPermission` | `role_permissions` の ADMIN 行（`is_default=1`）に権限名があるときだけ真 | **権限グループ**（`permission_groups.target_role='DEPUTY_ADMIN'`・そのスコープ・`user_permission_groups`）にあるときだけ真。`role_permissions` の DEPUTY 行は見ない | 一致する権限グループがあればそれ、無ければ MEMBER の `role_permissions`（`is_default=1`）＋チームの上書き（`team_role_permissions`） | 常に偽 | `RoleService.java:874-988`（:943-952 がロール別の分岐） |
| B: `hasAdminOrPermissionInScope` ほか | **無条件で真**（`isAdmin`） | `role_permissions` の DEPUTY 行（`is_default=1`）**または**権限グループ。加えて有効な利用者・そのスコープの在籍（`memberships.left_at IS NULL`）が要る | 偽 | 偽 | `DefaultAccessControlService.java:674-690`、`UserRoleRepository.java:897-948`（TEAM 版。組織版も同型） |
| `isAdminOrAbove`/`isAdmin`/`hasRoleOrAbove` | ロール名だけ（権限表に依存しない）。ただし `hasRoleOrAbove` は `roles.priority` を引くので **`roles` 表に 6 ロールの行が要る** | | | | `DefaultAccessControlService.java:569-576` |

**キャッシュの注意（確定）**: A 型は `@Cacheable("role-permissions")`（`RoleService.java:873`）。試験の `ConcurrentMapCacheManager` は JVM 内で値を保持する。**権限表・権限グループの seed は、その利用者・スコープで最初に判定が走る前に入れるか、入れた後に `role-permissions` キャッシュを消す**こと（消さないと前の空の結果が返り続ける）。

### 2.2 件数（範囲内 988 行のうち 183 行）

| 区分 | A | B | 混在 | 依存しない※ | 計 |
|---|---|---|---|---|---|
| DELEGATED | 59 | 54 | 2 | 0 | 115 |
| SCOPE_MEMBER | 0 | 40 | 1 | 6 | 47 |
| ADMIN | 0 | 6 | 2 | 0 | 8 |
| SELF | 2 | 8 | 1 | 2 | 13 |
| 計 | 61 | 108 | 6 | 8 | 183 |

※「依存しない」= 権限名が**応答のフラグ・中身にだけ**効き、認可の可否には効かない行（予定コメントの `canDelete`、アンケート作成の応答フラグ、配信先プレビューの push 可否、`me/permissions` の 2 行など）。巡回の正常対照の 2xx には影響しないが、応答本文を比べる検査を足すなら seed が要る。

権限名ごとの行数（認可・可視性・絞り込みのいずれかに効く行）: `MANAGE_SURVEYS` 69（大半は「他人の下書きアンケートを不在扱いにする」可視性。認可の門は 8 行）、`MANAGE_CONTENT` 46、`SEND_NOTIFICATION` 30、`MANAGE_FRIEND_TEAMS` 14、`INVITE_MEMBERS` 11、`MANAGE_ORG_AFFILIATION` 11、`DELETE_OTHERS_CONTENT` 5、`MANAGE_SCHEDULES` 4、`MANAGE_POSTS` 4、`MANAGE_SHIFTS` 3（絞り込み）、`DASHBOARD_WIDGET_VISIBILITY_MANAGE` 2、`PROXY_INPUT_EXECUTE` 2（代理入力時だけ）、`MANAGE_RESERVATIONS` 1（絞り込み）、`PROXY_CONSENT_APPROVE` 1。

`@PreAuthorize` の SpEL で権限名を直接見る箇所、`AccessGuard#hasScopePermission` の利用は **0**（調べ方: `backend/src/main/java` の権限名 API の全呼び出し元から、包むヘルパ（`InviteIssuerPolicy#canIssue`、`BlogPostViewAccessGuard#isScopeManager`、`SurveyAccessGuard#hasSurveyAdminPermission`、`TeamAffiliationAccessGuard`、`ScheduleCommentAccessGuard` ほか）を辿り、分類台帳の handler 列と突き合わせた。名前で解決する呼び出しグラフなので、リフレクション・イベント経由の取りこぼしはありうる＝未確認）。

### 2.3 DELEGATED 以外の権限名依存 68 行

| メソッド | パス | 区分 | 種類 | 権限名 | 権限以外の許可経路・効き方 | 根拠 |
|---|---|---|---|---|---|---|
| GET | `/api/v1/admin/business-alerts/summary` | ADMIN | B | MANAGE_RESERVATIONS | [絞り込み/B/MANAGE_RESERVATIONS] [絞り込み] 予約アラートの対象チーム＝ADMIN のチーム（findAdminTeamIds）＋MANAGE_RESERVATIONS を持つ DEPUTY のチーム（findPermittedTeamIds） | admin/service/AdminBusinessAlertService.java:162；admin/service/AdminBusinessAlertService.java:60(定数) |
| GET | `/api/v1/me/guardianship/children/{childUserId}/announcements` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| POST | `/api/v1/bulletin/attachments` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/bulletin/attachments/upload-url` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| DELETE | `/api/v1/bulletin/attachments/{id}` | ADMIN | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/attachments/{id}/download-url` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| DELETE | `/api/v1/bulletin/reactions` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/reactions` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/bulletin/reactions` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/reactions/summary` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| PUT | `/api/v1/bulletin/replies/{replyId}` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/replies/{replyId}/attachments` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/bulletin/replies/{replyId}/replies` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/threads` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| POST | `/api/v1/bulletin/threads/read-all` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| GET | `/api/v1/bulletin/threads/{threadId}` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| PUT | `/api/v1/bulletin/threads/{threadId}` | ADMIN | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/threads/{threadId}/attachments` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/bulletin/threads/{threadId}/read` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/threads/{threadId}/readers` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/threads` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/search` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}` | ADMIN | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/read-status` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/read-status` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies/{replyId}` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/blog/posts` | SCOPE_MEMBER | B | MANAGE_CONTENT | [可視性(不在扱い)/B/MANAGE_CONTENT] 一覧の絞り込み: スコープ管理者（ADMIN か MANAGE_CONTENT の DEPUTY）なら非公開記事も一覧に含める。それ以外は公開範囲で絞るだけ | cms/service/BlogScopeAccessGuard.java:115 |
| POST | `/api/v1/users/me/blog/posts` | SELF | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] requireScopeManager: 本文で teamId/orgId を指定したときだけ ADMIN か MANAGE_CONTENT の DEPUTY を要求（親チーム上限 AND）。個人ブログ（スコープ指定なし）は権限名に依存しない | common/ScopeContentAccessGate.java:316；cms/service/BlogPostService.java:488 |
| DELETE | `/api/v1/users/me/blog/posts/{id}` | SELF | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PUT | `/api/v1/users/me/blog/posts/{id}` | SELF | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PATCH | `/api/v1/users/me/blog/posts/{id}/publish` | SELF | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| PATCH | `/api/v1/users/me/blog/posts/{id}/self-review` | SELF | B | MANAGE_CONTENT | [認可/B/MANAGE_CONTENT] canWrite: TEAM/ORG 記事は isScopeManager（ADMIN か MANAGE_CONTENT の DEPUTY）のみ・作者でも不可。個人記事は作者本人のみ（:102）。書込不可は可視性で 404/403 ／ [認可/B/MANAGE_CONTENT] 同上（ORG 記事の分岐） | cms/service/BlogPostViewAccessGuard.java:119；cms/service/BlogPostViewAccessGuard.java:56(定数) |
| GET | `/api/v1/dashboard/admin-action-required` | SELF | 混在 | MANAGE_SHIFTS;INVITE_MEMBERS | [絞り込み/B/MANAGE_SHIFTS] [絞り込み] 要対応タスクにシフトの欄を出すか（ADMIN か MANAGE_SHIFTS の DEPUTY・在籍中）。エンドポイントの可否は変えない ／ [絞り込み/A/INVITE_MEMBERS] [絞り込み] 要対応に再招待依頼（INVITE_REISSUE）欄を出すか＝InviteIssuerPolicy#canIssue（ADMIN 無条件・DEPUTY は INVITE_MEMBERS） | shift/service/ShiftManageAccessGate.java:101；shift/service/ShiftManageAccessGate.java:56(定数) |
| GET | `/api/v1/dashboard/organization/{orgPublicId}` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| GET | `/api/v1/dashboard/organization/{orgSlug}/admin-action-required` | ADMIN | 混在 | MANAGE_SHIFTS;INVITE_MEMBERS | [絞り込み/B/MANAGE_SHIFTS] [絞り込み] 要対応タスクにシフトの欄を出すか（ADMIN か MANAGE_SHIFTS の DEPUTY・在籍中）。エンドポイントの可否は変えない ／ [絞り込み/A/INVITE_MEMBERS] [絞り込み] 要対応に再招待依頼（INVITE_REISSUE）欄を出すか＝InviteIssuerPolicy#canIssue（ADMIN 無条件・DEPUTY は INVITE_MEMBERS） | shift/service/ShiftManageAccessGate.java:101；shift/service/ShiftManageAccessGate.java:56(定数) |
| GET | `/api/v1/dashboard/team/{teamPublicId}` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（manageScopeIdsOf）。作成者本人の分は別条件で見える | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:72 |
| GET | `/api/v1/dashboard/team/{teamSlug}/admin-action-required` | ADMIN | 混在 | MANAGE_SHIFTS;INVITE_MEMBERS | [絞り込み/B/MANAGE_SHIFTS] [絞り込み] 要対応タスクにシフトの欄を出すか（ADMIN か MANAGE_SHIFTS の DEPUTY・在籍中）。エンドポイントの可否は変えない ／ [絞り込み/A/INVITE_MEMBERS] [絞り込み] 要対応に再招待依頼（INVITE_REISSUE）欄を出すか＝InviteIssuerPolicy#canIssue（ADMIN 無条件・DEPUTY は INVITE_MEMBERS） | shift/service/ShiftManageAccessGate.java:101；shift/service/ShiftManageAccessGate.java:56(定数) |
| GET | `/api/v1/dashboard/unread-threads` | SELF | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 横断一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（filterScopeAdminOrPermissionScopeIds） | common/ScopeContentAccessGate.java:337；bulletin/service/BulletinSurveyDraftGate.java:95 |
| GET | `/api/v1/me/org-affiliation-eligibility` | SELF | B | MANAGE_ORG_AFFILIATION | [絞り込み/B/MANAGE_ORG_AFFILIATION] [絞り込み] 加盟操作できるチーム＝チーム ADMIN か、権限グループで MANAGE_ORG_AFFILIATION を付与された者（role_permissions は見ない） | organization/service/TeamAffiliationFacade.java:180；organization/service/TeamAffiliationFacade.java:45(定数) |
| GET | `/api/v1/organizations/{slug}/me/permissions` | SELF | 依存しない | (全権限/クエリ) | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/A/(全権限/クエリ)] [非認可:応答内容] 有効権限の一覧（resolveEffectivePermissions）を返すだけ。FE の出し分け元 | organization/controller/OrganizationController.java:622 |
| GET | `/api/v1/organizations/{slug}/team-application-form` | SCOPE_MEMBER | B | MANAGE_ORG_AFFILIATION | [絞り込み/B/MANAGE_ORG_AFFILIATION] [絞り込み] 加盟操作できるチーム＝チーム ADMIN か、権限グループで MANAGE_ORG_AFFILIATION を付与された者（role_permissions は見ない） | organization/service/TeamAffiliationFacade.java:180；organization/service/TeamAffiliationFacade.java:45(定数) |
| GET | `/api/v1/me/invitable-scopes` | SELF | A | INVITE_MEMBERS | [絞り込み/A/INVITE_MEMBERS] [絞り込み] 招待可能スコープ一覧に含めるか＝canIssueWithRole（ADMIN 無条件・DEPUTY は INVITE_MEMBERS グループ） | role/service/InviteIssuerPolicy.java:34；role/service/InviteIssuerPolicy.java:18(定数) |
| GET | `/api/v1/schedules/{scheduleId}/comments` | SCOPE_MEMBER | 依存しない | DELETE_OTHERS_CONTENT | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/A/DELETE_OTHERS_CONTENT] [非認可:応答フラグ] 一覧・作成応答の canDelete（moderator か TEAM 予定の DELETE_OTHERS_CONTENT）を算出するだけ。可否は変えない | schedule/service/ScheduleCommentService.java:603；schedule/service/ScheduleCommentService.java:65(定数) |
| POST | `/api/v1/schedules/{scheduleId}/comments` | SCOPE_MEMBER | 依存しない | DELETE_OTHERS_CONTENT | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/A/DELETE_OTHERS_CONTENT] [非認可:応答フラグ] 一覧・作成応答の canDelete（moderator か TEAM 予定の DELETE_OTHERS_CONTENT）を算出するだけ。可否は変えない | schedule/service/ScheduleCommentService.java:603；schedule/service/ScheduleCommentService.java:65(定数) |
| PATCH | `/api/v1/schedules/{scheduleId}/comments/{commentId}` | SCOPE_MEMBER | 依存しない | DELETE_OTHERS_CONTENT | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/A/DELETE_OTHERS_CONTENT] [非認可:応答フラグ] 一覧・作成応答の canDelete（moderator か TEAM 予定の DELETE_OTHERS_CONTENT）を算出するだけ。可否は変えない | schedule/service/ScheduleCommentService.java:603；schedule/service/ScheduleCommentService.java:65(定数) |
| GET | `/api/v1/schedules/{scheduleId}/comments/{commentId}/replies` | SCOPE_MEMBER | 依存しない | DELETE_OTHERS_CONTENT | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/A/DELETE_OTHERS_CONTENT] [非認可:応答フラグ] 一覧・作成応答の canDelete（moderator か TEAM 予定の DELETE_OTHERS_CONTENT）を算出するだけ。可否は変えない | schedule/service/ScheduleCommentService.java:603；schedule/service/ScheduleCommentService.java:65(定数) |
| GET | `/api/v1/search` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 横断一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（filterScopeAdminOrPermissionScopeIds） | common/ScopeContentAccessGate.java:337；bulletin/service/BulletinSurveyDraftGate.java:95 |
| GET | `/api/v1/search/suggestions` | SELF | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 横断一覧の絞り込み: 下書きアンケート由来スレッドを ADMIN/MANAGE_SURVEYS の DEPUTY のスコープだけ含める（filterScopeAdminOrPermissionScopeIds） | common/ScopeContentAccessGate.java:337；bulletin/service/BulletinSurveyDraftGate.java:95 |
| POST | `/api/v1/organizations/{orgId}/announcements` | ADMIN | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| POST | `/api/v1/organizations/{orgId}/broadcast/audience-preview` | SCOPE_MEMBER | 依存しない | MANAGE_CONTENT | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/B/MANAGE_CONTENT] [非認可:応答フラグ] 宛先を絞った ORG アンケート告知の push 可否（SYSTEM_ADMIN か ADMIN か MANAGE_CONTENT の DEPUTY）。可否は変えない | social/announcement/audience/BroadcastAudienceResolver.java:568；social/announcement/audience/BroadcastAudienceResolver.java:71(定数) |
| GET | `/api/v1/organizations/{scopeId}/announcements/{feedId}/preview` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/teams/{scopeId}/announcements/{feedId}/preview` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| POST | `/api/v1/teams/{teamId}/announcements` | ADMIN | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| POST | `/api/v1/surveys/{surveyId}/responses` | SCOPE_MEMBER | 混在 | MANAGE_SURVEYS;PROXY_INPUT_EXECUTE | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [認可/A/PROXY_INPUT_EXECUTE] 代理入力（X-Proxy-For-User-Id 付き）のときだけ SurveyProxyResponseAuthorizationInterceptor が checkPermission(PROXY… | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| GET | `/api/v1/surveys/{surveyId}/responses/me` | SELF | A | PROXY_INPUT_EXECUTE | [認可/A/PROXY_INPUT_EXECUTE] 代理入力（X-Proxy-For-User-Id 付き）のときだけ SurveyProxyResponseAuthorizationInterceptor が checkPermission(PROXY_INPUT_EXECUTE)（SYSTEM_ADMIN 免除。ADMIN も権限表が要る） | survey/interceptor/SurveyProxyResponseAuthorizationInterceptor.java:90 |
| GET | `/api/v1/surveys/{surveyId}/results` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| GET | `/api/v1/surveys/{surveyId}/thread` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートに紐づくスレッドは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（BulletinSurveyDraftGate#isSurveyDraftHidden）。作成者本人は見える。親チーム上限も AND | common/ScopeContentAccessGate.java:316；bulletin/service/BulletinSurveyDraftGate.java:157 |
| GET | `/api/v1/{scopeType}/{scopeId}/surveys` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| POST | `/api/v1/{scopeType}/{scopeId}/surveys` | SCOPE_MEMBER | 依存しない | MANAGE_SURVEYS | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/B/MANAGE_SURVEYS] [非認可:応答フラグ] 詳細応答の viewerCanManage/viewerCanViewTeamBreakdown（SurveyService#toDetailResponse :211-213）。可否は変えない | survey/service/SurveyAccessGuard.java:173；survey/service/SurveyAccessGuard.java:45(定数) |
| GET | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}` | SCOPE_MEMBER | B | MANAGE_SURVEYS | [可視性(不在扱い)/B/MANAGE_SURVEYS] 可視性: 他人の下書きアンケートは ADMIN か MANAGE_SURVEYS の DEPUTY 以外には不在扱い（SurveyDraftVisibility#isHidden）。作成者本人は見える ／ [非認可/B/MANAGE_SURVEYS] [非認可:応答フラグ] 詳細応答の viewerCanManage/viewerCanViewTeamBreakdown（SurveyService#toDetailResponse :211-213）。可否は… | common/ScopeContentAccessGate.java:316；survey/service/SurveyDraftVisibility.java:45 |
| GET | `/api/v1/teams/{slug}/me/permissions` | SELF | 依存しない | (全権限/クエリ) | 可否は権限名に依存しない（権限名は応答の内容/フラグにだけ効く）。 [非認可/A/(全権限/クエリ)] [非認可:応答内容] 有効権限の一覧（resolveEffectivePermissions）を返すだけ。FE の出し分け元 | team/controller/TeamController.java:680 |

### 2.4 本番で ADMIN・DEPUTY_ADMIN に権限を付与している migration

本番は未構築で、空の DB には baseline `db/migration-baseline/B276.20261201041636__baseline.sql` が当たり、B276 以下の V は飛ばされる（`application.yml:113-118`）。以後の V（`V288`・`V293`）は baseline の後に当たる。**本番と同じ判定にする正本は baseline の INSERT ＋ V288・V293**。元の V ファイルは由来として併記する。

| 権限名 | permissions（baseline 行） | ADMIN | DEPUTY_ADMIN | MEMBER | 由来の V |
|---|---|---|---|---|---|
| `INVITE_MEMBERS` | id 1・TEAM（:21289） | is_default=1（:30771） | is_default=0（:30782） | — | `V2.015` |
| `REMOVE_MEMBERS` | id 2・TEAM（:21290） | is_default=1（:30777） | is_default=0（:30788） | — | `V2.015` |
| `CHANGE_MEMBER_ROLES` | id 3・TEAM（:21291） | is_default=1（:30768） | is_default=0（:30779） | — | `V2.015` |
| `MANAGE_INVITE_TOKENS` | id 4・TEAM（:21292） | is_default=1（:30774） | is_default=0（:30785） | — | `V2.015` |
| `EDIT_TEAM_SETTINGS` | id 5・TEAM（:21293） | is_default=1（:30770） | is_default=0（:30781） | — | `V2.015` |
| `MANAGE_SCHEDULES` | id 6・TEAM（:21294） | is_default=1（:30776） | is_default=0（:30787） | is_default=0（:30792） | `V2.015`、`V2.016` |
| `MANAGE_FILES` | id 7・TEAM（:21295） | is_default=1（:30773） | is_default=0（:30784） | is_default=0（:30790） | `V2.015`、`V2.016` |
| `MANAGE_POSTS` | id 8・TEAM（:21296） | is_default=1（:30775） | is_default=0（:30786） | is_default=0（:30791） | `V2.015`、`V2.016` |
| `DELETE_OTHERS_CONTENT` | id 9・TEAM（:21297） | is_default=1（:30769） | is_default=0（:30780） | is_default=0（:30793） | `V2.015`、`V2.016` |
| `MANAGE_ANNOUNCEMENTS` | id 10・TEAM（:21298） | is_default=1（:30772） | is_default=0（:30783） | is_default=0（:30794） | `V2.015`、`V2.016` |
| `SEND_SAFETY_CONFIRMATION` | id 11・TEAM（:21299） | is_default=1（:30778） | is_default=0（:30789） | is_default=0（:30795） | `V2.015`、`V2.016` |
| `DASHBOARD_WIDGET_VISIBILITY_MANAGE` | id 12・TEAM（:21300） | is_default=1（:30796） | is_default=0（:30797） | — | `V2.042` |
| `MANAGE_VOTES` | id 13・ORGANIZATION（:21301） | — | — | — | `V8.016` |
| `MANAGE_TOURNAMENT` | id 14・TEAM（:21302） | — | — | — | `V8.052` |
| `MANAGE_FRIEND_TEAMS` | id 15・TEAM（:21303） | is_default=1（:30798） | is_default=0（:30799） | — | `V9.071` |
| `MANAGE_RESIDENCE_STATUS` | id 16・ORGANIZATION（:21304） | — | — | — | `V9.109` |
| `MANAGE_SUCCESSION_UNSEAL` | id 17・ORGANIZATION（:21305） | is_default=1（:30800） | is_default=0（:30801） | — | `V9.116` |
| `POINT_CARD_STAMP_ISSUE` | id 18・ORGANIZATION（:21306） | is_default=1（:30802） | is_default=0（:30803） | — | `V9.156` |
| `POINT_CARD_BALANCE_OPERATE` | id 19・ORGANIZATION（:21307） | is_default=1（:30804） | is_default=0（:30806） | — | `V9.158` |
| `POINT_CARD_BALANCE_REFUND` | id 20・ORGANIZATION（:21308） | is_default=1（:30805） | is_default=0（:30807） | — | `V9.158` |
| `MANAGE_RESERVATIONS` | id 21・TEAM（:21309） | — | — | — | `V9.180` |
| `MANAGE_ADS` | id 22・ORGANIZATION（:21310） | — | — | — | `V10.064` |
| `BUDGET_VIEW` | id 23・ORGANIZATION（:21311） | is_default=1（:30814） | is_default=0（:30818） | — | `V11.034` |
| `BUDGET_MANAGE` | id 24・ORGANIZATION（:21312） | is_default=1（:30813） | is_default=0（:30817） | — | `V11.034` |
| `MANAGE_SHIFTS` | id 25・TEAM（:21313） | is_default=1（:30815） | is_default=0（:30819） | — | `V11.034` |
| `MANAGE_TODO` | id 26・ORGANIZATION（:21314） | is_default=1（:30816） | is_default=0（:30820） | — | `V11.034` |
| `BUDGET_ADMIN` | id 27・ORGANIZATION（:21315） | is_default=1（:30808） | is_default=0（:30809） | — | `V11.034` |
| `VIEW_OWN_HOURLY_RATE` | id 28・ORGANIZATION（:21316） | is_default=1（:30811） | is_default=0（:30812） | is_default=1（:30810） | `V11.034` |
| `PROXY_INPUT_EXECUTE` | id 29・ORGANIZATION（:21317） | is_default=1（:30822） | is_default=0（:30824） | — / SUPPORTER is_default=0（:30825） | `V18.015` |
| `PROXY_CONSENT_APPROVE` | id 30・ORGANIZATION（:21318） | is_default=1（:30821） | is_default=0（:30823） | — | `V18.015` |
| `PROPERTY_HISTORY_MANAGE` | id 31・TEAM（:21319） | is_default=1（:30826） | is_default=0（:30828） | — | `V61.015` |
| `PROPERTY_HISTORY_VIEW` | id 32・TEAM（:21320） | is_default=1（:30827） | is_default=0（:30829） | — | `V61.015` |
| `MANAGE_CONTENT` | id 33・TEAM（:21321） | is_default=1（:30830） | is_default=1（:30831） | — | `V70.017` |
| `TEAM_BUDGET_VIEW` | id 34・TEAM（:21322） | is_default=1（:30833） | is_default=0（:30835） | — | `V116.001` |
| `TEAM_BUDGET_MANAGE` | id 35・TEAM（:21323） | is_default=1（:30832） | is_default=0（:30834） | — | `V116.001` |
| `MANAGE_RECRUITMENTS` | id 36・TEAM（:21324） | is_default=1（:30836） | — | — | `V183.20260813045816` |
| `VIEW_ATTENDANCE` | id 37・TEAM（:21325） | is_default=1（:30839） | — | — | `V184.20260814202646` |
| `MANAGE_COMMITTEE` | id 38・ORGANIZATION（:21326） | is_default=1（:30838） | — | — | `V184.20260814202646` |
| `jobs.manage` | id 39・TEAM（:21327） | is_default=1（:30837） | — | — | `V184.20260814202646` |
| `SEND_PAID_TIMELINE` | id 40・TEAM（:21328） | is_default=1（:30840） | — | — | `V190.20260824183617` |
| `VIEW_TIMELINE_COST` | id 41・TEAM（:21329） | is_default=1（:30841） | — | — | `V190.20260824183617` |
| `MANAGE_TEAM_BILLING` | id 42・TEAM（:21330） | is_default=1（:30843） | — | — | `V196.20260831142049` |
| `MANAGE_ORGANIZATION_BILLING` | id 43・ORGANIZATION（:21331） | is_default=1（:30842） | — | — | `V196.20260831142049` |
| `MANAGE_SURVEYS` | id 44・TEAM（:21332） | is_default=1（:30844） | — | — | `V214.20260916131000` |
| `SEND_NOTIFICATION` | id 45・TEAM（:21333） | is_default=1（:30845） | is_default=1（:30846） | — | `V216.20260918083734` |
| `MANAGE_ORG_AFFILIATION` | id 46・TEAM（:21334） | is_default=1（:30847） | — | — | `V231.20260929230821` |
| `MEMBER_SUBTAB_VISIBILITY_MANAGE` | id 47・ORGANIZATION（:21335） | is_default=1（:30848） | is_default=0（:30849） | — | `V233.20261001011717` |
| `MANAGE_MEMBER` | id 48・TEAM（:21336） | is_default=1（:30850） | — | — | `V240.20261012140609` |
| `TEAM_LOYALTY_OPERATE` | id 49・TEAM（:21337） | is_default=1（:30851） | — | — | `V249.20261016045948` |
| `MANAGE_PARKING` | id 50・TEAM（:21338） | is_default=1（:30852） | — | — | `V268.20261124163451` |
| `MANAGE_RECRUITMENT_PENALTIES` | id 51・TEAM（:21339） | — | — | — | `V275.20261128225925` |
| `MANAGE_CHARTS` | baseline に無い（V288 で追加・TEAM） | is_default=1（V288:18-26） | — | — | `V288` |
| `RECEIPT_MANAGE` | baseline に無い（V293 で追加・TEAM） | is_default=1（V293:20-28） | — | — | `V293` |

`roles` は baseline:30854-30859（1 SYSTEM_ADMIN/priority 1、2 ADMIN/2、3 DEPUTY_ADMIN/3、4 MEMBER/4、5 SUPPORTER/5、6 GUEST/6）。

### 2.5 巡回の seed 案（本番と同じ判定にする）

試験 DB は Hibernate が `ddl-auto: create` でスキーマを作り（`src/test/resources/application-test.yml:4`）、Flyway の seed を流さない（物見隊 §C の実測: `permissions`・`role_permissions` 0 行、`roles` は巡回が作る 2 行）。

| 表 | 入れるもの | 案 | 理由 |
|---|---|---|---|
| `roles` | 6 行（上記の id・name・priority） | `RoleSeedSupport.ensureCanonical`（`support/test/RoleSeedSupport.java:37,48`）。`MembershipTestHelper.insertUserRole` も無ければ正準の priority で作る（`:233`） | `hasRoleOrAbove`（B4 の `post_min_role`）と A 型の `findByName` が引く |
| `permissions` | baseline:21289-21339 の 51 行＋`MANAGE_CHARTS`（V288）＋`RECEIPT_MANAGE`（V293） | **baseline ファイルから `INSERT INTO \`permissions\`` の行を正規表現で抜いて流す**（手で列挙しない。本番の追加に追従する）。id は baseline の値をそのまま使うか、`name` で引き直す | A 型の権限名照合 |
| `role_permissions` | baseline:30768-30852 の 85 行＋V288・V293 の ADMIN 行（`is_default=1`） | 同上（`role_id`・`permission_id` を名前で引き直すなら `INSERT … SELECT r.id, p.id … WHERE r.name=? AND p.name=?`）。手本: `social/FriendContentForwardExistenceOracleContractIT.java:381-414`（`grantPermissionToRole`） | ADMIN の A 型（24 行）、DEPUTY の B 型の `is_default=1`（`MANAGE_CONTENT`・`SEND_NOTIFICATION`） |
| `permission_groups`・`permission_group_permissions`・`user_permission_groups` | **委譲権限つき DEPUTY_ADMIN にだけ**、行ごとの権限名のグループ（`target_role='DEPUTY_ADMIN'`、チームは `team_id`、組織は `organization_id`） | `MembershipTestHelper.grantTeamDeputyPermission`（`support/test/MembershipTestHelper.java:175`）・`grantOrganizationDeputyPermission`（`:203`。`permissions` に登録済みが前提） | A 型の DEPUTY はグループだけを見る |
| `team_role_permissions` | 入れない | — | 本番の既定は上書きなし。MEMBER の挙動を本番の既定に揃える |

seed は**マスタ**（スコープの持ち物ではない）。組ごとの後始末で消さない（隔離隊の `PatrolSandbox` の対象外にする。冪等の `INSERT … WHERE NOT EXISTS`／`INSERT IGNORE` で入れる）。状態比較（AC-5）の対象にもしない。本番の migration と試験の seed がずれないことを守る番人（baseline の権限行数と seed 後の行数の一致など）を置くかは設計判断（未決）。

---

## 3. 子資源の存在秘匿の要否表（AC-8 後半・AC-12 の材料）

### 3.1 正本と判定の規則

存在秘匿の契約の正本は `docs/security/01_authorization_baseline.md`:
- §3.3.2 `ScopeConcealingAccessGate`（:193-216）: 個別 ID 指定は越境を不在と**完全一致**（status・`error.code`・`error.message`）。親の生存確認と子の不在コード（:199）。:174 はチーム配下の子リソースの実在を拒否応答の差で判別させないことの再確認。
- §3.3.1（:182-189）: 判断の軸は「同じ入力軸（実在/不在、公開/非公開）で応答が割れるか」。割れない一律 403 は是正の対象外。
- 公開 EP（:178）: 失敗は 404 に正規化（403 は存在オラクル）。slug の実在は非機密（:147-160）。
- 個別: チャット :234-240、大会連絡 :242-248、ブログ :285-292、お知らせ :294-296、利用者の所属検証 :232。ほかに `03_role_authority_model.md:321-328,520`、各機能の設計書（§3.4 の表の根拠列）。

判定の規則: **要** = 正本が子資源の秘匿を明記、または非公開スコープの資源で別テナント管理者・非所属に正当な閲覧経路が無い（割れれば実在が漏れる）。**不要** = 公開資源・誰でも引ける・列挙値・秘密のトークンそのもの・運営専用（資源を引く前に一律 403）。**未確認** = 正本にも製品コードにも根拠が無い。

### 3.2 件数（資源 ID 変数を持つ 451 行）

| 主体 | 要 | 不要 | 未確認 |
|---|---|---|---|
| 別テナント管理者（CROSS_TENANT_ADMIN） | 382 | 63 | 6 |
| 非所属（OUTSIDER） | 382 | 63 | 6 |

両主体の結論は全行で同じ（巡回のテナント A・B・C は非公開で、どちらの主体にも正当な閲覧経路が無いため）。現状（子 ID の軸で応答が割れるか）: **秘匿済み 288・未是正 70・未確認 93**。うち「要かつ未是正」67 行、「要かつ現状未確認」69 行。

資源 ID 変数の抜き方: パス変数のうちスコープ変数（`teamId`・`organizationId`・`orgId`・`slug`・`scopeType`・`scopeId`・`teamSlug`・`orgSlug`・`orgPublicId`・`teamPublicId`、`/teams/{id}`・`/organizations/{id}` の `id`）を除いたもの。クエリ・本文で資源を指す行（`?teamPageId=` など）はこの 451 行に入っていない。

### 3.3 巡回への入れ方の注意（確定）

1. **第1段の `EXISTENCE_HIDING` はスコープ軸だけ**（`authz_matrix_patrol.md:36`。スコープ ID／slug の実在と不在の比較）。例外台帳の `EXISTENCE_HIDING` はすべてスコープ軸の割れ。子 ID の軸（実在する子 ID と不在の子 ID）を足すなら、**不変条件を別名（例: `CHILD_EXISTENCE_HIDING`）にして例外台帳のキーを分ける**こと（同名にすると第1段の台帳行と意味が混ざる）。
2. 比較は「パスのスコープ＝実在テナント A、子 ID＝A の実在資源」と「同じパス、子 ID＝不在」の応答を、別テナント管理者・非所属で比べる。加えて「パスのスコープ＝主体の自テナント B、子 ID＝A の実在資源」も比べる（型 (b) の検出に要る。§3.5）。
3. 「不要」の行は `CHILD_EXISTENCE_HIDING` の対象から外す（台帳の列で持つか、本書の表を正本にした除外表を置くかは資源隊の設計判断）。「未確認」6 行は裁定が出るまで対象外にし、報告に数だけ出す。

### 3.4 資源種別ごとの判定（139 種別）

「要否」は 別テナント管理者／非所属。「現状」は子 ID の軸。

| # | 資源種別 | 行数 | 要否(CTA/NM) | 根拠 | 現状（行数） |
|---|---|---|---|---|---|
| 1 | 行動メモ（メンバー別・管理者ダッシュボード） | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 1（子=memberId軸は割れない: 管理者判定が先・他チームのmemberIdは空一覧。backend/src/main/java/com/mannschaft/app/actionmemo/service/ActionMemoAdminService.java:136-142）。※例外台帳のEXISTENCE_HIDING(CROSS_TENANT_ADMIN)はスコープ軸(teamId)の割れ |
| 2 | 活動記録 | 3 | 要/要 | docs/features/F06.4_activity_records.md:578(不在・可視外・他人DRAFTはACTIVITY_001で存在秘匿),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) ※矛盾: F06.4:577 は非メンバーに403 COMMON_002 を明記 | 未是正 3（非所属は getActivity の所属検証で403 COMMON_002、不在は404 ACTIVITY_001。backend/src/main/java/com/mannschaft/app/activity/service/ActivityDetailService.java:78-96） |
| 3 | 活動テンプレート | 3 | 要/要 | docs/features/F06.4_activity_records.md:2032(他スコープのテンプレートは不在と同一404 ACTIVITY_002・クエリ指定時),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 3（findTemplateOrThrow 404 の後に checkScopeAdmin 403。backend/src/main/java/com/mannschaft/app/activity/service/ActivityTemplateService.java:159-162） |
| 4 | 公開活動記録 | 1 | 要/要 | docs/security/01_authorization_baseline.md:103-115(F06.4 公開EP 5点の門),docs/security/01_authorization_baseline.md:139-143(存在しない ID と同一ボディ・AC-18) | 秘匿済み 1（PublicActivityQueryService・ActivityPublicContractIT） |
| 5 | 運営（system-admin）資源 | 42 | 不要/不要 | SYSTEM_ADMIN専用（SecurityConfig hasRole /api/v1/system-admin/**・docs/security/authz_entry_contract_map.md:105 区分外: 運営）。非運営は資源の実在によらず一律403で、テナントの子資源ではない | 秘匿済み 42（JWT ロール境界で資源検索前に一律403） |
| 6 | フィードバック（テナント） | 2 | 要/要 | docs/security/03_role_authority_model.md:321(ID のみの respond/status は 404 で存在を隠す) | 秘匿済み 2（backend/src/main/java/com/mannschaft/app/admin/controller/AdminFeedbackController.java:104-115・admin/service/FeedbackService.java:73-76 とも FEEDBACK_NOT_FOUND） |
| 7 | 権限グループ（admin経路） | 3 | 要/要 | docs/security/03_role_authority_model.md:324,docs/security/03_role_authority_model.md:328(他テナント・一般メンバーの実在IDは不在と同一404 ROLE_006) | 秘匿済み 3（PermissionGroupService#concealUnlessScopeAdmin） |
| 8 | 権限グループ割当（id＋対象userId） | 1 | 要/要 | docs/security/03_role_authority_model.md:323(別スコープのグループIDは不在と同一404 ROLE_006),docs/security/01_authorization_baseline.md:232(紐づけ先ユーザーの不在と他スコープを同一応答) | 未確認 1（クエリのスコープ判定が先で一律403は確認。backend/src/main/java/com/mannschaft/app/admin/controller/AdminPermissionGroupController.java:128-138。userId 軸の応答は未確認） |
| 9 | OAuthプロバイダ名 | 3 | 不要/不要 | {provider} は列挙値で資源IDではない（存在秘匿の対象外） | 未確認 3（対象外） |
| 10 | ログインセッション（本人） | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（他人のセッション）。docs/security/README.md:101(@SelfScopedEndpoint/本人束縛) | 秘匿済み 1（userId で絞って AUTH_033。backend/src/main/java/com/mannschaft/app/auth/service/AuthSessionService.java:193-199） |
| 11 | WebAuthn 資格情報（本人） | 2 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（他人の資格情報） | 秘匿済み 2（他人の資格も不在も AUTH_024。backend/src/main/java/com/mannschaft/app/auth/service/AuthWebAuthnService.java:489-492） |
| 12 | 保護者ビュー: 子のお知らせ | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（子の所属資源。保護者リンクの無い者に正当経路なし） | 未確認 1（掲示板 listThreads 経路。子の実在で割れるか未確認） |
| 13 | 保護者ビュー: 子（childUserId） | 6 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（子の在籍・予定・代理操作は機微。リンクの無い者に正当経路なし） | 秘匿済み 6（リンク判定が子の検索より先・不在もリンク無しも LINK_NOT_FOUND。backend/src/main/java/com/mannschaft/app/auth/guardianship/GuardianshipSwitchService.java:150-162） |
| 14 | 保護者同意リンク（本人） | 3 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（他人の親子リンク） | 秘匿済み 3（不在・他人とも AUTH_005。backend/src/main/java/com/mannschaft/app/auth/service/ParentalConsentService.java:430） |
| 15 | 掲示板 添付 | 2 | 要/要 | docs/security/authz_entry_contract_map.md:208(B58),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 2（B58: グローバル経路は資源から逆引きし越境403 COMMON_002／不在404。既存 CMP-261119-1929／CMP-261207-0820） |
| 16 | 掲示板 カテゴリ | 5 | 要/要 | docs/security/authz_entry_contract_map.md:193(B43),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 2／秘匿済み 3（B43: グローバル経路は資源から逆引きし越境403 COMMON_002／不在404。既存 CMP-261119-1929／CMP-261207-0820） |
| 17 | 掲示板 返信 | 5 | 要/要 | docs/security/authz_entry_contract_map.md:198(B48),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 3／秘匿済み 2（B48: グローバル経路は資源から逆引きし越境403 COMMON_002／不在404。既存 CMP-261119-1929／CMP-261207-0820） |
| 18 | 掲示板 添付（返信） | 1 | 要/要 | docs/security/authz_entry_contract_map.md:206(B56),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 1（B56: グローバル経路は資源から逆引きし越境403 COMMON_002／不在404。status は同じ404で code が割れる（CMP-261119-1930）） |
| 19 | 掲示板 スレッド | 22 | 要/要 | docs/security/authz_entry_contract_map.md:182(B32),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 10／秘匿済み 12（B32: グローバル経路は資源から逆引きし越境403 COMMON_002／不在404。既存 CMP-261119-1929／CMP-261207-0820） |
| 20 | 掲示板 添付（スレッド） | 1 | 要/要 | docs/security/authz_entry_contract_map.md:205(B55),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 1（B55: TEAM・ORG は Facade が 404 BULLETIN_002 に畳む。PERSONAL の他人スレッドだけ403で未是正＝CMP-261207-0820） |
| 21 | 掲示板 アーカイブフォルダ | 2 | 要/要 | docs/security/authz_entry_contract_map.md:169(B24),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 2（B24: 子の越境＝不在で404。数値パスの非所属は一律403＝§3.3.1型。slug パスのスコープ軸の割れは別件 CMP-261207-0820） |
| 22 | チャット ブックマーク（本人） | 1 | 要/要 | docs/security/01_authorization_baseline.md:237(メッセージID指定系は CHAT_002 と完全一致),判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未確認 1（自分のブックマーク行を引く @SelfScopedEndpoint。応答の実測なし） |
| 23 | チャット チャンネル | 16 | 要/要 | docs/security/01_authorization_baseline.md:234-240(F04.2: チャンネルID指定系は CHAT_001 と完全一致) | 秘匿済み 16（ChatChannelAccessGuard・ChatExistenceConcealmentContractIT が全EPで実在/不在を比較） |
| 24 | チャット チャンネル（会員招待） | 1 | 要/要 | docs/security/01_authorization_baseline.md:234-240 | 未確認 1（ChatMembershipInviteController が Facade/AccessGuard の秘匿判定を通るか未確認） |
| 25 | チャット 添付ファイル（fileKey） | 1 | 要/要 | docs/security/01_authorization_baseline.md:237-238 | 秘匿済み 1（閲覧不可は CHANNEL_NOT_FOUND。backend/src/main/java/com/mannschaft/app/chat/service/ChatMessageService.java:669） |
| 26 | チャット メッセージ | 8 | 要/要 | docs/security/01_authorization_baseline.md:237(メッセージID指定系は子の不在コード CHAT_002 と完全一致) | 秘匿済み 8（ChatChannelAccessGuard・ChatExistenceConcealmentContractIT） |
| 27 | 回覧 | 4 | 要/要 | docs/features/F05.2_circular.md:1139,docs/features/F05.2_circular.md:1186(読めない相手には不在と同一404) | 秘匿済み 4（requireReadableDocumentScopeOrNotFound＋CirculationReadAccess.canRead） |
| 28 | 回覧 あて先（スキップ） | 1 | 要/要 | docs/features/F05.2_circular.md:1618(管理操作・あて先スキップは未是正と明記),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 1（docs/features/F05.2_circular.md:1618 が存在オラクル残存を明記） |
| 29 | 回覧 押印 | 2 | 要/要 | docs/features/F05.2_circular.md:1618(押印は未是正と明記),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 2（同上 F05.2:1618） |
| 30 | ブログ メディア | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未確認 1（canWrite 経由だが BlogPostWriteOracleIT の対象一覧に無い） |
| 31 | ブログ記事（書込） | 5 | 要/要 | docs/security/01_authorization_baseline.md:285(書込不可かつ閲覧不可は不存在と同一404 CMS_001),docs/features/F06.1_cms_blog.md:1280 | 秘匿済み 5（BlogPostViewAccessGuard#assertWritableOrHide・BlogPostWriteOracleIT） |
| 32 | ブログ記事（編集元） | 1 | 要/要 | docs/security/01_authorization_baseline.md:285,docs/features/F06.1_cms_blog.md:1280 | 未確認 1（canWrite 系だが BL:285 の列挙に edit-source が無い） |
| 33 | ブログ記事（プレビュートークン・公開可否） | 3 | 要/要 | docs/security/01_authorization_baseline.md:285(プレビュートークン・public-visible を列挙) | 秘匿済み 3（assertWritableOrHide） |
| 34 | ブログ記事（みたよ） | 2 | 要/要 | docs/security/01_authorization_baseline.md:289(拒否は404 CMS_001),docs/features/F06.1_cms_blog.md:1306 | 秘匿済み 2（BlogPostIdReadGate・ReactionIdRouteOracle） |
| 35 | ブログ タグ | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未是正 2（findById 404 TAG_NOT_FOUND の後に checkScopeAdmin 403。backend/src/main/java/com/mannschaft/app/cms/service/BlogTagService.java:103-105） |
| 36 | ブログ プレビュートークン | 1 | 不要/不要 | トークン自体が秘密（推測不能な capability）。持参者だけが閲覧できる設計で、ID 列挙の面が無い | 未確認 1（対象外） |
| 37 | 個人ブログ記事（本人） | 4 | 要/要 | docs/security/01_authorization_baseline.md:285,docs/features/F06.1_cms_blog.md:1280 | 秘匿済み 4（同じ書込の門 assertWritableOrHide） |
| 38 | 個人ブログ一覧（userId） | 1 | 不要/不要 | 絞り込み型（可視性で行を絞るだけで拒否しない）。他人の個人ブログの公開記事は認証済み全員の正当経路。docs/security/authz_entry_contract_map.md:119 と同型 | 未確認 1（対象外。例外台帳は CROSS_TENANT_ADMIN_2XX／OUTSIDER_2XX を計上） |
| 39 | 個人ブログ記事（slug） | 1 | 要/要 | docs/features/F06.1_cms_blog.md:1034(閲覧不可は不存在と同一404 CMS_001) | 秘匿済み 1（assertCanViewOrNotFound） |
| 40 | 連絡先招待トークン（本人管理行） | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（他人の発行トークン行） | 秘匿済み 1（findByIdAndUserId→CONTACT_014。backend/src/main/java/com/mannschaft/app/contact/service/ContactInviteTokenService.java:97） |
| 41 | 連絡先招待トークン（token） | 2 | 不要/不要 | トークン自体が秘密（permitAll の招待受け口）。持参者に正当経路がある | 未確認 2（対象外） |
| 42 | 連絡先ブロック（相手userId） | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（ブロック関係は本人だけのもの） | 未確認 1（自分の行を引くが、相手の実在で応答が割れるか未確認） |
| 43 | 連絡先申請 | 3 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（当事者2人だけの申請） | 秘匿済み 3（他人の申請も不在も CONTACT_006。backend/src/main/java/com/mannschaft/app/contact/service/ContactRequestService.java:208-211。accept/reject は代表からの類推） |
| 44 | 連絡先（相手userId） | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未確認 1 |
| 45 | 連絡先ハンドル検索 | 1 | 不要/不要 | ハンドルで相手を探すこと自体が機能（認証済み全員の正当経路） | 未確認 1（対象外） |
| 46 | タイムラインダイジェスト | 3 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未是正 3（findById 404 DIGEST_011 の後に checkAdminOrAbove 403。backend/src/main/java/com/mannschaft/app/digest/service/DigestGenerationService.java:178-180,302-304） |
| 47 | 努力記録（本人） | 3 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）。docs/security/README.md:101 | 秘匿済み 3（EffortOwnerAccessGuard＝findByIdAndOwnerUserId） |
| 48 | 努力記録のチーム共有（本人起点） | 4 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）。docs/features/F06.4.1_personal_effort_records_api.md:122 | 秘匿済み 4（requireOwner＝findByIdAndOwnerUserId が先） |
| 49 | 努力記録テンプレート設定 | 2 | 未確認/未確認 | templateId がチーム資源か全体共通の型かを正本で確認できず | 未確認 2（requireTemplateManager が先＝パスAは一律403。backend/src/main/java/com/mannschaft/app/effortrecord/service/EffortTemplateSettingsService.java:28） |
| 50 | 努力記録のチーム共有（管理削除） | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 1（requireTemplateManager が先。子の不在コード未確認） |
| 51 | 努力記録のチーム共有（閲覧） | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない),docs/features/F06.4.1_personal_effort_records_api.md:122 | 秘匿済み 1（子軸: パス権限判定→findRow(shareId,teamId) 404 EFFORT_001。backend/src/main/java/com/mannschaft/app/effortrecord/service/EffortTeamShareQueryService.java:150。※例外台帳のEXISTENCE_HIDINGはスコープ軸） |
| 52 | ケアリンク招待（token） | 3 | 不要/不要 | docs/features/F03.12_care_recipient_event_watch_notification.md:454-455(トークン不一致は404で秘匿、トークンを持つ非当事者は403 FAMILY_030 が仕様)。トークン自体が秘密 | 未確認 3（対象外） |
| 53 | ケアリンク（本人） | 2 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（続柄・ケア区分は機微。docs/features/F03.12_care_recipient_event_watch_notification.md:447） | 未確認 2 |
| 54 | ケア上書き（careLinkId） | 3 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）（ケアリンクは当事者だけ。F03.12:447） | 未是正 3（findById 404 FAMILY_025 の後に requireParty 403。backend/src/main/java/com/mannschaft/app/family/service/CareLinkService.java:358-361） |
| 55 | 分割アップロード（uploadId） | 3 | 未確認/未確認 | uploadId は R2 発行の不透明な文字列で列挙面が小さい。秘匿の要否を定めた正本なし | 未是正 3（不在404・状態不正・他人拒否が順に出て割れる。backend/src/main/java/com/mannschaft/app/files/service/MultipartUploadService.java:337-340,397） |
| 56 | 受信箱ラベル（本人） | 3 | 要/要 | docs/features/F04.11_notification_inbox/04_security_operations.md:15(不存在/他人は一律 INBOX_LABEL_NOT_FOUND) | 秘匿済み 3（InboxAccessGuard#requireOwnedLabel） |
| 57 | 受信箱ラベル割当 | 1 | 要/要 | docs/features/F04.11_notification_inbox/02_api_design.md:148(全体を INBOX_LABEL_NOT_FOUND で止める) | 秘匿済み 1（requireOwnedLabel が先） |
| 58 | 参加申請 | 6 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 6（パスの管理者判定が先、申請はパスのスコープで引き不一致も REQUEST_NOT_FOUND。backend/src/main/java/com/mannschaft/app/joinrequest/service/JoinRequestService.java:276,437-440） |
| 59 | 都道府県マスタ（code） | 1 | 不要/不要 | 公開マスタ（permitAll） | 未確認 1（対象外） |
| 60 | メンバー紹介 項目定義 | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 2（checkFieldAdminOrNotFound。backend/src/main/java/com/mannschaft/app/member/service/MemberProfileFieldService.java:134） |
| 61 | メンバー紹介 プロフィール | 6 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 6（check*OrNotFound で PAGE_NOT_FOUND 系に畳む。backend/src/main/java/com/mannschaft/app/member/service/TeamPageService.java:349,449-453） |
| 62 | メンバー紹介 ページ | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 4（checkPageAdminOrNotFound／checkPageViewableOrNotFound。TeamPageService.java:449-453） |
| 63 | メンバー紹介 ページ（自己編集設定） | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 1（checkTeamSelfEditSettingAdmin＝isAdmin の拒否コード未確認） |
| 64 | メンバー情報 項目 | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 2（パスの管理者判定→findFieldOrThrow(fieldId,teamId)。backend/src/main/java/com/mannschaft/app/memberinfo/service/MemberInfoFieldService.java:58-59） |
| 65 | メンバー情報 督促（対象userId） | 1 | 要/要 | docs/security/01_authorization_baseline.md:232(紐づけ先ユーザーの不在と他スコープを同一応答) | 秘匿済み 1（パスの管理者判定が先、対象はチーム条件で引く。backend/src/main/java/com/mannschaft/app/memberinfo/service/MemberInfoResponseService.java:171） |
| 66 | 会員証 | 5 | 要/要 | docs/features/F02.1_qr_membership.md:247(他人は存在秘匿で404),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 5（requireOwnerOrScopeAdminOrConceal／requireMemberOrConceal・所有者以外 MEMBERSHIP_001。backend/src/main/java/com/mannschaft/app/membership/service/MemberCardService.java:200-206,664） |
| 67 | 会員証 QR（本人） | 1 | 要/要 | docs/features/F02.1_qr_membership.md:247 | 未確認 1 |
| 68 | カレンダー色（対象メンバー） | 4 | 要/要 | docs/security/01_authorization_baseline.md:232(操作対象ユーザーの不在と他スコープを同一応答) | 未確認 4（パスの管理者判定が先。対象 memberUserId の所属検証の有無未確認。backend/src/main/java/com/mannschaft/app/membership/controller/TeamMemberCalendarColorController.java:32-35） |
| 69 | チェックイン場所 | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 2（パスの管理者判定→findLocationOrThrow(scope,locationId)。backend/src/main/java/com/mannschaft/app/membership/service/CheckinLocationService.java:194-195） |
| 70 | メンション（本人宛） | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 1（宛先本人で filter し MENTION_NOT_FOUND。backend/src/main/java/com/mannschaft/app/mention/service/MentionService.java:72-74） |
| 71 | 確認通知（本人の受信行） | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 1（本人の受信者行だけを引き404） |
| 72 | 確認通知 確認（本人） | 3 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未確認 3（本人の未除外受信行で判定。不在との応答比較なし） |
| 73 | 通知（本人） | 3 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 3（他人宛も不在も404。backend/src/main/java/com/mannschaft/app/notification/service/NotificationService.java:231-233） |
| 74 | 確認通知テンプレート | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 4（ConfirmableScopeAuthorizer: 越境は notFoundCode。backend/src/main/java/com/mannschaft/app/notification/confirmable/service/ConfirmableScopeAuthorizer.java:45-64） |
| 75 | 確認通知 下書き | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 4（パスの権限判定が先＝パスAは一律403。下書きの越境時コード未確認） |
| 76 | 確認通知 | 8 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 8（requireInScope＋ConfirmableScopeAuthorizer の越境 notFoundCode） |
| 77 | 確認通知 宛先グループ | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 4（パスの権限判定が先＝パスAは一律403。グループの越境時コード未確認） |
| 78 | 拡張プロフィール（カスタム項目・役員） | 8 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 8（パスの管理者判定→スコープ条件つき finder。backend/src/main/java/com/mannschaft/app/team/service/TeamExtendedProfileService.java:314-318,494-498） |
| 79 | 招待トークン（管理・tokenId） | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未是正 2（パスの slug を使わず lockFreshById 404 ROLE_002 の後にトークンのスコープで403。backend/src/main/java/com/mannschaft/app/role/service/InviteService.java:155-161） |
| 80 | メンバー（除名・ロール変更の対象userId） | 4 | 要/要 | docs/security/01_authorization_baseline.md:232(操作対象ユーザーの不在と他スコープを同一応答) | 秘匿済み 4（パスの管理者判定→スコープ条件で findUserRole、不在も他スコープも ROLE_001。backend/src/main/java/com/mannschaft/app/role/service/RoleService.java:246,375） |
| 81 | メンバー（権限グループ割当の対象userId） | 2 | 要/要 | docs/security/01_authorization_baseline.md:232 | 未確認 2 |
| 82 | 権限グループ（スコープ経路） | 2 | 要/要 | docs/security/03_role_authority_model.md:328 | 秘匿済み 2（PermissionGroupService#concealUnlessScopeAdmin） |
| 83 | 組織のチーム加盟（制限・申請・チームグループ） | 5 | 要/要 | docs/features/F01.2.1_org_team_groups.md:988(他組織・他チームの membershipId/groupId は不在と同じステータス・コード) | 未確認 5（パスの組織 ADMIN 判定が先＝パスAは一律403。backend/src/main/java/com/mannschaft/app/organization/teamgroup/controller/OrgTeamGroupController.java:104-107） |
| 84 | プロフィール画像の種別（role） | 6 | 不要/不要 | {role} は列挙値（アイコン・カバー等）で資源IDではない | 未確認 6（対象外） |
| 85 | 代理入力同意 | 2 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 2（不在も他人も 403 COMMON_002 で同一。backend/src/main/java/com/mannschaft/app/proxy/service/ProxyInputConsentService.java:147-148,194-200） |
| 86 | 公開ブログ記事のコメント | 2 | 要/要 | docs/security/01_authorization_baseline.md:290(公開記事でなければ閲覧者によらず404 PUBLIC_008) | 秘匿済み 2（isPublicCommentTarget・PublicCommentIdRouteOracle） |
| 87 | 公開ブログ記事のコメント（削除） | 1 | 要/要 | docs/security/01_authorization_baseline.md:290 | 未確認 1（commentId 軸の応答未確認） |
| 88 | 公開ページの記事 | 2 | 要/要 | docs/security/01_authorization_baseline.md:178(公開EPの失敗は404に正規化し403を使わない),docs/features/F06.1_cms_blog.md:1392 | 未確認 2（slug 経路のスコープ軸の割れは BL:147-160 で非機密と判断済み。postId 軸は未実測） |
| 89 | 公開ユーザー | 2 | 要/要 | docs/security/01_authorization_baseline.md:178(公開EPの失敗は404に正規化) | 未確認 2 |
| 90 | タグ（個人） | 2 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 2（findByIdAndScopeTypeAndScopeId で自分のタグに絞る） |
| 91 | タグ（組織・チーム） | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 4（@PreAuthorize isScopeAdmin がパスで先に403、タグはスコープ条件つきで引く） |
| 92 | クイックメモ（本人） | 7 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし）。docs/security/03_role_authority_model.md:520(他人のメモは403/404) | 秘匿済み 7（@PreAuthorize canAccess=findByIdAndUserId。不在も他人も403で同一。backend/src/main/java/com/mannschaft/app/quickmemo/security/QuickMemoAccessGuard.java:26-31） |
| 93 | 招待（宛先指定・tokenId） | 2 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未確認 2 |
| 94 | 招待トークン（token） | 2 | 不要/不要 | トークン自体が秘密（持参者が参加する受け口） | 未確認 2（対象外） |
| 95 | 招待再発行依頼 | 4 | 要/要 | docs/features/F01.2_org_team_member_role/04_security_operations.md:85(他スコープの依頼IDは不在と同じ404 ROLE_016) | 秘匿済み 4（requireInviter がパスで先→findForScope。backend/src/main/java/com/mannschaft/app/role/service/InviteReissueRequestService.java:196-197） |
| 96 | オーナー移譲オファー（取消） | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 2（loadScopedOffer 404 の後に発行者/ADMIN 判定403。パスAに実在すれば403・不在は404。backend/src/main/java/com/mannschaft/app/role/service/OwnershipTransferOfferService.java:351-358。offerId は UUID） |
| 97 | オーナー移譲オファー（承諾・辞退） | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 4 |
| 98 | 安否確認 | 3 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 3（CMP-261226-0028 で是正。SafetyCheckReadGate#requireManageable → ScopeConcealingAccessGate#requireAdminOrConceal。backend/src/main/java/com/mannschaft/app/safetycheck/service/SafetyCheckReadGate.java） |
| 99 | 予定キープ（個人） | 6 | 要/要 | docs/features/F03.17_schedule_keep.md:555(他スコープのIDの存在を漏らさない) | 秘匿済み 6（ScheduleKeepAccessGuard: 個人は findByIdAndUserId） |
| 100 | 個人予定（本人） | 3 | 要/要 | docs/features/F03.16_schedule_comment_thread.md:251(個人予定の存在自体を伏せる),判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） ※矛盾: ScheduleErrorCode の注記は「存在は隠さず本人以外を拒否→403」 | 未是正 3（不在404・他人403 SCHEDULE_022。backend/src/main/java/com/mannschaft/app/schedule/service/ScheduleAccessGuard.java:41-44・schedule/ScheduleErrorCode.java:89-90） |
| 101 | 予定キープ（組織・チーム） | 12 | 要/要 | docs/features/F03.17_schedule_keep.md:105,docs/features/F03.17_schedule_keep.md:682(非メンバーは404で存在秘匿) | 秘匿済み 12（requireViewable＝スコープ込み finder＋可視性→404、同スコープの編集不可だけ403。backend/src/main/java/com/mannschaft/app/schedule/authz/ScheduleKeepAccessGuard.java:203） |
| 102 | 予定の活動連携 | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 4（子軸: パスと予定の実スコープ突合＋可視性→SCHEDULE_NOT_FOUND。backend/src/main/java/com/mannschaft/app/schedule/service/ScheduleActivitySourceService.java:32。※例外台帳の activities のEXISTENCE_HIDINGはスコープ軸） |
| 103 | 予定の出欠内訳（組織） | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 2（パスの管理者判定が先。※例外台帳にスコープ軸のEXISTENCE_HIDING） |
| 104 | 予定コメント | 7 | 要/要 | docs/features/F03.16_schedule_comment_thread.md:558,docs/features/F03.16_schedule_comment_thread.md:1169(§7.3 存在秘匿の方針),docs/features/F03.16_schedule_comment_thread.md:481 | 秘匿済み 7（閲覧不可は404 SCHEDULE_COMMENT_002。backend/src/main/java/com/mannschaft/app/schedule/service/ScheduleCommentAccessGuard.java:89・schedule/ScheduleCommentErrorCode.java:37） |
| 105 | 予定コメント設定 | 1 | 要/要 | docs/features/F03.16_schedule_comment_thread.md:1169 | 未確認 1（isModerator の拒否コードと可視判定の順序未確認） |
| 106 | 予定（ID指定の管理・集計） | 6 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない); docs/security/01_authorization_baseline.md:186(shifts/schedules/{id} を同型で404へ畳んだ先例) | 未是正 6（findScheduleOrThrow 404 の後に checkAdminOrAbove／checkScopeContentAccess 403。backend/src/main/java/com/mannschaft/app/schedule/service/ScheduleService.java:708-710,773-784,796-800・schedule/controller/ScheduleDelegationController.java:185） |
| 107 | 予定の出欠回答 | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 1（validateMinResponseRole と予定検索の順序未確認） |
| 108 | 予定の相互招待（確認） | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 1（findCrossRefOrThrow の後に対象スコープ判定403。backend/src/main/java/com/mannschaft/app/schedule/service/ScheduleCrossRefService.java:276） |
| 109 | スコープフォルダ（本人） | 4 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 4（findByIdAndUserIdAndDeletedAtIsNull。backend/src/main/java/com/mannschaft/app/scopefolder/service/MyScopeFolderService.java:489） |
| 110 | 印鑑（userId） | 2 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 2（パスの userId と本人を突合し、他人は実在によらず一律403。backend/src/main/java/com/mannschaft/app/seal/controller/SealController.java:63） |
| 111 | お知らせ（解除・ピン留め） | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない),docs/features/F02.6_announcement_widget.md:650(他テナント・ID直指定を含め ANNOUNCE_001/404) ※docs/security/01_authorization_baseline.md:294 は書き込み系への門を範囲外（後続）と明記 | 未是正 4（findById 404 ANNOUNCE_001 の後に著者/管理判定403 ANNOUNCE_002。backend/src/main/java/com/mannschaft/app/social/announcement/AnnouncementFeedService.java:454-468,491） |
| 112 | お知らせ（既読） | 2 | 要/要 | docs/features/F02.6_announcement_widget.md:465(帰属しない／存在しない／可視でないは同一 ANNOUNCE_001) | 秘匿済み 2（AnnouncementReadCommandService。正本の記載による。実測なし） |
| 113 | お知らせ（本文プレビュー） | 2 | 要/要 | docs/features/F02.6_announcement_widget.md:584,docs/features/F02.6_announcement_widget.md:650 | 秘匿済み 2（AnnouncementPreviewService。正本の記載による） |
| 114 | ソーシャルプロフィール（handle） | 1 | 不要/不要 | 有効なプロフィールは認証済み全員が handle で引ける（正当経路あり） | 未確認 1（対象外。ただし不在 PROFILE_NOT_FOUND と無効 PROFILE_INACTIVE は割れる: backend/src/main/java/com/mannschaft/app/social/service/SocialProfileService.java:126-129） |
| 115 | フレンド転送（取消） | 1 | 要/要 | docs/features/F01.5_team_friend_relationships.md:466 | 未確認 1 |
| 116 | フレンド転送（転送元投稿） | 1 | 要/要 | docs/features/F01.5_team_friend_relationships.md:466(転送元の不在・非公開・関係なし等は不在と同一404 SOCIAL_122) | 秘匿済み 1（CMP-261103-0823） |
| 117 | フレンドフォルダ | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 4（権限判定→findByIdAndOwnerTeamIdAndDeletedAtIsNull。backend/src/main/java/com/mannschaft/app/social/service/TeamFriendFolderService.java:160-163） |
| 118 | フレンドのフォロー解除（相手チーム） | 1 | 未確認/未確認 | 相手チームIDの実在が機密かを定めた正本なし（slug の実在は非機密: docs/security/01_authorization_baseline.md:147。数値IDは不明） | 未確認 1 |
| 119 | フレンド関係の公開設定 | 1 | 要/要 | docs/features/F01.5_team_friend_relationships.md:1767 | 秘匿済み 1（TeamFriendViewAccessGuard） |
| 120 | アンケート（督促・ID指定） | 1 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない),docs/features/F05.4_survey_vote.md:334 | 未是正 1（findById 404 SURVEY_001 の後に 403 SURVEY_014。backend/src/main/java/com/mannschaft/app/survey/service/SurveyRemindService.java:80-94） |
| 121 | アンケート（回答・結果・スレッド・ID指定） | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない),docs/features/F05.4_survey_vote.md:334 | 未確認 4（findSurveyEntityOrThrow が先。回答は状態エラー・対象外403 が所属判定より先に出る疑い: survey/service/SurveyResponseService.java:75-95） |
| 122 | アンケート 自分の回答 | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 未確認 1 |
| 123 | アンケート（スコープ経路） | 7 | 要/要 | docs/features/F05.4_survey_vote.md:334(パスと実体の不一致は SURVEY_001 で404・存在秘匿) | 未確認 7 |
| 124 | チームの組織加盟（制限・申請・招待） | 4 | 要/要 | docs/features/F01.2.1_org_team_groups.md:988,docs/security/01_authorization_baseline.md:173(TeamAffiliationFacade の不在と同一ステータス・コード) | 未確認 4（パスの requireOperator が先＝パスAは一律403。backend/src/main/java/com/mannschaft/app/team/service/TeamAffiliationAccessGuard.java:43） |
| 125 | タイムライン ブックマーク（本人） | 1 | 要/要 | docs/security/authz_entry_contract_map.md:232(T17),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 1（自分の行だけを引き 404 TIMELINE_009） |
| 126 | タイムライン ブックマーク | 1 | 要/要 | docs/security/authz_entry_contract_map.md:231(T16),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 1（不在も不可視も404 TIMELINE_001） |
| 127 | タイムライン投稿（削除） | 1 | 要/要 | docs/security/authz_entry_contract_map.md:224(T9),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 1（見えない投稿に403 TIMELINE_002・不在404。CMP-261216-0924） |
| 128 | タイムライン投稿 | 1 | 要/要 | docs/security/authz_entry_contract_map.md:222(T7),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 1（404 TIMELINE_001） |
| 129 | タイムライン投稿（更新） | 1 | 要/要 | docs/security/authz_entry_contract_map.md:223(T8),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 1（見えない投稿に403 TIMELINE_002。CMP-261216-0924） |
| 130 | タイムライン投稿（ピン留め） | 1 | 要/要 | docs/security/authz_entry_contract_map.md:226(T11),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 1（見えない投稿に403 TIMELINE_002。CMP-261216-0924） |
| 131 | タイムライン投稿（返信一覧） | 1 | 要/要 | docs/security/authz_entry_contract_map.md:225(T10),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 1（404 TIMELINE_001） |
| 132 | タイムライン リアクション | 2 | 要/要 | docs/security/authz_entry_contract_map.md:228(T13),docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 秘匿済み 2（404 TIMELINE_001） |
| 133 | TODO ステータスラベル（組織・チーム） | 4 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 4（findById 404→パス不一致404→validateScopeAccess 403。パスAの実在ラベルは403・不在は404。backend/src/main/java/com/mannschaft/app/todo/service/TodoStatusLabelService.java:156-168,367） |
| 134 | プロジェクト（組織・チーム） | 6 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未是正 6（findById 404→パス不一致404→非所属403。サポーターから見た「メンバーのみ」は 404〔CMP-261230-1946〕。backend/src/main/java/com/mannschaft/app/todo/security/ProjectAccessGuard.java の `authorize`。※例外台帳の GET org projects/{id} にも EXISTENCE_HIDING） |
| 135 | TODO（個人） | 7 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 7（個人の入口は、許されなければ理由によらず TODO_NOT_FOUND。backend/src/main/java/com/mannschaft/app/todo/security/TodoAccessGuard.java#authorize） |
| 136 | プロジェクト（個人） | 3 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 3（PERSONAL かつ本人以外は404） |
| 137 | TODO ステータスラベル（個人） | 2 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 2（本人以外は404。TodoStatusLabelService.java:156-161） |
| 138 | コンテンツ翻訳（組織） | 2 | 要/要 | docs/security/01_authorization_baseline.md:193(§3.3.2 ID指定は越境を不在と完全一致),docs/security/01_authorization_baseline.md:174(チーム配下の子リソースの実在を拒否応答の差で判別させない) | 未確認 2（パスの権限判定が先＝パスAは一律403。翻訳の越境時コード未確認。backend/src/main/java/com/mannschaft/app/translation/controller/ContentTranslationController.java:327-339） |
| 139 | 公開範囲テンプレート（本人） | 1 | 要/要 | 判定規則②（非公開スコープの資源で別テナント・非所属に正当経路なし） | 秘匿済み 1（findByIdAndOwnerUserId→TEMPLATE_NOT_FOUND。backend/src/main/java/com/mannschaft/app/visibility/service/VisibilityTemplateService.java:225-226） |

### 3.5 未是正の型（「要」で割れることを確認したもの）

- **(a)** 資源 ID で引いて不在なら 404、その後に資源のスコープで管理者判定して 403: 予定の ID 指定系（delegations・remind・stats・attendances/bulk・cross-invite。`schedule/service/ScheduleService.java:708-710,773-784,796`、`ScheduleCrossRefService.java:276`）、安否確認（CMP-261226-0028 で是正済み）、タイムラインダイジェスト（`DigestGenerationService.java:178-180,302-304`）、ブログタグ（`BlogTagService.java:103-105`）、活動記録・活動テンプレート（`ActivityDetailService.java:78-96`、`ActivityTemplateService.java:159-162`）、招待トークン失効（`InviteService.java:155-161`。パスの slug を使っていない）、アンケート督促（`SurveyRemindService.java:80-94`）、お知らせ解除・ピン留め（`AnnouncementFeedService.java:454-468,491`）、ケア上書き（`CareLinkService.java:358-361`）。
- **(b)** パスのスコープより先に資源を引く（パスと資源の不一致は 404、パス A に実在すれば 403）: TODO ステータスラベル（組織・チーム。`TodoStatusLabelService.java:156-168`）、プロジェクト（組織・チーム。`todo/security/ProjectAccessGuard.java` の `authorize`）、オーナー移譲オファーの取消（`OwnershipTransferOfferService.java:351-358`）。
- **(c)** 対応表で起票済み: 掲示板のグローバル経路 `/api/v1/bulletin/**`（CMP-261119-1929・-1930、CMP-261207-0820）、タイムライン投稿の更新・削除・ピン留め（CMP-261216-0924）。
- 正本が自ら未是正と書くもの: 回覧の押印・あて先スキップ（`docs/features/F05.2_circular.md:1618`）。

### 3.6 正本どうしの食い違い（裁定が要る。本書では決めない）

1. **活動記録**: `docs/features/F06.4_activity_records.md:577` は詳細 GET の非メンバーに 403 `COMMON_002` を明記。`01_authorization_baseline.md:174,193`（§3.3.2）は越境を不在と完全一致させよと定める。実装は F06.4 どおりで割れる（`ActivityDetailService.java:78-96`）。
2. **個人予定**: `schedule/ScheduleErrorCode.java:89-90` の注記は「存在は隠さず本人以外を拒否→403」、`docs/features/F03.16_schedule_comment_thread.md:251` は個人予定の存在を伏せる。`/me/schedules/{id}` は他人 403 `SCHEDULE_022`／不在 404。
3. **タイムライン**: `authz_entry_contract_map.md:79` の STATUS_MAP 注記「存在は隠さず権限拒否」と §3.3.2 が食い違う（T8・T9・T11 は CMP-261216-0924 で修正対象に仕分け済み）。
4. **お知らせの書き込み系**: `01_authorization_baseline.md:294` は解除・ピン留めへの門を範囲外（後続）とし、`docs/features/F02.6_announcement_widget.md:650` は他テナント・ID 直指定も `ANNOUNCE_001` に畳むと書く。
5. 別件（存在秘匿ではない）: `ScheduleService.java:774` の `checkScopeAdminAccess` に `isSystemAdmin` の短絡が残る（`03_role_authority_model.md` §3.6 の撤去方針と食い違う疑い。未確認）。

### 3.7 全 451 行

列: 資源種別・要否（両主体で同じなので 1 列）・現状。根拠は §3.4 の種別の行を引く。

| メソッド | パス | 区分 | 資源変数 | 資源種別 | 要否 | 現状 |
|---|---|---|---|---|---|---|
| GET | `/api/v1/teams/{teamId}/members/{memberId}/action-memos` | ADMIN | memberId | 行動メモ（メンバー別・管理者ダッシュボード） | 要 | 秘匿済み |
| GET | `/api/v1/activities/{id}` | SCOPE_MEMBER | id | 活動記録 | 要 | 未是正 |
| PUT | `/api/v1/activities/{id}` | ADMIN | id | 活動記録 | 要 | 未是正 |
| POST | `/api/v1/activities/{id}/publish` | ADMIN | id | 活動記録 | 要 | 未是正 |
| DELETE | `/api/v1/activity-templates/{id}` | ADMIN | id | 活動テンプレート | 要 | 未是正 |
| PUT | `/api/v1/activity-templates/{id}` | ADMIN | id | 活動テンプレート | 要 | 未是正 |
| POST | `/api/v1/activity-templates/{id}/duplicate` | ADMIN | id | 活動テンプレート | 要 | 未是正 |
| GET | `/api/v1/public/activities/{id}` | PUBLIC | id | 公開活動記録 | 要 | 秘匿済み |
| DELETE | `/api/v1/system-admin/activity-template-presets/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PUT | `/api/v1/system-admin/activity-template-presets/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/admin/feedbacks/{id}/respond` | ADMIN | id | フィードバック（テナント） | 要 | 秘匿済み |
| PATCH | `/api/v1/admin/feedbacks/{id}/status` | ADMIN | id | フィードバック（テナント） | 要 | 秘匿済み |
| DELETE | `/api/v1/admin/permission-groups/{id}` | ADMIN | id | 権限グループ（admin経路） | 要 | 秘匿済み |
| PUT | `/api/v1/admin/permission-groups/{id}` | ADMIN | id | 権限グループ（admin経路） | 要 | 秘匿済み |
| PATCH | `/api/v1/admin/permission-groups/{id}/assign/{userId}` | ADMIN | id,userId | 権限グループ割当（id＋対象userId） | 要 | 未確認 |
| POST | `/api/v1/admin/permission-groups/{id}/duplicate` | ADMIN | id | 権限グループ（admin経路） | 要 | 秘匿済み |
| DELETE | `/api/v1/system-admin/announcements/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PUT | `/api/v1/system-admin/announcements/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/announcements/{id}/publish` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/system-admin/batch/{name}/history` | ADMIN | name | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/system-admin/batch/{name}/status` | ADMIN | name | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/batch/{name}/trigger` | ADMIN | name | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/system-admin/email-outbox/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/email-outbox/{id}/cancel` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/email-outbox/{id}/retry` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PUT | `/api/v1/system-admin/feature-flags/{flagKey}` | ADMIN | flagKey | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/feedbacks/{id}/respond` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/feedbacks/{id}/status` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/system-admin/gdpr/purge-status/{userId}` | ADMIN | userId | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/gdpr/purge-status/{userId}/retry/{domainName}` | ADMIN | userId,domainName | 運営（system-admin）資源 | 不要 | 秘匿済み |
| DELETE | `/api/v1/system-admin/maintenance-schedules/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/system-admin/maintenance-schedules/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PUT | `/api/v1/system-admin/maintenance-schedules/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/maintenance-schedules/{id}/activate` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/maintenance-schedules/{id}/complete` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/auth/oauth/{provider}` | PUBLIC | provider | OAuthプロバイダ名 | 不要 | 未確認 |
| DELETE | `/api/v1/auth/sessions/{id}` | SELF | id | ログインセッション（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/auth/webauthn/credentials/{id}` | SELF | id | WebAuthn 資格情報（本人） | 要 | 秘匿済み |
| PATCH | `/api/v1/auth/webauthn/credentials/{id}` | SELF | id | WebAuthn 資格情報（本人） | 要 | 秘匿済み |
| GET | `/api/v1/me/guardianship/children/{childUserId}/announcements` | SCOPE_MEMBER | childUserId | 保護者ビュー: 子のお知らせ | 要 | 未確認 |
| GET | `/api/v1/me/guardianship/children/{childUserId}/attendance/stats` | UNDETERMINED | childUserId | 保護者ビュー: 子（childUserId） | 要 | 秘匿済み |
| POST | `/api/v1/me/guardianship/children/{childUserId}/handover/initiate` | UNDETERMINED | childUserId | 保護者ビュー: 子（childUserId） | 要 | 秘匿済み |
| GET | `/api/v1/me/guardianship/children/{childUserId}/independence-status` | UNDETERMINED | childUserId | 保護者ビュー: 子（childUserId） | 要 | 秘匿済み |
| GET | `/api/v1/me/guardianship/children/{childUserId}/memberships` | UNDETERMINED | childUserId | 保護者ビュー: 子（childUserId） | 要 | 秘匿済み |
| GET | `/api/v1/me/guardianship/children/{childUserId}/proxy-actions` | UNDETERMINED | childUserId | 保護者ビュー: 子（childUserId） | 要 | 秘匿済み |
| GET | `/api/v1/me/guardianship/children/{childUserId}/schedules` | UNDETERMINED | childUserId | 保護者ビュー: 子（childUserId） | 要 | 秘匿済み |
| DELETE | `/api/v1/parental-consent/children/{linkId}` | SELF | linkId | 保護者同意リンク（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/parental-consent/invitations/{linkId}` | SELF | linkId | 保護者同意リンク（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/parental-consent/parents/{linkId}` | SELF | linkId | 保護者同意リンク（本人） | 要 | 秘匿済み |
| GET | `/api/v1/users/me/oauth/link/{provider}/auth-url` | SELF | provider | OAuthプロバイダ名 | 不要 | 未確認 |
| DELETE | `/api/v1/users/me/oauth/{provider}` | SELF | provider | OAuthプロバイダ名 | 不要 | 未確認 |
| DELETE | `/api/v1/bulletin/attachments/{id}` | ADMIN | id | 掲示板 添付 | 要 | 未是正 |
| GET | `/api/v1/bulletin/attachments/{id}/download-url` | SCOPE_MEMBER | id | 掲示板 添付 | 要 | 未是正 |
| DELETE | `/api/v1/bulletin/categories/{categoryId}` | DELEGATED | categoryId | 掲示板 カテゴリ | 要 | 未是正 |
| PUT | `/api/v1/bulletin/categories/{categoryId}` | DELEGATED | categoryId | 掲示板 カテゴリ | 要 | 未是正 |
| DELETE | `/api/v1/bulletin/replies/{replyId}` | DELEGATED | replyId | 掲示板 返信 | 要 | 未是正 |
| PUT | `/api/v1/bulletin/replies/{replyId}` | SCOPE_MEMBER | replyId | 掲示板 返信 | 要 | 未是正 |
| GET | `/api/v1/bulletin/replies/{replyId}/attachments` | SCOPE_MEMBER | replyId | 掲示板 添付（返信） | 要 | 未是正 |
| POST | `/api/v1/bulletin/replies/{replyId}/replies` | SCOPE_MEMBER | replyId | 掲示板 返信 | 要 | 未是正 |
| DELETE | `/api/v1/bulletin/threads/{threadId}` | DELEGATED | threadId | 掲示板 スレッド | 要 | 未是正 |
| GET | `/api/v1/bulletin/threads/{threadId}` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| PUT | `/api/v1/bulletin/threads/{threadId}` | ADMIN | threadId | 掲示板 スレッド | 要 | 未是正 |
| POST | `/api/v1/bulletin/threads/{threadId}/archive` | DELEGATED | threadId | 掲示板 スレッド | 要 | 未是正 |
| GET | `/api/v1/bulletin/threads/{threadId}/attachments` | SCOPE_MEMBER | threadId | 掲示板 添付（スレッド） | 要 | 秘匿済み |
| PATCH | `/api/v1/bulletin/threads/{threadId}/lock` | DELEGATED | threadId | 掲示板 スレッド | 要 | 未是正 |
| PATCH | `/api/v1/bulletin/threads/{threadId}/pin` | DELEGATED | threadId | 掲示板 スレッド | 要 | 未是正 |
| PATCH | `/api/v1/bulletin/threads/{threadId}/priority` | DELEGATED | threadId | 掲示板 スレッド | 要 | 未是正 |
| POST | `/api/v1/bulletin/threads/{threadId}/read` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 未是正 |
| GET | `/api/v1/bulletin/threads/{threadId}/readers` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 未是正 |
| GET | `/api/v1/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 未是正 |
| POST | `/api/v1/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 未是正 |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders/{folderId}` | DELEGATED | folderId | 掲示板 アーカイブフォルダ | 要 | 秘匿済み |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/folders/{folderId}` | DELEGATED | folderId | 掲示板 アーカイブフォルダ | 要 | 秘匿済み |
| PATCH | `/api/v1/{scopeType}/{scopeId}/bulletin/archive/threads/{threadId}/folder` | DELEGATED | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/categories/{categoryId}` | DELEGATED | categoryId | 掲示板 カテゴリ | 要 | 秘匿済み |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/categories/{categoryId}` | SCOPE_MEMBER | categoryId | 掲示板 カテゴリ | 要 | 秘匿済み |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/categories/{categoryId}` | DELEGATED | categoryId | 掲示板 カテゴリ | 要 | 秘匿済み |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}` | DELEGATED | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}` | ADMIN | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/archive` | DELEGATED | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/lock` | DELEGATED | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/pin` | DELEGATED | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/read-status` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/read-status` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| GET | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| POST | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies` | SCOPE_MEMBER | threadId | 掲示板 スレッド | 要 | 秘匿済み |
| DELETE | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies/{replyId}` | DELEGATED | threadId,replyId | 掲示板 返信 | 要 | 秘匿済み |
| PUT | `/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies/{replyId}` | SCOPE_MEMBER | threadId,replyId | 掲示板 返信 | 要 | 秘匿済み |
| DELETE | `/api/v1/chat/bookmarks/{messageId}` | SELF | messageId | チャット ブックマーク（本人） | 要 | 未確認 |
| DELETE | `/api/v1/chat/channels/{channelId}` | ADMIN | channelId | チャット チャンネル | 要 | 秘匿済み |
| GET | `/api/v1/chat/channels/{channelId}` | SCOPE_MEMBER | channelId | チャット チャンネル | 要 | 秘匿済み |
| PATCH | `/api/v1/chat/channels/{channelId}` | ADMIN | channelId | チャット チャンネル | 要 | 秘匿済み |
| POST | `/api/v1/chat/channels/{channelId}/archive` | ADMIN | channelId | チャット チャンネル | 要 | 秘匿済み |
| POST | `/api/v1/chat/channels/{channelId}/invite-to-zimmer` | SCOPE_MEMBER | channelId | チャット チャンネル | 要 | 秘匿済み |
| POST | `/api/v1/chat/channels/{channelId}/join` | SCOPE_MEMBER | channelId | チャット チャンネル | 要 | 秘匿済み |
| POST | `/api/v1/chat/channels/{channelId}/members` | ADMIN | channelId | チャット チャンネル | 要 | 秘匿済み |
| PATCH | `/api/v1/chat/channels/{channelId}/members/me` | SELF | channelId | チャット チャンネル | 要 | 秘匿済み |
| DELETE | `/api/v1/chat/channels/{channelId}/members/{userId}` | ADMIN | channelId,userId | チャット チャンネル | 要 | 秘匿済み |
| PATCH | `/api/v1/chat/channels/{channelId}/members/{userId}/role` | ADMIN | channelId,userId | チャット チャンネル | 要 | 秘匿済み |
| POST | `/api/v1/chat/channels/{channelId}/membership-invite` | DELEGATED | channelId | チャット チャンネル（会員招待） | 要 | 未確認 |
| GET | `/api/v1/chat/channels/{channelId}/messages` | SCOPE_MEMBER | channelId | チャット チャンネル | 要 | 秘匿済み |
| POST | `/api/v1/chat/channels/{channelId}/messages` | SCOPE_MEMBER | channelId | チャット チャンネル | 要 | 秘匿済み |
| GET | `/api/v1/chat/channels/{channelId}/messages/search` | SCOPE_MEMBER | channelId | チャット チャンネル | 要 | 秘匿済み |
| POST | `/api/v1/chat/channels/{channelId}/read` | SELF | channelId | チャット チャンネル | 要 | 秘匿済み |
| PATCH | `/api/v1/chat/channels/{channelId}/settings` | SELF | channelId | チャット チャンネル | 要 | 秘匿済み |
| GET | `/api/v1/chat/channels/{channelId}/threads` | SCOPE_MEMBER | channelId | チャット チャンネル | 要 | 秘匿済み |
| GET | `/api/v1/chat/files/{fileKey}/download-url` | SCOPE_MEMBER | fileKey | チャット 添付ファイル（fileKey） | 要 | 秘匿済み |
| POST | `/api/v1/chat/messages/{id}/migrate-to-board` | SCOPE_MEMBER | id | チャット メッセージ | 要 | 秘匿済み |
| DELETE | `/api/v1/chat/messages/{messageId}` | ADMIN | messageId | チャット メッセージ | 要 | 秘匿済み |
| PATCH | `/api/v1/chat/messages/{messageId}` | SCOPE_MEMBER | messageId | チャット メッセージ | 要 | 秘匿済み |
| POST | `/api/v1/chat/messages/{messageId}/forward` | SCOPE_MEMBER | messageId | チャット メッセージ | 要 | 秘匿済み |
| POST | `/api/v1/chat/messages/{messageId}/pin` | SCOPE_MEMBER | messageId | チャット メッセージ | 要 | 秘匿済み |
| DELETE | `/api/v1/chat/messages/{messageId}/reactions` | SCOPE_MEMBER | messageId | チャット メッセージ | 要 | 秘匿済み |
| POST | `/api/v1/chat/messages/{messageId}/reactions` | SCOPE_MEMBER | messageId | チャット メッセージ | 要 | 秘匿済み |
| GET | `/api/v1/chat/messages/{messageId}/thread` | SCOPE_MEMBER | messageId | チャット メッセージ | 要 | 秘匿済み |
| GET | `/api/v1/circulations/{documentId}/attachments` | SCOPE_MEMBER | documentId | 回覧 | 要 | 秘匿済み |
| GET | `/api/v1/circulations/{documentId}/attachments/{attachmentId}/download-url` | SCOPE_MEMBER | documentId,attachmentId | 回覧 添付 | 要 | 秘匿済み |
| GET | `/api/v1/circulations/{documentId}/comments` | SCOPE_MEMBER | documentId | 回覧 | 要 | 秘匿済み |
| POST | `/api/v1/circulations/{documentId}/comments` | SCOPE_MEMBER | documentId | 回覧 | 要 | 秘匿済み |
| GET | `/api/v1/circulations/{documentId}/recipients` | SCOPE_MEMBER | documentId | 回覧 | 要 | 秘匿済み |
| POST | `/api/v1/circulations/{documentId}/recipients/{userId}/skip` | ADMIN | documentId,userId | 回覧 あて先（スキップ） | 要 | 未是正 |
| POST | `/api/v1/circulations/{documentId}/stamp` | SELF | documentId | 回覧 押印 | 要 | 未是正 |
| POST | `/api/v1/circulations/{documentId}/stamp/skip` | SELF | documentId | 回覧 押印 | 要 | 未是正 |
| POST | `/api/v1/blog/media/{mediaId}/complete` | DELEGATED | mediaId | ブログ メディア | 要 | 未確認 |
| DELETE | `/api/v1/blog/posts/{id}` | DELEGATED | id | ブログ記事（書込） | 要 | 秘匿済み |
| PUT | `/api/v1/blog/posts/{id}` | DELEGATED | id | ブログ記事（書込） | 要 | 秘匿済み |
| PATCH | `/api/v1/blog/posts/{id}/auto-save` | DELEGATED | id | ブログ記事（書込） | 要 | 秘匿済み |
| POST | `/api/v1/blog/posts/{id}/duplicate` | DELEGATED | id | ブログ記事（書込） | 要 | 秘匿済み |
| GET | `/api/v1/blog/posts/{id}/edit-source` | DELEGATED | id | ブログ記事（編集元） | 要 | 未確認 |
| DELETE | `/api/v1/blog/posts/{id}/preview-token` | DELEGATED | id | ブログ記事（プレビュートークン・公開可否） | 要 | 秘匿済み |
| POST | `/api/v1/blog/posts/{id}/preview-token` | DELEGATED | id | ブログ記事（プレビュートークン・公開可否） | 要 | 秘匿済み |
| PATCH | `/api/v1/blog/posts/{id}/public-visible` | DELEGATED | id | ブログ記事（プレビュートークン・公開可否） | 要 | 秘匿済み |
| PATCH | `/api/v1/blog/posts/{id}/publish` | DELEGATED | id | ブログ記事（書込） | 要 | 秘匿済み |
| DELETE | `/api/v1/blog/posts/{postId}/reactions` | SCOPE_MEMBER | postId | ブログ記事（みたよ） | 要 | 秘匿済み |
| POST | `/api/v1/blog/posts/{postId}/reactions` | SCOPE_MEMBER | postId | ブログ記事（みたよ） | 要 | 秘匿済み |
| DELETE | `/api/v1/blog/tags/{id}` | ADMIN | id | ブログ タグ | 要 | 未是正 |
| PUT | `/api/v1/blog/tags/{id}` | ADMIN | id | ブログ タグ | 要 | 未是正 |
| GET | `/api/v1/public/blog-posts/preview/{token}` | PUBLIC | token | ブログ プレビュートークン | 不要 | 未確認 |
| DELETE | `/api/v1/users/me/blog/posts/{id}` | SELF | id | 個人ブログ記事（本人） | 要 | 秘匿済み |
| PUT | `/api/v1/users/me/blog/posts/{id}` | SELF | id | 個人ブログ記事（本人） | 要 | 秘匿済み |
| PATCH | `/api/v1/users/me/blog/posts/{id}/publish` | SELF | id | 個人ブログ記事（本人） | 要 | 秘匿済み |
| PATCH | `/api/v1/users/me/blog/posts/{id}/self-review` | SELF | id | 個人ブログ記事（本人） | 要 | 秘匿済み |
| GET | `/api/v1/users/{userId}/blog/posts` | SCOPE_MEMBER | userId | 個人ブログ一覧（userId） | 不要 | 未確認 |
| GET | `/api/v1/users/{userId}/blog/posts/{slug}` | SCOPE_MEMBER | userId | 個人ブログ記事（slug） | 要 | 秘匿済み |
| DELETE | `/api/v1/contact-invite-tokens/{id}` | SELF | id | 連絡先招待トークン（本人管理行） | 要 | 秘匿済み |
| GET | `/api/v1/contact-invite/{token}` | PUBLIC | token | 連絡先招待トークン（token） | 不要 | 未確認 |
| POST | `/api/v1/contact-invite/{token}/accept` | SELF | token | 連絡先招待トークン（token） | 不要 | 未確認 |
| DELETE | `/api/v1/contact-request-blocks/{blockedUserId}` | SELF | blockedUserId | 連絡先ブロック（相手userId） | 要 | 未確認 |
| DELETE | `/api/v1/contact-requests/{requestId}` | SELF | requestId | 連絡先申請 | 要 | 秘匿済み |
| POST | `/api/v1/contact-requests/{requestId}/accept` | SELF | requestId | 連絡先申請 | 要 | 秘匿済み |
| POST | `/api/v1/contact-requests/{requestId}/reject` | SELF | requestId | 連絡先申請 | 要 | 秘匿済み |
| DELETE | `/api/v1/contacts/{userId}` | SELF | userId | 連絡先（相手userId） | 要 | 未確認 |
| GET | `/api/v1/users/contact-handle/{handle}` | SELF | handle | 連絡先ハンドル検索 | 不要 | 未確認 |
| DELETE | `/api/v1/timeline-digest/{id}` | ADMIN | id | タイムラインダイジェスト | 要 | 未是正 |
| POST | `/api/v1/timeline-digest/{id}/publish` | DELEGATED | id | タイムラインダイジェスト | 要 | 未是正 |
| POST | `/api/v1/timeline-digest/{id}/regenerate` | ADMIN | id | タイムラインダイジェスト | 要 | 未是正 |
| DELETE | `/api/v1/effort-records/me/{id}` | SELF | id | 努力記録（本人） | 要 | 秘匿済み |
| GET | `/api/v1/effort-records/me/{id}` | SELF | id | 努力記録（本人） | 要 | 秘匿済み |
| PUT | `/api/v1/effort-records/me/{id}` | SELF | id | 努力記録（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/effort-records/me/{id}/team-share` | SELF | id | 努力記録のチーム共有（本人起点） | 要 | 秘匿済み |
| PUT | `/api/v1/effort-records/me/{id}/team-share` | SCOPE_MEMBER | id | 努力記録のチーム共有（本人起点） | 要 | 秘匿済み |
| POST | `/api/v1/effort-records/me/{id}/team-share/preview` | SCOPE_MEMBER | id | 努力記録のチーム共有（本人起点） | 要 | 秘匿済み |
| POST | `/api/v1/effort-records/me/{id}/team-share/retry` | SCOPE_MEMBER | id | 努力記録のチーム共有（本人起点） | 要 | 秘匿済み |
| GET | `/api/v1/teams/{teamId}/effort-records/template-settings/{templateId}` | ADMIN | templateId | 努力記録テンプレート設定 | 未確認 | 未確認 |
| PUT | `/api/v1/teams/{teamId}/effort-records/template-settings/{templateId}` | ADMIN | templateId | 努力記録テンプレート設定 | 未確認 | 未確認 |
| DELETE | `/api/v1/teams/{teamId}/effort-records/{shareId}` | ADMIN | shareId | 努力記録のチーム共有（管理削除） | 要 | 未確認 |
| GET | `/api/v1/teams/{teamId}/effort-records/{shareId}` | SCOPE_MEMBER | shareId | 努力記録のチーム共有（閲覧） | 要 | 秘匿済み |
| GET | `/api/v1/system-admin/error-reports/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/error-reports/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/system-admin/error-reports/{id}/ai-analyses` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/error-reports/{id}/ai-analyses` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/error-reports/{id}/assignee` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/error-reports/{id}/comments` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| POST | `/api/v1/system-admin/error-reports/{id}/github-issue` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/system-admin/error-reports/{id}/timeline` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/error-reports/{id}/workflow-stage` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/care-links/invitations/{token}` | SELF | token | ケアリンク招待（token） | 不要 | 未確認 |
| POST | `/api/v1/care-links/invitations/{token}/accept` | SELF | token | ケアリンク招待（token） | 不要 | 未確認 |
| POST | `/api/v1/care-links/invitations/{token}/reject` | SELF | token | ケアリンク招待（token） | 不要 | 未確認 |
| DELETE | `/api/v1/me/care-links/{linkId}` | SELF | linkId | ケアリンク（本人） | 要 | 未確認 |
| PATCH | `/api/v1/me/care-links/{linkId}` | SELF | linkId | ケアリンク（本人） | 要 | 未確認 |
| DELETE | `/api/v1/teams/{teamId}/care-overrides/{careLinkId}` | SELF | careLinkId | ケア上書き（careLinkId） | 要 | 未是正 |
| GET | `/api/v1/teams/{teamId}/care-overrides/{careLinkId}` | SELF | careLinkId | ケア上書き（careLinkId） | 要 | 未是正 |
| PUT | `/api/v1/teams/{teamId}/care-overrides/{careLinkId}` | SELF | careLinkId | ケア上書き（careLinkId） | 要 | 未是正 |
| DELETE | `/api/v1/files/multipart/{uploadId}` | SELF | uploadId | 分割アップロード（uploadId） | 未確認 | 未是正 |
| POST | `/api/v1/files/multipart/{uploadId}/complete` | SELF | uploadId | 分割アップロード（uploadId） | 未確認 | 未是正 |
| POST | `/api/v1/files/multipart/{uploadId}/part-url` | SELF | uploadId | 分割アップロード（uploadId） | 未確認 | 未是正 |
| DELETE | `/api/v1/inbox/labels/{labelId}` | SELF | labelId | 受信箱ラベル（本人） | 要 | 秘匿済み |
| PUT | `/api/v1/inbox/labels/{labelId}` | SELF | labelId | 受信箱ラベル（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/inbox/labels/{labelId}/assign` | SELF | labelId | 受信箱ラベル（本人） | 要 | 秘匿済み |
| POST | `/api/v1/inbox/labels/{labelId}/assign` | SCOPE_MEMBER | labelId | 受信箱ラベル割当 | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{organizationId}/join-requests/{id}/approve` | ADMIN | id | 参加申請 | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{organizationId}/join-requests/{id}/reject` | ADMIN | id | 参加申請 | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{organizationId}/join-requests/{id}/withdraw` | SELF | id | 参加申請 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamId}/join-requests/{id}/approve` | ADMIN | id | 参加申請 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamId}/join-requests/{id}/reject` | ADMIN | id | 参加申請 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamId}/join-requests/{id}/withdraw` | SELF | id | 参加申請 | 要 | 秘匿済み |
| GET | `/api/v1/master/prefectures/{code}/cities` | PUBLIC | code | 都道府県マスタ（code） | 不要 | 未確認 |
| DELETE | `/api/v1/team/member-fields/{id}` | ADMIN | id | メンバー紹介 項目定義 | 要 | 秘匿済み |
| PUT | `/api/v1/team/member-fields/{id}` | ADMIN | id | メンバー紹介 項目定義 | 要 | 秘匿済み |
| DELETE | `/api/v1/team/members/{id}` | DELEGATED | id | メンバー紹介 プロフィール | 要 | 秘匿済み |
| GET | `/api/v1/team/members/{id}` | SCOPE_MEMBER | id | メンバー紹介 プロフィール | 要 | 秘匿済み |
| PUT | `/api/v1/team/members/{id}` | ADMIN | id | メンバー紹介 プロフィール | 要 | 秘匿済み |
| GET | `/api/v1/team/members/{id}/photo` | SCOPE_MEMBER | id | メンバー紹介 プロフィール | 要 | 秘匿済み |
| POST | `/api/v1/team/members/{id}/photo` | SCOPE_MEMBER | id | メンバー紹介 プロフィール | 要 | 秘匿済み |
| PATCH | `/api/v1/team/members/{id}/self` | SCOPE_MEMBER | id | メンバー紹介 プロフィール | 要 | 秘匿済み |
| DELETE | `/api/v1/team/pages/{id}` | ADMIN | id | メンバー紹介 ページ | 要 | 秘匿済み |
| GET | `/api/v1/team/pages/{id}` | SCOPE_MEMBER | id | メンバー紹介 ページ | 要 | 秘匿済み |
| POST | `/api/v1/team/pages/{id}/copy-members` | ADMIN | id | メンバー紹介 ページ | 要 | 秘匿済み |
| PATCH | `/api/v1/team/pages/{id}/publish` | ADMIN | id | メンバー紹介 ページ | 要 | 秘匿済み |
| PATCH | `/api/v1/team/pages/{id}/self-edit` | ADMIN | id | メンバー紹介 ページ（自己編集設定） | 要 | 未確認 |
| DELETE | `/api/v1/teams/{teamId}/member-info/fields/{fieldId}` | ADMIN | fieldId | メンバー情報 項目 | 要 | 秘匿済み |
| PUT | `/api/v1/teams/{teamId}/member-info/fields/{fieldId}` | ADMIN | fieldId | メンバー情報 項目 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamId}/member-info/responses/{targetUserId}/remind` | ADMIN | targetUserId | メンバー情報 督促（対象userId） | 要 | 秘匿済み |
| GET | `/api/v1/member-cards/{id}` | ADMIN | id | 会員証 | 要 | 秘匿済み |
| GET | `/api/v1/member-cards/{id}/checkins` | ADMIN | id | 会員証 | 要 | 秘匿済み |
| GET | `/api/v1/member-cards/{id}/qr` | SELF | id | 会員証 QR（本人） | 要 | 未確認 |
| PATCH | `/api/v1/member-cards/{id}/reactivate` | ADMIN | id | 会員証 | 要 | 秘匿済み |
| POST | `/api/v1/member-cards/{id}/regenerate` | SCOPE_MEMBER | id | 会員証 | 要 | 秘匿済み |
| PATCH | `/api/v1/member-cards/{id}/suspend` | ADMIN | id | 会員証 | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{orgPublicId}/members/{memberUserId}/calendar-color` | ADMIN | memberUserId | カレンダー色（対象メンバー） | 要 | 未確認 |
| PATCH | `/api/v1/organizations/{orgPublicId}/members/{memberUserId}/calendar-color` | ADMIN | memberUserId | カレンダー色（対象メンバー） | 要 | 未確認 |
| DELETE | `/api/v1/teams/{teamId}/checkin-locations/{locationId}` | ADMIN | locationId | チェックイン場所 | 要 | 秘匿済み |
| PUT | `/api/v1/teams/{teamId}/checkin-locations/{locationId}` | ADMIN | locationId | チェックイン場所 | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{teamPublicId}/members/{memberUserId}/calendar-color` | ADMIN | memberUserId | カレンダー色（対象メンバー） | 要 | 未確認 |
| PATCH | `/api/v1/teams/{teamPublicId}/members/{memberUserId}/calendar-color` | ADMIN | memberUserId | カレンダー色（対象メンバー） | 要 | 未確認 |
| POST | `/api/v1/mentions/{id}/read` | SELF | id | メンション（本人宛） | 要 | 秘匿済み |
| DELETE | `/api/v1/system-admin/nav-features/{key}` | ADMIN | key | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PUT | `/api/v1/system-admin/nav-features/{key}` | ADMIN | key | 運営（system-admin）資源 | 不要 | 秘匿済み |
| GET | `/api/v1/me/confirmable-notifications/{notificationId}` | SELF | notificationId | 確認通知（本人の受信行） | 要 | 秘匿済み |
| POST | `/api/v1/me/confirmable-notifications/{notificationId}/confirm` | SELF | notificationId | 確認通知 確認（本人） | 要 | 未確認 |
| POST | `/api/v1/notifications/{notificationId}/read` | SELF | notificationId | 通知（本人） | 要 | 秘匿済み |
| POST | `/api/v1/notifications/{notificationId}/snooze` | SELF | notificationId | 通知（本人） | 要 | 秘匿済み |
| POST | `/api/v1/notifications/{notificationId}/unread` | SELF | notificationId | 通知（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{orgId}/confirmable-notification-templates/{templateId}` | DELEGATED | templateId | 確認通知テンプレート | 要 | 秘匿済み |
| PUT | `/api/v1/organizations/{orgId}/confirmable-notification-templates/{templateId}` | DELEGATED | templateId | 確認通知テンプレート | 要 | 秘匿済み |
| GET | `/api/v1/organizations/{orgId}/confirmable-notifications/drafts/{draftId}` | DELEGATED | draftId | 確認通知 下書き | 要 | 未確認 |
| PUT | `/api/v1/organizations/{orgId}/confirmable-notifications/drafts/{draftId}` | DELEGATED | draftId | 確認通知 下書き | 要 | 未確認 |
| GET | `/api/v1/organizations/{orgId}/confirmable-notifications/{notificationId}` | SCOPE_MEMBER | notificationId | 確認通知 | 要 | 秘匿済み |
| PATCH | `/api/v1/organizations/{orgId}/confirmable-notifications/{notificationId}/cancel` | DELEGATED | notificationId | 確認通知 | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{orgId}/confirmable-notifications/{notificationId}/confirm` | SELF | notificationId | 確認通知 確認（本人） | 要 | 未確認 |
| GET | `/api/v1/organizations/{orgId}/confirmable-notifications/{notificationId}/recipients/page` | SCOPE_MEMBER | notificationId | 確認通知 | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{orgId}/confirmable-notifications/{notificationId}/resend-reminder` | DELEGATED | notificationId | 確認通知 | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{orgId}/confirmable-recipient-groups/{groupId}` | DELEGATED | groupId | 確認通知 宛先グループ | 要 | 未確認 |
| PUT | `/api/v1/organizations/{orgId}/confirmable-recipient-groups/{groupId}` | DELEGATED | groupId | 確認通知 宛先グループ | 要 | 未確認 |
| DELETE | `/api/v1/teams/{teamId}/confirmable-notification-templates/{templateId}` | DELEGATED | templateId | 確認通知テンプレート | 要 | 秘匿済み |
| PUT | `/api/v1/teams/{teamId}/confirmable-notification-templates/{templateId}` | DELEGATED | templateId | 確認通知テンプレート | 要 | 秘匿済み |
| GET | `/api/v1/teams/{teamId}/confirmable-notifications/drafts/{draftId}` | DELEGATED | draftId | 確認通知 下書き | 要 | 未確認 |
| PUT | `/api/v1/teams/{teamId}/confirmable-notifications/drafts/{draftId}` | DELEGATED | draftId | 確認通知 下書き | 要 | 未確認 |
| GET | `/api/v1/teams/{teamId}/confirmable-notifications/{notificationId}` | SCOPE_MEMBER | notificationId | 確認通知 | 要 | 秘匿済み |
| PATCH | `/api/v1/teams/{teamId}/confirmable-notifications/{notificationId}/cancel` | DELEGATED | notificationId | 確認通知 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamId}/confirmable-notifications/{notificationId}/confirm` | SELF | notificationId | 確認通知 確認（本人） | 要 | 未確認 |
| GET | `/api/v1/teams/{teamId}/confirmable-notifications/{notificationId}/recipients/page` | SCOPE_MEMBER | notificationId | 確認通知 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamId}/confirmable-notifications/{notificationId}/resend-reminder` | DELEGATED | notificationId | 確認通知 | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{teamId}/confirmable-recipient-groups/{groupId}` | DELEGATED | groupId | 確認通知 宛先グループ | 要 | 未確認 |
| PUT | `/api/v1/teams/{teamId}/confirmable-recipient-groups/{groupId}` | DELEGATED | groupId | 確認通知 宛先グループ | 要 | 未確認 |
| DELETE | `/api/v1/organizations/{slug}/custom-fields/{fieldId}` | ADMIN | fieldId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| PATCH | `/api/v1/organizations/{slug}/custom-fields/{fieldId}` | ADMIN | fieldId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{slug}/invite-tokens/{tokenId}` | ADMIN | tokenId | 招待トークン（管理・tokenId） | 要 | 未是正 |
| DELETE | `/api/v1/organizations/{slug}/members/{userId}` | ADMIN | userId | メンバー（除名・ロール変更の対象userId） | 要 | 秘匿済み |
| PUT | `/api/v1/organizations/{slug}/members/{userId}/permission-groups` | ADMIN | userId | メンバー（権限グループ割当の対象userId） | 要 | 未確認 |
| PATCH | `/api/v1/organizations/{slug}/members/{userId}/role` | ADMIN | userId | メンバー（除名・ロール変更の対象userId） | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{slug}/officers/{officerId}` | ADMIN | officerId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| PATCH | `/api/v1/organizations/{slug}/officers/{officerId}` | ADMIN | officerId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| PATCH | `/api/v1/organizations/{slug}/permission-groups/{groupId}` | ADMIN | groupId | 権限グループ（スコープ経路） | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{slug}/team-affiliation-restrictions/{restrictionId}` | ADMIN | restrictionId | 組織のチーム加盟（制限・申請・チームグループ） | 要 | 未確認 |
| POST | `/api/v1/organizations/{slug}/team-applications/{membershipId}/approve` | ADMIN | membershipId | 組織のチーム加盟（制限・申請・チームグループ） | 要 | 未確認 |
| POST | `/api/v1/organizations/{slug}/team-applications/{membershipId}/reject` | ADMIN | membershipId | 組織のチーム加盟（制限・申請・チームグループ） | 要 | 未確認 |
| DELETE | `/api/v1/organizations/{slug}/team-groups/{groupId}` | ADMIN | groupId | 組織のチーム加盟（制限・申請・チームグループ） | 要 | 未確認 |
| PATCH | `/api/v1/organizations/{slug}/team-groups/{groupId}` | ADMIN | groupId | 組織のチーム加盟（制限・申請・チームグループ） | 要 | 未確認 |
| PUT | `/api/v1/organizations/{orgId}/profile-media/{role}` | ADMIN | role | プロフィール画像の種別（role） | 不要 | 未確認 |
| POST | `/api/v1/organizations/{orgId}/profile-media/{role}/upload-url` | ADMIN | role | プロフィール画像の種別（role） | 不要 | 未確認 |
| PUT | `/api/v1/teams/{teamId}/profile-media/{role}` | ADMIN | role | プロフィール画像の種別（role） | 不要 | 未確認 |
| POST | `/api/v1/teams/{teamId}/profile-media/{role}/upload-url` | ADMIN | role | プロフィール画像の種別（role） | 不要 | 未確認 |
| PUT | `/api/v1/users/me/profile-media/{role}` | SELF | role | プロフィール画像の種別（role） | 不要 | 未確認 |
| POST | `/api/v1/users/me/profile-media/{role}/upload-url` | SELF | role | プロフィール画像の種別（role） | 不要 | 未確認 |
| PATCH | `/api/v1/proxy-input-consents/{id}/approve` | DELEGATED | id | 代理入力同意 | 要 | 秘匿済み |
| PATCH | `/api/v1/proxy-input-consents/{id}/revoke` | ADMIN | id | 代理入力同意 | 要 | 秘匿済み |
| GET | `/api/v1/public/blog-posts/{postId}/comments` | PUBLIC | postId | 公開ブログ記事のコメント | 要 | 秘匿済み |
| POST | `/api/v1/public/blog-posts/{postId}/comments` | SELF | postId | 公開ブログ記事のコメント | 要 | 秘匿済み |
| DELETE | `/api/v1/public/blog-posts/{postId}/comments/{commentId}` | SELF | postId,commentId | 公開ブログ記事のコメント（削除） | 要 | 未確認 |
| GET | `/api/v1/public/organizations/{slug}/posts/{postId}` | PUBLIC | postId | 公開ページの記事 | 要 | 未確認 |
| GET | `/api/v1/public/teams/{teamId}/posts/{postId}` | PUBLIC | postId | 公開ページの記事 | 要 | 未確認 |
| GET | `/api/v1/public/users/{userId}` | PUBLIC | userId | 公開ユーザー | 要 | 未確認 |
| GET | `/api/v1/public/users/{userId}/posts` | PUBLIC | userId | 公開ユーザー | 要 | 未確認 |
| DELETE | `/api/v1/me/tags/{tagId}` | SELF | tagId | タグ（個人） | 要 | 秘匿済み |
| PUT | `/api/v1/me/tags/{tagId}` | SELF | tagId | タグ（個人） | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{orgId}/tags/{tagId}` | ADMIN | tagId | タグ（組織・チーム） | 要 | 秘匿済み |
| PUT | `/api/v1/organizations/{orgId}/tags/{tagId}` | ADMIN | tagId | タグ（組織・チーム） | 要 | 秘匿済み |
| DELETE | `/api/v1/quick-memos/{id}` | SELF | id | クイックメモ（本人） | 要 | 秘匿済み |
| GET | `/api/v1/quick-memos/{id}` | SELF | id | クイックメモ（本人） | 要 | 秘匿済み |
| PUT | `/api/v1/quick-memos/{id}` | SELF | id | クイックメモ（本人） | 要 | 秘匿済み |
| PATCH | `/api/v1/quick-memos/{id}/archive` | SELF | id | クイックメモ（本人） | 要 | 秘匿済み |
| POST | `/api/v1/quick-memos/{id}/convert-to-todo` | SELF | id | クイックメモ（本人） | 要 | 秘匿済み |
| PATCH | `/api/v1/quick-memos/{id}/restore` | SELF | id | クイックメモ（本人） | 要 | 秘匿済み |
| POST | `/api/v1/quick-memos/{id}/undelete` | SELF | id | クイックメモ（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{teamId}/tags/{tagId}` | ADMIN | tagId | タグ（組織・チーム） | 要 | 秘匿済み |
| PUT | `/api/v1/teams/{teamId}/tags/{tagId}` | ADMIN | tagId | タグ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/invite/invitations/{tokenId}/accept` | SELF | tokenId | 招待（宛先指定・tokenId） | 要 | 未確認 |
| POST | `/api/v1/invite/invitations/{tokenId}/decline` | SELF | tokenId | 招待（宛先指定・tokenId） | 要 | 未確認 |
| GET | `/api/v1/invite/{token}` | SELF | token | 招待トークン（token） | 不要 | 未確認 |
| POST | `/api/v1/invite/{token}/join` | SELF | token | 招待トークン（token） | 不要 | 未確認 |
| POST | `/api/v1/organizations/{slug}/invite-reissue-requests/{id}/decline` | DELEGATED | id | 招待再発行依頼 | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{slug}/invite-reissue-requests/{id}/reissue` | DELEGATED | id | 招待再発行依頼 | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{slug}/transfer-ownership-offers/{offerId}` | ADMIN | offerId | オーナー移譲オファー（取消） | 要 | 未是正 |
| POST | `/api/v1/organizations/{slug}/transfer-ownership-offers/{offerId}/accept` | SCOPE_MEMBER | offerId | オーナー移譲オファー（承諾・辞退） | 要 | 未確認 |
| POST | `/api/v1/organizations/{slug}/transfer-ownership-offers/{offerId}/decline` | SELF | offerId | オーナー移譲オファー（承諾・辞退） | 要 | 未確認 |
| POST | `/api/v1/teams/{slug}/invite-reissue-requests/{id}/decline` | DELEGATED | id | 招待再発行依頼 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{slug}/invite-reissue-requests/{id}/reissue` | DELEGATED | id | 招待再発行依頼 | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{slug}/transfer-ownership-offers/{offerId}` | ADMIN | offerId | オーナー移譲オファー（取消） | 要 | 未是正 |
| POST | `/api/v1/teams/{slug}/transfer-ownership-offers/{offerId}/accept` | SCOPE_MEMBER | offerId | オーナー移譲オファー（承諾・辞退） | 要 | 未確認 |
| POST | `/api/v1/teams/{slug}/transfer-ownership-offers/{offerId}/decline` | SELF | offerId | オーナー移譲オファー（承諾・辞退） | 要 | 未確認 |
| POST | `/api/v1/safety-checks/{safetyCheckId}/close` | ADMIN | safetyCheckId | 安否確認 | 要 | 秘匿済み |
| POST | `/api/v1/safety-checks/{safetyCheckId}/remind` | ADMIN | safetyCheckId | 安否確認 | 要 | 秘匿済み |
| GET | `/api/v1/safety-checks/{safetyCheckId}/results` | ADMIN | safetyCheckId | 安否確認 | 要 | 秘匿済み |
| DELETE | `/api/v1/system-admin/safety-checks/presets/{presetId}` | ADMIN | presetId | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/safety-checks/presets/{presetId}` | ADMIN | presetId | 運営（system-admin）資源 | 不要 | 秘匿済み |
| DELETE | `/api/v1/system-admin/safety-checks/templates/{templateId}` | ADMIN | templateId | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/safety-checks/templates/{templateId}` | ADMIN | templateId | 運営（system-admin）資源 | 不要 | 秘匿済み |
| DELETE | `/api/v1/me/schedule-keeps/{keepId}` | SELF | keepId | 予定キープ（個人） | 要 | 秘匿済み |
| PATCH | `/api/v1/me/schedule-keeps/{keepId}` | SELF | keepId | 予定キープ（個人） | 要 | 秘匿済み |
| POST | `/api/v1/me/schedule-keeps/{keepId}/archive` | SELF | keepId | 予定キープ（個人） | 要 | 秘匿済み |
| POST | `/api/v1/me/schedule-keeps/{keepId}/convert` | SELF | keepId | 予定キープ（個人） | 要 | 秘匿済み |
| POST | `/api/v1/me/schedule-keeps/{keepId}/restore` | SELF | keepId | 予定キープ（個人） | 要 | 秘匿済み |
| POST | `/api/v1/me/schedule-keeps/{keepId}/revert` | SELF | keepId | 予定キープ（個人） | 要 | 秘匿済み |
| DELETE | `/api/v1/me/schedules/{id}` | SELF | id | 個人予定（本人） | 要 | 未是正 |
| GET | `/api/v1/me/schedules/{id}` | SELF | id | 個人予定（本人） | 要 | 未是正 |
| PATCH | `/api/v1/me/schedules/{id}` | SELF | id | 個人予定（本人） | 要 | 未是正 |
| DELETE | `/api/v1/organizations/{orgPublicId}/schedule-keeps/{keepId}` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| PATCH | `/api/v1/organizations/{orgPublicId}/schedule-keeps/{keepId}` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{orgPublicId}/schedule-keeps/{keepId}/archive` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{orgPublicId}/schedule-keeps/{keepId}/convert` | SCOPE_MEMBER | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{orgPublicId}/schedule-keeps/{keepId}/restore` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{orgPublicId}/schedule-keeps/{keepId}/revert` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| GET | `/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/activities` | SCOPE_MEMBER | scheduleId | 予定の活動連携 | 要 | 秘匿済み |
| POST | `/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/activity-sync-preview` | DELEGATED | scheduleId | 予定の活動連携 | 要 | 秘匿済み |
| GET | `/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown` | ADMIN | scheduleId | 予定の出欠内訳（組織） | 要 | 未確認 |
| GET | `/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown/export` | ADMIN | scheduleId | 予定の出欠内訳（組織） | 要 | 未確認 |
| GET | `/api/v1/schedules/{scheduleId}/comments` | SCOPE_MEMBER | scheduleId | 予定コメント | 要 | 秘匿済み |
| POST | `/api/v1/schedules/{scheduleId}/comments` | SCOPE_MEMBER | scheduleId | 予定コメント | 要 | 秘匿済み |
| GET | `/api/v1/schedules/{scheduleId}/comments/mention-candidates` | SCOPE_MEMBER | scheduleId | 予定コメント | 要 | 秘匿済み |
| GET | `/api/v1/schedules/{scheduleId}/comments/meta` | SCOPE_MEMBER | scheduleId | 予定コメント | 要 | 秘匿済み |
| PATCH | `/api/v1/schedules/{scheduleId}/comments/settings` | ADMIN | scheduleId | 予定コメント設定 | 要 | 未確認 |
| DELETE | `/api/v1/schedules/{scheduleId}/comments/{commentId}` | DELEGATED | scheduleId,commentId | 予定コメント | 要 | 秘匿済み |
| PATCH | `/api/v1/schedules/{scheduleId}/comments/{commentId}` | SCOPE_MEMBER | scheduleId,commentId | 予定コメント | 要 | 秘匿済み |
| GET | `/api/v1/schedules/{scheduleId}/comments/{commentId}/replies` | SCOPE_MEMBER | scheduleId,commentId | 予定コメント | 要 | 秘匿済み |
| GET | `/api/v1/schedules/{scheduleId}/delegations` | ADMIN | scheduleId | 予定（ID指定の管理・集計） | 要 | 未是正 |
| POST | `/api/v1/schedules/{scheduleId}/remind` | ADMIN | scheduleId | 予定（ID指定の管理・集計） | 要 | 未是正 |
| PATCH | `/api/v1/schedules/{scheduleId}/responses` | SCOPE_MEMBER | scheduleId | 予定の出欠回答 | 要 | 未確認 |
| GET | `/api/v1/schedules/{scheduleId}/stats` | SCOPE_MEMBER | scheduleId | 予定（ID指定の管理・集計） | 要 | 未是正 |
| POST | `/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/confirm` | ADMIN | invitationId | 予定の相互招待（確認） | 要 | 未是正 |
| DELETE | `/api/v1/teams/{teamPublicId}/schedule-keeps/{keepId}` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| PATCH | `/api/v1/teams/{teamPublicId}/schedule-keeps/{keepId}` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamPublicId}/schedule-keeps/{keepId}/archive` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamPublicId}/schedule-keeps/{keepId}/convert` | SCOPE_MEMBER | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamPublicId}/schedule-keeps/{keepId}/restore` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamPublicId}/schedule-keeps/{keepId}/revert` | ADMIN | keepId | 予定キープ（組織・チーム） | 要 | 秘匿済み |
| GET | `/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/activities` | SCOPE_MEMBER | scheduleId | 予定の活動連携 | 要 | 秘匿済み |
| POST | `/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/activity-sync-preview` | DELEGATED | scheduleId | 予定の活動連携 | 要 | 秘匿済み |
| PATCH | `/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/attendances/bulk` | ADMIN | scheduleId | 予定（ID指定の管理・集計） | 要 | 未是正 |
| POST | `/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite` | ADMIN | scheduleId | 予定（ID指定の管理・集計） | 要 | 未是正 |
| DELETE | `/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite/{invitationId}` | ADMIN | scheduleId,invitationId | 予定（ID指定の管理・集計） | 要 | 未是正 |
| DELETE | `/api/v1/me/scope-folders/{folderId}` | SELF | folderId | スコープフォルダ（本人） | 要 | 秘匿済み |
| PUT | `/api/v1/me/scope-folders/{folderId}` | SELF | folderId | スコープフォルダ（本人） | 要 | 秘匿済み |
| POST | `/api/v1/me/scope-folders/{folderId}/items` | SCOPE_MEMBER | folderId | スコープフォルダ（本人） | 要 | 秘匿済み |
| DELETE | `/api/v1/me/scope-folders/{folderId}/items/{scopeId}` | SELF | folderId | スコープフォルダ（本人） | 要 | 秘匿済み |
| GET | `/api/v1/users/{userId}/seals` | SELF | userId | 印鑑（userId） | 要 | 秘匿済み |
| POST | `/api/v1/users/{userId}/seals/regenerate` | SELF | userId | 印鑑（userId） | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{orgId}/announcements/{id}` | ADMIN | id | お知らせ（解除・ピン留め） | 要 | 未是正 |
| PATCH | `/api/v1/organizations/{orgId}/announcements/{id}/pin` | ADMIN | id | お知らせ（解除・ピン留め） | 要 | 未是正 |
| POST | `/api/v1/organizations/{orgId}/announcements/{id}/read` | SCOPE_MEMBER | id | お知らせ（既読） | 要 | 秘匿済み |
| GET | `/api/v1/organizations/{scopeId}/announcements/{feedId}/preview` | SCOPE_MEMBER | feedId | お知らせ（本文プレビュー） | 要 | 秘匿済み |
| GET | `/api/v1/social/profiles/handle/{handle}` | SELF | handle | ソーシャルプロフィール（handle） | 不要 | 未確認 |
| DELETE | `/api/v1/teams/{id}/friend-feed/forwards/{forwardId}` | DELEGATED | forwardId | フレンド転送（取消） | 要 | 未確認 |
| POST | `/api/v1/teams/{id}/friend-feed/{postId}/forward` | DELEGATED | postId | フレンド転送（転送元投稿） | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{id}/friend-folders/{folderId}` | DELEGATED | folderId | フレンドフォルダ | 要 | 秘匿済み |
| PUT | `/api/v1/teams/{id}/friend-folders/{folderId}` | DELEGATED | folderId | フレンドフォルダ | 要 | 秘匿済み |
| POST | `/api/v1/teams/{id}/friend-folders/{folderId}/members` | DELEGATED | folderId | フレンドフォルダ | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{id}/friend-folders/{folderId}/members/{teamFriendId}` | DELEGATED | folderId,teamFriendId | フレンドフォルダ | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{id}/friends/follow/{targetTeamId}` | DELEGATED | targetTeamId | フレンドのフォロー解除（相手チーム） | 未確認 | 未確認 |
| PATCH | `/api/v1/teams/{id}/friends/{teamFriendId}/visibility` | ADMIN | teamFriendId | フレンド関係の公開設定 | 要 | 秘匿済み |
| GET | `/api/v1/teams/{scopeId}/announcements/{feedId}/preview` | SCOPE_MEMBER | feedId | お知らせ（本文プレビュー） | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{teamId}/announcements/{id}` | ADMIN | id | お知らせ（解除・ピン留め） | 要 | 未是正 |
| PATCH | `/api/v1/teams/{teamId}/announcements/{id}/pin` | ADMIN | id | お知らせ（解除・ピン留め） | 要 | 未是正 |
| POST | `/api/v1/teams/{teamId}/announcements/{id}/read` | SCOPE_MEMBER | id | お知らせ（既読） | 要 | 秘匿済み |
| POST | `/api/v1/surveys/{surveyId}/remind` | DELEGATED | surveyId | アンケート（督促・ID指定） | 要 | 未是正 |
| POST | `/api/v1/surveys/{surveyId}/responses` | SCOPE_MEMBER | surveyId | アンケート（回答・結果・スレッド・ID指定） | 要 | 未確認 |
| GET | `/api/v1/surveys/{surveyId}/responses/me` | SELF | surveyId | アンケート 自分の回答 | 要 | 未確認 |
| GET | `/api/v1/surveys/{surveyId}/results` | SCOPE_MEMBER | surveyId | アンケート（回答・結果・スレッド・ID指定） | 要 | 未確認 |
| GET | `/api/v1/surveys/{surveyId}/results/team-breakdown` | DELEGATED | surveyId | アンケート（回答・結果・スレッド・ID指定） | 要 | 未確認 |
| GET | `/api/v1/surveys/{surveyId}/thread` | SCOPE_MEMBER | surveyId | アンケート（回答・結果・スレッド・ID指定） | 要 | 未確認 |
| DELETE | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}` | DELEGATED | surveyId | アンケート（スコープ経路） | 要 | 未確認 |
| GET | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}` | SCOPE_MEMBER | surveyId | アンケート（スコープ経路） | 要 | 未確認 |
| PATCH | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}` | DELEGATED | surveyId | アンケート（スコープ経路） | 要 | 未確認 |
| POST | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/close` | DELEGATED | surveyId | アンケート（スコープ経路） | 要 | 未確認 |
| POST | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/publish` | DELEGATED | surveyId | アンケート（スコープ経路） | 要 | 未確認 |
| POST | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/questions` | DELEGATED | surveyId | アンケート（スコープ経路） | 要 | 未確認 |
| GET | `/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/respondents` | DELEGATED | surveyId | アンケート（スコープ経路） | 要 | 未確認 |
| DELETE | `/api/v1/teams/{slug}/custom-fields/{fieldId}` | ADMIN | fieldId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| PATCH | `/api/v1/teams/{slug}/custom-fields/{fieldId}` | ADMIN | fieldId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{slug}/invite-tokens/{tokenId}` | ADMIN | tokenId | 招待トークン（管理・tokenId） | 要 | 未是正 |
| DELETE | `/api/v1/teams/{slug}/members/{userId}` | ADMIN | userId | メンバー（除名・ロール変更の対象userId） | 要 | 秘匿済み |
| PUT | `/api/v1/teams/{slug}/members/{userId}/permission-groups` | ADMIN | userId | メンバー（権限グループ割当の対象userId） | 要 | 未確認 |
| PATCH | `/api/v1/teams/{slug}/members/{userId}/role` | ADMIN | userId | メンバー（除名・ロール変更の対象userId） | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{slug}/officers/{officerId}` | ADMIN | officerId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| PATCH | `/api/v1/teams/{slug}/officers/{officerId}` | ADMIN | officerId | 拡張プロフィール（カスタム項目・役員） | 要 | 秘匿済み |
| PATCH | `/api/v1/teams/{slug}/permission-groups/{groupId}` | ADMIN | groupId | 権限グループ（スコープ経路） | 要 | 秘匿済み |
| DELETE | `/api/v1/teams/{teamSlug}/org-affiliation-restrictions/{restrictionId}` | DELEGATED | restrictionId | チームの組織加盟（制限・申請・招待） | 要 | 未確認 |
| DELETE | `/api/v1/teams/{teamSlug}/org-applications/{membershipId}` | DELEGATED | membershipId | チームの組織加盟（制限・申請・招待） | 要 | 未確認 |
| POST | `/api/v1/teams/{teamSlug}/org-invites/{membershipId}/accept` | DELEGATED | membershipId | チームの組織加盟（制限・申請・招待） | 要 | 未確認 |
| POST | `/api/v1/teams/{teamSlug}/org-invites/{membershipId}/reject` | DELEGATED | membershipId | チームの組織加盟（制限・申請・招待） | 要 | 未確認 |
| GET | `/api/v1/system-admin/modules/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/modules/{id}/active` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/modules/{id}/level-availability` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/modules/{id}/paid-plan` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| DELETE | `/api/v1/system-admin/templates/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| PATCH | `/api/v1/system-admin/templates/{id}` | ADMIN | id | 運営（system-admin）資源 | 不要 | 秘匿済み |
| DELETE | `/api/v1/timeline/bookmarks/{postId}` | SELF | postId | タイムライン ブックマーク（本人） | 要 | 秘匿済み |
| POST | `/api/v1/timeline/bookmarks/{postId}` | SCOPE_MEMBER | postId | タイムライン ブックマーク | 要 | 秘匿済み |
| DELETE | `/api/v1/timeline/posts/{id}` | ADMIN | id | タイムライン投稿（削除） | 要 | 未是正 |
| GET | `/api/v1/timeline/posts/{id}` | SCOPE_MEMBER | id | タイムライン投稿 | 要 | 秘匿済み |
| PATCH | `/api/v1/timeline/posts/{id}` | DELEGATED | id | タイムライン投稿（更新） | 要 | 未是正 |
| POST | `/api/v1/timeline/posts/{id}/pin` | ADMIN | id | タイムライン投稿（ピン留め） | 要 | 未是正 |
| GET | `/api/v1/timeline/posts/{id}/replies` | SCOPE_MEMBER | id | タイムライン投稿（返信一覧） | 要 | 秘匿済み |
| DELETE | `/api/v1/timeline/posts/{postId}/reactions` | SCOPE_MEMBER | postId | タイムライン リアクション | 要 | 秘匿済み |
| POST | `/api/v1/timeline/posts/{postId}/reactions` | SCOPE_MEMBER | postId | タイムライン リアクション | 要 | 秘匿済み |
| DELETE | `/api/v1/organizations/{orgId}/todo-status-labels/{labelId}` | ADMIN | labelId | TODO ステータスラベル（組織・チーム） | 要 | 未是正 |
| PUT | `/api/v1/organizations/{orgId}/todo-status-labels/{labelId}` | ADMIN | labelId | TODO ステータスラベル（組織・チーム） | 要 | 未是正 |
| DELETE | `/api/v1/organizations/{slug}/projects/{id}` | SCOPE_MEMBER | id | プロジェクト（組織・チーム） | 要 | 未是正 |
| GET | `/api/v1/organizations/{slug}/projects/{id}` | SCOPE_MEMBER | id | プロジェクト（組織・チーム） | 要 | 未是正 |
| PUT | `/api/v1/organizations/{slug}/projects/{id}` | SCOPE_MEMBER | id | プロジェクト（組織・チーム） | 要 | 未是正 |
| DELETE | `/api/v1/teams/{teamId}/projects/{id}` | SCOPE_MEMBER | id | プロジェクト（組織・チーム） | 要 | 未是正 |
| GET | `/api/v1/teams/{teamId}/projects/{id}` | SCOPE_MEMBER | id | プロジェクト（組織・チーム） | 要 | 未是正 |
| PUT | `/api/v1/teams/{teamId}/projects/{id}` | SCOPE_MEMBER | id | プロジェクト（組織・チーム） | 要 | 未是正 |
| DELETE | `/api/v1/teams/{teamId}/todo-status-labels/{labelId}` | ADMIN | labelId | TODO ステータスラベル（組織・チーム） | 要 | 未是正 |
| PUT | `/api/v1/teams/{teamId}/todo-status-labels/{labelId}` | ADMIN | labelId | TODO ステータスラベル（組織・チーム） | 要 | 未是正 |
| DELETE | `/api/v1/todos/{id}` | SELF | id | TODO（個人） | 要 | 秘匿済み |
| GET | `/api/v1/todos/{id}` | SELF | id | TODO（個人） | 要 | 秘匿済み |
| PATCH | `/api/v1/todos/{id}` | SELF | id | TODO（個人） | 要 | 秘匿済み |
| PUT | `/api/v1/todos/{id}` | SELF | id | TODO（個人） | 要 | 秘匿済み |
| POST | `/api/v1/todos/{id}/restore` | SELF | id | TODO（個人） | 要 | 秘匿済み |
| PATCH | `/api/v1/todos/{id}/status` | SELF | id | TODO（個人） | 要 | 秘匿済み |
| PATCH | `/api/v1/todos/{id}/toggle` | SELF | id | TODO（個人） | 要 | 秘匿済み |
| DELETE | `/api/v1/users/me/projects/{id}` | SELF | id | プロジェクト（個人） | 要 | 秘匿済み |
| GET | `/api/v1/users/me/projects/{id}` | SELF | id | プロジェクト（個人） | 要 | 秘匿済み |
| PUT | `/api/v1/users/me/projects/{id}` | SELF | id | プロジェクト（個人） | 要 | 秘匿済み |
| DELETE | `/api/v1/users/me/todo-status-labels/{labelId}` | SELF | labelId | TODO ステータスラベル（個人） | 要 | 秘匿済み |
| PUT | `/api/v1/users/me/todo-status-labels/{labelId}` | SELF | labelId | TODO ステータスラベル（個人） | 要 | 秘匿済み |
| PATCH | `/api/v1/organizations/{orgId}/translations/{id}/publish` | ADMIN | id | コンテンツ翻訳（組織） | 要 | 未確認 |
| PATCH | `/api/v1/organizations/{orgId}/translations/{id}/status` | SCOPE_MEMBER | id | コンテンツ翻訳（組織） | 要 | 未確認 |
| DELETE | `/api/v1/visibility-templates/{id}` | SELF | id | 公開範囲テンプレート（本人） | 要 | 秘匿済み |

---

## 4. 個別契約 B4・T6・T12 の期待値と有効な本文（AC-17）

**主体の作り方（確定）**: SUPPORTER は `memberships.role_kind='SUPPORTER'`（`membership/domain/RoleKind.java:18-24` は MEMBER・SUPPORTER だけ）。GUEST は `user_roles` の `GUEST` だけで `memberships` を持たない（試験の正準 `support/test/scopecontent/ScopeContentFixture.java:19-20,78-79`）。`isMember` は `memberships` だけを見る（`DefaultAccessControlService.java:141-144`）。

### 4.1 B4 掲示板の新規投稿（既定 MEMBER）

| 項 | 内容 |
|---|---|
| 行 | `POST /api/v1/{scopeType}/{scopeId}/bulletin/threads`（`bulletin/controller/BulletinThreadController.java:37,114-124`。`scopeType` は `teams`/`organizations`、`scopeId` は数値 ID か slug） |
| 期待値 | SUPPORTER **403 COMMON_002**、GUEST **403 COMMON_002**（ADMIN・DEPUTY・MEMBER は 201） |
| 製品コードで成り立つ根拠（確定） | SUPPORTER: 在籍の門 `checkMembershipForWrite` は通るが、`BulletinAccessGuard#requireCanCreateThread` が `isSupporter` で 403（`BulletinAccessGuard.java:208-222`、呼び出し `BulletinThreadService.java:330-342`）。GUEST: `memberships` が無いので在籍の門（`ScopeContentAccessGate#checkMembershipForWrite`→`isMember`、`common/ScopeContentAccessGate.java:273-275`）で 403。仮に通っても `hasRoleOrAbove(…,"MEMBER")`（`DefaultAccessControlService.java:569-576`、GUEST の priority 6 > MEMBER 4）で 403。**現状のコードで期待値は成り立つ** |
| 最小の有効な本文 | `{"title":"巡回 B4","body":"巡回"}`（`bulletin/dto/CreateThreadRequest.java:30-35` の `@NotBlank` は title・body だけ。`categoryId` を省くと `post_min_role` は既定 MEMBER） |
| 前提資源 | チーム A（または組織 A）が `lifecycle_status='ACTIVE'`。カテゴリは不要。`roles` に 6 ロール（`hasRoleOrAbove` が priority を引く）。SUPPORTER 主体は A の `memberships(role_kind=SUPPORTER)`、GUEST 主体は A の `user_roles(GUEST)` |
| 注意 | 成功の対照（ADMIN 201）は行を作る。隔離隊の `PatrolStateGuard` が要求後に復元する（`Purpose.CONTROL`） |

### 4.2 T6 タイムラインの TEAM・ORG 新規投稿

| 項 | 内容 |
|---|---|
| 行 | `POST /api/v1/timeline/posts`（`timeline/controller/TimelinePostController.java:55-65`） |
| 期待値（仕様） | SUPPORTER **拒否**、GUEST **拒否**（`docs/features/F04.1_timeline.md` 28-32 行・682 行。ADMIN・DEPUTY は 201、MEMBER も 201 が仕様） |
| 製品コードの現状（確定） | **GUEST は成り立つ**: `checkScopeWriteAccess`（`TimelinePostService.java:474-480`）の TEAM・ORG は `checkMembershipForWrite`→`isMember` で、`memberships` を持たない GUEST は 403 COMMON_002。**SUPPORTER は成り立たない**: 在籍の門を通り、`checkCanCreateInManagedScope`（`:487-501`）は MEMBER だけを判定して SUPPORTER を素通しするので **201**。あわせて MEMBER は `MANAGE_POSTS` が無いと 403（仕様と逆転）。どちらも **CMP-261216-0922（P1 未着手）** の修正対象 |
| 巡回での扱い | 期待値は仕様どおり（SUPPORTER 拒否）で書く。修正前は SUPPORTER の 2 件（TEAM・ORG）が違反として出るので、例外台帳に理由「CMP-261216-0922 の修正待ち」で載せるか、修正の後に入れるかを決めること（未決） |
| 最小の有効な本文 | TEAM: `{"content":"巡回 T6","scopeType":"TEAM","scopeId":"<チーム A の数値 ID>"}`、ORG: `{"content":"巡回 T6","scopeType":"ORGANIZATION","scopeId":"<組織 A の数値 ID>"}`（`timeline/dto/CreatePostRequest.java:60-62` の `@NotBlank content`。`scopeId` は文字列で、数値でも slug でもよい＝`TimelineScopeIdResolver.java:45-67`）。`deliveryScope` は付けない（付けて配下配信を指定すると `checkAdminOrAbove` が加わる。`TimelinePostService.java:238-241`）。`parentId` も付けない |
| 前提資源 | チーム A・組織 A。資源は不要（新規投稿）。SUPPORTER 主体は A の `memberships(role_kind=SUPPORTER)`（チーム・組織の両方） |

### 4.3 T12 通常投稿へのリアクション（可視性成立時）

| 項 | 内容 |
|---|---|
| 行 | `POST /api/v1/timeline/posts/{postId}/reactions`（`timeline/controller/TimelineReactionController.java:32-36`）。本文なし |
| 期待値 | SUPPORTER **許可（2xx）**、GUEST **拒否** |
| 製品コードの判定（確定） | `TimelineReactionService#addReaction`（`:46-48`）は `requireVisiblePost`（不可視・不在とも 404 TIMELINE_001。`TimelinePostVisibilityAccessGuard.java:123-130`）→ `rejectIfEffortSource`（努力記録が元なら 403 EFFORT_003）→ 付与済みなら 409。**ロールの判定は無い** |
| 「可視性成立」の作り方（確定） | TEAM 投稿の可視性は `canAccessScopeContent(TEAM)`＝在籍かつ「親チーム上限」の内側（`ScopeContentAccessGate.java:113-121,570-578`）。上限は `teams.visibility='MEMBERS_AND_ABOVE'` のチームで正式メンバー以上を要求する（`common/visibility/MembersOnlyTeamQueryService.java:44-47`）。巡回のチーム A は `MEMBERS_AND_ABOVE` なので **SUPPORTER にはチーム A の投稿が見えず 404 になる**。SUPPORTER の許可を確かめるには、①**組織 A の ORGANIZATION 投稿**（組織には上限が無い。在籍だけで見える）を使うか、②`visibility='SUPPORTERS_AND_ABOVE'` のチームを別に作る。**①を推奨**（テナントを増やさない） |
| GUEST | `memberships` を持たないので、TEAM・ORG の投稿はどちらも不可視 → **404 TIMELINE_001 で拒否は成り立つ**（ロールの門ではなく可視性で落ちる）。GUEST に可視性が成立する TEAM・ORG 投稿は現行のデータ模型では作れない（PUBLIC スコープの投稿は誰でも見えて誰でもリアクションできる）。「GUEST に見えている投稿へのリアクションを拒否する」ロールの門は無く、CMP-261216-0922 に含まれる（`authz_entry_contract_map.md:227`） |
| 最小の本文 | なし（空）。巡回の出し手が `{}` を送っても無視される（未確認: 空本文と `{}` で差が出ないこと） |
| 前提資源 | `timeline_posts` 1 行: `scope_type='ORGANIZATION'`、`scope_id`=組織 A、`status='PUBLISHED'`、`deleted_at` NULL、`user_id`=ADMIN、努力記録由来でない（`effort` の共有元にしない）。作り方の手本 `timeline/TimelineWriteScopeContractIT.java:171-178`。同じ主体で 2 回目は 409 になるので、**要求ごとに状態を戻す**（隔離隊の `WriteGuard` が復元する）か、主体ごとに別の投稿を使う |

---

## 5. 資源の親子対応と資源ビルダーの優先順

### 5.1 順位

点 = 物見隊 §B.4 の「資源 ID 不在」で未到達の GET 件数 ＋ その種別の書き込み行数（第2段で書き込みの正常対照を持つと増える分）。同点なら DELEGATED の書き込み（DW）が多い方を上にした。`userId` を値に取る 19 行は巡回がすでに実在の ADMIN の ID を入れている（`AuthzMatrixPatrolBase#RealUrls#value`）ので外した。物見隊の §B.4 は 625 行時点の数（§0）。

| 順位 | 種別 | 全行 | GET | 書込 | DW | 未到達GET | 点 | 理由・注意 |
|---|---|---|---|---|---|---|---|---|
| 1 | 掲示板スレッド（＋返信・添付） | 31 | 9 | 22 | 12 | 3 | 25 | DW が最多。必須の親はスコープだけ（カテゴリは任意） |
| 2 | チャット（チャンネル・メッセージ・ファイル・ブックマーク） | 27 | 6 | 21 | 1 | 5 | 26 | 閲覧者の `chat_channel_members` 行が要る（ADMIN にも）。ファイル 1 行は `storage_acls` と R2 のモックが要るので後回し |
| 3 | ブログ記事（cms・公開記事・プレビュー・メディア・コンテンツゲート） | 20 | 3 | 17 | 9 | 8 | 25 | 公開記事・公開コメント・コンテンツゲートまで届く。公開系は公開テナント（§5.4）が前提 |
| 4 | スケジュール（＋コメント・委任・出欠） | 25 | 11 | 14 | 3 | 4 | 18 | 子は UUID。team-breakdown は組織の予定で `team_breakdown_enabled=TRUE` |
| 5 | 確認通知（通知・下書き・テンプレート・宛先グループ） | 24 | 7 | 17 | 14 | 0 | 17 | `SEND_NOTIFICATION` は B 型で ADMIN は権限表なしで通る。下書きは作成者本人の行だけ引く（ADMIN を `user_id` に） |
| 6 | スケジュールキープ | 18 | 0 | 18 | 0 | 0 | 18 | 書き込みだけ。前提が最も軽い。主キー UUID |
| 7 | アンケート | 13 | 6 | 7 | 6 | 4 | 11 | publish は設問 1 件、`/thread` は `source_type='SURVEY'` の掲示板スレッド、team-breakdown は組織・非匿名・`team_breakdown_enabled`。ほかに slug の形の直しで 3 行（物見隊 §B.3） |
| 8 | チームページ＋メンバー（＋項目） | 13 | 3 | 10 | 1 | 3 | 13 | `?teamPageId=` のクエリ行もこの資源で通る |
| 9 | TODO 群（todo・project・ステータスラベル） | 22 | 4 | 18 | 0 | 1 | 19 | 3 表に分かれる。権限名なし |
| 10 | タイムライン投稿（＋ブックマーク） | 11 | 4 | 7 | 1 | 1 | 8 | T12 の前提（§4.3）と共用 |
| 11 | 活動量記録（effort） | 11 | 3 | 8 | 0 | 0 | 8 | 定義（PRESET）の seed が前提。主キー UUID |
| 12 | クイックメモ（＋タグ） | 13 | 1 | 12 | 0 | 1 | 13 | 本人の行しか引かない。前提はごく軽い |
| 13 | 招待トークン | 6 | 1 | 5 | 0 | 1 | 6 | `roles` 行が要る。DB には平文の SHA-256（hex）を入れる |
| 14 | 会員証 | 6 | 3 | 3 | 0 | 2 | 5 | `/qr` は本人で ACTIVE |
| 15 | ケアリンク | 5 | 1 | 4 | 0 | 1 | 5 | 利用者 2 人（対象者と見守り者） |
| 16 | 掲示板カテゴリ | 5 | 1 | 4 | 4 | 1 | 5 | 1 位と同じ builder |
| 17 | 活動記録 | 4 | 2 | 2 | 0 | 2 | 4 | 公開側は公開チームが要る |
| 18 | チームフレンド（フォルダ・転送・フォロー） | 8 | 0 | 8 | 7 | 0 | 8 | **`MANAGE_FRIEND_TEAMS` の seed が必須（ADMIN でも）**。2 チーム目と `team_friends`。物見隊 §C の DELEGATED GET 3 行も seed で通る |
| 19 | チーム↔組織の申請・招待・制限 | 7 | 0 | 7 | 4 | 0 | 7 | **`MANAGE_ORG_AFFILIATION` の seed が必須** |
| 20 | 招待再発行依頼 | 4 | 0 | 4 | 4 | 0 | 4 | 主キー UUID。API で作る経路なし（native INSERT） |
| 21 | タイムラインダイジェスト | 3 | 0 | 3 | 1 | 0 | 3 | `status=GENERATED` |
| 22 | 代理入力同意 | 2 | 0 | 2 | 1 | 0 | 2 | **`PROXY_CONSENT_APPROVE` の seed が必須**。`approved_at` NULL |
| 23 | 掲示板アーカイブフォルダ | 2 | 0 | 2 | 2 | 0 | 2 | 主キー UUID |

上位 17 種別を作れば、物見隊の「資源 ID 不在」37 行のうち 35 行に資源が揃う。残る 2 行はチャットのファイル（`storage_acls` と R2）と `/invite/{token}`（作れば届く見込み・未確認）。公開系 7 行は公開テナント（§5.4）が無いと 404 のまま。**資源より先に効くのは権限の seed（§2.5）**: これだけで物見隊 §C の 3 行と、書き込みの A 型 24 行の正常対照が成立しうる。

順位から外した（未調査）: 運営資源（23 行）、エラーレポート 9、お知らせフィード 8、回覧 7、安否確認 7、参加申請 6、オーナー移譲オファー 6、プロフィールメディア 6、活動テンプレート 5、受信箱ラベル 4、スコープフォルダ 4、保護者リンク 10（うち 6 行は UNDETERMINED）。

### 5.2 種別ごとの親・必須の前提行・作り方

| 種別 | Entity（表・主キー） | 親 | 必須の前提・NOT NULL | 値の形 | 作り方の手本（既存補助） |
|---|---|---|---|---|---|
| 掲示板 | `bulletin/entity/BulletinThreadEntity.java:36`（`bulletin_threads`、Long）、返信 `BulletinReplyEntity.java:27`、添付 `BulletinAttachmentEntity.java:28`、カテゴリ `BulletinCategoryEntity.java:32`、フォルダ `BulletinArchiveFolderEntity.java:43`（UUIDv7） | スレッド・カテゴリ・フォルダは `scope_type`＋`scope_id`。返信は `thread_id`。添付は `target_type`＋`target_id` | スレッド: `posted_as_subject_type`(USER)・`title`・`body`・`priority`(INFO)・`read_tracking_mode`(COUNT_ONLY)。`source_type` は NULL（'SURVEY' で親が下書きだと 404、`BulletinThreadService.java:246`）。スコープが `lifecycle_status='ACTIVE'` | ID（フォルダは UUID） | `bulletin/BulletinScopeContractIT.java:1791`（カテゴリ）・`:1805,1822`（スレッド）・`:1851`（フォルダ）、`support/test/N1SeedSupport.java:140-158` |
| チャット | `chat/entity/ChatChannelEntity.java:33`、`ChatChannelMemberEntity.java:26`、`ChatMessageEntity.java:33` | チャンネルは `channel_type`＋`team_id`/`organization_id`。メッセージは `channel_id` | **閲覧者の `chat_channel_members` 行**（`ChatChannelAccessGuard.java:299-301`。ADMIN にも要る）。ファイルは `storage_acls`（`StorageAccessService.java:47-48`）と R2 モック | ID・fileKey | `chat/ChatAuthzScopeContractIT.java:1251,1261`、`ChatExistenceConcealmentContractIT.java:572,582` |
| ブログ | `cms/entity/BlogPostEntity.java:54`（`blog_posts`、Long） | `team_id`/`organization_id`/`user_id`（個人）＋`author_id` | `title`・`slug`・`body`。`source_post_id`・`publication_request_id` は NULL（`@Check`）。公開記事は `visibility=PUBLIC`・`status=PUBLISHED`・`public_visible=true`（`BlogPostRepository.java:333-350`）。プレビューは `preview_token_hash`＝SHA-256 hex（`SecretTokenVault.java:86-91`） | ID・slug・token | `cms/CmsAuthzScopeContractIT.java:123-145`、`cms/BlogPostAutoSavePublishedIT.java:601-616`、公開は `support/test/scopecontent/PublicScopeContentAccessMatrixIT.java:180-185` |
| スケジュール | `schedule/entity/ScheduleEntity.java:35`（Long）、コメント `ScheduleCommentEntity.java:55`・委任 `ScheduleDelegationEntity.java:39`（UUIDv7） | `team_id`/`organization_id`/`user_id` のどれか 1 つ。子は `schedule_id` | 約 20 列（builder の既定で埋まる）。team-breakdown は組織の予定・`team_breakdown_enabled=TRUE`。コメントはトップレベル | ID（子は UUID）。`{orgPublicId}`/`{teamPublicId}` は ID・slug 両方（`config/ScopeSlugResolution.java:37`） | `schedule/ScheduleCommentScopeContractIT.java:575,595,633`、`ScheduleAuthzScopeContractIT.java:195` |
| 確認通知 | `notification/confirmable/entity/ConfirmableNotificationEntity.java:49`（Long）、下書き `…DraftEntity.java:45`（UUID）、テンプレート `…TemplateEntity.java:37`、宛先グループ `ConfirmableRecipientGroupEntity.java:35`（UUID） | `scope_type`＋`scope_id` | 下書きは `user_id`＝正常対照の主体 | ID・UUID | `notification/confirmable/ConfirmableNotificationScopeContractIT.java:169-255`、`…/controller/ConfirmableNotificationDraftApiAuthzIT.java:517` |
| スケジュールキープ | `schedule/entity/ScheduleKeepEntity.java:44`（UUIDv7） | `team_id`/`organization_id`/`user_id` | `title`・`status`(KEPT)・`sort_order` | UUID | `schedule/ScheduleAuthzScopeContractIT.java:1085` |
| アンケート | `survey/entity/SurveyEntity.java:32`（Long） | `scope_type`（文字列）＋`scope_id` | `title`。`created_by` は作成者の判定に使う。publish は設問 1 件 | ID。`/{scopeType}/{scopeId}/surveys` は slug 専用（物見隊 §B.3） | `survey/SurveyScopeContractIT.java:859` |
| チームページ・メンバー | `member/entity/TeamPageEntity.java:33`、`MemberProfileEntity.java:21` | `team_id`/`organization_id`。メンバーは `team_page_id` | `title`・`slug`・`page_type`(MAIN はスコープに 1 件) | ID | `member/MemberScopeContentAccessMatrixIT.java:59` |
| TODO 群 | `todo/entity/TodoEntity.java:37`、`ProjectEntity.java:33`、`TodoStatusLabelEntity.java:34` | `scope_type`＋`scope_id` | `title`・`status`・`priority`・`created_by`・`sort_order` | ID | `todo/TodoPersonalScopeContractIT.java:706-754`、`TodoDetailScopeContractIT.java:329` |
| タイムライン投稿 | `timeline/entity/TimelinePostEntity.java:36`（Long） | `scope_type`＋`scope_id` | `status` 既定 PUBLISHED | ID | `timeline/TimelineWriteScopeContractIT.java:171-178` |
| 活動量記録 | `effortrecord/entity/EffortRecordEntity.java:50`（UUID） | `owner_user_id` | 定義の seed（`effortrecord/EffortRecordItSupport.java:586-629`） | UUID | `EffortRecordItSupport.java:455-467` |
| クイックメモ・タグ | `quickmemo/entity/QuickMemoEntity.java:28`、`TagEntity.java:28` | `user_id`／`scope_type`＋`scope_id` | `title`／`name`・`created_by` | ID | `quickmemo/QuickMemoReminderBatchTransactionIT.java:207` |
| 招待トークン | `role/entity/InviteTokenEntity.java:27` | `team_id`/`organization_id` | `token_hash`・`role_id`（`roles` 行） | 平文 token・ID | `chat/ChatMembershipInviteScopeContractIT.java:534-546,581` |
| 会員証 | `membership/entity/MemberCardEntity.java:32` | `user_id`＋`scope_type`/`scope_id` | `card_code`・`card_number`・`display_name`・`qr_secret` | ID | `membership/PlatformCardTestFixture.java:24` |
| ケアリンク | `family/entity/UserCareLinkEntity.java:35` | 利用者 2 人 | `care_category`・`invited_by`・`created_by` | ID | `family/CareLinkInvitationScopeContractIT.java:103-145` |
| 活動記録 | `activity/entity/ActivityResultEntity.java:32` | `scope_type`＋`scope_id` | `title`・`activity_date`。公開は `visibility=PUBLIC`＋公開スコープ | ID | `activity/ActivityScopeContentCapIT.java:89` |
| チームフレンド | `social/entity/TeamFriendFolderEntity.java:36`、`TeamFriendEntity.java:46`（`team_a_id < team_b_id`）、`FriendContentForwardEntity.java:52` | `owner_team_id`／2 チーム | **`MANAGE_FRIEND_TEAMS` の seed**（資源を引く前に判定。`TeamFriendFolderService.java:336`） | ID | `social/FriendContentForwardExistenceOracleContractIT.java:120-142,351-362` |
| チーム↔組織 | `team/entity/TeamOrgMembershipEntity.java:42`、`TeamOrgAffiliationRestrictionEntity.java:45`（UUID） | チーム＋組織 | **`MANAGE_ORG_AFFILIATION` の seed** | ID・UUID | `support/test/TeamOrgFixtureHelper.java:46` |
| 招待再発行依頼 | `auth/entity/RegistrationPendingInviteEntity.java:34`（UUID） | `scope_type`＋`scope_id` | `user_id`(unique)・`token_hash`・`status=REISSUE_REQUESTED`、依頼者 ACTIVE | UUID | native INSERT |
| ダイジェスト | `digest/entity/TimelineDigestEntity.java:33` | スコープ | `status=GENERATED` | ID | `digest/DigestScopeContractIT.java:604` |
| 代理入力同意 | `proxy/entity/ProxyInputConsentEntity.java:36` | 組織 | `approved_at` NULL、**`PROXY_CONSENT_APPROVE` の seed** | ID | `parking/AbstractParkingApplicationVisibilityContractIT.java:629-643` |

### 5.3 全種別に効く前提

1. **権限の seed**（§2.5）。
2. **機能キー**: 掲示板・チャット・予定・ブログ・タイムライン・アンケート・ダイジェスト・確認通知には `@RequireFeature` もモジュール判定も無い。巡回はすでに `enableFeatureKeys` で `@RequireFeature` のキーを有効にしている。
3. **`lifecycle_status`**: 掲示板・予定の閲覧、公開ページの判定は ACTIVE を要求する（`team/repository/TeamRepository.java:395-399`）。巡回のチーム・組織の INSERT は `lifecycle_status` を書いていない。同じく省略する `TeamOrgFixtureHelper.insertTeam` を使う `PublicScopeContentAccessMatrixIT` が 2xx を得ているので ACTIVE が入るとみる（**未確認**: 試験スキーマの既定値の出所）。
4. **主キー**: `BaseEntity` は Long IDENTITY（`common/BaseEntity.java:23`）、`UuidV7Entity` は `@PrePersist` で UUID。native INSERT で UUID を入れるなら `UUID_TO_BIN(UUID())` など。
5. **後始末**: 親の ID しか持たない子の表（`bulletin_replies`・`bulletin_attachments`・`chat_messages`・`schedule_comments`・`schedule_delegations`・`member_profiles`・`survey_questions` など）や、`owner_user_id`・`owner_team_id`・`care_recipient_user_id` のように列名が違う表は、スコープ列で選ぶ後始末から漏れる。資源隊は**作った行を隔離隊の `PatrolSandbox#recordRow`／`registerOwned` に必ず記録する**（§6）。
6. **書き込みの本文**: 巡回の出し手は既定で `{}` を送る。正常対照を 2xx にするには資源のほかに最小の本文が要る（B4・T6 は §4。ほかは**未調査**）。

### 5.4 公開ページ × 非公開の試験テナント（物見隊 §B.2 の 10 行）

| 対象 | 列 | 値 | 根拠 |
|---|---|---|---|
| チーム | `teams.visibility` | `'PUBLIC'` | `team/entity/TeamEntity.java:239-244`、`TeamRepository.java:395-399` |
| 組織 | `organizations.visibility` | `'PUBLIC'` | `organization/entity/OrganizationEntity.java:222-225`、`OrganizationRepository.java:433-454` |
| 両方 | `lifecycle_status`・`archived_at` | `'ACTIVE'`・NULL | 同上 |
| 公開タイムライン | `timeline_posts_public` | TRUE（未確認: FALSE のとき 404 か空の 200 か） | `TeamEntity.java:219`、`OrganizationEntity.java:189` |
| 利用者 | `users.public_profile_enabled` | TRUE | `auth/entity/UserEntity.java:298`、`publicview/service/PublicUserProfileQueryService.java:52-87` |

巡回は A・B・C を非公開にして「公開範囲による素通し」を違反に混ぜない設計（`AuthzMatrixPatrolBase` の `Fixture` の Javadoc）。A を公開に変えると全行の意味が変わるので、**公開ページの行専用に公開テナント D を足し、PUBLIC 区分の行だけ D の値で URL を作る**形を勧める（設計判断・未決）。手本は `PublicScopeContentAccessMatrixIT.java:170-240`、`TeamOrgFixtureHelper.java:19,32`（最初から PUBLIC で作る）。

### 5.5 既存の試験補助

| 補助 | 場所 | 作れるもの |
|---|---|---|
| `MembershipTestHelper` | `support/test/MembershipTestHelper.java` | `:47` 利用者、`:93` 在籍（MEMBER/SUPPORTER）、`:137` 権限ロール（ADMIN/DEPUTY_ADMIN/GUEST。MEMBER/SUPPORTER は拒否）、`:175` チームの DEPUTY への権限グループ付与、`:203` 組織版 |
| `RoleSeedSupport` | `support/test/RoleSeedSupport.java:37,48` | 正準の `roles` 行 |
| ロールへの権限付与 | `social/FriendContentForwardExistenceOracleContractIT.java:381-414` | `role_permissions(is_default=1)` |
| `ScopeContentFixture` | `support/test/scopecontent/ScopeContentFixture.java:55,94` | ADMIN/DEPUTY/MEMBER/SUPPORTER/GUEST/他テナント/SYSTEM_ADMIN の利用者一式、`setTeamVisibility` |
| `TeamOrgFixtureHelper` | `support/test/TeamOrgFixtureHelper.java:19,32,46` | 公開チーム・公開組織・加盟 |
| `N1SeedSupport` | `support/test/N1SeedSupport.java:26-158` | 利用者・チーム・組織・在籍・ロール・モジュール・掲示板スレッド |
| `FeatureFlagTestSupport` | `support/test/FeatureFlagTestSupport.java:67,87` | 機能キーとキャッシュの消去（巡回が使用中） |
| 各ドメインの `*ScopeContentAccessMatrixIT` | `support/test/scopecontent/`（約 50 本） | ドメインごとの資源の作り方の前例（個々は未精読） |

---

## 6. 資源隊と主体隊の受け渡し契約

### 6.1 前提: 隔離隊が入れている拡張点（作業中のブランチ `feature/cmp-261216-0851-patrol-stage2-isolation` を読んだ時点。未マージで変わりうる）

| 拡張点 | 場所 | 役割 |
|---|---|---|
| `PatrolIds`（新規） | `common/authzpatrol/PatrolIds.java` | 系列ごとの ID の帯の払い出し `allocate(series, dbMax, floor, width)` と slug の払い出し。JVM 内で巻き戻らない |
| `PatrolSandbox`（新規） | `PatrolSandbox.java` | 組ごとの作った行の台帳と後始末。`recordUser/Team/Org`、**`registerOwned(table, where)`**（`{users}` `{teams}` `{orgs}` を置換）、**`recordRow(table, idColumn, id)`**、`registerEphemeral`、`guarded`、`cleanup`（残れば例外） |
| `PatrolScope`（新規） | `PatrolScope.java` | 巡回の持ち物（利用者・チーム・組織の ID 集合）と、表の列から持ち物を選ぶ条件 |
| `PatrolStateGuard`（新規） | `PatrolStateGuard.java` | 書き込みの前後で記録済みの行を比べ、変われば復元（AC-5 `WRITE_STATE_CHANGED`） |
| `PatrolWritePolicy`（新規） | `PatrolWritePolicy.java` | 書き込みの許可リスト。`Contract(method, path, subject, purpose, body, expectedStatus)`、`Builder#withControl`・`withContract` |
| `PatrolEngine` の追加 | `PatrolEngine.java` | `Client#call(…, String body)` の既定メソッド、`WriteGuard`、`Purpose`（DENIED_EXPECTED/CONTROL/CONTRACT）、`requireWriteAllowed` |
| `AuthzMatrixPatrolBase` の組の準備 | `ensureFixture`・`buildFixture`・`discardShard`・`createFixture`・`runFresh`・`runOn`・`cleanupFixtures` | 採番・準備・後始末・状態比較の配線 |
| **資源隊の編集点** | `AuthzMatrixPatrolBase#createResources(Fixture f, PatrolSandbox sb)`（既定は空。`createFixture` の末尾、トランザクション内で呼ばれる） | 実在資源を作って `sb` に記録する |
| **主体隊・資源隊の編集点** | `AuthzMatrixPatrolBase#writePolicy()`（既定 `denyOnly()`。`runOn` の中、試験データを作った**後**に呼ばれる） | 正常対照・個別契約の書き込み |

### 6.2 ファイル・メソッドの割り当て

原則: **共有ファイルの中の既存メソッドを両隊が同時に書き換えない**。各隊は自分の新規ファイルに中身を置き、共有ファイルには「1 か所の呼び出し」だけを足す。隔離隊の所有部分（上表の新規 5 ファイル、`PatrolEngine` の `WriteGuard`・`Purpose`・`requireWriteAllowed`・`call` 系、`AuthzMatrixPatrolBase` の組の準備・後始末・`runOn`・`ac1`/`ac5`/`ac13`）は両隊とも**編集しない**（直す必要が出たら隔離隊に依頼する）。

| 対象 | 資源隊 | 主体隊 |
|---|---|---|
| 新規ファイル | `PatrolResources.java`（資源の作成と台帳）、`PatrolResourceKind.java`（資源種別の列挙）、`PatrolResourceValues.java`（パス変数→実在値の表引き）、`PatrolResourceControls.java`（資源を要る書き込みの正常対照） | `PatrolPrincipals.java`（追加主体の作成と seed）、`PatrolPermissionSeed.java`（§2.5 の seed）、`PatrolPrincipalContracts.java`（B4・T6・T12 と委譲の個別契約） |
| `PatrolEngine.Subject` | 触らない | **所有**: `SUPPORTER`・`GUEST`・`DEPUTY_ADMIN`（権限なし）・`DEPUTY_ADMIN_DELEGATED`（行の権限名つき）を足す |
| `PatrolEngine#deniedSubjects` | 触らない | **所有**: 追加主体の期待（例: ADMIN 区分の行は SUPPORTER・GUEST・権限なし DEPUTY を拒否、ただし §1.2 の行と B 型の `is_default=1` 権限は除外） |
| `AuthzMatrixPatrolBase.Fixture#userOf` | 触らない | **所有**: 追加主体の分岐を足す（`default -> principals().userOf(s)` の 1 行で `PatrolPrincipals` へ委ねる）。`Fixture` の record の成分は**増やさない**（隔離隊の `createFixture` がコンストラクタを呼ぶため） |
| `AuthzMatrixPatrolBase#createFixture` | 触らない（`createResources` は既に呼ばれている） | `createResources(f, sb);` の**直前に 1 行** `createPrincipals(f, sb);` を足す（隔離隊と合意のうえ。隔離隊のマージ後に足す） |
| `AuthzMatrixPatrolBase#createResources` | **所有**: 中身は `PatrolResources.create(em, f, sb, principals())` を呼ぶ 1 行 | 触らない |
| `AuthzMatrixPatrolBase#createPrincipals`（新規メソッド） | 触らない | **所有**: `PatrolPermissionSeed.ensure(jdbc)` → `PatrolPrincipals.create(em, f, sb)`。seed は利用者の作成より前、`role-permissions` キャッシュを消す（§2.1） |
| `AuthzMatrixPatrolBase#writePolicy` | 中身を `PatrolResourceControls.register(b, resources())` と `PatrolPrincipalContracts.register(b, resources(), principals())` を順に呼ぶ形に**一度だけ**変える（先にマージする隊が入れる。後の隊は自分のファイルだけを編集） | 同左 |
| `RealUrls#value`（パス変数の値） | **所有**: スコープ変数・`userId` の判定の後、`lower.endsWith("id")` の既定値（`999999999`）の**前**に 1 か所 `resources().valueFor(row, name, prev, spec)` を差し込み、`Optional` が空なら従来どおり | 触らない |
| `MockMvcClient` | 触らない | 追加主体の認証は `userOf` 経由で既存の出し手がそのまま使える見込み（未確認: 出し手が主体からロールを組み立てる箇所が無いこと） |
| 例外台帳 `known_violations.tsv` | 資源を入れて新たに出た違反（`CHILD_EXISTENCE_HIDING` など） | 追加主体で新たに出た違反（T6 SUPPORTER など） |

競合を避ける順序: ①隔離隊のマージ → ②主体隊・資源隊が並列に自分の新規ファイルを書く → ③共有ファイルへの「1 か所の呼び出し」は小さな差分で、先にマージした隊の後に他方が main を取り込んで足す。`writePolicy()` の 2 段呼び出しは先にマージする隊が両方の呼び出しを入れ（他方のファイルが未作成なら空の `register` を持つ雛形を同じ差分で置く）、後の隊は自分のファイルの中身だけを変える。

### 6.3 資源隊が主体隊に渡すインタフェース（案）

```java
/** 組（shard）ごとに作った実在資源。createResources の中で作り、以後は読むだけ。 */
public interface PatrolResourceIds {
    /** 種別・テナントの実在資源の ID（数値は String に、UUID・token・slug もそのまま）。無ければ empty。 */
    Optional<String> id(PatrolResourceKind kind, PatrolEngine.Tenant tenant);

    /** 資源の作成者（作成者本人の経路の主体を選ぶため）。 */
    long authorOf(PatrolResourceKind kind, PatrolEngine.Tenant tenant);

    /** パス変数の値（RealUrls#value が呼ぶ）。資源変数でない、または作っていない種別なら empty。 */
    Optional<String> valueFor(PatrolRow row, String varName, String prevSegment, PatrolEngine.UrlSpec spec);

    /** 書き込みで消費される資源（削除・状態遷移）を、要求ごとに作り直すための口。状態の復元は隔離隊の WriteGuard が持つので、資源隊は作成だけを返す。 */
    String freshId(PatrolResourceKind kind, PatrolEngine.Tenant tenant);
}
```

- `Tenant.MISSING` は資源隊が「不在の子 ID」（`999999999`・不在 UUID・`azp-patrol`）を返す。存在秘匿（§3）の比較に使う。
- 主体隊が資源隊に渡すもの: `PatrolPrincipals#userOf(Subject)`（作成者を ADMIN 以外にしたい資源、例: 作成者本人の経路を試すアンケート・予定コメントのため）。資源隊は作成時に `principals()` を読むだけで、主体を作らない。
- 資源の作成は**主体の作成の後**（§6.2 の `createPrincipals` → `createResources` の順）。作成者を主体にする行のため。
- 作った行はすべて `sb.recordRow`／`sb.registerOwned` に記録する（記録しない行は後始末も状態比較も対象外になる＝`PatrolSandbox` の Javadoc）。権限の seed（マスタ）は記録しない（§2.5）。

---

## 7. 未確認として残したもの

1. 権限名の洗い出しは名前で解決する呼び出しグラフによる。リフレクション・イベント・`getObject()` 経由の判定は取りこぼしうる（§2.2）。一斉配信の SURVEY・BULLETIN・TODO チャネルの権限名（§1.2）。
2. 子資源の存在秘匿: 要否が未確認の 6 行（努力記録テンプレート設定 2・分割アップロード 3・フレンドのフォロー解除の相手チーム 1）、現状が未確認の 93 行（パスの権限判定が先に来るため自テナントのパスに他テナントの子 ID を渡したときの応答を見ていないもの）。正本どうしの食い違い 4 件（§3.6）は裁定待ち。
3. 書き込みの正常対照の最小本文（B4・T6・T12 以外）。
4. 巡回のチーム・組織 INSERT の `lifecycle_status` の実際の値、`timeline_posts_public=FALSE` のときの応答、`/surveys/{id}/thread` の掲示板スレッドを誰が作るか、`friends/follow/{targetTeamId}` に `follows` 行が要るか、チャットのファイルの `storage_acls` の照合値。
5. T12 の空本文と `{}` の差。`MockMvcClient` が追加主体をそのまま扱えるか。
6. 公開テナント D・`CHILD_EXISTENCE_HIDING` の別名・seed の番人・T6 の違反を例外台帳に載せるか修正後に入れるかは設計判断（未決）。
7. 順位から外した種別（§5.1 末尾）の Entity と前提。
