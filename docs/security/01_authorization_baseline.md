# 01. 認可基盤（Authorization Baseline）

> **ステータス**: 🟢 設計確定・deny-by-default 実装済み
> **実装フェーズ**: Security Hardening Phase 1
> **最終更新**: 2026-06-12
> **関連ドキュメント**: [README](README.md), F01.2-04 セキュリティ運用, F03.5-04 セキュリティ運用, F19.1 公開ページ, F09.18 メール配信基盤

---

## 1. 概要

`SecurityConfig` の `SecurityFilterChain` における **既定の認可方針** を定義する。

**中心となる方針転換**: 旧来の `.anyRequest().permitAll()`（全許可フォールバック + JwtFilter/`@PreAuthorize` が個別防御）から、**`.anyRequest().authenticated()`（deny-by-default）** へ移行した。これにより「許可リストに無いエンドポイントは認証必須」が保証され、新規 Controller を追加した際に認可設定を忘れても無防備に公開されることがなくなる。

> 🟢 **実装済み（#1266・2026-06-02 点火）**: `SecurityConfig.java` の `anyRequest().authenticated()` 反転・`/api/v1/system-admin/**` 包括ルール・全 webhook 許可リスト・公開 GET の permitAll 登録が完了している。

### 解決した課題（根治済み）
- ~~現状フォールバックは「Controller 側の `@PreAuthorize` 漏れ = そのまま全世界公開」というフェイルオープン構造~~ → **deny-by-default 反転で解消**
- ~~`SecurityConfig.java:173-184` の TODO（system-admin 包括ルール未設定）が本番リスクとして残置~~ → **`/api/v1/system-admin/**` 包括ルール追加で解消**

---

## 2. 認可モデル（多層防御）

| 層 | 役割 | 例 |
|---|---|---|
| **SecurityFilterChain**（粗い境界） | パス単位で「公開 / 認証必須 / ロール必須」を決める | `/api/v1/public/**` は公開、`/api/v1/system-admin/**` は SYSTEM_ADMIN |
| **`@PreAuthorize` / Service 層**（細かい所有権） | リソースの所有権・テナント・メンバーシップを検証 | `@quickMemoAccessGuard.canAccess(...)`, `accessControlService.checkMembership(...)` |

SecurityFilterChain は「最低限のゲート」、所有権の最終判定は Service/`@PreAuthorize` が担う。**両方を必ず通す**（片方だけに依存しない）。

### BOLA / IDOR 防止（横断）
- テナント絞り込みは `AbstractTenantAwareRepository`（`findByIdAndOrganizationIdAndDeletedAtIsNull` 等）に統一
- 所有権検証は `AccessControlService`（`checkMembership` / ロール判定）に集約
- 公開 API のパスパターンは **`*`（1 階層厳格）** を使い、`/**`（再帰）を避ける（連番 ID 推測による横断アクセスの面を最小化。F19.1 §17.8 / F15.4 Phase 5 §4.2 と整合）

---

## 3. 公開エンドポイント許可リスト（permitAll）

`.authenticated()` 反転後も**認証不要**で到達できる必要があるエンドポイント。これ以外は全て認証必須。

### 3.0 公開根拠の引用規約 — `@IntentionallyPublic` は **matcher 式**を引用する（2026-07-30 改訂）

`permitAll` の EP には監査済マーカー `@IntentionallyPublic` を付与し、**根拠となる matcher 式（パス文字列）を注釈の属性に列挙する**。

```java
@IntentionallyPublic("/api/v1/public/stats")            // 単一
@IntentionallyPublic({                                   // 複数
        "/api/v1/public/teams/*/faqs",
        "/api/v1/public/organizations/*/faqs"
})
```

**なぜ行番号引用をやめたか（実測に基づく規約変更）:**

旧規約は `SecurityConfig.java:88 — requestMatchers(...)` のように **行番号**で permitAll 登録箇所を引用していた。しかし `SecurityConfig` に 1 行挿入されるだけで以降の引用がすべてずれる。2026-07-30 に全件突き合わせを実測した結果、**`@IntentionallyPublic` の行番号引用 35 件のうち 34 件が既に別の行を指していた**（唯一正しかったのは直前の PR で追加された 1 件のみ）。「なぜこの EP が公開されているのか」を追う唯一の手掛かりが、誰にも気づかれないまま嘘になっていた。

matcher 式は行挿入で腐らず、`SecurityConfig` を Ctrl+F すれば人間もすぐ辿れる。さらに文字列であるため**番人が機械的に突き合わせられる**。

**番人:** `IntentionallyPublicMatcherGuardTest`（`backend/src/test/java/com/mannschaft/app/common/architecture/`）が以下を機械検証する。

- 各 `@IntentionallyPublic` が matcher 式を宣言していること（空宣言は違反）
- 列挙された各パターンが `SecurityConfig` に**実在し、かつ permitAll されている**こと
- `@IntentionallyPublic` を持つファイルに行番号引用（`SecurityConfig.java:NNN`）が残っていないこと

引用が腐れば静かに嘘になるのではなく **ビルドが赤くなる**。CORS プリフライト（`OPTIONS "/**"`）は「公開の根拠」にならないため番人の permitAll 集合から除外している（`/**` を引用するだけで番人を通す抜け道を塞ぐため）。

> **注**: 公開してよいと判断した**理由の記述（Javadoc）は本体であり、引用形式の変更後も必ず残すこと。** 理由なき付与は「認可漏れの永久凍結」と区別がつかない。
>
> **追記（2026-08-05）**: 姉妹マーカー `@AuthorizedByPathConfig` も同じ行番号引用規約で腐っていた（実測 42 箇所全件が実物より一律 +31 行ずれ）。**matcher 式を `value()` 属性へ申告する規約へ移行済み**（対象 37 箇所・34 ファイル）。番人 `AuthorizedByPathConfigMatcherGuardTest` が新設され、申告された matcher が `SecurityConfig` に実在し、かつ `permitAll()` **ではない**こと（誤って permitAll へ「認可済み」と偽装付与する事故の検知が本丸）を機械検証する。`SecurityConfig` の走査ロジックは `SecurityConfigRules` へ共通化し `IntentionallyPublicMatcherGuardTest` と共有している。突き合わせの結果、対応する認可規則が存在しない・permitAll だった箇所は無かった。

### 3.1 インフラ・ドキュメント
| パターン | メソッド | 公開理由 |
|---|---|---|
| `/**` | OPTIONS | CORS プリフライト |
| `/swagger-ui/**`, `/swagger-ui.html`, `/v3/api-docs/**` | GET | API ドキュメント（本番では別途遮断推奨 → §7 未解決事項） |
| Actuator `HealthEndpoint` | GET | ヘルスチェック（匿名）。他の Actuator は SYSTEM_ADMIN 限定 |

### 3.2 認証フロー（未ログイン前提）
| パターン | 公開理由 |
|---|---|
| `/api/v1/auth/login`, `/register`, `/refresh` | ログイン前 |
| `/api/v1/auth/password-reset/**`, `/email-verification/**`, `/oauth/**` | ログイン前のメールリンク/OAuth |
| `/api/v1/parental-consent/approve`, `/reject` | 保護者がメールリンクから直接アクセス（F01.9） |

### 3.3 公開閲覧（F19.1 / F15.4 / F22.1・レート制限あり）
`/api/v1/public/**` の GET 群（teams/organizations の詳細・posts・events・timeline-posts・search・users・blog-posts comments、**市（F22.1）の `market/listings`・`market/listings/*`・`market/regions`・`market/summary`・`market/categories`**）、`/api/v1/organizations/*/teams/search`、`/api/v1/contact-invite/*`、SEO（`/sitemap.xml`・`/robots.txt`・`/sitemap-*.xml`）、i18n（`/api/i18n/**`）。

> **🔴 根治記録（2026-05-31）**: 市一覧ページが認証必須の `GET /api/v1/recruitment-categories` をジャンルフィルタ用に直叩きし、未ログインで 401 → FE が `/login` へ飛ばす重大バグが実機 E2E で発覚。公開ページは公開 API のみに依存させる原則に基づき `GET /api/v1/public/market/categories` を新設・permitAll 登録して根治（F22.1 02_api_design §3.6 / 04_security §1.6）。
> - 根治策: `GET /api/v1/public/market/categories` を新設し、SecurityFilterChain の permitAll リストに登録済み
> - 旧 `GET /api/v1/recruitment-categories` は認証必須のまま維持（廃止予定なし・既存ロジックを温存）
> - FE の市一覧ページは `/public/market/categories` を使用するよう修正済み
> POST/DELETE（コメント投稿・削除など）は **認証必須**（許可リストに入れず `.authenticated()` が制御）。

#### F06.4 公開活動記録（2026-07-29 追加）

チーム / 組織が対外的に活動実績を見せる機能であり、未ログインの閲覧（保護者候補・スポンサー・検索エンジン）が要件そのもの。SSR / SNS シェア用に以下 5 EP を permitAll する（`SecurityConfig.java` の `/api/v1/public/activities/*` 以下 5 行）。

| パターン | メソッド | コントローラ | 公開理由・ガード |
|---|---|---|---|
| `/api/v1/public/activities/*` | GET | `activity/ActivityPublicController#getPublicActivityById` | SNS シェア URL `/activity/{id}` から ID 直引き（スコープ不問） |
| `/api/v1/public/teams/*/activities` | GET | 〃 `#listTeamPublicActivities` | チーム公開活動記録一覧 |
| `/api/v1/public/teams/*/activities/*` | GET | 〃 `#getTeamPublicActivity` | チーム公開活動記録詳細 |
| `/api/v1/public/organizations/*/activities` | GET | 〃 `#listOrgPublicActivities` | 組織公開活動記録一覧 |
| `/api/v1/public/organizations/*/activities/*` | GET | 〃 `#getOrgPublicActivity` | 組織公開活動記録詳細 |

安全性は `PublicActivityQueryService`（匿名公開経路の唯一の入口）が以下 5 点で担保する:

1. **親スコープが PUBLIC** かつ未凍結・未削除であること（非公開チーム / 組織配下は一律 404）
2. **記録自身が `visibility=PUBLIC` かつ `status=PUBLISHED`** であること（下書き・会員限定・論理削除済みは 404）
3. **F00 正準の可視性判定**（`ContentVisibilityChecker`・未認証 `userId=null`）を通ること。独自ラダーは作らない
4. **パス変数と実スコープの一致**（スコープ詐称 IDOR の拒否）
5. **返却は公開専用 DTO の 8 項目のみ** — `PublicActivityDetail` / `PublicActivitySummary`（`id` / `title` / `activityDate` / `activityTimeStart` / `activityTimeEnd` / `description` / `scopeRef` / `createdAt`）。`location` / `fieldValues` / `attachments` / `createdBy` / `visibility` / `status` / `templateId` / `venueId` / `scheduleId` / `updatedAt` は**禁則フィールド**として一切含めない

##### 一覧経路における門2 と 門3 の適用形（2026-07-30 改訂）

**一覧（`listTeamPublicActivities` / `listOrgPublicActivities`）でも門2 は必ず適用される。** ただし詳細経路と適用**層**が異なる:

| 門 | 詳細（単件） | 一覧 |
|---|---|---|
| 門2（`visibility=PUBLIC` かつ `status=PUBLISHED`） | `ActivityResultRepository#findByIdAndVisibilityAndStatus`（SQL） | **`ActivityResultRepository#findPublicByScopeTypeAndScopeId`（SQL 述語）** |
| 門3（F00 `ContentVisibilityChecker`） | 判定の主体（唯一の門） | **第二の門（乖離検知）**。SQL が通した行を再確認し、落ちた行は返さない（fail-closed）うえで `log.warn` で乖離を記録する |

