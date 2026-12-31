# セキュリティ横断設計（docs/security/）

> **ステータス**: 🟢 設計確定
> **実装フェーズ**: Security Hardening Phase 1
> **最終更新**: 2026-06-12
> **関連ドキュメント**: F01.1 認証, F01.2-04 セキュリティ運用, F03.5-04 セキュリティ運用, F10.3 監査ログ, F12.3 GDPR, F12.4 セッション管理, docs/architecture/db_scalability.md

---

## 1. 概要

本ディレクトリは **インフラ / 設定レイヤーの横断的セキュリティ方針** を集約する。

機能ごとのセキュリティ考慮事項（認可チェック・プライバシー・監査イベント定義など）は従来どおり各機能ドキュメント（`features/Fxx.y/04_security_operations.md` 等）に記載し、本ディレクトリでは **複数機能をまたぐ設定・基盤レベルの方針**（認可の既定値・Cookie/セッション・セキュリティヘッダー/CSP・依存関係管理・インジェクション横断ルール）を扱う。

### スコープの線引き

| ここで扱う（横断） | features/ で扱う（機能別） |
|---|---|
| SecurityFilterChain の既定認可方針 | 各 API の所有権/ロールチェック |
| Cookie/セッションの属性ポリシー | 認証フローそのもの（F01.1） |
| CSP・セキュリティヘッダー | 各画面の XSS 個別対策 |
| 依存関係の脆弱性管理 | — |
| インジェクション横断ルール | 各機能の入力バリデーション仕様 |

### なぜ作ったか

セキュリティ調査（2026-05-26）で、認証・認可・XSS 対策は高水準に実装されている一方、**インフラ/設定レイヤーの方針が文書化されておらず、本番前に塞ぐべき穴**（`anyRequest().permitAll()` フォールバック、Cookie `secure` ハードコード、CSP/セキュリティヘッダー未設定、Dependabot 未導入）が残っていることが判明した。これらを設計として明文化し、エンドポイント追加時や本番移行時の判断基準を残すために本ディレクトリを新設した。

---

## 2. 脅威モデル（OWASP Top 10:2021 対応表）

