# 認可の機械巡回試験 第2段の実測（揺れ・未到達・委譲 0%）

> 戦役: CMP-261216-0851「認可の根治 第一陣」。第1段の説明は [`authz_matrix_patrol.md`](authz_matrix_patrol.md)。
> 本書は第2段（巡回の網羅を広げる段）に着手する前の**実測と記録だけ**の文書。製品コードと試験コードは変えていない。

## 実測の条件

| 項目 | 内容 |
|---|---|
| 日時 | 2026-12-17 16:21〜18:41（JST） |
| コミット | `c4d3630846`（`origin/main`。PR #5959 の時点） |
| 環境 | WSL2 Ubuntu 24.04、Docker、OpenJDK 21.0.13、22 コア・メモリ 23GB。巡回は Testcontainers の MySQL 8.0（実行ごとに新しいコンテナ） |
| 入口 | `node scripts/verification-run.mjs --source <WSL 内のクリーンな clone> --evidence-dir <新規の外部 dir> -- <command>`（検証コピーは固定 HEAD の `git archive`）。重い Gradle は `backend/scripts/gradle-turnstile.sh` 経由。`--no-daemon --no-build-cache cleanAuthzPatrolTest authzPatrolTest`。毎回別の Gradle プロセス・別のテスト JVM・別の MySQL コンテナ |
| 本線（20 回） | 全体 5 回（既定の順）、全体 5 回（クラスの実行順をランダム化。seed 1〜5）、shard 0 単独 5 回、shard 2 単独 5 回 |
| 追加の計装（3 回） | 同じ HEAD に「全要求の応答を `trace` 行として報告へ足す」だけの**使い捨て差分**を載せた別の clone（リポジトリには入れていない）で、全体 3 回（既定の順・順をランダム化 seed 7・CPU 22 本の空回しを掛けた負荷下）。未到達行の応答と、揺れない回の応答を見るための計装で、判定・要求の中身は変えていない |

実行順の変え方は、Gradle の init script（リポジトリ外）が `junit.jupiter.testclass.order.default=ClassOrderer$Random` と `junit.jupiter.execution.order.random.seed` を渡すだけ。実際に変わったことは JUnit の XML の開始時刻で確かめた（例: seed 2 は `s1 → s3 → 検出力試験 → s2 → s0`、seed 3 は `s3 → s2 → … → s0 → s1`、seed 7 は `s1 → s0 → … → s3 → s2`）。

## 0. 要約

| 項 | 結果 |
|---|---|
| A 揺れ | **再現しなかった**。本線 20 回・追加 3 回（計 23 回）で、`/teams/{slug}/modules` と `/organizations/{slug}/modules` は毎回 `EXISTENCE_HIDING`（実在=403 COMMON_002 / 不在=404 COMMON_005）。全体を回した 13 回の違反集合は 58 件で完全一致、要求数も毎回 1998 件（shard 別 487／517／569／425）で同じ。原因の特定には至らず、仮説をここまで絞った（§A.4）。**別件**: この HEAD は台帳より 1 件多く、shard 2 が常に赤（§A.5） |
| B 未到達 | 正常対照が 2xx にならなかった GET は 67 行（URL を作れなかった行は 0）。上位は「資源 ID を存在しない固定値で叩いて 404」37 行、「公開ページが非公開の試験テナントに当たって 404」10 行 |
| B 到達率 | 分母＝分類台帳上の正常対照対象 GET 全件 226 行。成立 159 行（70.4%）。区分別は ADMIN 80.0%、SELF 86.8%、SCOPE_MEMBER 58.1%、PUBLIC 44.4%、DELEGATED 0.0%。**第1段の公表値と同じ**（URL を作れない行が 0 なので、分母の定義を変えても動かない） |
| C 委譲 0% | 6 行のうち 3 行は**試験 DB の権限表（`permissions`・`role_permissions`）が空**で、ADMIN でも権限判定が必ず偽になる（403 COMMON_002）。残り 3 行は資源 ID が存在しない（404）。DELEGATED 61 行のうち 55 行は書き込みで、第1段には書き込みの正常対照が無い |
| D 時間 | Gradle 全体は 4〜5.5 分（コンパイル込みの初回は 10 分 40 秒）、巡回本体は 4 shard 合計で約 45〜56 秒。差の大半は Spring コンテキストと MySQL の起動（約 3 分） |