- **なぜ一覧だけ SQL 述語なのか**: 一覧は 1 ページ分を取得してからメモリでフィルタすると、落ちた分が補充されず **ページング歯抜け**（`limit=20` でも 20 件返らない）と **総件数の破綻** が起きる。絞り込みは SQL 段に降ろさなければ構造的に直らない。
- **これは「二つ目の判定器」ではない**: 匿名（`userId=null`）では `MembershipBatchQueryService#snapshotForUser` が `UserScopeRoleSnapshot.empty()` を返してラダーが縮退し、`StandardVisibility.PUBLIC` の Javadoc が「未認証時は PUBLIC かつ PUBLISHED のときのみ true、それ以外はすべて fail-closed」と明文で宣言している。SQL 述語はこの宣言の**機械的な転写**である。
- **先例**: F19.1 `BlogPostRepository#findPublicPostsByTeamId`（`PublicActivityQueryService` 自身が「金型」と明記する `PublicPostQueryService` の実体）、`TournamentService#listPublicTournaments`、`AnnouncementFeedVisibilityResolver`（「一覧は SQL 述語・単件は F00 Resolver」の併存を公式に容認）。設計書 `docs/features/F02.6_announcement_widget.md` は「検証は Repository 層の `@Query` レベルで WHERE 句に入れる（Service 層の if 文に依存しない）」と規定している。
- **等価性の担保**: 「SQL 述語の集合 S」と「F00 の `filterAccessible(..., null)` の集合 F」が **`S == F`** であることを、契約テスト `ActivityPublicContractIT` の **AC-32（等価性番人）** が `visibility × status × deleted` の全 8 組合せで機械的に固定する。片方だけを変更すると必ず落ちる。`ActivityVisibility` に第 3 の値を追加する際も最初にここが落ちる。

> **認証済み一覧（`GET /api/v1/activities`）の既知の残務**: 認証済み経路は依然「1 ページ取得 → F00 でメモリフィルタ」であり **歯抜けが残っている**（総件数のページ内件数への化けのみ 2026-07-30 に是正済み）。認証済みでは F00 のラダーが縮退しないため SQL 化すると本物の独自述語になってしまう。厳密化には F00 側に「単一スコープに対する閲覧者の可視レベル解決 API」を新設し、それを SQL 述語へ翻訳する必要がある（後続戦役）。

##### 明文化した 3 つの契約（2026-07-30 追加・従来は未検査だった）

いずれも「実装はそう動いていたが受け入れ条件も契約テストも無かった」ものであり、`ActivityPublicContractIT` で機械的に固定した。

| # | 契約 | 現在の挙動 | 番人 |
|---|---|---|---|
| 1 | **COMMITTEE スコープは公開 EP から一律 404**（fail-closed） | `PublicActivityQueryService#resolvePublicScopeRefOrThrow` の `case COMMITTEE -> Optional.empty()` により、`visibility=PUBLIC` かつ `status=PUBLISHED` でも 404（ボディも「存在しない ID」と同一） | **AC-37** |
| 2 | **非数値パス変数は 400 のまま**（404 に倒さない） | `/api/v1/public/activities/abc` は Spring の型変換段で失敗し `400 + COMMON_001`。ボディは定数で、入力値・例外クラス名・スタックを一切含まない | **AC-38** |
| 3 | **公開 EP の応答は閲覧者に依存しない** | `PublicActivityQueryService` が `canView(..., null)` / `filterAccessible(..., null)` と **userId を null 固定**で呼ぶため、ログイン済み（かつ当該チームの ACTIVE メンバー）でも `MEMBERS_ONLY` / `DRAFT` は公開 EP から見えず、ボディは匿名時と 1 バイトも変わらない | **AC-39 / AC-39b** |

> **#2 が AC-18（存在秘匿）の穴でない理由**: AC-18 が封じるのは「**ID として妥当な値**を投げたとき、その記録が実在するかを学べてしまう」こと。`abc` はそもそも ID ではなく、型変換がコントローラ到達**前**に失敗するため activity_results への問い合わせが一度も起きない。よって 400 と 404 の差は**入力領域の違い（ID か否か）**であり、**リソースの存在有無の違いではない**。挙動を 404 に倒しても得るものは無く、型エラーの診断可能性だけを失う。

> **#3 が重要な理由**: 公開 EP は SSR / CDN / リバースプロキシでキャッシュされうる。閲覧者によって内容が変わる公開 URL は**キャッシュ汚染**（あるユーザー向けの応答が他人へ配られる）と意図しない露出の温床になる。AC-39b は「認証済みと匿名でボディが完全一致」を固定し、誰かが `null` 固定を `SecurityUtils.getCurrentUserIdOrNull()` に差し替えた瞬間に落ちる。

> **【判断済み・2026-08-04 確定】slug の実在は非機密として扱う — エラーコード差は意図して残す（統一するな）**
>
> `/api/v1/public/teams/{slug}/**` 系では、**存在しない slug** を渡すと `ScopeSlugIdConverter`（`config/ScopeSlugIdConverter.java`）が 404 `COMMON_005` を返し、**存在するが非公開なチームの slug** を渡すと 404 `PUBLIC_001` / `PUBLIC_013` を返す。ステータスはいずれも 404 だがボディのエラーコードが異なるため、**slug が実在するかどうかの 1 ビット**は判別できる。この差は activity 固有ではなく同コンバータを通す全経路に共通する。
>
> 解決先の決め方（CMP-261126-1100・2026-12-02 マスター決定。CMP-261125-2124 の `organizationId` 限定の根治を置き換える）: `ScopeSlugIdConverter` が **slug を解決してよいのは、マッチしたパターン（`HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE`）上で直前セグメントがリテラルの `teams` / `organizations` である `@PathVariable` だけ**（`teams` → チーム、`organizations` → 組織）。**それ以外はすべて数値 ID のみ**で、非数値は 400 `COMMON_001`（`TeamService` / `OrganizationService` を呼ばない）: クエリ（`scopeId`・`organizationId`・`organization_id`・`teamId` 等）、ヘッダ（`X-Organization-Id`）、注釈なしの単純型、`@ModelAttribute` / record のフィールド、scope でないパス変数（`id`・`userId` 等）、**種類が変数のパス**（`/scopes/{scopeType}/{scopeId}`・`/{scope}/{scopeId}`・`/{scopeType}/{scopeId}`。URI の実値が `teams` でもパターンが変数なら数値のみ）。解決先は URI の値一致や引数名では推測しない（同値 slug が複数あっても取り違えない）。パスの不在 slug は従来どおり 404。判定は `ScopeSlugIdConverter#isSlugResolvable` に集約し、`GlobalExceptionHandler` の 404 / 400 の振り分けも同じ判定を使う。画面のアドレス欄の slug は不変で、FE は API のクエリ・ヘッダ・種類が変数のパスへ数値 ID だけを送る（`frontend/tests/unit/guards/api-scope-id-numeric-guard.spec.ts` が固定）。BE の番人は `ScopeSlugAllowlistControllerScanGuardTest`（全コントローラの `Long` 引数を走査）。**範囲外（別行）**: `String` で受ける `scopeId`（`BlogPostController`・`SharedFolderController`・bulletin・timeline・dashboard・search）はこのコンバータを通らず、各自で解決する。
>
> **この差は「不整合」ではなく設計上の確定事項である。将来これを見つけて「統一すべき」と善意で潰しにかからないこと。** 理由は次の 4 点:
>
> 1. **同じ 1 ビットを専用 EP が公然と配っている**。`GET /api/v1/public/teams/slug-resolve?slug=xxx` は permitAll（`PublicSlugResolveController` に `@IntentionallyPublic` 付与）であり、**未ログインかつ非公開チームでも** `CURRENT` / `MOVED` / `NOT_FOUND` を返す。実装 `TeamService#resolveSlug` は `existsBySlugAndDeletedAtIsNull` だけを見ており**可視性を判定していない**（組織側も同型）。
> 2. **それは事故ではなく意図的な設計**であり、認可根治戦役 Wave5 で監査済み。`PublicSlugResolveController` のクラス javadoc が「slug → slug の対応自体は非機密として扱う」と明記している。旧 URL からの 301 リダイレクト（ブックマーク・被リンクの保全）と SEO のために未ログイン到達が必要、という判断に基づく。
> 3. **差を潰しても列挙は止まらず、失うものだけが残る**。上記のとおり実在の 1 ビットは専用 EP から取れるため、エラーコードを揃えても防御力は増えない。一方で `COMMON_005` ＝「**経路そのものが存在しない**」という開発時の診断手段を失う。FE のユニットテスト（`frontend/tests/unit/composables/village/useVillageFeatureApi.spec.ts` ほか）は「`COMMON_005` なら BE に経路が無い／それ以外なら経路はあり ID で弾かれた」という意味の差にコメントで依拠している。
> 4. **実データは引き続き守られている**。非公開チーム / 組織の実データ取得は `PublicTeamQueryService` 等が `PUBLIC_001` で 404 に倒して防ぐ。漏れるのは「その slug が実在する」という 1 ビットのみで、名前・メンバー・投稿といった中身は一切返らない。
>
> 上表（存在秘匿の 3 契約）に**追記していないのは意図的**である。本項には対応する番人（自動テスト）が無く、番人を伴わない契約を表へ足すと「機械的に守られている」と誤読されるため、注記として残す。将来この差に番人を付けるなら、そのとき初めて契約表へ昇格させること。
>
> **【確認・2026-10-10・CMP-261010-1615】認証経路の 403/404 差も同じ判断の範囲である**
>
> ログイン済みの第三者が、実在するが閲覧できないチームの slug と存在しない slug を渡したとき、次の 2 経路で応答が分かれることを確認した。
>
> - `GET /api/v1/teams/{slug}`: 実在＝403 `VISIBILITY_001`（本文は「このコンテンツを閲覧する権限がありません」のみ）、不在＝404 `TEAM_001`。
> - `GET /api/v1/timeline/feed?scopeType=TEAM&scopeId={slug}`: 実在＝403 `COMMON_002`（所属確認が投稿検索より先）、不在＝404 `TIMELINE_001`。
>
> いずれも拒否時の本文にチームの名前・メンバー・投稿は含まれず、判別できるのは上記の「slug が実在する」1 ビットのみである。同じ情報は `slug-resolve` が未ログインでも返す（実測: e2e の slug で `CURRENT`、不在で `NOT_FOUND`）。よって是正対象としない。再現記録は `docs/evidence/CMP-261010-1615.md`。
>
> **適用範囲は上記 2 経路に限る**。「認証付きの slug 経路すべてで差を許容する」という包括的な判断ではない。とくに次の契約は変更・免責しない。
>
> - F01.2.1 の招待先の可視性（`docs/features/F01.2.1_org_team_groups.md` §6.5「招待先の可視性」）と加盟受付設定（同 §10.2、実装 `TeamAffiliationFacade`）での「不在と同一ステータス・同一コード」。
> - 本書 §3.3.2（個別 ID 指定系の秘匿ゲート `ScopeConcealingAccessGate`）の、越境応答を不在 ID への応答と完全一致（status・`error.code`・`error.message`）させる契約。チームスコープ配下の**子リソース**（資格・投稿など）の実在や所属を、拒否時の status・code・message の差から判別させてはならない。資格 API（`SkillController` の個別 ID 4 操作と登録）は CMP-261010-2226 で適用済み（`MemberSkillFacade`。越境・不在は 404 `SKILL_002`、同チーム権限不足は 403 `COMMON_002`、`SKILL_003` は非推奨・未使用）。
>
> - **サポーター申請の入口 `GET /api/v1/{teams|organizations}/{slug}/supporter-entry`（CMP-261010-1128・2026-12-23）**: この判断（実在の 1 ビットは非機密）の**新設 API への拡張ではない**。入口は資格が無ければ（不在・削除・アーカイブ・プロビジョニング前・メンバー限定・受け入れ OFF・ブロック済み）、status・`error.code`・`error.message` まで**不在 slug と同一の 404**（チーム `TEAM_001`・組織 `ORG_001`）で、呼び出し者のロール・SYSTEM_ADMIN でも変えない。資格がある（管理者が限定公開のまま受け入れを ON にした）ときだけ、名前と本人の申請状態を返す。限定公開の部外者にブロックの事実も渡さない（自己登録も入口資格なしと同一の 403 `VISIBILITY_001`。PUBLIC のブロックは招待経路と同じ 403 `TEAM_004`）。総当たりの列挙は、入口 GET と申請 POST の共通レート制限（30 回／1 時間・利用者単位。`docs/security/06` §4.3.1）で速度を抑える。F00 §20.4 に規定。
>
> 本項にも対応する番人（自動テスト）は無いため、既存方針どおり契約表へは昇格させない。

