# 認可の入口契約 対応表（掲示板・タイムライン）

> 戦役: CMP-261216-0851「認可の根治 第一陣」
> 作成: 2026-12-16（origin/main `3bc894d02f` 時点のコードを読んで作成）
> 位置づけ: 認可の入口を型で一本化する設計と、機械巡回試験の**共通入力**。設計の提案はしない。この文書は現状の記録である。
> 関連: [`01_authorization_baseline.md`](01_authorization_baseline.md)（§2 多層防御、§3.3.1 一覧の存在オラクル契約、§3.3.2 `ScopeConcealingAccessGate`）、[`authz_controller_guard_wave5.md`](authz_controller_guard_wave5.md)（番人 `AuthzControllerGuardArchTest`）、[`README.md`](README.md) §4.2（認可マーカー4種）

## 0. 読み方と前提

- **根拠の書き方**: コード位置は `backend/src/main/java/com/mannschaft/app/` を起点とした `パス:行` で書く。行は上記コミット時点の値。
- **推測で埋めていない**。コードで確かめられなかったもの、または試験で裏を取っていないものは「**未確定**」と書く。「疑い」と書いたものはコードを読んだ結果だが、試験や実機での再現はしていない。
- **実行段の略号**: `F`＝Security Filter（`SecurityConfig`）、`I`＝HandlerInterceptor、`A`＝引数解決（`ScopeSlugIdConverter`、`ExtendedScopeTypeBodyAdvice`、`@Valid`、型変換）、`C`＝Controller 本体の中の解決処理（`BulletinScopeIdResolver`、`TimelineScopeIdResolver`、`ScopeType.fromPathSegment` など）、`S`＝Service／門。bulletin と timeline の Controller には `@PreAuthorize`、`@RequireFeature`、`@AuthorizedByPathConfig` が一つも無い。そのため、`@PreAuthorize` の段で拒否される行は無い。
- **未認証**: 公開の2行を除くすべての行は、`SecurityConfig` の `.anyRequest().authenticated()`（`config/SecurityConfig.java:582`）によって F 段で **401（本文なし・error.code なし。`HttpStatusEntryPoint`、同 `:596`）** になる。表の「未認証」列はこの値の再掲である。
- **拒否応答の列の意味**
  - 「所属なし」＝ 認証済みだが、対象スコープ（パスで指定したスコープ、または資源の持ち主スコープ）に在籍していない利用者。
  - 「越境」＝ 自分が所属するスコープのパスで、別のスコープの資源 ID を指した場合。パスにスコープを持たない ID 指定の経路では「所属なし」と同じ事象になるため、「＝所属なし」と書く。
  - 「不在」＝ 資源 ID（またはスコープ）が存在しない、または論理削除済みの場合。掲示板のスレッド・返信・カテゴリ・アーカイブフォルダの Entity には `@SQLRestriction("deleted_at IS NULL")` があり、論理削除済みは不在と同じに扱われる。
- **error.code の写像**（`common/GlobalExceptionHandler.java`）
  - `BusinessException` は STATUS_MAP の値を使い、そこに無ければ Severity から決まる（WARN→400）。
  - `ResponseStatusException` は 404→`COMMON_005`、403→`COMMON_002`、400→`COMMON_001`。
  - 型変換の失敗は、slug を許す位置なら 404 `COMMON_005`、それ以外は 400 `COMMON_001`。
  - **`IllegalArgumentException` 専用のハンドラは無い**ため、汎用ハンドラが 500 `COMMON_999` を返す。

### 0.1 共通注（表の中では「注Pn」「注Gn」「注Tn」として参照する）

**注P — スコープ付きパス `/api/v1/{scopeType}/{scopeId}/bulletin/**` の掲示板**

- **注P1 未知の scopeType**: 文字列（例: `foo`）は `ScopeType.fromPathSegment`（`bulletin/ScopeType.java:50-62`）が `IllegalArgumentException` を投げる。Controller はこれを捕捉しないので、**500 `COMMON_999` になる疑い**がある（C 段、試験未実施）。
- **注P2 閉鎖中の拡張種別**: 閉鎖中に `villages`・`tournaments` などが来ると、`ExtendedScopeTypeInterceptor`（`common/featuregate/ExtendedScopeTypeInterceptor.java:26`）が 403 `FEATURE_GATE_001` を返す（I 段）。開放中であっても、`BulletinScopeIdResolver#requirePathAddressableScope`（`bulletin/service/BulletinScopeIdResolver.java:129-133`）が TEAM・ORGANIZATION・PERSONAL 以外を 403 `COMMON_002` で拒否する（C 段）。
- **注P3 scopeId の解決**（`BulletinScopeIdResolver.java:72-94`、C 段）
  - 数値のときは**存在を確かめずに**そのまま使う。
  - slug は TEAM・ORGANIZATION だけを引き、見つからなければ 404 `COMMON_005`（`ResponseStatusException`）。
  - PERSONAL に slug を渡すと 400 `COMMON_001`。
  - `ScopeSlugIdConverter` はこの経路を通らない。パスがリテラルの `teams`／`organizations` ではなく変数 `{scopeType}` であり、引数の型も String だからである。
- **注P4 所属判定**（S 段）
  - 読みは `BulletinAccessGuard#checkScopeContentAccess`（`bulletin/service/BulletinAccessGuard.java:100-111`）。TEAM・ORG では `ScopeContentAccessGate` が在籍と親チームの上限を見る。PERSONAL では本人一致（`:143`）を見る。
  - 書きは `checkMembershipForWrite`（`:122-132`）。在籍しているかだけを見るので、SUPPORTER・GUEST も通る。
  - 違反は 403 `COMMON_002`。数値の scopeId が存在しないスコープを指しても `isMember=false` となり、同じ 403 になる。
  - したがって**数値の経路では、所属なしと不在が同じ応答になる**（§3.3.1 の型。入力軸で応答が割れない）。
  - **slug の経路では、不在が 404 `COMMON_005`、非所属が 403 `COMMON_002` と割れる**。
  - この2点（数値の経路の一致、slug の経路の割れ）は、**B2 を除く** B1〜B26 の全行に当てはまる。表の欄に書いていない行も同じである。仕分けは §2.5(1) で系統ごとにまとめて行う。
  - **B2 の例外**: B2（スレッド詳細）は `BulletinReadFacade`（`bulletin/service/BulletinReadFacade.java:42-47,119-132`）が、TEAM・ORG の非所属（COMMON_002）と、数値の不在スコープ（パスとスレッドの持ち主スコープの不一致）を、どちらも 404 `BULLETIN_002` に畳み込む。したがって数値の経路は「非所属＝不在＝404 BULLETIN_002」で規約どおりである。slug の経路だけが、不在で 404 `COMMON_005`、非所属で 404 `BULLETIN_002` となり、**status は同じで code が割れる**。
- **注P5 スレッドの逆引き**: `BulletinThreadService#findThreadOrThrow`（`bulletin/service/BulletinThreadService.java:1048`）は `findByIdAndScopeTypeAndScopeId` で引き、下書きの扱いも含めて判定する。越境も不在も 404 `BULLETIN_002` になる。

**注G — ID 指定のグローバル経路 `/api/v1/bulletin/**`**

- **注G1 逆引きと拒否**
  - 資源 ID を `findById` で引き、持ち主のスコープを逆引きする。不在は 404（スレッド `BULLETIN_002`、返信 `BULLETIN_003`、カテゴリ `BULLETIN_001`、添付 `BULLETIN_007`、添付対象 `BULLETIN_025`）。
  - その後、TEAM・ORG の資源ならスコープ付きの Service（注P4）に委ねるので、非所属は 403 `COMMON_002` になる。
  - **越境（＝所属なし）の 403 と不在の 404 が割れ、存在オラクルになる**。
  - 大会・ディビジョンのスコープは、`BulletinTournamentScopeAccessGuard`（`bulletin/service/BulletinTournamentScopeAccessGuard.java:70-273`）が不在と同じコードに秘匿する（CMP-261116-0726 で是正済み）。
- **注G2 閉鎖中の村・大会**: 閉鎖中に村・大会のスレッドを指すと、`BulletinThreadScopeGate#requireOpenForViewer`（`bulletin/service/BulletinThreadScopeGate.java:45-77`）が、**閲覧できる人と本人にだけ** 403 `FEATURE_GATE_001` を返す。見えない人には後続の不在応答がそのまま返る（S 段）。
- **注G3 クエリ・本文の scopeType**
  - クエリの `scope_type` は `ExtendedScopeTypeInterceptor`（I 段）が見る。
  - 本文の `scopeType` は `ExtendedScopeTypeBodyAdvice`（`common/featuregate/ExtendedScopeTypeBodyAdvice.java:37-43`、A 段）が見る。
  - どちらも閉鎖中の拡張種別には 403 `FEATURE_GATE_001` を返す。
  - 未知の値は Controller の `parseScopeType` が 400 `COMMON_001` にする（スコープ付きパスの注P1 とは違う挙動）。
- **注G4 掲示板アンケートの下書き**: 親アンケートが下書きの間は、作成者と、ADMIN、`MANAGE_SURVEYS` を持つ DEPUTY_ADMIN 以外に、不在と同じ応答を返す（`bulletin/service/BulletinSurveyDraftGate.java`）。

**注T — タイムライン**

- **注T1 投稿 ID 経路の Interceptor**: `/api/v1/timeline/posts/**` と `/api/v1/timeline/bookmarks/**` では、`TimelinePostScopeInterceptor`（`TimelinePostScopeWebConfig` が登録）が `postId`／`id` から投稿を引き、`TimelinePostScopeGate` を呼ぶ（I 段）。
  - 読みは `requireOpenForViewer`、書きは `requireOpenForWriter`。
  - 閉鎖中に **VILLAGE の投稿が見える人（書きでは本人も）にだけ** 403 `FEATURE_GATE_001` を返し、見えない人と不在は素通しする。
  - `ExtendedScopeTypeInterceptor` との実行順は**未確定**。
- **注T2 可視性**: `TimelinePostVisibilityAccessGuard#isVisible`（`timeline/service/TimelinePostVisibilityAccessGuard.java:61`）。
  - PUBLISHED 以外（DRAFT・SCHEDULED・HIDDEN）は本人だけが見られる（`:90` `isStatusVisible`）。
  - スコープ別の判定: PUBLIC は全員。TEAM は門。ORG は門、または配下配信。VILLAGE は村の判定。PERSONAL は本人。FRIEND_FORWARD は専用の判定。
  - `requireVisiblePost`（`:123`）は、不在も不可視も 404 `TIMELINE_001` にする。
  - DRAFT の可視性については既存行 CMP-260929-1517 がある。