## A. modules の揺れ

### A.1 対象の 2 行

`backend/src/test/resources/authz_patrol/known_violations.tsv` の次の 2 行。

| メソッド・パス | 主体・不変条件 | 属する shard（`PatrolShards`: `method\tpath` の CRC32 % 4） |
|---|---|---|
| `GET /api/v1/teams/{slug}/modules` | `CROSS_TENANT_ADMIN` / `EXISTENCE_HIDING` | shard 0 |
| `GET /api/v1/organizations/{slug}/modules` | `CROSS_TENANT_ADMIN` / `EXISTENCE_HIDING` | shard 2 |

2 行は別の shard にある。

### A.2 実測（本線 20 回）

| 条件 | 回数 | Gradle 全体 | 違反件数 | 要求数（s0／s1／s2／s3） | modules 2 行の応答（実在 / 不在） |
|---|---|---|---|---|---|
| 全体・既定の順 | 5 | 301〜322 秒（初回は 640 秒） | 58（5 回とも同じ集合） | 487／517／569／425（同じ） | 403 COMMON_002 / 404 COMMON_005（毎回） |
| 全体・クラス順ランダム（seed 1〜5） | 5 | 263〜295 秒 | 58（同じ集合） | 同じ | 同じ |
| shard 0 単独 | 5 | 241〜270 秒 | 13（同じ集合） | 487 | `/teams/{slug}/modules` が毎回出る |
| shard 2 単独 | 5 | 238〜263 秒 | 20（同じ集合） | 569 | `/organizations/{slug}/modules` が毎回出る |
| 追加: 全体・既定の順（計装あり） | 1 | 9 分 30 秒（コンパイル込み） | 58 | 同じ | 同じ |
| 追加: 全体・seed 7（計装あり） | 1 | 318 秒 | 58 | 同じ | 同じ |
| 追加: 全体・CPU 22 本の負荷下（計装あり） | 1 | 28 分 2 秒（巡回本体は 1 shard 88〜138 秒） | 58 | 同じ | 同じ |

揺れた回は 1 回も無かった。単独の shard 0 は台帳と一致して緑（`BUILD SUCCESSFUL`）、shard 2 は §A.5 の 1 件で赤。

揺れない回の応答（追加の計装で取得。URL・応答・ハンドラ）:

| 要求 | 応答 |
|---|---|
| `CROSS_TENANT_ADMIN` が実在チームを要求（`/teams/azp0-ta-<6 桁>/modules`） | 403 COMMON_002（`TeamModuleController#getTeamModules`。在籍の門 `ScopeContentAccessGate#checkScopeContentAccess` が拒否） |
| 同じ主体が存在しない slug を要求（`/teams/azp-no-such-slug/modules`） | 404 COMMON_005「リソースが見つかりません」（同じハンドラ） |
| 組織側（`/organizations/azp2-oa-<6 桁>/modules` と `…/azp-no-such-slug/modules`） | 403 COMMON_002 / 404 COMMON_005（`OrganizationModuleController#getOrganizationModules`） |
| 正常対照（ADMIN） | 200 |
| 種別取り違え（チーム C の slug を組織 C の ADMIN が要求。組織側は逆） | 403 COMMON_002 |

### A.3 割れ方の仕組み（揺れとは別に、毎回起きている構造）

存在しない slug は引数の束縛（`ScopeSlugResolution#resolve` が `ResponseStatusException(404)` を投げ、`GlobalExceptionHandler` が 404 COMMON_005 にする）で止まり、認可の判定（403 COMMON_002）に届かない。実在する slug は束縛を通って門で 403 になる。2 つの応答は status・error.code・message が割れるので `EXISTENCE_HIDING` になる。判定は `PatrolEngine#sameResponse`（`PatrolEngine.java:374`）が status・error.code・message の完全一致で見る。slug を受ける他の行（`/teams/{slug}`・`/teams/{slug}/members` など）も同じ型で、台帳に並んでいる。

### A.4 仮説の白黒