失敗はすべて `PUBLIC_013` → **404** に正規化する（403 は「存在するが権限がない」を漏らす存在オラクルになるため使わない）。未認証の ID 総当りは `PublicApiRateLimitFilter` の PUBLIC_API バケット（60 req/min/IP・200 req/min/user）で抑止する。書込（POST/PUT/PATCH/DELETE）は permitAll せず `.authenticated()` に落とす。IDOR 面を最小化するため `*`（1 階層厳格）で限定し `/**`（再帰）は使わない。

> **DTO に項目を足すときは permitAll の妥当性が崩れうる**。契約テスト `ActivityPublicContractIT`（ホワイトリスト方式）と `SecurityConfigAuthorizationTest` が機械的に守っているため、追加時は必ず両テストと本節を更新すること。設計書: `docs/features/F06.4_activity_records.md`

#### 3.3.1 認証必須 API における一覧応答の存在オラクル契約（CMP-260923-1642）

上記「403 は存在オラクルになるため使わない」は **公開（permitAll）EP** の話であり、**認証必須 API 全般に及ぶ規則ではない**。認証必須 API では、非メンバーへの応答が「リクエストされたリソースの実在・状態によって変わるかどうか」で個別に判断する。

- **個別参照 `GET /api/v1/shifts/schedules/{id}` など scheduleId 直接指定系**: 越境（実在するが非メンバー）と不在（存在しない ID）で応答が **割れていた**（403 と 404）ため、CMP-260917-1137 で不在と完全同一の 404 へ畳んだ。ID は連番で総当りが容易であり、応答の違いがそのまま「この ID は実在する」という1ビットの漏洩になっていた。
- **一覧 `GET /api/v1/shifts/schedules?teamId=` など teamId 直接指定系**: 非メンバーへの応答は、`teamId` の実在有無・`visibility`（PUBLIC / GUESTS_AND_ABOVE / SUPPORTERS_AND_ABOVE / MEMBERS_AND_ABOVE）のいずれであっても **常に同一の 403（`COMMON_002`）**（`ShiftScheduleService#checkTeamReadAccess` は `AccessControlService#isMember` の真偽のみで分岐し、`teamId` の実在を問い合わせていない）。応答から実在・非公開の別が一切読み取れないため、**403 のまま残しても存在オラクルにはならない**。契約は `ShiftScheduleScopeContractIT`（9. 節、`ListNonMemberResponseInvariant`）が固定する。

**判断の軸**: 「403 か 404 か」というステータスの違い自体が問題なのではなく、**同じ入力軸（実在/非実在、公開/非公開）に対して応答が割れるかどうか**が問題。一覧のようにどの軸でも応答が不変であれば、個別参照と異なるステータスを返すこと自体は是正の対象にならない。今後 `teamId` 直接指定系のエンドポイントで同種の疑義が出た場合は、まず「非メンバー応答が実在・visibility で割れるか」を契約テストで実測してから判断すること（実測せずに「403は存在オラクルだから404へ揃えるべき」と早合点しない）。

#### 3.3.2 個別 ID 指定系の秘匿ゲート `ScopeConcealingAccessGate`（CMP-260923-0954）

個別 ID（パスの `{id}`、クエリ・本文の親 ID）でチーム・組織配下のリソースを叩く認証必須 EP は、越境（当該スコープに所属しない利用者）への応答を **不在 ID への応答と完全一致**（status・`error.code`・`error.message`）させる。ステータスだけ揃えて `error.code` が違えば、それ自体が実在の答えになる。共通部品として `com.mannschaft.app.common.ScopeConcealingAccessGate` を置く（語尾 `AccessGate` により `AuthzControllerGuardArchTest` の認可シグナルとして認識される）。

**判定順（入れ替え禁止）**:

> SYSTEM_ADMIN の短絡は撤去済み（戦役 Z-A PR3、[03 §3.6](03_role_authority_model.md)）。所属の無い SYSTEM_ADMIN は越境者と同一応答（`notFoundCode`）になる。可視性判定（`AbstractContentVisibilityResolver`・`UserScopeRoleSnapshot`・publicview・dashboard）の短絡も PR4 で撤去済みで、ARCHIVED の閲覧者は著者本人（PERSONAL か所属中）とスコープの DEPUTY_ADMIN 以上だけ（マスター決定 2026-11-27）。個別サービスの直書き素通し（ファイル共有・予定・大会連絡スペース・組織ページ・サブタブ公開設定・シフト run・物件工事パッケージ・募集の存在の開示）も戦役 Z-C 第1陣で除去済みで、所属の無い SYSTEM_ADMIN は部外者と同じ応答になる（募集の存在の開示は 403 から 404 へ）。

1. **親リソースの生存確認を呼び出し側が先に行う**。不在・論理削除済みは、その EP の不在コード（`notFoundCode`）で拒否する（CMP-260917-1136）。子リソースを ID で引く EP では、親が論理削除済みのときも**子の不在コード**を投げる（親のコードを投げると「子は実在し親が消えている」ことが漏れる）。
2. `isAdminOrAbove`（user_roles と memberships の 2 系統）を `isMember` より**先に**判定する。memberships 行を持たない user_roles のみの ADMIN/DEPUTY_ADMIN を越境と誤判定しないため。
3. 呼び出し側の許可条件（本人である等）。
4. 許可されなかったときだけ `isMember` を撃ち、非メンバーなら `notFoundCode`、メンバー（権限不足）なら 403（既定 `COMMON_002`）。**拒否経路でのみ**クエリが増え、許可経路のクエリ回数は変わらない。

**代理閲覧（サポート閲覧・F10.9）中の扱い**: `X-Support-Access-Grant-Id` ヘッダー付きで `SupportAccessFilter` を通った運営者のリクエストは、認証主体が**代理される本人**に置き換わる。したがって本ゲートの判定（上記の判定順・メソッド表）は、すべて**本人の権限**で行われ、運営者の SYSTEM_ADMIN 権限・元の管理者権限は引き継がれない（判定順2番目の「SYSTEM_ADMIN は通す」にも該当しない）。さらに代理中は読取専用（書込メソッド・禁止パス・`@SupportAccessDenied` は拒否、DB 接続も READ ONLY）で、認可の結果にかかわらず書込はできない。詳細は [F10.9](../features/F10.9_support_access.md)・[03 §3.6](03_role_authority_model.md)。判定順2番目の SYSTEM_ADMIN 短絡そのものの撤去は戦役 Z-A PR3 の範囲であり、本節では変更しない。

**メソッドの選び方**（許可主体は EP ごとに違う。判定順を全 EP に一律適用しない）:

| メソッド | 許可 | 同一スコープの権限不足 | 越境 |
|---|---|---|---|
| `requireAdminOrConceal(userId, scopeId, scopeType, notFoundCode)` | ADMIN・DEPUTY_ADMIN | 403 `COMMON_002` | `notFoundCode` |
| `requireOwnerOrAdminOrConceal(userId, scopeId, scopeType, ownerId, notFoundCode)` | 上記＋所有者本人（本人判定はクエリを撃たないので管理者判定より先） | 403 `COMMON_002` | `notFoundCode` |
| `requireMemberOrConceal(userId, scopeId, scopeType, notFoundCode, excludeSupporter)` | 在籍メンバー（`excludeSupporter` なら SUPPORTER 除く） | 403 `COMMON_002`（user_roles のみの ADMIN も所属者として 403。404 に化けない） | `notFoundCode` |
| `requireOrConceal(userId, scopeId, scopeType, permitted, notFoundCode, forbiddenCode)` | ADMIN・DEPUTY_ADMIN / 呼び出し側の条件 | `forbiddenCode` | `notFoundCode` |
| **committee 軸**: `CommitteeAccessGuard#requireVisible` / `#requireWritable` / `#requireInvitationCanceller`（下記「委員会（F04.10）への適用」） | 親組織 ADMIN・DEPUTY_ADMIN（**SYSTEM_ADMIN は含めない**。戦役Z）/ 読取は親組織の在籍メンバー（HIDDEN・草案は委員会の現役メンバー・草案の作成者のみ）/ 書込は親組織に在籍する委員会の現役メンバー | 403 `COMMON_002`（可視の利用者の役職不足） | `COMMITTEE_NOT_FOUND` / `COMMITTEE_INVITATION_NOT_FOUND` |

- `scopeId` は**リソース実体から解決した値**を渡す（パス・クエリの scope 値を鵜呑みにしない）。
- 公開されているリソース（PUBLIC のチーム・公開中の募集など）と、§3.3.1 の `?teamId=` 一覧型には使わない（非メンバーに常に同一の 403 のまま）。
- 採用には、試練の前に「EP 別許可主体表」（EP / 許可主体 / 同一スコープの権限不足 / 越境 / 不在 / ID 省略・null の期待値）を作り、契約 IT で実在 ID と不在 ID の応答を並べて比較する（一致だけでは両方壊れたとき偽 green になるので絶対値も固定する）。初出の適用先はシフト希望・ポジション（`ShiftRequestPositionScopeContractIT`）。
- **親チーム上限（CMP-261124-0159・F00 §20.4・AC-0159-94）**: 所属チームが非公開チーム（`MEMBERS_AND_ABOVE`）で、スコープのロールが MEMBER 未満（在籍サポーター・GUEST・外された元所有者など）なら、所有者一致・`permitted`・在籍メンバーの**成功経路でも** `notFoundCode`（越境と同一）に倒す（`ScopeContentAccessGate#isBeyondTeamContentCap`）。拒否経路でもそうした在籍者は 403 ではなく越境と同じ `notFoundCode`。SYSTEM_ADMIN・ADMIN／DEPUTY_ADMIN の短絡（所有者経路で上限を越える所有者も、管理者資格があれば従来どおり許可）と、公開側のチームでの結果は変えない。

**会費・支払い項目（F08.9）への適用（CMP-261202-0850）**: 会費の加入・単発決済・まとめ払いと項目取得（`GET /payment-items/{itemId}`）は、項目のスコープ（TEAM/ORGANIZATION）に所属する**受益者**に限る（fail-closed）。受益者が非所属（他テナント・会員のみ ON の純 SUPPORTER・退会済みを含む）の場合、`PAYMENT_ITEM_NOT_FOUND`（PAYMENT_001・404）で**不在 ID への応答と完全一致**させる（従来の GET は非所属に 403 を返しており、不在 404 との差が項目の存在オラクルだった）。