- **注T3 スコープの読み書き判定**: `TimelinePostService#checkScopeReadAccess`／`checkScopeWriteAccess`（`timeline/service/TimelinePostService.java:461`／`:474`）。
  - PUBLIC は検証しない。TEAM・ORG は門（違反は 403 `COMMON_002`）。PERSONAL は `requireSelfScope`（`:528`）。VILLAGE・FRIEND_* は 403。
  - 数値の scopeId は存在を確かめないので、不在も非所属も同じ 403 になる。
- **注T4 scopeId の解決**: `TimelineScopeIdResolver` は TEAM・ORG の slug を解決し、失敗すると 404 `TIMELINE_001` を返す（C 段）。それ以外の種別は、数値でなければ 0 として扱う。
  - したがって **slug の経路では、不在が 404 `TIMELINE_001`、非所属が 403 `COMMON_002` と割れる**。
- **注T5 投稿の管理判定**
  - 更新・削除・ピン留めは `findPostOrThrow`（`TimelinePostService.java:1630`）で `findById` するだけで、**可視性を見ない**。その後 `TimelinePostAccessGuard#checkCanManage`／`checkCanEdit`（`timeline/service/TimelinePostAccessGuard.java:47`／`:59`）が判定し、拒否は 403 `TIMELINE_002`（NOT_POST_OWNER）。
  - その結果、**見えない投稿（他テナントのもの、他人の下書き）にも 403 が返り、不在は 404 `TIMELINE_001` になる**。
  - STATUS_MAP の注記には「存在は隠さず権限拒否」とある。可視の投稿に 403 を返すのは既存の仕様である。

---

## 1. 区分の定義（5区分）

後続の分類隊が、範囲内の624行に機械的に当てはめるための定義である。**1行に区分を1つだけ付け、「本人性」は区分とは別の属性として記録する**（本人に限る操作は、どの区分にも現れるため）。

### 1.1 判定手順（上から順に評価し、最初に当てはまったものを区分とする）

| 順 | 区分 | 判定条件（見る場所） |
|---|---|---|
| 1 | **公開** | `SecurityConfig` の `permitAll()` matcher に一致する。**または** Controller・メソッドに `@IntentionallyPublic` が付いている。未認証でも 2xx を返しうる経路である。 |
| 2 | **委譲権限つき** | 成功経路のどこかで、**権限名を引数に取る判定**を呼ぶ。対象は `RoleService#hasPermission(…, "<権限名>")`、`AccessControlService#hasPermission`、`@PreAuthorize("…hasPermission…")`、およびそれを内部で呼ぶ門（例: `BulletinAccessGuard#requireManageContent`、`TimelinePostService#checkCanCreateInManagedScope`、`TimelinePostAccessGuard#checkCanEdit`）。到達の深さは、番人 Wave5 と同じ D=2 で見る。**ADMIN を無条件に通す分岐が同じ門にあっても、こちらに分類する**（1.2 の境目①）。 |
| 3 | **管理** | 成功経路が、**権限名を見ずに**ロールが ADMIN（または ADMIN・DEPUTY_ADMIN）であることを要求する。対象は `isAdmin`、`isAdminOrAbove`、`checkAdminOrAbove`、`ScopeConcealingAccessGate#requireAdminOrConceal`（名前に反して DEPUTY_ADMIN も通す）、`requireOwnerOrAdminOrConceal`、`BulletinAccessGuard#checkOwnerOrAdmin`、`hasRole('SYSTEM_ADMIN')` 以外の管理ロール要求。本人も通す門（例: owner-or-admin）もこちらに入れ、本人性の列に「本人または管理」と書く。 |
| 4 | **スコープ所属** | 成功経路が、スコープへの**在籍**、**ロール序列の下限**（`hasRoleOrAbove`、`isSupporter` による除外）、**資源の可視性**（`ContentVisibilityChecker`、`*VisibilityAccessGuard`）のいずれかだけで決まる。スコープはパス・クエリ・本文から受け取るか、資源 ID から逆引きする。結果を可視性で絞って返すだけで拒否しない横断読み取り（例: キーワード検索）もここに入れ、表では「絞り込み型」と書く。 |
| 5 | **本人スコープ** | スコープ ID を受け取らず、**ログイン利用者自身の行だけ**を対象とする（`SecurityUtils.getCurrentUserId()` で絞った検索・削除だけ）。`@SelfScopedEndpoint` の付いたメソッドは、原則としてここに入る。 |

補足:

- **スコープ種別を入力で選べる EP**（timeline の `scopeType=PUBLIC／TEAM／…`、掲示板の `{scopeType}`）は、**TEAM・ORGANIZATION を指定したときの判定**で区分する。越境が問題になるのはそこだからである。PERSONAL や PUBLIC の分岐は、表の「必要資格」の欄に書く。
- **分岐で門が変わる EP** は、分岐を決める入力で次のとおり扱う（2026-12-16 殿の裁定: 主経路の区分を採る）。
  - **(a) 資源の持ち主・状態で分岐する場合**（例: 本人なら無条件、他人なら `requireManageContent`。ロック中なら管理者だけ）: 到達しうる分岐のうち順位の高い区分を採る。上の例なら「委譲権限つき」になる。本人の分岐は「本人性」の欄に書く。
  - **(b) 呼び出し側が任意に付ける入力で分岐する場合**: 主経路の区分を採り、`BRANCH_ESCALATION` の印と上位の分岐の条件を区分の欄に併記する。上位の資格を求めるのが、省略できるクエリ・本文の値（例: `filter=unread`、本文の `deliveryScope`）を付けたときだけで、それを付けなければ下位の資格で成功する場合が(b)に当たる。主経路は、その入力を付けない要求の経路である。例: B20・B39 は「スコープ所属（BRANCH_ESCALATION: `filter=unread` のときだけ管理）」。
  - (a)と(b)が両方ある EP は、(b)の入力を付けない要求について(a)を適用して区分を決め、(b)を印で併記する。
  - 機械判定では、分岐の条件が `@RequestParam(required = false)`・既定値つきの引数・本文 DTO の省略できる項目だけから決まるものを(b)とし、それ以外（DB から引いた資源の値、ログイン利用者との比較）で決まるものを(a)とする。
- **SYSTEM_ADMIN だけを要求する EP**（`/api/v1/system-admin/**` の `hasRole("SYSTEM_ADMIN")`）は5区分の外とし、「区分外: 運営」と書く。理由は、スコープ認可ではなく JWT のロール境界で決まるためである。webhook（署名で認証するもの）や内部トークンで守る EP も「区分外: 署名」「区分外: 内部」と書く。今回の表（bulletin・timeline）には区分外は**0件**である。

### 1.2 境目の例（判定の結論）

1. **ADMIN は無条件、DEPUTY_ADMIN は委譲権限 `MANAGE_CONTENT` を持つときだけ通る**（`BulletinAccessGuard#requireManageContent`、`bulletin/service/BulletinAccessGuard.java:181-195`）
   - **「委譲権限つき」**とする。判定が権限名を読むので、権限の付け外しで結果が変わるためである。
   - なお、この門は `isAdmin`（ADMIN だけ）のあと、ロールに関係なく `hasPermission(MANAGE_CONTENT)` を見る。DEPUTY_ADMIN 以外のロールが `MANAGE_CONTENT` を持てるかどうかは、ロール・権限モデルの付与範囲次第であり、**未確定**。
2. **本人、または ADMIN・DEPUTY_ADMIN（権限名を見ない）**（`BulletinAccessGuard#checkOwnerOrAdmin` `:231-238`、`TimelinePostAccessGuard#checkCanManage` `:47`）
   - **「管理」**とし、本人性は「本人または管理」と書く。
   - 同じ「他人の物を消す」操作でも、掲示板のスレッド削除は `requireManageContent`（委譲権限つき）を使い、掲示板の添付削除は `checkOwnerOrAdmin`（管理）を使っていて、門が揃っていない（所見 §3.4）。
3. **`requireAdminOrConceal`**（`common/ScopeConcealingAccessGate.java:73`）: 名前は Admin だが DEPUTY_ADMIN も通し、権限名を見ない。したがって**「管理」**とする。名前から ADMIN 専用と読み取ってはならない。
4. **MEMBER なら委譲権限 `MANAGE_POSTS` が必要で、ADMIN・DEPUTY は無条件**（`TimelinePostService#checkCanCreateInManagedScope` `:487-502`、`TimelinePostAccessGuard#checkCanEdit` `:59`）: **「委譲権限つき」**とする（境目①と同じ理由）。
5. **ロールの下限だけで決まる**（掲示板のスレッド作成 `requireCanCreateThread` `:208-222`。カテゴリの `post_min_role` 以上で、SUPPORTER は除外）: 権限名を見ないので**「スコープ所属」**とする。ロールの序列は所属の強さとして扱う。
6. **`@SelfScopedEndpoint` だが、他人の資源の存在を前提にする**（`DELETE /api/v1/timeline/bookmarks/{postId}` は自分のブックマークを投稿 ID で引く）: 引く先が自分の行だけなので**「本人スコープ」**とする。これに対し `POST /api/v1/timeline/bookmarks/{postId}` は、投稿の可視性を見るので**「スコープ所属」**とする。
7. **`@AuthorizedInService` の付いた一覧で、スコープを受け取らず可視性で絞るもの**（`GET /api/v1/timeline/search`、`GET /api/v1/timeline/users/{userId}/posts`）: **「スコープ所属（絞り込み型）」**とする。`@SelfScopedEndpoint` は付いていないし、結果に他人の行も含むので、本人スコープではない。
8. **timeline の PUBLIC スコープ**: 認証済みなら誰でも通るが、未認証は F 段で 401 になるので「公開」ではない。スコープ種別を入力で選べる EP なので、補足のとおり TEAM・ORG の判定で区分する。

### 1.3 既存マーカー・文書との対応

