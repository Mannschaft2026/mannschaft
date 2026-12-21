# 認可の入口の番人 G2・G3（CMP-261216-0851）

## 目的

認可の入口が Controller ごとにばらばらで、次の 2 つが種別の取り違え・slug の誤解決による越境の温床になっている。
入口の一本化は次の戦役で行う。本書の番人は、**これ以上増やさないための歯止め**として現状を凍結し、新規追加を赤にする。

| 番人 | 禁じること | テスト | 凍結一覧 |
|---|---|---|---|
| G2 | スコープ種別を `String` で受け取る Controller ハンドラ | `ControllerScopeTypeStringFreezeTest` | `backend/src/test/resources/authz_entry_guard/g2_scope_type_string_params.txt` |
| G3 | Controller での slug／スコープIDの手動解決 | `ControllerScopeResolutionFreezeTest` | `backend/src/test/resources/authz_entry_guard/g3_controller_scope_resolution_calls.txt` |

走査ロジックは `AuthzEntryGuardScanning`（`backend/src/test/java/com/mannschaft/app/common/architecture/`）に分離してあり、
合成の Controller（`fixtures/authzentry/`）で `AuthzEntryGuardScanningLogicTest` が陽性・陰性を確かめる。

## 検出条件

対象は先行リリースの範囲内（`docs/features/early_release/scope-in.txt` のパッケージ行と、`/` を含む Controller 単位の例外）の最上位 `@RestController`。

- **G2**: `@RequestMapping`（`@GetMapping` 等を含む）付きメソッドの引数が `String` 型で `@RequestParam` / `@PathVariable` 付き、かつ
  リクエスト名（注釈の `name`/`value`、無ければ引数名）を小文字化し `_` `-` を除いたものが `scopetype` / `scopekind` / `scope`。
  `scope` は `@RequestParam`（例: `IcalController` の `?scope=team|organization|personal`）も `@PathVariable`
  （`/{scope}/{scopeId}` 形。`property`・`repairplan`・`moderation/person`）も種別そのものを受けるため対象に含める。
  ただし `scope` という名前でも種別でないものは、実コードを 1 件ずつ確かめて `AuthzEntryGuardScanning.NOT_SCOPE_TYPE` へ理由つきで除く
  （現在 `OrganizationController#getAllMembers` の 1 件のみ。`scope` は既定 `INDIVIDUAL`／カスケード通知の名簿範囲の指定で、種別ではなかった）。
  `type` 単独や `sortType` は種別一般で、スコープ種別とは限らないため対象外。
- **G3**: 上記 Controller のコード（内部クラス・ラムダを含む）が、`AuthzEntryGuardScanning.RESOLVERS` のメソッドを直接呼ぶ。
  メソッド呼び出し（`teamService.resolveTeamId(s)`）に加え、メソッド参照（`teamService::resolveTeamId`）も検出する。
  現在の一覧: `TeamService#resolveTeamId` / `#resolveTeamIdForRestore`、`OrganizationService#resolveOrgId` / `#resolveOrgIdForRestore`、
  `BulletinScopeIdResolver#resolve` / `#resolveGlobal`、`TimelineScopeIdResolver#resolve`、`DashboardWidgetService#resolveScopeId`、
  `BillingTenantOrganizationResolver#resolveForCreate` / `#resolveForSystemAdmin`。呼び出し先は呼び出しの宣言型（バイトコード上の所有クラス）で照合する。

凍結一覧の 1 行は `最上位クラスのFQCN#メソッド名(引数型FQCN,…)`（内部クラスは `内部名.メソッド名(…)`）。引数型を含めるので、既存行と同名で引数の違う
オーバーロードの新規違反は別行として赤になる。行番号は使わない。ラムダ内の呼び出しは外側のメソッドとして数えるが、ラムダの合成メソッドから外側の
引数型は復元できないため、同名の宣言が 1 つだけならそのシグネチャ、オーバーロードがあるときは `メソッド名(…)` になる。

## 赤になる場合と直し方

- **一覧に無い違反（新規追加）**: 一覧へ足してはならない。G2 は種別を enum の型付き引数にするか、スコープを `teams/{id}`・`organizations/{id}`
  のパス変数にする。G3 は `@PathVariable Long` で受けて `config/ScopeSlugIdConverter`（`OrgScopeId` / `TeamScopeId` 変換器）に解決させる。
- **一覧にあって実在しない行（消し忘れ）**: 直した、またはメソッドを改名・削除したので、その行を一覧から消す。

## 一覧の更新手順

1. 違反を直したら、該当行を一覧から**消す**（増やす更新は認めない）。
2. 解決メソッドを新設・改名したときだけ `AuthzEntryGuardScanning.RESOLVERS` を更新する（番人の対象を広げる変更。新たに見つかる既存の呼び出しは、レビュー承認のうえ一覧へ追加する）。
3. 初期生成・全面再生成（通常は不要）: `AUTHZ_ENTRY_GUARD_REGENERATE=1 backend/scripts/gradle-turnstile.sh ./gradlew archTest --tests '*ControllerScope*FreezeTest'`。
4. 検証: `backend/scripts/gradle-turnstile.sh ./gradlew archTest --tests '*ControllerScopeTypeStringFreezeTest' --tests '*ControllerScopeResolutionFreezeTest' --tests '*AuthzEntryGuardScanningLogicTest'`

ArchUnit の凍結ストア（`backend/src/test/resources/archunit_store`）は使わない（並行マージ・`--tests` 絞り込みでの汚染を避けるため。手本は `ScopeContentAccessGateCoverageTest`）。

## 走査範囲の正本が変わったとき

走査範囲は `docs/features/early_release/scope-in.txt` に依存する。範囲にパッケージを足すと、そのパッケージの既存違反が新たに対象になり赤になる。
このファイルの変更で CI が飛ばされないよう、`.github/workflows/backend-ci.yml` の backend 変更判定と、Gradle の `archTest` の入力（`backend/build.gradle.kts`）に載せてある。
範囲を広げるときは、新たに出た違反を凍結一覧へ**レビューのうえ**追加する（`AUTHZ_ENTRY_GUARD_REGENERATE=1` で再生成して差分を確かめる）。

## 対象外

- `config/ScopeSlugIdConverter` 等の Spring 変換器による自動変換（Controller のコードに現れない）。
- 先行リリースの範囲外パッケージの Controller。
- `@RestController` でないクラス、`@RequestMapping` 系の無い補助メソッド。
- ID → slug の逆引き（`resolveSlug` 等）、表示名の解決（`NameResolverService`）。
- Service 層・Filter 層での解決（本番人は Controller の入口だけを見る）。