- **契約の操作（CMP-261203-1520）**: 解約（DELETE）・今月スキップは所属を要件にしない（払い手本人または後見保護者。子の退会後も保護者が解約できる）。**再開（resume）は受益者適格が必要**で、判定順は 404（契約不在）→ 403（所有者でない）→ 404 `PAYMENT_ITEM_NOT_FOUND`（受益者が非適格。不在 ID と status・code・message が完全一致）→ 409 → 409（期末解約の予約中）。受益者が適格を失った契約は期末解約（`cancel_reason=ELIGIBILITY_LOST`）になり、期末前の再加入は 409 `MEMBERSHIP_BILLING_026`。
- 判定順は「**払い手の権原（`authorizePayment`・403 `MEMBERSHIP_BILLING_001`・項目を参照しない）** → 項目の存在（404）→ 受益者のスコープ所属（404）」。権原を存在確認より先に置くのは、後ろに置くと権原のない者が 404/403 の差（不在=404／実在=403）で項目の存在を探れるため。bulk-checkout は不在・非所属を同一の `ITEM_NOT_FOUND`、権原欠落を全明細 `NOT_AUTHORIZED` とする。所属を権原より先に置くと、任意のユーザー ID を受益者に入れて 403/404 の差から所属者を探れる。権原側へ所属を混ぜない（解約・スキップが同じ権原判定を使うため、子の退会後も保護者が解約できる必要がある）。
- GET は `requireOrConceal` の `permitted` に「本人が受益者適格、または承認済み保護者の子のいずれかが受益者適格」を渡し、`notFoundCode` と `forbiddenCode` の**両方**に `PAYMENT_ITEM_NOT_FOUND` を渡す（所属者の権限不足も 403 にしない）。
- 判定は**トランザクションの外**（`PaymentItemAccessFacade`・tx なし）で行ってから、課金・起票を行う `@Transactional` サービスへ委譲する。契約は `PaymentItemPurchaseScopeContractIT` と `PaymentItemGetByIdScopeContractIT` が、実在 ID と不在 ID の応答を並べて固定する。詳細は F08.9 `03_security.md` §2.1。

**課金ゲート判定 API（F08.9 gate-check）への適用（CMP-261125-2120）**: `GET /api/v1/content-gates/check` は、コンテンツ本体の F00 に加えて**所有スコープ（チーム／組織）の状態・可視性**も判定し、不在・論理削除・PROVISIONED・アーカイブ済み（スコープの DEPUTY_ADMIN 以上以外。所属の無い SYSTEM_ADMIN は非所属者と同一の応答＝戦役 Z-A PR4・§3.6）・公開範囲外のスコープに属するコンテンツへの応答を、不在 ID と完全一致の 404 `PAYMENT_015`（`PaymentErrorCode.CONTENT_NOT_FOUND`）にする（従来はスコープを見ず、アーカイブ済み・非公開チーム（`MEMBERS_AND_ABOVE` 等）・PROVISIONED のスコープの記事／お知らせの実在が 200 と 404 の差で判別できた）。

- 判定順: 種別の明示表（POST→`BLOG_POST`、ANNOUNCEMENT→`ANNOUNCEMENT_FEED`。表外は 404）→ Resolver（実在・所有スコープ。PROVISIONED スコープの記事、開始前（`startsAt` が未来）・期限切れのお知らせは不在扱い）→ **スコープの門** `ContentGateScopeGate`（`TeamService#assertActiveTeamExists`／`OrganizationService#assertActiveOrganizationExists` → `ContentVisibilityChecker#canView(TEAM|ORGANIZATION)`。`BlogScopeAccessGuard` の数値 ID 経路と同じ）→ F00（コンテンツ）→ SYSTEM_ADMIN／スコープ ADMIN の素通し → 課金判定。門は**管理者の素通しより前**に置く（管理者でも消えたスコープの存在は返さない。アーカイブは F00 どおりスコープの DEPUTY_ADMIN 以上だけ可視。戦役 Z-A PR4 で SYSTEM_ADMIN の可視性の短絡は撤去済み）。
- fail-closed: Resolver・門・F00 の例外は、別ドメインのエラーコード（例 `TEAM_001`）の `BusinessException` を含めすべて `PAYMENT_015` に畳む（コードの違いで実在を漏らさない）。門は `@Transactional` を持たない（取引の外で他ドメインの公開 Service に委ねる）。
- 一括判定（`ContentGateAccessService#findUnsatisfiedGatedContentIds`・検索 F04.6）は対象外（スコープの可視は検索側の母集団で絞る）。契約は `ContentGateCheckScopeOracleIT` が、ロール横断（他テナント・SUPPORTER・MEMBER・ADMIN・SYSTEM_ADMIN・未ログイン）で実在 ID と不在 ID の応答を並べて固定する。詳細は F08.9 `03_security.md` §4。

**操作対象ユーザーの所属検証（CMP-261123-1821）**: 管理者が「ユーザー ID を指定してリソースに紐づける」API は、操作者の権限（上表）とは別に、**紐づけ先ユーザーが当該スコープの現役メンバーであること**（`isRegularMemberOrAbove`、かつ ACTIVE・論理削除なし）を検証する。操作者が自チームの ADMIN であることは、他チームのユーザーを自チームの資源へ割り当ててよい根拠にならない。実例: シフト枠の割当に新たに入る人の検査（`ShiftSlotFacade`。違反は 400 `SHIFT_049`）。塞いだ経路は、`PATCH /shifts/slots/{id}/assignments` の `addUserIds`、`PATCH /shifts/slots/{id}` の `assignedUserIds` 置換（親・枠のロック取得後の現在の割当との差分のみを、同一トランザクション内で検査）、`POST /shifts/slots/{id}/assignments/move` の移動先。範囲外（意図的）: 自動割当の確定時の再検査、検査と書き込みが別トランザクションである窓（受諾者再検査と同じ割り切り）。存在しないユーザーと他スコープのユーザーは同一応答にし、ユーザー ID の存在オラクルにしない。画面側も、URL のスコープ識別子とリソースの所属スコープが食い違うときは 404 相当で描画せず、他スコープのメンバー一覧を取得しない。**新しい「ユーザー ID を受けて紐づける」経路を足すときは、この検査を通すこと。**

**チャット（F04.2）への適用（CMP-261105-1507）**: チャットのスコープはチーム・組織ではなく**チャンネル**（`chat_channel_members`）であり、DM のようにスコープを持たないチャンネルもあるため、`ScopeConcealingAccessGate` をそのまま使わず、同じ判定順の流儀を `ChatChannelAccessGuard`（`concealOrForbid` / `isAwareOfChannel`）に実装している。

- 「存在を知り得る」利用者 = チャンネルメンバー / スコープチャンネルのスコープ ADMIN・DEPUTY_ADMIN / 公開スコープチャンネル（`TEAM_PUBLIC`・`ORG_PUBLIC` かつ非 private）のスコープ所属者（F04.2 §5「パブリックチャンネルは非メンバーでも存在を確認可能、プライベートは完全非公開」）。この利用者の権限不足だけを 403（`CHAT_005`〜`CHAT_007`・`CHAT_023`・`COMMON_002`）とする。
- それ以外（他人の DM・グループ DM、非公開チャンネルの非メンバー、他スコープの利用者、村ロビー・イベント・大会チャットの非該当者、これらの条件を満たさない SYSTEM_ADMIN。[03 §3.6](03_role_authority_model.md)・CMP-261227-2127）への拒否は、チャンネル ID 指定系は `CHAT_001`（404）、メッセージ ID 指定系は子リソースの不在コード `CHAT_002`（404）と完全一致させる。
- 種別の判定（「DM ではない」等）や転送先の解決は、当事者確認・転送元の秘匿より**後**に置く（先に置くと種別・実在が漏れる）。
- 判定は**トランザクションの外**で行う。チャンネル ID・メッセージ ID 指定の EP は「Controller（REST・WebSocket）→ `ChatChannelFacade` / `ChatMessageFacade`（tx なし・`ChatChannelAccessGuard` で認可と存在秘匿）→ tx 本体（`ChatChannelService` / `ChatMemberService` / `ChatMessageService`・認可なし）」の形とし、認可が読む他ドメイン（membership / role / tournament / event / village）の行をチャットの書き込みトランザクションに巻き込まない（CLAUDE.md DB 設計の原則 #5・番人 D-3T）。型は `AuthzTxFacadeRegistryArchTest` の登録表（W8）が固定する。自己参加のスコープ在籍だけは、離脱処理との競合を直列化するため tx 本体が行ロックつきで再確認する（事前判定を通った利用者なので、再確認の拒否 `COMMON_002` は実在を漏らさない）。
- 契約は `ChatExistenceConcealmentContractIT` が全 EP について実在 ID と不在 ID の応答を並べて固定する。

**大会連絡スペース（掲示板・ファイル置き場）への適用（CMP-261116-0726）**: 大会・ディビジョン単位の連絡スペース（`tournament_contact_space`）も、チャットと同じ判定順の流儀で存在を秘匿する。スコープは大会／ディビジョンでチーム・組織の所属とは別系統のため、判定は tx を持たない `TournamentContactSpaceAccessGate`（tournament ドメイン）に集約し、掲示板は `BulletinTournamentScopeAccessGuard`、ファイル共有は `TournamentFolderScopeAccessGuard` が入口（Controller／tx なし Facade）から呼ぶ。

- 「存在を知り得る」利用者 = そのスペースを**閲覧できる**者（公開スペースの閲覧者・参加チーム（REGISTERED/ACTIVE）の有効メンバー・主催組織 ADMIN・SYSTEM_ADMIN）。この利用者の権限不足だけを 403 とする（投稿・管理権なし = `TOUR_031`、公開設定 API は `TOUR_032`）。公開設定 API では、そのスコープのいずれかのスペース（掲示板／チャット）を閲覧できる者を「知り得る」とみなす。
- それ以外の拒否（閲覧権なし・スペース不在・大会／ディビジョン不在・大会とディビジョンの帰属不一致）は不在と完全一致の 404 とする。スコープ系 EP は `TOUR_029`、子リソース ID 指定系は子の不在コード（掲示板 `BULLETIN_002`/`003`/`007`/`025`、ファイル共有 `FILE_SHARING_001`/`002`）。旧 403 `TOUR_030`（閲覧権なし）は欠番とし送出しない。
- 閲覧権の基準はスペース種別ごと（掲示板・フォルダは掲示板スペース、チャットはチャットスペースの `is_public`）。投稿権を持つ者は閲覧判定を経ずに通す。投稿後に資格を失った本人も、閲覧権がなければ自分の投稿を含め不在扱いとする。
- 判定は**トランザクションの外**で行い、判定部品は例外の catch で分岐せず、Repository と `AccessControlService` の真偽値で決める（tx 内で例外を握ると rollback-only で 500 になるため）。tx 内の `checkPost` は多層防御として残す。
- 子リソース ID を直接指定するファイル共有 EP のうち、タグ・コメントの ID 指定の更新／削除は、パスの `fileId` で閲覧認可を当て、子をその `fileId` に縛って解決するよう是正済み（CMP-261222-1602。TEAM / ORGANIZATION / PERSONAL の認可欠落も同戦役で是正）。権限の ID 指定の削除は従来どおり権限の対象で投稿認可を当てる。リンクの ID 指定の削除の `fileId` 不照合は未是正で、別戦役の対象。

