# 03. ロール・権限モデル（Role / Authority Model）— 認可基盤完全根治

> **ステータス**: 🟢 Phase 0〜5 実装完了（Phase 6 性能最適化のみ未着手）
> **方針更新**: 2026-11-15 の基本方針更新（§3.6）は記録済み。既存認可・UI の移行は未実施。
> **実装フェーズ**: Security Hardening Phase 2（認可基盤完全根治）
> **最終更新**: 2026-12-12
> **重大度**: ~~🔴 最重要セキュリティインシデント~~ → **🟢 根治済み（2026-06-02 点火）**
> **関連ドキュメント**: [README](README.md), [01 認可基盤](01_authorization_baseline.md), [02 Cookie とセッション](02_cookie_and_session.md), F01.1 認証, F01.2-04 セキュリティ運用, F03.5-04 セキュリティ運用

> 🟢 **認可基盤根治 Phase 1〜3 完了（#1266・2026-06-02 点火）**
> - Phase 1: JWT 全 5 発行経路で SYSTEM_ADMIN をロールに注入するよう修正
> - Phase 2: per-scope EP を `@accessGuard.isScopeAdmin(...)` SpEL ガードへ移行、生穴 5 EP を明示 Service 層認可で封鎖
> - Phase 3: `@EnableMethodSecurity(prePostEnabled = true)` を `SecurityConfig` に付与し 97 個の `@PreAuthorize` を実効化
> - Phase 4 相当: シフト PDF 負論理(E)・出席開示(D)の根治は **#1263（点火前の前哨修正・2026-06-02）で完了**
> - Phase 5 相当: 統合テストマトリクス 11 シナリオは **`AuthorizationIntegrationTest`（#1266）で全網羅済み**。本書ステータス確定は本 PR で実施
> - 残課題: Phase 6（認可層性能最適化・Valkey キャッシュ）のみ

> ※2026-06-02 時点の調査記録（下記 §2 の病巣カタログ）は実装当時の状態を記録したものです。その後 Phase 1〜3 で根治済み。

---

## 1. 概要

本書は **「どのロールが、どの権限（authority）を、どの強制ポイントで持つか」** を単一の正典として定義する。

セキュリティ調査（2026-05-29）で、認証（ログイン・トークン失効）は堅牢に実装されている一方、**認可（誰が何をできるか）の強制が全面的に機能不全**であることが判明した。具体的には:

- JWT に載るロールが **全経路で `["MEMBER"]` 固定**であり、SYSTEM_ADMIN が誰にも付与されない
- `@EnableMethodSecurity` が未有効のため、コード上に存在する **97 個の `@PreAuthorize` がすべて実機で no-op**
- SecurityConfig フィルタ層の `hasRole("SYSTEM_ADMIN")` ルールは、JWT に SYSTEM_ADMIN が載らないため **全員 403（機能不全）**
- `TEACHER` 等の **存在しないロール（幻ロール）** を参照する宣言が残存

> **🟢 根治済み（2026-06-02 / #1266）**: 上記の機能不全は Phase 1〜3 の実装で根治された。§2 の病巣カタログは調査当時（2026-05-29）の記録を保存したもの。現在の実装状態は §8 の段階計画 Phase 表を参照すること。

この状態は「鍵のかかっていない金庫に『施錠済み』の札を貼っている」に等しい。本書はこれを **案①完全根治**（宣言＝強制を単一真実源とする）で塞ぐための正典モデル・段階計画・テスト戦略を定める。

### 1.1 本書の位置づけ

| 文書 | 役割 |
|---|---|
| [01](01_authorization_baseline.md) | **パス単位**の粗い境界（公開/認証必須/ロール必須）。SecurityFilterChain の許可リスト |
| **本書（03）** | **ロール・権限の意味論**と**強制ポイント**の正典。JWT claims のロール設計、SpEL ガード、`@PreAuthorize` カタログ |
| [02](02_cookie_and_session.md) | トークンの保存・属性・失効。本書の「失効保証」はここに依存 |
| F01.1 | 認証フロー（発行・MFA・OAuth）。本書は JWT roles claim の意味論を F01.1 と同期させる |

01 が「ドア」、本書が「鍵と権限証」である。両者は多層防御（§4）として併存する。

---

## 2. 現状分析（病巣カタログ）

本章は **実コードの file:line を根拠**に、認可基盤の機能不全を網羅的に列挙する。すべて 2026-05-29 時点の `origin/main` を対象とする。

### 2.1 病巣①: JWT 発行全 5 経路がロール固定

JWT を発行する経路はすべて `List.of("MEMBER")` をハードコードしている。SYSTEM_ADMIN を含む実ロールが一切 claims に載らない。

| # | 経路 | file:line | 発行内容 |
|---|---|---|---|
| 1 | 通常ログイン | `auth/service/AuthService.java:414` | `issueAccessToken(user.getId(), List.of("MEMBER"))` |
| 2 | 2FA 検証後 | `auth/service/Auth2faService.java:462` | `issueAccessToken(userId, List.of("MEMBER"))` |
| 3 | OAuth ログイン | `auth/service/AuthOAuthService.java:320` | `issueAccessToken(userId, List.of("MEMBER"))` |
| 4 | WebAuthn 検証後 | `auth/service/AuthWebAuthnService.java:581` | `issueAccessToken(userId, List.of("MEMBER"))` |
| 5 | リフレッシュ（ローテーション） | `auth/service/AuthTokenRotationService.java:88` | `issueAccessToken(userId, List.of("MEMBER"))` |

発行本体 `AuthTokenService#issueAccessToken`（`auth/service/AuthTokenService.java:74-87`）は受け取った `roles` をそのまま `.claim("roles", roles)` に格納するだけで、**呼び出し側が固定値を渡している限り SYSTEM_ADMIN は永遠に載らない**。

> 補足: F01.1 §JWT ペイロード仕様（`docs/features/F01.1_auth.md:1246-1286`）は **「`SYSTEM_ADMIN` のみ特別扱いで JWT に載せる」設計を既に明文化している**。つまり設計意図は正しく、**実装だけが設計に追いついていない**（ドキュメントとコードの乖離）。本根治は「実装を設計に合わせる」作業である。

### 2.2 病巣②: JwtAuthenticationFilter が DB 補完しない

`config/JwtAuthenticationFilter.java:63-69` は claims の `roles` からのみ authority を構築する。

```java
List<String> roles = claims.get("roles", List.class);                       // ["MEMBER"] のみ
List<SimpleGrantedAuthority> authorities = roles != null
        ? roles.stream().map(role -> new SimpleGrantedAuthority("ROLE_" + role)).toList()
        : List.of();
```

DB から SYSTEM_ADMIN を補完するロジックは存在しない。結果として、**SecurityContext には `ROLE_MEMBER` しか入らず、誰も `ROLE_SYSTEM_ADMIN` / `ROLE_ADMIN` を持たない**。

### 2.3 病巣③: `@EnableMethodSecurity` が未有効 → 全 `@PreAuthorize` が no-op

プロジェクト全体を走査した結果、`@EnableMethodSecurity` / `@EnableGlobalMethodSecurity` は **どの `@Configuration` にも付与されていない**（コメント内の言及のみ。`faq/service/FaqAdminService.java:37` ほか 12 箇所が「未有効」と明記）。

Spring Security はメソッドセキュリティが有効化されていない限り `@PreAuthorize` を **完全に無視**する。よってコード上の **97 個の `@PreAuthorize`（メソッド/クラスレベル合算）がすべて実機で強制力ゼロ**である。内訳は §5 のカタログ参照。

### 2.4 病巣④: SecurityConfig フィルタ層 `hasRole("SYSTEM_ADMIN")` が全員 403

`config/SecurityConfig.java` のフィルタ層には SYSTEM_ADMIN を要求するルールが 4 系統ある。

| ルール | file:line | 対象 |
|---|---|---|
| Actuator（Health 以外） | `SecurityConfig.java:138-139` | info/metrics/prometheus/caches/threaddump/loggers |
| 年齢区分設定 | `SecurityConfig.java:211` | `/api/v1/admin/age-group-settings/**` |
| GDPR パージ管理 | `SecurityConfig.java:215` | `/api/v1/system-admin/gdpr/**` |
| system-admin 包括 | `SecurityConfig.java:234` | `/api/v1/system-admin/**` |

これらは正しく書かれているが、**病巣①②により誰も `ROLE_SYSTEM_ADMIN` authority を持たない**ため、SYSTEM_ADMIN 本人を含む**全員が 403**になる。すなわち system-admin 系 API は「誰も使えない」状態で稼働している。

加えて `SecurityConfig.java:137` の以下のコメントは **事実無根**である:

```java
// JwtAuthenticationFilter が "ROLE_SYSTEM_ADMIN" として authority を付与するため hasRole を使用
```

§2.2 のとおりフィルタは DB 補完しないため、この付与は起きていない。**このコメントの是正を Phase 2 のタスクとする**（本 PR ではコードを触らず、是正対象として明記するに留める）。

### 2.5 病巣⑤: 幻ロール・負論理

| 種別 | file:line | 内容 | 実機での挙動 |
|---|---|---|---|
| 幻ロール `TEACHER` | `school/controller/AttendanceDisclosureController.java:46,66,84` | `@PreAuthorize("hasRole('TEACHER') or hasRole('ADMIN')")` 3 EP | `TEACHER` は `roles` シードに存在しない（`db/migration/V2.014__seed_roles.sql` は SYSTEM_ADMIN/ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER/GUEST のみ）。method-security 有効化後は `hasRole('TEACHER')` も `hasRole('ADMIN')`（per-scope ロールゆえ JWT に載らない）も常に false → **3 EP が全員 403** |
| 負論理 `!hasRole('SUPPORTER')` | `shift/controller/ShiftPdfController.java:43` | SUPPORTER を弾く意図 | SUPPORTER は per-scope ロールで JWT に載らないため `hasRole('SUPPORTER')` は常に false → 否定は常に true → **SUPPORTER 排除が機能せず、かつ scope 検証もない**。誰でも任意 `scheduleId` の PDF にアクセスし得る（IDOR 兆候） |

### 2.6 病巣⑥: per-scope ロールを `hasRole` で表現している矛盾

`hasRole('ADMIN')` / `hasRole('DEPUTY_ADMIN')` は **どの組織・チームの ADMIN か**という文脈を持てない。ADMIN/DEPUTY_ADMIN は本質的に per-scope（`user_roles.team_id` / `organization_id` に紐づく）であり、JWT グローバルロールとして表現するのは設計的に誤りである。

該当: `hasRole('ADMIN')` 単独 17 件 + `hasRole('ADMIN') or hasRole('SYSTEM_ADMIN')` 10 件（§5 カタログ）。これらは method-security 有効化後も **JWT に ADMIN が載らない限り恒常 403** となるため、SpEL ガードによる per-scope 判定へ移行する（§3.3）。

### 2.7 唯一の救い: 失効機構と判定基盤は堅牢

根治の足場として、以下は **既に正しく実装済み**であり再利用できる:

| 基盤 | file:line | 提供機能 |
|---|---|---|
| JTI ブラックリスト | `AuthTokenService.java:185-191,219-227` | 単一デバイスログアウトで即時失効 |
| 全デバイス無効化タイムスタンプ | `AuthTokenService.java:199-203,237-250` | `iat < user_invalidated_at` で全 Access Token 無効化 |
| access token 15 分寿命 | `application.yml`（`mannschaft.jwt.access-token-expiration`） | ロール変更が最悪でも 15 分で反映 |
| SYSTEM_ADMIN 即判定 | `role/repository/UserRoleRepository.java`（`existsSystemAdminByUserId`） | 単一 SQL で、ACTIVE かつ未削除のプラットフォーム SYSTEM_ADMIN だけを判定可 |
| per-scope 判定の集約 | `common/AccessControlService.java`（`isSystemAdmin` / `isAdminOrAbove` / `checkAdminOrAbove` / `getRoleName`） | per-scope ロール判定の単一窓口 |
| 既存 SpEL ガード前例 | `admin/security/AdminRoleChecker.java`, `quickmemo/security/QuickMemoAccessGuard.java` | `@Component` Bean を `@PreAuthorize("@bean.method(...)")` で参照する定石 |

**ロール変更の即時反映**は、ロール付与/剥奪時に `setUserInvalidationTimestamp(userId)` を発火することで、対象ユーザーの全既存トークンを失効させて担保する（§6）。

---

## 3. 正典モデル（採用＝案①完全根治）

認可は **2 つの軸**で構成する。グローバル権限（SYSTEM_ADMIN）と per-scope 権限（team/org ADMIN/DEPUTY_ADMIN）で**強制の置き場所を変える**ことが核心である。

### 3.1 ロールの分類と強制ポイント

| ロール種別 | 具体ロール | スコープ | JWT に載せるか | 強制ポイント | 判定ソース |
|---|---|---|---|---|---|
| **プラットフォーム権限** | `SYSTEM_ADMIN` | グローバル（テナント非依存） | **載せる**（roles 配列に追加） | フィルタ層 `hasRole('SYSTEM_ADMIN')` ＋ メソッド層 `@PreAuthorize("hasRole('SYSTEM_ADMIN')")` | 発行時に `user_roles`（`existsSystemAdminByUserId`）から判定 |
| **per-scope 管理権限** | `ADMIN` / `DEPUTY_ADMIN` | team または organization | **載せない** | メソッド層 SpEL ガード（`@accessGuard.isScopeAdmin(...)`）→ `AccessControlService` 委譲 | リクエスト時に `user_roles` を都度参照 |
| **per-scope 一般** | `MEMBER` / `SUPPORTER` / `GUEST` | team または organization | **載せない** | Service 層メンバーシップ検証（`checkMembership` 等） | リクエスト時に `memberships` を都度参照 |
| **所有者** | （ロールではない） | リソース単位 | — | 所有者スコープのクエリ（`findByIdAndUserId` 等）＋ 所有者ガード Bean | リソースの `user_id` 照合 |

### 3.2 SYSTEM_ADMIN — JWT に載せる（roles 配列に追加する方式）

#### 3.2.1 採用方式と理由

**roles 配列に文字列 `"SYSTEM_ADMIN"` を追加する方式を正とする**（boolean claim 方式は採用しない）。

| 方式 | 内容 | 採否 | 理由 |
|---|---|---|---|
| **A. roles 配列追加（採用）** | `roles: ["MEMBER", "SYSTEM_ADMIN"]` | ✅ | フィルタの既存変換 `new SimpleGrantedAuthority("ROLE_" + role)`（`JwtAuthenticationFilter.java:68`）にそのまま乗る。SecurityConfig の `hasRole("SYSTEM_ADMIN")`（4 系統）が**コード変更なしで機能**する。Spring Security の `hasRole` は `ROLE_` プレフィクスを前提とするため、変換経路を一切いじらず済む |
| B. boolean claim（不採用） | `system_admin: true` | ❌ | フィルタに「claim を読んで authority に変換する」分岐を新設する必要がある。`hasRole` ではなく `hasAuthority('SYS')` 等へ全 SecurityConfig ルールを書き換える派生変更が発生し、根治の差分が無用に拡大する |

#### 3.2.2 発行時のロード注入（全 5 経路）

§2.1 の 5 経路すべてで、固定値 `List.of("MEMBER")` を**「常に MEMBER ＋ SYSTEM_ADMIN なら追加」**へ置き換える。発行ロジックは 1 箇所のヘルパーに集約し、5 経路はそれを呼ぶ形にする（重複・付け忘れ防止）。

```text
擬似コード（実装は Phase 1 / コードは本 PR 対象外）:

List<String> roles = new ArrayList<>();
roles.add("MEMBER");                                  // 全ユーザーの基底ロール
if (accessControlService.isSystemAdmin(userId)) {     // user_roles を 1 SQL 参照
    roles.add("SYSTEM_ADMIN");
}
String accessToken = authTokenService.issueAccessToken(userId, roles);
```

- 判定は既存 `AccessControlService#isSystemAdmin(userId)` → `UserRoleRepository#existsSystemAdminByUserId` を再利用（新規クエリ不要）。この判定は ACTIVE かつ未削除の利用者だけを SYSTEM_ADMIN として扱う。
- **リフレッシュ時も再判定する**（`AuthTokenRotationService:88`）。これにより SYSTEM_ADMIN を剥奪されたユーザーは、次回リフレッシュ（最長 15 分以内）で SYSTEM_ADMIN authority を失う。即時失効が必要な場合は §6 の無効化タイムスタンプを併用する。

#### 3.2.3 フィルタ層の付与

`JwtAuthenticationFilter`（`:67-69`）の変換ロジックは **変更不要**。roles に `"SYSTEM_ADMIN"` が含まれれば自動的に `ROLE_SYSTEM_ADMIN` authority が付く。これが §2.4 のコメントを「事実無根」から「事実」へと変える（コメント文言自体の是正は Phase 2 タスク）。

### 3.3 team/org ADMIN・DEPUTY_ADMIN — JWT に載せず SpEL ガードで都度判定

per-scope ロールを JWT に載せない理由は **マルチテナントでの破綻**である。1 ユーザーが複数組織・複数チームに異なるロールで所属し得るため、全スコープ分のロールを JWT に詰めるとトークンが肥大化し、かつロール変更の反映が遅延する。よって **リクエストのパス変数（teamId/organizationId）と突き合わせて都度 DB 判定**する。