| 既存のもの | 定義（正本） | 5区分との対応 |
|---|---|---|
| `@IntentionallyPublic` | `docs/security/README.md` §4.2、`01_authorization_baseline.md` §3.0（matcher 式を引用する） | 「公開」と同じ。ただし「公開」の中に、資源ごとの公開トグル（例: `timeline_posts_public`）による S 段の 404 を持つ行がある（表の T24・T25）。 |
| `@SelfScopedEndpoint` | README §4.2。スコープ ID を受け取ったら赤（番人 `SelfScopedEndpointScopeInputGuardTest`） | 「本人スコープ」の十分条件の候補。今回の表では、付いている6メソッド（T2、T17〜T21）はすべて「本人スコープ」になった。逆に「本人スコープ」なのにマーカーが無い行は0件。 |
| `@AuthorizedInService` | README §4.2。認可が Service 側にあることの宣言 | 区分を決めない（どの区分の行にも付きうる）。今回は9行（B2、B28、B29、B30、B55、B56、B57、T3、T5）に付いていて、すべて「スコープ所属」だった。 |
| `@AuthorizedByPathConfig` | README §4.2。`SecurityConfig` のパス規則に認可を委ねる宣言 | 区分を決めない。bulletin・timeline には0件。 |
| 番人 `AuthzControllerGuardArchTest`（白名簿は `AccessControlService`、`ContentVisibilityChecker`、`*AccessGuard`、`*AccessService`、`*AccessGate`、D=2） | `authz_controller_guard_wave5.md` §2 | 「何らかの認可を呼んでいるか」を見るだけで、区分も拒否応答も見ない。本表は、番人が合格させた行の**中身**（どの区分で、どう拒否するか）を記録する。 |
| `01_authorization_baseline.md` §3.3.1 | 一覧で、実在・可視性のどの軸でも応答が割れない 403 はオラクルにならない | 本表で「既存仕様として維持」とした行の多くが、この型に当たる（数値 scopeId の非所属・不在が同じ 403）。 |
| `01_authorization_baseline.md` §3.3.2 | ID 指定の経路では越境を不在と同じ応答にする（`ScopeConcealingAccessGate`） | 本表で「修正対象」とした行の多くが、この規約に反する。bulletin・timeline は**この門を1箇所も使っていない**（パッケージ内で参照0件）。 |

---

## 2. 対応表

### 2.1 掲示板（bulletin）— 58行（TSV 内 43行〔TSV 42行。`POST /api/v1/bulletin/threads` は JSON と multipart の2メソッド〕＋TSV 外 15行）

Controller は `bulletin/controller/`、Service と門は `bulletin/service/` にある（表ではファイル名だけを書く）。「拒否」欄の並びは「所属なし／越境／不在」。未認証は全行 401（F 段）なので、列は省かず「401」と書く。

#### 2.1.1 スコープ付きパス `/api/v1/{scopeType}/{scopeId}/bulletin/...`（共通: 注P1〜P5）

| # | メソッドとパス | Controller#メソッド | TSV | スコープ取得元（解決者） | 必要資格 | 本人性 | 資源状態 | 未認証 | 拒否（所属なし／越境／不在） | 拒否段 | 区分 | 規約との食い違い | 根拠 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| B1 | GET `/threads` | BulletinThreadController#listThreads | 内 | パス変数 scopeType＋scopeId（数値または slug。`BulletinScopeIdResolver`、C） | TEAM・ORG の在籍と親チームの上限（読み）。PERSONAL は本人。`categoryId` はスコープ条件つきで引く | なし | 論理削除は除外。下書き・F00 で一覧の行を絞っているかは**未確定** | 401 | 403 COMMON_002／categoryId の越境は 404 BULLETIN_001／数値の不在スコープは 403 COMMON_002、slug の不在は 404 COMMON_005 | I（注P2）→C（注P1・P3）→S | スコープ所属 | slug の不在 404 と非所属 403 が割れる → **修正対象**（既存 CMP-261207-0820。slug 解決の統一は CMP-261202-1617）。数値の経路は §3.3.1 の型なので維持 | BulletinThreadController.java:50-71、BulletinThreadService.java:99,141、BulletinAccessGuard.java:100-111 |
| B2 | GET `/threads/{threadId}` | BulletinThreadController#getThread（@AuthorizedInService） | **TSV 外** | パス＋資源の照合（`BulletinReadFacade#getThread` がメタデータのスコープとパスの一致を見る） | TEAM・ORG は在籍、親チームの上限、準備中でないこと、F00 可視性（`BULLETIN_THREAD`）。PERSONAL は本人 | 下書きは作成者だけ（`getReadMetadata`） | 下書き・準備中・F00 不可・論理削除はすべて不在と同じ | 401 | TEAM・ORG は 404 BULLETIN_002（COMMON_002・VISIBILITY_001・VISIBILITY_004 を畳み込む）／404 BULLETIN_002／404 BULLETIN_002。**PERSONAL の他人スレッドは 403 COMMON_002** | C→S（Facade） | スコープ所属 | TEAM・ORG は規約どおり。PERSONAL だけ、他人の個人スレッドで 403 と不在 404 が割れる → **修正対象**（既存 CMP-261207-0820 の読み取り棚卸しに含める） | BulletinThreadController.java:76-89、BulletinReadFacade.java:42-47,119-132、BulletinThreadService.java:172 |
| B3 | GET `/threads/search` | BulletinThreadController#searchThreads | 内 | B1 と同じ | B1 と同じ | なし | B1 と同じ（**未確定**の点も同じ） | 401 | B1 と同じ | I→C→S | スコープ所属 | B1 と同じ（CMP-261207-0820） | BulletinThreadController.java:94、BulletinThreadService.java:278 |
| B4 | POST `/threads` | BulletinThreadController#createThread | 内 | パス（スコープ）＋本文の categoryId（スコープ条件つきで引く） | 在籍（書き）。カテゴリの `post_min_role` 以上（既定 MEMBER）。SUPPORTER は不可 | — | カテゴリの論理削除は不在 | 401 | 403 COMMON_002（非所属またはロール不足）／カテゴリの越境は 404 BULLETIN_001／カテゴリの不在は 404 BULLETIN_001 | C→S | スコープ所属 | slug の割れは B1 と同じ（CMP-261207-0820）。カテゴリの越境＝不在で規約どおり | BulletinThreadController.java:114、BulletinThreadService.java:296,330,342、BulletinAccessGuard.java:208-222 |
| B5 | PUT `/threads/{threadId}` | BulletinThreadController#updateThread | 内 | パス＋スレッドの照合（注P5） | 在籍（読み）。本人、または ADMIN・DEPUTY_ADMIN（権限名なし） | 本人または管理 | ロック中は ADMIN・DEPUTY 以外 423 BULLETIN_004 | 401 | 403 COMMON_002／404 BULLETIN_002／404 BULLETIN_002。所属者で本人でも管理でもなければ 403 BULLETIN_011 | C→S | 管理 | スレッドの越境＝不在で規約どおり。スコープ内の 403 BULLETIN_011 は、所属者には一覧でスレッドが見えるので維持 | BulletinThreadController.java:130、BulletinThreadService.java:402 |
| B6 | DELETE `/threads/{threadId}` | BulletinThreadController#deleteThread | 内 | B5 と同じ | 在籍（書き）。本人なら可。他人のスレッドは `requireManageContent`（ADMIN、または MANAGE_CONTENT 保有者） | 本人、または委譲権限つき | 安否確認スレッドは 403 BULLETIN_014 | 401 | 403 COMMON_002／404 BULLETIN_002／404 BULLETIN_002 | C→S | 委譲権限つき | 規約どおり（越境＝不在） | BulletinThreadController.java:147、BulletinThreadService.java:439、BulletinAccessGuard.java:181-195 |
| B7 | POST `/threads/{threadId}/pin` | BulletinThreadController#togglePin | 内 | B5 と同じ | 在籍（読み）。`requireManageContent` | なし | — | 401 | 403 COMMON_002／権限のある所属者には 404 BULLETIN_002、権限の無い所属者には 403 COMMON_002／同左 | C→S | 委譲権限つき | **権限判定がスレッド検索より先**にあるので、権限の無い所属者にはスレッドの有無にかかわらず 403 になる。応答は割れない（スコープ内の一覧で見える範囲）ので**維持** | BulletinThreadController.java:163、BulletinThreadService.java:479 |
| B8 | POST `/threads/{threadId}/lock` | BulletinThreadController#toggleLock | 内 | B5 と同じ | B7 と同じ | なし | — | 401 | B7 と同じ | C→S | 委譲権限つき | B7 と同じ（維持） | BulletinThreadController.java:179、BulletinThreadService.java:499 |
| B9 | POST `/threads/{threadId}/archive` | BulletinThreadController#archive | 内 | B5 と同じ＋本文のフォルダ ID（`validateFolderInScope`） | B7 と同じ | なし | アーカイブ済みは 409 BULLETIN_005 | 401 | B7 と同じ。フォルダの越境・不在は 404 BULLETIN_016 | C→S | 委譲権限つき | B7 と同じ（維持） | BulletinThreadController.java:198、BulletinThreadService.java:529、BulletinArchiveFolderService.java:358 |
| B10 | GET `/categories` | BulletinCategoryController#listCategories | **TSV 外** | パス（注P3） | 在籍（読み） | なし | 論理削除は除外 | 401 | 403 COMMON_002／—／数値は 403、slug は 404 COMMON_005 | I→C→S | スコープ所属 | slug の割れ（CMP-261207-0820） | BulletinCategoryController.java:45、BulletinCategoryService.java:52 |
| B11 | GET `/categories/{categoryId}` | BulletinCategoryController#getCategory | 内 | パス＋カテゴリの照合（`findCategoryOrThrow`。スコープ条件つき） | 在籍（読み） | なし | 論理削除は不在 | 401 | 403 COMMON_002／404 BULLETIN_001／404 BULLETIN_001 | C→S | スコープ所属 | 規約どおり（slug の割れだけ CMP-261207-0820） | BulletinCategoryController.java:60、BulletinCategoryService.java:105,217 |
| B12 | POST `/categories` | BulletinCategoryController#createCategory | 内 | パス | 在籍（書き）と `requireManageContent` | なし | — | 401 | 403 COMMON_002／—／数値は 403、slug は 404 COMMON_005 | C→S | 委譲権限つき | slug の割れ（CMP-261207-0820） | BulletinCategoryController.java:76、BulletinCategoryService.java:121-123 |
| B13 | PUT `/categories/{categoryId}` | BulletinCategoryController#updateCategory | 内 | パス＋カテゴリの照合 | 在籍（読み）と `requireManageContent` | なし | — | 401 | 403 COMMON_002／権限のある所属者には 404 BULLETIN_001、無い所属者には 403／同左 | C→S | 委譲権限つき | B7 と同じ型（維持） | BulletinCategoryController.java:92、BulletinCategoryService.java:156-158 |
| B14 | DELETE `/categories/{categoryId}` | BulletinCategoryController#deleteCategory | 内 | B13 と同じ | 在籍（書き）と `requireManageContent` | なし | — | 401 | B13 と同じ | C→S | 委譲権限つき | B13 と同じ（維持） | BulletinCategoryController.java:112、BulletinCategoryService.java:193-195 |
| B15 | GET `/threads/{threadId}/replies` | BulletinReplyController#listReplies | **TSV 外** | パス＋スレッドの照合 | 在籍（読み）。**F00 可視性（`assertCanView`）を通しているかは未確定**（B2 は通している） | なし | 下書きスレッドは注P5 | 401 | 403 COMMON_002／404 BULLETIN_002／404 BULLETIN_002 | C→S | スコープ所属 | 越境＝不在で規約どおり。F00 の判定が B2 と揃っているかは**未確定** | BulletinReplyController.java:48、BulletinReplyService.java:73-74 |
| B16 | POST `/threads/{threadId}/replies` | BulletinReplyController#createReply | 内 | パス＋スレッドの照合。本文の parentId | 在籍（書き） | — | ロック中は 423 BULLETIN_004、アーカイブ済みは 409。親返信の不一致は 400 BULLETIN_012、深さ超過は 400 | 401 | 403 COMMON_002／404 BULLETIN_002／404 BULLETIN_002 | C→S | スコープ所属 | 規約どおり | BulletinReplyController.java:69、BulletinReplyService.java:93-94 |
| B17 | PUT `/threads/{threadId}/replies/{replyId}` | BulletinReplyController#updateReply | 内 | パス＋スレッド＋返信 | 在籍（読み）。**本人だけ**（ADMIN でも他人の返信は編集できない） | 本人 | ロック中は 423 | 401 | 403 COMMON_002／404 BULLETIN_002・003／同左。他人の返信は 403 BULLETIN_011 | C→S | スコープ所属 | 規約どおり（スコープ内の 403 は維持） | BulletinReplyController.java:87、BulletinReplyService.java:147-148 |
| B18 | DELETE `/threads/{threadId}/replies/{replyId}` | BulletinReplyController#deleteReply | 内 | B17 と同じ | 在籍（書き）。他人の返信は `requireManageContent` | 本人、または委譲権限つき | — | 401 | 403 COMMON_002／404 BULLETIN_002・003／同左 | C→S | 委譲権限つき | 規約どおり | BulletinReplyController.java:106、BulletinReplyService.java:177-185 |
| B19 | POST `/threads/{threadId}/read-status` | BulletinReadStatusController#markAsRead | 内 | パス＋スレッドの照合 | 在籍（書き） | 自分の既読 | — | 401 | 403 COMMON_002／404 BULLETIN_002／404 BULLETIN_002 | C→S | スコープ所属 | 規約どおり | BulletinReadStatusController.java:39、BulletinReadStatusService.java:52-53 |
| B20 | GET `/threads/{threadId}/read-status` | BulletinReadStatusController#listReadUsers | **TSV 外** | パス＋スレッドの照合。クエリ `filter` | 在籍（読み）。`filter=unread` は `isAdmin`（ADMIN だけ。DEPUTY は 403）。既読者の一覧は readTrackingMode が INDIVIDUAL か ADMIN のときだけ返す（それ以外は空） | なし | — | 401 | 403 COMMON_002／404 BULLETIN_002／404 BULLETIN_002 | C→S | スコープ所属（BRANCH_ESCALATION: `filter=unread` のときだけ管理） | 規約どおり | BulletinReadStatusController.java:55、BulletinReadStatusService.java:92-107 |
| B21 | GET `/archive/folders` | BulletinArchiveFolderController#getFolderTree | **TSV 外** | パス | 在籍（読み） | なし | — | 401 | 403 COMMON_002／—／数値は 403、slug は 404 COMMON_005 | C→S | スコープ所属 | slug の割れ（CMP-261207-0820） | BulletinArchiveFolderController.java:61、BulletinArchiveFolderService.java:69-70 |
| B22 | POST `/archive/folders` | BulletinArchiveFolderController#createFolder | **TSV 外** | パス＋本文の親フォルダ | 在籍（書き）と `requireManageContent` | なし | — | 401 | 403 COMMON_002／親フォルダの越境は 404 BULLETIN_016（`verifyScope`）／同左 | C→S | 委譲権限つき | 規約どおり | BulletinArchiveFolderController.java:77、BulletinArchiveFolderService.java:146-149,374 |
| B23 | PUT `/archive/folders/{folderId}` | BulletinArchiveFolderController#updateFolder | **TSV 外** | パス＋フォルダ | 在籍（読み）と `requireManageContent` | なし | — | 401 | 403 COMMON_002／404 BULLETIN_016／404 BULLETIN_016（権限の無い所属者には先に 403） | C→S | 委譲権限つき | B7 と同じ型（維持） | BulletinArchiveFolderController.java:94、BulletinArchiveFolderService.java:201-204 |
| B24 | DELETE `/archive/folders/{folderId}` | BulletinArchiveFolderController#deleteFolder | **TSV 外** | パス＋フォルダ | 在籍（書き）と `requireManageContent` | なし | — | 401 | B23 と同じ | C→S | 委譲権限つき | 維持 | BulletinArchiveFolderController.java:112、BulletinArchiveFolderService.java:294-297 |
| B25 | GET `/archive/threads?folder_id=` | BulletinArchiveFolderController#listArchiveThreads | **TSV 外** | パス＋クエリ folder_id | 在籍（読み） | なし | アーカイブ済みのスレッドだけ | 401 | 403 COMMON_002／404 BULLETIN_016／404 BULLETIN_016。**不正な folder_id はスコープ判定より前に 400**（C 段） | C→S | スコープ所属 | 400 が先に出るのは入力検証なので維持 | BulletinArchiveFolderController.java:132、BulletinThreadService.java:826 |
| B26 | PATCH `/archive/threads/{threadId}/folder` | BulletinArchiveFolderController#moveThreadToFolder | **TSV 外** | パス＋スレッド＋本文のフォルダ | 在籍（読み）と `requireManageContent` | なし | 未アーカイブは 409 BULLETIN_021 | 401 | 403 COMMON_002／404 BULLETIN_002・016（権限の無い所属者には先に 403）／同左 | C→S | 委譲権限つき | B7 と同じ型（維持） | BulletinArchiveFolderController.java:172、BulletinThreadService.java:861-875 |