**ファイル共有（チーム・組織・個人）の ID 起点の経路への適用（CMP-261222-1959）**: フォルダ・ファイル・リンクの ID を起点とする経路では、そのスコープの中身を見られない者（非所属者・他チーム／他組織の利用者・チームロールの無い SYSTEM_ADMIN・非公開チームのサポーターと、在籍を失ってロールだけ残った元管理者）への応答を、不在 ID への応答と完全一致（status・`error.code`・`error.message`）させる。対象は、フォルダ ID 起点の読み取り（フォルダ詳細・子フォルダ一覧・フォルダ内ファイル一覧・チーム指定の入口の詳細と子一覧。404 `FILE_SHARING_001`）、フォルダの更新・削除・配下ごとの削除（404 `FILE_SHARING_001`）、共有リンクの一覧・作成（404 `FILE_SHARING_002`）と削除（404 `FILE_SHARING_007`。リンクのファイル・フォルダが既に無い場合も 007）。ファイル ID 起点の読み取り・書き込みは先行戦役で不在と同一（`FILE_SHARING_002`）。他人の個人フォルダ・ファイルも同じ不在コードにする。
- 中身を見られる者の、同じスコープの中での権限不足は 403 `COMMON_002` のまま: 最低可視ロールが足りない所属者（フォルダ・ファイルの名前が一覧で所属者に見えているため。子フォルダの列挙が最低可視ロールで絞られない件は別戦役）と、管理権限の無い在籍者の管理操作。管理操作の「見られるか」は SYSTEM_ADMIN の免除を効かせない区分 (b) の `ScopeContentAccessGate#canAccessScopeContentWithoutExemption` で判定する。拒否は部分木の収集・行ロックより前に起き、照会の本数は配下の件数に依存しない。
- スコープ（チーム・組織）ID 起点の経路（ルート一覧・作成）は §3.3.1 のとおり 403 のまま。
- 範囲外（別戦役）: 大会スコープの共有リンク削除で、閲覧権の無い者への応答と不在リンク ID への応答が割れる件。SYSTEM_ADMIN を兼ねる非公開チームの元管理者が、読み取りの SYSTEM_ADMIN 免除によりフォルダ ID 起点の読み取りで中身を見られる件。

**委員会（F04.10）への適用（CMP-261125-2349・実装済み）**: 委員会のスコープは**委員会**（`committee_members` の現役行）であり、親組織の所属とは別軸のため、`ScopeConcealingAccessGate` の判定順（生存確認 → `isAdminOrAbove` → 個別条件 → 所属判定）に準拠して委員会側の判定（`CommitteeAccessGuard` の `requireVisible`（読取）・`requireWritable`（書込の入口）・`requireInvitationCanceller`（招集状 ID 指定）を拡張）を置く。別の Guard は新設しない。**判定順の 2 段目「SYSTEM_ADMIN は通す」は委員会では置かない**（戦役Z・[03_role_authority_model.md §3.6](03_role_authority_model.md)。マスター追加決定 2026-12-02）。組織に所属しない SYSTEM_ADMIN は他テナントと同じ扱い＝不在と等価の 404。共通の `ScopeConcealingAccessGate` 本体の SYSTEM_ADMIN 段は本件では変えていない（別戦役）。

- 「存在を知り得る」利用者（**可視**）= 親組織の ADMIN・DEPUTY_ADMIN（`isAdminOrAbove`。user_roles のみの者を含む）/ 親組織の在籍メンバー（`isMember`）で、かつ次のいずれかを満たす者: 「委員会の現役メンバー」／「その委員会が草案（`DRAFT` / `CANCELLED_DRAFT`）で、自分が作成者」／「`visibility_to_org` が HIDDEN でも草案でもない」。HIDDEN・草案は、現役委員・親組織 ADMIN・草案の作成者本人以外には存在を見せない（F04.10 §7-6a と一致）。委員会メンバーでも親組織に在籍していない者（残存所属）は不可視（PR #4424 の「詳細で親組織所属必須」を可視判定に含める）。
- **読取**: 可視だが許可されない者は 403 `COMMON_002`、不可視は不在と完全一致の 404。`GET /committees/{id}` は可視なら 200（現役委員・ADMIN・草案の作成者は全項目、それ以外の組織メンバーは縮小表示。CMP-261126-1101・F04.10 §7-6a）。
- **書込**（GET 以外）: 委員会の現役メンバー（親組織に在籍）で役職不足、または親組織 ADMIN で許可されない者だけを 403 `COMMON_002` とする。**委員会の非メンバー（組織の一般メンバー）は、委員会が組織に可視でも 404**（F04.10 §7-1「それ以外: 404」）。
- 404 のコードは、委員会 ID 指定系が `COMMITTEE_NOT_FOUND`、招集状 ID 指定（取り下げ）が `COMMITTEE_INVITATION_NOT_FOUND`。子 ID（伝達ログ・活動記録・対象ユーザー）を持つ EP でも、委員会が不可視なら子の実在によらず `COMMITTEE_NOT_FOUND`。
- 招集トークン（accept/decline-by-token）は、宛先でない利用者の有効トークンを無効トークンと完全一致（400 `COMMITTEE_INVITATION_TOKEN_INVALID`）にする。
- 判定は行ロック（`findByIdForUpdate`・`UserRowLockService`）・通知・お知らせ生成・伝達ログ保存より**前**に置く。不可視の要求ではロックも副作用も起こさない（ロック後の再判定は多層防御として残す）。組織の在籍・ロール（他ドメイン）を読む判定のため、D-3T（`@Transactional` 入口から他ドメイン Repository へ到達しない）に従い、**Controller が tx の外で** `CommitteeAccessGuard#requireVisible` / `#requireWritable` / `#requireInvitationCanceller` を通してから業務サービスを呼ぶ（業務サービス内には委員会のメンバーシップ・ロールだけを見る `requireCommitteeMember` / `requireCommitteeRole` を残す）。例外は `GET /committees/{id}` の読み取り（`CommitteeService#getCommittee`。凍結済みの既存の到達経路）のみ。
- 判定後からロック取得までの間に、委員会から外された・組織を離れた・委員会が HIDDEN に変わった利用者は、ロック後の再判定（`requireCommitteeMember` / `requireCommitteeRole`）で 403 `COMMON_002` を受ける窓がある。この利用者は直前まで正当に当該委員会へ到達できた本人で、委員会の実在を既に知っているため、403 は実在のオラクルにならない（チャット節の自己参加の再確認と同じ整理）。招集状の取り下げも、招集者本人・CHAIR の判定を業務サービス内で委員会ドメインだけで再判定する（多層防御。組織の在籍は読まない）。

| EP | 許可主体 | 403 `COMMON_002`（可視の非許可者） | 404（不可視・非委員の書込） | 不在 |
|---|---|---|---|---|
| `GET /committees/{id}` | 委員会メンバー全役職 / 組織 ADMIN / 非 HIDDEN の組織メンバー | （なし） | HIDDEN の組織非委員・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 404 `COMMITTEE_NOT_FOUND` |
| `PATCH /committees/{id}` | CHAIR・VICE_CHAIR | SECRETARY・MEMBER・組織 ADMIN | 組織非委員（可視性によらず）・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 同上 |
| `POST /committees/{id}/status` | CHAIR・組織 ADMIN | VICE_CHAIR・SECRETARY・MEMBER | 同上 | 同上 |
| `GET /committees/{id}/members` | 委員会メンバー全役職 | 組織 ADMIN・非 HIDDEN の組織非委員 | HIDDEN の組織非委員・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 同上 |
| `PATCH /committees/{id}/members/{userId}` | CHAIR | VICE_CHAIR・SECRETARY・MEMBER・組織 ADMIN | 組織非委員・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 同上（対象ユーザー不在は CHAIR にだけ 403 `COMMITTEE_NOT_MEMBER`） |
| `DELETE /committees/{id}/members/{userId}` | CHAIR | 同上 | 同上 | 同上 |
| `POST /committees/{id}/members/me/leave` | 委員会メンバー全役職（唯一の CHAIR は 400 `COMMITTEE_LAST_CHAIR_CANNOT_LEAVE`） | 組織 ADMIN | 同上 | 同上 |
| `POST /committees/{id}/distributions` | CHAIR・VICE_CHAIR・SECRETARY | MEMBER・組織 ADMIN | 同上 | 同上 |
| `GET /committees/{id}/distributions` | 委員会メンバー全役職 | 組織 ADMIN・非 HIDDEN の組織非委員 | HIDDEN の組織非委員・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 同上 |
| `GET /committees/{id}/distributions/{distributionId}` | 委員会メンバー全役職 | 同上 | 同上（伝達ログの実在によらず） | 404 `COMMITTEE_NOT_FOUND`（伝達ログ不在・別委員会の伝達ログも同じ） |
| `POST /committees/{id}/invitations` | CHAIR・VICE_CHAIR | SECRETARY・MEMBER・組織 ADMIN | 組織非委員・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 404 `COMMITTEE_NOT_FOUND` |
| `GET /committees/{id}/invitations` | CHAIR・VICE_CHAIR | SECRETARY・MEMBER・組織 ADMIN・非 HIDDEN の組織非委員 | HIDDEN の組織非委員・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 同上 |
| `PATCH /committees/{id}/activity-records/{recordId}/confirm` | CHAIR・VICE_CHAIR | SECRETARY・MEMBER・組織 ADMIN | 組織非委員・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属（活動記録の実在によらず） | 404 `COMMITTEE_NOT_FOUND`（記録不在・他委員会の記録も同じ） |
| `DELETE /committee-invitations/{invitationId}` | 招集者本人（親組織に在籍する現役委員に限る）・招集状の委員会の CHAIR | 当該委員会のその他メンバー・組織 ADMIN | 組織非委員（被招集者を含む）・他テナント・SYSTEM_ADMIN（組織非所属）・残存所属 | 404 `COMMITTEE_INVITATION_NOT_FOUND` |
| `POST /committee-invitations/accept-by-token` | 被招集者本人 | （なし） | （該当なし：宛先でない者は無効トークンと同じ 400 `COMMITTEE_INVITATION_TOKEN_INVALID`） | 400 `COMMITTEE_INVITATION_TOKEN_INVALID` |
| `POST /committee-invitations/decline-by-token` | 被招集者本人 | （なし） | 同上 | 同上 |

- 匿名は全 EP で 401（Security filter）。ID の型不正は 400。表の「同上」の 404 列は、直前の 404 列と同じ主体（SYSTEM_ADMIN（組織非所属）を含む）。
- 招集状の取り下げ: 招集者本人は（現在の所属によらず）通す。それ以外は、書込の入口（親組織 ADMIN、または親組織に在籍する委員会の現役メンバー）に立てない者を招集状不在と同じ 404、立てた者の役職不足を 403 とする。
- トークン系（accept/decline-by-token）は、無効トークン判定と宛先本人判定を行ロック（利用者行・委員会・招集状）の前に置き、他人の有効トークンでロックを取らない。
- 範囲外（別行）: NAME_ONLY の委員会で非委員に `CommitteeResponse` の全項目を返している件、`scope_type=COMMITTEE` を受ける他ドメインの ID 指定 API。
- 契約は `CommitteeExistenceOracleContractIT`（全 EP × 主体、不可視と不在の応答のバイト等価）と `CommitteeExistenceOracleLockOrderTest`（Controller 経由で、不可視の要求でロック・副作用なし）が固定する。

**ブログ記事の書込系への適用（CMP-261125-2033）**: ブログ記事の書込系 ID 経路（更新・削除・公開・自動保存・複製・リビジョン復元・プレビュートークン・public-visible・共有・セルフレビュー・一括操作）は、`BlogPostViewAccessGuard#assertWritableOrHide`（書込の門）で「書込可（作者本人・スコープ ADMIN/DEPUTY_ADMIN）→ 通す（閲覧判定はしない。管理者は閲覧できない他人の下書きも編集できる）／書込不可で閲覧不可（F00）→ 不存在と同一の 404 `CMS_001`／書込不可で閲覧可 → 403」の順に判定する（閲覧可は記事の属するチーム・組織と記事自体の両方を F00 で閲覧できること。論理削除されたスコープの記事は閲覧不可）。閲覧判定は監査ログを書かない `ContentVisibilityChecker#canView` を使う（cms の書込トランザクションから auth ドメインの監査 Repository に届かせない・D-3T）。一括操作は閲覧できない ID を不存在 ID と同じく skip する。契約は `BlogPostWriteOracleIT` が固定する。