#### 3.3.1 新設 SpEL ガード Bean の設計

> **旧方針・既存実装の記録**: 本項の SYSTEM_ADMIN 無条件許可は、2026-11-15 の最新方針（§3.6）ではテナント業務情報へのアクセス根拠にしない。以下は既存実装を説明する記録であり、新規実装の推奨ではない。**共通点1〜3（`ScopeConcealingAccessGate`・`AccessGuard`・`resolveEffectiveRole`）の短絡は撤去済み（戦役 Z-A PR3）。共通点4〜7（`UserScopeRoleSnapshot` の6判定・`AbstractContentVisibilityResolver` と個別 Resolver・publicview の `ViewerContextBuilder` と有料記事ゲート・dashboard `RoleResolver`）の短絡も撤去済み（戦役 Z-A PR4）。**

既存 `AdminRoleChecker` / `QuickMemoAccessGuard` の定石（`@Component("name")` ＋ `Authentication` 引数）に倣い、**per-scope 認可専用の単一ガード Bean** を新設する。`AccessControlService` に判定を委譲し、ロジックの二重化を避ける。

```java
package com.mannschaft.app.common.security;

/**
 * @PreAuthorize の SpEL からパス変数（scopeId）を参照して per-scope 認可を行うガード。
 * 判定本体は AccessControlService に委譲し、ロジックを一元化する。
 * 使用例: @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
 */
@Component("accessGuard")
@RequiredArgsConstructor
public class AccessGuard {

    private final AccessControlService accessControlService;

    /** 当該スコープの ADMIN/DEPUTY_ADMIN なら true（SYSTEM_ADMIN は特別扱いしない。現行実装。旧設計は「SYSTEM_ADMIN もしくは」だった）。 */
    boolean isScopeAdmin(Authentication authentication, Long scopeId, String scopeType);

    /** 当該スコープの ADMIN（DEPUTY 除く）なら true（SYSTEM_ADMIN は特別扱いしない。現行実装）。 */
    boolean isScopeStrictAdmin(Authentication authentication, Long scopeId, String scopeType);

    /** 当該スコープのメンバー（MEMBER 以上）なら true。 */
    boolean isScopeMember(Authentication authentication, Long scopeId, String scopeType);

    /** 当該スコープで指定 permission を保有するなら true（DEPUTY_ADMIN の細粒度権限用）。 */
    boolean hasScopePermission(Authentication authentication, Long scopeId, String scopeType, String permission);
}
```

**設計上の取り決め:**

1. ~~SYSTEM_ADMIN は常に通す~~ — **撤去済み（Z-A PR3）**。`isScopeAdmin` 等は SYSTEM_ADMIN を特別扱いせず、当該スコープのロールだけで判定する。旧記述は「内部で先に `isSystemAdmin` を確認し、true なら無条件許可」だった。
2. **null/非認証は false** — `authentication == null || !authentication.isAuthenticated()` で早期 false。`authentication.getName()` のパース失敗（`NumberFormatException`）も false（既存ガードと同挙動）。
3. **scopeType は文字列リテラル** — SpEL 内で `'TEAM'` / `'ORGANIZATION'` を渡す。`AccessControlService` の既存シグネチャ（`String scopeType`）と一致。
4. **委譲先の再利用** — `isScopeAdmin` → `AccessControlService.isAdminOrAbove`（旧設計は `isSystemAdmin` との OR。Z-A PR3 で撤去済み。現行実装は `isAdminOrAbove` のみ＋コンテンツ上限の検査）。`hasScopePermission` → `AccessControlService.checkPermission` の boolean 版（`roleService.hasPermission`）。新規 SQL は原則追加しない。
5. **boolean を返す（例外を投げない）** — `@PreAuthorize` の SpEL は boolean を期待する。`checkXxx`（void・例外送出）系ではなく `isXxx`（boolean）系に委譲する。

#### 3.3.2 適用形（per-scope EP）

```java
// Before（実機 no-op・per-scope 文脈なし）
@PreAuthorize("hasRole('ADMIN')")
@PostMapping("/teams/{teamId}/circulations")

// After（method-security 有効＋パス変数で都度判定）
@PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
@PostMapping("/teams/{teamId}/circulations")
```

#### 3.3.3 既存の明示 Service 層呼出との関係（多重防御として残置可）

circulation / shift / chat / faq の一部 EP は、`@EnableMethodSecurity` 未有効の現状を踏まえ **既に Service 層で `AccessControlService` を明示呼出している**（PR #1183 circulation / #1189 shift・chat / #1178 faq 系。`CirculationService.java:109` ほかにコメントあり）。

これらは SpEL ガード化した後も **そのまま残置してよい**（多重防御＝宣言と Service 層の二重で安全側）。method-security が将来何らかの理由で無効化されても Service 層が最後の砦として機能するため、**削除はリスクであり推奨しない**。新規 EP は「宣言（SpEL ガード）を第一防御、Service 層明示呼出を第二防御」とする方針を標準とする。

#### 3.3.4 スコープ種別の検査（CMP-261230-0814）

- **共通判定**: `AccessControlService` の管理者判定（`isAdmin` / `isAdminOrAbove` / `checkAdminOrAbove` / `checkScopeAdminOnly` / `checkOwnerOrAdmin` / `canActAsScopeAdminOnly`）と `resolveEffectiveRoleNames` は、種別が `TEAM` / `ORGANIZATION` の**完全一致**で、かつスコープ ID があるときだけ役割を返す。それ以外は「役割なし」（false・空・403 `COMMON_002`）。種別の既定値（「TEAM でなければ組織」など）を置かない。
- **入口**: 種別を文字列で受け取る API は、権限の確認より前に種別を検査し、対象外は入力エラー（400 `COMMON_001`）にする。別表記（小文字・複数形）を受け付ける API は、検査と同時に `TEAM` / `ORGANIZATION` へ正規化し、以後の判定・保存には正規化した値だけを使う。領収書のテナント向け API での `PLATFORM` は 403（F08.4 D-5）。
- **運営スコープ（PLATFORM）を正当に扱う処理**は `checkAdminOrAboveIncludingPlatform` を使う（SYSTEM_ADMIN だけが通る）。チーム・組織の判定では SYSTEM_ADMIN を理由に通さない（§3.6）。
- 固定するテスト: `AccessControlScopeTypeExactMatchTest`・`ScopeTypeExactMatchContractIT`。

### 3.4 所有者リソース

ユーザー本人のみがアクセスすべきリソース（メモ・履歴書・個人時間割等）は、**所有者スコープのクエリで限定**する。

- 第一防御: `@PreAuthorize("@quickMemoAccessGuard.canAccess(#id, authentication)")` 等の所有者ガード（既存）。
- 第二防御: Repository が `findByIdAndUserId(id, currentUserId)` で所有者外を物理的に取得不能にする。

`isAuthenticated()` のみの 36 EP（§5）は「ログインさえしていれば誰でも」を意味するため、**本来は所有者ガードが必要な EP が紛れていないか Phase 3 で個別精査**する（特に media upload・personal timetable・announcement feed 系）。

### 3.5 SYSTEM_ADMIN の UI 表示方針 — BEの許可経路とFEのスコープ管理者導線（CMP-260909-1509）

> **旧判断の記録**: 以下の2026-09-09判断のうち、SYSTEM_ADMIN 単独でのテナント業務アクセス許可と業務導線の一律除外は、2026-11-15 の最新方針（§3.6）で見直す。以下は既存方針・実装の経緯として保持し、現行の推奨とはしない。共通点1〜7の短絡は撤去済み（Z-A PR3・PR4）。個別サービスの直書きと UI の移行は後続。

**マスター判断（2026-09-09）**: プラットフォーム管理者（SYSTEM_ADMIN）は**運営専用の特別なアカウント**を想定しており、一般利用者アカウントとは**別の動作をするのが正**である。これは欠陥ではなく意図した設計であり、本節で明文化する。

#### BE 側（不変・本節では変更しない）

（旧記述。共通点1〜3は Z-A PR3 で撤去済み。現行実装では `ShiftAutoAssignService` に `isSystemAdmin` の先行確認は無く、SYSTEM_ADMIN もチームの ADMIN/DEPUTY_ADMIN の判定に従う。個別サービスの直書き短絡の残りは後続戦役で撤去する。）以下は旧設計の記録である。§3.3.1 のとおり、SYSTEM_ADMIN短絡を明示したロール判定経路は **SYSTEM_ADMIN を通す**（`isSystemAdmin(userId)` が true なら無条件許可）設計だった。旧実装の実例: `ShiftAutoAssignService`（`backend/src/main/java/com/mannschaft/app/shift/service/ShiftAutoAssignService.java:353,356,381,384,405,408`）は各 public 入口で `accessControlService.isSystemAdmin(userId)` を先に確認し、true なら即許可、false ならチームの `checkAdminOrAbove` / `isAdminOrAbove` へフォールバックする。**（旧設計）SYSTEM_ADMIN は当該チームの ADMIN/DEPUTY_ADMIN でなくても BE API は通る。** これは §3.6 の規約（運営専用・テナントに所属しない・素通しを足さない）に反するため現行の根拠にしない。

**実効権限経路の区別（CMP-261021-0020）**: `AccessControlService.checkPermission` は対象チームの実効権限を判定し、SYSTEM_ADMIN 単独を無条件に許可しない。フレンドの follow/unfollow と `GET /teams/{id}/friends/pending` は `MANAGE_FRIEND_TEAMS` があれば MEMBER も許可し、（SYSTEM_ADMIN 兼任者は §3.6 の規約上は想定外だが、この判定は SYSTEM_ADMIN かどうかを見ず対象チームの実効権限だけで決まる、という現行実装の事実の記述。）この経路の FE は `can('MANAGE_FRIEND_TEAMS')` に合わせ、以下のロール限定 UI 方針を適用しない。ほかの API のロール方針は本変更の対象外。

#### FE 側（本節で新規に明文化する方針）

> **2026-11-27 更新（戦役 Z-A PR5）**: 以下の「roleName が SYSTEM_ADMIN を返す」性質は解消済み。`/me/teams`・`/me/organizations` は実ロール（ADMIN/DEPUTY_ADMIN/MEMBER 等）だけを返し、`/me/permissions` の `roleName` も運営アカウント単独（所属なし）では null（未所属と同義）で、`SYSTEM_ADMIN` を返さない。FE の `roleName==='SYSTEM_ADMIN'` 前提の分岐（サイドバーのバイパス・設定ハブの兼任確認など）も削除した。以下は経緯の記録である。