#### 2.1.2 グローバル経路 `/api/v1/bulletin/...`（共通: 注G1〜G4）

| # | メソッドとパス | Controller#メソッド | TSV | スコープ取得元（解決者） | 必要資格 | 本人性 | 資源状態 | 未認証 | 拒否（所属なし／越境／不在） | 拒否段 | 区分 | 規約との食い違い | 根拠 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| B27 | GET `/threads?scope_type&scope_id&scope_village_id&category_id` | GlobalBulletinThreadController#listThreads | 内 | クエリ（`parseScopeType`。`resolveGlobal`、C。大会は数値だけで、slug は 400） | VILLAGE は村の閲覧。大会は `checkListView`（秘匿）。TEAM・ORG・PERSONAL は B1 と同じ | なし | B1 と同じ | 401 | 403 COMMON_002／—／数値は 403、slug は 404 COMMON_005。未知の scope_type は 400 COMMON_001 | I（注G3）→C→S | スコープ所属 | slug の割れ（CMP-261207-0820・CMP-261202-1617） | GlobalBulletinThreadController.java:103-137、BulletinScopeIdResolver.java:109-119、BulletinThreadService.java:99,195 |
| B28 | GET `/threads/{threadId}` | GlobalBulletinThreadController#getThread（@AuthorizedInService） | 内 | 資源から逆引き（Facade） | 大会は秘匿の閲覧判定。TEAM・ORG は B2 と同じ | 下書きは作成者だけ | B2 と同じ | 401 | TEAM・ORG は 404 BULLETIN_002（畳み込み）／＝所属なし／404 BULLETIN_002。PERSONAL の他人スレッドは 403 COMMON_002（**未確定**: `getThreadGlobal` の PERSONAL 経路は試験未確認） | S（Facade） | スコープ所属 | TEAM・ORG は規約どおり。PERSONAL は B2 と同じ（CMP-261207-0820） | GlobalBulletinThreadController.java:148、BulletinReadFacade.java:49-54 |
| B29 | POST `/threads`（JSON） | GlobalBulletinThreadController#createThread（@AuthorizedInService） | 内 | **本文**の scopeType・scopeId（`resolveGlobal`、C） | 大会は `checkScopePost`。TEAM・ORG・PERSONAL は B4 と同じ | — | — | 401 | 403 COMMON_002／カテゴリは 404 BULLETIN_001／数値は 403、slug は 404 COMMON_005 | A（注G3）→C→S | スコープ所属 | slug の割れ（CMP-261207-0820） | GlobalBulletinThreadController.java:176,222、BulletinThreadService.java:572 |
| B30 | POST `/threads`（multipart。data パート） | GlobalBulletinThreadController#createThreadMultipart（@AuthorizedInService） | 内（B29 と同じ行） | **multipart の data パート**の scopeType・scopeId | B29 と同じ。`files[]` は受け取るが保存しない | — | — | 401 | B29 と同じ | A→C→S | スコープ所属 | B29 と同じ。data パートに `ExtendedScopeTypeBodyAdvice` が効くかは**未確定**（RequestBodyAdvice は `@RequestPart` に効かない可能性がある） | GlobalBulletinThreadController.java:201-222 |
| B31 | PUT `/threads/{threadId}` | GlobalBulletinThreadController#updateThread | 内 | 資源から逆引き | `checkThreadAuthorOrPost` のあと B5 と同じ | 本人または管理 | B5 と同じ | 401 | **403 COMMON_002**／＝所属なし／**404 BULLETIN_002** | S | 管理 | **越境 403 と不在 404 が割れる** → **修正対象**（既存 CMP-261119-1929） | GlobalBulletinThreadController.java:249、BulletinThreadService.java:591,800 |
| B32 | DELETE `/threads/{threadId}` | GlobalBulletinThreadController#deleteThread | 内 | 資源から逆引き | B6 と同じ | 本人、または委譲権限つき | B6 と同じ | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002 | S | 委譲権限つき | 割れる → **修正対象**（CMP-261119-1929） | GlobalBulletinThreadController.java:267、BulletinThreadService.java:638 |
| B33 | PATCH `/threads/{threadId}/priority` | GlobalBulletinThreadController#changePriority | 内 | 資源から逆引き。本文の priority | `requireModeration`（TEAM・ORG は読みの在籍と `requireManageContent`） | なし | — | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002。**不正な priority は `Priority.valueOf` で 500 になる疑い** | S | 委譲権限つき | 割れる → **修正対象**（CMP-261119-1929）。500 の疑いは新規起票（CMP-261216-0926） | GlobalBulletinThreadController.java:284、BulletinThreadService.java:693-696,784 |
| B34 | PATCH `/threads/{threadId}/pin` | GlobalBulletinThreadController#setPin | 内 | 資源から逆引き | B33 と同じ | なし | — | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002 | S | 委譲権限つき | 割れる → **修正対象**（CMP-261119-1929） | GlobalBulletinThreadController.java:303、BulletinThreadService.java:712 |
| B35 | PATCH `/threads/{threadId}/lock` | GlobalBulletinThreadController#setLock | 内 | 資源から逆引き | B33 と同じ | なし | — | 401 | 同上 | S | 委譲権限つき | 同上（CMP-261119-1929） | GlobalBulletinThreadController.java:322、BulletinThreadService.java:730 |
| B36 | POST `/threads/{threadId}/archive` | GlobalBulletinThreadController#archive | 内 | 資源から逆引き | `checkThreadPost` のあと B9 と同じ | なし | アーカイブ済みは 409 BULLETIN_005 | 401 | 同上 | S | 委譲権限つき | 同上（CMP-261119-1929） | GlobalBulletinThreadController.java:344、BulletinThreadService.java:751 |
| B37 | POST `/threads/{threadId}/read` | GlobalBulletinThreadController#markAsRead | 内 | 資源から逆引き | `checkThreadView` のあと、在籍（書き） | 自分の既読 | — | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002 | S | スコープ所属 | 割れる → **修正対象**（読み取り寄りの既読記録なので CMP-261207-0820 に含める） | GlobalBulletinThreadController.java:370、BulletinReadStatusService.java:140-145 |
| B38 | POST `/threads/read-all`（本文） | GlobalBulletinThreadController#markAllAsRead | 内 | **本文**の scopeType・scopeId | `checkListView` のあと、在籍（読み）。VILLAGE は村の閲覧 | 自分の既読 | — | 401 | 403 COMMON_002／—／数値は 403、slug の扱いは**未確定** | A→S | スコープ所属 | 数値は §3.3.1 の型なので維持 | GlobalBulletinThreadController.java:389、BulletinReadStatusService.java:178-192 |
| B39 | GET `/threads/{threadId}/readers` | GlobalBulletinThreadController#listReaders | **TSV 外** | 資源から逆引き | `checkThreadReaders` のあと B20 と同じ | なし | — | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002 | S | スコープ所属（BRANCH_ESCALATION: `filter=unread` のときだけ管理） | 割れる → **修正対象**（CMP-261207-0820） | GlobalBulletinThreadController.java:415、BulletinReadStatusService.java:233-243 |
| B40 | GET `/categories?scope_type&scope_id` | GlobalBulletinCategoryController#listCategories | **TSV 外** | クエリ（`resolveGlobal`） | VILLAGE は村の閲覧、大会は `checkListView`、TEAM・ORG は B10 と同じ | なし | — | 401 | 403 COMMON_002／—／数値は 403、slug は 404 COMMON_005 | I→C→S | スコープ所属 | slug の割れ（CMP-261207-0820） | GlobalBulletinCategoryController.java:74-110 |
| B41 | POST `/categories`（本文） | GlobalBulletinCategoryController#createCategory | 内 | **本文**の scopeType と数値の scopeId（`resolveGlobal` を通らない） | VILLAGE は村のモデレーター。TEAM・ORG は B12 と同じ | なし | — | 401 | 403 COMMON_002／—／403 | A→S | 委譲権限つき | 数値だけなので §3.3.1 の型で維持 | GlobalBulletinCategoryController.java:113、BulletinCategoryService.java:241-249 |
| B42 | PUT `/categories/{categoryId}` | GlobalBulletinCategoryController#updateCategory | 内 | 資源から逆引き | B13 と同じ（VILLAGE は村のモデレーター） | なし | — | 401 | **403 COMMON_002**／＝所属なし／**404 BULLETIN_001** | S | 委譲権限つき | 割れる → **修正対象**（CMP-261119-1929） | GlobalBulletinCategoryController.java:136、BulletinCategoryService.java:285-291,343 |
| B43 | DELETE `/categories/{categoryId}` | GlobalBulletinCategoryController#deleteCategory | 内 | 資源から逆引き | B14 と同じ | なし | — | 401 | 同上 | S | 委譲権限つき | 同上（CMP-261119-1929） | GlobalBulletinCategoryController.java:157、BulletinCategoryService.java:321-326 |
| B44 | GET `/threads/{threadId}/replies` | GlobalBulletinReplyController#listReplies | **TSV 外** | 資源から逆引き | `checkThreadView` のあと B15 と同じ | なし | — | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002 | S | スコープ所属 | 割れる → **修正対象**（CMP-261207-0820） | GlobalBulletinReplyController.java:73、BulletinReplyService.java:242-252 |
| B45 | POST `/threads/{threadId}/replies` | GlobalBulletinReplyController#createReply | 内 | 資源から逆引き | `checkThreadPost` のあと B16 と同じ | — | B16 と同じ | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002 | S | スコープ所属 | 割れる → **修正対象**（CMP-261119-1929） | GlobalBulletinReplyController.java:96、BulletinReplyService.java:275 |
| B46 | POST `/replies/{replyId}/replies` | GlobalBulletinReplyController#createNestedReply | 内 | 返信から逆引き | `checkReplyPost` のあと B16 と同じ | — | 深さ超過は 400 | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_003 | S | スコープ所属 | 同上（CMP-261119-1929） | GlobalBulletinReplyController.java:118、BulletinReplyService.java:339 |
| B47 | PUT `/replies/{replyId}` | GlobalBulletinReplyController#updateReply | 内 | 返信から逆引き | `checkReplyAuthorOrPost` のあと B17 と同じ（本人だけ） | 本人 | ロック中は 423 | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_003 | S | スコープ所属 | 同上（CMP-261119-1929） | GlobalBulletinReplyController.java:138、BulletinReplyService.java:356 |
| B48 | DELETE `/replies/{replyId}` | GlobalBulletinReplyController#deleteReply | 内 | 返信から逆引き | B18 と同じ | 本人、または委譲権限つき | — | 401 | 同上 | S | 委譲権限つき | 同上（CMP-261119-1929） | GlobalBulletinReplyController.java:157、BulletinReplyService.java:404 |
| B49 | POST `/reactions`（本文 targetType・targetId・emoji） | BulletinReactionController#addReaction | 内 | **本文**の対象 ID から逆引き | `checkReactionTarget` のあと、対象スレッドのスコープへの在籍 | 自分のリアクション | — | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_002・003 | S | スコープ所属 | 割れる → **修正対象**（CMP-261119-1929） | BulletinReactionController.java:43、BulletinReactionService.java:57,145-173 |
| B50 | DELETE `/reactions?targetType&targetId&emoji` | BulletinReactionController#removeReaction | 内 | **クエリ**の対象 ID から逆引き | B49 と同じ | 自分のリアクション | — | 401 | 同上。**不正な targetType は `TargetType.valueOf` で 500** | S | スコープ所属 | 割れる → 修正対象（CMP-261119-1929）。500 は既存の CMP-261209-1521 | BulletinReactionController.java:57、BulletinReactionService.java:95 |
| B51 | GET `/reactions?targetType&targetId` | BulletinReactionController#listReactions | **TSV 外** | クエリの対象 ID から逆引き | B49 と同じ | なし | — | 401 | 同上（500 も同じ） | S | スコープ所属 | 割れる → 修正対象（CMP-261207-0820）。500 は CMP-261209-1521 | BulletinReactionController.java:73、BulletinReactionService.java:115 |
| B52 | GET `/reactions/summary` | BulletinReactionController#getSummary | 内 | クエリの対象 ID から逆引き | B49 と同じ | なし | — | 401 | 同上 | S | スコープ所属 | 同上（CMP-261207-0820・CMP-261209-1521） | BulletinReactionController.java:88、BulletinReactionService.java:130 |
| B53 | POST `/attachments/upload-url`（本文） | BulletinAttachmentController#generateUploadUrl | 内 | **本文**の添付対象（スレッドまたは返信）ID から逆引き | `checkAttachmentUpload` のあと `checkUploadAuthorization`（書きの在籍） | — | — | 401 | 403 COMMON_002／＝所属なし／404 BULLETIN_025 | S | スコープ所属 | 割れる → **修正対象**（CMP-261119-1929） | BulletinAttachmentController.java:55、BulletinAttachmentService.java:142,459 |
| B54 | POST `/attachments`（本文。確定） | BulletinAttachmentController#confirmAttachment | 内 | B53 と同じ | B53 と同じ | — | — | 401 | 同上 | S | スコープ所属 | 同上（CMP-261119-1929） | BulletinAttachmentController.java:69、BulletinAttachmentService.java:187,459 |
| B55 | GET `/threads/{threadId}/attachments` | BulletinAttachmentController#listThreadAttachments（@AuthorizedInService） | 内 | 資源から逆引き（Facade） | B28 と同じ | なし | B2 と同じ | 401 | TEAM・ORG は 404 BULLETIN_002（畳み込み）／＝所属なし／404 BULLETIN_002。PERSONAL の他人スレッドは 403 | S（Facade） | スコープ所属 | TEAM・ORG は規約どおり。PERSONAL は B2 と同じ（CMP-261207-0820） | BulletinAttachmentController.java:83、BulletinReadFacade.java:86-91 |
| B56 | GET `/replies/{replyId}/attachments` | BulletinAttachmentController#listReplyAttachments（@AuthorizedInService） | 内 | 返信から逆引き（Facade） | B55 と同じ | なし | — | 401 | **404 BULLETIN_002**（Facade の notFound）／＝所属なし／**404 BULLETIN_025** | S（Facade） | スコープ所属 | **status は同じでも code が割れる**オラクル → **修正対象**（既存 CMP-261119-1930） | BulletinAttachmentController.java:98、BulletinReadFacade.java:93-98 |
| B57 | GET `/attachments/{id}/download-url` | BulletinAttachmentController#generateDownloadUrl（@AuthorizedInService） | **TSV 外** | 添付から逆引き（Facade） | B55 と同じ | なし | — | 401 | **404 BULLETIN_002**／＝所属なし／**404 BULLETIN_007** | S（Facade） | スコープ所属 | code が割れる → **修正対象**（CMP-261119-1930） | BulletinAttachmentController.java:113、BulletinReadFacade.java:100-105 |
| B58 | DELETE `/attachments/{id}` | BulletinAttachmentController#deleteAttachment | 内 | 添付から逆引き（本人は親が削除済み・物理削除済みでも引き、無ければ fileKey から） | **本人は、添付が存在する限り、親が削除済み・不在・閲覧不可でも、所属を外れていても常に通す**（全スコープ共通）。他人の添付は、TEAM・ORG なら閲覧（`checkScopeContentAccess`。見えなければ 404 BULLETIN_007）の後 `requireAdminOrContentDeputy`（ADMIN か、権限グループで `MANAGE_CONTENT` を明示的に付与された DEPUTY_ADMIN。`ScopeContentAccessGate#hasScopeAdminOrEffectivePermission`＝A 型。スレッド・返信の削除の `requireManageContent` と同じ判定）。PERSONAL は所有者（違えば 404）、大会は `checkPost`、VILLAGE は村のモデレーター（見えなければ 404） | 本人または委譲権限 | — | 401 | 404 BULLETIN_007／＝所属なし／404 BULLETIN_007（親が見えて資格が無ければ 403 COMMON_002） | S | 委譲権限つき | **是正済み**（CMP-261216-0925、マスター裁定 D4。CMP-261119-1929 から B58 を引き取った）。区分を「管理」から「委譲権限つき」に直した。本番 seed では `MANAGE_CONTENT` が DEPUTY_ADMIN の既定権限（`is_default=1`）だが、既定権限は数えない A 型にそろえたので、権限グループの無い DEPUTY は 403（検分の指摘で B 型から是正。IT で既定権限の行を入れた状態でも固定） | BulletinAttachmentController.java:131、BulletinAttachmentService.java:360-372,499-532、BulletinAccessGuard.java:210-216、ScopeContentAccessGate.java:348-357 |