**ブログ記事の読取の ID 経路への適用（CMP-261125-2120）**: 記事 ID を直打ちする読取系の経路は、記事を slug で引く詳細と**同じ判定**で読めない記事を不存在と完全一致（status・`error.code`・`error.message`）させる。判定部品は `BlogPostIdReadGate`（cms・tx なし。他ドメインの Service をそれぞれの取引で呼ぶため、`@Transactional` の外で呼ぶ）。fail-closed（課金判定の null・例外は拒否）。

- みたよ！（`POST`/`DELETE /api/v1/blog/posts/{postId}/reactions`）: `assertReadableById`＝スコープの門（slug 詳細の `BlogScopeAccessGuard#resolveVisibleScopeForDetail` そのもの。スコープの実在・ACTIVE〔PROVISIONED でない〕・未削除と F00 TEAM/ORGANIZATION。アーカイブは SYSTEM_ADMIN のみ）→ 記事の F00 → titleHidden の有料ゲート（SYSTEM_ADMIN のみ迂回。titleHidden=false のロック中は許可）。拒否は 404 `CMS_001`。作者本人もスコープを見られなければ拒否する。拒否時は行を増減しない。
- 公開コメント（`GET`/`POST /api/v1/public/blog-posts/{postId}/comments`）: `isPublicCommentTarget`＝公開ページの記事詳細と同じ条件（記事が PUBLIC・PUBLISHED・public_visible、スコープが公開状態〔PUBLIC・ACTIVE・未アーカイブ・未削除〕、titleHidden の有料ゲート。個人記事は対象外）。拒否は閲覧者・ロールによらず 404 `PUBLIC_008`。判定は Controller で行う（`PublicPostCommentService` の取引の外）。
- 公開ページの記事一覧（`GET /api/v1/public/(teams|organizations)/{id}/posts`。ID 経路ではないが同じ存在オラクルを持つ）: 公開ページの記事詳細と同じ範囲に揃え、titleHidden の有料ゲートを満たさない記事を一覧と件数（`totalElements`・`totalPages`）から除く（`BlogPostPublicListReader`。課金済み・SYSTEM_ADMIN には出す。titleHidden=false のロック中は出す。判定不能は除外）。一覧の取得は publicview の取引の外で行う（ALIC-1）。
- 契約は `BlogPostListScopeVisibilityIT` の `ReactionIdRouteOracle` / `PublicCommentIdRouteOracle` と `BlogPostPublicListPaywallIT`（公開一覧。取引を張らず本番と同じく一覧を取引外で動かす）（実在 ID と不在 ID の応答を並べて比較し、絶対値も固定。ロール横断表を含む）。有料ゲート判定 `GET /api/v1/content-gates/check` へのスコープ判定の追加は後続（同戦役の範囲B）。

**お知らせ一覧への適用（CMP-261206-1822）**: お知らせ一覧 API（`GET /api/v1/teams/{teamId}/announcements`・`GET /api/v1/organizations/{orgId}/announcements`）は、在籍で弾かず可視性で絞る設計（F02.6 §6.2.1）のため、従来は不在・準備中・論理削除・アーカイブ・公開範囲外のスコープでも 200（`PUBLIC` だけ、または 0 件）を返し、不在 slug の 404 との差がスコープの存在オラクルだった。入口の Controller で `AnnouncementScopeAccessGate#assertVisible`（social ドメイン・`@Transactional` なし）を「門 → `RoleResolver#resolveViewerRoleForPreview` → Service」の順に呼び、`BlogScopeAccessGuard#resolveVisible` の数値 ID 経路と同じ順で判定する: チームは `TeamService#assertActiveTeamExists` → `ContentVisibilityChecker#canView(TEAM)`、組織は `OrganizationService#assertActiveOrganizationExists` → `canView(ORGANIZATION)`。拒否・判定中の例外・扱わないスコープ種別・ID 欠落はすべて、不在 slug・不在 ID と同一の 404 `COMMON_005`（status・`error.code`・`error.message` が完全一致）に畳む（fail-closed）。準備中・論理削除は SYSTEM_ADMIN でも 404（実在確認が先）。`cursor`・`limit` は Controller が文字列で受けて門の後に解釈し（数値でなければ従来の型変換エラーと同じ 400 `COMMON_001`）、組織一覧の継続トークンの検査（400 `COMMON_001`）も門より後に置く。型変換を門より前に走らせると、実在するが見えない slug に非数値の `cursor` を付けたときだけ 400（不在 slug は 404）となり実在オラクルが残るため、見えない・不在のスコープには数値 ID・slug のどちらで非数値を付けても 404 のままにする。門は Service（クラス単位 readOnly tx）の中で呼ばない（D-3T）。契約は `AnnouncementScopeAccessGateTest`・`AnnouncementFeedScopeGateIT`（数値 ID と slug の両方・U1〜U4 のロール横断）・`AnnouncementFeedUnauthenticatedIT`（U0。実フィルタでトークン無しは一律 401）が固定する。範囲外（後続）: 書き込み系 EP（お知らせ化・解除・ピン留め・既読）への門、本文プレビュー、組織お知らせの宛先限定と委任資格者の扱い。

**お知らせ化の元投稿 ID への適用（CMP-261202-1137）**: お知らせ作成 API（`POST /api/v1/teams/{teamId}/announcements`・`POST /api/v1/organizations/{orgId}/announcements`）の body の `sourceId` は、別ドメインの子リソース（ブログ記事・掲示板スレッド・タイムライン投稿・回覧・アンケート・委員会配信ログ）を指す個別 ID であり、拒否応答の差がそのまま実在・所属のオラクルになる。そこで、元の不在・非公開・他スコープ（スコープ種別の取り違えを含む）・個人ブログ／ソーシャルプロフィール投稿・作成資格なし（著者本人でも ADMIN 以上でもない）を区別せず、すべて**不在 ID と同一（status・`error.code`・`error.message`）の 404 `ANNOUNCE_006`** にする（旧 400 `ANNOUNCE_005`・400 `ANNOUNCE_007` は欠番、旧 403 `ANNOUNCE_002` は作成では返さない）。判定順は公開状態（入口 Guard）→ 実在・スコープ・個人ブログ（`AnnouncementSourceResolver`）→ 作成資格 → 重複で、重複の 409 `ANNOUNCE_003` は作成資格がある者だけに返す。拒否理由の種別は debug ログにだけ残し、DB 障害等の非業務例外は不在へ畳まずに伝播させる。トランザクション内の照会先（Repository・他ドメイン Service）は増やしていない（D-3T）。契約 IT は `AnnouncementCreateSourceConcealmentIT`（記事状態×操作者区分×TEAM/ORG で不在 ID 応答と比較）。**作成 API の入口でのスコープの門**（不在・準備中・アーカイブ・公開範囲外のスコープの秘匿）と、**作成者のスコープ在籍要件**はこの適用の範囲外で、別台帳で扱う。

### 3.4 広告（F09.7 / F09.17・IP レート制限あり）
`POST /api/v1/ads/*/click`、`GET/POST /api/v1/ads/unsubscribe`、`GET /api/v1/ads/pixels/open`。

### 3.5 エラー追跡・内部
`POST /api/v1/error-reports`、`GET /api/v1/active-incidents`、`POST /api/internal/ssr-logs`（コントローラが内部トークン検証）。

### 3.6 外部 webhook（署名検証で認証＝JWT 非依存）★本 Phase で新規追加
これらは **JWT を持たない外部システムが叩く** ため、`.authenticated()` 反転時に **必ず permitAll へ追加**しないと決済・メール・LINE 連携が即死する。各エンドポイントは Controller 内で署名/トークン検証を行う。

| パス（実パス） | 許可リストパターン | メソッド | コントローラ | 検証方式 |
|---|---|---|---|---|
| `/api/v1/webhooks/stripe` | `/api/v1/webhooks/stripe` | POST | `payment/StripeWebhookController`（`@PostMapping("/stripe")`） | `Stripe-Signature` ヘッダー |
| `/api/v1/webhooks/stripe/ad-invoices` | `/api/v1/webhooks/stripe/*` | POST | `advertising/StripeAdInvoiceWebhookController`（`@PostMapping("/ad-invoices")`） | `Stripe-Signature` ヘッダー |
| `/api/v1/webhooks/stripe/connect` | `/api/v1/webhooks/stripe/*`（**既存 `*` で被覆済・新規許可不要・SecurityConfig 変更不要**） | POST | `payment/StripeWebhookController`（`@PostMapping("/stripe/connect")`・F22.1 謝礼決済 P2-a 実装済） | `Stripe-Signature` ヘッダー（Connect 用シークレット `STRIPE_CONNECT_WEBHOOK_SECRET` で**別シークレット**として検証） |
| ~~`/api/v1/webhooks/ses`~~ | **廃止（F09.6 Phase 8a）** | — | — | **SQS 内部認証へ移行**（下記注記参照） |
| `/api/v1/line/webhook/{webhookSecret}` | `/api/v1/line/webhook/*` | POST | `line/LineWebhookController`（`@PostMapping("/{webhookSecret}")`） | LINE 署名（`X-Line-Signature`。常に検証し、不正なら存在しない URL と同じ 400 `LINE_003`）+ パスシークレット（BE が作る 32 バイトの乱数。LINE へ貼る URL として ADMIN / DEPUTY_ADMIN にだけ表示する） |
| `/api/v1/webhooks/incoming/{token}` | `/api/v1/webhooks/incoming/*` | POST | `webhook/IncomingWebhookController`（`@PostMapping("/api/v1/webhooks/incoming/{token}")`） | パストークン（DB 照合）。URL は作成の応答で ADMIN / DEPUTY_ADMIN に一度だけ返す |

> **SES バウンス/苦情通知の SQS 移行（F09.6 Phase 8a）**: 旧 `POST /api/v1/webhooks/ses`（permitAll・SNS 署名検証なし）は廃止し、`SES → SNS Topic → SQS Queue → @SqsListener`（`directmail/listener/SesNotificationSqsListener`）方式へ移行した。HTTP 受け口を排したことで偽造バウンス注入・SubscribeURL の SSRF が構造的に不可能になり、アプリ側の SNS 署名検証も不要化した。SQS は AWS 内部認証（SigV4）+ キューアクセスポリシー（送信元 SNS Topic を限定）で認証する。SecurityConfig の当該 permitAll 行は撤去済み（deny-by-default 対象に復帰）。

> 実装注記: Stripe 系は 2 つの異なるパス（`/stripe` と `/stripe/ad-invoices`）があるため、`POST /api/v1/webhooks/stripe` と `POST /api/v1/webhooks/stripe/*` の**両方を明示的に**許可する（`/**` 再帰は使わない）。LINE と incoming はパス末尾にシークレット/トークンを持つため `*`（1 階層）で許可する。**F22.1 謝礼決済（Phase 2 後半）の Connect Webhook `/api/v1/webhooks/stripe/connect` は、この `/api/v1/webhooks/stripe/*`（1 階層 `*`）許可で被覆されるため、許可リストへの新規追記は不要**（署名検証は Connect 用シークレットで別途実施）。

> 逆に、以下は **ユーザー認証必須**（permitAll に入れない。`.authenticated()` がカバー）:
> `/api/webhooks/incoming`（トークン管理・ADMIN）、`/api/webhooks/endpoints`、`/api/webhooks`（配信ログ）、`/api/api-keys`、`/api/v1/users/me/stripe-connect`。

---

### 3.7 メンテナンス状態の公開と遮断（CMP-261224-2207・2026-12-25）