上記 BE の寛容さとは独立に、**チーム運営の導線（スコープ管理者向け UI）には SYSTEM_ADMIN を出さない**。実効ロール解決（`AccessControlService.resolveEffectiveRoleName`、§8.3 [F00.5](../features/F00.5_membership_basis.md#83-supporter-階層-実装済み統合ロール解決)）は、ロール階層（`SYSTEM_ADMIN > ADMIN > DEPUTY_ADMIN > MEMBER > SUPPORTER > GUEST`）の優先度で**最強ロール 1 値**を返す（[F00.5 §13.6.4](../features/F00.5_membership_basis.md#1364-memberquerydispatcheroq-10--oq-2-の決着実装)）。**旧設計の記述**: 以前は SYSTEM_ADMIN を最優先で返していたため、SYSTEM_ADMIN が同時にチームの ADMIN でもある場合、`/api/v1/teams/{id}/me/permissions` の `roleName` は `SYSTEM_ADMIN` を返し、`ADMIN` は返らなかった。**現行実装（Z-A PR3 以降）**: `resolveEffectiveRole` / `resolveEffectiveRoleName` は `user_roles` のスコープ付き割当と所属ロールだけを解決し、プラットフォームロールの SYSTEM_ADMIN は返さない（`DefaultAccessControlService`）。SYSTEM_ADMIN は §3.6 のとおり通常のチーム・組織に所属しない前提のため、兼任の組み合わせ向けの分岐は設計・テスト対象外とする。

スコープ管理者向け UI の表示判定は、引き続き **`roleName` の等値比較で `ADMIN` / `DEPUTY_ADMIN` のみを対象にし、`SYSTEM_ADMIN` を含めない**のが正しい実装である（旧設計ではこの性質のため兼任者が弾かれていた。現在は兼任者を想定しないため、この比較は「運営専用アカウントに業務導線を出さない」ことの確認にすぎない）。

```ts
// frontend/app/pages/teams/[slug]/shifts/[scheduleId]/board.vue
// frontend/app/pages/teams/[slug]/shifts.vue
const isScopeAdmin = computed(
  () => roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN',
)
```

シフトボードの割当操作（枠への追加・外す・未割当プール・自動割当）の出し分け `canAssign` も同じ方針で、`roleName === 'ADMIN' || (roleName === 'DEPUTY_ADMIN' && can('MANAGE_SHIFTS'))` とする（CMP-261125-1336）。DEPUTY_ADMIN は MANAGE_SHIFTS を権限グループで付与された場合だけ割当操作が出て、持たない DEPUTY_ADMIN は閲覧のみ。（旧記述: 兼任者は `roleName` が `SYSTEM_ADMIN` になるため `shifts.vue` の入口判定と同じく含まれない。現行実装では `roleName` は SYSTEM_ADMIN を返さず、兼任者自体を §3.6 で想定しない。）

クイック確認（確認通知。F04.9）の導線の資格は、FE でロールから組み立てず、BE の判定値 `/me/permissions` の `canManageConfirmable` をそのまま使う（CMP-261020-1531 PR-A2）。値は送信・宛先プレビューの門と同じ `AccessControlService#hasAdminOrPermissionInScope(…, "SEND_NOTIFICATION")` で、チームと組織の両方で返す。ADMIN と、`SEND_NOTIFICATION` を持つ DEPUTY_ADMIN（V216 の既定付与で委任なしの DEPUTY_ADMIN も含む）が true、`SEND_NOTIFICATION` を持つ MEMBER は送信が 403 なので false。FE の `useRoleAccess().canManageConfirmable` は API の値を優先し、明示的な false を代用の式で上書きしない。値を返さない旧 BE だけ `isScopeAdmin || (DEPUTY_ADMIN && can('SEND_NOTIFICATION'))` で代用する（旧 BE の間は委任なしの DEPUTY_ADMIN が false になる既知の制約）。取得結果を反映するたびに新しい値か null で上書きし、取得失敗・スコープや本人の切替（`invalidatePermissions`）では null に戻して資格を false にする（旧い true を残さない）。判定値は取得元スコープと組で持ち、自動の再取得をしない `watchScope: false` でも、スコープが変わった時点で失効させる（元のスコープへ戻っても、切替前に出した要求の応答が遅れて届いても、再取得するまで false）。閲覧上限超過時（非公開チームで在籍を失いロールだけ残った人）は判定値 false。管理 API 側が在籍を確認しない既存の差（`hasAdminOrPermissionInScope` の ADMIN 判定は在籍を見ない）は台帳の別行で是正する。この値を使う導線はサイドバー（access `'confirmable-manage'`。メンバーレンズ中は出さない）、管理画面の middleware `confirmable-notification-guard`、回覧板画面の案内の 3 つで、レンズの条件を加えるのはサイドバーだけ。

- 参照実装: `frontend/app/pages/teams/[slug]/shifts/[scheduleId]/board.vue` の `isScopeAdmin`（シフトボードの自動割当ボタン・履歴ボタン）、`frontend/app/pages/teams/[slug]/shifts.vue` の `isScopeAdmin`（「シフトボード」ボタン）。
- **UI を隠すことは認可の代替ではない。** BE 側の認可は FE の出し分けとは別に判定される（旧設計では SYSTEM_ADMIN を常に許可していたが、現行実装は共通の門の短絡を撤去済み。残る個別サービスの短絡は §3.6 のとおり順次撤去する）。いずれにせよ、このボタンを消すことが認可の代わりになるわけではない。あくまで「運営専用アカウントに、一般利用者向けの業務導線を出さない」という UX 上の方針である。
- **この等値比較は将来「バグだ」と誤解して `hasRoleOrAbove` 的な包含判定に書き換えないこと。** 書き換えると SYSTEM_ADMIN にもチーム運営導線が出てしまい、本節の方針に反する。

### 3.6 SYSTEM_ADMIN とテナント業務情報の分離（2026-11-15 マスター判断）

**最新方針**: プラットフォームの運営管理権限と、各チーム・組織の業務情報へのアクセス権限を分離する。セキュリティリスクを減らすため、SYSTEM_ADMIN であることだけを理由に各チーム・組織の業務情報へアクセスできないことを基本とする。（旧記述: 「SYSTEM_ADMIN を持つ利用者も、通常の所属先・役割・担当権限で許可される範囲では業務利用できる」。SYSTEM_ADMIN と通常の所属・役割の兼任は、2026-12-16 の裁可で想定外とした。下記の同日項を参照。）

**シフト管理への適用（CMP-261125-2114・2026-11-25 実装）**: シフトの管理操作と閲覧は、ADMIN と `MANAGE_SHIFTS` を持つ DEPUTY_ADMIN だけに許可する（`AccessControlService#hasAdminOrPermissionInScope`）。チームのシフト設定の切替（`deputy_shift_view_enabled`・`deputy_hourly_rate_view_enabled`、既定 OFF）が ON のときに限り、`MANAGE_SHIFTS` 無しの DEPUTY_ADMIN にも**閲覧だけ**を許す。管理・閲覧とも**チームへの在籍も要求する**（ADMIN の判定 `isAdmin` は user_roles だけを見て在籍を問わないため、退会済みでロールだけ残った ADMIN は拒否。共通の `isAdmin` は変えず shift ゲートで追加検査する）。時給を見せる切替（`deputy_hourly_rate_view_enabled`）の変更は在籍中のチーム ADMIN だけで、MANAGE_SHIFTS 付き DEPUTY_ADMIN にも許さない（金額の開示範囲を決める設定のため。マスター裁定 2026-11-25）。在籍の判定は共通の門 `ScopeContentAccessGate#canAccessScopeContent` を通し、非公開チームに在籍する MEMBER 未満（是正前データのサポーター・ゲスト）は越境と同じ不在と同一の 404 にする（親チーム上限。F00 §20.4・AC-0159-94）。チームロールを持たない SYSTEM_ADMIN は、操作も閲覧も他の部外者と同じに拒否する（shift ドメインの `ShiftManageAccessGate` に SYSTEM_ADMIN の短絡は無い。§3.5 の SYSTEM_ADMIN 短絡の記述のうち、シフトに関するものは本項で置き換える。`ShiftAutoAssignService` 等の実例も現行ではこの経路に従う）。仕様: `docs/features/F03.5_shift/04_security_operations.md` §6。

**カルテへの適用（CMP-261205-2113・2026-12-06 実装）**: カルテ（F07.4。顧客の施術記録・アレルギー・写真）の読み書きは、チームの ADMIN と `MANAGE_CHARTS` を持つ DEPUTY_ADMIN だけに許可する（`ChartAccessAuthorizer#requireManage`。判定は共通の門 `ScopeContentAccessGate#checkScopeContentAccess` → `#hasScopeAdminOrPermission(…, "MANAGE_CHARTS")`）。`MANAGE_CHARTS` は V288 でカタログへ登録し ADMIN にだけ既定付与する。DEPUTY_ADMIN は権限グループで付与された場合だけ扱え、既存の DEPUTY_ADMIN は付与されるまで扱えない（M-2）。MEMBER に `MANAGE_CHARTS` を含む権限グループを付けても効かない（DEPUTY_ADMIN のときだけ有効。権限グループ画面で注記する）。チームロールを持たない SYSTEM_ADMIN は部外者と同じに 403（M-1）。判定はカルテを引く前に行い、非管理者には存在しないカルテ ID でも同じ 403 を返す。顧客本人のマイカルテ（`/api/v1/charts/me`・`/api/v1/charts/me/{id}`）は `customer_user_id = 認証主体` かつ共有済みで引く自己スコープの経路で、チームへの在籍を問わず、顧客向けの専用 DTO だけを返す（M-3・M-6）。FE の出し分けは `resolveChartManage`（`roleName === 'DEPUTY_ADMIN' && permissions に MANAGE_CHARTS`、または `isScopeAdmin`）で、管理者でなければ一覧 API を呼ばず「権限がありません」を出しマイカルテへ案内する（M-7）。仕様: `docs/features/F07.4_chart.md` §2・§4・§6。カルテの作成・コピーでは、顧客（`customer_user_id`。コピーはコピー元の顧客）がチームに在籍する有効な正式メンバーであることも確かめ、満たさなければ 422 `CHART_015`（存在しない利用者も同じ 422。`ChartAccessAuthorizer#requireCustomerInTeam` → `ScopeContentAccessGate#isActiveRegularTeamMember`。CMP-261205-2114）。作成・コピー・更新（更新は送られた担当者が null でなければ、変えていなくても毎回）では、担当者（`staff_user_id`。null は担当者なし）がチームに MEMBER 種別で在籍する有効な ADMIN / DEPUTY_ADMIN、**または担当スタッフの権限（`SERVE_AS_STAFF`）をチームの MEMBER 向け権限グループで持つ MEMBER** であることも確かめ、満たさなければ 422 `CHART_022`（存在しない利用者・SUPPORTER 種別の管理者も同じ 422。`ChartAccessAuthorizer#requireStaffInTeam` → `ScopeContentAccessGate#isActiveTeamStaff`。CMP-261206-1753・CMP-261216-1048）。施術記録（F07.1。`service_records.staff_user_id`）の担当者も同じ条件・同じ判定で確かめ、作成・一括作成・更新（null でなければ変えていなくても毎回）・複製（省略時に入る操作者を含む）で満たさなければ 422 `SERVICE_RECORD_023`（一括作成は `ScopeContentAccessGate#filterActiveTeamStaff` で 1 回に判定。CMP-261216-1048。仕様: `docs/features/F07.1_service_records.md` §5「担当者（staff_user_id）の条件」）。予約の枠・週間テンプレート・ライン（`reservation_slots.staff_user_id`・`reservation_slot_templates.staff_user_id`・`reservation_lines.default_staff_user_id`）の担当スタッフも同じ条件・同じ判定で確かめ、作成・更新（null でなければ変えていなくても毎回）で満たさなければ 422 `RESERVATION_057`（`ReservationStaffValidator#requireAssignable` → `ScopeContentAccessGate#isActiveTeamStaff`。CMP-261216-1048 PR-2。仕様: `docs/features/F03.4_reservation.md` §3・`F03.4.2_reservation_slot_template.md` §4）。予約の操作者の認可（`@accessGuard.isScopeAdmin`）は変えない。担当スタッフの権限だけの MEMBER は予約を管理できない（403）。テンプレからの枠の自動生成でも、生成のたびにテンプレの担当者を `ScopeContentAccessGate#filterActiveTeamStaff`（1 実行 1 本）で確かめ、なれない人なら枠の担当を NULL にして、管理者（`ScopeContentAccessGate#listActiveTeamAdminRecipients`: 在籍中の ADMIN と `MANAGE_RESERVATIONS` を持つ在籍中の DEPUTY_ADMIN を、MEMBER 種別・アーカイブなし・SUPPORTER 行なし・未削除かつ ACTIVE に絞る）へ直るまで 1 回だけ通知する（CMP-261216-1048 PR-3。仕様: `F03.4.2_reservation_slot_template.md` §5.8）。

**担当スタッフの権限（`SERVE_AS_STAFF`。CMP-261216-1048・2026-12-16 実装）**: カルテ・施術記録の担当者（`staff_user_id`）になれる人は、チームに MEMBER 種別で在籍する有効な ADMIN / DEPUTY_ADMIN **または** 削除されていないチームの MEMBER 向け（`target_role='MEMBER'`）権限グループで `SERVE_AS_STAFF`（表示名「担当スタッフになれる」）を持つ、在籍中・有効な MEMBER とする。「担当スタッフ」という新しいロールは作らない。判定の正本は `TeamRecipientAccessQuery#findActiveTeamStaff`（native クエリ 1 本）の 1 か所で、`ScopeContentAccessGate#isActiveTeamStaff`（単件）・`#listActiveTeamStaffIds`（カルテの担当者候補 API）・`#filterActiveTeamStaff`（一括。施術記録の一括作成）がこれを共有し、カルテと施術記録は同じ判定を使う（判定を 2 か所に書かない）。
- **カタログと既定付与**: V308 でカタログへ登録し、ADMIN にだけ `is_default=1` で既定付与する（実効権限の一覧の表示を他の権限と揃えるため。担当者の判定には使わない）。DEPUTY_ADMIN・MEMBER には `role_permissions` 行を作らない。MEMBER に天井行を置くと `team_role_permissions` の上書きで、グループを持たないメンバー全員が黙って `hasPermission(SERVE_AS_STAFF)=true` になり、担当者の判定（権限グループ経由だけを見る）とずれるため。付与は権限グループ経由に一本化する。
- **付与できる人と対象ロール（マスター裁定 B、2026-12-23 マスター裁定）**: 権限グループの作成・更新・複製・削除・割当は、含む権限にかかわらずスコープの ADMIN 本人だけができる（CMP-261211-1354。下の「権限グループへの適用」）。`SERVE_AS_STAFF` もこれに従い、ADMIN が MEMBER 向けグループに含めて割り当てる。当初の裁定 A（DEPUTY_ADMIN も割り当てられる）は 2026-12-23 マスター裁定で置き換えた（DEPUTY_ADMIN は 403）。担当者になっても、カルテや施術記録の管理の権限は増えない（担当スタッフの権限だけを持つ MEMBER がカルテの管理経路を叩くと 403）。DEPUTY_ADMIN 向けグループにも含められるが、DEPUTY_ADMIN は権限が無くても担当者になれるので、権限グループの画面で「副管理者はこの権限が無くても担当スタッフになれます」と注記する。組織の権限グループに含めても担当者の判定では数えない（画面で「チームの権限グループでのみ有効」と注記する）。
- **`hasPermission(SERVE_AS_STAFF)` との違い（意図したもの）**: 権限を持たない DEPUTY_ADMIN は `hasPermission` が偽でも担当者になれる。組織の MEMBER 向けグループに含めると組織スコープの `hasPermission` は真だがチームの担当者にはなれない。降格後に残った DEPUTY_ADMIN 向けグループの割当は、実効ロールと対象ロールが一致しないので、どちらも偽。担当者の判定は在籍（アーカイブなし）・SUPPORTER 行なし・未削除かつ ACTIVE も要求する。複数のグループから同じ権限を得ても候補には 1 回だけ出る。
- **MEMBER 向けグループの副作用（既存仕様。規則は変えない）**: MEMBER に一致するグループが 1 つでも割り当てられると、そのメンバーの実効権限は MEMBER の既定（V2.016 とチームの上書き）ではなく、割り当てたグループの権限の和集合だけになる（`RoleService#resolveEffectivePermissions`）。`SERVE_AS_STAFF` だけのグループを割り当てると既定の権限（スケジュール・ファイル・投稿の管理など）は外れるので、必要なら同じグループに含める。権限グループの画面で、対象ロールがメンバーのグループには常にこの注記を出す。最後のグループを外すと実効権限は既定に戻り、担当者の判定は（実効権限のキャッシュに関係なく）即座に偽になる。
- **担当者を外す操作**: 担当者になれなくなった人が残ったカルテ・施術記録・予約の枠とラインは、担当者を送らない更新（省略）なら保存できる（据え置き）。送られた担当者が null でなければ毎回検証する。予約の週間テンプレートだけは更新の `clearStaffUserId=true` で担当を外せる（clear が優先し、同時に送られた担当者は検証しない）。
- 固定するテスト: `ChartStaffMatrixIT`（権限まわりの役割 × 状態 × 経路と操作者の 403）・`ServiceRecordStaffMatrixIT`（施術記録）・`ReservationStaffMatrixIT`（予約の枠・テンプレ・ライン。判定の順・操作者の 403・テンプレの clear を含む）・`ChartStaffCandidateN1IT`（照会の回数）・`ServeAsStaffPermissionIT`（実効権限の変化と `hasPermission` との違い）・`TeamRecipientAccessQueryMembershipParityIT`（担当者の判定と宛先用の在籍判定の在籍条件）・`DeadPermissionCatalogFlywayIT`（カタログと既定付与、Flyway 実スキーマでの native クエリ）。

**領収書への適用（CMP-261208-1107・2026-12-10 実装）**: 領収書（F08.4）の管理経路（一覧・詳細・PDF・CSV・ZIP 作成/取得・但し書き候補・発行待ちキュー一覧/承認/一括承認/スキップ・再発行プレビュー・メール送信・発行・一括発行・プレビュー・承認）は、スコープ（TEAM・ORGANIZATION）の ADMIN と `RECEIPT_MANAGE` を持つ DEPUTY_ADMIN だけに許可する（マスター裁定「領収書を確認できるのは、管理者と、権限を委譲された副管理者のみ」。`ReceiptManageAccessGuard#requireManage` → `AccessControlService#checkAdminOrHasPermissionInScope(…, "RECEIPT_MANAGE")`）。`RECEIPT_MANAGE`（表示名「領収書の管理」）は V292 でカタログへ登録し ADMIN にだけ既定付与する。権限グループの操作（作成・更新・複製・削除・割当）は CMP-261211-1354 以降、権限名を問わずスコープの ADMIN だけに許す（委譲されていない DEPUTY_ADMIN が自分でグループを作って自分へ割り当てる迂回を封じる。下記「権限グループへの適用」）。DEPUTY_ADMIN は権限グループで付与された場合だけ扱え、既存の DEPUTY_ADMIN は付与されるまで扱えない。MEMBER に `RECEIPT_MANAGE` を含む権限グループを付けても効かない。スコープの管理者でない SYSTEM_ADMIN・MEMBER（本人宛の領収書でも管理経路では不可）・SUPPORTER は 403 `COMMON_002`。詳細・PDF は入力 scope で先に判定し、権限のない者には不在 ID も実在 ID と同じ 403、権限のある者の不在・他 scope の ID は 404 `RECEIPT_002`。他テナントの ADMIN が被害側 scopeId を指定した場合は 403 のまま（404 化は CMP-261211-0016）。本人の領収書は `/api/v1/my/receipts`（受取人 userId で束縛）で取得する。無効化・一括無効化、発行者設定・ロゴ・プリセット、運営の `PlatformReceiptService` は本適用の対象外。FE の出し分けは `resolveReceiptManage`（`utils/receiptAccess.ts`）で、サイドバーは委譲なし DEPUTY_ADMIN に「領収書」を出さず、`/admin/receipts` は権限がなければ一覧 API を呼ばず「権限がありません」だけを出す（権限の確認自体が失敗したときは読み込みエラーとして区別する）。仕様: `docs/features/F08.4_receipt.md` §2。

**権限グループへの適用（CMP-261211-1354・2026-12-12 マスター裁定）**: 権限グループの作成・更新（権限の追加・剥奪・targetRole 変更・名前だけの変更を含む）・複製・削除・割当（割当の追加・外し・差し替え）は、TEAM・ORGANIZATION とも当該スコープの ADMIN だけに許す。DEPUTY_ADMIN は委譲の有無を問わず 403 `COMMON_002`（委譲された DEPUTY_ADMIN による再委譲も不可）。権限名による二分（ADMIN 専用権限なら ADMIN、それ以外は DEPUTY_ADMIN も可）は採らない（MANAGE_SHIFTS・MANAGE_CHARTS 等が一覧に無く、DEPUTY_ADMIN がそれらを含むグループを作って自分へ割り当てられた穴の根治。新しい権限を足しても漏れない）。判定は `PermissionGroupService#requireMutationAuthority` → `AccessControlService#checkScopeAdminOnly`（スコープ ADMIN 本人で、かつ SYSTEM_ADMIN でない）で、管理画面 API（`/api/v1/admin/permission-groups`）の入口も同じ判定にした。スコープの ADMIN でない SYSTEM_ADMIN は部外者と同じ応答（作成・割当は 403、他テナントの実在 ID の更新・複製・削除は不在と同一の 404 `ROLE_006`）。SYSTEM_ADMIN とスコープ ADMIN の兼任者も拒否する（運営アカウントはテナントに所属しない。2026-11-26 決定）。一覧の閲覧は従来どおり ADMIN・DEPUTY_ADMIN。**割当を持つメンバーの降格・昇格・除名・ブロックも ADMIN だけ（2026-12-15 マスター裁定）**: 対象メンバーが当該スコープの権限グループの割当を 1 件でも持つなら、ロール変更（降格・昇格。上書き付与を含む。対象が `user_roles` 行を持たず在籍（memberships）だけのメンバーでも同じ）・除名・ブロックは ADMIN 本人（SYSTEM_ADMIN 不可）だけに許し、DEPUTY_ADMIN は 403 `COMMON_002`（状態は変えない）。判定は割当の有無だけで、グループの権限の中身（権限名）は見ない（`RolePermissionCleanupService#hasAssignmentsInScope` → `RoleService` 内の ADMIN 判定／`BlockService` は `checkScopeAdminOnly`）。割当は ADMIN だけが付けられるので、DEPUTY_ADMIN がロール操作で ADMIN の委譲を剥がせないようにするため。DEPUTY_ADMIN による MEMBER→DEPUTY_ADMIN の昇格も、対象が割当を持てば（昇格で割当が外れるため）ADMIN 専用になる（マスター了承済み）。割当を持たないメンバーの降格・昇格・除名・ブロックは従来どおり DEPUTY_ADMIN も可。ブロックは当該スコープの割当も削除する（F01.2 04_security_operations.md 2026-03-10 精査②。ブロック解除→再加入で古い割当が復活しない）。旧案の「委譲権限（DEPUTY_ADMIN の既定付与に無い権限）を含むグループを持つ場合だけ」という判定（`DelegatedPermissionPolicy`）は撤去し、権限カタログの `adminOnlyGrantable`・権限グループ一覧の `containsAdminOnlyPermission` も API から削除した。既存データは Flyway V309（`V309.20261223035435__delete_non_admin_permission_groups.sql`）で、作成者がスコープの ADMIN でないグループ（論理削除済みを含む）とその権限・割当、割当者がスコープの ADMIN でない割当、それらのアーカイブ退避（`archived_membership_grants` の PERMISSION_GROUP）を削除し、実効権限が変わりうるスコープの認可キャッシュ世代（`role_permission_cache_generations`）を進めた（開発用 DB のみ。作成者 NULL のグループは残し、割当者 NULL の割当は消す。migration の「スコープの ADMIN」は実行時点で `user_roles` に ADMIN 行があるかだけで判定し、アプリの `checkScopeAdminOnly` が加える「有効な利用者」「SYSTEM_ADMIN を兼任しない」は見ない（アプリより緩い。2026-12-15 マスター裁定で実行時点の ADMIN で可とされた））。FE はチームの権限グループ画面を ADMIN・DEPUTY_ADMIN に出し、操作（作成・編集・割当）は ADMIN 本人だけに出して、それ以外には読み取り専用の注記を出す。組織の権限グループ画面もチーム画面と同じ基準で、タブと画面は組織の ADMIN・DEPUTY_ADMIN（管理レンズ ON）に出し、SYSTEM_ADMIN 単独（組織の ADMIN 割当なし）には出さない（URL 直打ちでは本文に「見つかりません」を表示する）。直リンク防御のミドルウェア `org-role-guard` は既定（対象組織の ADMIN だけ通す。`roleName` は SYSTEM_ADMIN を返さないので SYSTEM_ADMIN 単独は通らない）を変えず、このページだけ meta `orgRoleGuardAllowsScopeDeputy` で「組織の ADMIN・DEPUTY_ADMIN 割当（BE の `scopeAdminOrDeputy`）」を閲覧基準に宣言する（MEMBER・SYSTEM_ADMIN 単独・部外者は「見つかりません」）。操作は `canGrantAdminOnlyPermissions`（ADMIN 本人）で出し分ける。管理画面（`/admin/permission-groups`）も同じく出し分ける。割当を持つメンバーの除名・ロール変更・ブロックを ADMIN 以外が試みたときの 403 は、他の権限不足（`COMMON_002`）と区別できるよう `ROLE_021` を返す（運営アカウントは所属できないので、所属の無い SYSTEM_ADMIN は手前の `checkAdminOrAbove` で部外者と同じ `COMMON_002` になる。ブロック（`BlockService`）は SYSTEM_ADMIN を見分ける分岐を置かず `ROLE_021` に一本化した（SYSTEM_ADMIN 短絡の直書きを増やさない）。ロール変更・除名（`RoleService#requireActorScopeAdminOnly`）は拒否型の凍結テストが兼任時の `COMMON_002` を固定しているため現状維持）。メンバー表は、割当を持つメンバーの行の除名・ロール変更を ADMIN 本人以外に出さず理由を出し、403 が `ROLE_021` のときだけ理由を、それ以外の 403 は汎用の失敗文言を出す。通報管理画面のブロックも `ROLE_021` のときだけ理由を出す。

**お知らせへの適用（CMP-261224-0723・2026-12-24 実装）**: お知らせウィジェット（F02.6）の他人の投稿のお知らせ化・他人が登録したお知らせの解除・ピン留めは、チーム・組織の ADMIN と `MANAGE_CONTENT` を権限グループで付与された DEPUTY_ADMIN だけに許可する（`AnnouncementManageAuthority#canManage` → `ScopeContentAccessGate#isScopeAdminOrAbove` かつ `#hasScopeAdminOrEffectivePermission(…, "MANAGE_CONTENT")`）。所属の無い SYSTEM_ADMIN は部外者と同一の応答。元コンテンツの著者のお知らせ化と、登録者本人の解除は従来どおり。委員会スコープは委員会メンバーの判定のまま。仕様: `docs/features/F02.6_announcement_widget.md` §2。

**インシデントへの適用（CMP-261225-1240・2026-12-25 実装）**: インシデント（F07.6）の閲覧から SYSTEM_ADMIN の素通しを撤去した。所属しない SYSTEM_ADMIN は、TEAM・ORGANIZATION とも部外者と同一の応答になる。
- 詳細（`GET /api/v1/incidents/{id}`）・コメント（`GET /api/v1/incidents/{id}/comments`）は、不在 ID と同一の 404 `INCIDENT_002`。一覧（`GET /api/v1/incidents`）・カテゴリ一覧（`GET /api/v1/incidents/categories`）・保守予定一覧（`GET /api/v1/maintenance-schedules`）は 403 `COMMON_002`。
- 判定は `IncidentAccessGuard`・`IncidentCategoryService#listCategories`（`ScopeContentAccessGate#canAccessScopeContentWithoutExemption`）と `MaintenanceScheduleService#listSchedules`（`checkAdminOrAbove` → `#isBeyondTeamContentCap`）。非公開チームの親チーム上限（F00 §20）も SYSTEM_ADMIN を免除しない（在籍を失って ADMIN ロールだけ残った者の保守予定一覧、SUPPORTER 在籍の者のカテゴリ一覧も 403）。
- 変更系（報告・更新・状態変更・割当・削除、カテゴリと保守予定の作成・更新・削除、手動トリガー）には、もともと素通しは無い（共通の門の免除は書き込みの要求では効かない）。部外者と同じ拒否になることをテストで固定した。
- スコープの割当を実際に持つ者は、SYSTEM_ADMIN かどうかに関係なく、その割当の権限で判定する。
- 固定するテスト: `IncidentScopeContractIT`（`SystemAdminIsOutsider`）・`IncidentAccessGuardTest`。番人 `SysAdminBypassGuardTest` の基準線から 3 行を削った。

**チャットへの適用（CMP-261227-2127）**: チャット（F04.2）の閲覧・存在秘匿の経路から SYSTEM_ADMIN の素通しを撤去した。チャンネルにもスコープにも属さない SYSTEM_ADMIN は、DM・非公開／公開チャンネル・イベントチャットの詳細・本文・検索・スレッド・投稿・自己参加・メンバー追加／除外／ロール変更で、部外者と同一の応答になる（`ChatChannelAccessGuard`・`EventScopeAccessGuard#isEventScopeMember`。非公開チームの親チーム上限も SYSTEM_ADMIN を免除しない）。固定するテストは `ChatExistenceConcealmentContractIT`。**許可型の 3 つも撤去済み（CMP-261229-2358）**: モデレーション削除（`canModerateMessages`）・チャンネル管理（`requireChannelAdminAccess`。更新・削除・アーカイブ・グループ変換）・問い合わせ設定（`requireInquiryChannelAdmin`）は SYSTEM_ADMIN かどうかを見ない。所属の無い SYSTEM_ADMIN は部外者と同一の 404（`CHAT_001` / `CHAT_002`）で、拒否は書き込み tx より前なので DB・通知・監査ログは動かない。運営がチャットの投稿を消す専用の経路は設けていない。番人 SysAdminBypassGuardTest の基準線からチャットの 3 行を外した。

**メール送信キューへの適用（CMP-261230-1648）**: SYSTEM_ADMIN のメール送信キュー（F09.18）は、本文（再設定用 URL・確認コード等の秘密を含み得る）と宛先の全体を見せない。詳細 API が返すのは本文の保持状態とマスク済み宛先だけで、本文の復号は送信ワーカーに限る。運営が本人の許可なしに秘密を読み、アカウントを乗っ取れる経路を作らないためである。

**CMP-260930-0233 への適用**: 駐車場情報もこの方針に従い、SYSTEM_ADMIN 単独で全組織を閲覧する経路は認めない。この仕様判断は決着したが、実装・検証・戦役完了を意味しない。

**運営アカウントは専用、テナントに所属しない（2026-11-26 マスター決定・所属禁止を実装）**: 運営（SYSTEM_ADMIN）は運営専用アカウントを使い、個人アカウントとの併用はしない。運営アカウントはチーム・組織・委員会・村に所属せず、サポーター（フォロー）にも、タイムライン上の個人フォローにもならない。停止中・非 ACTIVE の運営アカウントも対象とする（状態を問わず SYSTEM_ADMIN ロールを持つかで判定する）。所属行を作る全経路と、運営アカウント宛ての招待・参加申請・移管申し出を作る全経路は、`PlatformAccountAffiliationPolicy`（`role.service`）を通して `MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN`（403）で拒否する。経路の網羅表は [platform_account_affiliation_inventory.md](platform_account_affiliation_inventory.md)、番人は `PlatformAccountAffiliationPolicyGuardTest`（生成シンクを持つファイルが Policy を呼ぶことを CI で固定）。**唯一の例外（公式村だけ）**: 公式村（`OFFICIAL`）に限り、運営アカウントが村の作成者として村長（HEADMAN）に所属することを許す（村作成申請の作成時の所属のみ。公式村は運営が認定・運営する村であり、運営が村長として運用する必要があるため。マスター決定 2026-11-26）。例外は作成時の作成者所属に限り、運営アカウントが他の村や他の経路（招待受諾・参加申請・承認など）で所属すること、通常村（`COMMUNITY`）を作成して村長になることは引き続き 403。Policy の `assertAffiliatableAsOfficialVillageCreator` が唯一の入口で、点検 SQL も公式村の作成者としての村長所属は 0 件判定から除く。除外（運営によるプロビジョニング作成・チームの組織加盟など所属を作らない経路）は同表に理由付きで記録する。既に所属行を持つ運営アカウントの点検は同表「点検 SQL」を参照。

**SYSTEM_ADMIN は運用管理専用（2026-12-11 マスター決定）**: SYSTEM_ADMIN はプラットフォームの運用管理（`/system-admin` 系の運営機能）に限る。チーム・組織の中（コンテンツ・メンバー・設定・業務情報の閲覧と操作）には入れない。所属を持たない SYSTEM_ADMIN は、チーム・組織のスコープでは部外者と同一の応答（存在を隠す箇所は不存在と同一の 404・同一エラーコード・同一本文）とする。SYSTEM_ADMIN であることを理由に門を素通しさせる分岐（`isSystemAdmin` 短絡・`*OrSystemAdmin`・`exemptsSystemAdmin` 等）を新たに足してはならない。既存の短絡は戦役 Z（Z-A/Z-C）で順次撤去し、番人 `SysAdminBypassGuardTest` の基準線で増加を禁止している。サポート対応で中を見る必要がある場合は、本人の同意を得るサポート用アクセス（F10.9）を使う。

**SYSTEM_ADMIN は運営専用で、通常のチーム・組織に所属しない（2026-12-16 マスター裁可・上の 2026-11-26 / 2026-12-11 決定の再確認と帰結の明文化）**: SYSTEM_ADMIN（シスアド）は運営専用のアカウントであり、通常のチーム・組織には所属しない（メンバー・ADMIN・DEPUTY_ADMIN 等のスコープロールを持たない）。この規約の正本は本項（§3.6）とし、他の文書は本項へリンクする。
- 帰結: 「SYSTEM_ADMIN が同時にスコープ ADMIN、または権限を委任された DEPUTY_ADMIN でもある」組み合わせは運用上発生しない前提で設計してよい。そのような組み合わせ向けの FE/BE の分岐・テストを新設しない（既存の §3.5 の `roleName` 解決や兼任者の記述は経緯としての記録であり、新設の根拠にしない）。
- 運営者がテナントの管理操作を要する場合は、SYSTEM_ADMIN をテナントへ所属させるのではなく、専用の運用権限（サポート用アクセス F10.9 など）を別途設計する。
- 実機 E2E・アリシゼーションでテナント内 ADMIN 視点が要るときは SYSTEM_ADMIN アカウントを使わず、通常アカウントで作った組織・チームの作成者を使う（SYSTEM_ADMIN でテナント内 ADMIN 専用 API が 403 になるのは仕様どおり）。

**記録時点の状態と範囲**: 2026-11-15 時点は方針の記録のみだった（2026-12-11 の運用管理専用の決定も main では方針の記録のみ）。2026-11-27 の戦役 Z-A PR3 で共通の素通し点 1〜3（`ScopeConcealingAccessGate`・`AccessGuard`・`DefaultAccessControlService.resolveEffectiveRole`）の SYSTEM_ADMIN 短絡を撤去した（PLATFORM は誰にとっても無権限。運営権限はロール階層に載せず `checkSystemAdmin` で判定する）。あわせて、運営（SYSTEM_ADMIN）によるテナントの FAQ 設定・公開設定・サポーター名の開示設定（`/api/v1/admin/{teams,organizations}/{id}/faqs`・`public-settings`・`supporter-name-disclosure`）は近道撤去により 403 となり、運営画面からの導線を廃止した（マスター決定。サポーターの名前開示も運営からは触れない）。2026-11-27 の戦役 Z-A PR4 で共通点 4〜7（`UserScopeRoleSnapshot` の6判定・可視性 Resolver・publicview の閲覧者判定と有料記事ゲート・dashboard `RoleResolver`）の短絡と、Repository への isSystemAdmin 引数（活動記録・求人・大会の一覧）を撤去した。運営アカウントは、テナントの DRAFT・ARCHIVED・CANCELLED・メンバー限定の内容を見られず、有料記事も課金結果に従う（本文の確認は Z-B の代理閲覧で行う）。**ARCHIVED の閲覧者はマスター決定（2026-11-27）どおり、著者本人（PERSONAL か、そのスコープに今も所属）またはスコープの DEPUTY_ADMIN 以上だけ**で、スコープを抜けた著者は自分の記事も見られない（拒否は不在と同じ応答）。一覧の SQL（大会・求人の CANCELLED/ARCHIVED）も同じ規則に揃えた。2026-11-27 の戦役 Z-A PR5 で**ロール表示は実ロールのみ**にした（`MeController` の `/me/teams`・`/me/organizations` は `SYSTEM_ADMIN` を返さない。組織一覧（`/me/organizations`）では停止中の利用者は MEMBER に落ちる。`/me/teams` の snapshot は利用者の状態を見ないので、停止中でも実ロールのまま＝従来どおり。FE は `RoleName` 型・`useRoleAccess`・ストアの管理者判定・`BaseSidebar`・`AdminSettingsHub` などから SYSTEM_ADMIN 前提を削除し、サイドバーのメンバー判定は実ロールの列挙で行う＝未知の値はメンバー扱いにしない）。運営コンソール（`/system-admin`）の導線・`useAuthStore`・`useAppNavGroups` の拒否型は残す。2026-12-01 の戦役 Z-C 第1陣（CMP-261127-1709）で、**データに届く個別サービスの直書き素通し**を除去した（ファイル共有のダウンロード禁止・最低可視ロール、組織の紹介ページ・メンバーのサブタブ公開設定、大会連絡スペース（投稿・公開設定・一覧）、予定（作成・編集・削除・出欠の管理と閲覧）、シフト自動割当の run、物件工事パッケージの可視性・金額・編集可否、募集の存在の開示（下書き・書込・テンプレート）、到達しない `ViewerRole.SYSTEM_ADMIN`・`ViewerStatus.SYSTEM_ADMIN` の列挙値、ブログ編集画面の管理者レビューパネル）。運営アカウントは所属が無いので、これらは部外者と同じ応答（不在 404、または各ドメインの既存の拒否）になる。運営によるテナントの公開設定の書換は廃止した（チーム・組織の管理者が行う）。番人 SysAdminBypassGuardTest・G2 の基準線はその分だけ引き下げた。**維持したもの**: `TeamController.restoreTeam` の `checkSystemAdmin`（削除済みチームの復元は運営業務）。CMP-260902-0059 の「復元後の孤児の予定」は、マスター決定により**チームの管理者が掃除する**。運営が既存の予定 API で掃除する経路は近道の除去で止まった。残る直書きの除去（データに届かない参照・拒否型の整理・公開コメントの運営削除など）は Z-C の後続の陣と Z-A PR6 で扱う。

**本人の承認がある場合に限る例外（代理閲覧・F10.9 / 2026-11-26 マスター決定）**: 上記「新たな例外機能・バイパスを追加しない」の例外として、**代理される本人の承認がある場合に限り**、運営専用アカウントが本人の視点でその画面を**閲覧のみ**できる。これは SYSTEM_ADMIN の権限で業務情報へ入る経路ではなく、本人が自分の意思で一時的に画面を見せる仕組みである。

- 運営は運営専用アカウントを使う（チーム・組織等に所属しない。個人アカウントとの併用は禁止）。所属している運営アカウントは依頼も開始もできない（`SUPPORT_ACCESS_010`）。
- 運営は依頼時に理由（10〜1000字）を入力する。依頼は本人へ通知され、72時間で失効する。依頼理由は本人にプレーンテキストで表示する。
- 本人の許可は**再認証（パスワードまたはパスキー）が必須**で、メールのワンクリックでは許可できない。許可の有効期限は許可から**24時間で固定**（延長不可）。本人はいつでも取り消せる。未成年・後見下の利用者は、本人と保護者の**両方の承認**で初めて有効になる。
- 代理中は**閲覧のみ**（書換・投稿・削除・送信は不可）。ダウンロード（署名 URL）・CSV/PDF 等の書き出し、認証系・決済系、承認依頼・許可の操作（自己許可の抜け道）、運営 API は代理中に使えない。権限は本人のロールだけで、運営者の SYSTEM_ADMIN 権限は引き継がない。
- 閲覧の開始・終了・各リクエストは記録され、本人も設定画面で閲覧できる（保存1年。依頼・許可は3年）。遷移はすべて監査ログに残る（actor=運営者）。
- 旧「管理者変身」（承認なし・書換可・権限を引き継ぐ）は本機能に置き換えて廃止した。詳細は [F10.9 サポート閲覧](../features/F10.9_support_access.md)。
- 番人 `SysAdminBypassGuardTest` の扱い（2026-12-15 マスター承認）: 本機能の入口確認・拒否型の SYSTEM_ADMIN 判定を持つ 4 クラス（`SupportAccessFilter`・`SupportAccessGrantService`・`SupportAccessGrantValidator`・`SupportAccessUserDirectoryAdapter`）は、基準線ではなく **allowlist（`backend/src/test/resources/sysadmin_bypass/allowlist.txt`）に理由付きで載せた恒久例外**とする。いずれも「運営者が SYSTEM_ADMIN であること（入口確認）」「対象者・保護者が運営アカウントでないこと（拒否型）」の判定とその材料の取得だけで、本人の明示許可（取り消し可・監査記録あり）なしにチーム・組織のデータへ入る分岐ではない。旧 `AdminImpersonationFilter` の基準線行は、同クラスの廃止に伴い削除した（縮小のみ）。

### 3.6.1 除名・降格・ブロックの可否（規則 B。CMP-261225-1332・2026-12-25 マスター裁定）

副管理者（DEPUTY_ADMIN）は、管理者（ADMIN）と、自分以外の副管理者を、**除名も降格もできない**。チーム・組織とも同じで、判定は `RoleService#requireActorMayRevokePrivilegedTarget` の 1 か所（除名 `removeMember`・ロール変更 `changeRole`・既存ロールの上書き付与 `assignRole` の 3 経路。チーム・組織の PATCH／DELETE と旧管理画面の `PATCH /api/v1/admin/dashboard/users/{userId}/role` はすべてここを通る）。拒否は 403 `ROLE_022`（「管理者・副管理者の除名・降格は、管理者だけが行えます」）。副管理者はメンバー一覧で対象とそのロールを見られるので、存在を隠す 404 にはしない。是正前は除名が対象のロールを見ておらず、ADMIN が 2 人いると副管理者がもう 1 人の ADMIN を除名でき（204）、1 人のときは 409 `ROLE_004` で止まって ADMIN の人数が漏れていた。

| 操作者 ＼ 対象 | ADMIN（別人） | DEPUTY_ADMIN（別人） | 一般（MEMBER・GUEST・SUPPORTER） | 自分自身 |
|---|---|---|---|---|
| ADMIN | 除名: 可（最後の管理者は 409 `ROLE_004`）／降格: 可（同）／ブロック: 不可（403 `ROLE_005`。今回は変えない） | 除名・降格・ブロック: 可 | 除名・降格・ブロック: 可 | 降格・除名: 可（最後の管理者は 409 `ROLE_004`）／自主退会: 可（同） |
| DEPUTY_ADMIN | 除名・降格: 不可（403 `ROLE_022`）／ブロック: 不可（403 `ROLE_005`） | 除名・降格: 不可（403 `ROLE_022`）／ブロック: 不可（403 `ROLE_005`） | 除名・降格・ブロック: 可（MEMBER→DEPUTY_ADMIN の昇格も可。別の戦役 CMP-261212-1112 で扱う） | 降格・除名・自主退会: 可（退会と同じ扱い） |
| MEMBER・部外者・他テナントの ADMIN・所属の無い SYSTEM_ADMIN | 403 `COMMON_002` | 403 `COMMON_002` | 403 `COMMON_002` | 自主退会だけ可 |

- **判定の順**（除名・ロール変更）: 操作者の認可（部外者・他テナントは 403 `COMMON_002`）→ 変更先のロールの存在（404 `ROLE_001`）→ ADMIN への昇格の拒否（403 `COMMON_002`。対象を守る判定とは別の責務で、規則 B より先）→ 対象の在籍（除名は user_roles 行が無ければ 404 `ROLE_001`）→ **割当を持つ対象は 403 `ROLE_021` を優先**（CMP-261211-1354。ADMIN の対象でも同じ）→ **規則 B（403 `ROLE_022`）** → 公開範囲の関所（TEAM の GUEST・SUPPORTER への変更は 403 `TEAM_073`）・閉鎖（403 `FEATURE_GATE_001`）→ 最後の管理者（409 `ROLE_004`）。規則 B は最後の管理者の判定より前に置き、副管理者に ADMIN の人数を漏らさない。
- **自分自身**: 自分の降格・管理操作による自分の除名・自主退会（`DELETE /{teams|organizations}/{slug}/me`）は規則 B の対象外（退会と同じ扱い）。自分の ADMIN への昇格は従来どおり 403 `COMMON_002`。割当を持つ副管理者の自分の降格は従来どおり 403 `ROLE_021`（割当は ADMIN だけが外せる）。
- **assignRole**: 既存のロール行が ADMIN・別の DEPUTY_ADMIN なら上書きは 403 `ROLE_022`。新しく付ける場合・在籍だけ（user_roles 行なし）の場合は対象外。
- **SYSTEM_ADMIN**: 見分ける分岐を新しく足さない（`sysadmin_bypass/baseline.txt` は増やさない）。兼任は §3.6 のとおり運用上発生しない前提で（所属は全経路で禁止）、兼任向けの分岐を新設しない。仮に user_roles にスコープのロールが残っていても、そのスコープのロールで判定する（兼任の ADMIN は ADMIN として、兼任の DEPUTY_ADMIN は DEPUTY_ADMIN として。SYSTEM_ADMIN であることは判定に使わない）。割当を持つ対象への操作が兼任時に `COMMON_002` になる既存の契約は変えない。サポート用アクセス（F10.9）の代理中も本人のロールで判定し、代理中は閲覧のみなので除名・降格・ブロックはできない。
- **変えないこと**: ADMIN 同士の扱い（除名はできるがブロックはできない）、DEPUTY_ADMIN による MEMBER→DEPUTY_ADMIN の昇格（CMP-261212-1112）、管理者の移管（打診・承諾・退会時の強制委譲）。
- **画面**（`MemberTable.vue`。チーム・組織のメンバー一覧）: 副管理者の画面（呼び出し元が渡す `canManageAssignedMembers`＝`canGrantAdminOnlyPermissions` が false）では、管理者の行と自分以外の副管理者の行に除名（ごみ箱）とロールの選択を出さず、一覧の上に「管理者・副管理者の除名・ロール変更は、管理者だけができます」と注記する（割当の注記 `assigned_admin_only` と同じ形で並べる）。自分の行は今のまま出す（自分かどうかは認証ストアの利用者 ID で見る。行ごとの API は呼ばない）。管理者の画面は変えない。拒否の理由は `ROLE_021`・`ROLE_022`・`ROLE_004`（409）・`ROLE_005` を文で出し、一覧を取り直す。通報の管理（`PersonReportAdmin.vue`）のブロックも `ROLE_005` の理由を出して確認ダイアログを閉じる。固定するテスト: `MemberTable.peerAdminOnly.spec.ts`・`PersonReportAdmin.spec.ts`。
- 固定するテスト: `DeputyCannotRemovePeersContractIT`（チーム・組織 × 管理者 1 人／2 人 × 除名・降格・上書き・旧管理画面・公開範囲・自分自身・兼任）・`PermissionGroupAdminOnlyMutationContractIT`・`RoleAdminGrantAuthzContractIT`・`RoleServiceTest`。

### 3.7 テナント管理画面 4 系統（フィードバック・ダッシュボード・権限グループ・MEMBER 既定権限）の最低ロール（CMP-261121-2126）

`/api/v1/admin/**` のうちテナント（チーム・組織）単位で動く 4 系統の最低ロールを次のとおり定める。強制は Controller／Service 内の `AccessControlService`（`checkAdminOrAbove`・`checkScopeAdminOnly`）と、フィードバックでは `ScopeContentAccessGate` で行う（`@PreAuthorize` ではなく明示呼出。認可番人 `AuthzControllerGuardArchTest` の白名簿・`@AuthorizedInService` の対象）。

| 系統 | エンドポイント | 最低ロール | 権限なし・越境時の応答 |
|---|---|---|---|
| フィードバック | `GET /admin/feedbacks`（scopeType・scopeId 指定） | 対象スコープの ADMIN または DEPUTY_ADMIN。非公開チームでは在籍も要る（下記「フィードバックと元管理者」） | 403 |
| フィードバック | `PATCH /admin/feedbacks/{id}/respond`・`/status`（ID のみ） | 同上（フィードバックの所属スコープで判定） | 404 `ADMIN_FB_003`（不在と同一の本文） |
| フィードバック（投票） | `POST /feedbacks/{id}/votes`（ID のみ） | その意見を見られる人。TEAM / ORGANIZATION 宛ては投稿者本人・対象スコープの ADMIN / DEPUTY_ADMIN（非公開チームでは在籍も要る）・公開回答付きなら在籍メンバー（SUPPORTER を含む。`memberships` 判定）。GENERAL 宛ては投稿者本人・SYSTEM_ADMIN・公開回答付きなら認証済みの全員。SYSTEM_ADMIN は TEAM / ORGANIZATION 宛てでは部外者と同じ（§3.6） | 404 `ADMIN_FB_003`（不在と同一の本文。重複投票の 409 より先に判定する） |
| フィードバック（投票の取消） | `DELETE /feedbacks/{id}/votes`（ID のみ） | 自分の票を持つ本人（脱退後・見られなくなった後も可） | 404 `ADMIN_FB_006`（票が無ければ意見の有無によらず同一） |
| フィードバック（運営宛て） | `PATCH /system-admin/feedbacks/{id}/respond`・`/status`（ID のみ） | SYSTEM_ADMIN。対象は GENERAL（`scope_id` が NULL）宛てだけ | SYSTEM_ADMIN 以外は 403。TEAM / ORGANIZATION 宛ての ID は 404 `ADMIN_FB_003`（不在と同一の本文） |
| フィードバック（自分の投稿） | `GET /feedbacks/me` | 認証済みの本人 | サポート閲覧（F10.9）中は匿名・記名を問わず 403 `SUPPORT_ACCESS_004` |
| ダッシュボード | `GET /admin/dashboard`・`/users`、`PATCH /admin/dashboard/users/{userId}/role` | 対象スコープの ADMIN または DEPUTY_ADMIN | 403 |
| 権限グループ | `GET /admin/permission-groups` | 対象スコープの ADMIN または DEPUTY_ADMIN | 403 |
| 権限グループ | `POST /admin/permission-groups`、`assign`・`unassign` | 対象スコープの ADMIN のみ（DEPUTY_ADMIN は不可。SYSTEM_ADMIN 兼任者も不可。CMP-261211-1354） | 403（`assign`・`unassign` で別スコープの権限グループ ID を指す場合は不在と同一の 404 `ROLE_006`。陣 A4-7 T3a で `unassign` も ID を検証し、指定したグループだけを外す差分操作にした） |
| 権限グループ | `PUT`・`DELETE /{id}`、`POST /{id}/duplicate` | グループの所属スコープの ADMIN のみ（CMP-261211-1354。権限名を問わない） | ADMIN/DEPUTY_ADMIN でない者（他テナント・一般メンバー）の実在 ID は不在 ID と同一の 404 `ROLE_006`（status・error.code・message が一致）。同スコープの DEPUTY_ADMIN は 403 |
| MEMBER 既定権限 | `GET`・`PUT /admin/member-permissions` | 対象スコープの ADMIN のみ（DEPUTY_ADMIN は不可。SYSTEM_ADMIN を併有するチーム ADMIN も不可。下記「MEMBER 既定権限の SYSTEM_ADMIN 併有」参照）（仕様確定） | 403 |

- フィードバックと元管理者（CMP-261228-0549・2026-12-29 マスター承認）: 非公開チームで在籍（`memberships`）を失い `user_roles` の ADMIN / DEPUTY_ADMIN だけが残った元管理者は、一覧・回答・状態変更・投票とも部外者と同じ応答にする（`ScopeContentAccessGate#checkScopeAdminOrAboveContentAccess`・`#isScopeAdminOrAboveWithoutExemption`。F00 §20.2 規則 9）。公開チーム・組織は従来どおり。例外として、非公開チームの ADMIN / DEPUTY_ADMIN ロールが残る SYSTEM_ADMIN は、読み取りの一覧だけ従来どおり通る（F00 §20.2 規則 6。回答・状態変更・投票には免除が無い。§3.6 のとおり、この兼任は運用上発生しない前提）。固定: `FeedbackVisibilityContractIT`。
- 判断の根拠: 権限グループ・MEMBER 既定権限は「誰が何をできるか」の設計そのもので、昇格の足場になるため、閲覧は ADMIN・DEPUTY_ADMIN、変更（作成・更新・複製・削除・割当）は ADMIN のみとした（CMP-261211-1354。DEPUTY_ADMIN が自分へ権限を付与できた穴の根治。§3.6「権限グループへの適用」）。MEMBER 既定権限は天井の範囲内で全メンバーの権限を変えるため ADMIN 限定（`checkScopeAdminOnly`、既存実装を維持）。
- 権限グループの `PUT`・`DELETE`・`duplicate` は、グループが他テナントのものか不在かを応答から区別させない（§3.3.2 の存在秘匿。`PermissionGroupService#concealUnlessScopeAdmin` が不在時と同じ `ROLE_006` を返す。`ScopeConcealingAccessGate` は、SYSTEM_ADMIN 素通しが §3.6 に反し、在籍判定が `@Transactional` 層から membership ドメインへ届いて D-3T 番人に違反するため使わない。チームロールの無い SYSTEM_ADMIN も他の部外者と同じ 404 になる）。同スコープの一般メンバーへの応答も 404 `ROLE_006` とし、これをマスター裁可（2026-12-02）による確定仕様とする（Gate のような在籍者 403 の作り分けはしない）。他テナントの実在 ID に 403 を返すと、ID の総当たりで他テナントのグループの実在が割れるため（マスター裁可 2026-12-02）。
- MEMBER 既定権限の SYSTEM_ADMIN 併有: `checkScopeAdminOnly` は SYSTEM_ADMIN を監査 read-only として扱い、チーム ADMIN でも SYSTEM_ADMIN を併有する操作者を拒否する（`DefaultAccessControlService#canActAsScopeAdminOnly`）。SYSTEM_ADMIN はシステム管理専用アカウントで通常作業をしないため、併有者の拒否を仕様として確定する（マスター裁可 2026-12-02）。
- 併有拒否の適用範囲: MEMBER 既定権限（`/admin/member-permissions`、`checkScopeAdminOnly`）と、権限グループの変更（作成・更新・複製・削除・割当。CMP-261211-1354 以降は権限名を問わず `checkScopeAdminOnly`）に適用する。権限グループの閲覧・ダッシュボード等の `isAdminOrAbove`／`checkAdminOrAbove` 系の判定は、CMP-260920-1043 による現行判定のままとし、本項で変えない。
- 認可はリクエスト検証より前に効かせる。ただし scopeType が不正値・必須パラメータ欠落・`@Valid` 違反は認可対象を決められないため 400 のまま（権限の有無とは無関係な入力不備）。
- 権限なしで 400 に見える既知の原因: 管理画面の FE が scopeType・scopeId を付けずに `/admin/permission-groups` 等を呼ぶと、BE の必須パラメータ欠落で 400 になる（認可の欠落ではない）。FE 側の修正課題。
- 試験: `AdminScopeControllersAuthzContractIT`（権限あり・権限なし・他テナント・未認証を実フィルタで網羅）。SYSTEM_ADMIN の素通しは本項で追加しない（§3.6）。

---

## 4. 多層防御の全体像

| 層 | 強制対象 | 実装 | 本根治での扱い |
|---|---|---|---|
| **L1 フィルタ層**（粗い境界） | パス単位の公開/認証必須/SYSTEM_ADMIN | `SecurityConfig` `authorizeHttpRequests` | SYSTEM_ADMIN を JWT に載せることで `hasRole('SYSTEM_ADMIN')` 4 系統が機能回復 |
| **L2 メソッド層**（宣言＝強制） | EP 単位の SYSTEM_ADMIN / per-scope ADMIN / 所有者 | `@EnableMethodSecurity` ＋ `@PreAuthorize`（hasRole / SpEL ガード） | `@EnableMethodSecurity` 有効化で 97 個の宣言が実効化。per-scope は SpEL ガードへ移行 |
| **L3 Service 層**（最後の砦） | per-scope 認可・メンバーシップ・所有権 | `AccessControlService` 明示呼出・所有者スコープクエリ | 既存呼出は残置（多重防御）。新規 EP も二重化を標準とする |

**原則: L1〜L3 のどれか単独に依存しない。** 特に L2 は「宣言＝強制」を単一真実源とするが、L3 を最後の砦として温存する。

---

## 5. `@PreAuthorize` 分類カタログ（Phase 3 点火後の状態）

> ※2026-06-02 時点の調査記録。その後 Phase 1〜3 の根治が完了（#1266）し、下記の「現状の実機挙動」列の no-op 状態は解消された。

`@EnableMethodSecurity` 未有効により実機で無効化されていた `@PreAuthorize` の全数（2026-05-29 時点 `origin/main`、メソッド/クラスレベル合算 **97 個**）を分類した。各 Phase での処置方針と現在の実装状態を記載する。

> 注: 本タスク発令時の snapshot は「78 個」であったが、その後の機能追加（navsettings #1186 等）で増加し、調査時点では 97 個であった。**個数は時点で変動する**ため、確認時は再走査（§9.1 のコマンド）で最新数を確定すること。

| 分類 | 件数 | 代表 file | 調査時（2026-05-29）の実機挙動 | 根治後の正 | 処置 Phase | 実装状態 |
|---|---|---|---|---|---|---|
| **(A) SYSTEM_ADMIN（グローバル）** | 19 | `SystemAdminNavFeaturesController`(4), `SystemAdminSecurityScanController`, `SystemAdminAdCampaignController`, `SystemAdminAdCreativeController`, `AdminActionMemoController`, `SystemAdminEmailOutboxController`, `SystemAdminSystemLogController` | no-op（method-security off）。さらに JWT に SYSTEM_ADMIN 不在で、有効化しても全員 403 | JWT 載せ後に正常動作。`hasRole('SYSTEM_ADMIN')` のまま | Phase 1（JWT）→ Phase 3（有効化） | **🟢 実装済み（Phase 1 JWT 注入 + Phase 3 点火・#1266）** |
| **(B) per-scope ADMIN** | 17 | `CirculationAdminController`(5), `CirculationRecipientController`, `ShiftScheduleController`(2), `ShiftChangeRequestController`, `ChatChannelController`, `ContentTranslationController`(2), `PdfSignatureVerifyController`, `AttendanceBatchController` | no-op | SpEL ガード `@accessGuard.isScopeAdmin(...)` へ移行（パス変数で scope 判定）。スコープがパス変数で表せない EP（`ShiftChangeRequestController` の review・`PdfSignatureVerifyController`）は Service 層明示認可を真の強制点とする | Phase 2 | **🟢 実装済み（Phase 2 SpEL 化・Phase 3 点火）** |
| **(C) per-scope ADMIN or SYSTEM_ADMIN** | 10 | `AdminFaqController`(4), `AdminSupporterNameDisclosureController`(4), `AdminPublicSettingsController`(2) | no-op | SpEL ガード（SYSTEM_ADMIN は内部で常に許可）へ統合 | Phase 2 | **🟢 実装済み（Phase 2 SpEL 化・Phase 3 点火）** |
| **(D) 幻ロール TEACHER** | 3 | `AttendanceDisclosureController`(3) | no-op（現状フリーパス）。有効化後は TEACHER/ADMIN いずれも JWT 不在で全員 403 | §7.1 決定（A-1）= 学校チームの ADMIN/DEPUTY_ADMIN ＝教員相当。`@accessGuard.isScopeAdmin(..., #teamId, 'TEAM')` へ置換＋ Service 層明示認可 | Phase 2 | **🟢 実装済み（Phase 2 SpEL 化・Phase 3 点火）** |
| **(E) 負論理 SUPPORTER** | 1 | `ShiftPdfController` | no-op。有効化後も `!hasRole('SUPPORTER')` は常に true（排除不能）。scope 検証なし | SUPPORTER 排除＋ scope 検証を SpEL ガードで正しく表現（§7.2） | Phase 2 | **🟢 実装済み（#1263・2026-06-02。注釈を `isAuthenticated()` 化＋ `ShiftPdfService` で `scheduleId → teamId` 解決のうえ `AccessControlService.isMember`/`isSupporter` 判定）** |
| **(F) SpEL 所有者ガード** | 10 | `QuickMemoController`(7), `QuickMemoAttachmentController`(3) | no-op | `@EnableMethodSecurity` 有効化でそのまま実効化（所有者ガードは設計正） | Phase 3 | **🟢 実装済み（Phase 3 点火・#1266）** |
| **(G) SpEL ロールチェッカー** | 1 | `AdminBusinessAlertController`（`@adminRoleChecker...`） | no-op | 有効化でそのまま実効化 | Phase 3 | **🟢 実装済み（Phase 3 点火・#1266）** |
| **(H) isAuthenticated()** | 36 | `*TimetableController` 群, `*ProfileMediaController` 群, `Announcement*Controller` 群, `NavSettingsController`, `ScheduleMediaController`(4), `BlogMediaController`, `MultipartUploadController`, `VillageCategoryController`, `DashboardWidgetVisibilityController`, `UserAdPreferencesController`(2) | no-op（ただし L1 `.anyRequest().authenticated()` が認証は担保） | 有効化で実効化。ただし **所有者ガードが必要な EP が紛れていないか個別精査**（§3.4） | Phase 3（有効化）＋ Phase 2（精査） | **🟢 実装済み（Phase 3 点火・#1266）** |

**合計: 19 + 17 + 10 + 3 + 1 + 10 + 1 + 36 = 97**

### 5.1 「生穴」リスト（無認可・誤認可で稼働中の EP）

method-security が無効な現状、以下は **認可が事実上ゼロ**で動いている。**Phase 2（per-scope SpEL 化＋生穴封鎖）で method-security OFF のまま明示 Service 層認可を注入して即封鎖**する（点火＝Phase 3 を待たない）。

| EP | file:line | 現状リスク | 封鎖方針 | 状態 |
|---|---|---|---|---|
| 出席開示 3 EP | `AttendanceDisclosureController.java:43,63,82` | 教員以外でも開示/非開示/履歴操作が可能（現状フリーパス。有効化すると逆に全員 403） | §7.1 決定（A-1）で `DisclosureService` に `checkAdminOrAbove(teamId, "TEAM")` を注入＋注釈 SpEL 化 | ✅ Phase 2 完了（Phase 3-a） |
| シフト PDF | `ShiftPdfController.java:39` | 任意 `scheduleId` の PDF にアクセス可（負論理＋ scope 検証なし＝ IDOR） | §7.2 の方針で scope 検証付き SpEL ガード化。Service 層でも `scheduleId` の所属チェックを追加 | ✅ 完了（#1263。`ShiftPdfService.checkMemberAndNotSupporter` で scope 検証＋SUPPORTER 排除） |
| シフト変更依頼 review | `ShiftChangeRequestController.java:82` | 誰でも任意の変更依頼を承認/却下可能 | `ShiftChangeRequestService.review` で `scheduleId → teamId` 解決し `checkAdminOrAbove`（IDOR 封鎖込み） | ✅ Phase 2 完了（Phase 3-a） |
| 公開設定 PATCH 2 EP | `AdminPublicSettingsController` | 誰でも他団体のタイムライン/イベント公開設定を変更可能 | `AdminPublicSettingsService` に `checkAdminOrAbove` 注入＋注釈 SpEL 化 | ✅ Phase 2 完了（Phase 3-a） |
| 投稿者識別モード切替・履歴 4 EP | `AdminSupporterNameDisclosureController` | 誰でも他団体の識別モード切替・履歴閲覧が可能 | `SupporterNameDisclosureService` に `checkAdminOrAbove` 注入＋注釈 SpEL 化 | ✅ Phase 2 完了（Phase 3-a） |
| PDF 署名検証 | `PdfSignatureVerifyController.java:39` | 誰でも内部署名検証 API を叩ける（スコープ不在） | スコープ不在のため SYSTEM_ADMIN 限定（`checkSystemAdmin`）で厳格化。per-scope ADMIN への緩和は要件次第で再調整 | ✅ Phase 2 完了（Phase 3-a・要再判断） |
| translation mark-stale 2 EP | `ContentTranslationController` | — | 既に Service 層 `checkAdminOrAbove` 注入済。注釈のみ SpEL 化 | ✅ Phase 2 完了（注釈是正） |
| attendance batch 2 EP | `AttendanceBatchController` | — | 既に Service 層 `checkSystemAdmin` 注入済。クラス注釈を `hasRole('SYSTEM_ADMIN')` へ是正 | ✅ Phase 2 完了（注釈是正） |

> 注: (B)(C) のうち circulation/shift/chat/faq の主要 EP は PR #1183/#1189/#1178 で Service 層認可が注入済のため、生穴は緩和されている。**Service 層注入がまだ無かった EP**（publicview 公開設定・識別モード・出席開示・shift change-request review・pdf-verify）を Phase 2（Phase 3-a 実装陣）で明示認可注入して封鎖済み。負論理 (E) のシフト PDF（`ShiftPdfController`）も #1263 で封鎖済み — **生穴リストは全件封鎖完了**。

---

## 6. 失効保証（ロール変更の反映）

ロール（特に SYSTEM_ADMIN）は JWT に焼き込まれるため、**付与・剥奪の反映タイミング**を明示する。

| 操作 | 反映経路 | 最大遅延 |
|---|---|---|
| **SYSTEM_ADMIN 剥奪（即時必要）** | ロール剥奪処理で `AuthTokenService#setUserInvalidationTimestamp(userId)` を発火 → 対象ユーザーの全既存 Access Token を `iat < user_invalidated_at` で即失効。次回リクエストは 401 → リフレッシュ → 再発行時に SYSTEM_ADMIN が外れた roles で再判定 | 即時（次リクエストで失効） |
| **SYSTEM_ADMIN 剥奪（無効化発火を忘れた場合のフェイルセーフ）** | access token 15 分寿命 → リフレッシュ時 `AuthTokenRotationService` が `isSystemAdmin` を再判定し SYSTEM_ADMIN を外す | 最大 15 分 |
| **SYSTEM_ADMIN 付与** | 次回リフレッシュ（最長 15 分）で roles に SYSTEM_ADMIN 追加。即時付与が必要なら再ログインを促す | 最大 15 分（再ログインで即時） |
| **per-scope ADMIN 変更** | JWT に載せないため **常に最新**（リクエスト毎に `user_roles` を都度参照） | 即時 |
| **per-scope 権限キャッシュ (`role-permissions`)** | スコープ単位の世代を MySQL に保持し、`v2:{scopeType}:{scopeId}:g{generation}:{userId}` をキーにする。ロール・所属・権限グループ変更と同じトランザクションで世代を進めるため、Valkey 障害中でも旧世代キーは commit 後の新しい判定から到達不能になる | 即時（TTL 待ちなし） |

**設計判断:** SYSTEM_ADMIN の剥奪は権限縮小（安全側）であり、**剥奪処理に `setUserInvalidationTimestamp` 発火を必須化**することで即時失効を保証する。これを Phase 1 のロール剥奪経路に組み込む。既存の全デバイス無効化基盤（§2.7）をそのまま流用するため新規機構は不要。

`RedisCacheManager` は transaction-aware とし、通常の `put` / `evict` / `clear` は業務トランザクションの commit 後だけ実行する。rollback 時は実行しない。commit 後の Valkey 接続・シリアライズ失敗はキャッシュ層で fail-open とし、DB が確定した後に API だけ失敗する状態を作らない。手動 `afterCommit` から削除する billing キャッシュは、二重遅延を避けるため `evictIfPresent` で即時削除する。

---

## 7. 論点と決定（2026-05-30 マスター裁可済み）

> **裁可サマリ**: 論点A=**A-1**（出席開示＝学校チームの ADMIN/DEPUTY_ADMIN 相当）／論点B=**SUPPORTER 排除方針は維持し、チーム正式メンバー限定＋scope 検証へ是正**／論点C=**MEMBER に統一**。以下、各論点の決定を確定する。

### 7.1 【論点 A・要判断】出席開示の正規認可（幻ロール TEACHER）

`AttendanceDisclosureController` の 3 EP が参照する `TEACHER` ロールは **DB に存在しない**。出席開示は「教員が生徒・保護者へ評価を開示する」ドメイン操作だが、現状のロールモデル（SYSTEM_ADMIN/ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER/GUEST）に「教員」が無い。選択肢:

| 案 | 内容 | 長所 | 短所 |
|---|---|---|---|
| **A-1. ADMIN/DEPUTY_ADMIN に寄せる** | 「学校チームの ADMIN/DEPUTY_ADMIN ＝教員相当」とみなし `@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')` に置換 | 新ロール不要・即実装可 | 「教員」と「管理者」の概念がずれる組織では過剰/過少権限になり得る |
| **A-2. permission ベースにする** | `ATTENDANCE_DISCLOSE` 等の permission を定義し `@accessGuard.hasScopePermission(..., 'ATTENDANCE_DISCLOSE')` で判定 | 細粒度・将来拡張に強い | permission シード・付与 UI の整備が必要（スコープ増） |
| **A-3. TEACHER ロールを新規シードする** | `roles` に TEACHER を追加し per-scope ロールとして付与 | ドメイン語彙と一致 | ロール体系の拡張＝広範な影響。付与フロー新設が必要 |

**✅ 決定（2026-05-30 マスター裁可）= A-1 を採用。** 出席開示の 3 EP（disclose/withhold/disclosure-history）は、`@PreAuthorize("hasRole('TEACHER') or hasRole('ADMIN')")` を **`@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')`** に置換し、「学校チーム（クラス）の ADMIN/DEPUTY_ADMIN ＝教員相当」として per-scope 認可する。新ロールは追加しない。将来「教員＝管理者ではない」運用要件（F03.13 学校ドメイン）が確定した場合に A-2（permission `ATTENDANCE_DISCLOSE`）へ発展させる余地を残す。**Phase 2（per-scope SpEL 化＋生穴封鎖）で実装済み（Phase 3-a）**: `DisclosureService` に `checkAdminOrAbove(teamId, "TEAM")`（SYSTEM_ADMIN 短絡）を注入し、3 EP の注釈を `@accessGuard.isScopeAdmin(...)` へ置換。

#### 7.1.1 学校出欠における担任判定の定義（CMP-261001-0630 第1段、2026-10-02 マスター裁可）

上記 A-1（「ADMIN/DEPUTY_ADMIN ＝教員相当」）は**出席開示**の裁可である。学校出欠（F03.13）の日次・時限出欠は、これに**名簿（`class_homerooms`）と委任（`VIEW_ATTENDANCE`）を加えた**次の定義で認可する。A-1 は撤回せず、管理者は引き続き教員相当として扱う。

| 記号 | 該当者 | 対象 |
|---|---|---|
| 閲覧 V | チームの ADMIN/DEPUTY_ADMIN、`class_homerooms` の現役の担任・副担任（チームの有効なメンバーに限る）、`VIEW_ATTENDANCE` を委任された者 | クラス全体の一覧・統計・CSV・集計・要注意者・位置一覧・保護者連絡一覧・アラート一覧 |
| 登録 R | 現役の担任・副担任、または ADMIN/DEPUTY_ADMIN（代行を含む） | 点呼・時限出欠の登録と修正、アラート解決、保護者連絡の確認と反映、生徒単位の集計再計算、場所の変更、評価の実行と解消 |

- **現役の判定**: `effective_from <= 今日(Asia/Tokyo) <= effective_until`（`effective_until` が null なら無期限）。複数行は和集合。副担任の JSON が不正なら副担任の資格だけを無効にする。
- **名簿だけでは足りない**: 担任・副担任でも、チームの有効なメンバーでなくなっていれば資格を失う（退会・停止後に名簿が残る穴の封鎖）。
- **SYSTEM_ADMIN 単独では見られない**（システム管理者は通常のテナント内アカウントではない）。組織規程の評価と解消は組織の ADMIN/DEPUTY_ADMIN のみ。
- **生徒単位の閲覧**: 本人と `user_care_links` の保護者には全クラスの分、教員には自分が V を持つクラスの分だけを返す。
- **失敗応答**: 権限がなければ 403 `COMMON_002`。`recordId` の越境は 404、`teamId` を持たない評価系 EP は 404 で秘匿する。
- **教科担当**は第1段では扱わない（P = R）。第2段（CMP-261002-0801）で教科担当マスターと代理委任を導入する。
- **実装構造**: Controller → Facade（TX なし）→ `SchoolAttendanceAccessPolicy` → `AccessControlService`。業務 Service は Policy を呼ばない（`@PreAuthorize` では表現できない名簿・日付・メンバー資格の判定を、トランザクションの外で行うため）。
- 詳細: `docs/features/F03.13_school_daily_subject_attendance.md` §5・§8.1。

### 7.2 【論点 B・要判断】シフト PDF の認可（負論理 SUPPORTER）

`ShiftPdfController` の `!hasRole('SUPPORTER')` は「SUPPORTER 以外は誰でも」という意図だが、(1) per-scope ロールを `hasRole` で表現する誤り、(2) `scheduleId` の所属スコープ検証が無い、の二重欠陥がある。方針:

- **SUPPORTER 排除を正しく表現**: `@accessGuard` に「当該スケジュールの所属チームで MEMBER 以上 **かつ** SUPPORTER でない」判定メソッドを追加するか、Service 層 `ShiftPdfService` で `scheduleId → teamId` を解決して `isSupporter` を弾く。
- **scope 検証を必須化**: PDF 取得前に `scheduleId` がリクエスタの所属チームのものか検証（IDOR 封鎖）。

**✅ 決定（2026-05-30 マスター裁可）= SUPPORTER 排除方針は維持し、正しい per-scope 表現へ是正。** `ShiftPdfController` の `!hasRole('SUPPORTER')` を撤廃し、「**当該スケジュールの所属チームの正式メンバー（MEMBER 以上）であり、かつ SUPPORTER ではない**」を満たす場合のみ PDF を取得可能にする。`ShiftPdfService` で `scheduleId → teamId` を解決し（IDOR 封鎖の scope 検証）、`@accessGuard` ないし `AccessControlService` でメンバー判定＋SUPPORTER 除外を行う。**✅ #1263（2026-06-02）で実装済み**: `ShiftPdfController` の注釈を `isAuthenticated()` 化し、`ShiftPdfService.checkMemberAndNotSupporter` が `scheduleId → teamId` を解決して `AccessControlService.isMember` ＋ `isSupporter` 排除を行う（IDOR 封鎖込み）。

### 7.3 【論点 C・確認のみ】MEMBER を全ユーザーに付与する妥当性

現状 JWT は全ユーザーに `["MEMBER"]` を付与している。本根治でも「全ユーザーの基底ロール＝ MEMBER」を踏襲する（§3.2.2）。ただし F01.1 §1269 のドキュメントは `["USER"]` 表記とゆれている。**✅ 決定（2026-05-30 マスター裁可）= `MEMBER` で統一**し、F01.1 のゆれを是正する（§8.2）。ロール名 `USER` は `roles` シードに存在しないため誤記と確定。

---

## 8. 段階計画（Phase 表）

各 Phase は **test-first（テスト先行）→ 実装 → 実機テスト** の順で進める（マスター方針）。Phase 間は依存順序があり、原則として前 Phase の実機テスト合格を確認してから次へ進む。

> **順序是正（2026-05-30）**: 当初 Phase 2＝method-security 有効化 → Phase 3＝per-scope SpEL 化 の順だったが、**Phase 3（per-scope SpEL 化＋生穴封鎖）を先、Phase 4（method-security 有効化）を後** に並べ替えた（番号もこの順に振り直し）。理由は §11 のリスク（点火の瞬間に未変換の `hasRole` が一斉 403 化する窓）を**構造的に消す**ためである。先に全 per-scope EP の注釈を `@accessGuard` の正しい SpEL へ変換し、明示 Service 層認可で生穴を塞ぎ切ってから method-security を点火すれば、点火時点では全注釈が既に正しい状態であり、一斉 403 の窓が生じない。なお per-scope の **生穴封鎖（明示 Service 層認可）は method-security OFF のままでも即効く**ため、Phase 3 を先行する利点は「点火前にセキュリティ穴が塞がる」点でも大きい。

| Phase | 名称 | 主タスク | test-first の要点 | 依存 | 実装状態 |
|---|---|---|---|---|---|
| **0** | 設計書（本 PR） | 本書新規＋ 02/F01.1 更新＋ README 参照追加＋ §2.4 嘘コメント是正をタスク化 | — | — | 🟢 完了 |
| **1** | 要石: JWT に SYSTEM_ADMIN | 発行ヘルパー集約 → 5 経路で `isSystemAdmin` ロード注入 → リフレッシュ再判定 → 剥奪経路に `setUserInvalidationTimestamp` 発火 | 「SYSTEM_ADMIN ユーザーの JWT に SYSTEM_ADMIN が載る / 一般ユーザーには載らない / 剥奪後リフレッシュで外れる」を先にテスト化 | 0 | 🟢 完了（#1266・2026-06-02） |
| **2** | per-scope SpEL ガード化＋生穴封鎖 | `AccessGuard` Bean 新設 → (B)(C) per-scope EP を `@accessGuard.isScopeAdmin(...)` 化 → 既存 Service 層呼出と統合（残置）→ §5.1 生穴のうち**未注入 EP を明示 Service 層認可で最優先封鎖**（method-security OFF でも即効く）→ §7.1（TEACHER＝A-1）/§7.2（ShiftPdf 負論理）の正規化も併せて実施 | 「他団体 ADMIN が別団体の管理 EP で 403」「自団体 ADMIN は 2xx」「非権限者が生穴 EP で COMMON_002」「SYSTEM_ADMIN 短絡」を先に | 1 | 🟢 完了（ShiftPdf 負論理(E) 含め #1263 で根治・2026-06-02） |
| **3** | method-security 有効化 | `@EnableMethodSecurity(prePostEnabled=true)` を `SecurityConfig` に付与 → (A)(F)(G)(H) が実効化 → `@WebMvcTest` 互換改修（method-security 有効下でのスライステスト方針）→ §2.4 の嘘コメント文言是正 | 「SYSTEM_ADMIN 系 EP が SYSTEM_ADMIN で 2xx・一般で 403」「所有者ガード EP が他人で 403」を先に | 2（全 per-scope EP の注釈が正しい SpEL に変換済みかつ SYSTEM_ADMIN が JWT に載っていること） | 🟢 完了（#1266・2026-06-02。`@EnableMethodSecurity(prePostEnabled = true)` 付与・WebMvcTest 103 件修正・統合テスト 11 件追加） |
| **4** | 幻ロール・負論理の最終確認＋残整理 | Phase 2 で正規化した出席開示（A-1）/ ShiftPdf 負論理の **method-security 有効下での実機検証** → 取りこぼし EP の点検 | 「教員相当のみ開示可」「SUPPORTER は PDF 403・他団体は IDOR 403」を method-security 有効下で再確認 | 3 | 🟢 完了（負論理(E)/出席開示(D)の根治は #1263。method-security 有効下の検証は #1266 `AuthorizationIntegrationTest` で実施） |
| **5** | 認可統合テスト＋確定 | 横断統合テスト（SYSTEM_ADMIN 通る/非権限 403/他団体 ADMIN 弾く）→ docs/security 確定（本書ステータス 🟢 へ）→ README 表更新 | 統合テストマトリクス（§10）を網羅 | 4 | 🟢 完了（11 シナリオ＝`AuthorizationIntegrationTest`・#1266。docs/security 確定・README 表更新は本 PR で実施） |
| **6** | 認可層性能最適化 | per-scope 判定結果を Valkey にキャッシュ（TTL: 60秒）。N+1 クエリを解消。大規模組織（1万人以上）での認可性能を担保 | キャッシュ HIT/MISS を判定し、MISS 時は DB 参照し一致することを確認。ロール変更後 60 秒以内にキャッシュ失効することを検証 | ⏳ Phase 5 完了後に検討 | ⏳ 未着手 |

> **点火（Phase 3）の前提**: `@EnableMethodSecurity` 有効化は **破壊的変更**である（97 個の宣言が一斉に実効化する）。点火の瞬間に system-admin 系が全員 403 化しないために Phase 1（SYSTEM_ADMIN を JWT に載せる）が完了していること、**かつ点火の瞬間に未変換の `hasRole('ADMIN')` 等が一斉 403 化しないために Phase 2（全 per-scope EP の注釈を `@accessGuard` の正しい SpEL に変換済み）であること**を必須前提とする。すなわち **Phase 3 は「全注釈が正しい状態である」前提でのみ実施してよい**。Phase 1・2 の実機テスト合格を確認するまで Phase 3 を先行してはならない（**Phase 順序の逆転を禁止**）。
>
> **🟢 2026-06-02 点火済み**: Phase 1・2 が完了した状態で Phase 3 を点火（#1266）。`@WebMvcTest` スライステスト 103 件の改修・統合テスト 11 件追加も完了済み。

---

## 9. テスト戦略

### 9.1 再走査コマンド（実装時に最新数を確定）

```
# @PreAuthorize の全数と分類
grep -rP '^\s*@PreAuthorize\(' backend/src/main/java --include=*.java | grep -c .
# 幻ロール検出（roles シードに無いロール名の参照）
grep -rn "hasRole('TEACHER')\|hasRole('USER')" backend/src/main/java --include=*.java
# 負論理検出
grep -rn "!hasRole" backend/src/main/java --include=*.java
# @EnableMethodSecurity の付与確認（Phase 3 後に 1 件になること）
grep -rn "@EnableMethodSecurity" backend/src/main/java --include=*.java
```

### 9.2 Phase 別テスト（test-first）

- **Phase 1（JWT）**: `AuthTokenService` / 各 `Auth*Service` のユニットテストで「SYSTEM_ADMIN ユーザーの発行 JWT に `SYSTEM_ADMIN` claim が含まれる / 一般ユーザーには含まれない / リフレッシュで再判定される」を検証。剥奪後の `user_invalidated_at` 発火を検証。
- **Phase 2（per-scope SpEL 化＋生穴封鎖）**: `AccessGuard` の各メソッド（SYSTEM_ADMIN 短絡 / per-scope ADMID 許可・拒否 / null・非認証 false）をユニットで検証。生穴 EP の Service 層認可を「非権限者→COMMON_002（他団体 ADMIN 含む）/ SYSTEM_ADMIN 短絡で通過 / 取得・保存より前に弾く」でユニット/スライス検証（method-security OFF でも効く）。出席開示・shift review の IDOR（`scheduleId/teamId` 解決後の他団体 403）もここで検証。
- **Phase 3（method-security）**: 代表的な (A) EP を `@SpringBootTest` + MockMvc で「SYSTEM_ADMIN トークンで 2xx / 一般トークンで 403 / 未認証で 401」。(F) 所有者ガード EP で「他人の memoId に対し 403」。`@WebMvcTest` スライスは method-security 有効下で `@PreAuthorize` の SpEL Bean（`@accessGuard` 等）をモック注入する方針を確立する。点火後に per-scope EP（Phase 2 で SpEL 化済み）が「自団体 ADMIN 2xx / 他団体 ADMIN・MEMBER 403」となることを実機検証。
- **Phase 4（幻ロール・負論理の実機確認）**: 出席開示（A-1）・シフト PDF の IDOR テスト（他団体リソースへのアクセス 403）を method-security 有効下で再確認。
- **Phase 5（統合）**: §10 のマトリクスを横断統合テストで網羅。

### 9.3 `@WebMvcTest` 互換改修方針（Phase 2）

`@EnableMethodSecurity` 有効化後、`@WebMvcTest` スライステストは `@PreAuthorize` を評価しようとするため、SpEL が参照する Bean（`@accessGuard` / `@quickMemoAccessGuard` / `@adminRoleChecker`）が ApplicationContext に存在しないと起動失敗する。方針:

- スライステストでは対象ガード Bean を `@MockBean` で注入し、認可可否を明示的にスタブする。
- 認可ロジック自体の検証は `AccessGuard` / `AccessControlService` の専用ユニットテストに集約し、Controller スライステストは「認可が通る/通らない時の HTTP 挙動」に限定する（関心の分離）。

---

## 10. 認可統合テストマトリクス（Phase 5）

| シナリオ | 期待 | 検証する病巣 |
|---|---|---|
| SYSTEM_ADMIN が system-admin 系 EP を叩く | 2xx | ①②③④ |
| 一般ユーザーが system-admin 系 EP を叩く | 403 | ③④ |
| 未認証が認証必須 EP を叩く | 401 | L1 |
| 組織 X の ADMIN が組織 X の管理 EP | 2xx | ⑥ |
| 組織 X の ADMIN が組織 Y の管理 EP | 403（他団体弾き） | ⑥・IDOR |
| MEMBER が per-scope 管理 EP | 403 | ⑥ |
| 他人のメモ（所有者リソース）にアクセス | 403/404 | (F) |
| 教員相当でない者が出席開示 EP | 403 | ⑤・生穴 |
| SUPPORTER がシフト PDF | 403 | ⑤（負論理） |
| 他団体の `scheduleId` でシフト PDF | 403 | IDOR |
| SYSTEM_ADMIN 剥奪後の旧トークンで system-admin EP | 401（無効化）or 403（リフレッシュ後） | 失効保証 |

---

## 11. リスクと留意点

| リスク | 内容 | 緩和 |
|---|---|---|
| **Phase 3（点火）の一斉実効化** | 97 個の宣言が同時に効くため、Phase 1（JWT に SYSTEM_ADMIN）未完だと system-admin 系が全員 403 化、Phase 2（注釈の SpEL 化）未完だと per-scope `hasRole` 系が一斉 403 化 | Phase 順序厳守（§8 注記）。**Phase 3 点火前に Phase 1・2 の実機テスト合格を必須化**。Phase 2 で全注釈を正しい SpEL に変換済みにしておくことで点火の窓を構造的に消す |
| **幻ロール EP の挙動反転** | 現状フリーパス → 有効化で全員 403。利用中なら機能停止 | **Phase 2 で §7.1 決定（A-1）と同時に正規化済み**（`@accessGuard.isScopeAdmin(..., #teamId, 'TEAM')`）。加えて Service 層で明示認可を注入し、method-security OFF の現状でも生穴を即封鎖。Phase 3 点火時には既に正しい状態 |
| **per-scope 判定の N+1** | SpEL ガードがリクエスト毎に `user_roles` を参照 | `AccessControlService` の既存クエリは単一 SQL。ホットパスでは必要に応じキャッシュを検討（本根治のスコープ外） |
| **`@WebMvcTest` 大量改修** | method-security 有効化で既存スライステストが軒並み起動失敗 | §9.3 の方針で `@MockBean` 注入を定型化。Phase 3 のテスト工数を見込む |
| **ロール変更の反映遅延（付与）** | SYSTEM_ADMIN 付与は最大 15 分 | 即時付与が要件なら再ログイン導線。剥奪は §6 で即時化 |

---

## 12. 今後の拡張（スコープ外・意思決定済み）

- **per-scope ロールの細粒度 permission 全面移行** — DEPUTY_ADMIN の permission 駆動（`existsDeputyAdminWithPermissionInOrganization` 等）は既に部分導入済。全 per-scope EP の permission 化は本根治のスコープ外とし、ロール粒度で先行根治する。
- **認可判定のキャッシュ層** — per-scope 判定のリクエスト毎 DB 参照を Valkey でキャッシュする最適化は、機能回復後の性能フェーズで評価。
- **監査強化** — 認可拒否（403）の監査イベント化は F10.3 と連携して別途検討。

---

## 13. 自己精査（§22 相当・網羅性と矛盾チェック）

本書の完全性・整合性を以下の観点で自己点検した。

### 13.1 網羅性

- ✅ **病巣 6 件**（①JWT 固定 / ②filter 非補完 / ③method-security 未有効 / ④filter 全員 403 ＋嘘コメント / ⑤幻ロール・負論理 / ⑥per-scope の hasRole 誤用）を file:line 根拠付きで網羅。
- ✅ **`@PreAuthorize` 全数 97 個**を 8 分類（A〜H）で完全分類し、合計が一致することを検算済（19+17+10+3+1+10+1+36=97）。
- ✅ **生穴リスト**（出席開示 3 / シフト PDF 1 / per-scope 未注入 EP）を明示し封鎖 Phase を割当。
- ✅ **JWT claims 設計**（roles 配列追加 vs boolean の比較と採用理由）、**SpEL ガード Bean 設計**（4 メソッドのシグネチャ・取り決め 5 件）、**失効保証**（即時/15 分/per-scope 即時）を記載。
- ✅ **段階計画 Phase 0〜5** に test-first を明記。**統合テストマトリクス 11 シナリオ**を病巣に対応付け。
- ✅ **要マスター判断 3 件**（TEACHER / ShiftPdf 負論理 / MEMBER vs USER 表記）を論点として分離。

### 13.2 矛盾チェック

- ✅ **F01.1 との整合**: F01.1 §1269/§1286 は「SYSTEM_ADMIN を JWT に載せる」設計を既に記述しており、本書の方針（roles 配列追加）と一致。実装がそれに追従していなかった点を病巣①として整理。F01.1 の例 `["MEMBER"]`／本文 `["USER"]` のゆれは §7.3/§8.2 で `MEMBER` 統一として是正対象に。
- ✅ **01 との整合**: 01 はパス単位境界（L1）、本書は意味論と強制ポイント（L2/L3）。多層防御（§4）で両者を併存させ、重複定義なし。01 の `hasRole("SYSTEM_ADMIN")` 4 系統は本書 Phase 1 で機能回復することを明記。
- ✅ **02 との整合**: 失効保証（§6）は 02 の全デバイス無効化タイムスタンプ／JTI ブラックリストに依存。02 側に roles claim の現状と改善を追記（§8.1 の更新で同期）。
- ✅ **既存コードとの整合**: SpEL ガード設計は既存 `AdminRoleChecker`／`QuickMemoAccessGuard` の定石に準拠。判定は `AccessControlService` 既存メソッドへ委譲し新規ロジックを増やさない。circulation/shift/chat/faq の Service 層呼出（#1183/#1189/#1178）は多重防御として残置と明記。
- ✅ **個数の時点依存性**: snapshot 78 個 → 調査時 97 個の差異を明記し、実装時の再走査（§9.1）を必須化。固定値に依存しない記述とした。

### 13.3 残課題（本書では決め切らない事項）

- ⚠️ §7.1 TEACHER の正規認可定義（A-1/A-2/A-3）— **要マスター判断**。
- ⚠️ §7.2 ShiftPdf の SUPPORTER 排除要件の現行有効性 — **要マスター判断（F03.5 最新仕様確認）**。
- ⚠️ Phase 2 の `@WebMvcTest` 改修工数 — 実装着手時にスライステスト総数を確定して見積る。

---

## 15. トーナメント連絡・成績・移籍スコープの認可方針（F08.7.1）

F08.7.1 で新設する **大会連絡スペース**（掲示板・チャット）・**成績ウィジェット**・**組織またぎリーグ移籍**・**リーグ単位ファイル置き場**・**試合メンバー表**は、既存の TEAM/ORGANIZATION スコープに収まらない新スコープ（`TOURNAMENT` / `TOURNAMENT_DIVISION` / 組織またぎ移籍）を導入する。本節はその認可方針の正典を定める。設計詳細は [F08.7.1_tournament_extensions/](../features/F08.7.1_tournament_extensions/) を参照。

### 15.1 連絡スペースの read/write 分離（`TournamentContactAccessService`）

tournament ドメインに `TournamentContactAccessService` を新設し、read（閲覧）と write（投稿）を分離する。村の `VillageBulletinAccessService`（二段認可）を範とする。

| 操作 | 許可主体 | 根拠 |
|------|---------|------|
| 閲覧（`canView`） | (a) 公開トグル ON のスペースは PUBLIC・未ログイン含め全員（**read-only**）、(b) 参加チーム（`tournament_participants` の status=REGISTERED/ACTIVE）のメンバー、(c) 主催組織 ADMIN、(d) SYSTEM_ADMIN | チーム解決源泉＝`tournament_participants`。WITHDRAWN/DISQUALIFIED は除外 |
| 投稿（`canPost`） | (a) 各チームの ADMIN/DEPUTY_ADMIN、(b) 主催組織 ADMIN、(c) SYSTEM_ADMIN のみ | 権限昇格防止（MEMBER が代表になりすませない） |
| 公開トグル切替 | 主催組織 ADMIN / SYSTEM_ADMIN のみ | チーム代表には開放しない |

- 存在しない/論理削除済みスペースは一律 **404**（IDOR 対策・存在を漏らさない）。
- **閲覧権のない者への拒否も不在と同一の 404**（スコープ系 `TOUR_029`、子リソース ID 指定は子の不在コード）。閲覧できるが投稿・管理権のない者だけが 403（投稿 `TOUR_031`、公開トグル切替 `TOUR_032`）。公開トグルでは、そのスコープのいずれかのスペースを閲覧できる者を「存在を知り得る者」とし、知り得ない者は 404 `TOUR_029`。大会とディビジョンの帰属不一致も 404。旧 `TOUR_030`（閲覧 403）は欠番（CMP-261116-0726）。詳細は [01_authorization_baseline.md §3.3.2](./01_authorization_baseline.md)。
- クロスドメインの所属判定は `TeamMembershipRepository` / `AccessControlService` を **ID 参照の読み取り**でのみ呼ぶ（クロスドメイン FK なし＝アーキ原則 1）。

### 15.2 PUBLIC 公開時の露出方針（成績 / chat）

- **chat の公開は既定 OFF**（`is_private=TRUE`）。公開トグル ON でも **PUBLIC は read-only**（投稿は常に代表＋主催者）。スペクテーター（観戦者）への露出は閲覧のみに限定する。
- 公開スペースには「広報目的の連絡」のみを置く運用を推奨し、内部連絡（未確定の対戦相手・運営内部連絡）は非公開カテゴリ/チャンネルに保つ。
- **成績ウィジェット**（F02.2.1 で min_role を PUBLIC に下げ得る）では、ウィジェット API 側で**大会 visibility を再チェック**し、非公開（DRAFT/private）大会の成績が PUBLIC 閲覧者へ漏れないようにする（特に `ORG_TOURNAMENT_SUMMARY` は DRAFT 大会を PUBLIC レスポンスから除外）。
- **ファイル置き場**（F08.7.1 領域④・`TOURNAMENT` / `TOURNAMENT_DIVISION` スコープ）の PUBLIC 露出は、**連絡スペースの公開トグル（`tournament_contact_space.is_public`）に追従**する（ファイル専用の公開フラグは持たない）。公開時も**閲覧（VIEW/DOWNLOAD）のみ**で、アップロード/編集（UPLOAD/MANAGE）は常にチーム代表＋主催者に限定する。公開フォルダには広報用資料（大会要項・規約等）のみを置く運用を推奨し、内部資料は非公開フォルダに保つ。判定は連絡スペースと同じ `TournamentContactAccessService.canView/canPost` を流用し、認可規則を二重定義しない。

### 15.3 リーグ移籍 API の認可（プッシュ＋承認の対称モデル）

昇格・降格はどちらも「**手放す側 org が送り出し（DISPATCHED）→ 受け入れる側 org が承認（PLACED）**」の対称モデル（F08.7.1 §1.1）。

| 操作 | 許可ロール |
|------|-----------|
| 昇格送り出し（`promote`） | **下位（手放す側）リーグ大会の主催組織 ADMIN** / SYSTEM_ADMIN のみ |
| 降格送り出し（`relegate`） | **上位（手放す側）リーグ大会の主催組織 ADMIN** / SYSTEM_ADMIN のみ |
| 承認・配属（`approve`） | **受け入れ側組織 ADMIN**（昇格=上位 org / 降格=下位 org）のみ |
| 受け入れ拒否（`decline`） | 受け入れ側組織 ADMIN のみ |
| 送り出し取消（`cancel`） | 手放す側組織 ADMIN のみ（応答前のみ） |
| チーム側閲覧（`GET /teams/{teamId}/league-transfers`） | 当該チーム MEMBER 以上（**閲覧のみ**。承認・拒否は org が行う） |

- 送り先の正当性を `OrganizationHierarchyService` で必須検証: 昇格の受け入れ先は送り出し元の **親 org 系列（祖先）** に限定、降格の受け入れ先は送り出し元の **子孫 ASSOCIATION** に限定（無関係 org への送り出しを防ぐ）。該当 0 件なら保留して ADMIN へ警告（症状を隠さない）。
- 送り出し（DISPATCHED 起票）は手放す側 org ADMIN のみ・承認（PLACED）は受け入れ側 org ADMIN のみ＝役割を非対称に分離し、片方の org が単独で移籍を完結できないようにする。
- 二重起票は `league_transfer` の `UNIQUE(team_id, season, direction)` で抑止。存在しない対象は 404。team_id/division_id/organization_id は ID 参照のみ（クロスドメイン FK なし）。

### 15.4 試合メンバー表の認可（F08.7.1 領域⑤）

| 操作 | 許可ロール |
|------|-----------|
| 自チーム roster の提出/テンプレ適用 | **当該チームの ADMIN/DEPUTY のみ**（他チームの roster は操作不可・403） |
| 全チーム roster 閲覧 | 主催組織 ADMIN / SYSTEM_ADMIN |
| 締切（`roster_deadline`）設定 | 主催組織 ADMIN / SYSTEM_ADMIN |

- **既定は代理入力なし**（主催者は閲覧・締切管理のみ）。締切超過の提出は 409（締切後ロック）。提出操作は監査ログに残す。存在しない match/roster は 404。

---

## 14. 変更履歴

| 日付 | 変更 |
|---|---|
| 2027-01-01 | §3.3.4「スコープ種別の検査」を追加（CMP-261230-0814）。共通判定は種別の完全一致とし、入口は対象外の種別を権限の確認より前に拒否する |
| 2027-01-01 | §3.6「チャットへの適用」の未撤去（別課題）を撤去済みに改めた（CMP-261229-2358）。チャットのモデレーション削除・チャンネル管理・問い合わせ設定も、所属の無い SYSTEM_ADMIN は部外者と同一の 404 |
| 2026-12-29 | §3.7 のフィードバックを更新（CMP-261228-0549）。非公開チームの在籍の無い元管理者を部外者と同じ扱いにし、サポート閲覧中は `GET /feedbacks/me` を断る |
| 2026-12-25 | §3.6.1 を新設（CMP-261225-1332、マスター裁定「規則 B」）。副管理者は ADMIN と自分以外の副管理者を除名・降格できない（403 `ROLE_022`）。チーム・組織共通で `RoleService` の 1 か所で判定し、従来の ADMIN の降格の拒否（`COMMON_002`）も `ROLE_022` にそろえた。誰が誰を除名・降格・ブロックできるかの表と判定の順を記載。 |
| 2026-12-25 | §3.6 に「インシデントへの適用」を追記（CMP-261225-1240）。インシデントの一覧・詳細・コメントと、カテゴリ・保守予定の一覧から SYSTEM_ADMIN の素通しを撤去し、部外者と同一の応答にした。 |
| 2026-12-24 | §3.6 に「お知らせへの適用」（CMP-261224-0723）を追加 |
| 2026-12-23 | 担当スタッフの権限（`SERVE_AS_STAFF`）の付与者を、権限グループの規則（CMP-261211-1354。含む権限にかかわらず ADMIN だけ）に揃えた（マスター裁定。裁定 A「DEPUTY_ADMIN も割り当てられる」を置き換え）。 |
| 2026-12-16 | 古い兼任前提の記述を整理（docs のみ）。§3.3.1（`AccessGuard` の `isScopeAdmin` 等の「SYSTEM_ADMIN もしくは」・委譲先の `isSystemAdmin` OR）、§3.5（BE の SYSTEM_ADMIN 通過・`roleName` が SYSTEM_ADMIN になる兼任者・シフトの兼任者）、§3.6 冒頭（兼任者の業務利用）を、旧設計の記録として注記し現行実装（Z-A PR3 で短絡撤去済み）の事実に合わせた。実装が今もそうである事実の記述は残した。 |
| 2026-12-16 | §3.6 に「SYSTEM_ADMIN は運営専用で通常のチーム・組織に所属しない」の規約と帰結（兼任の組み合わせを設計・テストしない、運営のテナント操作は専用運用権限、E2E は通常アカウントを使う）を明文化（マスター裁可）。 |
| 2026-12-15 | 割当を持つメンバーの降格・昇格・除名・ブロックの判定を「権限グループの割当を 1 件でも持つか」に改めた（CMP-261211-1354、マスター裁定）。権限の中身による判定（`DelegatedPermissionPolicy`）と API の `adminOnlyGrantable`・`containsAdminOnlyPermission` を撤去。ブロック時に当該スコープの割当を削除する（既存バグの是正）。割当起因の 403 を `ROLE_021` で返し、組織の権限グループの閲覧をチームと同じ基準（ADMIN・DEPUTY_ADMIN、SYSTEM_ADMIN 単独は不可）に揃えた。削除 migration を V309 に採番し直し（main の V301〜V308 との衝突を避けるため。当初 V294、のち V301・V308）、認可キャッシュ世代を進めるようにした。 |
| 2026-12-12 | 権限グループの作成・更新・複製・削除・割当（追加・外し・差し替え）を TEAM・ORGANIZATION ともスコープの ADMIN 本人だけに改めた（CMP-261211-1354、マスター裁定）。DEPUTY_ADMIN は 403（閲覧は維持）。権限名による二分（旧 `ADMIN_ONLY_GRANTABLE_PERMISSIONS`）は廃止した。 |
| 2026-12-02 | §3.7 を新設（テナント管理画面 4 系統の最低ロール）。マスター裁可により、(1) 権限グループの `PUT`・`DELETE`・`duplicate` で同スコープの一般メンバーへの応答も不在と同じ 404 `ROLE_006` とすること、(2) SYSTEM_ADMIN を併有するチーム ADMIN を MEMBER 既定権限で拒否すること（SYSTEM_ADMIN はシステム管理専用アカウントで通常作業をしない）を確定仕様とした。 |
| 2026-11-27 | §3.5・§3.6 にロール表示の実ロール化を反映（戦役 Z-A PR5）。BE の `/me/teams`・`/me/organizations` は SYSTEM_ADMIN を返さない。FE の SYSTEM_ADMIN 前提の分岐を削除し、番人 G2 の基準線を引き下げた。 |
| 2026-11-27 | §3.3.1・§3.5・§3.6 に共通の素通し点 4〜7 の SYSTEM_ADMIN 短絡撤去を反映（戦役 Z-A PR4）。ARCHIVED の閲覧者を「著者本人（PERSONAL か所属中）またはスコープの DEPUTY_ADMIN 以上」に変更（マスター決定）。大会・求人の一覧 SQL も同規則。有料記事は運営アカウントも課金結果に従う。 |
| 2026-11-26 | §3.6 に「本人の承認がある場合に限る例外（代理閲覧・F10.9）」を追記（運営専用アカウント・本人の再認証つき許可・24時間・閲覧のみ・記録）。 |
| 2026-11-27 | §3.6 の所属禁止の判定をドメイン境界に合わせた（戦役 Z-A PR2）。他ドメインの取引の中では user_roles を読まず、Controller 等が取引の外で `PlatformAccountAffiliationPolicy.judge` し、取引の中は判定結果だけを確かめる（番人 D-3T）。詳細は [platform_account_affiliation_inventory.md](platform_account_affiliation_inventory.md)。 |
| 2026-11-26 | §3.6 の運営アカウント所属禁止に「公式村の作成者としての村長所属だけは例外」を追記（戦役 Z-A PR2、マスター決定）。招待・打診の宛先判定は認可の後へ移した（宛先が運営アカウントかどうかを認可の無い者へ漏らさない）。 |
| 2026-11-26 | §3.6 に「運営アカウントは専用、テナントに所属しない」を追記（戦役 Z-A PR2）。運営アカウントのチーム・組織・委員会・村・サポーター・個人フォローへの所属を全経路で禁止し、`PlatformAccountAffiliationPolicy` に一元化した。 |
| 2026-11-15 | §3.6に最新のマスター判断を記録。SYSTEM_ADMIN の運営管理権限とテナント業務情報へのアクセスを分離し、通常の所属・役割・担当権限に従う基本方針を明記。§3.3.1・§3.5の旧方針には注記を付し、認可コード・UI は未変更、CMP-260930-0233 の実装・完了とは区別。 |
| 2026-06-12 | **ステータス追従**: Phase 1〜3 完了（#1266・2026-06-02 点火）を反映。冒頭ステータス・§1 概要・§5 カタログの「現状挙動」列・§8 段階計画の実装状態列を更新。根治済みの病巣記述に「根治済み注記」を追記。ShiftPdf 負論理(E)・出席開示(D)の根治（#1263・点火前の前哨修正）、統合テスト 11 シナリオ（#1266 `AuthorizationIntegrationTest`）の完了を実機コード（`ShiftPdfController.java:43` / `ShiftPdfService.checkMemberAndNotSupporter`）で裏取りして反映。残課題は Phase 6（性能最適化）のみ。 |
| 2026-05-31 | §15 を F08.7.1 最新版に**改訂**: (a) §15.2 に**ファイル置き場の PUBLIC 露出方針**を追加（連絡スペースの `is_public` に追従・PUBLIC は VIEW/DOWNLOAD のみ・書込は代表＋主催者・`TournamentContactAccessService.canView/canPost` 流用）。(b) §15.3 リーグ移籍を**プッシュ＋承認の対称モデル**に改訂（昇格=下位 org 送り出し／降格=上位 org 送り出し → 受け入れ側 org が承認。送り先は親系列/子孫 ASSOCIATION に限定。チームは閲覧のみ）。(c) §15.4 **試合メンバー表**の認可を新設（提出=自チーム ADMIN/DEPUTY・閲覧/締切=主催組織 ADMIN・代理入力なし・締切後 409）。 |
| 2026-06-02 | §8 段階計画テーブルに Phase 6「認可層性能最適化」（per-scope 判定結果を Valkey にキャッシュ TTL:60秒・N+1 解消）を追加 |
| 2026-05-31 | §15「トーナメント連絡・成績・移籍スコープの認可方針（F08.7.1）」を追加: (1) 連絡スペースの read/write 分離（`TournamentContactAccessService`・閲覧=参加チーム＋公開時 PUBLIC read-only、投稿=各チーム代表＋主催組織 ADMIN）(2) PUBLIC 公開時の成績/chat 露出方針（chat 既定 OFF・PUBLIC は read-only・非公開大会成績の再チェック）(3) リーグ移籍 API の認可。詳細は [F08.7.1](../features/F08.7.1_tournament_extensions/) |
| 2026-05-30 | 新規作成。認可基盤完全根治（案①）の正典モデル・病巣カタログ（file:line 根拠）・SpEL ガード設計・JWT claims 設計・`@PreAuthorize` 97 個分類カタログ・生穴リスト・段階計画 Phase 0〜5・テスト戦略・統合テストマトリクスを定義 |
| 2026-05-30 | **§8 段階計画の順序是正**: Phase 3（per-scope SpEL 化＋生穴封鎖）を Phase 4（method-security 有効化）より前に並べ替え（番号も振り直し）。点火の瞬間に未変換 `hasRole` が一斉 403 化する窓を構造的に消す方針を明記。§5/§5.1/§7.1/§7.2/§9/§11 の Phase 参照を追従更新。**Phase 3-a 実装**（per-scope 生穴封鎖）として `AccessGuard` Bean 新設、AdminPublicSettings/SupporterNameDisclosure/Disclosure/ShiftChangeRequest.review/PdfSignatureVerify の生穴を明示 Service 層認可で封鎖、対象 EP の `@PreAuthorize` を `@accessGuard.isScopeAdmin(...)`/`hasRole('SYSTEM_ADMIN')` へ是正済み（§5.1 状態列参照）。残: 負論理 (E) シフト PDF |