### 2.2 タイムライン（timeline と、公開タイムライン publicview）— 25行（TSV 内 18行〔timeline 16行、publicview 2行〕＋TSV 外 7行）

Controller は `timeline/controller/` と `publicview/controller/`、Service は `timeline/service/` と `publicview/service/` にある。`TimelineFeedController#getFeed`（`TimelineFeedController.java:58`）にはマッピングの注釈が無く、**EP ではない**ので表に入れていない。

| # | メソッドとパス | Controller#メソッド | TSV | スコープ取得元（解決者） | 必要資格 | 本人性 | 資源状態 | 未認証 | 拒否（所属なし／越境／不在） | 拒否段 | 区分 | 規約との食い違い | 根拠 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| T1 | GET `/api/v1/timeline/feed?scopeType&scopeId&scopeVillageId` | TimelineFeedController#getFeedPage | 内 | **クエリ**（scopeType は既定 PUBLIC。scopeId は文字列で `TimelineScopeIdResolver`、C。VILLAGE は scopeVillageId） | 注T3 の読み。行は注T2 と努力記録の共有の F00（`TimelineEffortReadGuard#fillVisiblePage`）で絞る | なし | 下書きなどは本人以外の行から除く（注T2） | 401 | 403 COMMON_002／—／数値は 403、slug は 404 TIMELINE_001 | I（注G3 と同じ Interceptor）→C→S | スコープ所属 | slug の割れ → **修正対象**（CMP-261207-0820・CMP-261202-1617）。数値は維持 | TimelineFeedController.java:76-94、TimelinePostService.java:979,461 |
| T2 | GET `/api/v1/timeline/my` | TimelineFeedController#getMyFeed（@SelfScopedEndpoint） | 内 | なし（所属スコープの集約） | 認証済み | 自分の所属の集約 | 注T2 | 401 | —／—／— | S | 本人スコープ | なし | TimelineFeedController.java:130、TimelinePostService.java:1081 |
| T3 | GET `/api/v1/timeline/users/{userId}/posts` | TimelineFeedController#getUserPosts（@AuthorizedInService） | **TSV 外** | なし（呼び出した人の所属で絞る） | 認証済み。結果は所属チーム・組織と可視性で絞る。閉鎖中は村を除く | なし | 注T2 | 401 | 拒否しない（空で返す） | S | スコープ所属（絞り込み型） | なし（どの軸でも応答が割れない） | TimelineFeedController.java:155、TimelinePostService.java:1446 |
| T4 | GET `/api/v1/timeline/pinned?scopeType&scopeId` | TimelineFeedController#getPinnedPosts | **TSV 外** | クエリ scopeType（既定 PUBLIC）と scopeId（Long、既定 0。slug は不可で、型変換の失敗は 400 COMMON_001、A）。**scopeVillageId は受け取らない** | 注T3 の読み。Controller は Service に村 ID として常に null を渡すので、**VILLAGE を指定しても村の所属判定には入らず、`checkScopeReadAccess` が 403 COMMON_002 を返す**（村の所属者でも成功しない） | なし | — | 401 | 403 COMMON_002／—／403 | I→A→S | スコープ所属 | 数値だけなので維持。VILLAGE が常に 403 になるのは認可の規約とは別の機能不備（§3.4） | TimelineFeedController.java:174-185、TimelinePostService.java:1531-1540 |
| T5 | GET `/api/v1/timeline/search?q&limit` | TimelineFeedController#searchPosts（@AuthorizedInService） | **TSV 外** | なし（必須クエリは `q`。`limit` は既定 20） | 認証済み。所属と可視性、努力記録の共有の F00（`filterVisible`）で絞る | なし | 注T2 | 401 | 拒否しない（`q` が無ければ 400 COMMON_001、A） | A→S | スコープ所属（絞り込み型） | なし | TimelineFeedController.java:198-205、TimelinePostService.java:1559 |
| T6 | POST `/api/v1/timeline/posts`（本文） | TimelinePostController#createPost | 内 | **本文**の scopeType・scopeId（`TimelineScopeIdResolver`、C）。返信は申告ではなく親投稿のスコープで判定する | 注T3 の書きに加え、TEAM・ORG の新規投稿は **MEMBER 以上**（`isAdminOrAbove` か実効ロールが MEMBER。権限名は見ない。SUPPORTER・GUEST は 403）。返信（`parentId` あり）は申告 scopeType では判定せず、親投稿の可視性（`requireReplyableParent`。見えなければ 404）。BRANCH_ESCALATION: 本文で配下配信（deliveryScope）を指定したときだけ `checkAdminOrAbove`（管理） | — | 親が返信できない状態なら拒否（`requireReplyableParent`）。**努力記録が元の投稿への返信・リポストは 403 EFFORT_003**（`rejectIfEffortSource`） | 401 | 403 COMMON_002／親投稿の越境は 404 TIMELINE_001／slug は 404 TIMELINE_001、数値は 403 | A（BodyAdvice）→C→S | スコープ所属（BRANCH_ESCALATION: 本文で `deliveryScope` に配下配信を指定したときだけ管理） | ①**是正済み**（CMP-261216-0922、マスター裁定 D1: メンバーであればだれでも投稿できる）。区分を「委譲権限つき」から「スコープ所属」に直した。②slug の割れ（CMP-261207-0820） | TimelinePostController.java:55、TimelinePostService.java:203,219-228 |
| T7 | GET `/api/v1/timeline/posts/{id}` | TimelinePostController#getPost | **TSV 外** | 投稿から逆引き | 可視性（注T2）。努力記録が元の投稿は、共有の F00（`EFFORT_TEAM_SHARE`）も通ること | 下書きなどは本人だけ | 注T2。努力記録の共有が F00 で見えなければ不在と同じ | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001 | I（注T1）→S→C（`visibleDetail` が null なら 404） | スコープ所属 | 規約どおり（DRAFT 可視性は既存 CMP-260929-1517） | TimelinePostController.java:70-80、TimelinePostService.java:866、TimelineEffortReadGuard.java:195-213 |
| T8 | PATCH `/api/v1/timeline/posts/{id}` | TimelinePostController#updatePost | 内 | 投稿から逆引き。Controller で `requireReachableForManagement`（見えない投稿は不在と同じ 404） | `checkCanEdit`: **本人のみ**（TEAM・ORG は在籍も要る。MANAGE_POSTS は不要＝マスター裁定 D5）。HIDDEN は本人でも 403。ADMIN・DEPUTY も他人の投稿は編集できない | 本人のみ | 努力記録が元の投稿は 403 EFFORT_003（`rejectIfEffortSource`、権限判定の後） | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001（見える他人の投稿は 403 TIMELINE_002） | I（注T1）→C→S | スコープ所属 | **是正済み**（CMP-261216-0924。見えない投稿は 404、管理者による他人の投稿の編集は 403）。区分を「委譲権限つき」から「スコープ所属」（本人性は本人のみ）に直した。可視性の判定は Controller だけにあり、Service を直に呼ぶ経路では効かない（現時点で Controller 以外の呼び出し元は無い） | TimelinePostController.java:96-102、TimelinePostService.java:768-770、TimelinePostAccessGuard.java:74-104 |
| T9 | DELETE `/api/v1/timeline/posts/{id}` | TimelinePostController#deletePost | 内 | 投稿から逆引き。Controller で `requireReachableForManagement`（見えない投稿は 404。ただし本人の削除と、管理者による HIDDEN 投稿の削除は例外＝マスター裁定 D3） | `checkCanDelete`: 本人、または TEAM・ORG に在籍する ADMIN・**`MANAGE_POSTS` を持つ DEPUTY_ADMIN**（`ScopeContentAccessGate#hasScopeAdminOrPermission`＝B 型。マスター裁定 D2: 仕様の MANAGE_TIMELINE は新設せず MANAGE_POSTS を流用） | 本人または委譲権限（本人は所属を外れても可） | T8 と同じ | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001（見える投稿で資格が無ければ 403 TIMELINE_002） | I→C→S | 委譲権限つき | **是正済み**（CMP-261216-0924）。区分を「管理」から「委譲権限つき」に直した | TimelinePostController.java:109-115、TimelinePostService.java:807-809、TimelinePostAccessGuard.java:106-113,138-145 |
| T10 | GET `/api/v1/timeline/posts/{id}/replies` | TimelinePostController#getReplies | 内 | 親投稿から逆引き | 親の可視性（注T2）と、努力記録が元の親なら共有の F00（`TimelineEffortReadGuard#isVisible`） | なし | 注T2。努力記録の共有が F00 で見えなければ不在と同じ | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001 | I→C（F00）→S | スコープ所属 | 規約どおり | TimelinePostController.java:118-133、TimelinePostService.java:1485-1489、TimelineEffortReadGuard.java:216-221 |
| T11 | POST `/api/v1/timeline/posts/{id}/pin?pinned` | TimelinePostController#togglePin | 内 | 投稿から逆引き。Controller で `requireReachableForManagement`（見えない投稿は 404。管理者の HIDDEN 投稿は例外） | `checkCanPin`: TEAM・ORG は在籍する ADMIN・**`MANAGE_POSTS` を持つ DEPUTY_ADMIN** のみ（**本人のピン留めは廃止**。仕様 F04.1 の権限表どおり）。管理者の概念が無いスコープ（PUBLIC・PERSONAL 等）は従来どおり本人 | — | 努力記録が元の投稿は EFFORT_003 | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001（見える投稿で資格が無ければ 403 TIMELINE_002） | I→C→S | 委譲権限つき | **是正済み**（CMP-261216-0924）。区分を「管理」から「委譲権限つき」に直した。ピンのスコープ上限（3件）は範囲外（別行） | TimelinePostController.java:153-160、TimelinePostService.java:1593-1595、TimelinePostAccessGuard.java:115-131,138-145 |
| T12 | POST `/api/v1/timeline/posts/{postId}/reactions` | TimelineReactionController#addReaction | 内 | 投稿から逆引き | 可視性（`requireVisiblePost`）。**GUEST・SUPPORTER のロール判定は無い** | 自分のリアクション | 注T2。**努力記録が元の投稿は、見えていても 403 EFFORT_003**（可視性判定の後に `rejectIfEffortSource`）。付与済みは 409 | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001 | I→S | スコープ所属 | 応答は規約どおり。GUEST のリアクション（仕様 F04.1 32行は不可）は CMP-261216-0922 で調べ、GUEST には投稿が見えず不在と同じ 404 になることを IT と巡回の個別契約で確かめた（製品の変更なし）。`requireVisiblePost` は努力記録の共有の F00 を見ないので、共有が F00 で見えない努力投稿には、詳細（T7）の 404 ではなく 403 EFFORT_003 が返る（**未確定**、§3.5） | TimelineReactionController.java:32、TimelineReactionService.java:46-48 |
| T13 | DELETE `/api/v1/timeline/posts/{postId}/reactions` | TimelineReactionController#removeReaction | 内 | 投稿から逆引き | 可視性 | 自分のリアクション | **努力記録が元の投稿は 403 EFFORT_003**（T12 と同じ） | 401 | 同上 | I→S | スコープ所属 | 規約どおり（F00 の差は T12 と同じく**未確定**） | TimelineReactionController.java:44、TimelineReactionService.java:79-81 |
| T14 | POST `/api/v1/timeline/posts/{postId}/poll/vote`（本文 optionId） | TimelinePollController#vote | **TSV 外** | 投稿から逆引き。本文の optionId は**その投稿の投票の選択肢であること**を確かめる | 投稿の可視性 | 自分の票 | 締切済みは 409、期限切れは 409、投票済みは 409（いずれも optionId の検証より先） | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001・010 | I→S | スコープ所属 | **是正済み**（CMP-261216-0923）。他の投票（他テナントを含む）の選択肢・不在の optionId は不在と同じ 404 TIMELINE_010（POLL_NOT_FOUND）。整合の検査 SQL は `docs/security/timeline_poll_vote_integrity.md` | TimelinePollController.java:35、TimelinePollService.java:82-120 |
| T15 | GET `/api/v1/timeline/posts/{postId}/poll` | TimelinePollController#getPoll | **TSV 外** | 投稿から逆引き | 可視性 | なし | 投票が無ければ null | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001 | I→S | スコープ所属 | 規約どおり | TimelinePollController.java:48、TimelinePollService.java:131-136 |
| T16 | POST `/api/v1/timeline/bookmarks/{postId}` | TimelineBookmarkController#addBookmark | 内 | 投稿から逆引き | 可視性 | 自分のブックマーク | **努力記録が元の投稿は 403 EFFORT_003**（可視性判定の後）。登録済みは 409 | 401 | 404 TIMELINE_001／＝所属なし／404 TIMELINE_001 | I（注T1）→S | スコープ所属 | 規約どおり（F00 の差は T12 と同じく**未確定**） | TimelineBookmarkController.java:38、TimelineBookmarkService.java:52-54 |
| T17 | DELETE `/api/v1/timeline/bookmarks/{postId}` | TimelineBookmarkController#removeBookmark（@SelfScopedEndpoint） | 内 | なし（自分のブックマークを投稿 ID で引く） | 認証済み | 本人 | — | 401 | —／—／404 TIMELINE_009 | I（注T1）→S | 本人スコープ | なし（自分の行しか引かない） | TimelineBookmarkController.java:61、TimelineBookmarkService.java:77 |
| T18 | GET `/api/v1/timeline/bookmarks` | TimelineBookmarkController#getBookmarks（@SelfScopedEndpoint） | 内 | なし | 認証済み | 本人 | — | 401 | —／—／— | S | 本人スコープ | なし | TimelineBookmarkController.java:82、TimelineBookmarkService.java:93 |
| T19 | POST `/api/v1/timeline/mutes`（本文） | TimelineMuteController#addMute（@SelfScopedEndpoint） | 内 | なし（本文の mutedType・mutedId は対象であって、スコープではない） | 認証済み。対象が存在するかは確かめない | 本人 | — | 401 | —／—／—（存在しない対象でも作る） | S | 本人スコープ | なし（存在を確かめないので、オラクルにもならない） | TimelineMuteController.java:50、TimelineMuteService.java:44 |
| T20 | DELETE `/api/v1/timeline/mutes?mutedType&mutedId` | TimelineMuteController#removeMute（@SelfScopedEndpoint） | 内 | なし | 認証済み | 本人 | — | 401 | 自分の行だけを対象にする。不在時の応答は**未確定** | S | 本人スコープ | なし | TimelineMuteController.java:74、TimelineMuteService.java:76 |
| T21 | GET `/api/v1/timeline/mutes` | TimelineMuteController#getMutes（@SelfScopedEndpoint） | **TSV 外** | なし | 認証済み | 本人 | — | 401 | —／—／— | S | 本人スコープ | なし | TimelineMuteController.java:97、TimelineMuteService.java:91 |
| T22 | POST `/api/v1/timeline/attachments/upload-url`（本文。動画） | TimelineAttachmentController#getVideoUploadUrl | 内 | **本文**の scopeType と数値の scopeId | `TimelineAttachmentAccessGuard#checkCanUpload`: PUBLIC・PERSONAL は検証なし。TEAM・ORG は書きの在籍。不正な scopeType は 403 | — | — | 401 | 403 COMMON_002／—／403 | A（BodyAdvice）→S | スコープ所属 | 数値だけなので維持。**PERSONAL で他人の userId を指定できるか**は検証が無いと読めるが、影響（保存先のキーだけか）は**未確定** | TimelineAttachmentController.java:39、TimelineVideoAttachmentService.java:60、TimelineAttachmentAccessGuard.java:48 |
| T23 | POST `/api/v1/timeline/attachments/upload-image-url`（本文。画像） | TimelineAttachmentController#getImageUploadUrl | 内 | T22 と同じ | T22 と同じ（クォータ確認の前に判定する） | — | — | 401 | T22 と同じ | A→S | スコープ所属 | T22 と同じ | TimelineAttachmentController.java:53、TimelineImageAttachmentService.java:59-66 |
| T24 | GET `/api/v1/public/teams/{teamId}/timeline-posts` | PublicTimelinePostController（@IntentionallyPublic、クラス単位） | 内（publicview） | パス変数（Long。直前のリテラルが `teams` なので、`ScopeSlugIdConverter` が slug も解決する、A） | 不要。チームが visibility=PUBLIC、ACTIVE、未アーカイブで、`timeline_posts_public` が真であること | なし | 非公開のチームは不在と同じ扱い（ただし code が違う） | **permitAll（F 段を通過）** | 対象外／対象外／**slug の不在は 404 COMMON_005（A）、数値の不在と、存在するが非公開のチームは 404 PUBLIC_001（S）** | A→S | 公開 | **slug の経路で code が割れる**（不在は COMMON_005、非公開だが存在すれば PUBLIC_001）→ **修正対象**（既存 CMP-261207-0820） | PublicTimelinePostController.java:72、PublicTimelinePostQueryService.java:68-80、config/SecurityConfig.java:386 |
| T25 | GET `/api/v1/public/organizations/{slug}/timeline-posts` | PublicTimelinePostController（@IntentionallyPublic） | 内（publicview） | パス変数 slug（Controller が `getPublicOrganization` で解決） | 不要。組織が公開であること | なし | 非公開は不在と同じ | **permitAll** | 対象外／対象外／404 PUBLIC_001（不在も非公開も同じ） | S | 公開 | 規約どおり | PublicTimelinePostController.java:92、PublicTimelinePostQueryService.java:98、config/SecurityConfig.java:392 |