| パターン | メソッド | コントローラ | 公開理由・ガード |
|---|---|---|---|
| `/api/v1/public/maintenance-status` | GET（exact） | `admin/PublicMaintenanceStatusController` | 未ログインの画面（SSR を含む）が停止の案内と予告を出すため。返すのはモード・終了予定・24時間以内の予定のタイトル／本文／開始／終了／モードだけで、内部 ID・作成者・運営向けの覚え書き・テナントのデータを含まない（専用 DTO。`PublicMaintenanceStatusIT`） |

- **レート制限**: `PublicApiRateLimitFilter` の専用枠 `MAINTENANCE_STATUS`（未ログイン 300回/分/IP、ログイン済み 120回/分/利用者。Valkey 停止中は通す）。全画面が定期的に読むため、他の公開 API の枠と共用しない。SSR から読むと SSR サーバーの IP に集まる
- 予定を読めないときも 200 で現在のモードを返し、予告は空にする
- 両モードで通す GET に `/api/v1/users/me`（厳密一致・GET のみ）を含む。これは公開ではなく、認証は従来どおり必要（画面が運営者かどうかを知る唯一の応答のため、停止の対象から外す）
- `/api/v1/system-admin/maintenance-mode` は §4 の `/api/v1/system-admin/**`（SYSTEM_ADMIN）で守る
- `MaintenanceModeFilter`（CORS の直後・JWT 認証の前）は**認可ではなく停止の制御**で、ロールを見ない。通した要求の認可は従来どおり後段が行い、SYSTEM_ADMIN を素通しさせる分岐は持たない。通す対象は [F10.1](../features/F10.1_admin_dashboard.md) §5「稼働モード（メンテナンスモード）」

---

## 4. 明示的ロール制限（sensitive prefix）

許可リストでも `.authenticated()` でもなく、**ロール必須**を明示するパス。フォールバック反転後も二重ガードとして明示する。

| パターン | 要求ロール |
|---|---|
| Actuator（Health 以外: info/metrics/prometheus/caches/threaddump/loggers） | `SYSTEM_ADMIN` |
| `/api/v1/admin/age-group-settings/**` | `SYSTEM_ADMIN` |
| `/api/v1/system-admin/gdpr/**` | `SYSTEM_ADMIN` |
| **`/api/v1/system-admin/**`**（包括）★本 Phase で追加 | `SYSTEM_ADMIN` |
| `/api/v1/resumes/**` | `authenticated()`（本人のみ・F01.10） |

> `/api/v1/system-admin/**` の包括ルールを追加することで、`SecurityConfig.java:173-178` の TODO（email-outbox 等の system-admin API が permitAll フォールバック依存）を解消する。Controller 側 `@PreAuthorize` と合わせ二重ガードとなる。

---

## 5. WebSocket（/ws）

`/ws` のハンドシェイクは `WebSocketConfig` で `setAllowedOriginPatterns(<mannschaft.allowed-origins の列挙>)`（ワイルドカード不使用）の上、`WebSocketAuthChannelInterceptor` が STOMP CONNECT 時に認証ソースを確定する（詳細・正本: [`websocket_external_broker_valkey.md`](../architecture/websocket_external_broker_valkey.md) §2.3.1／§2.3.2）。

- ハンドシェイク自体（HTTP アップグレード）は SecurityFilterChain を通る。`.authenticated()` 反転後にハンドシェイクが 401 で弾かれないことを **実装時に必ず確認** し、必要なら `/ws` を許可リストへ追加する（認証は STOMP CONNECT の interceptor が担うため、ハンドシェイクの permitAll は設計上許容）。

#### WebSocket 認証の二層構造

WebSocket は以下の二層で認証を行う:

1. **ハンドシェイク層（HTTP Upgrade）**: `permitAll()`
   - SockJS／生 WebSocket のハンドシェイクは HTTP リクエストのため、Spring Security のフィルターチェーンを通る
   - ハンドシェイク自体は許可するが、`JwtAuthenticationFilter` が HttpOnly Cookie（`access_token`・`SameSite=Strict`）を検証し、成功すればその Authentication がセッション Principal になる
   - Origin は `mannschaft.allowed-origins` の列挙のみ許可（同一サイトの別ポートも拒否）。CSWSH 対策のためこの制限と Cookie の SameSite は緩めない

2. **STOMP CONNECT 層（メッセージング）**: 認証ソースの確定（CMP-261104-0337 改訂）
   - CONNECT の `Authorization: Bearer <値>` が有効ならそれを採用（Cookie と別ユーザーでも Bearer 優先）
   - 値のある Bearer が無効なら Cookie へ切り替えず、`x-error-code: UNAUTHENTICATED` の ERROR フレームで接続を拒否する
   - Bearer が無い／空の `Bearer ` のときは、ハンドシェイクで確立した認証済み Authentication（匿名は除外）を採用する
   - いずれの場合も Principal 名と session 属性 `userId` を同一ソースから同時に設定する。資格情報が何も無ければ匿名接続（購読ごとに各 Interceptor が認可する）
   - SUBSCRIBE 拒否は `x-error-code`（`UNAUTHENTICATED`／`FORBIDDEN`／`INVALID_DESTINATION`）で理由を返す

#### WebSocket の宛先ポリシー（SEND・SUBSCRIBE の宛先の形）

認証の直後・各購読認可の前に `StompDestinationPolicyInterceptor` が既定拒否で縛る（CMP-261205-1531。正本: [`websocket_external_broker_valkey.md`](../architecture/websocket_external_broker_valkey.md) §2.7）。

- クライアントが送るサーバ専用コマンド（`MESSAGE`・`CONNECTED`・`RECEIPT`・`ERROR`）は宛先を問わず `FORBIDDEN` で拒否する。`StompDecoder` はこれらを拒まず、とくに `MESSAGE` はそのままブローカーが購読者へ配るため、SEND だけの検査を迂回した偽メッセージ注入になる。判定はコマンド名でなくメッセージ型（`SimpMessageType`）で行い、配信型は「コマンドが SEND かつ宛先が `/app/`」だけを通す
- クライアント SEND は `/app/` 宛てだけを許す。`/topic`・`/queue`・`/user` へのブローカー直送は、購読者への偽メッセージ注入（なりすまし）になるため `FORBIDDEN` で拒否する
- SUBSCRIBE はワイルドカード（`*` `?` `{` `}`）・非正規形・`/queue/...` の直接購読・許可リスト外を `INVALID_DESTINATION` で拒否する。パターン購読は各購読認可（厳密一致）を迂回して他者宛ての配信を盗聴できるため
- 新しい配信先を足すときは許可リストと番人 `StompDestinationPolicyGuardTest` の配信元表を同時に更新し、購読認可が要るかを必ず判断する
- チャットは本文 `/topic/channels/{id}` とイベント `/topic/channels/{id}/events` の両方を、**REST の閲覧認可と同一の述語**（`ChatChannelAccessGuard#canViewChannel`。REST の `checkChannelViewAccess` と述語本体を共有する真偽値版）で購読認可する（イベントは非公開チャネル・DM の存在や kick された userId を運ぶ）。メンバーシップ制の種別はメンバー行、大会・ディビジョンチャットは大会連絡スペースの閲覧権、イベントチャットはイベントスコープのメンバー、村ロビーは村の現役メンバーを要求し、未知種別は拒否する。WS 層で独自の述語を持たない（経路ごとに認可がずれるのを防ぐ）。入力中通知 `/app/chat.typing` も同じ判定（`ChatChannelStompAccess`）で送信者を確かめ、閲覧できない利用者の通知は配信しない
- **既知課題**: チャネルの認可は SUBSCRIBE 時だけで、kick・退出の時点でサーバは成立済みの購読を外さない。kick・退出された利用者は、それ以前に成立した本文購読 `/topic/channels/{id}` で新しい本文を受け続けられる（修正前からの既存挙動）。kick・退出時にサーバ側で該当セッションの購読を外す対応を台帳で追跡している
- `/topic/corkboard/{id}`・`/topic/villages/{uuid}/lobby/presence` は購読認可を持たない（範囲外機能。安全性は拡張スコープの閉鎖キー OFF に依存）。閉鎖キーを ON に戻す前に購読認可を実装すること

**注意**: `mannschaft.allowed-origins`（`MANNSCHAFT_ALLOWED_ORIGINS`）は本番環境では本番ドメインに限定すること。ワイルドカードを持ち込まないこと。

---

## 6. 移行手順とロールバック

### 移行手順
1. **監査**: 全 `@RestController` の全マッピングを列挙し、各エンドポイントを「公開（許可リスト要）/ 認証必須 / ロール必須」に分類
2. **許可リスト確定**: §3 の表に漏れがないか照合（特に webhook・OAuth コールバック・公開 GET）
3. **明示ルール追加**: §4 の sensitive prefix を追加
4. **反転**: `.anyRequest().permitAll()` → `.anyRequest().authenticated()`
5. **テスト**: §6.2 の統合テストで担保
6. **段階確認**: ステージング環境で webhook・公開ページ・WebSocket の疎通確認

### 6.1 監査の実施方法
```
grep -rn "@RequestMapping\|@GetMapping\|@PostMapping\|@PutMapping\|@PatchMapping\|@DeleteMapping" backend/src/main/java --include=*Controller.java
```
で全マッピングを抽出し、§3 許可リストに無いものは全て認証必須であることを確認する。

### 6.2 担保するテスト（統合テスト）
- **公開到達**: webhook 3 系統（Stripe / LINE / incoming。SES は F09.6 Phase 8a で SQS 移行・HTTP 廃止）・主要な `/api/v1/public/**` GET が **未認証で 2xx/正常系** に到達すること
- **保護**: 代表的な認証必須エンドポイント（例: `/api/v1/users/me`、適当な org/team API）が **未認証で 401/403** になること
- **ロール**: `/api/v1/system-admin/**` が一般ユーザートークンで **403** になること

### 6.3 金銭系 Service の認可入口の番人（CMP-261012-2337）

`MoneyServiceAuthzEntryArchTest`（ArchUnit。既存の違反は凍結し、新しい違反だけを落とす）が保証するのは次の 2 つ（保証範囲 S1）。

1. Controller の Mapping メソッドが認可のない金銭メソッドを直接呼ぶ口には、その EP 自身に局所の認可がある（β1）。
2. 認可のない金銭メソッドが、本番のどこからも呼ばれないまま置かれていない（γ）。

Controller → 登録した Facade → tx 本体の経路は既存の番人 `AuthzTxFacadeRegistryArchTest` が受け持つ。
Controller 以外の部品を経由する経路、認可した ID と金銭メソッドに渡す ID の一致、認可と呼び出しの順序は**対象外**であり、
この番人が緑でも越境が無いことの証明にはならない。注釈の無い抽象基底クラスから継承した Mapping、interface の default
メソッドの Mapping、`@RestController` をメタ注釈にした独自注釈も現状は検出されない（CMP-261230-0815 で塞ぐ）。対象外の全一覧と定義は
[`docs/conventions/backend/30-arch-guard-tests.md`](../conventions/backend/30-arch-guard-tests.md) を参照。

### 6.4 ロールバック
反転は `SecurityConfig` の **1 行変更**（`.authenticated()` ⇔ `.permitAll()`）。本番で想定外のエンドポイントが弾かれた場合、即座に `.permitAll()` に戻して影響を止め、許可リストの漏れを修正してから再反転する。

---

## 7. 実装時の確認事項（反転前チェックリスト）

> 🟢 **反転実施済み（#1266・2026-06-02）**: 以下のチェックリストは実施時に確認済み。

deny-by-default 反転は以下を実装時に確認してから行う（いずれも §6 監査の一部）。