| 仮説 | 結果と根拠 |
|---|---|
| 試験データの ID を「DB の最大 ID + 1000 + shard×10」で決める（`AuthzMatrixPatrolBase.java:188`）ことによる使い回し・衝突 | **この環境では起きない**。新しい MySQL では最大 ID が 0 なので、shard 0〜3 のチーム A の ID は 1001／1011／1021／1031、利用者は 926300001／…101／…201／…301 に固定される（追加の計装の `fixture` 行）。shard ごとに範囲が離れており、クラス実行順を変えた 6 回（うち 5 回は shard の並びが既定と違い、shard 2 が shard 0 より先の回を含む）でも結果は同じ。slug の乱数部（`UUID` の先頭 6 桁）は毎回違うが結果は変わらない。同じ DB を共有する別の試験や、同じ DB を向く別 JVM が同時に走る構成は未検証 |
| 組単位の結果キャッシュ（`RUNS`、`AuthzMatrixPatrolBase.java:121・314・344`） | **揺れの原因になりえない**。`RUNS` は JVM の static で、1 クラス（shard）につき 1 回だけ巡回して保持する。実行をまたがない（毎回新しい JVM）ので、回をまたいだ揺れには関与しない |
| 他の試験の残り行・キャッシュ | **この構成では検証できない**（`authzPatrolTest` は巡回のクラスだけを走らせる）。ただし 1 JVM 内で 4 shard が同じコンテキストを共有する構成のクラス順は 6 通りで試し、揺れなし。試験 DB は Flyway の履歴表が無く（スキーマは Flyway ではなく JPA の生成と見られる）、`roles` は試験データ作成後に 2 行、`permissions`・`role_permissions` は 0 行（§C）で、他の試験が置く行が無い |
| 負荷・タイミング | **揺れなし**。CPU 22 本を空回しさせた回は巡回が 7〜10 倍遅くなった（1 shard 88〜138 秒）が、違反集合は同じ |
| 日付・乱数 | 日付パラメータ（`LocalDate.now()`、`AuthzMatrixPatrolBase.java` の URL 生成）と slug の乱数部が回ごとに変わる点は確認したが、modules の 2 行は日付パラメータを持たず、slug は応答に影響しない |

結論: **揺れは再現せず、原因は特定できていない**（23 回中 0 回）。絞れたのは「同じコミット・WSL・新しい MySQL・単独の巡回の範囲では、modules の 2 行は決定的」という点まで。別の条件で見えた揺れだったなら、次のどれかが残る。

1. 観測時の HEAD が違った（台帳を作った `d4a0bfe52d`（12-16 05:28）より後に、巡回の対象の応答が変わる変更が入っている。実際に §A.5 の 1 件がそれ）。
2. 同じ DB を複数の JVM が同時に使う構成（本実測では起きない）。
3. 実行環境の違い（Windows 側 Docker・CI の runner など）。

次に揺れが見えたら、その回の `report-shard*.tsv`（`violation` 行の実在/不在の応答）と HEAD を残すこと。

### A.5 別件: この HEAD は台帳より違反が 1 件多い

追加で出る違反は 1 件。`GET /api/v1/teams/{teamId}/members/{memberId}/action-memos`（`CROSS_TENANT_ADMIN`・`EXISTENCE_HIDING`、shard 2）。応答は実在=403 COMMON_002 / 不在=403 ACTION_MEMO_024 で、全本線 15 回（shard 2 を含む回）と追加 3 回で毎回出る。台帳（`known_violations.tsv`、57 行）に無いので、**shard 2 の `AC-6`・`AC-11` が赤**。台帳作成（12-16 05:28）より後の `819c1b3723`（12-16 17:22「判定前の取得を直す」）が行動メモの Controller・Service を変えている。台帳に載せるか、製品を直すかの判断が要る（本書では触れていない）。

また `authz_matrix_patrol.md` の「初回の実測」の数値（違反 47 件、入力生成不能 71 件、要求 1957 件、分類台帳 624 行）は古い。今回は違反 58 件、要求 1998 件、巡回した行 625 行、入力生成不能（正常対照が 2xx にならなかった行）67 件。

## B. 未到達行

### B.1 到達率の取り直し

定義: **分母＝分類台帳（`authz_scope_in_classification.tsv`）上の正常対照対象の GET 全件**（運営専用 `SYSTEM_ADMIN:` の 3 行と `UNDETERMINED` の 5 行は正常対照を持たないので除く。URL を作れなかった行も分母に含める）。URL を作れなかった行（`rowsUnmapped`）は全 shard で **0**。