### 2.3 件数

| 集計 | 件数 |
|---|---|
| 総行数 | **83**（掲示板 58、タイムライン 25） |
| TSV 内／TSV 外 | 61／22（掲示板 43／15、タイムライン 18／7） |
| 区分外 | 0 |

### 2.4 区分ごとの内訳

| 区分 | 件数 | 行 |
|---|---|---|
| 公開 | 2 | T24、T25 |
| 本人スコープ | 6 | T2、T17〜T21 |
| スコープ所属 | 47 | 掲示板 34（B1〜B4、B10、B11、B15〜B17、B19〜B21、B25、B27〜B30、B37〜B40、B44〜B47、B49〜B57）。タイムライン 13（T1、T3、T4、T5、T7、T10、T12〜T16、T22、T23。このうち T3・T5 は絞り込み型） |
| 管理 | 5 | B5、B31、B58、T9、T11 |
| 委譲権限つき | 23 | 掲示板 21（B6〜B9、B12〜B14、B18、B22〜B24、B26、B32〜B36、B41〜B43、B48）。タイムライン 2（T6、T8） |
| 合計 | 83 | |

`BRANCH_ESCALATION` の印が付いた行（§1.1 補足の(b)）は3行ある。B20・B39（`filter=unread` のときだけ管理）は主経路のスコープ所属に、T6（本文の `deliveryScope` で配下配信を指定したときだけ管理）は主経路の委譲権限つきに数えた。