- [x] OAuth コールバックの実パスが `/api/v1/auth/oauth/**` でカバーされているか（カバー外なら許可リストへ追加）
- [x] `/ws` ハンドシェイクが反転後も 401 で弾かれないか（`/ws/**` を permitAll へ追加済み。STOMP CONNECT の interceptor 認証は維持）
- [x] §3 許可リストに無い未認証前提エンドポイント（公開 GET・コールバック等）の取りこぼしが無いか

---

## 8. 今後の拡張（スコープ外・意思決定済み）

- **Swagger UI / `/v3/api-docs` の本番遮断**: 情報露出（A05）の観点から **本番では無効化する方針**（`springdoc.swagger-ui.enabled=false` 等を prod プロファイルで設定、または LB/リバースプロキシで遮断）。具体的な遮断機構の実装は本 Phase のスコープ外とし、本番セットアップ手順（`docs/operations/`）で対応する

---

## 9. 変更履歴

| 日付 | 変更 |
|---|---|
| 2026-12-30 | §6.3 に、番人が現状は検出できない Mapping の書き方3種を追記した（CMP-261012-2337） |
| 2026-12-29 | §6.3 に金銭系 Service の認可入口の番人と保証範囲 S1 を追記し、ロールバックを §6.4 へ繰り下げた（CMP-261012-2337） |
| 2026-12-25 | §3.3.2 に「ファイル共有（チーム・組織・個人）の ID 起点の経路への適用」を追記（CMP-261222-1959）。フォルダ ID 起点の読み取り、フォルダ管理、共有リンクの一覧・作成・削除で、中身を見られない者を不在 ID と同一の 404 にし、同じスコープ内の権限不足（最低可視ロール不足・管理権限の無い在籍者）は 403 のまま |
| 2026-12-07 | §3.3.2 に「お知らせ化の元投稿 ID への適用」を追記（CMP-261202-1137）。お知らせ作成 API の `sourceId` の拒否（不在・非公開・他スコープ・個人ブログ・作成資格なし）を不在 ID と同一の 404 `ANNOUNCE_006` にそろえ、`ANNOUNCE_005`・`ANNOUNCE_007` を欠番にした。作成資格の判定を重複判定の前へ移した。作成 API 入口の門・在籍要件は別台帳 |
| 2026-12-06 | §3.3.2 に公開ページの記事一覧の titleHidden 除外を追記（CMP-261125-2120 ALIC-1）。一覧・詳細・コメントで見える範囲を一致させ、件数からも存在が分からないようにする |
| 2026-12-05 | §3.3.2 にブログ記事の読取の ID 経路（みたよ！・公開コメント）の適用を追記（CMP-261125-2120）。slug 詳細・公開ページ詳細と同じ判定（スコープ・記事の F00・titleHidden の有料ゲート）を `BlogPostIdReadGate` に置き、拒否を不存在と完全一致させる |
| 2026-12-06 | §3.3.2 に「お知らせ一覧への適用」を追記（CMP-261206-1822）。お知らせ一覧 API の入口にスコープの門（`AnnouncementScopeAccessGate`）を置き、不在・準備中・論理削除・アーカイブ・公開範囲外のチーム／組織を不在 slug と同一の 404 `COMMON_005` にする |
| 2026-12-06 | §3.3.2 に課金ゲート判定 API（gate-check）への適用を追記（CMP-261125-2120）。所有スコープの状態・可視性を門 `ContentGateScopeGate` で管理者の素通しより前に判定し、不在・PROVISIONED・論理削除・アーカイブ・公開範囲外のスコープと、開始前・期限切れのお知らせを不在 ID と同一の 404 `PAYMENT_015` にする。Resolver・門・F00 の例外は別コードを含めすべて `PAYMENT_015` に畳む |
| 2026-12-05 | §5 WebSocket のチャット購読認可・入力中通知を、全種別で REST の閲覧認可と同一の述語へ委譲する旨に改め、kick・退出後も既存の本文購読が残る既知課題を追記（CMP-261205-1531・再検分の対応） |
| 2026-12-05 | §5 WebSocket の宛先ポリシーに、クライアントが送るサーバ専用コマンド（`MESSAGE` 等）の拒否とメッセージ型での判定、チャットイベントの購読認可、入力中通知の所属検査、範囲外の無認可宛先の扱いを追記（CMP-261205-1531・独立検分の対応） |
| 2026-12-05 | §5 WebSocket に宛先ポリシー（クライアント SEND の `/app/` 限定・SUBSCRIBE のワイルドカード／非正規形／`/queue` 直接／許可リスト外の拒否）を追記（CMP-261205-1531） |
| 2026-12-02 | §3.3.2 に committee 軸（`CommitteeAccessGuard`）の行と、委員会（F04.10）の EP 別許可主体表を確定（CMP-261125-2349）。不可視（他テナント・組織非所属の SYSTEM_ADMIN・残存所属・HIDDEN の非関係者）と不在を同一の 404 にし、委員会の非メンバーの書込を 404、役職不足を 403 とする。委員会では SYSTEM_ADMIN の短絡を置かない（戦役Z） |
| 2026-06-12 | **ステータス追従**: §1 の「移行する（予定）」記述を「移行した（実施済み）」に更新。解決済み課題に取り消し線と根治済み注記を追記。§7 チェックリストを `[x]` 済みに更新。裏取り根拠（`SecurityConfig.java` への `anyRequest().authenticated()` 確認）を記載 |
| 2026-11-04 | §5 WebSocket: 実装と乖離していた記述（`setAllowedOriginPatterns("*")`・ERROR ネイティブヘッダ）を実態へ是正し、CONNECT の認証ソース優先順位（有効 Bearer ＞ Cookie 認証ハンドシェイク ＞ 匿名、無効 Bearer は拒否）と ERROR フレームの `x-error-code` 約束事を追記（CMP-261104-0337） |
| 2026-05-26 | 新規作成。deny-by-default 移行設計、webhook 許可リスト、system-admin 包括ルールを定義 |
| 2026-06-02 | §5 に WebSocket 二層認証モデル（ハンドシェイク層 permitAll／STOMP CONNECT JWT 必須）と `setAllowedOriginPatterns` の本番ドメイン限定要件を追記。§3.6 の Stripe webhook 許可リスト記述を `/**` 再帰禁止・両パス明示に修正。§3.3 の根治記録に `/public/market/categories` 新設・旧 API 維持・FE 修正済みの詳細を追記 |
| 2026-06-13 | §3.6: SES バウンス/苦情通知を HTTP webhook（`/api/v1/webhooks/ses`・permitAll・SNS 署名検証なし）から SQS 内部認証方式（SES→SNS→SQS→@SqsListener）へ移行（F09.6 Phase 8a）。HTTP 受け口廃止・permitAll 撤去・SSRF/偽造注入の構造的排除。webhook 系統を 4→3（Stripe/LINE/incoming）に更新 |
| 2026-07-18 | **認可根治 早馬（todo コメント・越境 BOLA/IDOR 閉塞）**: `TeamTodoController`/`OrgTodoController` のコメント EP（`listComments`/`addComment`/`updateComment`）が受け取った path の teamId/organizationId を Service へ渡さず、`TodoCommentService` は `verifyTodoExists`（存在確認のみ）しか行っていなかったため、TODO の内部 id を知る認証ユーザーが所属外チーム/組織のコメントを read/write できる BOLA/IDOR が Team/Org 両側で成立していた。**根治は Service 層の scope 非束縛を潰す方針**: Controller は path scope（`TodoScopeType` + 内部 teamId/orgId）を Service へ渡し、`TodoCommentService.verifyScopeAndMembership` が (1) 対象 TODO が path scope に属することを束縛（不一致は `TODO_010 NOT_FOUND`→404 で存在秘匿）、(2) `accessControlService.checkMembership`（`ScopeType` 単位）で非メンバーを 403（`COMMON_002`）にする、の二段で認可する。兄弟 `addAssignee` は `assertTodoScope`（scope 束縛）だけで membership を検証しないため、scope 束縛のみでは非メンバーが正しい teamId/orgId を推測すると通ってしまう（※ `TeamTodoController`/`OrgTodoController` の他の TODO 系 EP も同様に membership 未検証の残穴があり、本早馬の対象外。別途 Wave で棚卸し要）。`deleteComment` は `isAdminOrAbove` で認可済みのため対象外。**番人（`AuthzControllerGuardArchTest`）との関係**: 本修正は認可を **Service 層**で行い、Controller 側は引き続き `commentService.*`（`*AccessService`/`*AccessGuard` でない）を直接呼ぶだけなので、番人の認可シグナル（Controller から `AccessControlService`/`*AccessGuard`/`*AccessService` への直接呼び出し）には該当しない。したがって当該 6 EP は凍結ストア（`archunit_store`）から外れず **凍結継続（Ph3 のまま）**。BOLA は実効的に閉塞するが「Controller に認可到達マーカーが立つ」わけではない点に注意（凍結解除したい場合は将来 Controller 側で `*AccessGuard` 経由に寄せる Ph3 マーカー付与が必要）。契約テスト `TodoCommentScopeContractIT`（Team/Org 各: 非メンバー 403／別 scope メンバー 403／越境 id 404 秘匿／正当 200-201 の各象限）＋`TodoCommentServiceTest`（scope 不一致 404・非メンバー 403）で担保 |
| 2026-07-17 | **認可根治 Wave5 早馬（facility ドメイン・重大 BOLA/IDOR 根治）**: `FacilityBookingService`/`FacilityService` 等が `AccessControlService` を注入すらしておらず、F09.5 共用施設予約の全 EP（施設 CRUD・予約 CRUD/承認/取消/チェックイン/PDF・設定・統計・ルール/料金/備品・支払い）で認可が皆無だった（任意ログインユーザーが `bookingId`/`facilityId` 総当りで他組織・他チームの予約者 ID・利用目的・料金・支払を read/承認/取消/削除できた）。`FacilityAccessGuard` を新設し全 Controller の public 入口で認可を敷いた（`feedback_authz_gate_on_public_entry_not_shared_method` 準拠。内部 finder は非対象）。**entity 由来 scope**（予約は `booking → facilityId → SharedFacilityEntity.scopeType/scopeId` を辿る）で認可し、URL パスの scope と食い違う越境 id は 404（`FACILITY_001`/`FACILITY_006`）で存在秘匿（`GlobalExceptionHandler` へ 404 マップ追加。従来 WARN 既定 400 で存在漏洩していた欠陥も是正）。粒度は read=`checkMembership`／write=`checkAdminOrAbove`／予約の更新・取消のみ `checkOwnerOrAdmin`（本人操作温存）。**機微データはさらに締める**（マスター御裁可）: 統計 `/stats`（売上・プラットフォーム手数料）は **ADMIN 限定**（`checkAdminOrAbove`）、予約単位の支払い取得 `/bookings/{id}/payment`（支払額・方法）は **予約者本人 or ADMIN**（`checkOwnerOrAdmin`）。チェックイン/完了は当面 ADMIN 限定の安全既定を維持（「設定で選べる」は設定トグル＋DDL＋FE を要する別機能ゆえ後日フォローアップで正規実装）。契約テスト `FacilityScopeContractIT`（非メンバー 403／越境 404／正当 200 の 3 象限）で担保 |
| 2026-12-25 | §3.7 を追加: メンテナンス状態の公開 API（`/api/v1/public/maintenance-status`・専用のレート制限枠）と、遮断フィルタが認可を代替しないこと（CMP-261224-2207） |
| 2026-12-23 | §3.3.2 の「slug の実在は非機密」注記に、サポーター申請の入口 API（CMP-261010-1128）が新設 API として一律 404 の契約に従い、本判断を拡張しないことを追記 |