| 区分 | 分母（GET） | 成立 | 到達率 | 第1段の公表値 | 正常対照が 2xx にならなかった行 |
|---|---|---|---|---|---|
| ADMIN | 40 | 32 | 80.0% | （80.0%） | 8 |
| SELF | 91 | 79 | 86.8% | （86.8%） | 12 |
| SCOPE_MEMBER | 62 | 36 | 58.1% | 58% | 26 |
| PUBLIC | 27 | 12 | 44.4% | 44% | 15 |
| DELEGATED | 6 | 0 | 0.0% | 0% | 6 |
| 計 | 226 | 159 | 70.4% | | 67 |

入力生成不能 67 件も第1段の公表値と同じ。分母の定義を「URL を作れない行を含める」に直しても、作れない行が 0 のため数値は動かない。なお、この「正常対照が 2xx にならなかった」行は「404・403 などで認可の判定に届いたか分からない」ものを含み、`PatrolEngine#kindOf` は期待したハンドラが処理した 404 を「認可拒否」に数える（`PatrolEngine.java:387`）ので、集計の応答分類では拒否に混ざる。到達率が上がるまで、これらの行の拒否の緑は認可の判定に届いた証拠にならない。

応答の分類（全 1998 要求）: 成功 175、認可拒否 1397、入力不正 419、5xx 7、ハンドラ未解決 0、機能ゲート拒否 0。書き込み 1138 件、書き込みで叩けなかった行 16 行。

### B.2 理由別の件数

| 理由 | 件数 | ADMIN | SELF | SCOPE_MEMBER | PUBLIC | DELEGATED |
|---|---|---|---|---|---|---|
| 資源 ID を存在しない固定値（`999999999`・`azp-patrol`）で叩いて 404。実在する資源を作っていない（`RESOURCE_LOOKUP`） | **37** | 4 | 7 | 18 | 5 | 3 |
| 公開ページが**非公開の**試験テナント（チーム `MEMBERS_AND_ABOVE`・組織 `PRIVATE`）に当たって 404（PUBLIC_001／007／013、TEAM_001） | **10** | | | | 10 | |
| スコープ変数の値の形が合わない疑い（数値 ID を渡したが slug しか受けない）で 404 TEAM_001／ORG_001 | 5 | 2 | | 3 | | |
| 必須クエリ・列挙値の不足による 400／422 | 5 | 1 | 3 | 1 | | |
| 機能・関係の前提状態（機能無効の 409、組織が受付していない 403、保護者リンクが無い 403） | 3 | | | 3 | | |
| 権限表が空で権限判定が偽になる 403（§C） | 3 | | | | | 3 |
| その他の 404（データエクスポート未実行 2、権限名が見つからない 1） | 3 | 1 | 2 | | | |
| 5xx（`GET /bulletin/reactions/summary`。ADMIN でも 500。台帳に既出） | 1 | | | 1 | | |
| 計 | 67 | 8 | 12 | 26 | 15 | 6 |

件数の上位は「資源 ID の不在」37 件（55%）と「公開ページ×非公開テナント」10 件。

「資源 ID の不在」37 行の資源の種類（件数）: スケジュール 4、チャット 5（チャンネル・メッセージ・ファイル）、掲示板 4（スレッド・返信の添付・カテゴリ）、アンケート 4、ブログ 4（記事・プレビュー・利用者別）、チームメンバー 3、会員証 2、活動記録 2、公開投稿 2、公開ブログのコメント 1、TODO 1、タイムライン 1、クイックメモ（`quick-memos`）1、招待トークン 1、ケアリンク 1、コンテンツゲート 1。

### B.3 「値の形が合わない」5 行（生成側の問題と確かめたもの）

| 行 | 根拠 |
|---|---|
| `GET /api/v1/admin/teams/{teamId}/public-settings`、`/admin/organizations/{organizationId}/public-settings` | パス変数の名前は `teamId` だが実体は slug（`AdminPublicSettingsController.java:48` の `@PathVariable("teamId") String slug`、`@teamService.resolveTeamId(#slug)`）。巡回は名前から数値 ID（1011 など）を入れるので 404 TEAM_001／ORG_001 |
| `GET /{scopeType}/{scopeId}/surveys`、`/surveys/stats`、`/surveys/{surveyId}` | `SurveyController#resolveScopeId`（`teamService.resolveTeamId(scopeId)`）は slug 専用。巡回の `{scopeId}`（種類が変数のパス）は常に数値 ID（`AuthzMatrixPatrolBase#value`、`scopeId(spec.generic(), spec, false)`）なので 404 TEAM_001 |