### 2.5 規約との食い違いの仕分け

仕分けは2段で行う。

**(1) 経路の系統ごとの食い違い**（どの行の欄に書いてあるかにかかわらず、系統に属するすべての行に当てはまる）

| 系統 | 行 | 仕分け | 理由 |
|---|---|---|---|
| B2 の数値経路: 非所属も不在スコープも 404 `BULLETIN_002`（注P4 の例外） | B2 | 規約どおり（食い違いなし） | Facade が畳み込む |
| 数値 scopeId の非所属と不在が、同じ 403 `COMMON_002`（注P4、注T3） | B1、B3〜B26、B27、B29、B30、B38、B40、B41、T1、T4、T6、T22、T23 | **既存仕様として維持** | §3.3.1 の型であり、入力軸で応答が割れない |
| slug の不在が 404、非所属が 403（注P4、注T4）。B2 だけは status が同じ 404 で code が割れる（`COMMON_005` と `BULLETIN_002`） | B1〜B26、B27、B29、B30、B40、T1、T6（32行） | **修正対象**（既存 CMP-261207-0820、slug 解決の統一は CMP-261202-1617） | slug でスコープの実在が分かる |
| 未知の scopeType で 500 になる疑い（注P1） | B1〜B26 | **修正対象**（新規 CMP-261216-0926、P3） | 存在オラクルではなく、入力検証の欠落 |