| OWASP カテゴリ | 主な対策 | 文書 |
|---|---|---|
| A01 アクセス制御の不備 | deny-by-default 認可 / ロール・権限モデル（SYSTEM_ADMIN を JWT・per-scope は SpEL ガード）/ `AbstractTenantAwareRepository` によるテナント絞り込み / IDOR 防止（`*` 1 階層厳格パターン） 🟢 **Phase 1〜3 実装済み（#1266・2026-06-02 点火）** | [01](01_authorization_baseline.md), [03 ロール・権限](03_role_authority_model.md), F01.2-04, F03.5-04 |
| A02 暗号化の失敗 | TLS/HSTS / AES-256-GCM（`birth_date` 等）/ JWT HMAC-SHA256 / 機密は環境変数 | [03](03_security_headers_and_csp.md) §TLS, [§6 本書](#6-シークレット管理ポリシー現状記録), F01.1 |
| A03 インジェクション | JPA パラメータバインディング / DOMPurify / CSP | [05](05_injection_and_input_validation.md) |
| A04 安全が考慮されない設計 | レートリミット（公開 API/ログイン）/ 退会時匿名化 / モジュラーモノリスのドメイン境界。レートリミット Valkey 化 全 18 フィルタ完了（🟢 #1470/#1471/#1472・2026-06-12）/ ビジネスロジック設計書は [06](06_business_logic_and_abuse_prevention.md) に整備済み | F01.2-04, F19.1, CLAUDE.md, [06](06_business_logic_and_abuse_prevention.md) |
| A05 セキュリティの設定ミス | CSP / セキュリティヘッダー / CORS / devtools 本番無効化 / Actuator は SYSTEM_ADMIN 限定 | [03](03_security_headers_and_csp.md) |
| A06 脆弱で古いコンポーネント | Dependabot / OWASP Dependency-Check / npm audit | [04](04_dependency_and_supply_chain.md) |
| A07 識別と認証の失敗 | BCrypt(12) / アカウントロック / トークンローテーション / HttpOnly+Secure+SameSite Cookie | [02](02_cookie_and_session.md), F01.1, F12.4 |
| A08 ソフトウェアとデータの整合性の不備 | webhook 認証: Stripe = 署名検証実装済 / SES = SQS 内部認証方式へ移行（F09.6 Phase 8a・HTTP 受け口廃止・署名検証不要化）/ LINE = `X-Line-Signature` HMAC-SHA256 🟢 **実装済み（常時検証・不正な署名は 400 で拒否。CMP-261224-1347）** / incoming = パストークン DB 照合。内部トークン / SRI は今後検討 | [01](01_authorization_baseline.md) §webhook, [04](04_dependency_and_supply_chain.md) |
| A09 ログとモニタリングの不備 | 監査ログ基盤 / セキュリティスキャン状態表示 | F10.3 |
| A10 SSRF | 外部 URL はサーバーから fetch しない方針（表示用のみ） | [05](05_injection_and_input_validation.md), F01.2-04 |

---

## 3. 文書一覧とステータス

| 文書 | 扱う範囲 | ステータス |
|---|---|---|
| [01_authorization_baseline.md](01_authorization_baseline.md) | 認可の既定値・公開エンドポイント許可リスト・webhook・WebSocket 二層認証 | 🟢 設計確定 |
| [02_cookie_and_session.md](02_cookie_and_session.md) | Cookie 属性・セッション無効化・access_token roles claim・Valkey Fail-Open 方針 | 🟢 設計確定 |
| [03_role_authority_model.md](03_role_authority_model.md) | **ロール・権限モデル（認可基盤完全根治）**。JWT への SYSTEM_ADMIN 搭載・per-scope SpEL ガード・`@PreAuthorize` カタログ・段階計画 Phase 0〜6 | 🟢 Phase 0〜5 実装済み（ShiftPdf 負論理等の根治 #1263・点火 #1266・統合テスト 11 シナリオ含む。2026-06-02）。Phase 6（性能最適化）のみ未着手 |
| [03_security_headers_and_csp.md](03_security_headers_and_csp.md) | CSP・セキュリティヘッダー・CORS・TLS | 🟢 設計確定 |
| [04_dependency_and_supply_chain.md](04_dependency_and_supply_chain.md) | Dependabot・脆弱性管理。npm high 脆弱性 11 件未解消（2026-06-02） | 🟢 設計確定 |
| [05_injection_and_input_validation.md](05_injection_and_input_validation.md) | SQL/XSS/入力検証・マスアサインメント・ログインジェクション | 🟢 設計確定 |
| [06_business_logic_and_abuse_prevention.md](06_business_logic_and_abuse_prevention.md) | ビジネスロジック攻撃・レートリミット統一戦略・JWT Refresh Token 競合制御 | 🟡 設計確定（レートリミット Valkey 化は全 18 フィルタ＋共通基盤 実装済み #1470/1471/1472/1474・2026-06-12）|
| [07_file_and_storage_security.md](07_file_and_storage_security.md) | Presigned URL ライフサイクル・MIME 検証・TTL 上限強制・大容量ファイル暗号化方針 | 🟡 設計確定（実装未着手）|
| [08_incident_response.md](08_incident_response.md) | インシデント対応フロー・GDPR Article 33 通知・SecurityIncidentLog エンティティ設計 | 🟡 設計確定（手順整備未完了）|
| [09_key_management_and_rotation.md](09_key_management_and_rotation.md) | 秘密鍵全リスト・ローテーション手順（JWT/AES/HMAC）・Valkey 冗長化要件 | 🟡 設計確定（手順整備未完了）|
| [timeline_poll_vote_integrity.md](timeline_poll_vote_integrity.md) | タイムライン投票の票数汚染の検出 SQL と使い方（CMP-261216-0923） | 🟢 運用手順 |
| [authz_entry_contract_map.md](authz_entry_contract_map.md) | **認可の入口契約 対応表**（CMP-261216-0851）。API の5区分（公開・本人スコープ・スコープ所属・管理・委譲権限つき）の機械判定の定義と、掲示板・タイムライン全83 EP のスコープ取得元・必要資格・本人性・資源状態・拒否応答・規約との食い違い・根拠のコード位置 | 🟡 第一陣（掲示板・タイムライン）作成済み。範囲内624行の分類は未着手 |

### 機能別セキュリティ文書（参照）

| 文書 | 内容 |
|---|---|
| `features/F01.1_auth.md` | 認証基盤（JWT・2FA・WebAuthn・OAuth・パスワードポリシー） |
| `features/F01.2_org_team_member_role/04_security_operations.md` | RBAC・URL スキーム検証・SSRF 回避・プロフィール可視性 |
| `features/F03.5_shift/04_security_operations.md` | シフトの IDOR 防止・PDF 情報露出制御 |
| `features/F10.3_audit_logs.md` | 監査ログ・イベントカタログ |
| `features/F12.3_gdpr_personal_data.md` | GDPR・個人情報削除 |
| `features/F12.4_session_management.md` | セッション一覧・無効化・新規デバイス検知 |

---

## 4. セキュリティ原則（横断）

1. **deny-by-default** — 認可は「明示的に許可したものだけ公開、それ以外は認証必須」を既定とする（[01](01_authorization_baseline.md)）
2. **多層防御** — SecurityFilterChain（粗い境界）+ `@PreAuthorize`/Service 層（細かい所有権）の二重ガード。**宣言＝強制を単一真実源とする**ため `@EnableMethodSecurity` を有効化し `@PreAuthorize` を実効化する（[03](03_role_authority_model.md)）
3. **秘密はコードに置かない** — 全機密は環境変数。`.gitignore` で `.env`/`*.key`/`*.pem` を除外
4. **症状を隠さない** — 障害は根治治療（CLAUDE.md「障害対応の原則」と整合）。認可エラーを握りつぶさない
5. **テナント分離** — `organization_id` 絞り込みを `AbstractTenantAwareRepository` で統一（将来のシャーディング前提）

### 4.1 認可回帰テストの層構造（認可根治戦役 Wave3/Wave4）

認可漏れ（IDOR・BOLA）の回帰防止は **二層構造** で担保する。両者は補完関係であり、どちらか一方に寄せることはしない。

| 層 | 実体 | 実行タイミング | required 化 |
|---|---|---|---|
| **一次防御** | `*ScopeContractIT`（非メンバー403/越境404/正当成功を実 MySQL Testcontainers で検証する契約テスト群。38 個・全ドメイン網羅）＋ ArchUnit 認可番人 | 全 PR で**必須**チェック「Compile & Test」内 | ✅ required（main ruleset 必須チェック） |
| **実機裏取り** | `e2e-real-smoke` ワークフローの認可スモーク（`backend/scripts/smoke-check.sh`）— 非メンバー・未認証で実際に起動した Spring Boot に対し保護 EP を叩き 401/403/404 を確認。200 が返れば即 fail | seed/schedule 関連ファイル変更時の PR・週次 cron・手動実行 | ❌ 非 required |

### 4.2 認可番人の「監査済マーカー」4 種（`com.mannschaft.app.common.security`）

ArchUnit 認可番人（`AuthzControllerGuardArchTest`）は、公開エンドポイントが認可シグナル（`@PreAuthorize` / 白名簿クラスへの認可呼び出し）を持つことを要求する。番人の呼び出しグラフ判定では拾えないが監査を経て正当と確認された EP は、**主張の内容ごとに分離された 4 種のマーカー**で明示承認する。実態と異なるマーカーを貼ることは誤った証跡となるため禁止する。

| マーカー | 主張 | 付与できる対象 | 付与時の必須条件 |
|---|---|---|---|
| `@SelfScopedEndpoint` | **他人のデータへ構造的に到達できない**（検索・更新の対象が認証主体に束縛され、リクエストで他人の識別子を指定する余地が無い） | **メソッドのみ** | `value()` に根拠を記述（必須属性）＋**対応する契約テストの実在**（番人 `SelfScopedEndpointMarkerGuardTest` が機械的に要求） |
| `@AuthorizedInService` | 白名簿クラスを介さず **Service 内の別方式で認可済み**（webhook 署名検証・capability トークン等） | メソッド / クラス | 認可の実施箇所と方式を Javadoc に明記 |
| `@AuthorizedByPathConfig` | `SecurityConfig` のパス単位 `hasRole()` 等で**宣言的に強制済み** | メソッド / クラス | 根拠となる `requestMatcher` パス文字列を `value()` 属性に列挙（必須属性・空不可）＋番人 `AuthorizedByPathConfigMatcherGuardTest` が `SecurityConfig` 実在かつ非 permitAll を機械検証 |
| `@IntentionallyPublic` | `permitAll()` 配下で**意図的に無認可公開** | メソッド / クラス | `permitAll()` 行＋公開してよい理由を Javadoc に明記 |

**`@SelfScopedEndpoint` の運用ルール**（2026-07-30 新設・マスター御裁可）:

1. **`@AuthorizedInService` からの分離** — 「到達不能」と「どこかで認可済み」は別の主張である。過去の波では自己スコープ EP に `@AuthorizedInService` を流用した例があるが、**今後その転用は禁止**する。
2. **契約テストが必須** — 本マーカーの価値は「宣言に見合う検証が実在するか」に依存する。番人 `SelfScopedEndpointMarkerGuardTest` が、付与された全 EP について「その EP を名指しした JUnit テストソースの実在」を CI で機械的に要求する。契約テスト側の Javadoc または `@DisplayName` に `<Controller 単純名>#<メソッド名>` を明記してリンクを成立させる。**免除リストは設けない**（この契約テスト必須の要件に限る。スコープID入力の番人の監査台帳は下記5.）。
3. **メソッド専用** — 到達不能性はエンドポイント単位の性質であり、自己スコープ EP とリソース ID を受け取る EP は同一 Controller に併存する。クラス単位の付与は許可しない（`@Target(METHOD)`）。
4. **濫用の禁止** — 自己スコープでない EP への付与は監査の証跡を偽る行為であり禁止する。「操作者 == 所有者」を直接比較して拒否している EP は到達可能性自体は存在するため対象外（実効的な認可を白名簿クラスへ寄せる）。対象の検索条件・DTO が変更された際は束縛が崩れていないか再評価すること。
5. **スコープIDを受け取ったら赤**（CMP-260917-1135・2026-09-25 マスター裁可） — 番人 `SelfScopedEndpointScopeInputGuardTest` が、付与箇所をバイトコードで列挙し（ソース走査との件数突き合わせで完全修飾名の付与も検出）、`@PathVariable`・`@RequestParam`・`@RequestHeader`・`@CookieValue` と `@RequestBody`・`@ModelAttribute` の DTO フィールド（入れ子・record・コレクション要素まで深さ3）から、名前が `(team|organization|org|village|scope|committee|channel)(Id|Ids)` で終わる入力を検出する。検出したら、**監査台帳**（番人内の定数表）に行が無い限り赤。台帳の行はメソッド単位で、検出した入力・Service の入口から深さ4（ハンドラから数えて5）までに到達する Repository 呼び出しの集合（完全一致。深さの先に未探索の呼び出しが残れば赤）・20字以上の理由・裁可記録（日付＋課題ID）・担う契約テストを必須とし、件数を固定する。台帳に載せるのは「受け取ったスコープIDを検索キーに使っても認証主体の行にしか届かない」ことを契約テストで固定したものに限る。所属・権限を Service で検証してからスコープIDを使う EP は台帳に載せず、`@SelfScopedEndpoint` を外して `@AuthorizedInService` 等へ付け替える。過去の穴はいずれも userId とスコープIDの組で検索していたため、「userId と組なら安全」という判定は採らない。

### 4.3 権限名（Permission）はカタログ登録を伴わせる **【必須】**

権限名の正本は **Flyway マイグレーションの `INSERT INTO permissions`** のみであり、Java 側に集約された enum / 定数クラスは存在しない（各サービスの `static final String` に直書き）。そのため **カタログに存在しない権限名を書いてもコンパイルも起動も通ってしまう**。

判定経路は 2 系統あり、カタログ未登録時の壊れ方が異なる:

| 経路 | メソッド | 未登録時の挙動 |
|---|---|---|
| TEAM / ORGANIZATION | `AccessControlService.checkPermission` → `RoleService.hasPermission`（`role_permissions` ∪ `permission_groups`） | **誰も通れない**（全員 403）。管理者バイパスが無いため機能が丸ごと死ぬ |
| ORGANIZATION 専用 | `AccessControlService.checkAdminOrHasPermission` | ADMIN だけ無条件バイパスで通り、**DEPUTY_ADMIN への委任が永久に成立しない**。ADMIN で手動確認する限り正常に見えるため発見が遅れる |

**ルール**:

1. 新しい権限名を書くときは、**同じ PR に `permissions` への登録マイグレーションを含める**。ロール別デフォルト保有は機能設計書のロール・権限マトリクスに従う。
2. **（2026-08-29 是正・PR #3387 検分4巡目で裏取り）`role_permissions` の `is_default` は DEPUTY_ADMIN に対しては `checkPermission` 経路でも一切参照されない。** 旧記述（本節初版 2026-08-13）は「`checkPermission` は `is_default` で絞らず全行を数える」としていたが、`ed51600e0e`（2026-08-29「ロール変更のscope直列化と付与者認可」）で `RoleService#resolveEffectivePermissions` が是正され、現在は **DEPUTY_ADMIN の実効権限は `permission_groups` 由来のみ**（`role_permissions` は `is_default` の値を問わず一切参照しない）。ADMIN のみ `role_permissions` を参照し、かつ `is_default = TRUE` の行だけを採用する。したがって **DEPUTY_ADMIN に「天井」として `role_permissions` へ `is_default=0` で登録すること自体は、`checkPermission` 経路では権限漏れを起こさない**（`checkAdminOrHasPermission`／`hasAdminOrPermissionInScope` 経路は従来どおり `is_default=1` のみを自動付与とみなす）。実測: `MemberSubtabVisibilityPermissionSeedIT`（`backend/src/test/java/com/mannschaft/app/member/service/`）。とはいえ「天井行＝permission_groups で個別付与できるようにする」という運用意図自体は変わらないため、**DEPUTY_ADMIN への恒常付与は今後も `permission_groups` 経由に一本化する**方針を維持する（`role_permissions` に `is_default=1` で DEPUTY_ADMIN 行を作ると `checkAdminOrHasPermission` 系経路で無条件付与になってしまうため、その方式は禁止のまま）。通知宛先を選ぶ `findDeputyAdminUserIdsByTeamIdAndPermission` も自動付与だけを対象とし、`role_permissions` 経路では `is_default = 1`、`permission_groups` 経路では対象チームとの一致を必須とする。
2.5. **（ALIC-2・CMP-261011-0035）権限名を追加したら、FE の i18n キーも同じ PR で足す。** 権限グループの一覧・作成ダイアログは、権限名を
   `teamAffiliations.permission_names.*`（`.` は `_` に置き換えたキー。例: `jobs.manage` → `jobs_manage`）の訳で表示し、訳が無ければコードのまま出る
   （カタログの `displayName` は DB に日本語固定なので表示に使わない）。FE の番人 `frontend/tests/unit/i18n/permission-names-coverage.spec.ts` が
   Flyway の `INSERT INTO permissions`（TEAM / ORGANIZATION）を直接読み、6 言語すべてに過不足なく訳があることを検査する（CI で赤になる）。
3. `permissions.name` は UNIQUE で `scope` は 1 値しか持てない。`scope` 列は**認可判定では参照されない**（権限一覧 UI 向けの分類列）ため、TEAM と ORGANIZATION の両方で使う権限は主たるスコープ 1 値で登録してよい。
4. ユニットテストは `AccessControlService` をモックするため、この欠陥を**構造的に検出できない**。また通常の統合テスト基底は `spring.flyway.enabled=false` / `ddl-auto=create` で動くため `permissions` は空表になる。検証するには `spring.flyway.enabled=true` / `ddl-auto=none` をクラス単位で上書きした IT が要る（手本: `ManageRecruitmentsPermissionFlywayIT`）。

**既知の未登録権限（2026-08-15 解消済み）**: `VIEW_ATTENDANCE`（`ClassHomeroomService`・当該経路は全ユーザー 403）、`MANAGE_COMMITTEE`（`CommitteeService`・DEPUTY_ADMIN への委任が不成立）、`jobs.manage`（`JobPolicy`・同上）の 3 件は `V184.20260814202646__add_dead_permission_names_to_catalog.sql` でカタログへ登録し、ADMIN のみ `is_default=1` で付与した（DEPUTY_ADMIN への天井行は上記ルール 2 に従い置かない。委任は `permission_groups` 経由）。あわせて `ClassHomeroomService.listHomerooms` の認可を設計意図（管理者＋担任本人）どおりに実装し直した。回帰は `DeadPermissionCatalogFlywayIT` が実 Flyway スキーマで見張る。なお `jobs.manage` は他権限と表記が揃っていないが、認可の是正と改名を混ぜないためコード側の定数に合わせて現状の名前で登録している（命名統一は別途）。

**横断ガード（第二陣・2026-08-15 新設）**: `PermissionNameCatalogGuardTest`（`backend/src/test/java/com/mannschaft/app/common/architecture/`）が、**コードが認可判定へ渡す権限名がすべて `permissions` カタログに実在すること**を機械的に検証する。是正（第一陣）を先に済ませたのは、ガードを先に入れると既知の未登録権限で即座に赤くなり、抑止リストで黙らせる運用＝免罪符になるためである。したがって**抑制リスト・除外リストは持たない**（`FreezingArchRule` も使わない）。赤くなったらそれは新たな死んだ権限名であり、登録マイグレーションの追加（上記ルール 1）で直す。

- **方式**: Java ソースと `db/migration/*.sql` の**静的な突合**（素の JUnit 番人。Docker 不要・全 PR の「Compile & Test」内で必ず走る）。実 DB を読む IT は Docker 不在で `@EnabledIf` により静かにスキップされ、かつ「コードが今どの名前を使っているか」を列挙できないため、横断ガードの土台には採らなかった。`DeadPermissionCatalogFlywayIT` は**カタログの付与先（`role_permissions` の不変条件）と実効性を実 Flyway スキーマで裏取りする補完**として併存させる（役割分担）。
- **検出範囲**: `checkPermission` / `hasPermission` / `checkAdminOrHasPermission`（各 4 引数）と `existsDeputyAdminWithPermissionInOrganization`（3 引数）の**末尾引数**。文字列リテラル直書きと `static final String` 定数参照の 2 通りを解決する。
- **拾えない範囲（限界）**: ①呼び出し元から変数で渡される権限名（`ShiftBudget*Service` 等の `permissionName` 引数。呼び出しチェーンを遡らないため解決不能）、②連結・三項等で組み立てられる名前、③同じ単純名の定数が複数値を持つ場合、④上記 4 メソッド以外の経路、⑤逆向き（カタログにあるがコード未使用の権限＝関心外）。①〜③は番人が**未解決一覧として件数と場所を必ず出力**する（黙って捨てない）。限界は番人クラスの Javadoc にも明記してある。**緑であることは、これら未解決分が安全であることを意味しない。**
- **自己検証**: `PermissionNameCatalogGuardScanningLogicTest` が合成ソース／合成 SQL に対する陽性対照（リテラル・定数・修飾定数・3 引数版・複数行折返しの未登録名を実際に検出する）と陰性対照（登録済みは通す／コメント・Javadoc・テキストブロック中の記述や、メソッド宣言・別シグネチャを誤検出しない）を対で置く。カタログ抽出側も 4 形式（`VALUES` 単発・複数行・`INSERT IGNORE`・`SELECT ... FROM DUAL`）と列順の実証に加え、**未対応形式に出会ったら黙って読み飛ばさず例外で止まる**ことを実証している。本体側にも「走査が空振りしていないこと」（既知呼び出し箇所の実在確認＋件数下限）を独立に置く。

**なぜ「実機裏取り」を required 化しないか**: `e2e-real-smoke` は JAR ビルド〜Testcontainers 不要の実サーバー起動〜seed 投入までを含む重量ワークフローで、ネットワーク・起動タイミング等に起因する flaky 要因を認可とは無関係に持ち込みうる。real E2E（Playwright）を CI スモーク必須対象から除外したのと同じ理由（[project_real_admin_e2e_excluded_from_ci_smoke]）で、**認可回帰の機械的ゲートは既に `*ScopeContractIT` が「Compile & Test」内で担っている**ため、二重に required 化する必要がない。実機裏取りは「契約テストのモック/DI 境界では見えない、実際の HTTP レイヤーでの認可漏れ」を低頻度で捕捉する補助網として非 required のまま維持する。

### 4.4 組織告知の一覧は宛先資格で絞る（一覧と本文の可否を一致） **【必須】**

宛先（チームを選ぶ／グループ）を指定した組織告知は、**宛先外の人の一覧にタイトルを出さない**。元コンテンツ（ブログ・掲示板）の可視性で本文プレビューが 404 になる行も一覧に出さない。組織告知を非メンバーにも返しうる一覧経路は、ロール由来の可視性だけでなく、本文プレビュー・既読と同じ資格判定（`OrgAnnouncementAudienceAccess`）の**直属資格 Qd**（組織の一覧・未読件数・組織 read-all は直属範囲のまま。マスター裁可 ALIC-1 D08）と、元コンテンツの F00 一括評価（`OrgAnnouncementFeedReadability`）を通す。宛先チームの委任資格 Qa でしか読めない告知は組織の一覧に加えない（チーム側の一覧に出る）。一覧に出たものはプレビューで必ず読める。判定を別実装にしない（二重化は将来のずれの元）。取得行をまとめて判定し、SQL 本数は件数に比例させない。判定は `@Transactional` を持たない取りまとめ役（`OrgAnnouncementFeedQueryService`）が tx の外で行い、`@Transactional` のクラス・メソッドから呼ばない（`AnnouncementDelegatedAccessGuardArchTest` F04）。一覧の続き（`nextCursor`）に読めない告知の実在 ID を出さない・任意の告知 ID から位置を復元させないため、カーソルはサーバが発行する継続トークン（Valkey に利用者×組織で結び付けて保存）にし、無効なトークンは理由を区別せず同一の 400 にする。詳細: F02.6 §4 組織スコープ・F01.2.1 §8.2。

**ダッシュボードのお知らせも元コンテンツの資格で絞る（CMP-261231-1620）**: チーム・組織ダッシュボードのお知らせは、元がブログ・掲示板の告知について本文プレビューと同じ判定（直属→委任の F00、元ブログの strict 課金）を通し、プレビューが 404 の告知は出さず、LOCKED は題名だけ（元の ID・抜粋・宛先の記録を返さない）にする。元ブログの課金の素通しは記事の所有スコープの ADMIN だけ（SYSTEM_ADMIN・DEPUTY_ADMIN・宛先チームの ADMIN は素通ししない）。組織の告知一覧も同じ入口で、元の所有スコープがその組織と一致しない元（他組織・チームのブログ、個人ブログ、他スコープの掲示板）を指す告知は出さず（単件プレビューの assertScope と同じ）、元ブログ LOCKED の行は抜粋を返さない。合成の規則は `AnnouncementSourceReadability#compose` の 1 か所。限定: 対象は本文プレビューの対象種別（ブログ・掲示板）、開始前の告知の扱いは変えていない、プレビューとの一致は告知の所有スコープの slug と元ブログの記事の slug の両方があるデータについて成り立つ、5 件の上限で出ない告知もある。詳細: F02.8 §10.3「元コンテンツの資格」。

---

## 5. 本番移行チェックリスト（セキュリティ関連）

本番デプロイ時に必須の環境変数・確認項目。詳細は `docs/operations/PRODUCTION_DEPLOY_CHECKLIST.md` に統合する。

- [ ] `MANNSCHAFT_COOKIE_SECURE=true`（[02](02_cookie_and_session.md)）
- [ ] `MANNSCHAFT_JWT_SECRET` を 256bit 以上のランダム値に設定
- [ ] `MANNSCHAFT_ALLOWED_ORIGINS` を本番フロントオリジンに設定（ワイルドカード禁止）
- [ ] `MANNSCHAFT_ENCRYPTION_KEY` / `MANNSCHAFT_HMAC_KEY` / `JOB_QR_SIGNING_SECRET` を設定
- [ ] 認可既定値が `.authenticated()` で動作（webhook 3 系統 Stripe/LINE/incoming が無認証到達することを確認。SES は SQS 移行で HTTP 受け口なし）
- [ ] SES 通知 SQS: `SES_NOTIFICATION_QUEUE_NAME` を設定し、SES Identity/Configuration Set の Bounce/Complaint 通知先が SNS Topic に結線されていることを確認（F09.6 Phase 8a）
- [ ] CSP 違反がブラウザコンソールに出ないことを主要画面で確認
- [ ] HTTPS/HSTS が有効（アプリ層 or Cloudflare/LB 層、[03](03_security_headers_and_csp.md) §TLS）
- [ ] `MANNSCHAFT_TRUSTED_PROXIES` に LB のサブネットと Cloudflare の公開 IP 範囲を設定（IP 許可リストの送信元判定。[06](06_business_logic_and_abuse_prevention.md) §4.4.1）

---

## 6. シークレット管理ポリシー（現状記録）

全ての機密情報は **環境変数経由で注入** し、コード・リポジトリにハードコードしない。`application.yml` のデフォルト値は開発用ダミーのみ、`application-prod.yml` はデフォルト値を持たず未設定なら起動失敗（fail-fast）。

gitleaksは標準ルールを継承し、既知の非秘密値だけを限定除外する。正式恐竜素材の公開`assetKey`は承認原本16種・外見・段階・画風から生成したIDであり、実測448値を`generic-api-key`ルールの5つの完全一致生成物pathとANDで限定する。値の前後は`^...$`で固定し、他path・未列挙値・他rule・entropy閾値を変更しない。

素材未展開（sparse）の足軽worktreeでは、承認packの`manifest.json`をHEADから`git show`で取得して検査する（成功スキップはしない。sparse除外以外の欠落とCIでは失敗する。[worktree運用](../development/worktree_operations.md#足軽-worktree-の-sparse-checkout運用の入口)）。この境界は`frontend/scripts/verify-ranch-public-identity-gitleaks.mjs`に実gitleaks8.28.0・比較元commit・全履歴範囲・証拠pathを明示して再検査できる。専用TMPで新commit/別lineの高entropy疑似key・未列挙pathの同公開ID・別ruleの検知を確認し、値をredactしたmetadataのみ保存する。全体180秒上限で失敗を合格扱いせず、専用fixtureと生reportを所有確認して撤去する。

### `.gitignore` 除外（確認済み）
`.env` / `secrets.yml` / `credentials.yml` / `*.key` / `*.pem`

### 主なセキュリティ関連環境変数

| 変数 | 用途 | 本番必須 |
|---|---|---|
| `MANNSCHAFT_JWT_SECRET` | JWT 署名鍵（HMAC-SHA256, 256bit+） | ✅ |
| `MANNSCHAFT_COOKIE_SECURE` | Cookie の secure 属性（本番 true）※本 Phase で新設 | ✅ |
| `MANNSCHAFT_ENCRYPTION_KEY` | データ暗号化（AES-256-GCM） | ✅ |
| `MANNSCHAFT_HMAC_KEY` | 整合性 HMAC | ✅ |
| `MANNSCHAFT_ALLOWED_ORIGINS` | CORS 許可オリジン | ✅ |
| `MANNSCHAFT_R2_ACCESS_KEY` / `_SECRET_KEY` | R2 認証 | ✅ |
| `JOB_QR_SIGNING_SECRET` | チェックイン QR 署名（256bit+） | ✅ |
| `MANNSCHAFT_AD_UNSUBSCRIBE_SECRET` / `_AD_OPEN_PIXEL_SECRET` | 広告 unsubscribe/開封ピクセル署名 | ✅ |
| `INTERNAL_LOG_TOKEN` | `/api/internal/ssr-logs` 内部認証 | ✅ |
| `MANNSCHAFT_*_CLIENT_SECRET`（Google/LINE/Apple） | OAuth | OAuth 利用時 |

> 鍵ローテーション手順は機能別ドキュメントを参照（例: `docs/operations/weather_api_key_rotation.md`）。JWT 秘密鍵のローテーションは全 access_token 失効を伴うため計画的に行う。

---

## 7. 今後の拡張（スコープ外・意思決定済み）

本 Phase（Security Hardening Phase 1）では下記を意図的にスコープ外とした。いずれも「未決の設計課題」ではなく「次フェーズへ送ると決定した拡張」である。

- **script-src の `'unsafe-inline'` 完全排除（nonce 化完了）** — PrimeVue の対応状況に依存。[03](03_security_headers_and_csp.md) §4 ロードマップ Phase 2
- **refresh_token の Cookie 発行一元化** — F01.1 デュアルモード設計との整合確認後。[02](02_cookie_and_session.md) §6
- **Argon2id 移行 / Subresource Integrity (SRI) / CSP reportUri 収集** — 将来の認証・配信基盤改修時に評価

---

## 8. 実装待機（本番前必須・優先対応項目）

セキュリティ精査（2026-06-02）で判明した未実装・未解消の重大ギャップ。本番稼働前に全て対処すること。

| ID | 内容 | 深刻度 | 設計書 | 状態 |
|---|---|---|---|---|
| C-1 | 認可基盤根治（Phase 1〜5）— JWT roles 固定・`@EnableMethodSecurity` 未有効・97 個の `@PreAuthorize` が no-op | **Critical** | [03](03_role_authority_model.md) | 🟢 **Phase 0〜5 根治済み（前哨修正 #1263＋点火 #1266・2026-06-02。ShiftPdf 負論理根治・統合テスト 11 シナリオ含む）**。残: Phase 6（性能最適化） |
| 🔴 C-2 | npm high 脆弱性 × 11 件未解消（serialize-javascript RCE 等）。CI は `continue-on-error: true` で通過中 | **Critical** | [04](04_dependency_and_supply_chain.md) | ⏳ 未着手（解消 PR を別途準備中） |
| C-3 | CSP 違反レポート受信エンドポイント未実装（`POST /api/v1/security/csp-reports`）— CSP を設定しても違反を検知できない | **High** | [03 CSP](03_security_headers_and_csp.md) | 🟢 **実装済み（#1274・`CspReportController` + SecurityConfig permitAll）**。違反の可視化（F12.5 連携）は別途 |

> ※C-1 の裏取り根拠: `SecurityConfig.java` に `@EnableMethodSecurity(prePostEnabled = true)` が付与済みであることを grep で確認（2026-06-12）。また `git log --oneline --grep="#1266"` で `feat(authz): @EnableMethodSecurity 有効化 — 認可基盤根治 Phase 3 点火 (#1266)` コミットを確認。

---

## 9. 変更履歴

| 日付 | 変更 |
|---|---|
| 2026-08-13 | **権限カタログ規約の明文化**: §4.3「権限名（Permission）はカタログ登録を伴わせる」を新設。権限名の正本が Flyway の `INSERT INTO permissions` のみで Java 側に型が無いこと、`checkPermission` と `checkAdminOrHasPermission` でカタログ未登録時の壊れ方が異なること、`role_permissions.is_default` の意味が経路によって違うため TEAM 権限を DEPUTY_ADMIN へ天井登録してはならないこと、通常の統合テストでは構造的に検出できないことを明記。既知の未登録権限 2 件を別戦役として記録。 |
| 2026-07-30 | **認可番人の監査済マーカー整備**: §4.2「認可番人の『監査済マーカー』4 種」を新設。自己スコープ EP 専用マーカー `@SelfScopedEndpoint`（メソッド専用・根拠必須・**契約テストの実在を番人 `SelfScopedEndpointMarkerGuardTest` が機械的に要求**・免除リストなし）を追加し、`@AuthorizedInService` からの転用を禁止。4 マーカーの主張・付与対象・必須条件を表で明示。 |
| 2026-07-17 | **認可根治戦役 Wave4**: §4.1「認可回帰テストの層構造」を新設。一次防御（`*ScopeContractIT` 38個＋ArchUnit・required）と実機裏取り（`e2e-real-smoke` 認可スモーク・非required）の二層構造と、実機裏取りをrequired化しない理由を明記。`backend/scripts/smoke-check.sh` に非メンバー403/未認証401の実機スモーク追加、`seed-e2e-data.js` に非メンバー専用 `e2e-outsider` アカウントを追加。 |
| 2026-06-12 | **ステータス追従**: 認可基盤根治 Phase 1〜3 完了（#1266・2026-06-02 点火）・レートリミット Valkey 化 全 18 フィルタ完了（#1470/1471/1472・2026-06-12）を反映。OWASP A01/A04 の未着手警告を根治済みに更新。文書一覧の 03 ステータス更新。§8 実装待機テーブルに「状態」列を追加し C-1 を根治済みに更新。実機コード裏取りにより ShiftPdf 負論理(#1263)・統合テスト 11 シナリオ(#1266)・CSP レポート受信 EP(#1274 `CspReportController`)も完了済みと確認し、C-1 の残課題が Phase 6（性能最適化）のみであること・C-3 実装済みを反映。 |
| 2026-06-02 | セキュリティ精査ギャップ反映。文書一覧に 06〜09 を追加。OWASP A01 に未着手警告・A04 にビジネスロジック設計書参照を追加。§8「実装待機」セクションを新設（C-1/C-2/C-3 の 3 件を明示）。 |
| 2026-05-26 | 新規作成（Security Hardening Phase 1）。横断セキュリティ設計を集約 |
| 2026-05-30 | [03 ロール・権限モデル](03_role_authority_model.md) を新設（認可基盤完全根治）。文書一覧・OWASP A01・原則 2（多層防御）に参照を追加 |
| 2026-06-02 | 文書一覧に 06〜09（ビジネスロジック攻撃防止・ファイルストレージセキュリティ・インシデント対応・キー管理）を追加。既存 01〜03 の説明文を更新（WebSocket 二層認証・Valkey Fail-Open・Phase 6 性能最適化反映） |