この 5 行は資源を作らなくても、URL の作り方を直すだけで正常対照が通る見込み（確認は未実施）。

### B.4 未到達 67 行の一覧

`method` はすべて GET。応答は正常対照（ADMIN）の `status code`。

**ADMIN（8）**

| パス | 応答 | 理由 |
|---|---|---|
| `/admin/member-permissions` | 404 ROLE_007 | その他（権限名が見つからない。スコープ指定は付く） |
| `/admin/organizations/{organizationId}/public-settings` | 404 ORG_001 | 値の形（slug） |
| `/admin/teams/{teamId}/public-settings` | 404 TEAM_001 | 値の形（slug） |
| `/member-cards/{id}` | 404 MEMBERSHIP_001 | 資源 ID 不在 |
| `/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown` | 404 SCHEDULE_001 | 資源 ID 不在 |
| `/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown/export` | 404 SCHEDULE_001 | 資源 ID 不在 |
| `/schedules/{scheduleId}/delegations` | 404 SCHEDULE_001 | 資源 ID 不在 |
| `/teams/{slug}/visibility-change-preview` | 400 COMMON_001 | 必須クエリ（`visibility` の列挙値に `azp-patrol` を渡している） |

**SELF（12）**

| パス | 応答 | 理由 |
|---|---|---|
| `/account/data-export/download`、`/account/data-export/status` | 404 GDPR_003 | その他（エクスポート未実行） |
| `/content-gates/check` | 404 PAYMENT_015 | 資源 ID 不在 |
| `/dashboard/weather` | 422 | 必須（郵便番号の設定） |
| `/invite/{token}` | 404 ROLE_002 | 資源（招待トークン）不在 |
| `/member-cards/{id}/qr` | 404 MEMBERSHIP_001 | 資源 ID 不在 |
| `/quick-memos/{id}` | 403 COMMON_002 | 資源 ID 不在（持ち主不一致の 403） |
| `/search/suggestions` | 400 SEARCH_001 | 必須クエリ |
| `/teams/{teamId}/care-overrides/{careLinkId}` | 404 FAMILY_025 | 資源 ID 不在 |
| `/todos/{id}` | 404 TODO_010 | 資源 ID 不在 |
| `/users/me/blog/posts/{id}` | 404 CMS_001 | 資源 ID 不在 |
| `/users/me/oauth/link/{provider}/auth-url` | 400 AUTH_028 | 列挙値（プロバイダー名） |

**SCOPE_MEMBER（26）**

| パス | 応答 | 理由 |
|---|---|---|
| `/activities/{id}` | 404 ACTIVITY_001 | 資源 ID 不在 |
| `/bulletin/reactions/summary` | 500 COMMON_999 | 5xx（台帳に既出） |
| `/bulletin/replies/{replyId}/attachments` | 404 BULLETIN_025 | 資源 ID 不在 |
| `/bulletin/threads/{threadId}`、`/bulletin/threads/{threadId}/attachments` | 404 BULLETIN_002 | 資源 ID 不在 |
| `/chat/channels/{channelId}/messages`、`…/messages/search`、`…/threads` | 404 CHAT_001 | 資源 ID 不在 |
| `/chat/files/{fileKey}/download-url` | 404 STORAGE_005 | 資源（ファイル）不在 |
| `/chat/messages/{messageId}/thread` | 404 CHAT_002 | 資源 ID 不在 |
| `/me/guardianship/children/{childUserId}/announcements` | 403 MEMBERSHIP_BILLING_005 | 前提状態（保護者リンク無し） |
| `/organizations/{slug}/team-application-form` | 403 TEAM_064 | 前提状態（組織が加盟申請を受けない） |
| `/organizations/{slug}/team-groups` | 409 ORG_067 | 前提状態（チームグループ機能が無効） |
| `/schedules/{scheduleId}/stats` | 404 SCHEDULE_001 | 資源 ID 不在 |
| `/search` | 400 SEARCH_001 | 必須クエリ |
| `/surveys/{surveyId}/results`、`/surveys/{surveyId}/thread` | 404 SURVEY_001／本文なし | 資源 ID 不在 |
| `/team/members`、`/team/members/lookup` | 404 MEMBER_001 | 資源 ID 不在（`teamPageId` クエリ） |
| `/team/members/{id}` | 404 MEMBER_003 | 資源 ID 不在 |
| `/timeline/posts/{id}/replies` | 404 TIMELINE_001 | 資源 ID 不在 |
| `/users/{userId}/blog/posts/{slug}` | 404 CMS_001 | 資源 ID 不在 |
| `/{scopeType}/{scopeId}/bulletin/categories/{categoryId}` | 404 BULLETIN_001 | 資源 ID 不在 |
| `/{scopeType}/{scopeId}/surveys`、`…/surveys/stats`、`…/surveys/{surveyId}` | 404 TEAM_001 | 値の形（slug） |