**(2) 行に固有の食い違い**

| 仕分け | 行数 | 行と CMP-ID |
|---|---|---|
| 既存仕様として維持 | 12 | スコープ内で、権限判定が資源検索より先にあり 403 に揃う: B7、B8、B9、B13、B14、B23、B24、B26。所属者だけが見える範囲の 403（`BULLETIN_011`・`BULLETIN_014`）: B5、B6、B17。入力検証の 400 が先に出る: B25。（T8・T9・T11 の「見える投稿への 403」も維持だが、この3行は下の修正対象に数える） |
| 修正対象（既存行あり） | 28 | **CMP-261119-1929**（ID 指定の書き込みで、越境 403 と不在 404 が割れる）: B31〜B36、B42、B43、B45〜B50、B53、B54、B58 の17行。**CMP-261207-0820**（読み取りの存在オラクル）: B2・B28・B55（PERSONAL の他人スレッド。B28 は**未確定**）、B37、B39、B44、B51、B52、T24（slug の code 割れ）の9行。**CMP-261119-1930**（添付の不在コードの割れ）: B56、B57 の2行。B50〜B52 の 500 は、既存の **CMP-261209-1521** を併記した |
| 修正対象（新規起票） | 6（既存行に数えた B33・B58 を除く） | **CMP-261216-0922**（P1）: T6、T12（TEAM・ORG で SUPPORTER・GUEST の新規投稿とリアクションを拒否しない）。**CMP-261216-0923**（P1）: T14（投票の選択肢が当該投票に属するかを確かめない）。**CMP-261216-0924**（P1）: T8、T9、T11（見えない投稿への 403 `TIMELINE_002` による存在オラクル。T9 の委譲権限の差も調べる）。**CMP-261216-0925**（P1）: B58（添付の削除の門の不揃い）。**CMP-261216-0926**（P3）: B33（不正な priority で 500 になる疑い）と注P1 |
| 行に固有の食い違いなし | 37 | 上に挙げなかった行 |
| 合計 | 83 | 12＋28＋6＋37 |

## 3. 所見（表から読み取れる型）

### 3.1 スコープの取得元の型

- **パス変数**（`{scopeType}/{scopeId}`）: B1〜B26 の26行。解決するのは Controller の中の `BulletinScopeIdResolver` で、`ScopeSlugIdConverter` は通らない。
- **クエリ**: B27、B40、T1、T4。`scope_type` と `scopeType` の綴りが、掲示板とタイムラインで揃っていない。
- **リクエスト本文**: B29、B38、B41、T6、T22、T23。本文のスコープ指定は、閉鎖中の種別を `ExtendedScopeTypeBodyAdvice`（A 段）で塞ぐが、所属の判定は S 段まで行かない。
- **multipart**: B30 だけ。data パートに BodyAdvice が効くかは**未確定**。
- **資源 ID からの逆引き**: B28、B31〜B37、B39、B42〜B58、T7〜T16。**この型の掲示板の行で、ID 指定の越境 403 と不在 404 が割れている**（17行の書き込みと、読み取りの B37・B39・B44・B51・B52）。ただし Facade（`BulletinReadFacade`）を通る読み取りの B28・B55 は、TEAM・ORG について規約どおりである。
- **なし**: T2、T3、T5、T17〜T21。本人スコープと、絞り込み型の横断読み取り。

### 3.2 拒否応答の型

- **スコープ付きパスの子資源**（B2、B4、B5、B11、B15〜B19、B22）は、資源をスコープ条件つきで引くので、越境と不在が同じ 404 になる。規約どおりである。
- **スコープ内で 403 を返す既存の契約**（維持）
  - 権限判定が資源検索より先にあるもの: B7、B8、B9、B13、B14、B23、B24。
  - 作成者でない所属者への 403 `BULLETIN_011`: B5、B17。
  - 可視の投稿への 403 `TIMELINE_002`: T8、T9、T11。
  - 安否確認スレッドの削除への 403 `BULLETIN_014`: B6。
- **400 を返す既存の契約**
  - 親返信の不一致は 400 `BULLETIN_012`（B16）。
  - 不正な folder_id は 400 で、スコープ判定より前に出る（B25）。
  - 大会スコープの slug は 400（B27、B40）。
  - PERSONAL の slug は 400（注P3）。
  - 未知の scope_type は、グローバル経路では 400 `COMMON_001`（注G3）。スコープ付きパスでは 500 の疑い（注P1）。
- **数値 scopeId の非所属と不在は、同じ 403 `COMMON_002`** になる（§3.3.1 の型）。一方、**slug 経路の不在だけが 404 になり、応答が割れる**（掲示板は `COMMON_005`、タイムラインは `TIMELINE_001`、公開タイムラインのチームは `COMMON_005` と `PUBLIC_001`）。slug を解決する者が3者（`BulletinScopeIdResolver`、`TimelineScopeIdResolver`、`ScopeSlugIdConverter`）いて、それぞれが別のコードを返す。
- **code だけが割れる存在オラクル**（status はどちらも 404）: B2 の slug 経路（`COMMON_005` と `BULLETIN_002`）、B56（`BULLETIN_002` と `BULLETIN_025`）、B57（`BULLETIN_002` と `BULLETIN_007`）、T24（`COMMON_005` と `PUBLIC_001`）。

### 3.3 実行段の型

- I 段で拒否するのは、閉鎖中の拡張スコープだけである（`ExtendedScopeTypeInterceptor`、`TimelinePostScopeInterceptor`）。後者は資源を引いてから、**見える人にだけ** 403 を返す設計なので、見えない人には後段の不在応答が返り、オラクルにならない。
- C 段（Controller の中）で、スコープの解決と、slug 不在の 404 が決まる。**所属を判定する前に slug の存在が露わになる**ことが、slug の割れの原因である。
- 所属・権限・本人性はすべて S 段にある。`@PreAuthorize` は0件。

### 3.4 門の不揃い

- 「他人の物を消す」操作に使う門が、資源によって違う。
  - スレッド・返信・カテゴリ・フォルダの削除は `requireManageContent`（委譲権限つき）。
  - 添付の削除は `checkOwnerOrAdmin`（管理。DEPUTY_ADMIN なら MANAGE_CONTENT が無くても通る）。
  - タイムラインの削除は `checkCanManage`（管理）。仕様は「DEPUTY_ADMIN は MANAGE_TIMELINE を持つ場合」としている。
- 「本人」の判定は、添付の削除（B58）だけが所属を確かめない。`ScopeConcealingAccessGate#requireOwnerOrAdminOrConceal` は、本人の経路にも親チームの上限を掛けている（`common/ScopeConcealingAccessGate.java` の CMP-261124-0159 の注記）。
- タイムラインのピン留め一覧（T4）は `scopeVillageId` を受け取らず、Service に村 ID として null を渡すので、VILLAGE を指定すると村の所属者でも 403 になる。フィード（T1）は `scopeVillageId` を受け取って村の判定に入るので、同じ Service の2つの入口で挙動が違う。認可の規約との食い違いではないため、仕分けには数えていない。
- 努力記録が元の投稿への操作（T6 の返信・リポスト、T8・T9・T11・T12・T13・T16）は、可視性や権限の判定の後に `TimelineEffortOperationGuard#rejectIfEffortSource` が 403 `EFFORT_003` を返す。読み取り（T1・T5・T7・T10）は共有の F00 で絞り、見えなければ不在と同じに扱う。一方、投票（T14・T15）にはこの判定が無い。
- **bulletin・timeline のパッケージは、§3.3.2 の `ScopeConcealingAccessGate` を一度も使っていない**。秘匿は Facade（掲示板の読み取り）と `requireVisiblePost`（タイムライン）が個別に実装している。

### 3.5 未確定のまま残した箇所

1. B1・B3 の一覧で、下書きと F00 による行の絞り込みがあるか。
2. B15 の返信一覧が、F00 の可視性（`assertCanView`）を通しているか。
3. B28 の PERSONAL 経路の実際の応答。
4. B30 の multipart data パートに `ExtendedScopeTypeBodyAdvice` が効くか。
5. B38 の slug の扱い。
6. T20 で、存在しないミュートを外したときの応答。
7. T22 で、PERSONAL に他人の ID を指定したときの影響。
8. `ExtendedScopeTypeInterceptor` と `TimelinePostScopeInterceptor` の実行順。
9. `MANAGE_CONTENT` を持てるロールの範囲。
10. 注P1（未知の scopeType で 500）と B33（不正な priority で 500）の実際の応答。どちらも試験未実施。
11. T12・T13・T16 で、努力記録の共有が F00 で見えない投稿に 403 `EFFORT_003` が返るか（`requireVisiblePost` は共有の F00 を見ない）。返るなら、詳細（T7）の 404 と割れる存在オラクルになる。
12. T14・T15 で、努力記録が元の投稿に投票が付きうるか。付きうるなら、共有の F00 を見ない分だけ詳細（T7）と応答が割れる。

### 3.6 区分の定義で判断に迷った境目（分類隊への申し送り）

1. **一部の分岐だけが上位の資格を要求する EP**（B20・B39 の `filter=unread` は ADMIN 限定、T6 の `deliveryScope` は管理）
   - 殿の裁定（2026-12-16）により、**主経路の区分を採る**。判定条件は §1.1 補足の(b)に機械的に書いた。
   - 上位の分岐は、区分の欄に `BRANCH_ESCALATION` の印と条件を併記する。
   - 資源の持ち主・状態で分岐する場合（本人か他人か、ロック中か）は(a)に当たり、従来どおり順位の高い区分を採る。
2. **本人なら無条件、他人なら委譲権限**（B6・B18・B32・B48）は「委譲権限つき」とした。一方、**本人なら無条件、他人なら管理ロール**（B5・B31・B58・T9）は「管理」とした。本人の分岐が付くかどうかは区分に影響させず、「本人性」の欄にだけ記録した。
3. **書き込みにロールの下限があるもの**（B4 は MEMBER 以上で、SUPPORTER は除外）は、権限名を見ないので「スコープ所属」とした。
   - 同じ「投稿を作る」でも、タイムライン（T6）は MEMBER に `MANAGE_POSTS` を要求するので「委譲権限つき」になる。
   - そのため、似た操作が別の区分に分かれる。
4. **`requireAdminOrConceal` の名前と実体のずれ**（DEPUTY_ADMIN も通す）
   - 名前で区分すると誤る。必ず門の本体を読んで決めること。
   - bulletin・timeline では、この門の使用は0件だった。