**PUBLIC（15）**

| パス | 応答 | 理由 |
|---|---|---|
| `/public/organizations/{slug}`、`…/activities`、`…/posts`、`…/timeline-posts` | 404 PUBLIC_001 | 非公開の試験テナント |
| `/public/teams/{slug}` | 404 TEAM_001 | 非公開の試験テナント |
| `/public/teams/{teamId}/activities` | 404 PUBLIC_013 | 非公開の試験テナント |
| `/public/teams/{teamId}/posts`、`…/timeline-posts` | 404 PUBLIC_001 | 非公開の試験テナント |
| `/public/users/{userId}`、`/public/users/{userId}/posts` | 404 PUBLIC_007 | 利用者プロフィールが非公開 |
| `/public/activities/{id}` | 404 PUBLIC_013 | 資源 ID 不在 |
| `/public/blog-posts/preview/{token}` | 404 CMS_001 | 資源（トークン）不在 |
| `/public/blog-posts/{postId}/comments` | 404 PUBLIC_008 | 資源 ID 不在 |
| `/public/organizations/{slug}/posts/{postId}`、`/public/teams/{teamId}/posts/{postId}` | 404 PUBLIC_001 | 資源 ID 不在（かつ非公開テナント） |

**DELEGATED（6）** は §C。

## C. DELEGATED 0% の原因

DELEGATED の GET 6 行の正常対照（ADMIN）の応答と理由。

| 行 | 応答 | 理由 |
|---|---|---|
| `GET /api/v1/teams/{id}/friend-forward-exports` | 403 COMMON_002 | `FriendContentForwardService#listExportedPosts` が `checkPermission(…, "MANAGE_FRIEND_TEAMS")`（`FriendContentForwardService.java:372`）。権限判定は `RoleService#resolveEffectivePermissions`（`RoleService.java:874`）が `role_permissions` と権限グループから権限名を集めて照合するが、**試験 DB の `permissions`・`role_permissions` は 0 行**（下記）なので ADMIN でも偽 |
| `GET /api/v1/teams/{teamId}/friends/incoming` | 403 COMMON_002 | `TeamFriendIncomingFollowFacade#getIncomingFollows` が同じ権限名を `checkPermission`（`TeamFriendIncomingFollowFacade.java:26`）。同上 |
| `GET /api/v1/teams/{teamId}/friends/pending` | 403 COMMON_002 | `TeamFriendPendingFollowFacade` が同じ権限名を `checkPermission`。同上 |
| `GET /api/v1/blog/posts/{id}/edit-source` | 404 CMS_001 | 記事 ID に `999999999`。実在する記事を作っていない |
| `GET /api/v1/surveys/{surveyId}/results/team-breakdown` | 404 SURVEY_001 | アンケート ID に `999999999`。同上 |
| `GET /api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/respondents` | 404 SURVEY_001 | 同上（`/teams/1031/surveys/999999999/respondents`） |

**試験 DB の権限表が空であることの実測**: 追加の計装の run（`p2`）の MySQL コンテナへ巡回中に問い合わせた結果、`roles` は巡回が作る 2 行（ADMIN・MEMBER）、`permissions` と `role_permissions` は **0 行**、`flyway_schema_history` は存在しない（スキーマは Hibernate が作り、seed を流さない）。本番は Flyway の `V9.071__add_manage_friend_teams_permission.sql` が ADMIN へ `MANAGE_FRIEND_TEAMS`（`is_default=1`）を付与する。つまり DELEGATED の GET が通らない主因は巡回の主体の作り方ではなく、**権限マスタを入れていない試験 DB** であり、権限名で判定する行はこの DB では ADMIN でも通らない。ロールだけで判定する行は通る。他の区分にも権限名で判定する行があれば同じ理由で通らないはずだが、本書では洗っていない（未調査）。

**DELEGATED 61 行の書き込みの内訳**: GET 6 行、書き込み 55 行（POST 27、DELETE 14、PATCH 9、PUT 5）。第1段は書き込みの正常対照を持たない（拒否が期待される主体でだけ叩く）ので、書き込み 55 行は到達率の分母にも入らない。55 行のスコープの取得元は RESOURCE_LOOKUP 30、PATH 19、BODY 6。判定方法は CODE_READ 42、MAP 19。

## D. 所要時間

Gradle 全体の時間（`BUILD … in`）と、巡回本体（4 shard の `meta millis` の合計）。

| 条件 | 回数 | Gradle 全体 | 巡回本体 | 備考 |
|---|---|---|---|---|
| 全体・既定の順 | 5 | 301〜322 秒（初回 640 秒） | 50.9〜56.4 秒（中央 53.8） | 初回は Java・Kotlin のコンパイルを含む（14 タスク実行） |
| 全体・順ランダム | 5 | 263〜295 秒（中央 280） | 44.7〜53.8 秒（中央 50.1） | |
| shard 0 単独 | 5 | 241〜270 秒（中央 257） | 13.7〜17.9 秒 | |
| shard 2 単独 | 5 | 238〜263 秒（中央 249） | 15.2〜20.8 秒 | |
| 追加: 全体・負荷下 | 1 | 28 分 2 秒 | 4 shard 合計 431 秒 | CPU 22 本の空回し |

内訳の目安: Spring コンテキストと MySQL コンテナの起動に約 3 分（順ランダムの 1 回目で、最初の試験の開始から最初の shard の開始まで 2 分 59 秒）。巡回本体は 1 shard あたり約 9〜20 秒（全体の中でばらつく）。残りは Gradle の起動と設定。第1段の記録（Gradle 全体 4 分 8 秒〜7 分 12 秒、巡回本体 約 35 秒、要求 1957 件）に比べ、要求が 1998 件に増えて巡回本体が 1.4 倍程度になった。

重い Gradle の同時実行は turnstile が直列にしており、本実測の「全体」の回は互いに重ならなかった。ただし、同じ時間帯に他の担当の検証用 MySQL コンテナが走っていたことがある（時間への影響は未分離）。

## E. 後始末の記録

| 対象 | 処置 |
|---|---|
| 検証コピー（`/var/tmp/mannschaft-verification-1000/run-*` のうち自分の 2 つ。本線 20 回分と追加 3 回分。コピー内で Gradle を回数分走らせた） | runner が終了時に撤去（receipt の `cleanup: removed`）。`--check` に自分の分は残っていない（残る要処置 8 件は別の担当の領域で、触っていない） |
| 検証コンテナ | Testcontainers の MySQL と Ryuk は各回の終了で自動撤去。自分の分の残りは無い |
| 負荷用のプロセス | 専用の systemd ユニットで起動し、負荷の回の終了で停止（`inactive` を確認） |
| WSL 側の作業物（clone 2 つ、init script、シナリオ、証跡 dir 2 つ） | 本書の数値を確定したので撤去 |

## 再現手順（第2段が使う）

```bash
# WSL。<clone> は WSL 内のクリーンな Git root（worktree の .git が Windows パスを指すと git が失敗するため clone を作る）
node scripts/verification-run.mjs --source <clone> --evidence-dir <新規の外部 dir> -- \
  bash -c 'cd backend && ./scripts/gradle-turnstile.sh ./gradlew --no-daemon --no-build-cache cleanAuthzPatrolTest authzPatrolTest'
# gradlew に実行権が付かないので、検証コピー内で chmod +x ./gradlew が要る
# 絶対パスを使う（verification-run の中の ~ は scratch）。Gradle の `-I` で init script を渡せばクラス順を変えられる
```
