# F00: ContentVisibilityResolver 共通基盤

> **ステータス**: 🟢 **設計完了**（v1.1 — 第 1 回・第 2 回精査全件反映、マスター裁可済 / 2026-06-05 `_AND_ABOVE` 統一の**目標仕様**確定。コードは後続 wave で追従）／🟢 §20 チーム公開範囲によるコンテンツ閲覧上限 設計完了（CMP-261124-0159）
> **最終更新**: 2026-06-05
> **マスター裁可済**: §17 Q1 確定（未認証ユーザーは PUBLIC のみ閲覧可、それ以外は fail-closed）
> **モジュール種別**: 横断基盤（権限管理・共通部品）
> **対象パッケージ**: `com.mannschaft.app.common.visibility`
> **関連機能**:
> - F09.8.1 コルクボード・ピン止めダッシュボード（直近のクライアント、§5.2 が本基盤前提）
> - F02.2.1 ダッシュボード・ウィジェット可視性制御（先例 Resolver パターン）
> - F01.7 カスタム公開範囲テンプレート（既存 `VisibilityTemplateEvaluator` を本基盤に統合）
> - F01.2 チーム・組織・ロール（`AccessControlService` の責務範囲）

---

## 目次

1. [目的と現状の負債](#1-目的と現状の負債)
2. [設計目標](#2-設計目標)
3. [スコープ](#3-スコープ)
4. [アーキテクチャ](#4-アーキテクチャ)
5. [StandardVisibility と既存 enum の対応](#5-standardvisibility-と既存-enum-の対応)
6. [ReferenceType と Resolver の対応](#6-referencetype-と-resolver-の対応)
7. [API 設計](#7-api-設計)
8. [パッケージ・クラス構成](#8-パッケージクラス構成)
9. [キャッシング戦略](#9-キャッシング戦略)
10. [既存 AccessControlService / VisibilityTemplateEvaluator との統合](#10-既存-accesscontrolservice--visibilitytemplateevaluator-との統合)
11. [セキュリティ考慮事項](#11-セキュリティ考慮事項)
12. [段階的移行計画](#12-段階的移行計画)
13. [テスト戦略](#13-テスト戦略)
14. [パフォーマンス目標と検証](#14-パフォーマンス目標と検証)
15. [設計判断ログ](#15-設計判断ログ)
16. [見送り事項 (Out of Scope)](#16-見送り事項-out-of-scope)
17. [未解決問題 (Open Questions)](#17-未解決問題-open-questions)
18. [精査履歴](#18-精査履歴)
19. [関連ファイル一覧](#19-関連ファイル一覧)

---

## 1. 目的と現状の負債

### 1.1 目的

「ユーザー X はコンテンツ Y を閲覧できるか?」という判定ロジックを **単一の共通基盤** に集約し、以下を実現する:

- **横断的な利用**: コルクボード・通知・検索・ダッシュボード等、複数機能を跨ぐ参照解決で type ごとの権限判定を一括実行できる
- **N+1 防止**: `Set<Long> filterAccessible(refType, ids, userId)` のバッチ判定 API を提供
- **セキュリティ漏れの根絶**: 「Mention 配信に visibility チェックなし」のようなチェック忘れを設計レベルで防ぐ
- **保守性**: 共通の `StandardVisibility` 概念で各機能の判定ロジックを統一し、コピペ実装を撤廃

### 1.2 現状の技術的負債（実測値）

2026-05-04 時点の偵察結果:

| 指標 | 実測値 | 出典 |
|---|---|---|
| Visibility 系 enum の総数 | **20** (19 enum + 1 Record) | `grep -r "Visibility" backend/src/main/java/com/mannschaft/app/` |
| 完全に同値セットの enum グループ | **2 グループ** | グループA: `{PUBLIC, MEMBERS_ONLY}` 系 4 個 / グループB: `{HIDDEN, CREATOR_AND_ADMIN, ALL_MEMBERS}` 系 2 個 |
| `AccessControlService` を経由しない可視性判定 | **8+ モジュール** (~60%) | activity / cms / event / contact / gallery / survey / matching / member 等 |
| `if (visibility == X)` の散在ファイル数 | **20+** | TeamExtendedProfileService と OrganizationExtendedProfileService がほぼ同一実装 |
| visibility チェック未実装の Service | **5** | Gallery / Survey / Schedule / Recruitment(Phase2 留保) / Matching |

### 1.3 重複している判定パターンの代表例

```java
// TeamExtendedProfileService.java:76（同パターンが Organization 側にコピペ存在）
if (team.getVisibility() == TeamEntity.Visibility.PRIVATE && !isMember) {
    throw new BusinessException(TeamErrorCode.TEAM_048);
}
```

このパターンが約 6 モジュールに散在し、引数も判定基準も微妙に異なる。

### 1.4 セキュリティ上の懸念

偵察で判明した可視性チェックの**漏れ疑い箇所**:

| 箇所 | リスク | 影響度 |
|---|---|---|
| `NotificationDispatchService` Mention 配信 | PRIVATE コンテンツに @mention されたユーザーが通知文経由で本文を覗ける | 高 |
| `CirculationDocumentService.distribute()` | スコープ外メンバーへの誤配信 | 中 |
| `Gallery.listAlbums()` | visibility パラメータを受け取るが未使用 | 中 |
| `Survey` 結果一覧 | ResultsVisibility 設定はあるが Service が読まない | 中 |
| `Schedule` 一覧 | visibility フィルタ自体が無い → **2026-05-29 根治済み**（下記）| 中 |

本基盤の導入により、Mention / 通知配信は **必ず ContentVisibilityChecker.filterAccessible() を経由する** よう規約化する（§11）。

> **スケジュール一覧/カレンダー読み取りへの filterAccessible 適用（2026-05-29 根治）**:
> スケジュール単体取得（`ScheduleService.getScheduleWithAccessCheck` → `assertCanView(SCHEDULE, id, userId)`）は可視性を強制していたが、
> 一覧・カレンダー系の読み取りが `assertCanView` をバイパスしており、`minViewRole=ADMIN_ONLY` や
> `visibility=CUSTOM_TEMPLATE` のチーム/組織予定が一覧では表示されてしまう系統的な認可漏れがあった。
> 以下 4 経路で、取得したチーム/組織スケジュールの ID 群を
> `ContentVisibilityChecker.filterAccessible(ReferenceType.SCHEDULE, ids, userId)` に通し、
> 戻り Set に含まれる ID の予定だけを残すよう修正した（バッチ判定で N+1 を回避、fail-closed 準拠）:
> - `DashboardController.getUpcomingEvents`（今週の予定）
> - `ScheduleQueryService.getMyCalendar`（マイカレンダー横断）
> - `ScheduleQueryService.listTeamSchedules` / `listOrgSchedules`（チーム/組織一覧。Controller から閲覧者 userId を引き回し）
>
> 個人（PERSONAL）スケジュールは所有者本人の `userId` で取得しており本人のみ取得される設計のため、フィルタ対象外とした。
> SystemAdmin の全件可視（旧 §15 D-13）は戦役 Z-A PR4 で撤去した。運営アカウントも一般利用者と同じく所属・ロールだけで判定される。

---

## 2. 設計目標

### 2.1 機能目標

- **F-1**: 任意の `(referenceType, contentId, userId)` 組について、O(1) 単発判定 API を提供
- **F-2**: 任意の `(referenceType, [contentId...], userId)` についてバッチ判定 API を提供（SQL 数 ≦ 2 を保証）
- **F-3**: 複数 referenceType を一括判定する `filterAccessibleByType()` を提供（コルクボード等のミックス参照向け）
- **F-4**: 新規 referenceType の追加が **既存コードに触らず Strategy 追加のみで完結** すること
- **F-5**: 未対応 referenceType に対するフォールバック動作を統一（`is_accessible=false` で返す、例外スローしない）

### 2.2 非機能目標

- **NF-1 性能**: コルクボード 1 ボード（≦ 50 ピン）の `filterAccessibleByType()` で **p95 ≦ 100ms / SQL 数 ≦ 8**
- **NF-2 後方互換**: 既存 `AccessControlService` の API は一切変更しない（追加のみ）。既存 Service の挙動は変えない
- **NF-3 拡張性**: Strategy パターンで新 referenceType を追加する手順が ≦ 30 行のコード追加で完結
- **NF-4 テスト容易性**: 個別 Resolver は SUT 単体で完結（他モジュールの Service をモックせず Repository のみモック）
- **NF-5 観測性**: 判定漏れ・キャッシュヒット率・遅延を Micrometer メトリクスで可視化

### 2.3 非目標（後続フェーズで扱う）

- 全 20 個の visibility enum を `StandardVisibility` 1 つに完全統一すること（Phase E で段階対応）
- 個別機能 Service を全部削除して Resolver 経由のみにすること（既存パスは保持）
- ロール・権限定義そのものの再設計（`AccessControlService` / `RoleService` の責務維持）

---

## 3. スコープ

### 3.1 含むもの

- 共通基盤クラス群（`ContentVisibilityResolver<V>` 抽象、`ContentVisibilityChecker` ファサード、`StandardVisibility` enum、`ReferenceType` enum、`VisibilityDecision` 値オブジェクト）
- 既存 visibility enum → StandardVisibility への Mapper クラス群（20 個分の対応表）
- 個別機能向け Resolver 実装（Phase B〜D で段階的に）
- 単体テスト・統合テスト・性能テストの規約とテンプレート
- 通知配信・Mention 配信での Resolver 必須利用ガイドライン
- 移行ガイド（既存 Service を Resolver に切り替える手順書）

### 3.2 含まないもの (Out of Scope)

§16 参照。主に以下:

- 個別機能の visibility 値追加（例: CMS に新値を増やす）
- Visibility enum 自体の DB 保存形式変更（VARCHAR(30) のまま）
- フロントエンドの可視性 UI 統一（次フェーズ）

### 3.3 対象 reference_type の確定リスト

F09.8.1 §4.3 の 11 種を起点に、本基盤としては以下 17 種を Phase B〜D で順次サポート:

| # | ReferenceType | 既存 enum | visibility 戦略 | 担当 Phase |
|---|---|---|---|---|
| 1 | `BLOG_POST` | `cms.Visibility` | 既存enum | B |
| 2 | `EVENT` | `event.entity.EventVisibility` | 既存enum | B |
| 3 | `ACTIVITY_RESULT` | `activity.ActivityVisibility` | 既存enum | B |
| 4 | `SCHEDULE` | `schedule.ScheduleVisibility` | 既存enum | B |
| 5 | `TIMELINE_POST` | (visibility 概念なし、所属で判定) | 所属固定 | B |
| 6 | `CHAT_MESSAGE` | (visibility 概念なし、チャネル所属で判定) | 所属固定 | B |
| 7 | `BULLETIN_THREAD` | (visibility 概念なし、所属で判定) | 所属固定 (SCOPE_AFFILIATED 固定) | C |
| 8 | `TOURNAMENT` | `tournament.TournamentVisibility` | 既存enum | C |
| 9 | `RECRUITMENT_LISTING` | `recruitment.RecruitmentVisibility` | 既存enum | C |
| 10 | `JOB_POSTING` | `jobmatching.enums.VisibilityScope` | 既存enum | C |
| 11 | `SURVEY` | `survey.ResultsVisibility` | 既存enum (CUSTOM 多) | C |
| 12 | `CIRCULATION_DOCUMENT` | (visibility 概念なし、`circulation_recipients` ACL で判定) | ACL固定 (CUSTOM + recipients) | C |
| 13 | `COMMENT` | (親コンテンツの可視性に従属) | 親従属 (Phase C は CirculationComment 限定) | C |
| 14 | `PHOTO_ALBUM` | `gallery.AlbumVisibility` | 既存enum | D |
| 15 | `FILE_ATTACHMENT` | (添付元コンテンツの可視性に従属) | 親従属 | D |
| 16 | `TEAM` | `TeamEntity.Visibility` | 既存enum | D（**F19.1 で Phase D から繰り上げ実装**）|
| 17 | `ORGANIZATION` | `OrganizationEntity.Visibility` | 既存enum | D（**F19.1 で Phase D から繰り上げ実装**）|

> **F03.17 連携追記（2026-08-06）**: `SCHEDULE_KEEP`（キープ＝日付未定の予定）を追加した。`schedule_keeps` は UUIDv7 主キーのため `idKind()` は `UUID_V7` であり、`ScheduleKeepVisibilityResolver`（`com.mannschaft.app.schedule.visibility`）が UUID 経路（`canViewUuid` / `filterAccessibleUuid`）を実装する。**visibility 戦略は「スコープ固定」**: キープは可視性設定列を持たず、チーム／組織スコープでは常に `MEMBERS_AND_ABOVE`（応援者・ゲストを除外。`EventVisibilityMapper` の締め直しと同じ判断）、個人スコープでは `PRIVATE`（所有者本人のみ）で評価する。**本 referenceType はコルクボード（引用・埋め込み）の対象外**であり、`corkboard_cards.reference_id_uuid` を使う用途を持たない。詳細: `F03.17_schedule_keep.md` §4.6。

> **F03.16 連携追記（2026-08-11）**: `SCHEDULE_COMMENT`（予定コメントスレッド）を追加した。`schedule_comments` は UUIDv7 主キーのため `idKind()` は `UUID_V7` であり、`ScheduleCommentVisibilityResolver`（`com.mannschaft.app.schedule.visibility`）が UUID 経路（`canViewUuid` / `filterAccessibleUuid`）を実装する。**visibility 戦略は「親従属」**: コメントは可視性列を一切持たず、判定は `contentVisibilityChecker.canView(ReferenceType.SCHEDULE, scheduleId, viewerUserId)` **単体**へ完全委譲する（CMP-017b 着地により `canView` が `min_view_role` 閾値まで内部で評価するため、コメント側で閾値の写像を書くと二重化して漏洩源になる。F03.16 §4.5.0 マスター御裁可）。**既存の `COMMENT`（No.13）を流用しない**のは、同値を `CirculationCommentVisibilityResolver` が専有しており、同じ値を 2 つの Resolver が返すとディスパッチ表の解決が一意に定まらないためである（加えて `COMMENT` は BIGINT 主キーで型も異なる）。バッチ判定は「コメント射影 1 SQL → 重複排除した親 `scheduleId` へ `filterAccessible` 1 回」の 2 段で行い、コメント 1 件ずつ `canView` を呼ばない。**本 referenceType はコルクボード（引用・埋め込み）の対象外**であり、`corkboard_cards.reference_id_uuid` を使う用途を持たない。詳細: `F03.16_schedule_comment_thread.md` §4.5。

> **F19.1 連携追記（2026-05-18）**: `TEAM` / `ORGANIZATION` Resolver は F19.1 公開チーム・組織ページ機能で本基盤の Phase D を待たず繰り上げ実装される。`PublicTeamVisibilityResolver` / `PublicOrganizationVisibilityResolver` として `com.mannschaft.app.publicview` に配置される。詳細: `F19.1_public_pages_identity_disclosure.md` §7.2。

**visibility 戦略の凡例**:
- **既存enum**: 機能側に visibility カラムあり、Mapper 経由で StandardVisibility に正規化
- **所属固定**: 機能側に visibility 概念がない（Phase 1 では実質 SCOPE_AFFILIATED 固定＝直接所属者全員）。将来機能拡張で visibility を追加するときは別軍議で機能仕様策定が必要
- **ACL固定**: 配信先テーブル（`circulation_recipients` 等）に直接 user_id を持つタイプ。Resolver 内でその ACL テーブルを参照
- **親従属**: 親コンテンツの可視性に従う（COMMENT は対象 BlogPost / Event 等の visibility を継承）。Resolver 内で親 type の `ContentVisibilityChecker.canView()` を呼ぶ（§D-16 循環参照対策）

**Phase C 対象機能の補足**:

- **`BULLETIN_THREAD`**: visibility 概念なし。`toStandard` は常に `SCOPE_AFFILIATED`（直接所属者全員）を返す最小実装。`scopeType/scopeId` 取得 + AbstractContentVisibilityResolver 標準フローで判定。Phase C では UI/DDL 追加なし、Phase 2 以降で visibility 概念追加時に別軍議。
- **`CIRCULATION_DOCUMENT`**: visibility 概念なし。`toStandard` は `CUSTOM` を返し、`evaluateCustom` で `circulation_recipients` テーブルに `(document_id, user_id)` レコードがあるかを判定する **ACL 固定戦略**。
  - 採用案: **案 A（recipients のみ）**。`circulation_recipients` に viewerUserId が登録されていれば可視。親 ORG/TEAM 所属チェックは **行わない**（recipients に登録された時点で配信対象として確定済の前提）。
  - SystemAdmin 高速パス（D-13）は撤去済み（戦役 Z-A PR4）。
  - Projection には `scopeType/scopeId` を載せて将来拡張に備える。recipients は別 SQL で都度取得する（バルク N+1 回避は `MembershipBatchQueryService` 拡張で後日対応＝**Phase C スコープ外**、Phase D 以降の課題）。
- **`COMMENT`**: Phase C は **CirculationComment 限定**で実装する（CirculationDocument の comment ACL ＝親文書の recipients に従属）。既存の他 Comment 実体（ActivityComment / IncidentComment / TodoComment / WorkflowRequestComment / ProxyVoteMotionComment / SharedFileComment）は **Phase C スコープ外**。汎用化は Phase D 以降の親 Resolver 整備（PHOTO_ALBUM / FILE_ATTACHMENT 等）と一括で別軍議。

**Phase 2 予約**（Phase 1 では fail-closed、ReferenceType enum には先行定義する）:
- `PERSONAL_TIMETABLE` — F03.15 個人時間割が Mention 配信されるユースケース対応
- `FOLLOW_LIST` — フォロー一覧自体を corkboard カードとして引用するユースケース対応
- `SUCCESSION_PRE_REGISTRATION` — **F09.15 区分所有者承継支援の事前登録**（2026-05-12 追加）。状態遷移ベース可視性 Resolver の初例。
  - `seal_status` enum（`SEALED` / `UNSEAL_REQUESTED` / `UNSEALED` / `RE_SEALED`）に基づき可視性を変化させる
  - `SEALED` / `RE_SEALED`: 本人のみ（`SCOPE_AFFILIATED` 相当だが本人限定）
  - `UNSEAL_REQUESTED`: 本人 + 申請者 + 一次承認者
  - `UNSEALED`: 本人 + 申請者 + 一次承認者 + 二次承認者 + ADMIN（72h TTL 適用）
  - `toStandard` は `CUSTOM` を返し、`evaluateCustom` で上記分岐を実装する
  - UUIDv7 主キー対応のため後述「§3.4 UUIDv7 reference_id 対応」の `reference_id_uuid BINARY(16)` 並列カラムを使用する

### 3.4 UUIDv7 reference_id 対応（2026-05-12 追記・F09.15 / F09.16 対応）

CLAUDE.md 原則 6（2026-05-11 改訂）により、F09.15 / F09.16 等の新規テーブルは **UUIDv7 主キー（BINARY(16)）** で設計される。一方、本基盤の既存 `reference_id` カラムは `BIGINT UNSIGNED` であり、UUIDv7 を直接受けられない。

**採用方針: F00-A 案 — 並列カラム追加**

本基盤の `content_visibility` 等の関連テーブルに `reference_id_uuid BINARY(16) NULL` 並列カラムを追加し、`reference_type` ごとにどちらのカラムを使うかを規約化する。

```sql
ALTER TABLE <related_table>
  ADD COLUMN reference_id_uuid BINARY(16) NULL,
  ADD INDEX idx_<table>_ref_uuid (reference_type, reference_id_uuid);
```

**運用規約（§5.1.4 CUSTOM 値運用規約 への追補）**:
- UUIDv7 主キーを持つ reference_type は **必ず `reference_id_uuid` を使う**（`reference_id` は NULL）
- BIGINT 主キーを持つ reference_type は **従来どおり `reference_id` を使う**（`reference_id_uuid` は NULL）
- いずれか一方が必ず NULL である CHECK 制約: `CHECK ((reference_id IS NULL) <> (reference_id_uuid IS NULL))`
- 初期対象: `SUCCESSION_PRE_REGISTRATION` reference_type が `reference_id_uuid` を使用する初例
- 将来 F09.15 / F09.16 以外で UUIDv7 reference を追加する場合も同並列カラムを流用する

**他案の比較・却下理由**:
- **F00-B（既存 reference_id を VARCHAR(36) に拡張）**: DDL マイグレーションが既存全レコード対象になり影響範囲が大きすぎる。インデックスサイズも増大
- **F00-C（F09.15 を F00 経由させない）**: F00 統一基盤の意義が薄れる。技術的負債化のリスク

**Resolver 実装側の対応**:
- `AbstractContentVisibilityResolver` は reference_id を `Object` 抽象で受け取る（Long または UUID）
- 各 Resolver の `evaluateCustom` 等は自身が担当する reference_type の主キー型を知っているため、内部キャストで吸収する

これらは v0.2 時点では Resolver 未実装のため `ContentVisibilityChecker.canView(...)` を呼ぶことを ArchUnit ルールで禁止する（§13.5）。

**S0 実装完了（2026-05-12 / V66.001）**:

F09.15/16 第二陣の前提整備として、本節の F00-A 案を以下のとおり実装した:

- **DDL (V66.001)**: `corkboard_cards` テーブルに `reference_id_uuid BINARY(16) NULL` を並列カラム追加。複合 INDEX `idx_cc_reference_uuid (reference_type, reference_id_uuid)` を新設。CHECK 制約 `chk_cc_reference_xor` で `reference_id` と `reference_id_uuid` の両方 NOT NULL を禁止（両方 NULL は許容 = 純メモ/URL/HEADING カード）
- **ReferenceType enum**: `SUCCESSION_PRE_REGISTRATION` / `SUCCESSION_COVENANTS` / `RESIDENT_ACTIVITY_SNAPSHOT` の 3 値を予約追加。`idKind()` メソッドで `BIGINT` / `UUID_V7` を判定可能
- **ContentVisibilityResolver IF**: `canViewUuid(UUID, Long)` / `filterAccessibleUuid(Collection<UUID>, Long)` / `decideUuid(UUID, Long)` のデフォルトメソッドを追加。デフォルト実装は `UnsupportedOperationException` で fail-fast し、各 Resolver は `idKind()` に応じて片方のみオーバーライドする。**Long 版と同名にしない別名にした理由**: Java のオーバーロード解決が `null` 引数や Mockito `any()` 呼び出しで曖昧になるのを避けるため
- **ContentVisibilityChecker ファサード**: `canViewUuid(ReferenceType, UUID, Long)` / `filterAccessibleUuid(...)` / `decideUuid(ReferenceType, UUID, Long)` を追加。経路不一致（BIGINT 系 type に UUID API、または UUID 系 type に BIGINT API）は fail-closed
- **CorkboardCardEntity**: `referenceIdUuid` フィールドを追加。`@AssertTrue` でアプリ層 XOR バリデーションを二重防御

S0 時点では SUCCESSION_* / RESIDENT_* の Resolver は未実装。S1 で `SUCCESSION_COVENANTS`、S2 で `SUCCESSION_PRE_REGISTRATION`、S3〜S4 で `RESIDENT_ACTIVITY_SNAPSHOT` を本登録する。

**意図的に対象外** とする visibility:
- `OnlineVisibility`（オンライン状態。コンテンツではなくユーザー属性）
- `OrganizationProfileVisibility`（フィールド別フラグの Record。設計が異質）
- `FollowListVisibility`（リスト全体の公開可否で個別エンティティ単位ではない）
- `PersonalTimetableVisibility`（FAMILY_SHARED は family_team メンバー判定で別経路）

これらは §16.2 で別建ての扱いを示す。

---

## 4. アーキテクチャ

### 4.1 全体図

```
┌─────────────────────────────────────────────────────────────────┐
│                  Caller (Controller / Service)                 │
│  例: CorkboardCardService, NotificationDispatchService          │
└──────────────────────────┬──────────────────────────────────────┘
                           │
                           ▼
┌─────────────────────────────────────────────────────────────────┐
│  ContentVisibilityChecker (Facade)        @Service             │
│  ─────────────────────────────────────────────                 │
│  + canView(refType, contentId, userId)         : boolean        │
│  + filterAccessible(refType, ids, userId)      : Set<Long>      │
│  + filterAccessibleByType(map, userId)         : Map<RT,Set>    │
│  + decide(refType, contentId, userId)          : VisibilityDecision │
└──────────────────────────┬──────────────────────────────────────┘
                           │ Map<ReferenceType, Resolver> でディスパッチ
                ┌──────────┼──────────┬──────────┬──────────┐
                ▼          ▼          ▼          ▼          ▼
       ┌──────────────┐ ┌──────────┐ ┌─────────┐ ┌─────────┐
       │ BlogPost     │ │ Event    │ │ Schedule│ │ ...     │
       │ VisibilityRe │ │ Visibili │ │ Visibili│ │         │
       │ solver       │ │ tyResolv │ │ tyResolv│ │         │
       │              │ │ er       │ │ er      │ │         │
       └──┬───────────┘ └─┬────────┘ └─┬───────┘ └─────────┘
          │               │            │
          └───────┬───────┴────────────┘
                  │ 各 Resolver は以下を組み合わせる
        ┌─────────┼─────────────┐
        ▼         ▼             ▼
┌───────────┐ ┌─────────────┐ ┌──────────────────────────┐
│ AccessCtrl│ │ Visibility  │ │ 機能固有 Repository       │
│ Service   │ │ TemplateEval│ │ (BlogPostRepository 等)  │
│ (既存)    │ │ uator (既存)│ │                          │
└───────────┘ └─────────────┘ └──────────────────────────┘
```

### 4.2 Strategy + Registry パターンの採用根拠

**選択肢の比較**:

| パターン | 利点 | 欠点 |
|---|---|---|
| (A) 単一巨大 if-else | シンプル | 機能追加で本体改修・モジュール境界破壊 |
| (B) `instanceof` チェーン | enum 不要 | 型階層に縛られる・テスト困難 |
| (C) **Strategy + Registry** | モジュール独立・追加容易・テスト独立 | 初期構築コスト |
| (D) Spring `ApplicationContext.getBean(...)` | 動的解決可能 | 名前解決ミスを実行時まで検出できない |

→ **(C) を採用**。Spring の `Map<ReferenceType, ContentVisibilityResolver<?>>` を `@Autowired` で組み立て可能（DI コンテナ標準機能）。

### 4.3 中核インターフェース定義

```java
package com.mannschaft.app.common.visibility;

/**
 * 個別 reference_type 用の可視性判定 Strategy。
 * 1 reference_type につき 1 つの実装クラスを置く。
 *
 * @param <V> 機能固有の visibility 型（StandardVisibility に正規化される前の値）
 */
public interface ContentVisibilityResolver<V> {

    /** この Resolver が担当する reference_type を返す。 */
    ReferenceType referenceType();

    /**
     * 単発判定。N+1 を避けるため、複数 ID の判定では batch を使うこと。
     */
    boolean canView(Long contentId, Long viewerUserId);

    /**
     * バッチ判定。実装は SQL 数 ≦ 2 で完結すべき
     * (1 回の SELECT で必要なメタデータを一括取得し、メモリ上で判定)。
     *
     * @return アクセス可能な contentId の Set。要素順は保証しない。
     */
    Set<Long> filterAccessible(Collection<Long> contentIds, Long viewerUserId);

    /**
     * 詳細判定理由を返すデバッグ・監査用 API（任意実装）。
     * デフォルト実装は canView の結果を VisibilityDecision にラップして返す。
     */
    default VisibilityDecision decide(Long contentId, Long viewerUserId) {
        boolean ok = canView(contentId, viewerUserId);
        return ok
            ? VisibilityDecision.allow(referenceType(), contentId)
            : VisibilityDecision.deny(referenceType(), contentId, DenyReason.UNSPECIFIED);
    }
}
```

### 4.4 ファサード `ContentVisibilityChecker`

```java
package com.mannschaft.app.common.visibility;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ContentVisibilityChecker {

    private final Map<ReferenceType, ContentVisibilityResolver<?>> resolverMap;
    private final MeterRegistry meterRegistry;

    /**
     * Spring が ContentVisibilityResolver の全 Bean を集めて Map<String, Bean> を渡す。
     * Constructor で referenceType() をキーに変換する。
     */
    public ContentVisibilityChecker(
            List<ContentVisibilityResolver<?>> resolvers,
            MeterRegistry meterRegistry) {
        this.resolverMap = resolvers.stream()
            .collect(Collectors.toUnmodifiableMap(
                ContentVisibilityResolver::referenceType,
                Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException(
                        "duplicate resolver for " + a.referenceType());
                }));
        this.meterRegistry = meterRegistry;
    }

    public boolean canView(ReferenceType type, Long contentId, Long userId) {
        Resolver<?> resolver = resolverMap.get(type);
        if (resolver == null) {
            // §11.2 フォールバック: 未対応 type は閲覧不可とみなす（fail-closed）
            recordUnsupported(type);
            return false;
        }
        return timed(type, "canView", () -> resolver.canView(contentId, userId));
    }

    public Set<Long> filterAccessible(
            ReferenceType type, Collection<Long> ids, Long userId) {
        Resolver<?> resolver = resolverMap.get(type);
        if (resolver == null) {
            recordUnsupported(type);
            return Set.of(); // fail-closed
        }
        return timed(type, "filterAccessible",
            () -> resolver.filterAccessible(ids, userId));
    }

    public Map<ReferenceType, Set<Long>> filterAccessibleByType(
            Map<ReferenceType, ? extends Collection<Long>> idsByType,
            Long userId) {
        Map<ReferenceType, Set<Long>> result = new EnumMap<>(ReferenceType.class);
        idsByType.forEach((type, ids) -> {
            result.put(type, filterAccessible(type, ids, userId));
        });
        return result;
    }

    /**
     * 未対応 type の記録。tag cardinality 爆発防止のため最大 100 種類で打ち切る。
     * 100 を超えた場合は tag を "OVERFLOW" に集約。
     * DB 由来の不明 type は別経路で WARN ログ + Slack 通知（VisibilityMetrics 側で処理）。
     */
    private void recordUnsupported(ReferenceType type) {
        // VisibilityMetrics.recordUnsupported(type) に委譲（cardinality 制御）
        log.debug("Unsupported referenceType={} caller={}",
            type, Thread.currentThread().getStackTrace()[3]);
        visibilityMetrics.recordUnsupported(type);
    }
}
```

**重要**: SystemAdmin 高速パスを **このファサードでは持たない**。理由は §15 D-13 参照。各 Resolver が `existingIds()` で実存確認した後に SystemAdmin 判定を行い、「実在する ID だけを返す」セマンティクスを保つ（IDOR 矛盾回避）。

### 4.5 個別 Resolver の典型実装

```java
@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogPostVisibilityResolver
        implements ContentVisibilityResolver<com.mannschaft.app.cms.Visibility> {

    private final BlogPostRepository blogPostRepository;
    private final AccessControlService accessControlService;
    private final VisibilityTemplateEvaluator templateEvaluator;

    @Override
    public ReferenceType referenceType() {
        return ReferenceType.BLOG_POST;
    }

    @Override
    public boolean canView(Long contentId, Long viewerUserId) {
        return filterAccessible(List.of(contentId), viewerUserId)
            .contains(contentId);
    }

    @Override
    public Set<Long> filterAccessible(
            Collection<Long> ids, Long viewerUserId) {
        if (ids.isEmpty()) return Set.of();

        // 1) 実存確認込みの一括取得（SQL 1 回）
        //    存在しない id は rows に含まれないので IDOR セマンティクス OK
        List<BlogPostVisibilityProjection> rows =
            blogPostRepository.findVisibilityProjectionsByIdIn(ids);
        if (rows.isEmpty()) return Set.of();

        // 2) status × visibility の合成 (§7.5)
        //    DELETED は誰も不可視。ARCHIVED は著者本人（PERSONAL か所属中）か DEPUTY_ADMIN 以上のみ（2026-11-27 マスター決定）
        //    DRAFT/SCHEDULED は author のみ可視
        boolean isSysAdmin = accessControlService.isSystemAdmin(viewerUserId);

        // 3) SCOPE_AFFILIATED/SUPPORTERS_AND_ABOVE/MEMBERS_AND_ABOVE/ORGANIZATION_WIDE 用に
        //    必要なスコープ集合を算出 → ロール情報を 1 SQL でバルク取得
        Set<ScopeKey> requiredScopes = collectMemberScopeKeys(rows);
        Set<ScopeKey> orgScopes = collectOrgScopeKeys(rows);

        UserScopeRoleSnapshot snapshot = membershipBatchService
            .snapshotForUser(viewerUserId, requiredScopes, orgScopes);
        // ↑ SQL 2-3 回で完結:
        //   ① user_roles WHERE user_id=? AND (team_id IN ... OR organization_id IN ...)
        //   ② teams WHERE id IN ... の親 organization_id JOIN（必要なら）
        //   ③ system_admin フラグ（既に snapshot に集約）

        // 4) 各 row を判定（DB アクセスなし、純メモリ）
        return rows.stream()
            .filter(row -> visibleByStatus(row, viewerUserId, isSysAdmin))
            .filter(row -> evaluate(row, viewerUserId, snapshot))
            .map(BlogPostVisibilityProjection::id)
            .collect(Collectors.toSet());
    }

    /** §7.5 status × visibility 合成のフィルタ */
    private boolean visibleByStatus(
            BlogPostVisibilityProjection row,
            Long viewerUserId, boolean isSysAdmin) {
        ContentStatus s = BlogPostStatusMapper.toStandard(row.status());
        return switch (s) {
            case DELETED -> false;                 // 誰でも不可視
            case ARCHIVED -> archivedVisible(row, viewerUserId); // 著者（所属中）か DEPUTY_ADMIN 以上
            case DRAFT, SCHEDULED ->
                Objects.equals(viewerUserId, row.authorUserId());
            case PUBLISHED -> true;                // visibility 評価へ進む
        };
    }

    /** §5 StandardVisibility 評価（DB アクセスなし、snapshot のみ参照） */
    private boolean evaluate(
            BlogPostVisibilityProjection row,
            Long viewerUserId,
            UserScopeRoleSnapshot snapshot) {
        if (snapshot.isSystemAdmin()) return true;

        StandardVisibility std = CmsVisibilityMapper.toStandard(row.visibility());
        ScopeKey scope = new ScopeKey(row.scopeType(), row.scopeId());
        return switch (std) {
            case PUBLIC -> true;
            case SCOPE_AFFILIATED -> snapshot.isMemberOf(scope);
            case SUPPORTERS_AND_ABOVE ->
                snapshot.hasRoleOrAbove(scope, "SUPPORTER");
            case MEMBERS_AND_ABOVE -> snapshot.hasRoleOrAbove(scope, "MEMBER");
            case DEPUTY_ADMINS_AND_ABOVE ->
                snapshot.hasRoleOrAbove(scope, "DEPUTY_ADMIN");
            case ADMINS_AND_ABOVE -> snapshot.hasRoleOrAbove(scope, "ADMIN");
            case ORGANIZATION_WIDE -> snapshot.isMemberOfParentOrg(scope);
            case PRIVATE -> Objects.equals(viewerUserId, row.authorUserId());
            case CUSTOM_TEMPLATE -> templateEvaluator.canView(
                viewerUserId, row.visibilityTemplateId(), row.authorUserId());
            // CMP-261008-1704: 個人記事（scope なし）のみ。作者本人は SPI を通さず可視、
            // それ以外は一括照会済みの読める作者集合で判定する（§4.6.1。正本は §4.6 の共通テンプレート）
            case FOLLOWERS_ONLY -> row.scopeType() == null && row.scopeId() == null
                && viewerUserId != null && row.authorUserId() != null
                && (viewerUserId.equals(row.authorUserId())
                    || followContext.readableAuthorIds().contains(row.authorUserId()));
            case CUSTOM -> false; // 機能側で個別 override
        };
    }
}
```

**重要ポイント**:
- `MembershipBatchQueryService.snapshotForUser()` を **新規共通基盤として §10.2 で追加** する。これにより複数 scope に跨る判定が SQL ≦ 3 回で完結する。
- SystemAdmin 判定は `snapshot` 構築時に 1 回引いて使い回す（ファサードでは事前判定しない、§15 D-13）。
- `snapshot` は `@RequestScope` ではなく Resolver 呼び出しごとのローカル値（再入可能性のため）。同 Tx 内でのメモ化は §9.3 `MembershipQueryCache` が補完する。

### 4.6 AbstractContentVisibilityResolver — Resolver 共通テンプレート

§4.5 のサンプルを 13 個コピペすると ~1300 行の重複が生まれる。これを避けるため、共通テンプレートメソッドパターンの抽象基底クラスを **Phase A 成果物として必ず実装する**:

```java
package com.mannschaft.app.common.visibility;

/**
 * Resolver 共通骨格。各機能側は loadProjections / toStandard / 任意の
 * evaluateCustom のみ実装する。
 *
 * @param <V> 機能固有 visibility 型
 * @param <P> Visibility Projection 型 (status, visibility, scopeId/Type, authorUserId 等を含む)
 */
@RequiredArgsConstructor
public abstract class AbstractContentVisibilityResolver<V extends Enum<V>, P extends VisibilityProjection>
        implements ContentVisibilityResolver<V> {

    protected final MembershipBatchQueryService membershipBatchQueryService;
    protected final VisibilityTemplateEvaluator templateEvaluator;
    protected final FollowBatchService followBatchService; // 任意（FOLLOWERS_ONLY 不使用なら null 可。個人記事の FOLLOWERS_ONLY を扱う Resolver は必須にする。§4.6.1）

    /** 機能側 Repository から実存 Projection を一括取得 (SQL 1) */
    protected abstract List<P> loadProjections(Collection<Long> ids);

    /** 機能側 Visibility 値を StandardVisibility に正規化 */
    protected abstract StandardVisibility toStandard(V visibility);

    /** 機能側 status を ContentStatus に正規化 (デフォルト: PUBLISHED 固定) */
    protected ContentStatus toContentStatus(P row) {
        return ContentStatus.PUBLISHED;
    }

    /**
     * StandardVisibility が CUSTOM のとき、または独自セマンティクスの値で
     * 機能ごとの個別判定が必要な場合のみオーバーライド。
     * デフォルトは fail-closed (false)。
     */
    protected boolean evaluateCustom(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        return false;
    }

    /** Phase 1 では呼ばれないが、将来コンテナ型 Resolver 用に提供 */
    protected ContentVisibilityChecker checker() { return null; }

    @Override
    public final boolean canView(Long contentId, Long viewerUserId) {
        return filterAccessible(List.of(contentId), viewerUserId).contains(contentId);
    }

    @Override
    public final Set<Long> filterAccessible(
            Collection<Long> ids, Long viewerUserId) {
        if (ids == null || ids.isEmpty()) return Set.of();

        // 1) 実存確認込み射影取得（SQL 1）
        List<P> rows = loadProjections(ids);
        if (rows.isEmpty()) return Set.of();

        // 2) 必要スコープを集計
        Set<ScopeKey> directScopes = collectDirectScopes(rows);
        Set<ScopeKey> orgWideScopes = collectOrgWideScopes(rows);

        // 3) snapshot 構築 (SQL 1-3)
        UserScopeRoleSnapshot snapshot = membershipBatchQueryService
            .snapshotForUser(viewerUserId, directScopes, orgWideScopes);

        // 4) 各 row の判定（DB アクセスなし、純メモリ）
        return rows.stream()
            .filter(row -> visibleByStatus(row, viewerUserId, snapshot))
            .filter(row -> visibleByVisibility(row, viewerUserId, snapshot))
            .map(VisibilityProjection::id)
            .collect(Collectors.toSet());
    }

    /** §7.5 status × visibility 合成のフィルタ */
    private boolean visibleByStatus(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        ContentStatus s = toContentStatus(row);
        return switch (s) {
            case DELETED -> false;
            // ARCHIVED: 著者本人（PERSONAL か、スコープに今も所属）またはスコープの DEPUTY_ADMIN 以上（2026-11-27 マスター決定）
            case ARCHIVED -> visibleArchived(row, viewerUserId, snapshot);
            case DRAFT, SCHEDULED -> Objects.equals(viewerUserId, row.authorUserId());
            case PUBLISHED -> true;
        };
    }

    /** §11.6 親 ORG 連鎖チェック付き visibility 判定 */
    private boolean visibleByVisibility(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        if (snapshot.isSystemAdmin()) return true;

        // §11.6 親 ORG 非アクティブなら即不可視
        ScopeKey scope = new ScopeKey(row.scopeType(), row.scopeId());
        if (snapshot.isParentOrgInactive(scope)) return false;

        StandardVisibility std = toStandard((V) row.visibility());
        return switch (std) {
            case PUBLIC -> true;
            case SCOPE_AFFILIATED -> snapshot.isMemberOf(scope);
            case SUPPORTERS_AND_ABOVE -> snapshot.hasRoleOrAbove(scope, "SUPPORTER");
            case MEMBERS_AND_ABOVE -> snapshot.hasRoleOrAbove(scope, "MEMBER");
            case DEPUTY_ADMINS_AND_ABOVE -> snapshot.hasRoleOrAbove(scope, "DEPUTY_ADMIN");
            case ADMINS_AND_ABOVE -> snapshot.hasRoleOrAbove(scope, "ADMIN");
            case ORGANIZATION_WIDE -> snapshot.isMemberOfParentOrg(scope);
            case PRIVATE -> Objects.equals(viewerUserId, row.authorUserId());
            case CUSTOM_TEMPLATE -> templateEvaluator.canView(
                viewerUserId, row.visibilityTemplateId(), row.authorUserId());
            // CMP-261008-1704: 個人記事（scope なし）のみ。作者本人は SPI を通さず PRIVATE と同じ扱い。§4.6.1
            case FOLLOWERS_ONLY -> row.scopeType() == null && row.scopeId() == null
                && viewerUserId != null && row.authorUserId() != null
                && (viewerUserId.equals(row.authorUserId())
                    || followContext.readableAuthorIds().contains(row.authorUserId()));
            case CUSTOM -> evaluateCustom(row, viewerUserId, snapshot);
        };
    }

    private Set<ScopeKey> collectDirectScopes(List<P> rows) {
        return rows.stream()
            .map(r -> new ScopeKey(r.scopeType(), r.scopeId()))
            .collect(Collectors.toSet());
    }

    private Set<ScopeKey> collectOrgWideScopes(List<P> rows) {
        // ORGANIZATION_WIDE が選ばれている row のみ親解決対象
        return rows.stream()
            .filter(r -> toStandard((V) r.visibility()) == StandardVisibility.ORGANIZATION_WIDE)
            .map(r -> new ScopeKey(r.scopeType(), r.scopeId()))
            .collect(Collectors.toSet());
    }
}
```

#### VisibilityProjection 共通インターフェース

```java
public interface VisibilityProjection {
    Long id();
    String scopeType();          // "TEAM" / "ORGANIZATION"
    Long scopeId();
    Long authorUserId();         // null 可
    Long visibilityTemplateId(); // CUSTOM_TEMPLATE 時のみ非 null
    Object visibility();         // 機能側 enum 値
}
```

各機能の Projection (例: `BlogPostVisibilityProjection`) は VisibilityProjection を実装する。

#### 抽象基底クラス採用後の Resolver 実装サマリ

```java
@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogPostVisibilityResolver
        extends AbstractContentVisibilityResolver<
            com.mannschaft.app.cms.Visibility, BlogPostVisibilityProjection> {

    private final BlogPostRepository blogPostRepository;

    @Override public ReferenceType referenceType() { return ReferenceType.BLOG_POST; }

    @Override
    protected List<BlogPostVisibilityProjection> loadProjections(Collection<Long> ids) {
        return blogPostRepository.findVisibilityProjectionsByIdIn(ids);
    }

    @Override
    protected StandardVisibility toStandard(com.mannschaft.app.cms.Visibility v) {
        return CmsVisibilityMapper.toStandard(v);
    }

    @Override
    protected ContentStatus toContentStatus(BlogPostVisibilityProjection row) {
        return BlogPostStatusMapper.toStandard(row.status());
    }
    // CUSTOM 値なし、evaluateCustom はオーバーライド不要
}
```

→ Resolver 本体クラスは **約 25 行** で完結。NF-3 「≦ 30 行」の真の達成は本抽象基底クラスの導入が前提。

---

## 5. StandardVisibility と既存 enum の対応

### 5.1 StandardVisibility 定義

```java
package com.mannschaft.app.common.visibility;

/**
 * 機能横断で扱う標準可視性レベル。
 * 機能固有 enum は Mapper でこの enum に正規化される。
 */
public enum StandardVisibility {
    /** 誰でも閲覧可能。**未認証ユーザー (userId=null) も閲覧可** (§17.Q1 マスター裁可済) */
    PUBLIC,

    /** スコープ (TEAM/ORGANIZATION) に**直接所属**していれば誰でも閲覧可（別軸＝閾値ではない）。
     *  包含: ADMIN/DEPUTY_ADMIN/MEMBER/**SUPPORTER/GUEST** のうちロール保有者すべて
     *  （JOBBER 等の並行ロールは「直接所属」に含めないため除外）。
     *  AccessControlService.isMemberOf(scope) と同等。
     *  ※旧名 MEMBERS_ONLY。名前と裏腹に SUPPORTER/GUEST まで含むため
     *    SUPPORTERS_AND_ABOVE より広く、ラダー序列に乗らない「直接所属」軸であることを
     *    明示するため SCOPE_AFFILIATED に改名した（§5.1.5 命名規約）。 */
    SCOPE_AFFILIATED,

    /** SUPPORTER 以上のロール保有者（閾値レベル）
     *  包含: ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER (= GUEST 以外の全認証メンバー)
     *  AccessControlService.hasRoleOrAbove(..., "SUPPORTER") と同等。GUEST 除外。※不変 */
    SUPPORTERS_AND_ABOVE,

    /** MEMBER 以上のロール保有者（閾値レベル・**新設**）
     *  包含: ADMIN/DEPUTY_ADMIN/MEMBER (= **SUPPORTER/GUEST を除外** した内輪)
     *  AccessControlService.hasRoleOrAbove(..., "MEMBER") と同等。
     *  「メンバー」= memberships.role_kind=MEMBER 相当（RolePriority ≦ 4）。
     *  応援者(SUPPORTER)は含まない（F00.5 課題#5 の可視性軸での回答・§5.1.5）。 */
    MEMBERS_AND_ABOVE,

    /** DEPUTY_ADMIN 以上（閾値レベル）
     *  包含: ADMIN/DEPUTY_ADMIN
     *  hasRoleOrAbove("DEPUTY_ADMIN") と同等。
     *  ※CMP-017b 追加。F03.1 の min_view_role=ADMIN_ONLY（副管理者も閲覧可）の写像先。 */
    DEPUTY_ADMINS_AND_ABOVE,

    /** ADMIN ロールのみ（閾値レベル）
     *  包含: ADMIN のみ（DEPUTY_ADMIN は priority=3 のため実際には除外される）
     *  hasRoleOrAbove("ADMIN") と同等。
     *  ※旧名 ADMINS_ONLY。挙動不変、_AND_ABOVE 命名規約に揃えるため改名（§5.1.5）。 */
    ADMINS_AND_ABOVE,

    /** 作成者本人のみ */
    PRIVATE,

    /** SNS のフォロワー関係に基づく公開 (社会機能 F04.x 専用) */
    FOLLOWERS_ONLY,

    /** F01.7 カスタムテンプレートによる公開 (visibility_template_id 必須) */
    CUSTOM_TEMPLATE,

    /**
     * スコープ全体の組織メンバーへ公開（**上向き 1 段**・所属拡大軸）
     * TEAM スコープのコンテンツでも親 ORG の所属メンバーまで広げる。
     * 判定 = isMemberOfParentOrg(scope)（TEAM → 親 ORG 1 段を上向きに辿る）。
     * 親スコープ解決規約は §5.1.1 を参照。
     * 方向の対比は ORGANIZATION_AND_DESCENDANTS（下向き再帰）を参照。
     */
    ORGANIZATION_WIDE,

    /**
     * 組織スコープのコンテンツを **組織 + 全子孫組織 + 配下 ACTIVE チームのメンバー（再帰）** へ公開
     * （**下向き再帰**・所属拡大軸 / フェーズ M2・§5.1.7）。
     * ORGANIZATION_WIDE（上向き 1 段）の鏡像。判定 = isDescendantMemberOf(scope)。
     * SUPPORTER を含む（G7・所属軸）。組織メンバー定義は不変（G3・別フィールドで保持）。
     * 当該 ORG 自身が非アクティブなら fail-closed（isOrgInactive・§11.6 鏡像）。
     */
    ORGANIZATION_AND_DESCENDANTS,

    /**
     * 上記いずれにも該当しない機能独自のセマンティクス。
     * Resolver 内で個別ハンドリングが必要。
     * 例: Survey の AFTER_RESPONSE (時間軸条件)、Committee の NAME_ONLY (部分公開)
     */
    CUSTOM
}
```

> **✅ 移行ステータス注記（2026-06-05・W6 Contract 完了・旧値撤去済）**:
> 本節は **目標仕様（_AND_ABOVE 統一後の正準ラダー）** を示し、**コードもこの正準ラダーに到達済み**。
> `MEMBERS_AND_ABOVE` は新設値、`ADMINS_AND_ABOVE` は旧 `ADMINS_ONLY` の改名、`SCOPE_AFFILIATED` は
> 旧 `MEMBERS_ONLY` の改名であり、Expand→Migrate→Contract で段階移行した。
> **W6（Contract・最終）で旧 `MEMBERS_ONLY` / `ADMINS_ONLY` を `StandardVisibility` enum から撤去完了**。
> もはやコード上に旧 2 値は存在せず、全 Mapper は正準ラダー値のみを出力する。
> 撤去の安全性: `StandardVisibility` は実行時導出のみ（`@Enumerated` カラムでの永続化・`valueOf` による
> デシリアライズ・API 応答 DTO への露出はいずれも無し）であることを W6 で確認済。
> 監査ログ JSON への `level.name()` 出力は書き込み専用テキストで読み戻しに用いないため、旧値撤去の影響を受けない。
> 移行の各段階の方針は §5.1.6 を参照。

### 5.1.5 役割閾値 `_AND_ABOVE` 命名規約と「直接所属」別軸（2026-06-05 確定）

**閾値レベル（ロール序列＋以上）** は語尾を `_AND_ABOVE` で統一する。`hasRoleOrAbove("<ROLE>")` で判定し、
**広→狭** の序列は以下のとおり:

```
PUBLIC  >  SUPPORTERS_AND_ABOVE  >  MEMBERS_AND_ABOVE  >  DEPUTY_ADMINS_AND_ABOVE  >  ADMINS_AND_ABOVE
```

- `PUBLIC` … 全員（未認証含む）
- `SUPPORTERS_AND_ABOVE` … `hasRoleOrAbove("SUPPORTER")`。ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER（GUEST 除外）。**不変**
- `MEMBERS_AND_ABOVE` … `hasRoleOrAbove("MEMBER")`。ADMIN/DEPUTY_ADMIN/MEMBER（**SUPPORTER/GUEST 除外**）。**新設**
- `DEPUTY_ADMINS_AND_ABOVE` … `hasRoleOrAbove("DEPUTY_ADMIN")`。ADMIN/DEPUTY_ADMIN。**CMP-017b で追加**
- `ADMINS_AND_ABOVE` … `hasRoleOrAbove("ADMIN")`。**ADMIN のみ**。旧 `ADMINS_ONLY` を改名（挙動不変）

> ⚠️ **本節の過去の記述の訂正（CMP-017b）**: `ADMINS_AND_ABOVE` の包含を長らく
> 「ADMIN/DEPUTY_ADMIN」と記していたが誤りであった。`RolePriority` は ADMIN=2・DEPUTY_ADMIN=3 であり、
> 「以上」判定は `priority(actual) <= priority(required)` ゆえ `hasRoleOrAbove("ADMIN")` は
> DEPUTY_ADMIN を弾く。**実装は一貫して DEPUTY_ADMIN を除外していた**（挙動は変えていない）。
> 「ADMIN と副管理者の両方に見せたい」意図には新設の `DEPUTY_ADMINS_AND_ABOVE` を用いること。
> F03.1 の `min_view_role = ADMIN_ONLY`（DEPUTY_ADMIN・ADMIN のみ閲覧可）がこの新段の写像先である。

**`SCOPE_AFFILIATED` は閾値ではなく「直接所属」という別軸** であり、上記序列に乗らない。
そのスコープに直接所属していれば誰でも可視（`isMemberOf(scope)`）＝ ADMIN/DEPUTY_ADMIN/MEMBER/**SUPPORTER/GUEST**
のロール保有者すべて（JOBBER 等の並行ロールは「直接所属」に含めず除外）。旧 `MEMBERS_ONLY` を改名・温存したもの。

**GUEST の扱い**:
- すべての**閾値レベル**（`SUPPORTERS_AND_ABOVE` / `MEMBERS_AND_ABOVE` / `DEPUTY_ADMINS_AND_ABOVE` / `ADMINS_AND_ABOVE`）で GUEST は不可視
- `SCOPE_AFFILIATED` のみ、GUEST ロールの直接所属者を可視とする（「直接所属」の定義に GUEST を含むため）
- 未認証 (userId=null) は `PUBLIC` のみ可視（§17.Q1）。`SCOPE_AFFILIATED` も含め全レベルで fail-closed

> **重要な意味づけ（旧 MEMBERS_ONLY の逆転の解消）**:
> 旧 `MEMBERS_ONLY` は名前と裏腹に「直接所属者全員（SUPPORTER・GUEST 含む）」を意味し、
> `SUPPORTERS_AND_ABOVE`（GUEST 除外）**より広い** という名前と挙動の逆転があった。
> これを `SCOPE_AFFILIATED` に改名して「直接所属の別軸」であることを明確化し、
> 「メンバー以上の内輪（応援者除外）」が必要な用途には新設の `MEMBERS_AND_ABOVE` を使う。

### 5.1.6 移行方式（Expand→Migrate→Contract・後方互換）

本統一はコードを破壊せず段階移行する。要点:

1. **機能ローカル enum 名・DB 値は据え置き**、各 `*VisibilityMapper` の**出力先 Std 値だけを変更**する（論点④A）。
   例: 機能側 `ALL_MEMBERS` / `TEAM_ONLY` 等の名前は変えず、Mapper の `→ StandardVisibility.XXX` を新名に向ける。
2. **判定が曖昧な機能は現状維持＝ `SUPPORTERS_AND_ABOVE` に倒す**（安全側・挙動不変を優先）。
3. **確実に「メンバー以上の内輪（応援者除外）」である機能のみ `MEMBERS_AND_ABOVE` を使う**。
   現時点での確実な対象は **announcement（F02.6）/ property / cms の内輪お知らせ系**。
4. **破壊的な DB 値移行が要るのは announcement のみ**（W2 実装で確定）:
   - **announcement**（`announcement_feeds.visibility`(VARCHAR) と `announcement_range_templates.target_role`(ENUM)
     が独自 String/ENUM で `'MEMBERS_ONLY'` を保持。Flyway data migration で `'MEMBERS_AND_ABOVE'` へ移行・DDL DEFAULT も変更）。
   - **property**（`WorkPackageVisibility.MEMBERS_ONLY` は機能ローカル enum＝CHECK 制約値も据え置き。
     ④A に従い Mapper 出力先のみ `MEMBERS_AND_ABOVE` へ変更し、DB 値移行は行わない）。
   - **cms**（`cms.Visibility.MEMBERS_ONLY` / `blog_posts.visibility` も据え置き。Mapper 出力先のみ変更）。
   announcement 以外は機能ローカル enum 据え置きのため DB 値移行は不要（Mapper 変更のみ）。

各 wave 着手時に本節を参照し、対象機能ごとに「Mapper のみ変更」か「DB 値移行を伴う」かを判別すること。

> **✅ Contract 完了（W6・2026-06-05）**: 全 Mapper の出力先付け替え（W1〜W5）が完了し、
> 旧 `MEMBERS_ONLY` / `ADMINS_ONLY` を出力する Mapper/Resolver はゼロになったことを確認後、
> `StandardVisibility` enum から旧 2 値を撤去した（`AbstractContentVisibilityResolver` の
> `case MEMBERS_ONLY` / `case ADMINS_ONLY` 評価ロジック・`classifyDenyReason` の旧 case・
> `ResolverAuditPolicy` の `ADMINS_ONLY` 参照も併せて新値へ統合・撤去）。
> Expand→Migrate→Contract が完結し、ラダーは正準 10 値（PUBLIC / SCOPE_AFFILIATED /
> SUPPORTERS_AND_ABOVE / MEMBERS_AND_ABOVE / ADMINS_AND_ABOVE / PRIVATE / FOLLOWERS_ONLY /
> CUSTOM_TEMPLATE / ORGANIZATION_WIDE / CUSTOM）のみとなった。

### 5.1.1 親スコープ解決規約

`ORGANIZATION_WIDE` および将来の親スコープ参照のために、以下を共通基盤に置く:

```java
package com.mannschaft.app.common.visibility;

@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ScopeAncestorResolver {

    private final TeamRepository teamRepository;

    /**
     * TEAM スコープ集合に対する親 organization_id を 1 SQL でバルク解決。
     * ORGANIZATION スコープはそのまま返す。
     */
    public Map<ScopeKey, Long> resolveParentOrgIds(Set<ScopeKey> scopes) {
        Set<Long> teamIds = scopes.stream()
            .filter(s -> "TEAM".equals(s.scopeType()))
            .map(ScopeKey::scopeId)
            .collect(Collectors.toSet());
        if (teamIds.isEmpty()) return Map.of();

        // SQL: SELECT id, organization_id FROM teams WHERE id IN (?) AND deleted_at IS NULL
        Map<Long, Long> teamToOrg = teamRepository
            .findOrganizationIdByTeamIdIn(teamIds);

        Map<ScopeKey, Long> result = new HashMap<>();
        scopes.forEach(s -> {
            if ("TEAM".equals(s.scopeType())) {
                Long orgId = teamToOrg.get(s.scopeId());
                if (orgId != null) result.put(s, orgId);
            } else if ("ORGANIZATION".equals(s.scopeType())) {
                result.put(s, s.scopeId());
            }
        });
        return result;
    }
}
```

このリゾルバを `MembershipBatchQueryService` 内で使い、`snapshot.isMemberOfParentOrg(scope)` を実装する。

### 5.1.2 親スコープ非公開時の連鎖ルール

§11.6 を参照。要旨: 親 ORG が `DELETED/SUSPENDED` 状態のとき、配下 TEAM コンテンツは fail-closed で SystemAdmin 以外不可視。

### 5.1.3 StandardVisibility 値追加時のコスト

将来 StandardVisibility に新値を追加する場合の影響範囲:

| 影響先 | 触れる規模 | 自動検出 |
|---|---|---|
| Mapper 17 個 | 各 1 case 追加 (5 行 × 17 = ~85 行) | ✅ exhaustive switch でコンパイルエラー |
| `AbstractContentVisibilityResolver` の `visibleByVisibility` switch | 1 case 追加 (5 行) | ✅ コンパイルエラー |
| `UserScopeRoleSnapshot` のメソッド追加 | 必要なら 1 メソッド (10 行) | ❌ 手動検出 |
| 統合テスト網羅 | 13 Resolver × 2 ケース = 26 ケース | ❌ 手動検出 |
| 設計書 §5.1 / §5.2 / §15 D-2 改訂 | 数十行 | ❌ 手動検出 |

→ 値追加は **本設計書の改訂 (v0.x → v1.x マイナー or メジャー) を伴う作業** と位置付ける。軽率な追加は禁止。

### 5.1.4 CUSTOM 値の運用規約

`CUSTOM` は escape hatch だが乱用すると共通基盤の意味が薄れる。以下を運用ルールとする:

- **比率上限**: 全機能 enum 値のうち CUSTOM に流れる比率が **30% を超えたら** StandardVisibility 値追加の議題化を必須化
  - v0.3 時点: 全機能値 ~50 個中 CUSTOM 行き 8 個 = 16% (許容内)
- **新規機能の CUSTOM 禁止**: 新機能設計時に初手から CUSTOM を選ぶことは禁止。必ず StandardVisibility での表現を試みる
- **Resolver 内の CUSTOM 分岐コード上限**: 1 値あたり 30 行以下。超える場合は別 ReferenceType への分割を検討
- **メトリクス可視化**: `content_visibility.custom_dispatch_count{referenceType, customSubType}` を §9.4 に追加し、CUSTOM 利用の偏りを可視化

これらは `BACKEND_CODING_CONVENTION.md` にも反映する (§19.4)。

#### 状態遷移ベース可視性 運用規約（2026-05-12 追加・F09.15 対応）

`SUCCESSION_PRE_REGISTRATION` のように、エンティティの **状態遷移 (state machine)** に応じて可視範囲が動的に変化する Resolver を実装する場合、以下を必ず満たすこと:

1. **状態 enum を必ずカラムで持つ** — 暗黙の派生計算（タイムスタンプの比較等）だけで状態を決めない。Resolver は当該カラムを唯一の真実源として参照する
2. **状態遷移は別 API に分離する** — 可視性判定 API（`canView`）からは状態を変更しない。状態変更は別の専用 Service / Controller が責務を負う
3. **TTL ベースの状態自動遷移は @Scheduled バッチで実施** — Resolver 内で「期限切れ判定」を毎回行うのではなく、バッチで状態カラム自体を `RE_SEALED` 等に書き換える。Resolver は単純に状態カラムを読むだけにする
4. **fail-closed 原則の徹底** — 不明な状態値・null 状態は **必ず `false` を返す**（既存 §11.2 と整合）
5. **状態×可視範囲の対応表を Resolver 実装の Javadoc に明記** — 監査時のレビュー容易化のため

`SuccessionPreRegistrationVisibilityResolver` の例:

| seal_status | 可視ユーザー |
|---|---|
| `SEALED` | 本人のみ |
| `UNSEAL_REQUESTED` | 本人 + 申請者 + 一次承認者 |
| `UNSEALED` | 本人 + 申請者 + 一次承認者 + 二次承認者 + ADMIN（72h TTL 中のみ）|
| `RE_SEALED` | 本人のみ |
| `null` または未知の値 | **false（fail-closed）** |

#### Survey 時間軸 CUSTOM の境界条件（fail-closed 原則）

Survey の `ResultsVisibility.AFTER_RESPONSE` / `AFTER_CLOSE` を Resolver の `evaluateCustom` で扱う際、null 値での評価は **必ず fail-closed = `false` を返す** こと:

| CUSTOM サブ型 | null 条件 | 返却値 | 理由 |
|---|---|---|---|
| `AFTER_CLOSE` | `expiresAt` が null（締切未設定） | `false` | 「閉じた後に公開」と定義されているため、閉じる契機がない場合は永久に「未閉鎖」とみなして閲覧不可 |
| `AFTER_RESPONSE` | `userId` が null（匿名アクセス） | `false` | 「自分が回答した後に閲覧可」と定義されているため、回答主体が特定できない場合は閲覧不可 |
| `VIEWERS_ONLY` | `viewers` 集合が null/空 | `false` | 「指定リスト内のみ閲覧可」と定義されているため、リストが未確定な場合は閲覧不可 |

これは §11.2 fail-closed 原則の Resolver 個別適用例として明文化する。`SurveyVisibilityResolver` の単体テストでは上記 3 ケースを必ず網羅すること。

### 5.1.7 `ORGANIZATION_AND_DESCENDANTS` — 下向き再帰の所属拡大軸（フェーズ M2・2026-06-18 御裁可）

`StandardVisibility` に新値 `ORGANIZATION_AND_DESCENDANTS` を追加した。これは
`ORGANIZATION_WIDE`（上向き 1 段）の**鏡像**であり、**組織スコープのコンテンツを
「組織 + 全子孫組織 + 配下 ACTIVE チームのメンバー（再帰）」へ下向きに開く**ための所属拡大軸である。

#### 背景（欠陥 Z）

組織はネスト（`organizations.parent_organization_id` 隣接リスト）するが、F00 Resolver の
`SCOPE_AFFILIATED`（当該 ORG への直接所属のみ）/ `ORGANIZATION_WIDE`（TEAM → 親 ORG 1 段上向き）は、
**root 組織が配信したコンテンツを、孫組織配下の参加チームのみに所属するメンバーへ届けられない**
（実機 E2E で組織スケジュール詳細の 403 を捕捉）。配信 universe は M1 で再帰化済み（通知・回答は届く）だが、
**F00 Resolver 経由の閲覧には下向き再帰段が無かった**。これが欠陥 Z。

#### 方向性の対比（上向き ⇔ 下向き）

| 値 | 方向 | 判定 | 対象コンテンツ | スナップショット |
|---|---|---|---|---|
| `ORGANIZATION_WIDE` | **上向き 1 段** | `isMemberOfParentOrg(scope)` | 主に TEAM スコープ（子 → 親 ORG メンバーへ） | `orgMemberOf` / `parentOrgByScope` |
| `ORGANIZATION_AND_DESCENDANTS` | **下向き再帰** | `isDescendantMemberOf(scope)` | ORGANIZATION スコープ（親 ORG → 全子孫組織 + 配下チームメンバーへ） | `descendantMemberOfOrgIds`（別フィールド） |

両者は閾値ラダー（`PUBLIC > SUPPORTERS_AND_ABOVE > MEMBERS_AND_ABOVE > ADMINS_AND_ABOVE`）ではなく、
`SCOPE_AFFILIATED` と並ぶ**所属拡大軸**に属する。

#### 御裁可された意味論

- **再帰の範囲**: 当該 ORG を根とした全子孫組織ツリー（`WITH RECURSIVE`・depth 上限 32・サイクル防止）の
  「直属（全子孫組織の `user_roles`）∪ 配下 ACTIVE 参加チーム（`team_org_memberships.status='ACTIVE'`）のメンバー」。
  配信 universe（M1 の `findDistributionUserIdsForOrganizationRecursive` / `existsUserInOrganizationDescendants`）と
  評価範囲を一致させる。
- **SUPPORTER を含む（G7）**: 所属軸であり、配信トグル（`includeSupporters`）とは別軸。SUPPORTER 除外は行わない。
- **組織メンバー定義は不変（G3）**: 配下チーム所属を ORG 直接所属に「昇格」させない。スナップショット上も
  `orgMemberOf`（直接所属）とは**別フィールド** `descendantMemberOfOrgIds` で保持し、
  `ORGANIZATION_WIDE` / `SCOPE_AFFILIATED` の判定には一切影響しない。
- **非アクティブ連鎖（§11.6 鏡像）**: 当該 ORG **自身**が DELETED/SUSPENDED なら fail-closed
  （`isOrgInactive(scope)`。`isParentOrgInactive` が TEAM の「親 ORG」を見るのに対し、本値は ORG 自身を見る）。

#### 配信 vs 可視性 vs 認可（3 軸の分離・欠陥Z 根治の位置づけ）

組織発コンテンツの「配下チームへの到達」は **3 つの独立した軸**で評価される。混同すると漏洩・過小権限のいずれかを招くため明示する。

| 軸 | 問い | 主体 | SUPPORTER 扱い | 実装 |
|---|---|---|---|---|
| **配信（distribution）** | 誰に通知/宛先を配るか | `OrganizationMembershipService.resolveOrgDistributionUserIds(orgId, includeSupporters)` | トグル（既定除外） | `UserRoleRepository.findDistributionUserIdsForOrganizationRecursive` |
| **可視性（visibility）** | 誰が閲覧してよいか | F00 `ORGANIZATION_AND_DESCENDANTS`（本節 M2） | **含む**（所属軸・G7） | `existsUserInOrganizationDescendants` / `findOrgRootsWhereUserIsDescendantMember` |
| **認可（authorization）** | 誰が**回答/要対応集計**してよいか | `AccessControlService.isMemberOrDescendant` / `checkMembershipOrDescendant` | **除外**（純 SUPPORTER は回答不可・御裁可②） | `OrganizationMembershipService.isActiveMemberInOrgDistributionUniverse` → `UserRoleRepository.existsActiveMemberInOrganizationDescendants` |

**欠陥Z（2026-06-18 根治）**: M2 は**可視性**を配下へ開いたが、出欠/アンケートの**応答・要対応集計の認可**は別層（`AccessControlService` の直接所属判定）にあり未修正だったため、配下チームのみ所属メンバーが
`GET /api/v1/dashboard/organization/{orgPublicId}/action-required`・組織発出欠回答で 403（`COMMON_002`）になっていた。
根治として認可軸に「配下チーム MEMBER を組織応答母集団に含める（純 SUPPORTER 除外）」判定を新設し、以下 4 箇所に適用した:

1. `ScopeActionRequiredFacade.getActionRequired` の入口（`checkMembership` → `checkMembershipOrDescendant`）
2. `SurveyService.getUnansweredForUserInScope`（同上）
3. `ScheduleAttendanceService.getUnansweredForUserInScope`（同上）
4. `ScheduleAttendanceService.validateMinResponseRole`: 組織スケジュールで要求段が `MEMBER_PLUS` のときのみ
   配下 MEMBER を「組織 MEMBER 相当」とみなして救済（`isMemberOrDescendant`）。`SUPPORTER_PLUS`（純 SUPPORTER は御裁可②で回答不可）・
   `ADMIN_ONLY`（配下メンバーは組織 ADMIN でない）は救済しない。

認可軸の純 SUPPORTER 除外規約は配信軸 `includeSupporters=false` と 1 対 1 同一（`memberships.role_kind` 軸・MEMBER 優先）。
回覧（circulation）は組織→配下チーム配信の対象外であり、従来どおり直接所属の `checkMembership` のまま（配下メンバーの回覧は per-recipient ACL 登録が無ければ 0 件＝正しい結果）。

#### 判定基盤（Expand 方式・非永続のため安全）

`StandardVisibility` は実行時導出のみ（`@Enumerated` 永続化・`valueOf`・API 露出いずれも無し）であるため、
値追加は Expand/Contract 安全。判定基盤は以下:

- `UserScopeRoleSnapshot` に `descendantMemberOfOrgIds: Set<Long>` を追加（後方互換のため
  5 引数コンストラクタを温存）。`isDescendantMemberOf(scope)` / `isOrgInactive(scope)` を追加。
- `MembershipBatchQueryService.snapshotForUser(...)` に 4 引数版（`descendantScopes` 追加）を新設。
  新段スコープが空なら従来 3 引数版に委譲し SQL・挙動を完全保存。非空のときのみ
  `UserRoleRepository.findOrgRootsWhereUserIsDescendantMember(rootOrgIds, userId, maxDepth)` を
  **1 バルク SQL** だけ追加発行（複数 ORG 根 × 単一 viewer を `root_id` 伝播 CTE で 1 クエリ判定）。
  `ORGANIZATION_WIDE` と排他的に集計し、新段 row が無ければ SQL 0（SQL 数番人予算 ≤ 7 内）。
- `AbstractContentVisibilityResolver` の `visibleByVisibility` に
  `case ORGANIZATION_AND_DESCENDANTS -> scope != null && !snapshot.isOrgInactive(scope) && snapshot.isDescendantMemberOf(scope)`
  を追加。`classifyDenyReason` でも `ORGANIZATION_WIDE` / `SCOPE_AFFILIATED` と同列の所属拡大軸として分類。
  scope 依存の昇格は `adjustLevel(row, level)` フック（既定恒等）で表現する。

#### MVP 適用範囲（G2）

フェーズ M2 では **survey / schedule のみ**新段に対応する（他 ~18 Resolver は不変）。

- **schedule**: `ScheduleVisibility.ORGANIZATION`（組織全体）の **ORGANIZATION スコープ**コンテンツに限り、
  `adjustLevel` で `ORGANIZATION_WIDE` → `ORGANIZATION_AND_DESCENDANTS` へ昇格（欠陥 Z の根治）。
  TEAM スコープのスケジュールは従来どおり `ORGANIZATION_WIDE`（上向き 1 段）のまま不変。
- **survey**: schedule と同一作法の `adjustLevel` を備える。ただし現行 `ResultsVisibility` は org-wide 値を
  持たず `SurveyResultsVisibilityMapper` は `ORGANIZATION_WIDE` を生成しないため、本昇格は現時点で発火しない。
  組織配信アンケートの「閲覧・回答してよい所属圏か」は M1 の `SurveyResultService.isUserInUniverse`
  （再帰 universe）が司る。survey の `adjustLevel` は schedule と作法を揃えた前向き整合である。

後続（M3）で他 Resolver への展開可否を別途軍議する。

### 5.2 既存 enum → StandardVisibility 対応表

> **✅ 移行ステータス注記（2026-06-05・W6 Contract 完了・実コードに一致済）**: 右列は **各 Mapper/Resolver の実際の Std 出力先**であり、W6 でコード実装と完全に突き合わせた。
> - 旧 Std 値 `MEMBERS_ONLY` は **`SCOPE_AFFILIATED`（直接所属者全員＝`isMemberOf`）と `MEMBERS_AND_ABOVE`（メンバー以上・応援者除外）の 2 値に分化** して撤去された。
>   「全メンバー／直接所属」を意図する機能（schedule / gallery ALL_MEMBERS / recruitment SCOPE_ONLY / jobmatching TEAM_MEMBERS / actionmemo TEAM_ONLY / survey ALL_MEMBERS / confirmable ALL_MEMBERS / team・organization PRIVATE 等）は `SCOPE_AFFILIATED`。
>   「応援者を除外したメンバー以上の内輪」を確実に意図する機能（cms / event / activity / tournament / timetable / member / project / property / announcement F02.6）は `MEMBERS_AND_ABOVE`。
> - 旧 Std 値 `ADMINS_ONLY` は **`ADMINS_AND_ABOVE` に改名**（挙動不変）。
> - **機能ローカル enum 名・DB 値は据え置き**、`*VisibilityMapper` の出力先 Std 値のみが正準ラダー値を指す。各行「備考」の Mapper/Resolver 名が出力元の実装。

| 既存 enum | 値 | → StandardVisibility | 備考 |
|---|---|---|---|
| `cms.Visibility` | PUBLIC | PUBLIC | |
| | MEMBERS_ONLY | MEMBERS_AND_ABOVE | 機能側 enum 名据え置き。「内輪お知らせ」用途のため応援者除外（MEMBER 以上）。`CmsVisibilityMapper` 実装に一致 |
| | SUPPORTERS_AND_ABOVE | SUPPORTERS_AND_ABOVE | |
| | FOLLOWERS_ONLY | FOLLOWERS_ONLY | |
| | PRIVATE | PRIVATE | |
| | CUSTOM_TEMPLATE | CUSTOM_TEMPLATE | |
| `event.entity.EventVisibility` | PUBLIC | PUBLIC | |
| | MEMBERS_ONLY | MEMBERS_AND_ABOVE | 互換残置。メンバー以上（応援者除外）。`EventVisibilityMapper` 実装に一致 |
| | SUPPORTERS_AND_ABOVE | SUPPORTERS_AND_ABOVE | |
| | MEMBERS_AND_ABOVE | MEMBERS_AND_ABOVE | #1341 新ラダー値名。FE 可視性 UI が送る正準値。旧 MEMBERS_ONLY と同一範囲。`EventVisibilityMapper` 実装に一致 |
| | ADMINS_AND_ABOVE | ADMINS_AND_ABOVE | #1341 新ラダー値名（管理者以上）。`EventVisibilityMapper` 実装に一致 |
| | SCOPE_AFFILIATED | SCOPE_AFFILIATED | #1341 直接所属軸（応援者・ゲスト含む）。旧 MEMBERS_ONLY 相当の正準値。`EventVisibilityMapper` 実装に一致 |
| `activity.ActivityVisibility` | PUBLIC | PUBLIC | |
| | MEMBERS_ONLY | MEMBERS_AND_ABOVE | メンバー以上（応援者除外）。`ActivityVisibilityMapper` 実装に一致 |
| `tournament.TournamentVisibility` | PUBLIC | PUBLIC | |
| | MEMBERS_ONLY | MEMBERS_AND_ABOVE | メンバー以上（応援者除外）。`TournamentVisibilityMapper` 実装に一致 |
| `timetable.TimetableVisibility` | PUBLIC | PUBLIC | |
| | MEMBERS_ONLY | MEMBERS_AND_ABOVE | メンバー以上（応援者除外）。`TimetableVisibilityMapper` 実装に一致 |
| `member.PageVisibility` | PUBLIC | PUBLIC | |
| | MEMBERS_ONLY | MEMBERS_AND_ABOVE | メンバー以上（応援者除外）。`MemberPageVisibilityMapper` 実装に一致 |
| `todo.ProjectVisibility` | PRIVATE | PRIVATE | |
| | MEMBERS_ONLY | MEMBERS_AND_ABOVE | メンバー以上（応援者除外）。`ProjectVisibilityMapper` 実装に一致 |
| | PUBLIC | PUBLIC | |
| `schedule.ScheduleVisibility` | MEMBERS_ONLY | SCOPE_AFFILIATED | 挙動不変（直接所属者全員） |
| | ORGANIZATION（TEAM スコープ） | ORGANIZATION_WIDE | 上向き 1 段（親 ORG メンバーへ）。不変 |
| | ORGANIZATION（ORGANIZATION スコープ） | ORGANIZATION_AND_DESCENDANTS | **M2**: 下向き再帰（全子孫組織 + 配下チームメンバーへ）。`adjustLevel` で昇格・§5.1.7 |
| | CUSTOM_TEMPLATE | CUSTOM_TEMPLATE | |
| `recruitment.RecruitmentVisibility` | PUBLIC | PUBLIC | |
| | SCOPE_ONLY | SCOPE_AFFILIATED | 直接所属者全員。挙動不変 |
| | SUPPORTERS_ONLY | SUPPORTERS_AND_ABOVE | |
| | FRIEND_TEAMS_ONLY | CUSTOM | フレンドチーム限定（Resolver 内で個別処理）。`RecruitmentVisibilityMapper` 実装に一致 |
| | CUSTOM_TEMPLATE | CUSTOM_TEMPLATE | |
| `jobmatching.enums.VisibilityScope` | TEAM_MEMBERS | SCOPE_AFFILIATED | 直接所属者全員。挙動不変 |
| | TEAM_MEMBERS_SUPPORTERS | SUPPORTERS_AND_ABOVE | |
| | JOBBER_INTERNAL | CUSTOM | JOBBER ロール限定（Resolver 内で個別処理） |
| | JOBBER_PUBLIC_BOARD | PUBLIC | |
| | ORGANIZATION_SCOPE | ORGANIZATION_WIDE | |
| | CUSTOM_TEMPLATE | CUSTOM_TEMPLATE | |
| `gallery.AlbumVisibility` | ALL_MEMBERS | SCOPE_AFFILIATED | 「全メンバー」= 直接所属者全員（旧 MEMBERS_ONLY 相当） |
| | SUPPORTERS_AND_ABOVE | SUPPORTERS_AND_ABOVE | |
| | ADMIN_ONLY | ADMINS_AND_ABOVE | 旧 ADMINS_ONLY 相当 |
| `property.WorkPackageVisibility` | PUBLIC_MASKED | SUPPORTERS_AND_ABOVE | SUPPORTER 以上が閲覧可（金額マスクは MaskingService 側） |
| | MEMBERS_ONLY / MEMBERS_MASKED | MEMBERS_AND_ABOVE | 応援者に見せない内輪（MEMBER 以上）。`PropertyWorkPackageVisibilityResolver` 実装に一致 |
| | ADMINS_ONLY | ADMINS_AND_ABOVE | 機能側 enum 名・DB 値据え置き、Std 出力先のみ改名 |
| `actionmemo.enums.OrgVisibility` | TEAM_ONLY | SCOPE_AFFILIATED | 直接所属者全員。挙動不変 |
| | ORG_WIDE | ORGANIZATION_WIDE | |
| `committee.entity.CommitteeVisibility` | HIDDEN | PRIVATE | "見えない" 扱いを PRIVATE 相当に |
| | NAME_ONLY | CUSTOM | 部分公開（名前のみ）= Resolver 個別 |
| | NAME_AND_PURPOSE | CUSTOM | 部分公開 = Resolver 個別 |
| `survey.ResultsVisibility` | AFTER_RESPONSE | CUSTOM | 時間軸条件、Resolver 個別 |
| | AFTER_CLOSE | CUSTOM | 時間軸条件、Resolver 個別 |
| | ADMINS_ONLY | ADMINS_AND_ABOVE | 機能側 enum 名は据え置き、Std 出力先のみ改名 |
| | VIEWERS_ONLY | CUSTOM | 限定リスト、Resolver 個別 |
| `survey.UnrespondedVisibility` | HIDDEN | PRIVATE | |
| | CREATOR_AND_ADMIN | CUSTOM | 作成者または ADMIN |
| | ALL_MEMBERS | SCOPE_AFFILIATED | 直接所属者全員。挙動不変 |
| `notification.confirmable.entity.UnconfirmedVisibility` | HIDDEN | PRIVATE | |
| | CREATOR_AND_ADMIN | CUSTOM | 同上 |
| | ALL_MEMBERS | SCOPE_AFFILIATED | 直接所属者全員。挙動不変 |
| `matching.MatchVisibility` | PLATFORM | PUBLIC | プラットフォーム全体 |
| | ORGANIZATION | ORGANIZATION_WIDE | |
| `social.FollowListVisibility` | (本基盤対象外) | - | §16.2 |
| `contact.OnlineVisibility` | (本基盤対象外) | - | §16.2 |
| `timetable.personal.PersonalTimetableVisibility` | (本基盤対象外) | - | §16.2 |
| `organization.ProfileVisibility` | (Record、本基盤対象外) | - | §16.2 |

### 5.3 Mapper クラスの配置

```
backend/src/main/java/com/mannschaft/app/common/visibility/mapping/
├── CmsVisibilityMapper.java        # cms.Visibility ⇄ StandardVisibility
├── EventVisibilityMapper.java
├── ActivityVisibilityMapper.java
├── ScheduleVisibilityMapper.java
├── ...（13 個）
└── package-info.java               # 「機能側 enum を共通基盤に正規化する責務」
```

各 Mapper は static メソッドのみ:

```java
public final class CmsVisibilityMapper {
    private CmsVisibilityMapper() {}

    public static StandardVisibility toStandard(com.mannschaft.app.cms.Visibility v) {
        return switch (v) {
            case PUBLIC -> StandardVisibility.PUBLIC;
            // 機能側 enum 名 MEMBERS_ONLY は据え置き、出力先 Std 値のみ MEMBERS_AND_ABOVE へ
            // （cms「内輪お知らせ」用途は応援者除外＝MEMBER 以上）
            case MEMBERS_ONLY -> StandardVisibility.MEMBERS_AND_ABOVE;
            case SUPPORTERS_AND_ABOVE -> StandardVisibility.SUPPORTERS_AND_ABOVE;
            case FOLLOWERS_ONLY -> StandardVisibility.FOLLOWERS_ONLY;
            case PRIVATE -> StandardVisibility.PRIVATE;
            case CUSTOM_TEMPLATE -> StandardVisibility.CUSTOM_TEMPLATE;
        };
    }
}
```

→ Mapper は片方向のみ（StandardVisibility → 機能側は不要、UI から保存する値は機能側 enum をそのまま使う）。

### 5.4 機能側 enum 改廃時の手順

機能チームが `cms.Visibility` 等に値を追加する際の標準フロー（共通基盤との整合維持のため必須）:

1. 機能側 enum に値追加 (例: `cms.Visibility.NEW_VALUE`)
2. **コンパイラがエラー指摘** → 該当 Mapper の switch 修正
3. StandardVisibility で表せるなら既存値にマップ、表せないなら `CUSTOM` に流す
4. CUSTOM の場合、対応 Resolver の `evaluateCustom()` に case 追加
5. ガード単体テスト追加（新値のパターンが各 viewer ロールに対して期待通りの可視性になるか）
6. CUSTOM 比率が §5.1.4 の閾値を超えたら StandardVisibility 値追加軍議を起票
7. PR 作成時、本設計書 §5.2 対応表にも 1 行追加

この手順は `backend/.claudecode.md` および `BACKEND_CODING_CONVENTION.md` にも転記する (§19.4)。

---

## 6. ReferenceType と Resolver の対応

### 6.1 ReferenceType enum

```java
package com.mannschaft.app.common.visibility;

/**
 * コルクボード・通知・検索など、
 * 横断的に参照されるコンテンツの種別。
 *
 * 既存の corkboard_card_reference テーブルの reference_type カラム
 * (VARCHAR(30), F09.8.1) と値を一致させること。
 */
public enum ReferenceType {
    BLOG_POST,
    EVENT,
    ACTIVITY_RESULT,
    SCHEDULE,
    TIMELINE_POST,
    BULLETIN_THREAD,
    TOURNAMENT,
    RECRUITMENT_LISTING,
    JOB_POSTING,
    SURVEY,
    PHOTO_ALBUM,
    TEAM,
    ORGANIZATION,

    // 将来追加候補（Resolver が無い間は fail-closed)
    CHAT_MESSAGE,
    FILE,
    DOCUMENT,
    URL
}
```

### 6.2 Resolver 実装の配置原則

各 Resolver は **その reference_type を所有する機能パッケージ配下** に置く。共通基盤側に集めない。

```
backend/src/main/java/com/mannschaft/app/cms/visibility/BlogPostVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/event/visibility/EventVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/schedule/visibility/ScheduleVisibilityResolver.java
...
```

理由:
- 機能の凝集度を保つ（Visibility ロジックも機能境界の内側）
- パッケージ依存方向: `feature → common` を維持（逆向き禁止）
- 機能削除時に Resolver も同梱削除可能

### 6.3 新 referenceType 追加手順 (Strategy 拡張)

#### 6.3.1 最小手順 (Resolver 本体クラスのみ)

`AbstractContentVisibilityResolver` を継承する場合、本体クラスは **約 25-30 行** で完結:

1. `ReferenceType` enum に値追加（1 行）
2. 機能パッケージに `XyzVisibilityResolver extends AbstractContentVisibilityResolver<XyzVisibility, XyzVisibilityProjection>` を作成
3. `@Component` を付与（Spring が自動で `ContentVisibilityChecker` に登録）
4. `loadProjections` / `toStandard` / `toContentStatus` を override

→ ContentVisibilityChecker 本体は **無改修** で済む。

#### 6.3.2 完全手順 (テスト・規約・統合まで含む)

実際の PR で必要な全作業（推定 200〜400 行、実装工数 0.5〜1 日）:

| # | 作業 | 規模 | 担当 |
|---|---|---|---|
| 1 | `ReferenceType` enum に値追加 | 1 行 | 設計者 |
| 2 | `XyzVisibilityResolver` 本体（最小手順） | ~25 行 | 機能担当 |
| 3 | `XyzVisibilityProjection` Record 追加 | 5〜10 行 | 機能担当 |
| 4 | `XyzVisibilityMapper` static class 追加（既存 enum あれば） | 15〜30 行 | 機能担当 |
| 5 | `XyzStatusMapper` 追加（status 軸あれば） | 15〜30 行 | 機能担当 |
| 6 | 機能 Repository に `findVisibilityProjectionsByIdIn` + JPQL | 10〜20 行 | 機能担当 |
| 7 | `XyzVisibilityResolverTest`（単体・SUT + Mock） | 80〜150 行 | 機能担当 |
| 8 | `XyzVisibilityResolverIntegrationTest`（実 DB） | 50〜100 行 | 機能担当 |
| 9 | Mapper の param 化テスト | 10〜20 行 | 機能担当 |
| 10 | 通知発行する機能なら `*VisibilityGuardTest`（§13.5） | 30〜50 行 | 機能担当 |
| 11 | ArchUnit テストが新 type を認識する構成確認 | 確認のみ | 設計者 |
| 12 | `corkboard_card_reference.reference_type` の DB 制約に値追加（必要なら DDL） | 1 行 | 設計者 |
| 13 | F09.8.1 設計書の reference_type 表に追記 | 1 行 | 設計者 |
| 14 | 本設計書 §3.3 表に追記 | 1 行 | 設計者 |

---

## 7. API 設計

### 7.1 公開 API サマリ

| API | 用途 | 想定 SQL 数 |
|---|---|---|
| `boolean canView(ReferenceType, Long contentId, Long userId)` | 単発判定 (詳細画面など) | ≦ 2 |
| `Set<Long> filterAccessible(ReferenceType, Collection<Long>, Long userId)` | 同 type バッチ判定 (一覧画面) | ≦ 2 |
| `Map<ReferenceType, Set<Long>> filterAccessibleByType(Map<RT, Coll<Long>>, Long userId)` | 複数 type ミックス判定 (コルクボード) | ≦ 2 × type 数 |
| `VisibilityDecision decide(ReferenceType, Long contentId, Long userId)` | 監査・デバッグ用詳細判定 | 任意 |
| `void assertCanView(ReferenceType, Long contentId, Long userId)` | 例外スロー版 (Controller 入口など) | ≦ 2 |

### 7.2 VisibilityDecision

```java
public record VisibilityDecision(
    ReferenceType referenceType,
    Long contentId,
    boolean allowed,
    DenyReason denyReason,           // allowed=true なら null
    StandardVisibility resolvedLevel, // null 可（CUSTOM 等）
    String detail                    // 任意の説明（監査ログ用）
) {
    public static VisibilityDecision allow(ReferenceType t, Long id) { ... }
    public static VisibilityDecision deny(
        ReferenceType t, Long id, DenyReason r) { ... }
}

public enum DenyReason {
    NOT_FOUND,                  // コンテンツ存在しない
    NOT_A_MEMBER,
    INSUFFICIENT_ROLE,
    NOT_OWNER,
    TEMPLATE_RULE_NO_MATCH,
    UNSUPPORTED_REFERENCE_TYPE,
    UNSPECIFIED
}
```

### 7.3 例外と返却値の方針

- **見つからないコンテンツ**: `decide()` は `DenyReason.NOT_FOUND` で返す（例外なし）。`canView()` は `false`、`filterAccessible()` は当該 ID を Set に入れない。
- **権限不足**: `canView()` は `false`、`assertCanView()` は `BusinessException(VisibilityErrorCode.VISIBILITY_001)`。
- **未対応 ReferenceType**: fail-closed (false / 空 Set)。Micrometer メトリクスに記録（§9.4）。

### 7.4 エラーコード

| Code | 状況 | HTTP | ja メッセージ案 |
|---|---|---|---|
| `VISIBILITY_001` | 認可拒否（権限不足） | 403 | 「このコンテンツを閲覧する権限がありません」 |
| `VISIBILITY_002` | 不正な reference_type | 400 | 「指定された参照種別が無効です」 |
| `VISIBILITY_003` | 内部 Resolver エラー | 500 | 「閲覧可否の判定中にエラーが発生しました」 |
| `VISIBILITY_004` | 対象コンテンツ不在 (DenyReason.NOT_FOUND) | 404 | 「指定のコンテンツが見つかりません」 |

#### 7.4.1 i18n メッセージ要件

CLAUDE.md i18n ルールに従い、6 言語対応必須:
- 登録先: `backend/src/main/resources/messages_{ja,en,zh,ko,es,de}.properties`
- 各エラーコード × 6 言語 = 24 メッセージを Phase A で登録（A-6 工程）
- 翻訳が間に合わない場合は ja の値を流用（後続軍議で翻訳）
- 404 マスク時（§17.Q2 で 403 と 404 を統一する場合）は VISIBILITY_001/004 とも同じメッセージ「指定のコンテンツが見つかりません」を返却

定義先: `backend/src/main/java/com/mannschaft/app/common/visibility/VisibilityErrorCode.java`

`assertCanView()` の例外スロー方針:
- 内部で `decide()` を呼ぶ
- `DenyReason.NOT_FOUND` → `VISIBILITY_004` (404)
- それ以外の deny → `VISIBILITY_001` (403)
- これにより 404/403 が DenyReason 単位で分岐する。最終的に外部レスポンスで統一 (404 マスク) するかは Controller 責務。

メソッド命名: `assertCanView` のみを提供する（v0.3 整理、§15 D-5 参照）。AccessControlService 慣行 (`checkXxx` = void throw) との整合は本メソッドで取る。エイリアス `checkCanView` は混乱回避のため作らない。

### 7.5 status と visibility の合成

Visibility だけでは「下書き / アーカイブ / 削除済み」のような状態軸を表せない。本基盤は status 軸も標準化し、`canView` を「visibility の許可 ∧ status の公開状態」の AND と定義する。

#### ContentStatus 標準カテゴリ

```java
package com.mannschaft.app.common.visibility;

/**
 * コンテンツの公開状態。各機能の status enum は Mapper でこの enum に正規化される。
 */
public enum ContentStatus {
    /** 作成中・未公開。author と SystemAdmin のみ可視 */
    DRAFT,

    /** 公開予約中 (scheduled_publish_at が未来)。author と SystemAdmin のみ可視 */
    SCHEDULED,

    /** 公開中。visibility 評価に進む */
    PUBLISHED,

    /** アーカイブ済み (利用者から非表示)。SystemAdmin のみ可視 */
    ARCHIVED,

    /** 論理削除済み。誰でも不可視 (fail-closed) */
    DELETED
}
```

#### 各機能 status の正規化

| 機能 status | → ContentStatus |
|---|---|
| BlogPost: `DRAFT` | DRAFT |
| BlogPost: `PUBLISHED` | PUBLISHED |
| BlogPost: `ARCHIVED` | ARCHIVED |
| BlogPost: `deleted_at IS NOT NULL` | DELETED |
| Event: `PUBLISHED`, `published_at < now` | PUBLISHED |
| Event: `PUBLISHED`, `published_at > now` | SCHEDULED |
| Event: `CANCELLED` | ARCHIVED |
| Schedule: `DRAFT` | DRAFT |
| Schedule: `CONFIRMED` | PUBLISHED |
| Survey: `OPEN` | PUBLISHED |
| Survey: `CLOSED` | PUBLISHED （Survey は閉じても結果閲覧の文脈では PUBLISHED 扱い） |
| Survey: `DELETED` | DELETED |

各機能は `*StatusMapper`（mapping パッケージ配下）を実装する。

#### 合成判定ロジック

```java
// 各 Resolver の filterAccessible 内で呼ぶ
private boolean visibleByStatus(
        ContentMetadata meta, Long viewerUserId, boolean isSysAdmin) {
    return switch (meta.status()) {
        case DELETED -> false;
        case ARCHIVED -> archivedVisible(meta, viewerUserId); // 著者（所属中）か DEPUTY_ADMIN 以上
        case DRAFT, SCHEDULED ->
            Objects.equals(viewerUserId, meta.authorUserId());
        case PUBLISHED -> true; // visibility 評価に進む
    };
}
```

#### Resolver での実装規約

各 Resolver は `Projection` に `status` カラムを必ず含め、`visibleByStatus()` を `evaluate()` の前段ガードとして実行する。これにより status 判定の分散実装を防ぐ。

---

## 8. パッケージ・クラス構成

### 8.1 パッケージレイアウト

```
backend/src/main/java/com/mannschaft/app/common/visibility/
├── ContentVisibilityChecker.java                  # ファサード (@Service)
├── ContentVisibilityResolver.java                 # Strategy インターフェース
├── ReferenceType.java                             # 共通 enum
├── StandardVisibility.java                        # 共通 enum
├── VisibilityDecision.java                        # 値オブジェクト
├── DenyReason.java                                # enum
├── VisibilityErrorCode.java                       # ErrorCode 実装
├── VisibilityMetrics.java                         # Micrometer ヘルパ
├── projection/
│   └── BlogPostVisibilityProjection.java         # 型安全な軽量射影
│       (各機能 Repository の射影 IF はこのパッケージに集約しない、機能側に置く)
├── mapping/
│   ├── package-info.java                          # 規約説明
│   ├── CmsVisibilityMapper.java
│   ├── EventVisibilityMapper.java
│   ├── ActivityVisibilityMapper.java
│   └── ...                                        # 13 個
└── package-info.java                              # 基盤の責務範囲

backend/src/main/java/com/mannschaft/app/cms/visibility/
└── BlogPostVisibilityResolver.java                # Phase B で追加

backend/src/main/java/com/mannschaft/app/event/visibility/
└── EventVisibilityResolver.java                   # Phase B で追加

... (機能ごと)
```

### 8.2 クラス責務の境界

| クラス | 責務 | 依存先 |
|---|---|---|
| `ContentVisibilityChecker` | ディスパッチ・メトリクス・例外集約 | Resolver 群、MeterRegistry |
| `ContentVisibilityResolver<V>` | 個別 type の判定ロジック | AccessControlService, VisibilityTemplateEvaluator, 機能 Repository |
| `*VisibilityMapper` | 機能 enum → StandardVisibility 変換 | (依存なし、純粋関数) |
| `StandardVisibility` | 値型のみ | (依存なし) |
| `VisibilityDecision` | 値型のみ | (依存なし) |

### 8.3 依存方向の強制

`backend/build.gradle` に ArchUnit テストを追加し、以下を CI で強制:

- `common.visibility` パッケージは個別機能 (cms, event 等) に依存してはならない
- 個別機能の `*VisibilityResolver` は `common.visibility` に依存してよい
- Mapper クラスは Spring Bean ではない（純粋関数として保つ）

---

## 9. キャッシング戦略

### 9.1 基本方針

可視性判定の結果は **キャッシュしない** ことを原則とする。理由:

- メンバーシップ変更（ロール変更・退会）の即時反映が必要
- キャッシュ無効化のコストが計算コストを上回るケースが多い
- 既存 `AccessControlService` 自体がキャッシュなしで稼働中（300+ 呼び出し点で問題発生していない）

### 9.2 例外: テンプレート評価のキャッシュ

`VisibilityTemplateEvaluator.canView()` は既に `@Cacheable("visibilityTemplate")` でキャッシュ済み。本基盤も**そのキャッシュを継承**するだけで追加キャッシュは持たない。

### 9.3 例外: メンバーシップの 1 リクエスト内メモ化

ファサード `ContentVisibilityChecker` の同一トランザクション内で同一 `(userId, scopeId, scopeType)` のメンバーシップを複数回引く可能性が高いため、`RequestScoped` のメモ化バッファを設置する:

```java
@Component
@RequestScope
public class MembershipQueryCache {
    private final Map<MembershipKey, Boolean> cache = new HashMap<>();

    public boolean isMember(Long userId, Long scopeId, String scopeType,
                            AccessControlService delegate) {
        return cache.computeIfAbsent(
            new MembershipKey(userId, scopeId, scopeType),
            k -> delegate.isMember(k.userId(), k.scopeId(), k.scopeType()));
    }
}
```

各 Resolver 内では `accessControlService` の代わりにこのキャッシュを経由する（任意）。

### 9.4 観測性 (Micrometer メトリクス)

| メトリック名 | タグ | 説明 |
|---|---|---|
| `content_visibility.check.latency` | referenceType, op | 単発・バッチ判定のレイテンシ (Timer) |
| `content_visibility.check.batch_size` | referenceType | バッチ判定の入力件数 (Distribution) |
| `content_visibility.check.access_ratio` | referenceType | バッチ判定の許可率 (Gauge, Histogram) |
| `content_visibility.check.denied` | referenceType, denyReason | deny の発生数 (Counter) |
| `content_visibility.unsupported_reference_type` | referenceType (max 100 + OVERFLOW) | 未対応 type の検出回数 (Counter) |
| `content_visibility.template_eval.latency` | rule_count | テンプレート評価のレイテンシ |
| `content_visibility.custom_dispatch_count` | referenceType, customSubType | CUSTOM 値経由の判定回数 (§5.1.4 偏り検出) |

ダッシュボード設置先: 既存 Grafana の `Backend / Visibility` パネル（新設）。

---

## 10. 既存 AccessControlService / VisibilityTemplateEvaluator との統合

### 10.1 役割分担

| 基盤 | 責務 | 入力単位 | 出力単位 |
|---|---|---|---|
| `AccessControlService` (既存) | 粗粒度: スコープ/ロール/メンバーシップ判定 | (userId, scopeId, scopeType) | boolean / void(throw) / String(roleName) |
| `VisibilityTemplateEvaluator` (既存) | 細粒度: F01.7 カスタムテンプレート評価 | (userId, templateId, ownerId) | boolean |
| `ContentVisibilityChecker` (新設) | 集約・ディスパッチ | (refType, contentId, userId) | boolean / Set / Map |
| `*VisibilityResolver` (新設, 13 個) | type 別の判定オーケストレーション | (contentId, userId) | boolean / Set |

### 10.2 既存 API への影響と新規追加 API

#### 既存 API
- `AccessControlService` の **既存 12 メソッドは変更なし**（シグネチャ・挙動とも）
- `VisibilityTemplateEvaluator` も **インターフェース変更なし**
- 既存呼び出し元のコードは Phase A 時点で**無改修**

#### 新規追加 API（Phase A）
本基盤の実装上、以下の追加が必要。配置先は **新クラス** `MembershipBatchQueryService` を共通基盤側に新設する（`AccessControlService` の責務肥大化を避けるため、§17 Q9 で確定）:

```java
package com.mannschaft.app.common.visibility;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MembershipBatchQueryService {

    private final UserRoleRepository userRoleRepository;
    private final ScopeAncestorResolver scopeAncestorResolver;
    private final FollowRepository followRepository;

    /**
     * ユーザー × 複数スコープのメンバーシップ・ロール情報を 1 SQL でバルク取得。
     * SCOPE_AFFILIATED/SUPPORTERS_AND_ABOVE/MEMBERS_AND_ABOVE/ADMINS_AND_ABOVE/ORGANIZATION_WIDE を含む
     * 一括判定の前に一度だけ呼ぶ。
     */
    public UserScopeRoleSnapshot snapshotForUser(
            Long userId,
            Set<ScopeKey> directScopes,
            Set<ScopeKey> orgWideScopes) {
        if (userId == null) return UserScopeRoleSnapshot.empty();

        boolean sysAdmin = userRoleRepository.existsSystemAdminByUserId(userId);
        if (sysAdmin) return UserScopeRoleSnapshot.systemAdmin();

        // SQL 1: user_roles WHERE user_id=? AND ((team_id IN ?) OR (organization_id IN ?))
        List<UserRoleProjection> direct = userRoleRepository
            .findByUserIdAndScopes(userId, directScopes);

        // SQL 2 (orgWideScopes が空でない時のみ): TEAM → 親 ORG 解決
        Map<ScopeKey, Long> parentOrgs = orgWideScopes.isEmpty()
            ? Map.of()
            : scopeAncestorResolver.resolveParentOrgIds(orgWideScopes);

        // SQL 3 (parentOrgs が空でない時のみ): 親 ORG メンバーシップ
        List<UserRoleProjection> orgMembers = parentOrgs.isEmpty()
            ? List.of()
            : userRoleRepository.findByUserIdAndOrganizationIdIn(
                userId, Set.copyOf(parentOrgs.values()));

        return UserScopeRoleSnapshot.of(direct, parentOrgs, orgMembers);
    }

    /** FOLLOWERS_ONLY 用バッチフォロー判定（CMP-261008-1704 で一括版に統一） */
    public Set<Long> findReadableAuthorIds(Long viewerUserId, Collection<Long> authorUserIds) {
        // viewer→author の USER→USER フォローあり・どちら向きのブロックも無し・両端が有効（ACTIVE かつ deleted_at IS NULL）
        // viewer null・作者 0 件は照会せず空集合。null の作者は無視。照会はフォロー・ブロック・有効ユーザー各 1 本まで。失敗は伝播。
    }
}
```

#### 4.6.1 FOLLOWERS_ONLY の評価（CMP-261008-1704）
- 対象は個人記事（`scopeType == null`）だけ。チーム・組織の記事は常に不可視で、SPI も呼ばない。
- 作者本人（`viewer == author`）は SPI を通さず可視（PRIVATE と同じ扱い）。作者の特例は `visibleByLevel` の FOLLOWERS_ONLY 分岐にだけ置くので、課金軸などの追加軸は AND のまま維持される。
- SPI は一括（`filterAccessible`）・単票（`decide`）とも 1 回だけ `findReadableAuthorIds` を呼ぶ。対象は「解決後の段が FOLLOWERS_ONLY・個人記事・作者あり・作者が閲覧者でない」行の作者（重複除去）。閲覧者 null・対象 0 件・SPI の Bean なしなら照会せず空集合（fail-closed）。照会の失敗は握りつぶさず伝播する。
- 匿名名義（`social_profile_id` あり）の記事の FOLLOWERS_ONLY は、機能側の `adjustLevel` で PRIVATE に写す（作者のみ可視）。
- 実装は `social.visibility.FollowReadabilityQueryImpl`（D-3T の読取側認可境界 `AUTHORIZATION_BOUNDARIES` の 3 件目）。

`UserScopeRoleSnapshot` は値オブジェクト:

```java
public record UserScopeRoleSnapshot(
    boolean systemAdmin,
    Map<ScopeKey, String> roleByScope,        // direct メンバーシップ + ロール名
    Map<ScopeKey, Long> parentOrgByScope,     // TEAM → 親 ORG
    Set<ScopeKey> orgMemberOf,                // 親 ORG での所属（真偽）
    Map<ScopeKey, String> orgRoleByScope      // 親 ORG での直接所属ロール名（CMP-017b 追加）
) {
    public boolean isSystemAdmin() { return systemAdmin; }
    public boolean isMemberOf(ScopeKey s) {
        return systemAdmin || roleByScope.containsKey(s);
    }
    public boolean hasRoleOrAbove(ScopeKey s, String required) {
        if (systemAdmin) return true;
        String role = roleByScope.get(s);
        return role != null && RolePriority.priority(role)
            <= RolePriority.priority(required);
    }
    public boolean isMemberOfParentOrg(ScopeKey s) {
        if (systemAdmin) return true;
        Long parentOrg = parentOrgByScope.get(s);
        return parentOrg != null
            && orgMemberOf.contains(new ScopeKey("ORGANIZATION", parentOrg));
    }
    // CMP-017b: 親 ORG での「役職の高さ」を閾値評価する。isMemberOfParentOrg が
    // 所属の真偽しか答えられず、F03.1「visibility=ORGANIZATION は親組織への
    // 直接所属ロールで min_view_role を評価する」を満たせなかったため追加。
    public boolean hasParentOrgRoleOrAbove(ScopeKey s, String required) {
        if (systemAdmin) return true;
        Long parentOrg = parentOrgByScope.get(s);
        if (parentOrg == null) return false;
        String role = orgRoleByScope.get(new ScopeKey("ORGANIZATION", parentOrg));
        return role != null && RolePriority.isAtLeast(role, required);
    }
    public static UserScopeRoleSnapshot empty() { /* ... */ }
    public static UserScopeRoleSnapshot systemAdmin() { /* ... */ }
}
```

> `orgRoleByScope` は `orgMemberOf` と**まったく同じ 2 つの取得結果**
> （親 ORG の `user_roles` 行 ＋ `memberships.role_kind` 行）からロール名を取り出すだけであり、
> **SQL を 1 本も追加しない**。role_id → role_name の解決も direct スコープ側と同じ IN 句へ
> 合流させてあるため、`roles` マスタ照会は snapshot あたり 1 回のままである。

#### UserRoleRepository への追加

```java
public interface UserRoleRepository extends JpaRepository<UserRoleEntity, Long> {
    // 既存メソッドそのまま

    // 新規（Phase A）
    @Query("...") // バルク所属取得
    List<UserRoleProjection> findByUserIdAndScopes(
        @Param("userId") Long userId,
        @Param("scopes") Set<ScopeKey> scopes);

    Map<Long, Long> findOrganizationIdByTeamIdIn(Set<Long> teamIds);

    List<UserRoleProjection> findByUserIdAndOrganizationIdIn(
        Long userId, Set<Long> organizationIds);
}
```

### 10.3 新基盤への移行パス（既存 Service ごと）

各機能 Service のパターン:

**Before (Phase A 前):**
```java
public List<BlogPostDto> listVisiblePosts(Long userId) {
    return blogPostRepository.findAll().stream()
        .filter(p -> isVisibleTo(p, userId))  // モジュール内ローカル判定
        .map(this::toDto)
        .toList();
}
private boolean isVisibleTo(BlogPostEntity p, Long userId) { /* if ... */ }
```

**After (Phase B 移行後):**
```java
private final ContentVisibilityChecker visibilityChecker;

public List<BlogPostDto> listVisiblePosts(Long userId) {
    List<BlogPostEntity> all = blogPostRepository.findAll();
    Set<Long> accessibleIds = visibilityChecker.filterAccessible(
        ReferenceType.BLOG_POST,
        all.stream().map(BlogPostEntity::getId).toList(),
        userId);
    return all.stream()
        .filter(p -> accessibleIds.contains(p.getId()))
        .map(this::toDto)
        .toList();
}
// isVisibleTo() 削除（ロジックは BlogPostVisibilityResolver に移管済み）
```

### 10.4 既存判定ロジックの段階的削除（Phase E）

Phase B〜D で各 Service の判定ロジックを Resolver 経由に切り替えた後、Phase E で:

- 重複した private な `isVisibleTo()` / `canViewXxx()` を削除
- 同じ enum 値を持つ複数 Service の重複コードを削減
- Repository 側の固定値フィルタ（`findByVisibility(PUBLIC)` 等）を必要に応じて動的に書き直し

### 10.5 `resolveVisibleLevels` — SQL 述語化のための可視レベル解決 API（CMP-028 Phase A / 2026-08-12 追記）

`filterAccessible` は「ID 群 → 可視 ID 群」の**事後フィルタ**であり、DB から 1 ページだけ取得してからメモリ上で絞ると、非公開行が混ざった際にページ内に歯抜けが生じる（要求件数より少ない件数しか返らない）。この歯抜けを SQL の `WHERE visibility IN (...)` で根治するため、`MembershipBatchQueryService` に**行に依存しない**（ID を引かない）「閲覧者 × スコープが到達できる `StandardVisibility` 集合」を返す API を追加した。

```java
package com.mannschaft.app.common.visibility;

public class MembershipBatchQueryService {

    /**
     * 閲覧者 × スコープから、行を見ずに判定できる StandardVisibility 集合を返す。
     * PUBLIC / SCOPE_AFFILIATED / SUPPORTERS_AND_ABOVE / MEMBERS_AND_ABOVE /
     * DEPUTY_ADMINS_AND_ABOVE / ADMINS_AND_ABOVE / ORGANIZATION_WIDE が対象。
     * 行依存値（PRIVATE / FOLLOWERS_ONLY / CUSTOM_TEMPLATE / CUSTOM）は含めない。
     */
    public Set<StandardVisibility> resolveVisibleLevels(
            ReferenceType refType, String scopeType, Long scopeId, Long viewerUserId);

    /** snapshot 既知の場合の SQL 再発行なし版。 */
    public Set<StandardVisibility> resolveVisibleLevels(ScopeKey scope, UserScopeRoleSnapshot snapshot);
}
```

**同一意味論の担保**: 新しい判定器を作らないため、判定は `UserScopeRoleSnapshot.isMemberOf` / `hasRoleOrAbove` / `isMemberOfParentOrg` を呼ぶだけで構成する。これらは `AbstractContentVisibilityResolver.visibleByLevel` が同じ段を評価する際に呼ぶのと**全く同じ**メソッド呼び出しである。

**除外**: `ORGANIZATION_AND_DESCENDANTS`（下向き再帰）は Phase B 時点の対象 6 経路のいずれにも使われないため、対応する `descendantScopes` は集計しない。

**利用側（Phase B）**: 呼び出し元は返ってきた `Set<StandardVisibility>` を、機能固有 visibility enum への Mapper の**逆写像**（例: `ActivityVisibilityMapper.toFunctional` / `AlbumVisibilityMapper.toFunctional`）で変換し、Repository の `visibility IN (...)` 述語に渡す。逆写像が安全なのは、既存の `toStandard` 写像が単射（機能固有 enum の値ごとに異なる `StandardVisibility` へ写像される）であるため。機能固有 enum に `PUBLIC` 相当が存在しない場合（例: `AlbumVisibility`）、逆写像結果が空集合になり得る点に注意（呼び出し元は SQL を発行せず空ページを返すこと）。

### 10.6 `CUSTOM_TEMPLATE` の SQL 述語化 — 未解決だが解法の見通しはある（CMP-028 Phase C / 2026-08-13 追記）

**現状（fail-closed）**: `VisibilityScope.CUSTOM_TEMPLATE`（求人 `F13.1` に限らず、機能固有 enum が
`StandardVisibility.CUSTOM_TEMPLATE` に写像する値全般）は、`resolveVisibleLevels` が返す可視ラダー集合に
含まれない（§10.5 の行依存値リスト参照）。求人 (`JobPostingRepository#findVisibleByTeamId`) は現状
`CUSTOM_TEMPLATE` を SQL から**意図的に除外**している。書き込み側 (`JobPostingService.MVP_ALLOWED_SCOPES`)
がこの値の作成を禁止しているため今は到達しないが、将来この制限を解いた瞬間、`CUSTOM_TEMPLATE` の求人は
一覧 API から**誰にも見えなくなる**（fail-closed の静かな破綻）。再発防止の番人:
`JobPostingVisibilityScopeSqlSupportGuardTest`（`backend/src/test/java/com/mannschaft/app/jobmatching/`）。

**解法の見通し（着手時はこれを起点にすること）**:

> ⚠️ **訂正（2026-08-13・Codex による検分で判明）**: 本節は当初「テンプレート評価は
> 『閲覧者 × テンプレート』の関数であり行に依存しない」と記していたが、**これは誤りである**。
> `AbstractContentVisibilityResolver` の `CUSTOM_TEMPLATE` 分岐は
> `templateEvaluator.canView(viewerUserId, row.visibilityTemplateId(), row.authorUserId())` と
> **行の作者 `row.authorUserId()` を渡している**。`evaluateRule` の `ownerUserId` はテンプレートの
> 属性ではなく**この行の作者**であり、`@USER_PRIMARY_TEAM` プレースホルダはこの値から所属チームを
> 解決する。したがって評価は **「閲覧者 × テンプレート ID × 行の作者」の3項関数**である。
> 同一テンプレートを複数の作者が使い得る以上、`visibility_template_id IN (:ids)` だけで絞ると
> **過剰許可または誤拒否**になる。以下は訂正後の見通しである。

`resolveVisibleLevels`（§10.5, Phase A）と同じ「行ごとの判定を集合へ持ち上げる」構図自体は使えるが、
**持ち上げる単位が `templateId` ではなく `(templateId, authorUserId)` の組**になる:

1. 対象ページの候補行から `(visibility_template_id, author_user_id)` の組を集め、
   閲覧者に対して可視な組の集合を求める。
2. SQL 側は `(visibility_template_id, author_user_id) IN (:visiblePairs)` 相当で絞る。
3. ただしこれは**候補行を先に引く必要がある**ため、他スコープのような「一発の WHERE」にはならない。
   歯抜けを完全に消すには、可視判定の結果を事前計算して列／表に持たせる方向も併せて検討すること。

**着手前に必要な前提作業**:

- **求人テーブルには `visibility_template_id` 列がそもそも存在しない**（Entity にもフィールドが無い）。
  この値を書き込めるようにするには migration・Entity・作成/更新経路の追加が先に要る。
- 作者依存を消せる不変条件（例: テンプレートをスコープ単位で持たせ作者非依存にする）を設計として
  導入できるなら、上記の3項関数が2項に縮退し `templateId IN (:ids)` で済むようになる。
  **この選択肢を軍議で先に検討する価値がある。**

**未解決の論点（正直に記録する）**: テンプレートの母集合をどう限定するか。閲覧者に紐づく全テンプレートを
毎回評価するのは重い。対象スコープ（例: 求人ならその TEAM/ORG 配下）に属するテンプレートに絞る等の
設計が要るが、これは解放時の要件次第であり**未決**。着手する際は軍議で母集団の絞り込み方針を先に固めること。

---

## 11. セキュリティ考慮事項

### 11.1 Mention・通知配信での Resolver 必須利用

**規約**: コンテンツ参照を含む通知発行 Service では「配信先ユーザーリスト確定後、必ず `filterAccessible()` を通す」ことを義務化。

#### 既知の対象 Service（v0.2 暫定リスト、Phase A 着手前に grep 棚卸しで確定）

| Service | 適用箇所 | 命名パターン |
|---|---|---|
| `NotificationDispatchService.dispatch*()` | mention 由来の通知発行直前 | `*DispatchService` |
| `MentionDetectionService` | mention 抽出後、通知作成前 | `*MentionService` |
| `CirculationDocumentService.distribute()` | 配信先決定後 | `*DistributeService` |
| `TimelinePostService.notifyMentioned()` | mention 通知送信前 | `*PostService` |
| `BulletinReplyService.notifyParticipants()` | 返信通知送信前 | `*ReplyService` |
| `ChatMessageNotifier.notifyMentions()` | チャットメッセージ通知 | `*Notifier` |
| `CommentNotificationService` | コメント通知（ブログ・イベント・チーム） | `*NotificationService` |
| `ReactionNotificationService` | リアクション通知 | `*NotificationService` |
| `FileSharingNotificationService` | ファイル添付通知 | `*NotificationService` |
| `ScheduledNotificationBatch` | 通知バッチ送信 | `*Batch` |

→ 命名パターンが多様なため、ArchUnit は **「`NotificationRepository.save*()` を呼ぶクラスは `ContentVisibilityChecker` に依存しなければならない」** という依存ベース検査に変更（§13.5 改訂）。

#### 網羅戦略

Phase A 着手前のチェックリスト:
1. `grep -r "notificationRepository.save"` で全呼び出し点を棚卸し
2. 各呼び出し直前に `visibilityChecker.canView` または `filterAccessible` が走っているか目視確認
3. 漏れているクラスを §11.1 表に追加し v0.3 で確定
4. `NotificationDispatchVisibilityGuardTest`（§13.5）でランタイム検証

#### 実装パターン

```java
// 例: ChatMessageNotifier
public void notifyMentions(Long messageId, List<Long> mentionedUserIds) {
    Set<Long> allowed = visibilityChecker.filterAccessible(
        ReferenceType.CHAT_MESSAGE,
        Set.of(messageId),
        mentionedUserIds  // ← 各 userId について判定が必要
    );
    // ↑ シグネチャが「複数 userId」なので Resolver 側 API も拡張するか、
    //   呼び出し側でループする（後者が現状の §7.1 API）。
    //   §17 Q11 として API 拡張を検討。
}
```

### 11.1.1 配信＝受信権（組織配信の通知・閲覧・回答を母集団へ統一）

**マスター御裁可（よきにはからえ）**。組織発の出欠/アンケート（`schedule` / `survey`）は、配信母集団
（`OrganizationMembershipService.resolveOrgDistributionUserIds` がコンテンツの `includeSupporters` トグル準拠で
「直属 ∪ 配下参加チーム(ACTIVE)」を展開した集合）に属する者に対して、**通知・閲覧・回答の 3 関所すべてを開く**。
出欠もアンケもトグル準拠（ON=配下 SUPPORTER 含む / OFF=配下 MEMBER のみ）。可視性 level の書換・新段昇格は不採用。
結果閲覧（`ResultsVisibility`）軸は本統一の対象外（温存）。

| 関所 | 入口 | 統一方法 |
|---|---|---|
| (1) 通知 | `ScheduleAttendanceService.openAttendanceSolicitation` / `SurveyPublishNotificationListener` / `SurveyRemindService` / `SurveyService.extendDeadline` / `ScheduleReminderNotificationListener`（出欠リマインド） | `NotificationService.createNotificationPreAuthorized` / `NotificationHelper.notifyAllPreAuthorized` で `canView`（`isAccessible`/`filterAccessible`）をスキップ。受信者は配信母集団で事前認可済み（締切延長＝publish と同一母集団解決／出欠リマインド＝`schedule_attendances` 行＝配信母集団 materialize 由来 or 予定所有者本人）。**既存 `createNotification`/`notifyAll` の Phase F ガードは他通知のため不変**。 |
| (2) 閲覧 | `ScheduleService.getScheduleWithAccessCheck` | `canView=false` でも組織スケジュールで `isInOrgDistributionAudience(orgId, userId, includeSupporters)` が true なら閲覧許可する OR寄せ。母集団外は従来どおり `assertCanView` 委譲で deny 監査＋例外。 |
| (3) 回答 | `AccessControlService.isMemberOrDescendant`/`checkMembershipOrDescendant`（トグル版）/ `ScheduleAttendanceService.validateMinResponseRole` / `SurveyResponseService.submitResponse` | 出欠は `schedule.includeSupporters` 駆動で救済段を切替（SUPPORTER_PLUS×ON は配下 SUPPORTER 救済）。アンケは `DistributionMode.ALL` 時に認可がゼロだった組織外漏洩穴を `checkMembershipOrDescendant`（トグル準拠）で塞ぐ。 |

**`createNotificationPreAuthorized` の ArchUnit 整合**: 専用経路は `NotificationService`（`ContentVisibilityChecker` 依存済み）に置くため、§13.5 の「`NotificationRepository.save*` 呼出元は `ContentVisibilityChecker` に依存」ルールを満たす（クラス単位依存・メソッド単位ではない）。

**(B) 通知レグレッションの根治**: SURVEY 通知が `ResultsVisibility` 軸を含む `canView` で誤 deny され、配信母集団に属する直属一般メンバー・配下チームメンバーへ届かなかった問題を、関所(1)の専用経路化で根治（番人テスト `SurveyPublishNotificationListenerTest` が `notifyAllPreAuthorized` 経由を担保）。同種の配信母集団向け通知の**取りこぼし経路**（締切延長 `SurveyService.extendDeadline`・出欠リマインド `ScheduleReminderNotificationListener`）も `notifyAllPreAuthorized` へ統一して同根治を波及（番人 `SurveyServiceTest#ExtendDeadline` / `ScheduleReminderNotificationListenerTest`）。出欠リマインドの受信者は `schedule_attendances` 行（出欠募集時に配信母集団から materialize 済み）由来、または個人予定の所有者本人であり、いずれも事前認可済み。

**`submitResponse` ALL 認可穴**: 旧実装は `DistributionMode.TARGETED` のみ `existsBySurveyIdAndUserId` で弾き、`ALL` は認可ゼロ＝組織外の任意ユーザーが `surveyId` を知れば回答できた。`ALL` 時にスコープ準拠の `checkMembershipOrDescendant`（ORG=トグル準拠母集団 / TEAM=直接所属）を追加して塞いだ。さらに **ALL アンケは必ず scoped（`scopeId`/`scopeType` 非 null）である不変条件**を明示ガードで固定し、scope 欠落時は認可をサイレントスキップせず `COMMON_002`（403）で fail-closed に弾く（番人 `SurveyResponseServiceTest#SubmitResponse`）。

### 11.2 fail-closed 原則

- 未対応 ReferenceType: `false` を返す（漏らさない）
- Resolver 内で例外発生: `false` を返してログ記録（漏らさない）
- 未認証 (userId=null): **PUBLIC コンテンツの PUBLISHED 状態のみ true**、それ以外は false（§17.Q1 マスター裁可済）

#### DB 由来の不明 ReferenceType の扱い

`corkboard_card_reference.reference_type` 等に **DB 直接挿入や旧バージョン由来の文字列** が残るリスクへの対処:

- アプリ起動時に `ReferenceType.values()` と DB 上の distinct 値を比較するヘルスチェック (`ReferenceTypeIntegrityCheck`) を `@PostConstruct` で実行
- 不一致が検出されたら `WARN` ログ + 起動継続（fail-open 起動、機能はリクエスト時 fail-closed）
- `ReferenceType` enum からは **値の削除を禁止する** (§15 D-12)。deprecated 化のみ
- カウンタの cardinality 爆発防止: `recordUnsupported` の tag は最大 100 種類で打ち切り、超過時は `tag=OVERFLOW` に集約

#### CirculationDocument ACL 判定アルゴリズム（案 A 確定）

`CIRCULATION_DOCUMENT` の `evaluateCustom` 内で適用する ACL 判定:

```
canView(documentId, viewerUserId) :=
    SystemAdmin                                       (D-13 高速パス、これは Abstract 側で短絡)
 OR EXISTS (
        SELECT 1 FROM circulation_recipients
         WHERE document_id = :documentId
           AND user_id     = :viewerUserId
    )
```

- 親 ORG/TEAM の所属チェックは **行わない**（recipients に登録された時点で配信対象として確定済の前提）。
- recipients 取得は別 SQL（バルク N+1 回避は `MembershipBatchQueryService` 拡張で Phase D 以降に実施＝Phase C スコープ外）。
- Projection には `scopeType/scopeId` を載せておき、SystemAdmin 判定や監査用途には対応可能とする。
- 削除済 document（`deleted_at IS NOT NULL`）は SystemAdmin 以外 fail-closed（既存 §7.5 status ガード規約に従う）。
- status の正規化: `DRAFT` → DRAFT、`ACTIVE` / `COMPLETED` / `CANCELLED` → PUBLISHED（CMP-261206-0222 で `CANCELLED` を ARCHIVED から変更。取消済みも作成者・あて先が読めないと、一覧と詳細の閲覧範囲が食い違うため）。
- 作成者本人は recipients 未登録でも可視。スコープの管理権限者（ADMIN / DEPUTY_ADMIN）は本 Resolver では判定せず（D-14 により `AccessControlService` に触れない）、回覧板ドメインの唯一の閲覧定義 `CirculationReadAccess#canRead` が先に許可する（F05.2 §6「閲覧範囲」）。

### 11.3 IDOR 防止

- `canView` の引数 `contentId` は呼び出し元から信頼しない（DB lookup で実存確認）
- `filterAccessible` も同様に DB lookup ベース
- 「見つからない」と「権限なし」は外部レスポンスでは区別しない（404 と 403 を統一して 404 で返す方針は §17.Q2）

### 11.4 監査ログ

#### deny 時（必ず記録）

```java
log.warn("Visibility denied: refType={}, contentId={}, userId={}, reason={}, "
       + "clientIp={}, sessionId={}, requestId={}, triggeredFrom={}",
    type, contentId, userId, denyReason,
    MDC.get("clientIp"), MDC.get("sessionId"), MDC.get("requestId"),
    callerFqn);
```

`MDC` フィールドは `RequestLoggingFilter` で挿入する前提（既存実装が無ければ Phase A で追加）。
`triggeredFrom` は呼び出し元 Service の FQN（`Thread.currentThread().getStackTrace()` から取得、コスト低）。

#### allow 時（条件付きで記録）

通常は記録しない（性能・ログ量）。ただし以下のセンシティブ visibility への成功アクセスは INFO ログ:
- `PRIVATE` への閲覧成功（作成者本人以外が見えた場合は異常 → これは事実上発生しないはずなので記録）
- `CUSTOM_TEMPLATE` 経由の閲覧成功（マッパー誤りや評価ロジック誤りの事後トリアージ用）
- `ARCHIVED` への閲覧成功（著者・スコープ管理者）

実装は Resolver 側の `auditAllow` フラグで opt-in:

```java
public final class ResolverAuditPolicy {
    public static boolean shouldAuditAllow(StandardVisibility v) {
        return v == PRIVATE || v == CUSTOM_TEMPLATE;
    }
}
```

#### AuditLogService との連携

既存 `AuditLogService` への永続化は Phase A 着手時に判断（既存基盤の API・テーブル設計を確認の上）:
- 候補 1: deny 時のみ DB 永続化（攻撃調査用）
- 候補 2: ログ出力のみで永続化はせず、Loki 等の集約基盤に流す
- §17 Q12 で確定

#### Slack 通知

以下は Grafana Alerts で Slack に流す:
- `content_visibility.check.denied` rate > 100/min for 5 min（攻撃疑い）
- `content_visibility.unsupported_reference_type` count > 0（コード不整合）
- 同一 userId からの deny 100件/分超 → セキュリティ通知

### 11.5 既存の漏れ修正 (Phase F) — v0.3 完了

§1.4 で挙げた漏れ疑い箇所のうち、**通知配信における可視性確認漏れは
Phase F で根治済み** (§19.3)。

実装方針: 個別 5 Service に分散して visibility チェックを散りばめるのではなく、
**通知発行の中央集約 API** (`NotificationService.createNotification` /
`NotificationDispatchService.dispatch` / `NotificationHelper.notifyAll`)
の 3 ヶ所に厳格ガードを設置することで、機能側の `*Service` から
通知を発行する全経路を網羅的に守る根治治療を実施。

機能側の visibility 未実装の Service (Gallery / Survey / Schedule /
Recruitment / Matching 等) のフィルタリング自体は Phase B〜D で各機能の
Resolver 実装と同時に行う。Phase F は **「通知配信における漏れ」を中央集約
ガードで根治** することにスコープを絞った。

### 11.6 親スコープ非公開時の連鎖ルール

親 ORG が `DELETED` または `SUSPENDED` 状態のとき、配下 TEAM コンテンツの可視性は以下の通り:

| 親 ORG 状態 | 配下 TEAM コンテンツの可視性 |
|---|---|
| ACTIVE | 通常の visibility 評価 |
| SUSPENDED | SystemAdmin 以外不可視 |
| DELETED | SystemAdmin 以外不可視 |

`MembershipBatchQueryService.snapshotForUser()` 内で親 ORG の状態を引き、`UserScopeRoleSnapshot` に反映する:

```java
public record UserScopeRoleSnapshot(
    boolean systemAdmin,
    Map<ScopeKey, String> roleByScope,
    Map<ScopeKey, Long> parentOrgByScope,
    Set<ScopeKey> orgMemberOf,
    Set<Long> suspendedOrgIds  // 追加
) {
    public boolean isParentOrgInactive(ScopeKey scope) {
        Long parent = parentOrgByScope.get(scope);
        return parent != null && suspendedOrgIds.contains(parent);
    }
}
```

各 Resolver の `evaluate()` の最初に:

```java
if (!snapshot.isSystemAdmin() && snapshot.isParentOrgInactive(scope)) {
    return false;
}
```

→ 連鎖ルールを Resolver 個別実装に分散させず、共通基盤で強制する。

---

## 12. 段階的移行計画

### 12.1 Phase 概観

**進捗ステータス（2026-05-05 時点）**:

| Phase | 状態 | 完了/着手日 | 備考 |
|---|---|---|---|
| **A** | ✅ 完了 | 2026-05-04 | 基盤クラス・Mapper・MembershipBatchQueryService・ArchUnit 等 |
| **B** | ✅ 完了 | 2026-05-04〜05 / CHAT_MESSAGE は 2026-07-11 | priority 1 機能 (BLOG_POST/EVENT/ACTIVITY_RESULT/SCHEDULE)。**⚠️ 是正**: CHAT_MESSAGE / TIMELINE_POST は当時「完了」と記載されたが実際は Resolver 未実装だった。**CHAT_MESSAGE は実機 E2E で「問い合わせ通知が全 deny」障害を捕捉し本 PR で実装（§12.3.1 最小実装。粒度: 公開チャンネル=SCOPE_AFFILIATED / 問い合わせチャンネル(is_inquiry_channel)=当該スコープの ADMIN・DEPUTY_ADMIN 限定(CUSTOM) / PRIVATE チャンネル(is_private・非inquiry)=scope=NULL で fail-closed。canView をチャット本文可視の単独ゲートに使用禁止＝チャンネルメンバーシップ判定は含まない）**。**TIMELINE_POST は依然未実装**（`NotificationSourceTypeMapper` に登録済のため通知経路では fail-closed になる地雷。ただし現状 `createNotification` の直接呼び出し元に TIMELINE_POST を渡す箇所は無い） |
| **C** | 🔵 着手中 | 2026-05-05〜 | priority 2 全 7 機能 (§12.4) |
| **D** | 🟡 未着手 | — | priority 3 機能 (PHOTO_ALBUM/FILE_ATTACHMENT/TEAM/ORGANIZATION) |
| **E** | 🟡 未着手 | — | 重複コード削除・既存 Service の Resolver 経由化 |
| **F** | ✅ 完了 | 2026-05-04 | 通知配信中央集約ガード（§11.5/§12.7） |

v0.3 改訂で第 2 回精査の指摘 5（Phase A 過小見積もり）を反映し、上方修正:

| Phase | 内容 | 想定工数 | 依存 |
|---|---|---|---|
| **A** | 基盤クラス・StandardVisibility・全 Mapper・抽象基底・MembershipBatchQueryService・ScopeAncestorResolver・ContentStatus・テスト基盤・性能・ArchUnit・ヘルスチェック・i18n メッセージ・テスト用ユーティリティ | **2〜3 週** | なし |
| **B** | priority 1 機能の Resolver 実装 (BLOG_POST, EVENT, ACTIVITY_RESULT, SCHEDULE, TIMELINE_POST, CHAT_MESSAGE) | 1〜1.5 週 | A |
| **C** | priority 2 機能の Resolver 実装 (BULLETIN_THREAD, TOURNAMENT, RECRUITMENT_LISTING, JOB_POSTING, SURVEY, CIRCULATION_DOCUMENT, COMMENT (CirculationComment 限定)) | 2 週 | A |
| **D** | priority 3 機能の Resolver 実装 (PHOTO_ALBUM, FILE_ATTACHMENT, TEAM, ORGANIZATION) | 1 週 | A |
| **E** | 重複コード削除・既存 Service の Resolver 経由化（リスク評価マトリクス §12.6.1 参照） | 1〜1.5 週 | B〜D 各機能完了次第 |
| **F** | セキュリティ漏れ修正 (Mention 配信ガード等) | 3〜5 日 | A |
| 全体 | | **約 6〜8 週** | |

#### Phase A 内訳 (2〜3 週)

- A-1: 基盤クラス（Checker, Resolver IF, AbstractResolver, ReferenceType, StandardVisibility, ContentStatus, VisibilityDecision, DenyReason 等）— 4 日
- A-2: Mapper 群 17 個 + Mapper の param 化テスト 17 個 — 2.5 日
- A-3: MembershipBatchQueryService + ScopeAncestorResolver + UserRoleRepository 拡張 + UserScopeRoleSnapshot — 3 日
- A-4: ArchUnit テスト + ガードテスト基盤 + 性能テスト基盤 + Hibernate Stats ヘルパ + SqlIntentCounter — 3 日
- A-5: ReferenceTypeIntegrityCheck ヘルスチェック + Micrometer メトリクス + Grafana ダッシュボード — 2 日
- A-6: VisibilityErrorCode + i18n メッセージ 6 言語 + AuditLogService 連携確認 — 2 日
- A-7: VisibilityCheckerTestSupport テスト用ユーティリティ + TEST_CONVENTION.md 規約改訂 — 1.5 日
- A-8: 設計書 v1.0 確定 + `.claudecode.md` §31 追記 + BACKEND_CODING_CONVENTION 追記 — 1.5 日
- 余裕バッファ: 2 日

### 12.2 Phase A: 基盤構築

**成果物**:
- `common/visibility/` パッケージ全クラス
- 13 個の Mapper クラス（既存 enum をすべて網羅）
- `ContentVisibilityCheckerTest` (Resolver なしで Bean 構築できることの確認、未対応 type の fail-closed 動作確認)
- `*VisibilityMapperTest` (各 Mapper の網羅性確認、Mapper の switch が exhaustive であることを保証する param 化テスト)
- ArchUnit テスト (`VisibilityArchitectureTest`) で依存方向強制
- `VisibilityErrorCode` を `BusinessException` 仕組みに登録

**完了条件**:
- 全テストグリーン
- `ContentVisibilityChecker` を `@Autowired` した SmokeTest が起動できる（Resolver 0 個でも）
- ArchUnit ルール pass
- Phase A の PR を main にマージ

**触れるファイル概算**: 新規 25 ファイル、既存改修 0 ファイル

### 12.3 Phase B: priority 1 機能

**対象**: BLOG_POST / EVENT / ACTIVITY_RESULT / SCHEDULE / TIMELINE_POST / CHAT_MESSAGE

#### 12.3.1 visibility 概念新設機能の扱い

§3.3 表で `所属固定` と分類した機能 (TIMELINE_POST / CHAT_MESSAGE / BULLETIN_THREAD / CIRCULATION_DOCUMENT 等) は、機能側に visibility 概念がそもそも存在しない。本基盤導入時の扱い:

1. Phase B〜D で **最小実装の Resolver** を作成（実質 SCOPE_AFFILIATED 固定相当＝直接所属者全員）
   - `loadProjections` で機能 Entity を引き、`scopeType/scopeId` を取得
   - `toStandard` は固定値 `SCOPE_AFFILIATED` を返す
   - これにより corkboard 等から `canView` 経由でアクセス判定が可能になる
2. 後日 `visibility` カラムを機能に追加する場合は **別軍議** で機能仕様策定（DDL 追加・UI 追加・既存データ初期値設定）
3. 別軍議で visibility 追加後、本基盤の Resolver の `toStandard` を Mapper 経由に切り替える PR を分離

→ Phase B〜D 内では「最小実装」までを行う。本格 visibility 機能化は本基盤のスコープ外。

各機能で:
1. `*VisibilityResolver` 実装 (Strategy + 既存 Repository への射影クエリ追加)
2. `*VisibilityResolverTest` (単体、SUT + Repository モック)
3. `*VisibilityResolverIntegrationTest` (実 DB、各 StandardVisibility パターンを網羅)
4. 既存 Service のうち重要 1 メソッドを Resolver 経由に切り替え（残りは Phase E）

**リグレッション防止**:
- 既存 Controller の E2E は変更前後で通ること
- 既存 Service の Resolver 経由切り替えは「追加経路 + フィーチャーフラグ」ではなく**直接置換**でよい（テストが網羅できているので）

**触れるファイル概算**: 各機能 5 ファイル × 5 機能 = **25 ファイル新規 + 5 ファイル改修**

### 12.4 Phase C: priority 2 機能

**対象**: BULLETIN_THREAD / TOURNAMENT / RECRUITMENT_LISTING / JOB_POSTING / SURVEY / CIRCULATION_DOCUMENT / COMMENT (CirculationComment 限定)

§3.3 対応表との整合をとり、Phase C は **7 機能**。Phase B と同手順だが、以下 3 機能は通常パターン外:

- **`SURVEY`**: ResultsVisibility の時間軸条件 (AFTER_RESPONSE/AFTER_CLOSE/VIEWERS_ONLY) を `evaluateCustom` でハンドリングする必要があり、テストパターン多め。null 値の境界条件は §5.1.4 を参照。
- **`CIRCULATION_DOCUMENT`**: ACL 固定戦略（§3.3/§11.2）。`circulation_recipients` テーブルへの直接照会で判定。Projection と recipients は別 SQL（バルク化は Phase D 以降）。
- **`COMMENT`**: Phase C は **CirculationComment 限定**。親文書 (CirculationDocument) の可視性に従属し、内部で `ContentVisibilityChecker.canView(CIRCULATION_DOCUMENT, parentId, userId)` を呼ぶ（§D-16）。他 Comment 実体は Phase D 以降の汎用化軍議に委ねる。

**工数目安**: 1.5 週 → **2 週**（CIRCULATION_DOCUMENT の ACL 設計と COMMENT の親従属実装の追加分を考慮）

**触れるファイル概算**: 各機能 5 ファイル × 7 機能 = **35 ファイル新規 + 7 ファイル改修**

### 12.5 Phase D: priority 3 機能

**対象**: PHOTO_ALBUM / TEAM / ORGANIZATION

Team / Organization は既存の Profile 系 Service と整合性をとる必要があるので注意。

**触れるファイル概算**: 各機能 5 ファイル × 3 機能 = **15 ファイル新規 + 3 ファイル改修**

### 12.6 Phase E: 重複コード削除

**対象**:
- `TeamExtendedProfileService.java:76,172,391` の重複 if 文 → `visibilityChecker` に置換
- `OrganizationExtendedProfileService.java:76` 同上
- 各機能の `private boolean isVisibleTo()` メソッドを削除
- Repository 側の固定値フィルタを動的化（必要箇所のみ）

**注意**: Phase E は機能拡張ではなく純粋なリファクタなので、PR を細かく分割（1 機能 1 PR、相互レビュー必須）。

**触れるファイル概算**: 削除 ~15 ファイル、改修 ~30 ファイル

#### 12.6.1 機能別リスク評価マトリクス

機能ごとに Phase E の実施リスクを事前評価する:

| 機能 | リスク | 既存テスト網羅 | 推奨着手順 | フィーチャーフラグ要否 | 備考 |
|---|---|---|---|---|---|
| Activity | 低 | 中 | 1 | 不要 | enum 単純、参照少ない |
| Tournament | 低 | 中 | 2 | 不要 | enum 単純 |
| Project (Todo) | 低 | 中 | 3 | 不要 | enum 単純 |
| BlogPost (CMS) | 中 | 高 (E2E あり) | 4 | 不要 | 既存実装明確、移行範囲明確 |
| Event | 中 | 高 (E2E あり) | 5 | 不要 | 既存実装明確 |
| Schedule | 中 | 中 | 6 | 不要 | visibility 未実装ゆえ慎重に |
| Recruitment | 中 | 中 | 7 | 不要 | Phase 2 留保コード実装含む |
| JobPosting | 中 | 中 | 8 | 不要 | JOBBER_INTERNAL の CUSTOM 注意 |
| Timetable | 低 | 低 | 9 | 不要 | 単純 |
| PhotoAlbum (Gallery) | 中 | 低 | 10 | **要** | visibility 未実装なので新機能扱い |
| Survey | 高 | 中 | 11 | **要** | 時間軸条件 (AFTER_RESPONSE/AFTER_CLOSE) で独自セマンティクス |
| Team (ExtendedProfile) | **高** | 高 | 12 | **要** | 他機能から多数参照、UI 直結 |
| Organization (ExtendedProfile) | **高** | 高 | 13 | **要** | 同上 |

**運用方針**:
- 低リスク機能から順に Phase E を回し、慣れた段階で中→高に進む
- 高リスク機能は Phase B〜D で Resolver 経由実装まで完了 → 1 sprint 寝かせて旧コード削除
- フィーチャーフラグ「要」の機能では `application.yml` に `feature.visibility-resolver.{module}: true|false` を仕込み、問題発生時の即時切り戻しを可能にする
- フラグ削除は 2 sprint 安定稼働後

### 12.7 Phase F: セキュリティ漏れ修正 — v0.3 完了 (2026-05-04)

**対象**: §11.5 / §19.3 v0.3 で実態に合わせて再定義された中央集約 5 ヶ所

実装結果:
- 中央 3 Service (`NotificationService` / `NotificationDispatchService` /
  `NotificationHelper`) + 共通マッパ (`NotificationSourceTypeMapper`) +
  呼出元代表例 (`TodoDueReminderBatch`) — **計 5 ヶ所改修済**
- ArchUnit ルール 2 件 + Mockito InOrder ガードテスト 4 ファイル新規追加
- 既存テスト 3 ファイル整合性修正 (visibility checker mock 追加)

**実改修ファイル数**: 15 ファイル (本体 5 / テスト 4 / 既存テスト整合 3 / 設計書 1 / package-info 等の関連 2)。

PR: feature/f00-phase-f-notification-security

### 12.8 Phase 間の並列度

- A: 必ず最初・直列
- B / C / D: A 完了後は機能ごとに独立 PR で並列可
- E: B〜D 各機能が完了次第その機能だけ E を回せる（部分並列）
- F: A 完了後すぐ着手可（B〜D と完全並列）

---

## 13. テスト戦略

### 13.1 テスト階層

| 階層 | 対象 | フレームワーク |
|---|---|---|
| 単体 | 各 `*VisibilityResolver` | JUnit 5 + Mockito |
| 単体 | 各 `*VisibilityMapper` | JUnit 5 (param 化) |
| 単体 | `ContentVisibilityChecker` ファサード | JUnit 5 + Mockito |
| 統合 | 各 Resolver の DB 整合 | `@SpringBootTest` + `@Transactional` |
| アーキテクチャ | パッケージ依存・命名規約 | ArchUnit |
| 性能 | バッチ判定の SQL 数 | `@DataJpaTest` + Hibernate Statistics |
| E2E | 既存 Controller のリグレッション | Playwright (frontend) |

### 13.2 Resolver 単体テストのテンプレート

```java
@ExtendWith(MockitoExtension.class)
class BlogPostVisibilityResolverTest {

    @Mock private BlogPostRepository repository;
    @Mock private AccessControlService accessControl;
    @Mock private VisibilityTemplateEvaluator templateEvaluator;

    @InjectMocks private BlogPostVisibilityResolver resolver;

    @Test
    void public_post_visible_to_anyone() {
        when(repository.findVisibilityProjectionsByIdIn(List.of(1L)))
            .thenReturn(List.of(new BlogPostVisibilityProjection(
                1L, "PUBLIC", null, null, 99L)));

        assertThat(resolver.canView(1L, 42L)).isTrue();
        verifyNoInteractions(accessControl);
    }

    @Test
    void members_only_post_invisible_to_non_member() { ... }

    @Test
    void members_only_post_visible_to_member() { ... }

    // 各 StandardVisibility 値 × member/non-member の網羅
}
```

### 13.3 Mapper の exhaustive テスト

```java
@ParameterizedTest
@EnumSource(com.mannschaft.app.cms.Visibility.class)
void every_value_maps_to_some_standard(com.mannschaft.app.cms.Visibility v) {
    assertThat(CmsVisibilityMapper.toStandard(v)).isNotNull();
}
```

→ enum に値が追加された瞬間にコンパイル or テスト失敗するので、Mapper の網羅性を CI で保証。

### 13.4 性能テスト

`backend/src/test/java/com/mannschaft/app/common/visibility/perf/`:

```java
@DataJpaTest
@Testcontainers // MySQL 同等 DB で実施 (H2 では Statistics が異挙動)
class VisibilityCheckerPerformanceTest {

    @Autowired private ContentVisibilityChecker checker;
    @Autowired private SqlIntentCounter sqlCounter;

    @Test
    void filter_accessible_homogeneous_scopes_uses_at_most_3_sql() {
        // 同 scopeId に揃った 50 件
        sqlCounter.reset();

        checker.filterAccessible(
            ReferenceType.BLOG_POST, longIdsOf(1..50), 42L);

        // ① blog_posts WHERE id IN ?
        // ② user_roles WHERE user_id=? AND (team_id IN ?)
        // ③ system_admin チェック (snapshot 内)
        assertThat(sqlCounter.intentCount("blog_posts")).isEqualTo(1);
        assertThat(sqlCounter.intentCount("user_roles")).isLessThanOrEqualTo(2);
        assertThat(sqlCounter.totalCount()).isLessThanOrEqualTo(4); // バッファ +1
    }

    @Test
    void filter_accessible_heterogeneous_scopes_uses_at_most_4_sql() {
        // 3 つの異なる team / 2 つの異なる org にまたがる 50 件
        // 第1回精査 指摘 3 のシナリオ
        sqlCounter.reset();

        checker.filterAccessible(
            ReferenceType.BLOG_POST, longIdsOf(1..50, 4_distinct_teams), 42L);

        // 同 user_roles クエリ 1 回で 4 team を IN 句にバルク取得できる
        assertThat(sqlCounter.totalCount()).isLessThanOrEqualTo(4);
    }

    @Test
    void filter_by_type_corkboard_pattern_uses_at_most_8_sql() {
        // F09.8.1 §10.4 の SQL 数 ≦ 8 目標を本基盤側で担保
        Map<ReferenceType, List<Long>> mix = Map.of(
            ReferenceType.BLOG_POST, List.of(1L, 2L, 3L),
            ReferenceType.EVENT, List.of(4L, 5L),
            ReferenceType.SCHEDULE, List.of(6L, 7L),
            ReferenceType.TIMELINE_POST, List.of(8L, 9L, 10L));

        sqlCounter.reset();
        checker.filterAccessibleByType(mix, 42L);

        // 4 type × (projection + membership) ≦ 8
        assertThat(sqlCounter.totalCount()).isLessThanOrEqualTo(8);
    }
}
```

#### `SqlIntentCounter` ヘルパ

`getPrepareStatementCount()` は Hibernate 内部の生 SQL 数なので JPQL 最適化挙動の変更で false positive が出やすい。テーブル名ベースで「クエリ意図単位」をカウントするヘルパを Phase A で導入:

```java
@Component
public class SqlIntentCounter {
    public void reset() { /* StatementInspector を介して記録クリア */ }
    public int intentCount(String tableHint) { /* table 名を含む SQL の件数 */ }
    public int totalCount() { /* 総 SQL 数 */ }
}
```

これにより Hibernate 6 へのアップグレードや IN バッチ分割の挙動変更でテストが false positive にならない。

### 13.5 ArchUnit ルール + ガードテスト

#### ArchUnit（静的依存検査）

```java
@AnalyzeClasses(packages = "com.mannschaft.app")
class VisibilityArchitectureTest {

    @ArchTest
    static final ArchRule mappers_have_no_dependencies =
        classes().that().resideInAPackage("..common.visibility.mapping..")
            .should().onlyDependOnClassesThat()
                .resideInAnyPackage("java..", "..common.visibility..", "..cms..", /* enum 元 */);

    @ArchTest
    static final ArchRule common_does_not_depend_on_features =
        noClasses().that().resideInAPackage("..common.visibility..")
            .should().dependOnClassesThat()
                .resideInAnyPackage("..cms.service..", "..event.service..", /* etc */);

    /** 通知発行 = NotificationRepository.save* を呼ぶクラスは VisibilityChecker 必須 */
    @ArchTest
    static final ArchRule notification_save_callers_must_depend_on_checker =
        classes().that().callMethodWhere(target ->
            target.getOwner().getName().endsWith("NotificationRepository")
            && target.getName().startsWith("save"))
        .should().dependOnClassesThat()
            .haveSimpleName("ContentVisibilityChecker");

    /** Phase 2 予約済みの ReferenceType を Phase 1 で呼ぶことを禁止 */
    @ArchTest
    static final ArchRule phase2_reserved_types_unused = noClasses()
        .should().dependOnClassesThat().haveFullyQualifiedName(
            "com.mannschaft.app.common.visibility.ReferenceType")
        .andShould(/* 詳細: PERSONAL_TIMETABLE / FOLLOW_LIST 参照を検出 */);

    /** Resolver は他 Resolver を直接 inject してはならない（循環防止） */
    @ArchTest
    static final ArchRule resolvers_dont_inject_other_resolvers =
        noClasses().that().implement(ContentVisibilityResolver.class)
            .should().dependOnClassesThat().implement(ContentVisibilityResolver.class);

    /**
     * D-17: AbstractContentVisibilityResolver のサブクラスは @Transactional 禁止。
     * CGLIB プロキシ + final テンプレートメソッドの組み合わせで NPE を起こすため。
     * (PR#345 マージ済)
     */
    @ArchTest
    static final ArchRule abstractContentVisibilityResolver_subclasses_must_not_be_transactional =
        noClasses().that().areAssignableTo(AbstractContentVisibilityResolver.class)
            .and().areNotAssignableFrom(AbstractContentVisibilityResolver.class)
            .should().beAnnotatedWith(Transactional.class)
            .orShould().containAnyMethodsThat(annotatedWith(Transactional.class));
}
```

#### Mockito ガードテスト（呼び忘れ検出）

ArchUnit は「依存があるか」しか見ないので、メソッド本体での呼び忘れ防止用に Mockito ベースのガードテストを置く:

```java
@SpringBootTest
class NotificationDispatchVisibilityGuardTest {

    @MockBean private NotificationRepository notificationRepository;
    @MockBean private ContentVisibilityChecker visibilityChecker;
    @Autowired private NotificationDispatchService service;

    @Test
    void dispatchMention_calls_visibility_checker_before_repository_save() {
        when(visibilityChecker.canView(any(), any(), any())).thenReturn(true);

        service.dispatchMention(123L, ReferenceType.BLOG_POST, List.of(1L, 2L, 3L));

        InOrder order = inOrder(visibilityChecker, notificationRepository);
        order.verify(visibilityChecker, atLeastOnce())
            .canView(eq(ReferenceType.BLOG_POST), eq(123L), any());
        order.verify(notificationRepository, atLeastOnce()).save(any());
    }

    @Test
    void dispatchMention_filters_out_non_accessible_users() {
        when(visibilityChecker.canView(any(), any(), eq(2L))).thenReturn(false);
        when(visibilityChecker.canView(any(), any(), or(eq(1L), eq(3L)))).thenReturn(true);

        service.dispatchMention(123L, ReferenceType.BLOG_POST, List.of(1L, 2L, 3L));

        ArgumentCaptor<NotificationEntity> captor = ArgumentCaptor.forClass(NotificationEntity.class);
        verify(notificationRepository, times(2)).save(captor.capture());
        assertThat(captor.getAllValues())
            .extracting(NotificationEntity::getRecipientUserId)
            .containsExactlyInAnyOrder(1L, 3L);
    }
}
```

各通知発行 Service ごとに同様のガードテストを Phase F で配置する。

### 13.6 Phase B〜D の各機能テストカバレッジ目標

- Resolver 単体: line coverage ≧ 90%、branch coverage ≧ 85%
- Mapper: 100% (enum 全値)
- 統合テスト: 各 StandardVisibility に対して member / non-member / owner / admin の最低 4 ケース

### 13.7 テスト総量と工数見積もり

| カテゴリ | 想定件数 | 想定工数 |
|---|---|---|
| Resolver 単体テスト | 17 個 × 平均 15 ケース = 255 ケース | 17 × 0.5d = 8.5 日 |
| Mapper param 化テスト | 17 個 × 平均 5 値 = 85 ケース | 17 × 0.1d = 1.7 日 |
| 統合テスト（実 DB） | 17 個 × 平均 4 ケース = 68 ケース | 17 × 0.4d = 6.8 日 |
| ArchUnit ルール | 4 ルール | 0.5 日 |
| ガードテスト（通知発行 Service） | 10 個 × 2 ケース = 20 ケース | 10 × 0.3d = 3 日 |
| 性能テスト | 5 シナリオ | 1 日 |
| ヘルスチェックテスト | 1 シナリオ | 0.3 日 |
| **合計** | 約 433 テストケース | **約 22 日（≒ 4 週）** |

→ Phase A〜F の 6〜8 週工数のうち、テスト工数は約半分を占める。実装:テスト = **1:1.0〜1.2** 程度。Phase A 内訳 (§12.1) で「A-2 Mapper 群 + テスト 2.5 日」「A-4 テスト基盤 3 日」に既に含まれているのは 5.5 日のみで、残り 16.5 日は Phase B〜D に分散される。

### 13.8 テスト用ユーティリティ `VisibilityCheckerTestSupport`

機能側既存テストで `ContentVisibilityChecker` を `@MockBean` する場合、毎回 `when(...).thenReturn(...)` を書くと API 拡張時に数百テストが一斉に壊れる。これを防ぐため、Phase A 成果物として以下を提供:

```java
package com.mannschaft.app.common.visibility.testsupport;

@TestConfiguration
public class VisibilityCheckerTestSupport {

    /** 全 type / 全 contentId / 全 userId に対して allow（最も多いユースケース） */
    public static void allowAll(ContentVisibilityChecker checker) {
        when(checker.canView(any(), any(), any())).thenReturn(true);
        when(checker.filterAccessible(any(), anyCollection(), any()))
            .thenAnswer(inv -> Set.copyOf(inv.getArgument(1)));
        when(checker.filterAccessibleByType(anyMap(), any()))
            .thenAnswer(inv -> {
                Map<ReferenceType, Collection<Long>> input = inv.getArgument(0);
                return input.entrySet().stream().collect(Collectors.toMap(
                    Map.Entry::getKey, e -> Set.copyOf(e.getValue())));
            });
    }

    /** 全て deny */
    public static void denyAll(ContentVisibilityChecker checker) { /* ... */ }

    /** 特定 type の特定 contentId のみ allow */
    public static void allowFor(ContentVisibilityChecker checker,
                                 ReferenceType type, Set<Long> ids) { /* ... */ }

    /** 特定 userId についてのみ allow（他は deny） */
    public static void allowForUser(ContentVisibilityChecker checker, Long userId) { /* ... */ }

    /** decide() でカスタム DenyReason を返す */
    public static void denyWithReason(ContentVisibilityChecker checker, DenyReason reason) { /* ... */ }
}
```

`TEST_CONVENTION.md` に以下を規約化:
- `ContentVisibilityChecker` を mock するときは必ず `VisibilityCheckerTestSupport` 経由
- 直接 `when()` でスタブする場合は理由をテストクラスのコメントで明記

これにより本基盤 API 進化（例: tenantId 追加）に対する既存テストの脆弱性を低減。

### 13.9 Resolver 結合テストは ContentVisibilityChecker 経由必須 (Phase B 教訓)

**Phase B 教訓** (PR#319 BlogPost が CI green でマージされてしまい、後段 PR#320 で本番経路 NPE が発覚した事例)。

Resolver の結合テスト（`*VisibilityResolverIntegrationTest`）は、**必ず `ContentVisibilityChecker.canView(...)` 経由**で書くこと。Repository を直接呼んで Projection の整合性だけを検証するテストは禁止。

| アンチパターン（禁止） | 推奨（必須） |
|---|---|
| `repository.findVisibilityProjectionsByIdIn(...)` を直接呼んで戻り値を assert | `checker.canView(ReferenceType.X, contentId, userId)` を呼んで boolean を assert |
| Resolver を `@Autowired` で取り出し `resolver.canView(...)` を呼ぶ | `ContentVisibilityChecker` を `@Autowired` し ファサード経由で呼ぶ |

**理由**: Resolver を直接呼ぶと Spring の CGLIB プロキシ経路を踏まないため、D-17 で説明した `@Transactional` 起因の NPE バグが **テストでは検出できない** が **本番で死ぬ**。ファサード経由ならレジストリ → プロキシ → 実装という本番コールパスを忠実に踏めるので、CGLIB 罠を含む組み立てミスがテストで露呈する。

**推奨テンプレート**: `VisibilityCheckerTestSupport` のヘルパに加え、結合テスト用の `VisibilityCheckerIntegrationTestSupport`（実 Bean を `@Autowired` するベースクラス）を Phase A 成果物に同梱。各機能の結合テストはこれを継承して書く。

`TEST_CONVENTION.md` に上記を規約化（Phase B 教訓を踏まえ v0.4 で追記）。

---

## 14. パフォーマンス目標と検証

### 14.1 目標値

| 指標 | 目標 | 測定方法 |
|---|---|---|
| `canView` 単発 | p95 ≦ 30ms | Grafana メトリクス `content_visibility.check.latency{op=canView}` |
| `filterAccessible` (50件) | p95 ≦ 60ms | 同 `{op=filterAccessible}` |
| `filterAccessibleByType` (4 type × 5 件) | p95 ≦ 100ms | F09.8.1 §10.4 と整合 |
| 1 リクエストの SQL 数 (filterAccessible 50件) | ≦ 2 | DataJpaTest + Hibernate Statistics |
| キャッシュヒット率 (テンプレート評価) | ≧ 80% | 既存 `visibilityTemplate` キャッシュ |

### 14.2 ベンチマーク

Phase A 完了時にベースライン測定、Phase B 完了時に目標達成確認、Phase E 完了時に旧ロジック撤去後の劣化なし確認。

ベンチマーク用シナリオ:
- 1000 件 BlogPost / 100 件 Event / 100 件 Schedule のテストデータ
- 100 並列クライアント × 1 分間
- Spring Boot Profile `perf-bench` で実行

### 14.3 性能劣化アラート

Grafana に以下のアラートを追加:
- `content_visibility.check.latency p95 > 200ms` for 5 min → Slack 通知
- `content_visibility.unsupported_reference_type` count > 0 → Slack 通知（コード変更必要のサイン）

---

## 15. 設計判断ログ

### D-1: Strategy + Registry を採用 (✅)

代替案: 単一巨大 if-else / instanceof チェーン / Spring `getBean(...)` 動的解決

**判断**: Strategy + Registry。理由は §4.2 の比較表のとおり。`@Component` 自動収集と `Map<Key, Bean>` パターンが Spring 標準で type-safe。

### D-2: StandardVisibility は 10 値（2026-06-05 W0 で `MEMBERS_AND_ABOVE` 新設）(✅)

候補値の検討:
- `PUBLIC` ✅
- `SCOPE_AFFILIATED` ✅ (旧 `MEMBERS_ONLY` を改名。「直接所属」別軸＝`isMemberOf`)
- `SUPPORTERS_AND_ABOVE` ✅ (閾値・不変)
- `MEMBERS_AND_ABOVE` ✅ (**2026-06-05 新設**。`hasRoleOrAbove("MEMBER")`＝応援者除外)
- `ADMINS_AND_ABOVE` ✅ (旧 `ADMINS_ONLY` を改名。挙動不変)
- `PRIVATE` ✅
- `FOLLOWERS_ONLY` ✅
- `CUSTOM_TEMPLATE` ✅
- `ORGANIZATION_WIDE` ✅
- `CUSTOM` ✅ (escape hatch)
- ❌ `HIDDEN` (PRIVATE と機能的に等価、Mapper で PRIVATE に寄せる)
- ❌ `NAME_ONLY` (Committee 固有、CUSTOM 扱い)
- ❌ `AFTER_CLOSE` (Survey 固有時間軸、CUSTOM 扱い)

**判断（v1.0）**: 当初 9 値で確定。`CUSTOM` は escape hatch として残し、Resolver 内で個別判定。

**判断（2026-06-05 W0 設計統一）**: `_AND_ABOVE` 命名統一に伴い 10 値へ拡張。
- 旧 `MEMBERS_ONLY`（名前と裏腹に SUPPORTER/GUEST 含む直接所属者全員で `SUPPORTERS_AND_ABOVE` より広いという**逆転**があった）を `SCOPE_AFFILIATED` に**改名**して「直接所属」という別軸であることを明確化（挙動不変）。
- 旧 `ADMINS_ONLY` を `ADMINS_AND_ABOVE` に**改名**（挙動不変）。
- 「メンバー以上＝応援者除外」の内輪用途のため `MEMBERS_AND_ABOVE` を**新設**（announcement の同名逆意味の解消＝下記参照）。

これにより閾値ラダーは `PUBLIC > SUPPORTERS_AND_ABOVE > MEMBERS_AND_ABOVE > ADMINS_AND_ABOVE` の一直線になり、`SCOPE_AFFILIATED` のみ別軸。値の追加・削除・改名は本設計書の改訂を伴うこと。詳細は §5.1.5 / §5.1.6。

> **announcement 同名逆意味の解消（背景）**: F02.6 お知らせウィジェットは独自 String カラム `announcement_feeds.visibility` で `'MEMBERS_ONLY'` を「**応援者を除外した内輪お知らせ**」の意味で使っていた（SUPPORTER には返さない＝§6.2）。これは旧 F00 `MEMBERS_ONLY`（直接所属者全員＝SUPPORTER 含む）と**同名なのに逆の意味**であり、両者が「F00 と同一意味論」と称していたのは誤りだった。W0 で F02.6 は正準ラダーの `MEMBERS_AND_ABOVE` を使う、と是正した（DB 値移行は後続 wave）。

### D-3: 既存 enum は当面そのまま残す (✅)

代替案: Phase A で全 enum を `StandardVisibility` 1 つに統一して既存テーブルもマイグレーション。

**判断**: 既存 enum は残す。理由:
- 機能固有の意味（例: Recruitment の SCOPE_ONLY, JobMatching の JOBBER_INTERNAL）を完全に StandardVisibility だけで表せない
- DB マイグレーションのリスクが大きい（19 テーブルの値書き換え）
- Mapper だけで実用上の集約は達成できる
- enum 統廃合は将来のリファクタリング機会で個別判断

### D-4: ContentVisibilityChecker は @Service、Resolver は @Component (✅)

**判断**: ファサードは「業務的振る舞い」なので `@Service`、Strategy は技術的構成要素なので `@Component`。両者とも DI コンテナ管理は同じ。

### D-5: メソッド名は canView / filterAccessible / decide / assertCanView (✅, v0.3 整理)

代替案: `isVisible` / `accessibleIds` / `permitted` / `checkCanView` など。

**判断**:
- `canView()` boolean: AccessControlService の既存メソッド名（`checkMembership` 等）と被らない、F09.8.1 §5.2 で既に使われている表現に揃える
- `filterAccessible()` Set 返し: 「見えるものを残す」意味が直感的、`is_accessible` カラム命名と整合 (F09.8.1)
- `decide()` VisibilityDecision 返し: 監査・デバッグ用詳細判定
- `assertCanView()` void throw: NOT_FOUND は VISIBILITY_004 (404)、それ以外の deny は VISIBILITY_001 (403) を分岐スロー

**v0.3 整理**: v0.2 で「`checkCanView` を `assertCanView` のエイリアスとして併設」と書いたが、第 2 回精査 指摘 10 で「3 種類は混乱を招く」と指摘されたため、**`checkCanView` エイリアスは作らない**。AccessControlService 慣行 (`checkXxx` = void throw) との整合は `assertCanView` 1 つで十分とする。`assertCanView` はメソッド命名の動詞として不自然（`assert` はテストフレームワーク連想）と感じられる場合のみ将来 `requireView` 等への改名軍議を立てる。

§7.4 の API 表も `checkCanView` を削除して整合させる。

### D-6: 未対応 ReferenceType は fail-closed (false 返却) (✅)

代替案: 例外スロー / `Optional<Boolean>` 返却。

**判断**: fail-closed (false)。理由:
- セキュリティ第一（漏らさない）
- 例外スローは呼び出し側に過剰負担、Optional は型安全だが冗長
- メトリクスで検出できるので運用上の見落としは防げる

### D-7: キャッシュは持たず、テンプレート評価キャッシュのみ継承 (✅)

代替案: 全 Resolver に `@Cacheable` を付ける / Redis にキャッシュレイヤを設ける。

**判断**: キャッシュなし。理由:
- メンバーシップ変更の即時反映が必要
- 既存 AccessControlService がキャッシュなしで稼働中
- リクエストスコープのメモ化（§9.3）で同一 Tx 内重複を防げば十分
- 性能問題が顕在化したら Phase 2 で再検討

### D-8: ReferenceType と corkboard_card_reference.reference_type は値一致 (✅)

**判断**: F09.8.1 の DB カラムと値を一致させる。値の同期保証として ArchUnit テストで「Java enum 名 = DB スキーマの定数」を確認。

### D-9: 個別 Resolver は機能パッケージ配下に置く (✅)

代替案: `common/visibility/resolver/` に全 Resolver を集約。

**判断**: 機能パッケージ配下。理由:
- パッケージ依存方向 `feature → common` を維持できる
- 機能凝集度を保つ
- 機能削除時に Resolver も同梱削除できる
- `common` 側に依存逆転が発生しない

### D-10: Mapper は static (Spring Bean ではない) (✅)

**判断**: 純粋関数なので static。`@Component` にすると DI 経由でしか使えず、テスト・パターンマッチが煩雑になる。

### D-11: 通知配信での Resolver 利用は ArchUnit + ガードテストで強制 (✅, v0.2 改訂)

**判断**: 規約だけに任せるとまた漏れる。ArchUnit は静的依存検査しかできないので:
- ArchUnit: `NotificationRepository.save*()` を呼ぶクラスは `ContentVisibilityChecker` に依存する
- Mockito ガードテスト (`*VisibilityGuardTest`): 各通知発行 Service について「save の前に canView が呼ばれている」を `InOrder` で検証
- 両方を併用することで「依存はあるが呼び忘れ」のケースまでカバー

### D-12: ReferenceType の値削除を禁止 (✅, v0.2 追加)

**判断**: enum 値を削除すると DB に残る旧 type 文字列が起動時 valueOf 失敗 → 過去データ全部 fail-closed で利用者実害。値の削除は禁止し、deprecated 化のみ許可:

```java
public enum ReferenceType {
    @Deprecated(since = "v2.0", forRemoval = false)
    OLD_TYPE_NAME,  // 値は残す
    NEW_TYPE_NAME,
    ...
}
```

ヘルスチェック `ReferenceTypeIntegrityCheck` を `@PostConstruct` で実行し、DB の distinct 値と enum の差分を起動時に WARN ログ。

### D-13: SystemAdmin 高速パスをファサードでは持たない (✅, v0.2 追加)

**判断**: 当初案 (v0.1) ではファサード `ContentVisibilityChecker.filterAccessible` で `isSystemAdmin` 早期 return を行い、入力 `ids` をそのまま返す案だった。しかしこれは「存在しない id も accessible として返す」セマンティクスとなり、IDOR 防止 §11.3 の「DB lookup ベース」原則と矛盾し、後段の 404 と整合しない。

代替案: 各 Resolver の `filterAccessible` 内で `findVisibilityProjectionsByIdIn` を実行 → 実存 row のみを対象に、`isSystemAdmin=true` の場合は `evaluate()` を全 true 返却に短絡。これにより SystemAdmin でも実存 ID 集合のみ返却される。コスト差は SQL 1 回分のみで体感差なし。

### D-14: AccessControlService は拡張せず MembershipBatchQueryService を新設 (✅, v0.2 追加)

**判断**: 本基盤に必要なバルク判定 API は `AccessControlService` に直追加せず、新クラス `MembershipBatchQueryService` を `common/visibility/` に置く。理由:
- AccessControlService の責務肥大化を避ける (既に 12 メソッド)
- バルク判定は本基盤専用なので、単発判定とは抽象度が違う
- 既存呼び出し点 (96 ファイル・316 呼び出し) への影響ゼロを保つ

ただし `MembershipBatchQueryService` は `UserRoleRepository` の新規メソッド (`findByUserIdAndScopes`, `findOrganizationIdByTeamIdIn`, `findByUserIdAndOrganizationIdIn`) を追加する。Repository 拡張は不可避。

### D-15: status と visibility の合成を共通基盤で標準化 (✅, v0.2 追加)

**判断**: visibility だけでは「DRAFT/ARCHIVED/DELETED」を表せず、Resolver 各実装者が独自実装するとコピペが status 軸に移動するだけ。`ContentStatus` 標準 enum (DRAFT/SCHEDULED/PUBLISHED/ARCHIVED/DELETED) を導入し、各 Resolver で `visibleByStatus()` を `evaluate()` の前段ガードとして必ず実行する規約を §7.5 に明記。

### D-16: Resolver は他 Resolver を直接 inject せず ContentVisibilityChecker 経由 (✅, v0.2 追加)

**判断**: コルクボードカードのように「コンテナ + 複数 reference」型のコンテンツの Resolver は、内部で他 type の判定を呼ぶ必要がある。Spring の循環依存と評価ループを避けるため:
- Resolver は `ContentVisibilityResolver` 型のフィールドを持たない（ArchUnit で強制）
- 必要な場合は `ContentVisibilityChecker` を inject
- 再帰呼び出しの深度上限 3 で `IllegalStateException`

### D-17: AbstractContentVisibilityResolver のサブクラスは @Transactional 禁止 (✅, v0.4 追加)

**Phase B 教訓** (PR#320/321 で発覚 → PR#344/347 で根治済、ArchUnit ガード PR#345 マージ済)。

**判断**: `AbstractContentVisibilityResolver` のサブクラス（個別 Resolver 実装）には `@Transactional`（クラスレベル / メソッドレベル問わず）を **付けてはならない**。

**根本原因の連鎖**:

1. `@Transactional` を付与した Spring Bean は、Spring が **CGLIB プロキシ化** する（インタフェース実装でない場合の標準挙動）。
2. CGLIB プロキシは Objenesis でコンストラクタを bypass してインスタンスを生成するため、プロキシインスタンス自体の **フィールドはすべて `null`** になる（プロキシは委譲先 target に転送するだけが本来の責務）。
3. ところが `AbstractContentVisibilityResolver.canView` 等のテンプレートメソッドは `final` 宣言されており、**CGLIB が override できない**。
4. 結果として `final` メソッド内の処理は **プロキシインスタンス上で（target ではなく）実行** される。
5. プロキシインスタンスのフィールドは null なので、`this.membershipBatchQueryService` 等の参照が **`NullPointerException`** で死ぬ。

**正しい配置**:

- トランザクション境界は **下層の Repository / `MembershipBatchQueryService` が自前で持つ** ため、Resolver 自体に `@Transactional` は **不要**。
- どうしても Resolver スコープでトランザクションを張りたい場合は、`final` を解除するのではなく **別 Service クラスに切り出して** `@Transactional` をそちら側に付ける。

**強制機構**:

- ArchUnit ルール `abstractContentVisibilityResolver_subclasses_must_not_be_transactional` を §13.5 に追加（PR#345 マージ済）。
- クラス自身およびメソッド両方に `@Transactional` 付与禁止を検査。

**実例**: PR#320 (BlogPostVisibilityResolver) / PR#321 (EventVisibilityResolver) で同症状発覚 → PR#344/347 で `@Transactional` 削除により根治。

---

## 16. 見送り事項 (Out of Scope)

### 16.1 本基盤に含めない設計判断

| 項目 | 理由 | 将来扱い |
|---|---|---|
| Visibility enum の DB レベル統一 | リスク大、既存テーブル 19 個の書き換え | 別軍議で個別検討 |
| フロントエンドの可視性 UI 統一 | 機能ごとの UI コンセプトが多様 | F02.x の延長で別途 |
| ロール定義そのものの見直し | F01.2 の責務、本基盤と独立 | 必要に応じて別軍議 |
| 監査ログの保存先一元化 | 既存 AuditLogService がある | F04.x の延長で別途 |
| 横断検索 API の権限フィルタ統一 | 検索基盤側の課題 | 検索リファクタ時に本基盤を使う |
| **多テナント isolation** | Mannschaft が単一テナント前提のため | §17 Q14 で道筋のみ示す。実施時は v2.0 メジャー改訂相当 |

### 16.2 本基盤の Phase 1 対象としない visibility enum

| Enum | Phase 1 対象外の理由 | 将来扱い |
|---|---|---|
| `OnlineVisibility` | コンテンツではなくユーザー属性 | 永久対象外。既存 ContactService 内のまま |
| `OrganizationProfileVisibility` (Record) | フィールド別フラグ、構造が異質 | 永久対象外。既存 OrganizationExtendedProfileService 内のまま |
| `DashboardWidgetMinRole` | コンテンツではなく UI ウィジェット | 永久対象外。F02.2.1 の `RoleResolver` のまま |
| `FollowListVisibility` | リスト全体可否でコンテンツ単位ではない | **Phase 2 予約**: `FOLLOW_LIST` を ReferenceType に追加（フォロー一覧を corkboard で引用するユースケース対応）|
| `PersonalTimetableVisibility` | FAMILY_SHARED が特殊（family_team メンバー判定） | **Phase 2 予約**: `PERSONAL_TIMETABLE` を ReferenceType に追加（F03.15 個人時間割の Mention 配信対応） |

「Phase 2 予約」の項目は v0.2 時点で:
- `ReferenceType` enum には先行定義（§3.3）
- Resolver 未実装のため `canView` 呼び出しは fail-closed
- §13.5 ArchUnit `phase2_reserved_types_unused` ルールで「Phase 1 では呼び出し禁止」を強制

### 16.3 Phase 1 では実装しない API

| API | 理由 |
|---|---|
| `Set<Long> filterEditable(...)` | 編集権限は別概念（Phase 2 候補） |
| `boolean canCreate(...)` | 作成権限は別概念 |
| `Stream<Long> filterAccessibleStream(...)` | 必要性が見えてから |
| 非同期 API (`Mono<Set<Long>>`) | プロジェクトが Reactive ではない |

---

## 17. 未解決問題 (Open Questions)

### Q1: 未認証ユーザー (userId=null) の扱い（マスター裁可済）

**論点**: PUBLIC コンテンツは未認証でも見せるべきか？

**選択肢**:
- (A) `userId=null` → 常に false (fail-closed 一貫)
- (B) `userId=null` → PUBLIC のみ true、他は false
- (C) `userId=null` → IllegalArgumentException

**マスター裁可 (2026-05-04)**: **(B) を採用**。Mannschaft は未認証（アカウント無し・未ログイン）の閲覧者にも PUBLIC コンテンツは公開する方針。

#### 実装規約

`AbstractContentVisibilityResolver.visibleByVisibility` の冒頭に:

```java
if (viewerUserId == null) {
    // 未認証: PUBLIC のみ通す。それ以外は fail-closed
    StandardVisibility std = toStandard((V) row.visibility());
    return std == StandardVisibility.PUBLIC
        && toContentStatus(row) == ContentStatus.PUBLISHED;
}
```

`MembershipBatchQueryService.snapshotForUser` も `userId=null` の場合は `UserScopeRoleSnapshot.empty()` を即返却（DB アクセスなし）。

#### セキュリティ補足

- `PRIVATE` / `SCOPE_AFFILIATED` / `SUPPORTERS_AND_ABOVE` / `MEMBERS_AND_ABOVE` / `ADMINS_AND_ABOVE` / `CUSTOM_TEMPLATE` / `FOLLOWERS_ONLY` / `ORGANIZATION_WIDE` はすべて未認証では false（fail-closed）
- `status != PUBLISHED` のコンテンツは未認証では一律不可視（DRAFT/SCHEDULED は author 必須、author=null=未認証 では一致不能）
- 監査ログ §11.4 の `userId` フィールドは未認証時 `"anonymous"` 文字列で記録（NPE 回避）

**決着**: ✅ 確定（v1.0、マスター裁可済）。

> **F19.1 連携追記（2026-05-18）**: 本ガイドラインの実装例として F19.1 公開チーム・組織ページを参照。未認証ユーザーが PUBLIC チーム / 組織 / 公開投稿を閲覧可能になるエンドポイント群（`/api/v1/public/**`）は本ガイドラインに準拠する。詳細: `F19.1_public_pages_identity_disclosure.md` §10。

### Q2: 「権限なし」と「存在しない」の HTTP レスポンス区別

**論点**: 既存 Mannschaft の慣行はどちら？

**選択肢**:
- (A) 統一して 404 (情報漏洩防止、セキュアだが UX 悪い)
- (B) 区別して 403 / 404 (UX 良いが、リソース存在情報が漏れる)

**現状方針 (v0.1)**: 既存 `BusinessException` の慣行に合わせる（要調査）。`ContentVisibilityChecker` は判定結果のみ返し、HTTP コード変換は呼び出し側 Controller の責務。

**決着**: ▶ Phase A 着手前に既存 ErrorCode 一覧を確認して確定。

### Q3: VisibilityTemplateEvaluator の REGION_MATCH 未実装

**論点**: 既存 `VisibilityTemplateEvaluator` の `REGION_MATCH` ルール型が未実装（コメント記載）。本基盤は REGION_MATCH 含むテンプレートをどう扱う？

**現状方針 (v0.1)**: REGION_MATCH を含むテンプレートは現状 false 評価のまま（現行と同挙動）。本基盤の責務外として F01.7 側で対応。

**決着**: ▶ 既知の現状追認、Phase A 影響なし。

### Q4: バッチ判定の上限件数

**論点**: `filterAccessible(refType, ids, userId)` の `ids.size()` に上限を設けるか？

**選択肢**:
- (A) 上限なし（呼び出し側責務）
- (B) 1000 件で警告ログ
- (C) 1000 件超過は IllegalArgumentException

**現状方針 (v0.1)**: (B) 1000 件で WARN ログ + Micrometer で記録。それ以上の制限なし。

**決着**: ▶ Phase A 着手で確定。

### Q5: Phase E のリスク管理

**論点**: 既存 Service の重複コードを削除する Phase E は、テストカバレッジが薄い機能で予期しない挙動変更を起こすリスクがある。

**現状方針 (v0.1)**:
- Phase E は機能ごとに独立 PR 化
- 各 PR でリグレッションテスト（既存 E2E + 機能網羅 unit）必須
- 不安が残る機能は Phase E をスキップして Resolver の追加経路だけ残す（重複コードを残してでも安全策）

**決着**: ▶ Phase E 着手時に各機能の判断、設計時点では方針のみ確定。

### Q6: `Map<ReferenceType, Set<Long>>` の戻り値で「存在しない ID」を区別するか

**論点**: 入力 ID が DB に存在しない場合、戻り値の Set に含まれない。これと「存在するが権限なし」が区別できない。

**現状方針 (v0.1)**: 区別しない（fail-closed と同じ理由）。デバッグが必要なケースは `decide()` で個別取得する。

**決着**: ▶ 確定。

### Q7: `userId` が System Admin の場合の高速パス（v0.2 で確定）

**論点**: System Admin はすべて見えるので、Resolver 内で都度判定するのは無駄。

**v0.2 確定**: ファサードでは早期 return しない。各 Resolver の `filterAccessible` 内で `findVisibilityProjectionsByIdIn` を実行 → 実存 row を取得 → `snapshot.isSystemAdmin()` で短絡。これにより:
- 「存在しない ID は返さない」セマンティクスを維持（IDOR 防止 §11.3 と整合）
- コスト差は SQL 1 回分のみで体感差なし
- §15 D-13 にも記録

**決着**: ✅ 確定（v0.2）。

### Q8: status × visibility の合成方針（v0.2 で確定）

**論点**: 削除済み・下書き・公開予約中・アーカイブ済みコンテンツの可視性をどう扱うか。

**v0.2 確定**: `ContentStatus { DRAFT, SCHEDULED, PUBLISHED, ARCHIVED, DELETED }` を共通基盤で標準化。各 Resolver は `visibleByStatus()` を `evaluate()` の前段ガードとして必ず実行 (§7.5)。判定ルール:
- `DELETED`: 誰でも不可視（fail-closed）
- `ARCHIVED`: 著者本人（PERSONAL か、そのスコープに今も所属）またはスコープの DEPUTY_ADMIN 以上のみ可視（2026-11-27 マスター決定、戦役 Z-A PR4 で変更。スコープを抜けた著者は自分の記事も見られない。SystemAdmin に特権は無い。拒否理由は NOT_OWNER で不在と同じ応答）
- `DRAFT/SCHEDULED`: author のみ可視（SystemAdmin に特権は無い）
- `PUBLISHED`: visibility 評価へ進む

**決着**: ✅ 確定（v0.2）。§7.5、§15 D-15 参照。

### Q9: AccessControlService 拡張先の方針（v0.2 で確定）

**論点**: 本基盤に必要なバルク判定 API を AccessControlService に直接追加するか、新クラスを置くか。

**v0.2 確定**: 新クラス `MembershipBatchQueryService` を `common/visibility/` に置く。AccessControlService 既存メソッドは触らない。`UserRoleRepository` には新規 3 メソッド追加。

**決着**: ✅ 確定（v0.2）。§10.2、§15 D-14 参照。

### Q10: Resolver 同士の循環参照リスク（v0.2 で方針確定）

**論点**: コルクボードカード Resolver のような「コンテナ型」が他 Resolver を呼ぶとき、循環依存・評価ループ・スタック深度のリスクがある。

**v0.2 方針**:
- Resolver は他 Resolver を直接 inject しない（ArchUnit `resolvers_dont_inject_other_resolvers` で強制）
- 必要時は `ContentVisibilityChecker` をフィールドで保持（Spring lazy init で循環回避）
- 再帰呼び出しの深度上限 3、超過で `IllegalStateException`
- `RequestScoped` の `RecursionDepthCounter` Bean で深度管理

**決着**: ✅ 方針確定（v0.2）。実装詳細は Phase A 着手時に微調整。§15 D-16 参照。

### Q11: バッチ判定の API シグネチャ拡張

**論点**: 現状 `filterAccessible(ReferenceType, ids, userId)` は「複数 contentId × 1 userId」だが、Mention 配信では「1 contentId × 複数 userId」が必要。逆向き API を追加するか?

**現状方針 (v0.2)**: Phase A は現行 API のみ。Mention 配信側で `userIds.stream().filter(uid -> canView(...))` と書く。これが N+1 を起こすか性能テストで確認し、深刻なら Phase 2 で `filterAccessibleViewers(ReferenceType, contentId, userIds)` API を追加。

**決着**: ▶ Phase A 完了後の性能ベンチマーク結果で判断。

### Q12: AuditLogService への永続化方針

**論点**: visibility deny 時の監査ログを既存 AuditLogService に永続化するか、ログ出力のみで集約基盤に流すか。

**現状方針 (v0.2)**: Phase A 着手時に AuditLogService の API・テーブル設計を確認。候補:
- (A) 全 deny を AuditLogService に永続化（攻撃調査・コンプライアンス）
- (B) deny は WARN ログ + Loki 集約のみ、AuditLogService への永続化はしない
- (C) センシティブな visibility (PRIVATE/CUSTOM_TEMPLATE) のみ永続化

**決着**: ▶ Phase A 着手前に既存 AuditLogService 確認後に確定。

### Q13: SUPPORTERS_AND_ABOVE 等の機能別意図確認

**論点**: §5.2 対応表で `SUPPORTERS_ONLY → SUPPORTERS_AND_ABOVE` 等のマッピングが、各機能の本来意図（例: 「SUPPORTER のみ単独」を意図していたか）と一致するか不明。

**現状方針 (v0.3)**: Phase A 着手前に各機能オーナーへヒアリングを実施し、意図確認:
- Recruitment: `SUPPORTERS_ONLY` の本来意図は SUPPORTER 単独か、MEMBER 含むか
- JobMatching: `TEAM_MEMBERS_SUPPORTERS` の SUPPORTER 含意
- CMS: `SUPPORTERS_AND_ABOVE` で MEMBER を含む意図かどうか

意図が「SUPPORTER 単独」の機能があれば、`StandardVisibility.SUPPORTERS_EXCLUSIVE` の追加または `CUSTOM` 個別処理を検討（§5.1.3 値追加コスト評価込み）。

**2026-06-05 W0 部分決着**: 本論点のうち「**応援者を含めるか／除くか**」の軸は `_AND_ABOVE` 統一で正準化した。
- 「SUPPORTER 以上（MEMBER も含む）」を意図する機能 → `SUPPORTERS_AND_ABOVE`（不変）
- 「**メンバー以上＝応援者を除外** した内輪」を意図する機能 → 新設 `MEMBERS_AND_ABOVE`
- 「直接所属していれば誰でも（応援者・GUEST 含む）」→ `SCOPE_AFFILIATED`

判定が曖昧な既存機能は**現状維持＝挙動不変に倒す**（§5.1.6）。残る「SUPPORTER **単独**（MEMBER も除外）」の需要は現状確認されておらず、必要が出た時点で `CUSTOM` または別値追加軍議とする。

**決着**: 応援者の包含軸は ✅ 確定（W0 / §5.1.5）。「SUPPORTER 単独」需要の有無のみ ▶ 各機能オーナーヒアリング継続。

### Q14: 多テナント isolation への対応道筋（道筋のみ示す）

**論点**: 将来 Mannschaft が複数テナント (法人別 isolation) に拡張された場合、本基盤はどう対応するか。

**v0.3 道筋**: Phase 1 では対応しない。将来対応する場合の改修範囲:
- `ScopeKey` を `TenantScopeKey(tenantId, scopeType, scopeId)` に拡張
- 全 17 Mapper の Projection IF 改修
- 全 13 Resolver の loadProjections / Repository クエリ全変更（tenantId 条件追加）
- `MembershipBatchQueryService` のシグネチャ拡張
- `UserScopeRoleSnapshot` に tenantId 軸追加

これは本基盤の根本構造を変えるレベル。実施時は v2.0 メジャー改訂相当として、**専用軍議の起票・既存 PR の凍結・全 Resolver 同時改修** が必要。

早期に「対応していない」を明文化することで、後から「多テナント化したい」軍議が立つ際の手戻りリスクを可視化。

**決着**: ✅ 道筋確定（v0.3）。Phase 1 対象外。

### Q15: 通知・アラート閾値の現実妥当性

**論点**: §9.4 / §11.4 / §14.3 のメトリクス・Slack アラート閾値が現実的か（false positive、アラート疲れ）。

**現状方針 (v0.3)**:
- Phase A 完了時にベースライン測定（1 sprint）
- ベースラインを元に閾値を確定し §11.4 / §14.3 を改訂
- `unsupported_reference_type > 0` のアラートは Phase A 完了後 1 週間 disable（DB 整合性確認後 enable）

**決着**: ▶ Phase A 完了後 1 sprint で確定。

### Q1〜Q6 (v0.1 から継続)

§17 (v0.2) では Q1〜Q6 を以下のように更新:
- **Q1** 未認証ユーザー: 現状 fail-closed (A)、PUBLIC ページ未認証アクセスのユースケース確認待ち → ▶ マスター裁可
- **Q2** 「権限なし」と「存在しない」の HTTP 区別: §7.4 で 403/404 を `DenyReason` 単位で分岐スローする方針に確定。Controller 側で 404 マスクするかは個別判断 → ✅ 方針確定
- **Q3** REGION_MATCH 未実装: 現行追認 → ✅ 確定
- **Q4** バッチ件数上限: 1000件 WARN ログ → ✅ 確定
- **Q5** Phase E のリスク: 機能ごと独立 PR、不安なら Phase E スキップ → ✅ 方針確定
- **Q6** 「存在しない ID」の区別: しない（fail-closed と同じ） → ✅ 確定

---

## 18. 精査履歴

| 回 | 観点 | 指摘数 | 反映状況 |
|---|---|---|---|
| 第 1 回 | セキュリティ・見落とし観点 | **14 件** (Critical 4 / High 8 / Medium 1 / Low 1) | **全件反映済み (v0.2)** |
| 第 2 回 | 保守性・拡張性・運用観点 | **17 件** (Critical 0 / High 6 / Medium 9 / Low 2) | **全件反映済み (v0.3)** |

### 第 1 回精査結果と反映状況（2026-05-04 実施）

| # | 観点 | 指摘 | 反映先 | 重要度 |
|---|---|---|---|---|
| 1 | セキュリティ/IDOR | SystemAdmin 高速パスが contentId 実存検証をスキップ | §4.5 書き換え、§15 D-13、§17 Q7 確定 | Critical |
| 2 | セキュリティ/網羅 | 通知配信の Resolver 必須利用リストに ChatMessage / Comment / Reaction / FileSharing 系が漏れ | §11.1 表拡張、§13.5 ArchUnit を依存ベース検査に変更、Phase A 棚卸し義務付け | Critical |
| 3 | N+1 | MEMBERS_ONLY の評価が異 scopeId 混在で N+1 (filterAccessible 内) | §4.5 を `MembershipBatchQueryService.snapshotForUser` ベースに書き換え、§13.4 性能テストに混在シナリオ追加 | Critical |
| 4 | セマンティクス | status × visibility の交差が完全に未定義 | §7.5 新章追加、`ContentStatus` 標準化、§15 D-15、§17 Q8 確定 | Critical |
| 5 | セマンティクス | 親スコープ（ORG）連鎖ルール未定義 | §5.1.1 親スコープ解決規約、§11.6 連鎖ルール、`ScopeAncestorResolver` 新設 | High |
| 6 | セマンティクス | SUPPORTERS_AND_ABOVE の包含順位がコードと文書で矛盾の可能性 | §5.1 包含定義を明示、各機能の意図確認を §17 Q8 で継続 | High |
| 7 | セキュリティ | 未対応 ReferenceType の DB 由来データへの脆弱性、cardinality 爆発 | §11.2 ヘルスチェック追加、§15 D-12 値削除禁止 | High |
| 8 | 後方互換 | AccessControlService「メソッド追加なし」が現実的に守れない | §10.2 を新規 `MembershipBatchQueryService` 設置に書き換え、§15 D-14、§17 Q9 確定 | High |
| 9 | マッピング | PersonalTimetable/FollowList を Phase 1 対象外にすると Mention 漏れ温床 | §16.2 で Phase 2 予約に格上げ、§3.3 ReferenceType に先行定義、§13.5 ArchUnit で Phase 1 利用禁止 | High |
| 10 | マッピング | ChatMessage/Comment/Document/FileAttachment が ReferenceType に欠 | §3.3 で 13→17 種に拡張、Phase 割当を再考 | High |
| 11 | API | assertCanView と canView/filterAccessible の「存在しない vs 権限なし」区別不一致 | §7.4 に `VISIBILITY_004 (404)` 追加、`DenyReason` 単位で分岐、`checkCanView` エイリアス追加、§17 Q2 確定 | High |
| 12 | テスト | ArchUnit が依存しか見ず「呼び忘れ」を検出不可 | §13.5 に Mockito ガードテスト `*VisibilityGuardTest` 追加、`InOrder` で save 前 canView を検証 | High |
| 13 | セキュリティ | 監査ログが攻撃検知に不十分（IP/UA/sessionId/requestId なし） | §11.4 を MDC ベースに書き換え、PRIVATE/CUSTOM_TEMPLATE 成功時の opt-in 記録、Slack アラート、§17 Q12 | High |
| 14 | アーキ | Resolver 同士の循環参照リスクが未解決 | §17 Q10 確定、§15 D-16、§13.5 ArchUnit で他 Resolver 直接 inject 禁止 | Medium |

### 第 2 回精査結果と反映状況（2026-05-04 実施）

| # | 観点 | 指摘 | 反映先 | 重要度 |
|---|---|---|---|---|
| 1 | 保守性 | §4.5 サンプルが「30 行」と矛盾、抽象基底クラスの不在 | §4.6 `AbstractContentVisibilityResolver` 新設、Resolver 本体 25 行で完結 | High |
| 2 | 保守性 | §6.3「30 行で完結」が付随作業を隠蔽 | §6.3.1 最小手順 / §6.3.2 完全手順 (12 ステップ) に分割 | High |
| 3 | 拡張性 | StandardVisibility 値追加コストの記述欠落 | §5.1.3 値追加コスト表新設 | Medium |
| 4 | 保守性 | 機能側 enum 改廃時のフロー文書化欠落 | §5.4 機能側 enum 改廃時の手順 新設 (7 ステップ) | High |
| 5 | 段階移行 | Phase A 工数 1 週が著しく過小 | §12.1 全体 4〜5週→6〜8週、Phase A 1週→2〜3週、A-1〜A-8 内訳追加 | High |
| 6 | 段階移行 | visibility 概念新設機能の扱い未文書化 | §3.3 表に「visibility 戦略」列追加、§12.3.1 新設 | High |
| 7 | 段階移行 | Phase E の機能別リスク評価がフラット | §12.6.1 機能別リスク評価マトリクス（13 機能 × リスク・着手順・FF 要否） | Medium |
| 8 | テスト | テスト総量見積もり欠落 | §13.7 約 433 ケース・約 22 日（≒ 4 週）の内訳表 | Medium |
| 9 | テスト | DataJpaTest + Hibernate Statistics の脆弱性 | §13.4 `SqlIntentCounter` 導入、Testcontainers 化、許容バッファ +1、異 scopeId シナリオ追加 | Medium |
| 10 | 命名 | `checkCanView` エイリアスが規約矛盾 | §15 D-5 改訂で `assertCanView` のみ提供、`checkCanView` は作らない、§7.4 整合修正 | Medium |
| 11 | 拡張性 | 多テナント拡張時の API 拡張余地未検討 | §16.1 に「多テナント Out of Scope」追加、§17 Q14 で道筋明文化 | Low |
| 12 | 拡張性 | CUSTOM 値の運用上限規約欠落 | §5.1.4 CUSTOM 利用の運用規約（30% 上限・新規禁止・コード上限・メトリクス） | Medium |
| 13 | 運用 | VISIBILITY_001〜004 の i18n 規約欠落 | §7.4 表に ja メッセージ案追加、§7.4.1 i18n 要件（6 言語必須）新設 | Medium |
| 14 | テスト | テスト用ユーティリティ `VisibilityCheckerTestSupport` の不在 | §13.8 新設、Phase A 成果物に追加、TEST_CONVENTION.md 規約化 | High |
| 15 | ドキュメント | `.claudecode.md` 章番号確認欠落 | Phase A タスク (A-8) に「`.claudecode.md` の現行章番号確認 → 空き番号確定」を含む旨追記 | Low |
| 16 | 運用 | メトリクス・アラート閾値の整合性・現実性 | §9.4 表に `denied` / `custom_dispatch_count` 追加、§17 Q15 で Phase A 完了後ベースライン測定 | Medium |
| 17 | ドキュメント | 付録 A シーケンス図が v0.2 改訂を反映していない | A.1 / A.2 を v0.3 完全反映に書き直し（snapshotForUser 追加、SystemAdmin 短絡 Resolver 内、status × visibility ガード、Phase 2 性能改善コメント） | Medium |

**v0.3 反映完了。第 2 回精査全件反映済み。設計書 🟢 設計完了 確定可。**

### 残 Open Questions の決着状況（v0.3 時点）

| Q | 内容 | 状態 |
|---|---|---|
| Q1 | 未認証ユーザー扱い | ✅ 確定（マスター裁可、PUBLIC のみ閲覧可、status=PUBLISHED 限定） |
| Q2 | 「権限なし」と「存在しない」の HTTP 区別 | ✅ 確定（§7.4: VISIBILITY_004 追加で 403/404 分岐スロー） |
| Q3 | REGION_MATCH 未実装 | ✅ 確定（現状追認） |
| Q4 | バッチ件数上限 | ✅ 確定（1000 件 WARN ログ） |
| Q5 | Phase E のリスク管理 | ✅ 方針確定（§12.6.1 機能別マトリクス） |
| Q6 | 「存在しない ID」の区別 | ✅ 確定（区別しない） |
| Q7 | SystemAdmin 高速パス | ✅ 確定（v0.2 / §15 D-13） |
| Q8 | status × visibility 合成 | ✅ 確定（v0.2 / §7.5） |
| Q9 | AccessControlService 拡張先 | ✅ 確定（v0.2 / 新クラス MembershipBatchQueryService） |
| Q10 | Resolver 同士の循環参照 | ✅ 方針確定（§D-16） |
| Q11 | バッチ判定 API シグネチャ拡張 | ▶ Phase A 完了後の性能ベンチマーク結果で判断 |
| Q12 | AuditLogService 永続化方針 | ▶ Phase A 着手前に既存 AuditLogService 確認後確定 |
| Q13 | SUPPORTERS_AND_ABOVE 等の機能別意図確認 | ▶ Phase A 着手前に機能オーナーヒアリング |
| Q14 | 多テナント isolation 道筋 | ✅ 道筋確定（v0.3 / Phase 1 対象外） |
| Q15 | 通知・アラート閾値の妥当性 | ▶ Phase A 完了後 1 sprint で確定 |

**マスター裁可待ち項目**: なし（Q1 確定済）。Q11/Q12/Q13/Q15 は Phase A 着手前後の調査・確認で確定可（ヒアリング対象が明確）。

---

## 19. 関連ファイル一覧

### 19.1 新規作成

#### Phase A
```
backend/src/main/java/com/mannschaft/app/common/visibility/
├── ContentVisibilityChecker.java
├── ContentVisibilityResolver.java               # Strategy interface
├── AbstractContentVisibilityResolver.java       # 共通テンプレート (§4.6)
├── ReferenceType.java
├── StandardVisibility.java
├── ContentStatus.java                           # §7.5 status 標準化
├── VisibilityProjection.java                    # 共通 IF
├── VisibilityDecision.java
├── DenyReason.java
├── ScopeKey.java
├── UserScopeRoleSnapshot.java
├── MembershipBatchQueryService.java             # §10.2 新設
├── ScopeAncestorResolver.java                   # §5.1.1 親 ORG 解決
├── FollowBatchService.java                      # FOLLOWERS_ONLY 用
├── VisibilityErrorCode.java
├── VisibilityMetrics.java
├── MembershipQueryCache.java                    # @RequestScope
├── ReferenceTypeIntegrityCheck.java             # @PostConstruct ヘルスチェック
├── RecursionDepthCounter.java                   # @RequestScope (§D-16)
├── package-info.java
├── testsupport/
│   └── VisibilityCheckerTestSupport.java       # §13.8 テスト用ユーティリティ
└── mapping/
    ├── package-info.java
    ├── CmsVisibilityMapper.java
    ├── EventVisibilityMapper.java
    ├── ActivityVisibilityMapper.java
    ├── TournamentVisibilityMapper.java
    ├── TimetableVisibilityMapper.java
    ├── MemberPageVisibilityMapper.java
    ├── ProjectVisibilityMapper.java
    ├── ScheduleVisibilityMapper.java
    ├── RecruitmentVisibilityMapper.java
    ├── JobMatchingVisibilityMapper.java
    ├── AlbumVisibilityMapper.java
    ├── OrgVisibilityMapper.java
    ├── CommitteeVisibilityMapper.java
    ├── SurveyResultsVisibilityMapper.java
    ├── SurveyUnrespondedVisibilityMapper.java
    ├── ConfirmableUnconfirmedVisibilityMapper.java
    └── MatchingVisibilityMapper.java

backend/src/test/java/com/mannschaft/app/common/visibility/
├── ContentVisibilityCheckerTest.java
├── VisibilityArchitectureTest.java              # ArchUnit
├── perf/
│   └── VisibilityCheckerPerformanceTest.java
└── mapping/
    └── (各 Mapper の param 化テスト 17 個)
```

#### Phase B〜D
```
backend/src/main/java/com/mannschaft/app/cms/visibility/BlogPostVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/event/visibility/EventVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/activity/visibility/ActivityResultVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/schedule/visibility/ScheduleVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/social/visibility/TimelinePostVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/social/visibility/BulletinThreadVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/tournament/visibility/TournamentVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/recruitment/visibility/RecruitmentListingVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/jobmatching/visibility/JobPostingVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/survey/visibility/SurveyVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/gallery/visibility/PhotoAlbumVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/team/visibility/TeamVisibilityResolver.java
backend/src/main/java/com/mannschaft/app/organization/visibility/OrganizationVisibilityResolver.java

(各々の test, projection, integration test も同パッケージに配置)
```

### 19.2 改修（Phase E）

| ファイル | 変更内容 |
|---|---|
| `cms/service/BlogPostService.java` | `isVisibleTo` 削除、`visibilityChecker` 経由に置換 |
| `event/service/EventService.java` | 同上 |
| `team/service/TeamExtendedProfileService.java` | 重複 if 削除 |
| `organization/service/OrganizationExtendedProfileService.java` | 同上 |
| `gallery/service/PhotoAlbumService.java` | 未実装の visibility フィルタ実装 |
| `survey/service/SurveyService.java` | ResultsVisibility/UnrespondedVisibility の判定実装 |
| `schedule/service/ScheduleService.java` | visibility フィルタ追加 |
| `recruitment/service/RecruitmentListingService.java` | Phase 2 留保コードを実装 |
| (他 Phase B〜D 対象機能の Service) | Resolver 経由に切り替え |

### 19.3 改修（Phase F: セキュリティ漏れ修正） — v0.3 実態反映

**Phase F 着手前の grep 棚卸し結果 (2026-05-04)**: 実コードベースを精査した結果、
v0.2 の予測表 (5 Service 表) と現実の Mannschaft 実装が乖離していることが判明した。

- v0.2 で挙げた `MentionDetectionService` / `CirculationDocumentService` /
  `TimelinePostService.notifyMentioned` / `BulletinReplyService.notifyParticipants`
  はクラス自体が存在しない、または通知発行ロジックを持たない (該当 Service は
  CRUD のみ実装)
- 実際に `NotificationRepository.save*` を呼ぶ Service は **`NotificationService.createNotification`
  ただ 1 つ**で、他の通知発行はすべて `NotificationHelper` または直接
  `NotificationService` を経由する **中央集約構造**
- 配信は `NotificationDispatchService.dispatch` が単独で担う

このため Phase F は「中央集約された 5 ヶ所」を改修対象とする。これにより
全通知が単一ポイントでガードされる根治治療となる。

| 改修対象ファイル | 変更内容 | 役割 |
|---|---|---|
| `common/visibility/NotificationSourceTypeMapper.java` | 新規作成。`sourceType` 文字列 → `ReferenceType` の対応表 | 中央マッピング |
| `notification/service/NotificationService.java` | `createNotification` の先頭で `canView` ガード。deny の場合 null 返却で通知作成スキップ | 中央作成 API |
| `notification/service/NotificationDispatchService.java` | `dispatch` の先頭で `canView` ガード (二重防御)。null 通知は no-op | 中央配信 API |
| `notification/service/NotificationHelper.java` | `notifyAll` の前段で `filterAccessible` 相当の絞込。`notify` は `createNotification` の null 返却を判定して dispatch スキップ | 一括ファサード |
| `todo/batch/TodoDueReminderBatch.java` | `notifyAssignees` で `createNotification` の null 返却時に `dispatch` スキップ | 呼出元代表例 |

**fail-soft 原則 (Phase F 専用)**: §11.2 では未対応 ReferenceType に対して
fail-closed (false 返却) が原則だが、通知発行側で同じ運用をすると Resolver 未配備の
sourceType (例: `MEMBER_PAYMENT`、`JOB_CONTRACT`) すべての通知が一斉に止まる
破壊的変更となる。本 Phase ではマッピング不在の sourceType は
`Optional.empty()` で「visibility 判定対象外」として通過させ、Resolver 配備済の
type だけ厳格にガードする漸進的アプローチを採用。Phase B 以降で Resolver が
順次配備されるたびに自動的にガード対象が拡張される。

**ArchUnit + Mockito ガードテスト**:
- `common/visibility/architecture/NotificationVisibilityArchitectureTest.java`
  (新規) — `NotificationRepository.save*` 呼出側 = `ContentVisibilityChecker`
  依存必須 + `NotificationDispatchService` の checker 依存必須を強制
- `common/visibility/guard/NotificationServiceVisibilityGuardTest.java` (新規)
  — InOrder + ArgumentCaptor で `canView → save` の順序検証
- `common/visibility/guard/NotificationDispatchServiceVisibilityGuardTest.java`
  (新規) — 配信ガードの InOrder 検証
- `common/visibility/guard/NotificationHelperVisibilityGuardTest.java` (新規)
  — `notifyAll` の `filterAccessible` 動作検証 + ArgumentCaptor で deny ユーザー除外確認

### 19.4 ドキュメント追記

| ファイル | 追記内容 |
|---|---|
| `backend/.claudecode.md` | **章番号確認の上**、空き番号として「ContentVisibilityResolver の使用ルール」を追記（v0.3 時点で §29 想定だが Phase A の A-8 工程で現行最終章を確認後に確定）。CUSTOM 利用規約 (§5.1.4)・機能側 enum 改廃手順 (§5.4) も含む |
| `backend/BACKEND_CODING_CONVENTION.md` | 新規 Resolver 実装手順、Mapper の規約 |
| `TEST_CONVENTION.md` | Resolver テスト規約、ArchUnit ルール |
| `README.md` | アーキテクチャ図に共通基盤として追加 |
| `docs/features/F09.8.1_corkboard_pin_dashboard.md` | §5.2 を本基盤前提に書き換え（Phase D 完了後） |
| `~/.claude/projects/.../memory/project_visibility_enum_unification_pending.md` | 「F00 で本格対応」に状態更新 |

---

## 20. チーム公開範囲によるコンテンツ閲覧上限（CMP-261124-0159・2026-11-25 マスター裁定 MC-261125-0010）

> **ステータス**: 🟢 設計完了
> **裁定の正本**: [docs/master-confirmations.md](../master-confirmations.md) MC-261125-0010
> **用語の正本**: 「メンバー限定」の定義は F00.5 §2.6（本節は再定義しない）
> **関連設計書（本節の分担）**: F01.2（[02 API](F01.2_org_team_member_role/02_api_design.md)・[03 業務](F01.2_org_team_member_role/03_business_logic.md)・[04 Flyway](F01.2_org_team_member_role/04_security_operations.md)：サポーターの入口と非公開化の状態遷移・是正 migration）／F04.6 §6（検索の母集団）／F06.4 §15（活動統計）／F05.1・F05.5 §画面（チーム詳細 403 の理由表示）／各ドメイン設計書の冒頭注記

### 20.1 裁定の要旨と大原則

- **大原則（マスター厳命）**: 他の人・別チーム・別組織など権限範囲外のデータを取得させないこと。本節のすべての規則はこれに従う。
- チームの公開範囲（`teams.visibility`）は、**そのチームの中身全体の閲覧上限**とする。対象は掲示板・ファイル・タイムライン・活動記録・スケジュール・ギャラリー・アンケート・回覧・KB・TODO/プロジェクト・チャット・フォーム・ダッシュボード・検索・通知/フィードほか、TEAM スコープに属する全コンテンツ。
- 上限が効くのは `visibility = MEMBERS_AND_ABOVE`（以下「非公開チーム」）のときだけ。非公開チームの中身は**サポーター・ゲスト・部外者（未ログイン含む）・他チーム/他組織の利用者**に見せない。見られるのはそのチームの ADMIN / DEPUTY_ADMIN / MEMBER。
- 公開側（`PUBLIC` / `GUESTS_AND_ABOVE` / `SUPPORTERS_AND_ABOVE`）は従来どおり、各コンテンツ自身の公開範囲で判定する（上限を足さない。挙動不変）。
- 組織の `PRIVATE`（= SCOPE_AFFILIATED、サポーター込み）は今回対象外（§20.10 既知課題）。
- 非公開チームにはサポーター（とゲスト）が**在籍しない**ことを不変条件とする（F01.2 03「非公開化フロー」・是正 migration）。上限判定はこの不変条件が崩れた場合の多層防御も兼ねる。

### 20.2 上限判定の規則（F00 Resolver・親チーム上限）

1. TEAM スコープ（およびスコープ解決の結果 TEAM に帰属する）コンテンツについて、所属チームが非公開チームなら、Resolver は**コンテンツ自身の段の判定（`visibleByLevel`）に加えて**「閲覧者がそのチームを閲覧できること」を AND で課す。
2. 「そのチームを閲覧できること」の判定は、**チーム詳細の正準判定（`ContentVisibilityChecker` → `TeamVisibilityMapper` → `visibleByLevel`）と同じ規則**を使う（二つ目の判定器を作らない）。非公開チームでは ADMIN / DEPUTY_ADMIN / MEMBER（RolePriority ≦ MEMBER）のみ真。
3. 公開側のチームでは上限を課さない（規則 1 は `MEMBERS_AND_ABOVE` のときだけ発動）。
4. 実装位置は §11.6（親 ORG 停止の連鎖ルール）と同じく `AbstractContentVisibilityResolver` の共通テンプレートで強制し、個別 Resolver に分散させない。`UserScopeRoleSnapshot` に「判定対象コンテンツの所属チームのうち非公開チームの ID 集合（`membersOnlyTeamIds`）」を積む。
5. 一括読み込み: `filterAccessible` / `snapshotForUser` は、対象コンテンツ群の所属チーム ID をまとめて `SELECT id FROM teams WHERE id IN (...) AND visibility = 'MEMBERS_AND_ABOVE'` の **1 本**で引く（コンテンツ件数・チーム数に比例して問い合わせを増やさない。N+1 禁止）。1 リクエスト内のメモ化は §9.3 と同じ方式で、リクエストをまたぐキャッシュは持たない（公開範囲の変更は次のリクエストから即時に効く）。
6. SYSTEM_ADMIN: **上限を課さない（既存挙動維持）**。※incident は CMP-261225-1240 で撤去済み（所属しない SYSTEM_ADMIN は部外者と同一）。※チャットの閲覧・存在秘匿は CMP-261227-2127 で撤去済み（SYSTEM_ADMIN にも親チーム上限を課し、所属しない SYSTEM_ADMIN は部外者と同一）。各経路の SystemAdmin の結果は本戦役の前後で変わらない（新たなバイパスも新たな拒否も足さない）。共通の門では PR-SA で一元化した。**免除は認証済みの閲覧者本人の既存許可の回復に限る**: 門の API を 2 区分に分ける。(a) 閲覧者本人の読み取り（`canAccessScopeContent` / `checkScopeContentAccess` / `checkScopeContentAccessOrDescendant` / `filterAccessibleTeamIds` / `findTeamIdsBeyondContentCap` / `isBeyondTeamContentCapUnlessSystemAdmin` / `isScopeAdminOrAbove` / `isScopeAdmin` / `hasScopeAdminOrPermission` / `filterScopeAdminOrPermissionScopeIds`）は、従来の判定（在籍確認・管理者ロール・作成者/所有者条件など）を通過した SYSTEM_ADMIN に上限を課さない（非公開チームにサポーター在籍のまま・管理者ロール兼任など）。在籍確認そのものは免除しないため、非在籍・非ロールの SYSTEM_ADMIN は従来どおり拒否。SYSTEM_ADMIN の照会は上限に抵触したときだけ撃つ。(a) の免除は HTTP の書き込みの要求（POST / PUT / PATCH / DELETE）では効かせない（閲覧用の免除を書き込み・参加・編集の資格へ広げない多層防御。`common.ReadRequestContext#isWriteRequest`）。ただし要求のメソッドだけが POST の「中身を返す読み取り相当」（例: フォーム PDF 生成。提出者本人・作成者・管理者の既存認可は免除しない）は、呼び出し側が `isBeyondTeamContentCapUnlessSystemAdminForContentRead` で区分 (a) を明示する。母集団が在籍を保証しない一括判定（例: 個人ダッシュボードの担当 TODO）は `findTeamIdsBeyondContentCapWithoutExemption`（区分 (b)）を使う。(b) 免除なし（`isBeyondTeamContentCap` / `canAccessScopeContentWithoutExemption` / `filterAccessibleUserIdsInTeam` / `isScopeAdminOrAboveWithoutExemption`）は、本人以外（宛先・提出者・対象者・確認者）の資格判定、書き込み・参加・編集の資格（本人であっても。例: コルクボードの ALL_MEMBERS 編集・チャンネルの自己参加）、プラットフォーム権限の短絡を認めない機能（シフト。F03.5 04_security_operations）、未認証のトークン経路の宛先判定（確認通知の `confirmByToken` 等）、所有者・個別許可の成功経路、要求の種類（GET を含む）によらず免除しない管理操作の管理者判定（ファイル共有の書き込み・フォルダ管理・公開リンク管理。`isScopeAdminOrAboveWithoutExemption`。規則 9・CMP-261224-2206）に使う。
   **§3.6 との整合（2026-12-15 殿の裁定 A）**: docs/security/03 §3.6（2026-11-15 マスター裁定「運用管理者はテナントの業務データに触れない」）と #4965（戦役 Z-A PR3。`AccessGuard`・`ScopeConcealingAccessGate`・`resolveEffectiveRole` の SYSTEM_ADMIN 短絡を撤去）に従い、本戦役で新しく上限を付けた入口（PR-Z4 の `AccessGuard#withinTeamContentCapForRead`・`isScopeAdminWithinContentCap` を使う行動メモ・監査ログ・管理モジュール、連絡先・資格の免除なしの判定）は SYSTEM_ADMIN を免除しない（在籍の無い運用管理者は部外者と同一応答）。共通の門そのもの（上の区分 (a) の `exemptsSystemAdmin`）に残る免除の撤去は #4965 の後続（Z-A PR4）の領分とし、本戦役では変えない（門の既存の挙動は main に従う）。
7. **チームに在籍しない親組織の ADMIN**: 既存のチーム可視性判定（`visibleByLevel` の `MEMBERS_AND_ABOVE` は**そのチームのスコープでの**ロールだけを見る）に従い、非公開チームの詳細も中身も見えない（部外者と同一扱い）。親組織の ADMIN であることで上限を緩めない。組織の機能として配下チームの情報を集計表示する既存経路（組織ダッシュボード等）は §20.5.2 の棚卸しで個別に分類する。
8. 未ログイン（`userId = null`）: §17 Q1 どおり PUBLIC のみ。非公開チームの中身は PUBLIC 記事であっても見えない（公開 EP は既存の「非公開チーム」と同じ 404 応答。F06.4 `ActivityPublicContractIT` の等価性番人 AC-32 を本規則込みで維持する）。
9. **在籍の無いロール（PR-SA）**: 非公開チームでは、TEAM スコープの ADMIN / DEPUTY_ADMIN ロール（`user_roles`）は**在籍（`memberships` の離脱していない行）がある場合だけ**上限の内側に数える（門の `isRegularMemberOrAbove` と同じ規則）。在籍を失ってロールだけが残った元管理者は部外者と同一。適用先は Resolver 基盤（`UserScopeRoleSnapshot.roleOnlyTeamIds`。`MembershipBatchQueryService` が取得済みの在籍行から追加の照会なしで組み立てる）、門の管理権限照会（`isScopeAdminOrAbove` / `isScopeAdmin` / `hasScopeAdminOrPermission`）、および読み取りの要求（書き込みのメソッド `POST` / `PUT` / `PATCH` / `DELETE` 以外。HTTP の要求の外を含む fail-closed。`common.ReadRequestContext`）での `@PreAuthorize` の管理者判定（`AccessGuard#isScopeAdmin` / `isScopeStrictAdmin` / `hasScopePermission`）と秘匿ゲートの管理者短絡（`ScopeConcealingAccessGate`）、ファイル共有の閲覧の基本認可で在籍判定より先に見る管理者判定（`SharedFolderAccessGuard` のファイル起点・フォルダ起点の閲覧、`viewInScope`、付帯機能の前段。`isScopeAdminOrAbove` を使う。CMP-261223-1725）。公開側のチームでは従来どおりロールだけで通る（挙動不変）。書き込みの要求の管理者判定は原則として本戦役前と同一（在籍の無い `user_roles` の管理者も管理者として通す既存契約。例: `MatchTemplateScopeContractIT`。§20.5.1 の「書き込みは不変条件に依拠する」と同じ扱い）。ただし**ファイル共有（F05.5）の書き込み・管理操作**——ファイルの作成（アップロード URL の発行と確定）・更新（名前・説明・最低可視ロール・ダウンロード禁止）・移動・版の追加・削除、フォルダの更新・削除（単体・配下ごと）、公開リンクの管理（一覧・作成・削除）——には親チーム上限を適用し、非公開チームの元管理者（在籍を失いロールだけが残った者）を部外者と同一応答にする（ファイル系は不在 ID と同一の秘匿 404、フォルダ管理・リンク管理は 403 `COMMON_002`。CMP-261224-2206。2026-12-24 マスター裁定「書き込みも断る」）。この管理者判定は区分 (b) の `isScopeAdminOrAboveWithoutExemption` で、SYSTEM_ADMIN の免除を要求の種類（公開リンク一覧の GET を含む）によらず効かせない（同裁定 Q3。SYSTEM_ADMIN を兼ねる元管理者も部外者と同一）。公開側のチーム・組織で在籍行を持たない管理者の既存契約は維持する。フォルダの作成は従来の在籍要件（`checkMembershipForWrite`／`checkScopeContentAccess`）を維持する。**目安箱（F10.1）の回答・状態変更・投票**も同じ例外とする（CMP-261228-0549。2026-12-29 マスター承認）: 非公開チーム宛ての意見では、元管理者を部外者と同一応答（不在 ID と同一の秘匿 404 `ADMIN_FB_003`）にし、管理者判定は区分 (b) の `isScopeAdminOrAboveWithoutExemption`（`AdminFeedbackController#authorizeByEntityScope`・`FeedbackVoteService#canView`）を使う。管理側の一覧（読み取り）は `checkScopeAdminOrAboveContentAccess`（403 `COMMON_002`）。投稿者本人としての投票は従来どおり。**タイムラインダイジェスト（F06.3）の手動生成（`POST /api/v1/timeline-digest/generate`）と自動生成設定の作成・更新・削除（`PUT` / `DELETE /api/v1/timeline-digest/config`）**も同じ例外とする（CMP-261229-0332）: 同じ区分 (b) の判定を適用し、非公開チームの元管理者は所属外と同じ 403 `COMMON_002` にする（削除は設定の有無を調べる前に拒否する）。ファイル共有・目安箱・タイムラインダイジェストの上記操作以外のドメインの書き込みで、ロールだけの元管理者が管理者として通る形は別戦役で棚卸しする（同裁定 Q2）。

### 20.3 共通の門 `ScopeContentAccessGate#checkScopeContentAccess`

Resolver を通らない読み取り経路（スコープ単位の一覧・集計・設定読み取りなど）のために、共通の門 `com.mannschaft.app.common.ScopeContentAccessGate` を新設する（PR #4893 で実装。2026-11-25 殿承認）。メソッド名は既存の `checkMembership` / `isMember` の命名に合わせる。

- **置き場所**: 門は `AccessControlService` / `DefaultAccessControlService` には足さず、トランザクションを開かない common の部品として置く。`DefaultAccessControlService` はクラス単位の `@Transactional` を持つため、公開メソッドを足すとその全てが他ドメイン（membership）の Repository へ推移的に到達する入口になり、番人 D-3T（`CrossDomainTransactionalTransitiveArchTest`）の新規違反になるため。門は `AccessControlService` の既存の照会（`isMember`・`isRegularMemberOrAbove`・`getTeamMembershipStates`・`checkMembership`）と下記の非公開チーム判定だけを組み合わせる。
- **非公開チームの判定**: `com.mannschaft.app.common.MembersOnlyTeamQuery`（実装 `common.visibility.MembersOnlyTeamQueryService`）。`SELECT id FROM teams WHERE id IN (...) AND visibility = 'MEMBERS_AND_ABOVE'` の 1 本（`teams` の id と visibility だけを読む・書かない・キャッシュしない）。親チーム上限は共通の可視性基盤の責務（§20.2 規則 4/5）なので common に置く（team ドメインの Repository 経由にすると、Resolver を通る他ドメインのトランザクション入口すべてに D-3T の新規違反が出る）。Resolver（`MembershipBatchQueryService`）と門が同じ実装を使う。
- **呼び出し**: 後続 PR は `scopeContentAccessGate.checkScopeContentAccess(...)` / `canAccessScopeContent` / `filterAccessibleTeamIds` / `checkMembershipForWrite` を呼ぶ（`accessControlService.checkScopeContentAccess` は存在しない）。

| メソッド | 契約 |
|---|---|
| `void checkScopeContentAccess(Long userId, Long scopeId, String scopeType)` | **既存メソッドの組合せで作る（二つ目の判定器を作らない。精査 M-2）**: `isMember(userId, scopeId, scopeType)` が真、かつ scopeType=TEAM で当該チームが非公開チームなら既存の `isRegularMemberOrAbove(userId, scopeId, "TEAM")`（`DefaultAccessControlService`。在籍が `role_kind=MEMBER`、または在籍したうえで ADMIN / DEPUTY_ADMIN。SUPPORTER・GUEST・非在籍を除く。SYSTEM_ADMIN を特別扱いしない）も真であること。満たさなければ **既存 `checkMembership` の非所属拒否と同一の例外**（403 `COMMON_002`）を投げる。ORGANIZATION / その他の scopeType は `checkMembership` と完全に同じ（挙動不変）。 |
| `void checkRegularMemberContentAccess(Long userId, Long scopeId, String scopeType)` | サポーターに見せない中身の入口（CMP-261224-1926。現在の利用はチーム配下の performance）。`canAccessScopeContent` が真、**かつ** `isRegularMemberOrAbove` が真（公開側のチームでも正式メンバー以上を要求する）。どちらも在籍を要するので、在籍を失ってロールだけ残った元管理者は通らない。違反は同じ 403 `COMMON_002`。SYSTEM_ADMIN を特別扱いしない。 |
| `boolean canAccessScopeContent(Long userId, Long scopeId, String scopeType)` | 上記の真偽版（例外を投げない） |
| `boolean canAccessScopeContentExemptingSystemAdminForContentRead(Long userId, Long scopeId, String scopeType)` | CMP-261226-1705。中身を返す読み取り相当の POST / GET 用の真偽版。`isMember` が真、かつ `isBeyondTeamContentCapUnlessSystemAdminForContentRead` が偽（本人 SYSTEM_ADMIN の上限免除は要求メソッドに依らず維持、在籍は免除しない）。利用者・スコープが null なら偽。呼び出し側の認可（本人・管理者など）は別に必ず掛ける。呼び出し元: `FormPdfService#ensureViewerCanAccess`（提出 PDF の生成・ダウンロード URL 発行） |
| `Set<Long> filterAccessibleTeamIds(Long userId, Collection<Long> teamIds)` | 複数チームの一括版。在籍・管理者の一括取得（既存 `getTeamMembershipStates` の 2 本）＋在籍はあるが正式メンバー以上でないチームがあるときだけ非公開チーム判定 1 本。チーム数・件数に比例しない。在籍は archive 済みを除く投影で判定するため単体版より閲覧不可側に倒れる |
| `Set<Long> findTeamIdsBeyondContentCap(Long userId, Collection<Long> teamIds)` | PR-D4。`isBeyondTeamContentCap` の一括版。非公開チームで正式メンバー以上でないチーム ID だけを返す（公開側・非公開チームの正式メンバー以上は含めない）。`filterAccessibleTeamIds` と違い在籍の有無で絞らないため、ダッシュボードの件数バッジ・チャンネル一覧・活動フィードなど「所属・参加の母集団から上限を越えるものだけを除く」用途に使う（公開側の結果を本戦役前と変えない）。問い合わせは非公開チーム判定 1 本＋非公開チームがあるときだけ在籍資格の一括取得 2 本 |
| `boolean isBeyondTeamContentCap(Long userId, Long scopeId, String scopeType)` | TEAM の非公開チームで正式メンバー以上でなければ true（在籍の有無は問わない。SYSTEM_ADMIN も免除しない区分 (b)。閲覧者本人の読み取りで SYSTEM_ADMIN を免除する区分 (a) は `isBeyondTeamContentCapUnlessSystemAdmin`。規則 6・PR-SA）。`ScopeConcealingAccessGate` が所有者・`permitted`・在籍メンバーの成功経路に AND する（AC-0159-94）。TEAM 以外・公開側は false |
| `void checkMembershipForWrite(Long userId, Long scopeId, String scopeType)` | 中身を返さない書き込み用の別名。判定は `checkMembership` と同一（§20.5.1。呼び出し箇所の意図を明示し ArchUnit で分類するため） |
| `boolean isScopeAdminOrAbove(Long userId, Long scopeId, String scopeType)` | CMP-261126-2258。`AccessControlService#isAdminOrAbove` への委譲（SYSTEM_ADMIN を特別扱いしない）。PR-SA: TEAM の非公開チームでは `isBeyondTeamContentCap` を AND する（在籍の無いロールを管理者扱いしない。規則 9。`isScopeAdmin` も同じ）。回覧板の下書きを見せる管理権限の照会、ファイル共有の閲覧の基本認可で在籍判定より先に見る管理者判定（`SharedFolderAccessGuard` の private `isScopeAdminWithinContentCap`。CMP-261223-1725）に使い、読み取りの `@Transactional` 入口から role の Repository へ推移的に届かせない（D-3T の境界）。書き込み・管理操作の管理者判定は区分 (b) の `isScopeAdminOrAboveWithoutExemption`（CMP-261224-2206） |
| `boolean isScopeRegularMemberOrAbove(Long userId, Long scopeId, String scopeType)` | CMP-261226-0545。`AccessControlService#isRegularMemberOrAbove` への委譲（判定は同一。SYSTEM_ADMIN を特別扱いしない）。在籍だけで通すサポーターを除き、本人の持ち物を正式な会員にだけ見せる読み取りに使う。呼び出し元: resident（自室の居住者一覧・居室詳細、物件掲示の投稿者本人の問い合わせ一覧）。固定: `ResidentDisclosureContractTest` |
| `boolean isScopeAdminOrAboveWithoutExemption(Long userId, Long scopeId, String scopeType)` | CMP-261224-2206。`isScopeAdminOrAbove` の区分 (b)。`AccessControlService#isAdminOrAbove` に、TEAM の非公開チームでは `isBeyondTeamContentCap`（SYSTEM_ADMIN の免除なし）を AND する。要求の種類（GET を含む）によらず免除しないので、SYSTEM_ADMIN を兼ねる元管理者も偽（規則 9・マスター裁定 Q3）。公開側・TEAM 以外は `isAdminOrAbove` と同一。利用者・スコープが null なら照会せず偽。呼び出し元: ファイル共有の `SharedFolderAccessGuard#canWriteFiles`（ファイルの作成・更新・移動・版の追加・削除と付帯機能の管理者）・`#authorizeDelete`（配下ごとのフォルダ削除・公開リンクの一覧・作成・削除）・`#authorizeFolderManage`（`SharedFolderService` のフォルダの更新・単体削除）、ダイジェストの `DigestController`（ID 指定操作の所属外判定。CMP-261226-0124）、目安箱の `AdminFeedbackController`（回答・状態変更）と `FeedbackVoteService`（投票。CMP-261228-0549）、ダイジェストの `DigestGenerationService#generate`・`DigestConfigService#createOrUpdateConfig` / `#deleteConfig`（CMP-261229-0332）。固定: `FeedbackVisibilityContractIT`・`DigestScopeContractIT`・`ScopeContentAccessGateAdminWithoutExemptionTest`・`SharedFileRoleOnlyAdminWriteIT` |
| `boolean hasScopeAdminOrPermission(Long userId, Long scopeId, String scopeType, String permissionName)` | CMP-261126-2258。`AccessControlService#hasAdminOrPermissionInScope` への委譲。PR-SA: TEAM の非公開チームでは `isBeyondTeamContentCap` を AND する（規則 9）。アンケート・掲示板の下書き（`MANAGE_SURVEYS`）の管理権限の照会に使う |
| `void checkScopeAdminOrAboveContentAccess(Long userId, Long scopeId, String scopeType)` | PR-W3 で新設。中身を返す管理者専用の読み取り用。`AccessControlService#checkAdminOrAbove`（`user_roles` だけで判定）と同一の拒否に、TEAM の非公開チームでは親チーム上限を AND する（在籍を失ってロールだけが残った元管理者は部外者と同一の 403 `COMMON_002`）。PR-Z: 閲覧者本人の読み取りなので区分 (a)（`isBeyondTeamContentCapUnlessSystemAdmin`）を使い、`checkAdminOrAbove` を通過した SYSTEM_ADMIN（管理者ロールの兼任者）には上限を課さない（`isScopeAdminOrAbove` と同じ規則。書き込みの要求では免除しない）。呼び出し元: family（プレゼンス統計）・memberinfo（回答状況）・membership（拠点 QR・会員証一覧・チェックイン履歴・チェックイン統計）・school（開示。SYSTEM_ADMIN は呼び出し前に短絡）。固定: `ScopeContentAccessGateSystemAdminRuleTest`・`FamilyScopeContentAccessMatrixIT`・`MemberinfoScopeContentAccessMatrixIT`・`MembershipScopeContentAccessMatrixIT` |
| `Set<Long> findScopeAdminOrAboveScopeIds(Long userId, String scopeType)` | CMP-261126-2258。`AccessControlService#findAdminOrAboveScopeIds` への委譲（判定は同一）。複数スコープ横断（ダッシュボード・横断検索）で管理権限の候補を一括で絞る |
| `boolean isActiveRegularTeamMember(Long userId, Long teamId)` | CMP-261205-2114。**閲覧者ではなく対象者**（カルテの顧客）がチームに在籍する有効な正式メンバーかの照会。既存 `getTeamMembershipStates`（在籍中・在籍のアーカイブなし・`role_kind=MEMBER` または明示の ADMIN / DEPUTY_ADMIN）と `isActiveUser`（未削除かつ ACTIVE。退会猶予中・凍結・アーカイブ済みを除く）への委譲の AND。null は照会せず false。`ChartAccessAuthorizer#requireCustomerInTeam` が使う |
| `boolean isActiveTeamStaff(Long userId, Long teamId)` | CMP-261206-1753。**閲覧者ではなく対象者**（カルテ・施術記録の担当者）がチームの担当者になれる在籍中の有効な利用者かの照会。条件（在籍中・在籍のアーカイブなし／在籍中の SUPPORTER 種別の行が無い（SUPPORTER 種別で明示の ADMIN / DEPUTY_ADMIN ロールを持つ人も除く）／未削除かつ ACTIVE／TEAM の ADMIN / DEPUTY_ADMIN（permission は問わない）**または**削除されていない TEAM の MEMBER 向け権限グループで `SERVE_AS_STAFF` を持つ（CMP-261216-1048。組織のグループ・DEPUTY_ADMIN 向けグループは数えない））の AND。CMP-261207-0105 で条件を `TeamRecipientAccessQuery#findActiveTeamStaff`（一括判定。native クエリ 1 本）の 1 か所に移し、本メソッドはそこへ 1 件で委譲する。null は照会せず false。`ChartAccessAuthorizer#requireStaffInTeam` が使う（作成・コピー、更新は null でなければ毎回。CMP-261207-0105） |
| `List<Long> listActiveTeamStaffIds(Long teamId)` | CMP-261207-0105。カルテの担当者候補（`GET /api/v1/teams/{teamId}/charts/staff-candidates`）。`isActiveTeamStaff` が真の利用者 ID の昇順一覧。在籍者（`listActiveMemberIds`）を `TeamRecipientAccessQuery#findActiveTeamStaff`（一括判定。native クエリ 1 本で件数に依らず一定）に 1 回で渡す。`isActiveTeamStaff` も同じ一括判定へ 1 件で委譲するので、条件は 1 か所で結果は完全一致する。null は照会せず空 |
| `Set<Long> filterActiveTeamStaff(Long teamId, Collection<Long> userIds)` | CMP-261216-1048。施術記録（F07.1）の一括作成で、行ごとの担当者を 1 回で判定する。渡した利用者 ID のうち `isActiveTeamStaff` が真の人の集合。null と重複を除いて `TeamRecipientAccessQuery#findActiveTeamStaff`（一括判定）へ 1 回で委譲し、定義は `isActiveTeamStaff`・`listActiveTeamStaffIds` と共有する（N+1 にしない）。チーム ID が null、利用者 ID が空（null だけを含む）なら照会せず空。施術記録の作成・更新・複製は単件の `isActiveTeamStaff` を使う |
| `Set<Long> filterActiveMemberKindMembers(Long teamId, Collection<Long> userIds)` | CMP-261216-1048。通知の宛先の在籍確認用。指定した利用者のうち、チームに MEMBER 種別で在籍する有効な人（在籍中・在籍のアーカイブなし・在籍中の SUPPORTER 行なし・未削除かつ ACTIVE。`isActiveTeamStaff` からロール・権限の腕を除いた条件）を返す。`TeamRecipientAccessQuery#findActiveMemberKindMembers`（native クエリ 1 本。在籍条件の SQL 断片は担当者の判定と共有し、`TeamRecipientAccessQueryMembershipParityIT` が同じ状態表で固定する）へ委譲。null・空は照会せず空集合 |

- `checkMembership` の意味は変えない（書き込み・在籍確認の用途があるため）。**読み取り経路**の `checkMembership` / `isMember` 呼び出しを §20.5 の表に従ってこの門へ置き換える。
- GUEST（user_roles の権限ロール）は在籍（memberships）を持たないため `isMember` で落ちる。
- 門と Resolver（§20.2）の結果が非公開チームで一致することを等価性の番人（§20.6 `ScopeContentAccessGateEquivalenceTest`）で固定する。
- 中身を返さない書き込みは不変条件（非公開チームにサポーター・ゲストが在籍しない）で守る。**応答本文で中身を返す書き込み**（作成・更新の応答に一覧・他人の投稿・添付 URL 等を含むもの）は門を通す（精査 S-5）。
- **D-3T の認可境界（PR-D0・殿の裁定）**: 門は、ドメインがドメインの外の認可（在籍・ロール・チームの公開範囲）を Service 経由で問い合わせる正規の経路であり、**読み取り専用の認可ポート**である。番人 D-3T（`CrossDomainTransactionalTransitiveArchTest`）は `AUTHORIZATION_BOUNDARIES` に完全修飾名で明示した境界（PR-D0 時点は門の 1 クラス。現在は門 2 件と FOLLOWERS_ONLY の SPI `FollowBatchService` の 3 件。CMP-261008-1704。ワイルドカードは使わない）を「越境読み取り専用の認可境界」として扱い、門への呼び出しで展開を止める。ほかの common の中継はこれまでどおり通り抜ける（メタテスト `CrossDomainTransactionalTransitiveGuardConditionTest` が両方を固定）。D-3T の趣旨は書き込みの整合性が他ドメインの Repository に広がらないことで、門の先の role / membership の Repository の読み取りはこれに反しない。門の中まで辿ると、門を呼ぶ全ドメインの `@Transactional` 入口が `UserRoleRepository` / `RoleRepository` / `MembershipRepository` へ届く扱いになり、移行 PR ごとに数十件の見かけの新規違反が出る（PR-D2 #4963 で 73 件）。凍結ストアへの大量追加（負債増・約 30 本の PR が同じストアを触り直列マージになる）と門の native SQL 化（精査 M-2 に反する）は採らない。
- **門の読み取り専用の番人**（境界を名乗る前提条件）: `ScopeContentAccessGateReadOnlyArchTest` が、(1) 門のクラス・メソッドの `@Transactional` は付かないか `readOnly = true`、(2) 門から推移的に（interface は全実装へ展開して）Repository の `save*` / `delete*` / `flush*` / `@Modifying`、`EntityManager` の `persist` / `merge` / `remove` / `flush` / `lock`、`Query#executeUpdate`、`JdbcTemplate` の更新系へ到達しない、(3) `@Lock`・`FOR UPDATE` / `FOR SHARE` の `@Query`・`LockModeType.PESSIMISTIC_*` を使わない、を機械的に強制する。自己検査 `ScopeContentAccessGateReadOnlyGuardConditionTest` が違反するダミーの門で赤になることを確かめる。門に書き込みが必要になったら境界は名乗れない（境界の定義から見直す）。

#### 20.3.1 通知の読み出し時の除外（精査 S-4）

- 通知一覧・未読件数・通知詳細（F04.11 の受信箱、確認通知の一覧を含む）を読み出すとき、通知の送り元スコープ（`notifications.scope_type = 'TEAM'` と `scope_id`）が非公開チームで、閲覧者のそのチームでのロールが MEMBER 未満なら**除外**する。判定は読み出す通知群のチーム ID を集めて `filterAccessibleTeamIds` で 1 回（N+1 禁止）。未読件数も同じ述語で数える。詳細は不在の通知と同一応答。
- 既に送信済みの Web Push・メールの本文は取り消せない（既知の制約）。遡って行を削除はしない。
- 非公開化で外したことを知らせる通知（F01.2 03）は、送り元スコープをチームではなく受信者本人（`PERSONAL`／システム）で保存し、この除外の対象にしない。
- **実装済み（PR-N）**: 判定は通知を読む SQL そのものに入れる（`NotificationRepository#TEAM_CONTENT_CAP`。一覧・件数・個別取得・全件既読・フォルダ・統合インボックス・個人ダッシュボードのお知らせ欄が同じ条件で、別のスナップショットにならず、追加の問い合わせも無い）。**受信者行（通知の行）は今も在籍していることを示さないため区分 (b)（SYSTEM_ADMIN の免除なし。PR-SA・自分の TODO・投稿と同じ）**で、非公開チームに在籍しない SYSTEM_ADMIN にも出さない。条件は門の `isBeyondTeamContentCap` と同じ（在籍中かつ、明示の ADMIN / DEPUTY_ADMIN、または `role_kind='MEMBER'`）で、明示の GUEST ロールの人は在籍があっても外す（門より狭い側）。個別操作（既読・未読戻し・スヌーズ）は不在と同一の 404 `NOTIFICATION_001`。確認通知の未確認一覧（`ConfirmableNotificationQueryService#listPending`。親を同じ SQL で取得）は門の `findTeamIdsBeyondContentCapWithoutExemption`、受信者本人の 1 件取得・確認（`MyConfirmableNotificationReader`）は `isBeyondTeamContentCap`（いずれも区分 (b)）。送出（`/user/queue/notifications`・Web Push）は `NotificationDispatchService` が区分 (b)（`isBeyondTeamContentCap`・チャンクは `findUserIdsBeyondTeamContentCap`）で抑止する。番人: `NotificationTeamContentCapIT`・`ConfirmablePendingTeamContentCapIT`・`NotificationDispatchTeamContentCapTest`。

### 20.4 拒否時の HTTP 応答と存在オラクル

- **上限による拒否は、その経路で現在「部外者（非所属のログイン利用者）」が受ける応答と status・`error.code`・`error.message` まで完全に一致させる**。新しい拒否コードは作らない（サポーターだけ別のコードになると、拒否理由から公開範囲の段が推測できるため）。
  - スコープ単位の経路（`checkMembership` 系）: 403 `COMMON_002`。
  - 子リソース ID 指定の経路で `ScopeConcealingAccessGate`（docs/security/01_authorization_baseline.md §3.3.2）を使うもの: 不在 ID と同一の 404。上限による拒否もこの秘匿ゲートを通し、越境応答＝不在応答の契約を崩さない。
  - Resolver の `assertCanView` 経路: §7.4 どおり 403 `VISIBILITY_001` / 404 `VISIBILITY_004`（DenyReason 単位）。
- チーム slug の実在は非機密（01_authorization_baseline.md の 2026-08-04 確定注記）。`GET /api/v1/teams/{slug}` が実在＝403 `VISIBILITY_001`・不在＝404 `TEAM_001` で分かれる既存挙動は維持し、FE は 403 でも 404 でも同じ中立な「見つかりません」を出す（2026-11-27 マスター裁定（MC-261125-0010 追記）で CMP-261125-1108 に合わせ、403 も 404 と同じ中立な「見つかりません」（`ScopeNotFound`）に統一した。権限・存在の別を画面に示さない。F05.1 / F05.5 §画面）。拒否時の本文にチーム名・メンバー・中身を含めない。
- 公開範囲の段（非公開か SUPPORTERS_AND_ABOVE か等）を拒否応答に載せない。FE は理由を表示せず、共通の「見つかりません」（`common.scopeNotFound.*`）とする（§20.8。**AC-0159-86・87 の「403 の理由表示」は取り下げ**）。
- **サポーター申請の入口 API と自己登録の外部応答（CMP-261010-1128・2026-12-23 マスター御裁可）**: 限定公開（チーム `GUESTS_AND_ABOVE`・`SUPPORTERS_AND_ABOVE`、組織 `PRIVATE`）で管理者が `supporter_enabled` を ON にしたスコープには、閲覧できない人にも名前と本人の申請状態だけを返す入口 `GET /api/v1/{teams|organizations}/{slug}/supporter-entry` を置く。これは上の「拒否応答に段を載せない」の例外ではなく、**入口資格のある人への別の応答**（資格ありの 200）である。
  - **資格が無いときの応答は不在 slug と同一の 404**（チーム `TEAM_001`・組織 `ORG_001`。status・`error.code`・`error.message` が一致）。対象は、不在・論理削除・アーカイブ・プロビジョニング前・メンバー限定（`MEMBERS_AND_ABOVE`。ON/OFF とも）・受け入れ OFF・**ブロック済み（限定公開）**。呼び出し者のロール（ADMIN 本人を含む）・SYSTEM_ADMIN で変えない（新しい分岐を足さない）。上の `GET /api/v1/teams/{slug}`（実在＝403・不在＝404 の既存の差）の意図的な残置は、この新 API には及ばない（新設 API の応答差の包括許可ではない）。
  - 優先順位: 未認証 401 → 上限超過 429 → 閉鎖中 403 `FEATURE_GATE_001`（資格の有無で変わらない）→ 資格なし 404／資格あり 200（レート制限は入口 GET と申請 POST の共通枠。30 回／1 時間・利用者単位。docs/security/06 §4.3.1）。
  - **自己登録（`POST …/follow`）の外部応答は `SupporterService#follow` の一箇所で決める**。メンバー限定の `TEAM_073` を外へ出さず 403 `VISIBILITY_001`（段を載せない）。ブロック済みは、限定公開では入口資格なしと同一（入口 404・申請 403 `VISIBILITY_001`。限定公開の部外者にブロックの事実も名前も渡さない）、PUBLIC では招待経路と同じ 403 `TEAM_004`。1704 の裁可（F04.1。USER→USER のブロックされた側への応答は存在しない ID と同じ 404）をチーム・組織のブロックへ広げる新しい裁可でもある。F00.5 の 422 `MEMBERSHIP_BLOCKED` は 403 `TEAM_004` に改めた。受け入れ OFF は限定公開 403 `VISIBILITY_001`・PUBLIC 403 `MEMBERSHIP_SUPPORTER_DISABLED`。
  - 入口の出し方は、slug の直リンクで詳細が拒否されたログイン済みの利用者だけ（B1。検索・一覧・公開ページには出さない）。FE は 403 でも 404 でも共通の「見つかりません」を出す従来の挙動を、入口資格のある人にだけ入口カードに置き換える。入口が 404 でも本人の申請が PENDING なら（受け入れ OFF の後を含む）名前を出さない取消カードを出す（本人の状態だけを返す `follow/status` を使うため存在の列挙にならない）。
  - 詳細: F01.2 [02_api_design.md](F01.2_org_team_member_role/02_api_design.md)・[03_business_logic.md](F01.2_org_team_member_role/03_business_logic.md)の「CMP-261010-1128」。

### 20.5 読み取り経路の棚卸し（全パッケージ・2026-11-25 精査第1パス S-1 で差し替え）

#### 20.5.1 判定の分類と書き分けの規則

| 分類 | 意味 | 実装 |
|---|---|---|
| **門** | TEAM スコープの中身を返す読み取り | `ScopeContentAccessGate#checkScopeContentAccess` / `#canAccessScopeContent` / `#filterAccessibleTeamIds`（§20.3） |
| **Resolver** | `ContentVisibilityChecker` を通る経路 | §20.2 の上限で自動。追加の門は不要（重ねてもよい） |
| **書き込み** | 中身を返さない作成・更新・削除 | 新設の `ScopeContentAccessGate#checkMembershipForWrite`（`checkMembership` と同じ判定の別名）。不変条件（非公開チームにサポーター・ゲストが在籍しない）に依拠する |
| **中身を返す書き込み** | 作成・更新の応答本文に中身（他人の投稿・一覧・添付 URL 等）を含むもの | **門**を通す（精査 S-5） |
| **対象外** | チームの中身を返さない・TEAM スコープでない | 理由を棚卸し表と ArchUnit の許可リストに書く |

- **直呼び禁止**: `checkMembership` / `isMember` を業務パッケージから直接呼ぶことを ArchUnit（`ScopeContentAccessGateCoverageTest`、全パッケージ対象）で禁止する。呼び出し側は上表のどれかの名前で意図を明示する。例外は理由付きの許可リスト（クラス名＋理由）だけ。これにより「読み取りか書き込みか」が全呼び出し箇所で機械的に分類される。
- 判定はパッケージ単位で分類し、各パッケージ内のメソッドは上表の規則で書き分ける（同じクラスに読み取りと書き込みが混在するため）。

#### 20.5.2 棚卸し表（BE。origin/main 2026-11-25 時点、`checkMembership(` / `isMember(` の呼び出し 550 箇所・250 ファイル・71 パッケージ）

括弧内はそのクラスの呼び出し数。分類「門」のパッケージでも、書き込み専用メソッドは §20.5.1 の「書き込み」に書き分ける。

| パッケージ | 呼び出し数 | クラス（呼び出し数） | 分類 | 理由・備考 |
|---|---|---|---|---|
| `activity` | 21 | ActivityStatsController(1)、ActivityCommentService(1)、ActivityDetailService(2)、ActivityResultService(7)、ActivityScheduleSyncService(2)、ActivityScopeAccessGuard(4)、ActivityTemplateService(1)、AutomaticActivityListService(3) | 門 | 一覧・詳細・コメント・統計（F06.4 §15）。書き込みは書き込み用。**実装済み（PR-A1a）**: `ActivityScopeAccessGuard` を門の名前（`checkScopeContentAccess`／`canAccessScopeContent`／`checkMembershipForWrite`）に置き換え、読み取り（一覧・詳細・コメント一覧・テンプレート一覧/詳細・予定連携の auto 読み取り・同期プレビュー・統計/CSV）と中身を返す書き込み（複製・参加者の追加/削除。応答に元記録の中身・参加者一覧を含む）は門、中身を返さない書き込み（作成・下書き作成・コメント投稿・予定からの下書き作成・削除前参照）は書き込み用。`isMember` は common の `AutomaticActivityActualPolicy`（PR-Z で棚卸し）のためだけに `canAccessScopeContent` の別名として残す |
| `admin` | 1 | FeedbackService(1) | 対象外 | プラットフォーム運営のフィードバック。チームの中身を返さない |
| `advertising` | 0 | （`checkMembership` / `isMember` の直呼びなし。チームの読み取り 18 経路は `checkAdminOrAbove` だけで守られていた）TeamAdvertiserDashboardController・TeamAdvertiserMessagingCampaignController・TeamAdvertiserOperationalAdCampaignController・TeamAdvertiserAdCreativeController・EquipmentRankingController・EquipmentReplenishLinkController | 門 | 広告主ダッシュボード（アカウント・概要・請求書と PDF・増額申請・定期レポート・キャンペーン実績・CSV）、メッセージ型／運用型キャンペーン、クリエイティブ、備品ランキング、備品補充リンク（いずれも管理者専用）。**移行済み（PR-Z2）**: 読み取り（GET）に `@PreAuthorize("@accessGuard.isScopeAdmin(...)")` を重ね、在籍を失って `user_roles` のロールだけが残った元管理者を部外者と同一の 403（COMMON_002）にする（閲覧者本人の読み取りなので SYSTEM_ADMIN は区分 (a)。従来の `checkAdminOrAbove` は残し、SYSTEM_ADMIN・公開チームの結果は不変）。`EquipmentReplenishLinkController` はコンストラクタ署名が D-5 の凍結ストアの照合キーに載るため依存を足さず SpEL で行い、あわせて備品をパスのスコープに属するものに限った（`@equipmentItemScopeQuery`。従来は ID だけで引き、別チーム・別組織の備品の補充リンクを返していた。属さない・存在しない備品はどちらも 403）。既存データを応答で返す書き込み（中身を返す書き込み: メッセージ型の更新・チャネル更新・推定リーチ、クリエイティブの更新、運用型の編集・申請・一時停止・再開・終了、広告主アカウントの更新、増額申請）には `@accessGuard.isScopeAdminWithinContentCap` で同じ上限を重ねる（書き込みの要求では区分 (a) の免除が効かないため SYSTEM_ADMIN を従来どおり通す同メソッドを使う）。新規作成・削除など既存データを返さない書き込みは従来どおり。Matrix: `advertising.yaml`・`AdvertisingScopeContentAccessMatrixIT` |
| `analytics` | 2 | PageViewScopeType(1)、PageViewAnalyticsAccessGuard(1) | 門 | チームのアクセス解析（管理者向け読み取り）。**移行済み（PR-W10）**: `PageViewAnalyticsAccessGuard` の TEAM 判定を `canAccessScopeContent` に置き換え（非公開チームの在籍サポーター・ロールだけ残った元管理者は非メンバーと同じ 404 TEAMANALYTICS_001）。SYSTEM_ADMIN の既存の許可は変えない。Matrix: `template_analytics.yaml`・`TemplateAnalyticsScopeContentAccessMatrixIT` |
| `auth` | 2 | PendingInviteService(2) | 対象外（入口表） | PendingInviteService は入口。F01.2 03 の入口表で TEAM_073 |
| `billing` | 1 | BillingEntitlementQueryService(1) | 対象外 | 課金・権利の照会。中身でなく契約情報で、既存の管理者判定に従う |
| `budget` | 7 | BudgetCategoryService(1)、BudgetReportService(2)、BudgetTransactionService(4) | 門 | 予算・取引・報告の読み取り。**PR-W4 移行済み**: 取引の一覧・詳細・作成（応答に取引内容を含む書き込み）・添付系の存在秘匿・報告書の一覧とダウンロード URL・前年度カテゴリのコピーの入口は、会計年度・取引・報告書が属する**実スコープ**で `checkScopeContentAccess` / `canAccessScopeContent`（404 の存在秘匿は維持）。チームの管理者専用 3 経路（設定・会計年度一覧・取引一覧。経路台帳 R-budget-1〜3）は従来の `checkAdminOrAbove` に親チーム上限を AND（`TeamContentCapGuard`。在籍なし・ロール残存の ADMIN を除く。`BudgetScopeContentAccessMatrixIT`） |
| `bulletin` | 39 | BulletinAccessGuard(4)、BulletinArchiveFolderService(4)、BulletinAttachmentService(1)、BulletinCategoryService(5)、BulletinReactionService(1)、BulletinReadFacade(1)、BulletinReadStatusService(4)、BulletinReplyService(4)、BulletinThreadService(14)、SurveyBulletinThreadService(1) | 門 | 掲示板（F05.1）。**移行済み（PR-D1）**: `BulletinAccessGuard` が `ScopeContentAccessGate` の `checkScopeContentAccess`（読み取り・既存の投稿を返す更新）/ `checkMembershipForWrite`（作成・削除・既読化）へ委譲。Matrix: `scope_content_matrix/bulletin.yaml`・`_bulletin_global.yaml`（グローバル方式。台帳対象外） |
| `chart` | 9 | ChartFormulaService(1)、ChartIntakeFormService(1)、ChartRecordService(3)、ChartSettingsService(4) | 門 | カルテ・記録の読み取り **移行済み（PR-W6）**: 一覧・詳細・顧客別一覧・経過・薬剤レシピ・問診票・PDF・セクション設定・カスタム項目・カルテテンプレートの読み取りを `checkScopeContentAccess`（門）へ。詳細系（詳細・薬剤レシピ・問診票・PDF）は、認可を存在確認より先に行い、非所属者には対象の有無によらず部外者と同一の 403 COMMON_002 を返す（従来は不在なら 404、在れば 403 で存在が判別できた。取得は path のチームに束縛されるため認可対象と取得対象は一致）。SYSTEM_ADMIN は従来も在籍が無ければ拒否で変更なし。Matrix: `chart.yaml`・`ChartScopeContentAccessMatrixIT`（在籍なし・ロールだけの ADMIN・別チームの ID を URL のチームで引く IDOR を含む） |
| `chat` | 4 | ChatChannelAccessGuard(4) | 門 | チャンネル・メッセージ（F04.2）。**成功経路にも上限を AND する**: `ChatChannelAccessGuard#requireMembershipRowOrConceal`（チャンネルメンバー行があれば即許可）で、チャンネルがチーム系（`TEAM_PUBLIC` / `TEAM_PRIVATE`）なら許可の前に門を通す（存在認知判定の `isMember` の置換だけでは止まらない）。自分のチャンネル一覧 `ChatChannelService#listMyChannels`（メンバー行から直接取得）は、チーム系チャンネルのチーム ID を集めて `filterAccessibleTeamIds` で一括フィルタする。WebSocket は §20.5.5 **移行済み（PR-D4）**: `ChatChannelAccessGuard` の閲覧述語（`canViewChannel`。STOMP の購読認可と共有）・`requireMembershipRowOrConceal`・存在認知 `isAwareOfChannel` で、チーム系チャンネル（`team_id` を持つ。メンバー行で判定する種別に加え、チームイベントのチャット `EVENT_CHAT` など種別を問わない）は種別ごとの既存の認可に `isBeyondTeamContentCap` を AND し（SYSTEM_ADMIN は既存の結果を変えない）、上限を越える者は存在を知り得ない利用者として不在と同一応答。スコープ所属の判定は `canAccessScopeContent`、作成は `checkMembershipForWrite`。`listMyChannels` は `findTeamIdsBeyondContentCap` で一括除外（公開側のチームの結果を変えないため `filterAccessibleTeamIds` ではなく上限越えの除外にした）。Matrix: `_chat.yaml`・`ChatScopeContentAccessMatrixIT`（AC-0159-21 (a)(b)(c)） |
| `circulation` | 2 | CirculationService(2) | 門 | 回覧（受信者 ACL と AND）。**移行済み（PR-D3）**: 読み取り（一覧・詳細・統計・付随 API）は CMP-261206-0222（#5392）で `CirculationReadAccess#canReadScope`（在籍＋`isBeyondTeamContentCap`）に済み。PR-D3 で残る直呼び 2 件を移行: 未確認集計 `getUnconfirmedForUserInScope` は `checkScopeContentAccess`、起票 `createDocument` の在籍判定は `canAccessScopeContent`（管理者・SYSTEM_ADMIN の分岐は不変）。Matrix: `scope_content_matrix/circulation.yaml`（受信者に指定されたサポーターも部外者と同一応答） |
| `cms` | 11 | BlogMediaAclService(1)、BlogPostService(2)、BlogSeriesService(4)、BlogTagService(4) | 門 | ブログのタグ・連載・メディア ACL。記事本体は Resolver（既存 assertCanView(TEAM)）。**PR-D2 移行済み**: 一覧（タグ・連載）は `checkScopeContentAccess`、作成・メディア登録は `checkMembershipForWrite`（`CmsScopeContentAccessMatrixIT`・各 ServiceTest） |
| `committee` | 4 | CommitteeInvitationService(1)、CommitteeService(3) | 対象外 | COMMITTEE スコープ（チームではない） |
| `common` | 8 | AccessControlService(2)、ScopeConcealingAccessGate(2)、AutomaticActivityActualPolicy(1)、AccessGuard(1)、MembershipQueryCache(2) | 基盤 | AccessControlService の定義・ScopeConcealingAccessGate・MembershipQueryCache・門本体 `ScopeContentAccessGate`（対象外リストに理由付きで登録）。AccessGuard#isScopeMember・AutomaticActivityActualPolicy#filterEligible は担当 PR 未割当のため未移行リストに残し、PR-Z で棚卸しする。秘匿ゲート内部の所属判定を門へ差し替える |
| `corkboard` | 8 | CorkboardPermissionService(3)、CorkboardScopedBoardVisibilityGuard(1)、CorkboardService(4) | 門（回帰） | REST は既に CorkboardScopedBoardVisibilityGuard で防げている。ボード読み取りを門へ統一。WebSocket `/topic/corkboard/{boardId}` は購読認可が無いため §20.5.5 で新設 **移行済み（PR-D4）**: ボード一覧・詳細（チーム・組織・ID 単独）・可視性ガード・編集権限の所属判定を `canAccessScopeContent` に統一。拒否応答は従来どおり（一覧 403 CORKBOARD_009・詳細 404 CORKBOARD_001）。Matrix: `corkboard.yaml`・`CorkboardScopeContentAccessMatrixIT`（ブログ記事本体の回帰も同 IT。AC-0159-24） |
| `dashboard` | 5 | DashboardScopeTabService(1)、DashboardService(2)、DashboardWidgetVisibilityService(2) | 門 | チーム/個人ダッシュボード・ウィジェット・要対応（一括版） **移行済み（PR-D4）**: チームダッシュボード・チームの統合「要対応」（`ScopeActionRequiredFacade`）は門（上限越えは部外者と同一の 403 COMMON_002）。個人ダッシュボードのチーム由来項目（掲示板未読 `BulletinUnreadQueryService`・チャット未読とチャットハブ `ChatMemberBatchQueryService`→`ChatChannelAccessGuard`・活動フィード `ActivityFeedService`・個人の「要対応」`PersonalActionRequiredService`・自分の TODO `TodoTeamContentCapQueryService`（担当行が残った非公開チームの TODO を、表示候補として取得した行の ID からその同じ行の所属チームで一括判定し、除外後の同じ集合から一覧・未完了／期限超過の件数を出す。状態で引き直さない。PR-D4b。CMP-261230-1248 以降はチーム・組織とも `TodoAccessPolicy` の「見る」で判定し、公開チームのサポーターの分・脱退した組織の分も除く）・自分の投稿 `TimelineOwnPostContentCapQueryService`（閲覧できなくなったチームへの自分の投稿を表示件数の制限より前に除き、除外後も表示枠を埋める。一括取得と `GET /dashboard/my-posts` が共有。PR-D4b））は `findTeamIdsBeyondContentCap` で一括除外（件数バッジにも含めない。チーム数に比例しない）。直近予定（`GET /dashboard/upcoming-events`）のうち、**シフト**（チームが作成して本人に割り当てた勤務）は TODO の割り当てと同じくチームの中身として親チーム上限を適用し、外されたチーム・非公開チームで正式メンバー以上でない分を、集計前に所属チームでまとめて 1 回だけ判定して除く（PR-D4b。問い合わせ本数はチーム数に比例しない）。**予約**（本人が申し込んだもの）は本人の資産として上限の対象外（殿裁定 2026-12-08）。自分の TODO（担当行）・自分の投稿（投稿者）・シフト（割り当て）は、いずれも現在の在籍を保証しない行に基づくため SYSTEM_ADMIN の上限免除をしない区分 (b)（`findTeamIdsBeyondContentCapWithoutExemption`。PR-SA の規則 6 に合わせる）。**個人ダッシュボードの通知（最新 5 件・未読件数・総件数。`DashboardService#getPersonalDashboard` の通知取得）の読み出し除外は §20.3.1 の担当 PR-N**（PR-N で実装済み。経路台帳 `routes.tsv` は TEAM パスの GET・公開経路・宛先作成・WS をコードから導出する台帳で、個人ダッシュボードの内部の取得は行として持てないため、ここに担当を明記する）。予定は Resolver の上限で自動。ウィジェット可視性設定は上限越えに既定値だけ。タブ並び順（書き込み）は在籍集合の 1 回取得で判定。`DashboardService` はコンストラクタ署名が凍結ストアの照合キーのため、注入済みの `ScopeActionRequiredFacade` から門を受け取る。Matrix: `_dashboard.yaml`・`DashboardScopeContentAccessMatrixIT`（N+1 番人を含む。AC-0159-23） |
| `digest` | 3 | DigestConfigService(1)、DigestGenerationService(2) | 門 | タイムラインダイジェストの設定・生成結果の読み取り **移行済み（PR-D4）**: 設定の読み取り（`DigestConfigService`）は門。履歴一覧・詳細は `DigestController` がトランザクションの外で門を通してから認可を持たない tx 本体を呼ぶ（詳細は entity 由来のスコープを `findDigestScope` で引く）。Matrix: `_digest.yaml`・`DigestScopeContentAccessMatrixIT` |
| `directmail` | 2 | DirectMailService(1)、DirectMailTemplateService(1) | 門 | DM・テンプレートの読み取り **移行済み（PR-W7。1 件残置）**: `DirectMailTemplateService#checkReadAccess` は門（`checkScopeContentAccess`）。`DirectMailService` はコンストラクタ署名が D-5・D-3 の凍結ストアの照合キーに載るため署名を変えられず、`TeamDirectMailController` が tx の外で門を通してから呼ぶ（一覧・詳細・統計・プレビューは `checkScopeContentAccess`、管理者専用の受信者一覧・配信対象見積は `isBeyondTeamContentCap` で上限を重ねる）。`DirectMailService#checkReadAccess` の直呼びは未移行リストに残し、PR-Z で構造（クエリ層の分離）ごと返済する。Matrix: `directmail.yaml`・`DirectmailScopeContentAccessMatrixIT` |
| `disclosure` | 6 | DisclosureExportService(2)、DisclosureFormDraftService(2)、DisclosureFormTemplateService(2) | 門 | 情報開示フォームの読み取り・出力 **移行済み（PR-W8）**: ORGANIZATION スコープ専用のため親チーム上限は掛からず、判定は従来の `checkMembership` と同一（門 `checkScopeContentAccess` へ置換）。`DisclosureExportService` のコンストラクタ署名は凍結ストアの照合キーのため、出力履歴の入口は協力クラス `DisclosureFormDraftService#checkScopeContentAccess` 経由（`DisclosureFormDraftServiceTest`・`DisclosureFormTemplateServiceTest`） |
| `effortrecord` | 1 | EffortTeamAccessGuard(1) | 門 | 頑張り記録のチーム共有投影 **移行済み（PR-D4）**: `EffortTeamAccessGuard` を読み取り（共有投影の一覧・詳細・定義候補、定義 snapshot を返す登録・preview）の `requireContentAccess`（門）と、中身を返さない書き込みの `requireMember`（`checkMembershipForWrite`）に書き分け。Matrix: `effortrecord.yaml`・`EffortrecordScopeContentAccessMatrixIT` |
| `equipment` | 13 | EquipmentAssignmentService(4)、EquipmentAssignmentViewAccessGuard(1)、EquipmentItemService(8) | 門 | 備品・貸出の読み取り。**PR-W2 移行済み**: 備品・貸出の一覧・詳細・カテゴリ・QR・履歴・遅延は `checkScopeContentAccess` / `canAccessScopeContent`（貸出記録の閲覧資格 `EquipmentAssignmentViewAccessGuard` も同じ。経路台帳 R-equipment-1〜6。`EquipmentFacilityScopeContentAccessMatrixIT`） |
| `event` | 2 | EventScopeAccessGuard(2) | 門 | イベント（チケット含む）の読み取り。公開 EP は §20.5.2 **移行済み（PR-W9）**: `EventScopeAccessGuard#assertMember`（詳細・出欠・解散状態ほか入口の在籍判定）と `#isEventScopeMember`（チャット連携）は門（`canAccessScopeContent`）。URL のチームの閲覧判定をイベントの存在確認より先に行い、拒否は実在・不在で同一（403 COMMON_002）。管理者向けの閲覧（点呼候補・点呼履歴・事前通知一覧）は、ガードが @Transactional クラスで入口を増やせない（D-3T）ため Controller（`EventRollCallController`・`EventRsvpController`）が従来の管理者判定の前に上限を AND（ロールだけ残った元管理者を弾く）。チームのイベント一覧の `@PreAuthorize` は `AccessGuard#canAccessScopeContent`（PR-W9 時点では SYSTEM_ADMIN を通す `canAccessScopeContentOrSystemAdmin` だったが、戦役 Z-A PR3 で SYSTEM_ADMIN の短絡を撤去して一本化。非所属の SYSTEM_ADMIN は部外者と同一応答。点呼・出欠の管理者向け閲覧の SYSTEM_ADMIN の上限免除は Z-C 第1陣で撤去）。Matrix: `event.yaml` |
| `facility` | 3 | FacilityAccessGuard(3) | 門 | 施設予約の読み取り。**PR-W2 移行済み**: 施設・予約の読み取りは `checkScopeContentAccess`（Guard 3 メソッド）、予約者本人・管理者の高速パス（支払い・統計）にも上限を AND、予約作成（チーム側）は応答が施設の料金設定由来の値（usageFee・totalFee）を含むため中身を返す書き込みとして読み取り用の門を通す（殿裁定。組織側は `checkMembershipForWrite`）（経路台帳 R-facility-1〜13。`EquipmentFacilityScopeContentAccessMatrixIT`） |
| `family` | 30 | AnniversaryService(5)、CoinTossService(3)、DutyRotationService(2)、PresenceIconService(1)、PresenceService(4)、RoleAliasService(1)、ShoppingListService(13)、WallpaperService(1) | 門 | 家族チーム（記念日・当番・買い物リスト等）。TEAM スコープのため同じ規則。**PR-W3 移行済み**: 読み取り（一覧・履歴・状態・買い物アイテム・壁紙）は `checkScopeContentAccess`、既存の中身を返す更新・共有・チェック切替・リスト複製も `checkScopeContentAccess`、作成・削除・件数だけを返す一括操作・プレゼンス送信は `checkMembershipForWrite`、管理者専用のプレゼンス統計は `checkScopeAdminOrAboveContentAccess`（`FamilyScopeContentAccessMatrixIT`）。ケア通知上書き（R-family-13）は当事者本人の設定でチームの中身ではないため対象外 |
| `filesharing` | 10 | SharedFolderAccessGuard(2)、SharedFolderQueryService(2)、SharedFolderService(6) | 門 | ファイル共有（F05.5）。公開リンクは §20.5.2。**移行済み（PR-D1）**: `SharedFolderAccessGuard#authorizeBaseView`（フォルダ・ファイル・版・コメント等の閲覧、ダウンロード URL 発行の入口）・`SharedFolderQueryService#authorizeScopeView`・`SharedFolderService`（ルート一覧・フォルダ閲覧は門、作成は `checkMembershipForWrite`）。書き込み・管理操作の管理者判定（`SharedFolderAccessGuard#canWriteFiles`・`#authorizeDelete`・`#authorizeFolderManage`。`SharedFolderService` のフォルダの更新・削除はここへ委譲）は門の `isScopeAdminOrAboveWithoutExemption`（規則 9。CMP-261224-2206）。拒否の応答（CMP-261222-1959）: `authorizeBaseView`（フォルダ ID 起点の読み取り）と `SharedFolderService` のチーム指定の入口（フォルダ詳細・子一覧）の越境は不在と同一の 404 `FILE_SHARING_001`。管理操作（`#authorizeDelete`）の越境は呼び出し元の不在コード（フォルダ管理 `001`・リンク一覧／作成 `002`・リンク削除 `007`）で、中身を見られる在籍者の権限不足と最低可視ロール不足の所属者は 403 `COMMON_002`。スコープ ID 起点（ルート一覧・作成）は 403 のまま。大会スコープのリンク削除・最低可視ロールの穴は別 CMP。Matrix: `filesharing.yaml`・`_filesharing_files.yaml` |
| `forms` | 6 | FormPresetCatalogController(1)、FormSubmissionService(3)、FormTemplateService(2) | 門 | フォーム（F05.7）。**移行済み（PR-D3）**: テンプレート一覧・詳細、自分の提出一覧、提出詳細、プリセットカタログは `checkScopeContentAccess`、提出作成は `checkMembershipForWrite`。**提出 PDF**: `FormPdfService#ensureViewerCanAccess` は入口で `canAccessScopeContentExemptingSystemAdminForContentRead`（在籍＋親チーム上限。本人 SYSTEM_ADMIN の上限免除は要求メソッドに依らず維持）を掛け、非在籍・非公開チームの MEMBER 未満は提出者でも 403 `COMMON_002`。通過後は提出者本人とスコープの ADMIN / DEPUTY_ADMIN だけで、他は 404 `FORM_002`（テンプレート作成者の許可は CMP-261226-1705 で廃止）。Matrix: `scope_content_matrix/forms.yaml` |
| `gallery` | 5 | GalleryMediaUploadService(1)、PhotoService(4) | 門 | ギャラリー（F06.2）。画像 URL 発行を含む。**PR-D2 移行済み**: 写真一覧・個別/一括ダウンロード URL は `checkScopeContentAccess`、メディア登録・アップロード URL 発行は `checkMembershipForWrite`（`GalleryScopeContentAccessMatrixIT`・`PhotoServiceTest`） |
| `gamification` | 7 | GamificationBadgeController(2)、GamificationPointController(2)、GamificationRankingController(1)、GamificationSettingController(2) | 門 | バッジ・ポイント・ランキング・設定の読み取り **移行済み（PR-W6）**: 自分・指定ユーザーのバッジ、自分のポイント・履歴、ランキング、自分の設定の読み取りを門へ。自分の設定の更新（本人の設定だけを返す書き込み）は `checkMembershipForWrite`。管理者専用のバッジ一覧・チーム設定・ポイントルール一覧は、ロールだけで通る経路（在籍を失って ADMIN ロールだけ残った人）にも上限（`isBeyondTeamContentCap`）を AND する（公開側のチームの結果は従来と同一）（本人の履歴・設定も上限の対象とした: 殿裁定の本人資産＝本人が購入・作成したものには当たらず、チームの活動の記録であるため）。Matrix: `gamification.yaml`・`GamificationScopeContentAccessMatrixIT` |
| `incident` | 7 | IncidentAccessGuard(2)、IncidentCategoryService(2)、IncidentService(2)、MaintenanceScheduleService(1) | 門 | インシデント・保守予定の読み取り。**PR-W2 移行済み**: 在籍確認を `canAccessScopeContent`（404 の存在秘匿を維持）、通報は `checkMembershipForWrite`。当時残した SYSTEM_ADMIN の短絡・上限の免除は CMP-261225-1240 で撤去し、一覧・詳細・コメント・カテゴリ一覧・保守予定一覧は免除なしの門（`canAccessScopeContentWithoutExemption`・`isBeyondTeamContentCap`）で判定する（所属しない SYSTEM_ADMIN は部外者と同一応答。`IncidentScopeContractIT`）。ロール残存の管理者にも上限を AND（`IncidentScopeContentAccessMatrixIT`。経路台帳に行なし） |
| `jobmatching` | 2 | JobPolicy(2) | 門 | チーム内の求人方針の読み取り **移行済み（PR-W9）**: `JobPolicy#canApply` の在籍判定（TEAM_MEMBERS・TEAM_MEMBERS_SUPPORTERS）を門（`canAccessScopeContent`）へ。応募は中身を返さない書き込みだが真偽が要るため読み取り側の門を使う（非公開チームでは正式メンバー以上だけが応募できる）。単体: `JobPolicyTest` |
| `joinrequest` | 2 | JoinRequestService(2) | 対象外（入口表） | 参加申請。申請者は非所属が前提。承認で SUPPORTER を作る経路は入口表 |
| `knowledgebase` | 22 | KbFavoriteController(3)、KbPageController(10)、KbRevisionController(3)、KbSearchController(2)、KbTemplateController(4) | 門 | KB（F06.5）。**移行済み（PR-D3）**: 一覧・詳細・版・検索・お気に入り一覧・テンプレート一覧と、既存ページの中身を返す更新系（更新・公開・アーカイブ・版の復元・テンプレート更新）は `checkScopeContentAccess`、中身を返さない書き込み（作成・削除・移動・お気に入りの追加削除・アップロード URL・テンプレート作成削除）は `checkMembershipForWrite`。Matrix: `scope_content_matrix/knowledgebase.yaml` |
| `line` | 2 | SnsFeedConfigService(2) | 門 | SNS フィード設定（管理者向け読み取り） **移行済み（PR-W7）**: 一覧・プレビューは門（TEAM のプレビューは存在確認より先に判定し、不在 ID と同一応答。ORGANIZATION は従来の判定順を維持）。BOT 設定・送受信ログ（`LineBotConfigService#getConfig`・`#getMessageLogs`）は管理者専用の読み取りで、在籍を失い user_roles だけに ADMIN が残る者を通さないよう `isBeyondTeamContentCap` で上限を重ねた。BOT 設定の更新（`#update`）も、応答に保存済みの Webhook URL 全体を含むため同じ上限を重ねた。Matrix: `line.yaml`・`LineScopeContentAccessMatrixIT` |
| `match` | 7 | MatchStatsController(3)、MatchAccessService(1)、MatchVisibilityResolver(3) | 門 | 試合統計。MatchVisibilityResolver は Resolver 上限で自動 **移行済み（PR-D4。1 件残置）**: `MatchVisibilityResolver` は在籍から `findTeamIdsBeyondContentCap` を除いて一括判定（試合ごとの所属照会を廃止）、`MatchAccessService#canListTeamMatches` は門、一覧・入口の解決・チーム統計の `@PreAuthorize` は `AccessGuard#canAccessScopeContent`（在籍サポーター等は部外者と同じく 403 COMMON_002。**SYSTEM_ADMIN を特別扱いしない**: 従来も下流の所属確認で非所属の SYSTEM_ADMIN は拒否していた）。チーム統計はメソッド内でも門で再判定。`MatchVisibilityResolver` は記録主体チームの上限を関係スコープ（相手チーム・主催組織）の判定全体に AND（主催組織だけの所属者・親組織の管理者に非公開チームの試合を見せない）。試合統計・個人統計・個人タイムライン（`MatchStatsAggregationService`）も、対戦相手側として取得した試合のうち記録主体チームが上限を越えるものを集計・件数・ページングの前に一括で除く（詳細と判定を一致させる）。一覧・予定／対戦カードからの解決は記録主体チーム＝パスのチームに限るため門の判定で足りる。他者のチーム内統計は公開設定時の閲覧者の所属確認を門（`MatchStatsAggregationService#canViewTeamMatchContent`→`MatchService`→`MatchAccessService`）に置き換え、拒否は公開範囲によらず従来の MATCH_010。`MatchStatsController#assertCanViewOtherUserStats` に残る対象者の所属確認の直呼びは、コンストラクタ署名が凍結ストア（D-5）の照合キーのため門を注入できず未移行リストに残す（閲覧者側は門で判定済み。締め PR-Z で扱う）。Matrix: `match.yaml`・`MatchScopeContentAccessMatrixIT` |
| `matching` | 3 | MatchProposalService(3) | 門 | チーム間マッチングの自チーム側の読み取り **移行済み（PR-W9）**: 自チーム側 7 経路（推薦通知設定・キャンセル履歴・応募一覧・募集一覧・テンプレート・NG チーム）の `@PreAuthorize` を `AccessGuard#canAccessScopeContent` へ（PR-W9 時点では SYSTEM_ADMIN を通す `canAccessScopeContentOrSystemAdmin` だったが、戦役 Z-A PR3 で SYSTEM_ADMIN の短絡を撤去して一本化。非所属の SYSTEM_ADMIN は部外者と同一応答）。チームのレビュー一覧は従来「全認証ユーザーに公開」の設計のため、公開側のチームでは従来どおり、非公開チームでは正式メンバー未満を 403 COMMON_002（PR-W9 時点の SYSTEM_ADMIN の上限免除は Z-C 第1陣で撤去。非所属の SYSTEM_ADMIN は部外者と同一応答）。`MatchProposalService#listProposals`（応募者一覧＝中身を返す読み取り）は門、`#checkProposalReadAccess`（キャンセル・合意承認・承諾・拒否・取り下げ・レビュー投稿の前段＝中身を返さない書き込み）は在籍の判定だけ門を通し、管理者ロールには上限を AND しない（書き込みの結果は変えない。F00 §20.5.1）。Matrix: `matching.yaml` |
| `member` | 10 | MemberProfileFieldService(2)、MemberSubtabVisibilityService(2)、TeamPageService(6) | 門 | メンバープロフィール・サブタブ・TeamPageService。**PR-W3 移行済み**: ページ一覧・項目定義一覧は `checkScopeContentAccess`、ページ詳細・セクション・プロフィールの閲覧判定（`checkPageViewableOrNotFound`・`checkPageMembershipOrNotFound`）は `canAccessScopeContent`＋管理者の高速パスにも `isBeyondTeamContentCap` を AND（存在秘匿の 404 は従来どおり）、サブタブ設定の更新は `checkMembershipForWrite`（SYSTEM_ADMIN の短絡は従来どおり。`MemberScopeContentAccessMatrixIT`） |
| `memberinfo` | 3 | MemberInfoFieldService(1)、MemberInfoResponseService(2) | 門 | メンバー情報フォーム・回答。**PR-W3 移行済み**: 項目一覧・自分の回答は `checkScopeContentAccess`、回答の保存は `checkMembershipForWrite`、回答状況（管理者専用）は `checkScopeAdminOrAboveContentAccess`（`MemberinfoScopeContentAccessMatrixIT`） |
| `membership` | 2 | CheckinLocationService(1)、MemberCardService(1) | 門 | 会員証・チェックイン地点。**PR-W3 移行済み**: 拠点一覧は `checkScopeContentAccess`、拠点 QR・チェックイン統計/履歴・会員証一覧（管理者専用）は `checkScopeAdminOrAboveContentAccess`、会員証の管理操作の存在秘匿（`requireMemberOrConceal`）は `canAccessScopeContent`（`MembershipScopeContentAccessMatrixIT`） |
| `notification` | 11 | OrgConfirmableNotificationController(1)、OrgConfirmableNotificationSettingsController(1)、OrgConfirmableNotificationTemplateController(1)、OrgConfirmableRecipientGroupController(1)、TeamConfirmableNotificationController(1)、TeamConfirmableNotificationSettingsController(1)、TeamConfirmableNotificationTemplateController(1)、TeamConfirmableRecipientGroupController(1)、ConfirmableScopeAuthorizer(2)、NotificationPreferenceService(1) | 門 | 確認通知（Team* コントローラ・ConfirmableScopeAuthorizer）。NotificationPreferenceService は個人設定で対象外 **移行済み（PR-W7）**: 一覧・設定・テンプレート・宛先グループは `checkScopeContentAccess`。詳細・受信者（ページ）は `ConfirmableScopeAuthorizer#requireMember` を門（`canAccessScopeContent`）へ置換し、上限を超える在籍者（非公開チームのサポーター等）の拒否は部外者と同一の 404 NOT_FOUND（関係者の権限不足の 403 は在籍の正規メンバー以上に限る）。受信者一覧（全件）は ADMIN の高速パス・受信者本人の経路にも `isBeyondTeamContentCap` を重ねた（従来の user_roles だけの ADMIN への 403 は維持）。設定の取得は行を作らず既定値を返す（`findOrDefault`。作成は更新時）。**下書き（`TeamConfirmableNotificationDraftController` の取得・一覧）は本人分だけを返す本人資産のため上限の対象外**（殿裁定 2026-12-08。`R-notification-8・9` を「対象外」へ）。Matrix: `notification.yaml`・`NotificationScopeContentAccessMatrixIT` |
| `onboarding` | 0 | （`checkMembership` / `isMember` の直呼びなし。チームの読み取り 2 経路は `checkAdminOrAbove` だけで守られていた）TeamOnboardingProgressController・TeamOnboardingTemplateController | 門 | メンバーのオンボーディング進捗一覧・テンプレート一覧（管理者専用）。**移行済み（PR-Z2）**: `advertising` と同じく読み取りに `@accessGuard.isScopeAdmin` を重ねる（元管理者は部外者と同一の 403、SYSTEM_ADMIN は区分 (a)）。進行中の件数を返すリマインド送信（中身を返す書き込み）には `@accessGuard.isScopeAdminWithinContentCap` を重ねる。Matrix: `onboarding.yaml`・`OnboardingScopeContentAccessMatrixIT` |
| `organization` | 2 | OrganizationExtendedProfileService(2) | 対象外 | 組織スコープ（F00 §20.10 K-1） |
| `parking` | 9 | ParkingAccessGuard(1)、ParkingSettingsService(1)、ParkingSpaceService(6)、ParkingVisitorReservationService(1) | 門 | 駐車場 |
| `payment` | 12 | OrganizationAccessRequirementController(1)、OrganizationContentPaymentGateController(1)、OrganizationPaymentController(1)、OrganizationPaymentItemController(1)、OrganizationPaymentSummaryController(1)、TeamAccessRequirementController(1)、TeamContentPaymentGateController(1)、TeamPaymentController(1)、TeamPaymentItemController(1)、TeamPaymentSummaryController(1)、PaymentItemService(2) | 門 | チームの支払い・支払い項目・課金ゲート・集計（Team* コントローラ）。Organization* は対象外。**PR-W4 移行済み**: 会員が読める 5 経路（アクセス要件・コンテンツゲート一覧・支払い状況一覧・支払い項目一覧・支払いサマリー）は `checkScopeContentAccess`、管理者専用の 8 経路（手数料明細と PDF・継続課金・立替/精算・受益者制限設定・支払い明細 CSV・受信した協会請求の一覧と詳細）は従来の管理者判定に親チーム上限を AND（拒否は従来の非管理者と同一応答。協会請求・立替/精算は経路固有の `PAYMENT_REQUEST_NOT_FOR_THIS_TEAM`）。経路台帳 R-payment-1〜13。`PaymentScopeContentAccessMatrixIT`。**既存不具合の是正**: 支払い明細 CSV は支払い項目のチーム帰属を検証しておらず、他チームの項目 ID で支払い明細を出力できたため、項目の帰属検証（404・存在秘匿）を追加 |
| `performance` | 10 | PerformanceExportService(2)、PerformanceMetricService(2)、PerformanceRecordService(1)、PerformanceStatsService(5) | 門 | パフォーマンス記録・統計・出力 **移行済み（PR-W6）**: 記録のエクスポート（件数・CSV）、チーム統計、メンバー成績、スケジュール／活動記録の紐付け成績を門へ。`getMyPerformance` の teamId 指定は、従来の許可（SYSTEM_ADMIN・管理者ロール・在籍）を変えず、管理者ロールだけで通る経路にも上限を AND（在籍を失ってロールだけ残った人は非公開チームでは拒否。SYSTEM_ADMIN は従来どおり）。自己記録の作成（本人の記録だけを返す書き込み）は `checkMembershipForWrite`。`PerformanceMetricService` はコンストラクタ署名が凍結ストア（D-5）の照合キーに載るため門を注入できず、指標一覧・連携可能フィールドは唯一の呼び出し元 `PerformanceMetricController` で門を通す。Matrix: `performance.yaml`・`PerformanceScopeContentAccessMatrixIT`。**CMP-261224-1926**: チーム配下の performance の読み取りと自己記録の作成は、サポーターを通さない `checkRegularMemberContentAccess`（`checkScopeContentAccess` と `isRegularMemberOrAbove` の AND）に替えた。`getMyPerformance` は変えない。閲覧範囲は F07.2 |
| `promotion` | 7 | CouponService(2)、PromotionService(4)、SegmentPresetService(1) | 門 | クーポン・プロモーション・セグメント **移行済み（PR-W7。4 件残置）**: `CouponService`・`SegmentPresetService` は門（詳細は存在確認より先に判定し、取得は URL のスコープで絞る）。`PromotionService` はコンストラクタ署名が D-5・D-3 の凍結ストアの照合キーに載るため署名を変えられず、`TeamPromotionController` が tx の外で門を通してから呼ぶ（一覧・詳細・統計・配信対象見積）。`PromotionService` の直呼び 4 件は未移行リストに残し、PR-Z で返済する。Matrix: `promotion.yaml`・`PromotionScopeContentAccessMatrixIT` |
| `property` | 8 | PropertyWorkPackageController(7)、VendorController(1) | 門 | 物件作業・業者 |
| `proxyvote` | 12 | ProxyDelegationService(3)、ProxyVoteCastService(2)、ProxyVoteCommentService(2)、ProxyVoteExportService(2)、ProxyVoteSessionService(3) | 門 | 議決権代理行使 **移行済み（PR-W8）**: セッション一覧・詳細・結果・出席状況・コメント・エクスポートと、投票・投票変更・委任・取り下げ・コメント投稿（議決権＝中身の閲覧権の内側）を、セッションのスコープ（TEAM は teamId）で `checkScopeContentAccess`。`ProxyVoteSessionService`・`ProxyDelegationService` のコンストラクタ署名は凍結ストアの照合キーのため、門は協力クラス `ProxyVoteResultService#checkScopeContentAccess` 経由。自分の投票・委任履歴（`/my`）は本人資産のため上限の対象外（殿裁定 2026-12-08）。`ProxyVoteScopeContentGateTest` |
| `queue` | 1 | QueueAccessGuard(1) | 門 | 順番待ち。**PR-W2 移行済み**: 読み取りは薄い部品 `QueueContentAccessGate`（非トランザクション）経由で門へ。管理者限定の読み取りにも上限を AND。`QueueAccessGuard#requireScopeMember` は書き込み専用（経路台帳 R-queue-1〜13。`QueueScopeContentAccessMatrixIT`） |
| `receipt` | 1（棚卸し時点は 2） | ReceiptPresetService(1)（棚卸し時点の ReceiptManagementReadFacade(1) は CMP-261208-1107 で門を外したため 0） | 門 | 領収書管理の読み取り。**PR-W4 移行済み**: TEAM スコープのプリセット一覧を `checkScopeContentAccess` へ（ORGANIZATION は従来どおり ADMIN 以上で挙動不変。`BudgetScopeContentAccessMatrixIT` の領収書プリセット検証・`ReceiptScopeContentGateTest`）。管理用の領収書詳細・PDF は CMP-261208-1107 で門を外し、TEAM・ORGANIZATION とも ADMIN と `RECEIPT_MANAGE` を持つ DEPUTY_ADMIN だけ（`ReceiptManageAccessGuard`。会員の閲覧は「中身の読み取り」ではなく管理権限の問題のため門の対象外。`ReceiptManageRoleMatrixIT`）。管理者専用の領収書一覧・エクスポート等（`ReceiptService`。コンストラクタ署名が凍結ストアの照合キー）は本 PR の対象外 |
| `recruitment` | 10 | RecruitmentListingFacade(5)、RecruitmentListingService(1)、RecruitmentMoneyFacade(2)、RecruitmentSubcategoryService(1)、RecruitmentTemplateService(1) | 門 | 募集掲載の内部読み取り。公開マーケット（`/api/v1/public/market`）は §20.5.3 で親チーム上限を掛ける（精査で別課題から今回の対象へ戻した） **移行済み（PR-W9）**: テンプレート・サブカテゴリの一覧は門（`checkScopeContentAccess`）。募集枠一覧は `RecruitmentListingService` のコンストラクタ署名が凍結ストアの照合キーのため、門を Controller（`TeamRecruitmentListingController`・`OrganizationRecruitmentListingController`）が呼び、死んだ引数になる `userId` を `listByScope` から削除。募集ファサード・精算ファサードの 403/404 振り分け（在籍者の判定）は門へ、ロールだけの管理者には上限を AND（非公開チームでは不在と同一の 404）。管理者専用の閲覧（欠席記録・ペナルティ設定・ペナルティ一覧・キャンセルポリシー）は Controller で、免除の対象一覧・候補・監査詳細は各ファサードで、管理者判定に上限を AND（SYSTEM_ADMIN は従来どおり）。Matrix: `recruitment.yaml` |
| `repairplan` | 12 | RepairPlanDashboardController(1)、RepairPlanQuoteKanbanController(1)、RepairPlanTimelineController(1)、BoardHandoverPackService(2)、RepairPlanItemService(2)、RepairPlanScenarioService(3)、TeamMemberTermService(2) | 門 | 修繕計画 |
| `reservation` | 3 | ReservationDetailFacade(1)、ReservationSlotTemplateService(1)、ReservationViewAccessGuard(1) | 門 | 予約の内部読み取り。**PR-W2 移行済み**: `ReservationViewAccessGuard#assertCanView` を門経由にし、公開予約（allow_public_reservation）ON でも非公開チームの上限が勝つ。詳細・グループは、予約者本人は本人資産のため上限対象外（従来の本人判定のまま）、管理者として閲覧する経路だけ上限を AND（SYSTEM_ADMIN の成否は従来どおり）。管理者向け読み取りは `ReservationAdminReadGuard` で上限を AND（経路台帳 R-reservation-1〜23。`ReservationScopeContentAccessMatrixIT`） |
| `resident` | 12 | DwellingUnitService(4)、PropertyListingService(6)、ResidentDocumentService(1)、ResidentRegistryService(1) | 門 | 住民台帳・住戸・物件掲載・書類 |
| `role` | 13 | DefaultAccessControlService(7)、MembershipInviteService(2)、OwnershipTransferOfferService(1)、PermissionGroupService(2)、InviteReissueRequestService(1) | 対象外（権限管理） | DefaultAccessControlService 本体・招待・再招待・オーナー委譲・権限グループ（管理操作。入口は入口表）。InviteReissueRequestService は CMP-261107-1833 PR3 で増えた再招待（依頼者が在籍済みかを見るだけ。PR-E で対象外へ登録） |
| `safetycheck` | 7 | SafetyCheckService(2)、SafetyFollowupService(1)、SafetyResponseService(1)、SafetyTemplateService(3) | 門 | 安否確認。**PR-W2 移行済み**: 在籍確認を `canAccessScopeContent`（404 の存在秘匿を維持）、結果集計・未回答者はロール残存の管理者にも上限を AND。`SafetyCheckService` は凍結済みの署名を変えないため、一覧・履歴・詳細・結果集計・未回答者の判定は Controller 層の `SafetyCheckReadGate` に置き、Service は従来どおり到達する（`SafetyCheckService#getSafetyCheck`・`#requireScopeMember` は未移行リストに残す）（`SafetycheckScopeContentAccessMatrixIT`・`SafetyCheckScopeContentCapTest`。経路台帳に行なし） |
| `schedule` | 11 | OrgAnnualScheduleController(2)、TeamAnnualScheduleController(2)、TeamEventCategoryController(1)、ScheduleCrossRefService(1)、ScheduleMediaAclService(2)、ScheduleMediaQueryService(1)、ScheduleService(2) | 門 | 予定・年間計画・イベントカテゴリ・予定メディア。**PR-D2 移行済み**: 年間計画・プレビュー・カテゴリ（Controller）・出欠一覧/CSV（`ScheduleService#checkScopeViewAccess`）・受信招待は `checkScopeContentAccess`、予定メディアのアップロードは `checkMembershipForWrite`、メディア所有者判定は `canAccessScopeContent`（SYSTEM_ADMIN は従来どおり門を通さない）。予定の詳細・一覧・キープは既存の Resolver／MEMBER 閾値（`ScheduleKeepAccessGuard`）、出席率統計・コピーログは既存の ADMIN 限定で上限以上のため回帰のみ（`ScheduleScopeContentAccessMatrixIT`、経路台帳 R-schedule-1〜15 を移行済みに更新） |
| `school` | 3 | AttendanceRequirementService(2)、SchoolAttendanceAccessPolicy(1) | 門 | 出欠要件・出欠アクセス方針。**PR-W3 移行済み**: 規程一覧は `checkScopeContentAccess`、出欠アクセス方針（`SchoolAttendanceAccessPolicy`）の V/R/P 判定・権限判定 API・担任の在籍確認に親チーム上限を AND（ロール・委任権限・担任名簿の高速パスにも適用）、学級担任一覧・開示履歴（管理者専用）にも `isBeyondTeamContentCap` を AND（`SchoolScopeContentAccessMatrixIT`） |
| `service` | 14 | ServiceRecordExportService(2)、ServiceRecordFieldService(2)、ServiceRecordService(6)、ServiceRecordTemplateService(4) | 門 | サービス記録 **移行済み（PR-W6）**: 一覧・詳細・メンバー履歴・サマリー・CSV エクスポート・項目一覧・機能設定・チームテンプレート（組織テンプレートの併載も門）・組織テンプレート一覧の読み取りを門へ。詳細系（記録詳細・テンプレート詳細）は、認可を存在確認より先に行い、非所属者には対象の有無によらず部外者と同一の 403 COMMON_002 を返す（取得は path のチームに束縛）。リアクションの追加・取消（本人の記録に対する 1 件の書き込みで、応答もそのリアクションのみ）は `checkMembershipForWrite`。組織テンプレート一覧は ORGANIZATION スコープで、門の判定は従来の `checkMembership` と同一。Matrix: `service.yaml`・`ServiceScopeContentAccessMatrixIT`（別チームの ID を URL のチームで引く IDOR を含む） |
| `shift` | 17 | MemberWorkConstraintService(2)、ShiftAvailabilityService(1)、ShiftChangeRequestFacade(3)、ShiftHourlyRateAuthorizer(3)、ShiftPdfFacade(2)、ShiftPositionFacade(1)、ShiftScheduleFacade(2)、ShiftSlotFacade(1)、ShiftSwapFacade(2) | 門 | シフト・希望・交代・時給（時給は既存の追加判定と AND）。シフト管理ゲート `ShiftManageAccessGate`（CMP-261125-2114）は対象外リストに載せない: 在籍判定を `canAccessScopeContent` で行い、所有者の成功経路に `isBeyondTeamContentCap` を AND し、拒否経路で上限を越える在籍者を不在と同一の 404 にする（`ScopeConcealingAccessGate` と同じ扱い。AC-0159-94）。書き込みの在籍確認（設定変更・本人の時給削除・時給の登録対象の確認）は `checkMembershipForWrite`。**移行済み（PR-W5）**: 在籍の判定は `ShiftManageAccessGate#canAccessContent` / `requireContentAccess`（共通の門 `canAccessScopeContent` への委譲。`isMember` を直接呼ばない）に統一。本人の時給閲覧・他人の時給の対象側の在籍は門で判定し既存の管理者判定と AND。`ShiftChangeRequestFacade` の依頼者本人経路（詳細・取下げ）と `ShiftSwapFacade` の申請者本人キャンセルにも `isBeyondTeamContentCap` を AND し、上限を越える本人は不在と同一応答（AC-0159-94）。SYSTEM_ADMIN は特別扱いしない（従来から拒否で変更なし） |
| `shiftbudget` | 6 | BudgetThresholdAlertService(1)、MonthlyShiftBudgetCloseService(1)、ShiftBudgetAllocationService(1)、ShiftBudgetFailedEventService(1)、ShiftBudgetSummaryService(1)、TodoBudgetLinkService(1) | 門 | シフト予算。**移行済み（PR-W5）**: 組織スコープの在籍判定のうち `BudgetThresholdAlertService`・`ShiftBudgetFailedEventService`・`ShiftBudgetSummaryService` は門（ORGANIZATION では `isMember` と同一判定）へ置換。`ShiftBudgetAllocationService`・`TodoBudgetLinkService` は ORGANIZATION スコープ限定で、D-5 凍結ストアの構築子署名を変えないため対象外リストへ理由付きで載せる。`ShiftBudgetSummaryController` の直呼び（応答 View の選択）は CMP-260910-1559 で消化サマリの認可を `ShiftBudgetSummaryFacade`／`ShiftBudgetSummaryAccessPolicy`（門 `canAccessScopeContent` ＋ BUDGET_VIEW／BUDGET_ADMIN）へ移して無くなったため、対象外リストから外した。チームの時給集計を返す必要シフト枠数の逆算（`ShiftBudgetCalcService`。保存しない計算の読み取り用 POST）は既存の MANAGE_SHIFTS 判定に、在籍と親チーム上限（`checkScopeContentAccess`）を AND |
| `signage` | 4 | SignageEmergencyService(1)、SignageScreenReadFacade(1)、SignageScreenService(1)、SignageSlotService(1) | 門 | サイネージの管理画面系。表示端末のトークン経路 `/signage/{token}` は §20.5.3、WebSocket 配信は §20.5.5 |
| `social` | 9 | AnnouncementBroadcastService(1)、AnnouncementRangeTemplateService(1)、BroadcastAudienceResolver(2)、TeamFriendFolderService(1)、TeamFriendQueryService(3)、TeamFriendViewAccessGuard(1) | 門／宛先 | TeamFriend* は門。AnnouncementBroadcastService・BroadcastAudienceResolver は宛先作成（§20.5.3）。**移行済み（PR-W10）**: 告知範囲テンプレート一覧（`AnnouncementRangeTemplateService#findAll`。AC-0159-97）・フレンドフォルダ一覧・フレンド関係の閲覧判定（`TeamFriendViewAccessGuard#canSeeFrom`）は門。フレンド一覧は `TeamFriendViewAccessGuard#requireListAccess`（門）を Controller で先に通す（`TeamFriendQueryService#listFriends` の所属確認はコンストラクタ署名が凍結ストア D-5 の照合キーのため門を注入できず未移行リストに残す。PR-Z）。フレンド管理（MANAGE_FRIEND_TEAMS）の読み取り（転送履歴・管理者フィード・受信通知・受信申請・フォロー中）は権限判定（ロールだけで通る）に `isBeyondTeamContentCapUnlessSystemAdmin`（PR-SA の区分 (a)）を AND し、拒否は各経路の権限なしと同一（SOCIAL_105 / COMMON_002）。`FriendFeedService`・`FriendNotificationService` は凍結ストアの照合キーのため Controller（トランザクションの外）で判定する。お知らせ一覧は既存の Resolver（TEAM の可視性ラダー）で上限済み（回帰）。お知らせ本文プレビューは TEAM のとき存在確認より前に上限を判定し、不在と同一の 404 ANNOUNCE_001（`isBeyondTeamContentCapUnlessSystemAdmin`。SYSTEM_ADMIN は従来どおり）。Matrix: `social.yaml`・`SocialScopeContentAccessMatrixIT` |
| `survey` | 1 | SurveyAccessGuard(1) | 門 | アンケート（F05.4）。**移行済み（PR-D3）**: 作成の在籍確認 `SurveyAccessGuard#checkCanCreate` は `checkMembershipForWrite`。一覧・詳細・統計・未回答集計の入口（`checkMembershipOrDescendant`。組織は配下ツリーの応答母集団を含む）は、同じ判定に親チーム上限を AND する門の `checkScopeContentAccessOrDescendant` へ置換。**所有者の成功経路**: 結果・CSV・回答者一覧（作成者・結果閲覧者・管理者の高速パス）と `SurveyResultAccessGuard#canViewResults` に `isBeyondTeamContentCap` を AND し、非公開チームの MEMBER 未満は作成者でも権限なしと同一の拒否。Matrix: `scope_content_matrix/survey.yaml`（作成者は在籍サポーター） |
| `team` | 5 | OrganizationTeamSearchController(1)、TeamShiftSettingsController(1)、TeamExtendedProfileService(2)、TeamSearchService(1) | 門／対象外 | TeamExtendedProfileService・TeamShiftSettingsController は門。TeamSearchService・OrganizationTeamSearchController はチーム自身の可視性述語（既存）で対象外。**移行済み（PR-W10）**: シフト設定の参照・役員/カスタムフィールドの「メンバー」判定は門。管理者向けの読み取り（サポーター・申請・サポーター設定・招待トークン・権限グループ・ブロック）は PR-SA の `isScopeAdminOrAbove`（ADMIN / DEPUTY の判定に上限を AND。ロールだけ残った元管理者を部外者と同一の 403、閲覧者本人の読み取りでは SYSTEM_ADMIN の既存許可を維持）。加盟の一覧（申請中・受信した招待・止めている招待）は `TeamAffiliationAccessGuard#requireOperatorForRead`（MANAGE_ORG_AFFILIATION に `isBeyondTeamContentCapUnlessSystemAdmin` を AND）。チーム本体・メンバー一覧・所属組織・フォロワー・拡張プロフィールは既存の Resolver で上限済み（回帰）。フォロー申請状態・自分の有効権限は本人の状態だけを返すため対象外（本人資産）。シフト設定の取得で既定行を作っていた既存不具合を是正（取得では書き込まない）。Matrix: `team.yaml`・`TeamScopeContentAccessMatrixIT` |
| `template` | 4 | OrganizationModuleController(2)、TeamModuleController(2) | 門 | チームのモジュール設定の読み取り。Organization* は対象外。**移行済み（PR-W10）**: `TeamModuleController` の一覧・カタログは門。チームの機能表示設定（`ScopeFeatureDisplayPolicyService`）は所属ロール判定に `isBeyondTeamContentCap` を AND（SYSTEM_ADMIN の既存の許可は変えない）。Matrix: `template_analytics.yaml`・`TemplateAnalyticsScopeContentAccessMatrixIT` |
| `ticket` | 1 | TicketAccessGuard(1) | 門 | 回数券。**PR-W2 移行済み**: 読み取りは薄い部品 `TicketContentAccessGate` 経由で門へ。マイチケット（一覧・ウィジェット・詳細・QR・領収書）は本人資産のため上限対象外（殿裁定 2026-12-08。従来の本人判定のまま・F08.5 顧客保護。元サポーターが自分の有効券を利用できる回帰テストあり）。商品マスタ・他人の券・スタッフ面は上限の対象（経路台帳 R-ticket-1〜11。`TicketScopeContentAccessMatrixIT`） |
| `timeline` | 7 | TimelineAttachmentAccessGuard(2)、TimelinePostService(2)、TimelinePostVisibilityAccessGuard(3) | 門＋Resolver | タイムライン（F04.1）。**PR-D2 移行済み**: 投稿の可視性判定（`TimelinePostVisibilityAccessGuard#isVisible`）は `canAccessScopeContent`（詳細・返信・投票・みたよ・ブックマークの共通入口）、フィード・ピン留めは `checkScopeContentAccess`、投稿作成・添付アップロード先は `checkMembershipForWrite`。**再 grep で表に無かった母集団経路を追加**: `TimelinePostService#getMyFeed`・`#getUserPosts`・`#searchPosts` は在籍チーム ID を `filterAccessibleTeamIds` で 1 回絞り込む（`readableTeamIds`。在籍していても上限を越えるチームの投稿を母集団に入れない。`TimelineScopeContentAccessMatrixIT`・`TimelinePostServiceTest`）。全体検索側（`TimelinePostSearchContributor`）は **PR-S 移行済み**: 母集団（`SearchViewerResolver`）で非公開チームの MEMBER 未満を外す（`GlobalSearchTeamContentMembersOnlyCapIT`） |
| `timetable` | 13 | TimetableChangeService(1)、TimetablePeriodTemplateService(1)、TimetableService(4)、TimetableSlotService(5)、TimetableTermService(2) | 門 | 時間割 **移行済み（PR-W8）**: 学期一覧・時間割一覧・現在有効・詳細・週間表示・臨時変更・スロット・教科名候補（チーム）と組織の学期・時限テンプレート（ORGANIZATION は従来と同一）を `checkScopeContentAccess`。詳細は存在確認より先に門を通す（上限で拒否された利用者に不在 ID との応答の差を出さない）。Matrix: `timetable.yaml`・`TimetableScopeContentAccessMatrixIT`（在籍なし・ロール残存と他チーム ID の IDOR も固定） |
| `todo` | 13 | MilestoneGateController(1)、ProjectAccessGuard(4)、TodoAccessGuard(2)、TodoCommentService(1)、TodoHandoffService(3)、TodoStatusLabelService(2) | 門 | TODO・プロジェクト・マイルストーン。**移行済み（PR-D3）**: 読み取りと書き込みで共用するガード（`ProjectAccessGuard`・`TodoAccessGuard`・`TodoCommentService`・`MilestoneGateController`・`TodoStatusLabelService` の参照）は、狭い側に倒して `checkScopeContentAccess` を用いる（非公開チームの MEMBER 未満は書き込みも拒否）。引き継ぎ（`TodoHandoffService`）の操作者・宛先・履歴閲覧の在籍判定は `canAccessScopeContent`。Matrix: `scope_content_matrix/todo.yaml`。**CMP-261230-1248 以降**: TODO の経路は、公開範囲によらず正式メンバー以上だけ（`TodoAccessPolicy`。サポーター・ゲストは公開チームでも不可）で、窓口 `TodoAccessGuard` に一本化した。正本は `docs/security/todo_access_policy_design.md`。プロジェクト・マイルストーンは従来どおり |
| `tournament` | 7 | OrganizationTournamentSummaryController(1)、TournamentEntryMemberService(1)、TournamentEntryTemplateService(1)、FixtureRosterService(2)、TournamentTemplateService(2) | 門 | 大会の自チーム側（エントリーメンバー等）。Organization* は対象外 **移行済み（PR-W9）**: エントリーメンバー・エントリーテンプレートの閲覧判定は在籍を門へ、主催組織の管理者（ロール判定）にも参加チームの上限を AND。メンバー表（`FixtureRosterService#requireTeamMember`・`FixtureRosterPlayerFacade#resolveMyParticipant`）と大会テンプレート（組織スコープは `checkMembership` と同一）は門。連絡スペースはチーム文脈の解決に上限を AND（チーム不在と同一の TOUR_029）。チームの大会履歴・通算成績（従来は全認証ユーザーに公開）は公開側のチームでは従来どおり、非公開チームでは正式メンバー未満を 403 COMMON_002。リーグ移籍の閲覧は `LeagueTransferService` のコンストラクタ署名が凍結ストアの照合キーのため Controller で上限を AND（従来の閲覧拒否と同一応答）。大会履歴・通算成績・リーグ移籍の閲覧で PR-W9 時点に SYSTEM_ADMIN を上限から免除していた分は Z-C 第1陣で撤去（非所属の SYSTEM_ADMIN は部外者と同一応答）。Matrix: `tournament.yaml` |
| `translation` | 20 | ContentTranslationController(14)、TranslationAssignmentController(4)、TranslationConfigController(2) | 門 | 翻訳（チームのコンテンツの翻訳本文を返すため）。**移行済み（PR-W10）**: 読み取りと中身を返す書き込み（作成・更新・状態変更。応答に翻訳本文を含む）は `checkScopeContentAccess`、ダッシュボード・公開は PR-SA の `isScopeAdminOrAbove`。組織スコープは門が checkMembership と同一判定のため挙動不変。翻訳 ID は URL のスコープに束縛して引く（IDOR は不在と同一応答）。Matrix: `translation.yaml`・`TranslationScopeContentAccessMatrixIT` |
| `village` | 4 | VillageService(4) | 対象外 | VILLAGE スコープ（チームではない） |
| `workflow` | 8 | WorkflowApprovalService(1)、WorkflowCommentService(1)、WorkflowRequestAttachmentService(1)、WorkflowRequestService(3)、WorkflowTemplateService(2) | 門 | ワークフロー申請・承認・添付 **移行済み（PR-W8）**: テンプレート・申請の一覧・詳細・作成は `checkScopeContentAccess`。申請の可視性判定（詳細・承認・コメント・添付の共通入口）は、メンバーは門、**申請者本人・ADMIN の高速パスにも `isBeyondTeamContentCap` を AND**（在籍を失い user_roles に ADMIN だけ残った人・退会後の申請者を非公開チームで通さない。拒否は従来どおり不在と同一の 404 `REQUEST_NOT_FOUND`）。Matrix: `workflow.yaml`・`WorkflowScopeContentAccessMatrixIT`（申請者は在籍なしの GUEST で seed） |

##### 組織の配下チーム集計（PR-W10・AC-0159-109。殿裁定: 件数のみは許可、中身は門）

親組織の ADMIN が配下チームを横断して表示する経路を棚卸しした（origin/main 2026-12-09）。補助 ID は `AGG-<n>`（経路台帳 `routes.tsv` は TEAM パスの GET だけを持つため本表で管理する）。

| 補助ID | 経路 | 返すもの | 判定 | 検証 |
|---|---|---|---|---|
| AGG-1 | `GET /api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown`（OrgScheduleController#getAttendanceTeamBreakdown） | チーム別の出欠件数とチーム名 | 件数のみ（非公開チーム分を含めてよい） | V-0159-109-1（応答スキーマ固定） |
| AGG-2 | 同上の `/export`（CSV） | AGG-1 と同じ件数とチーム名 | 件数のみ | V-0159-109-1 |
| AGG-3 | `GET /api/v1/organizations/{slug}/team-groups`（OrgTeamGroupController#list） | グループごとの所属チーム数・未分類数 | 件数のみ | V-0159-109-2 |
| AGG-4 | `GET /api/v1/organizations/{slug}/teams`（OrganizationController#getTeams） | 所属チームの構成情報（名前・人数・公開範囲・グループ） | 構成情報のみ（中身でない） | V-0159-109-3 |
| AGG-5 | 組織の加盟管理の一覧（OrgTeamApplication / OrgTeamInvite / OrgTeamAffiliationRestriction の GET） | 加盟の申請・招待・制限（チーム名） | 対象外（所属管理。チームの中身を返さない） | — |

中身（題名・本文・人名）を配下チーム横断で返す経路は棚卸しで見つからなかった。配下チームの中身はそれぞれのチームの経路（共通の門・Resolver）でしか読めず、非在籍の親組織 ADMIN はそこで部外者と同一応答になる（V-0159-109-4。`TeamScopeContentAccessMatrixIT` ほか W10 の Matrix IT で親組織 ADMIN を部外者と突き合わせる）。チームに MEMBER として在籍していれば各チームの経路で従来どおり読める。件数だけでも非公開チームの存在と活動量は親組織 ADMIN に見えるが、裁定どおり許容する。応答に項目を足すときは `OrgChildTeamAggregateSchemaTest` が赤になるので、中身でないことを確かめてから更新する。

#### 20.5.3 公開 EP・トークン経路（未ログインでも到達。AC-0159-08 は本表から表駆動）

非公開チームに対しては、各経路で**既存の「非公開チーム」または「不在」と同一の応答**を返す。

| 経路 | 実装 | 非公開チームでの扱い |
|---|---|---|
| `GET /api/v1/public/teams/{slug}` | `PublicTeamController` | 既存の非公開チーム応答（`PUBLIC_001` 系 404）。回帰固定 |
| `GET /api/v1/public/teams/{teamId}/posts`・`/posts/{postId}` | `PublicTeamPostController:54` | 同上（PUBLIC 記事でも返さない） |
| `GET /api/v1/public/teams/{teamId}/events` | `PublicEventController:71` | 同上 |
| `GET /api/v1/public/teams/{teamId}/timeline-posts` | `PublicTimelinePostController:72` | 同上 |
| `GET /api/v1/public/teams/{teamId}/activities`・`/activities/{id}`・`/api/v1/public/activities/{id}` | `ActivityPublicController` | 同上。`ActivityPublicContractIT` の等価性番人 AC-32 を維持 |
| `GET /api/v1/public/teams/{teamId}/faqs` | `PublicFaqController:73` | 同上 |
| `GET/POST /api/v1/public/blog-posts/{postId}/comments` | `PublicPostCommentController` | 記事が非公開チームのものなら不在の記事と同一応答 |
| `POST /api/v1/public/confirm/{token}` | `PublicConfirmationController` | トークンの宛先がそのチームで MEMBER 未満なら不在トークンと同一応答（MEMBER 以上の宛先は従来どおり） |
| `POST /api/v1/public/file-links/{token}/access`・`/download-url`、`POST /api/v1/shared-links/{token}/access` | `PublicFileLinkController`・`FileLinkController`・`SharedFileLinkService` | **多層防御**: (1) 発行 `POST /api/v1/files/{fileId}/links` は非公開チームのファイルなら 403 `FILE_SHARING_021`（新規・番号はマージ時に再確認）。(2) 非公開化（F01.2 03）と是正 migration（F01.2 04）で、そのチームのファイルのリンクを `is_active = FALSE` にする。(3) アクセス時にもファイルの所属チームの公開範囲を再確認し、非公開なら無効化済みリンクと同一応答（410 `FILE_SHARING_018`） |
| `GET /api/v1/public/market/listings`・`/listings/{id}`・`/summary`（`/regions` はマスタで対象外。`MarketController`・`MarketQueryService`・`RecruitmentListingRepository`） | 公開マーケット（募集） | **親チーム上限を掛ける**。現状は募集自身の公開範囲だけを見て Repository から直接返すため、掲載元が非公開チームの募集を一覧・詳細・`/summary` から除外する。一覧（匿名・認証済みの両方。総件数は一覧の `total`）と `/summary` の地域別件数（`MarketSummaryResponse` の `byPrefecture`・`byCity`）は、同じ述語（掲載元 `scope_type='TEAM'` のとき `teams.visibility <> 'MEMBERS_AND_ABOVE'` を JOIN 条件に入れる）で絞り、詳細は不在の募集と同一応答。**`/regions` は地域マスタの一覧で募集件数を返さないため変更対象外**（`/categories` も件数を返さないなら対象外）。募集は複数地域に属しうるため、地域別件数の合計は一覧の total と一致しない（一致を期待しない） |
| `GET /signage/{token}`（`SignageDisplayController`・`SignageAccessTokenService#validateToken`）と `/ws/signage` | サイネージ表示端末（capability トークン） | (1) 非公開チームの画面にはトークンを発行しない（`POST /api/v1/signage/screens/{id}/tokens` は 403 `SIGNAGE_009`（新規。`SignageErrorCode` の現在の最大 SIGNAGE_008＋1 で予約、確定はマージ時に origin/main で再確認））。(2) 非公開化（F01.2 03）と是正 migration（F01.2 04）で既存トークン（**期限なしを含む**）を `is_active = FALSE`。(3) 利用時も `validateToken` の後に画面の所属チームの公開範囲を確かめ、非公開なら無効トークンと同一応答（画面情報・スロット・緊急メッセージを返さない） |
| `GET /api/v1/public/blog-posts/preview/{token}`（下書きのプレビュートークン。CMP-261202-1736） | `BlogPreviewController`・`BlogPreviewQueryService#getPreview` | **親チーム上限を掛ける**（2026-12-12 殿の裁定・PR-Z で追加）。記事の所属チームが非公開なら、そのチームの正式メンバー以上（MEMBER / DEPUTY_ADMIN / ADMIN の在籍）でログインしている閲覧者だけに見せ、未ログイン・サポーター・ゲスト・部外者・ロールだけ残った元管理者は不在のトークンと同一の 404 `CMS_001`。トークン経路なので SYSTEM_ADMIN も免除しない（区分 (b)。非公開化で共有ファイルリンク・サイネージのトークンを無効にしたのと同じ考え方）。公開チームでは従来どおりトークンを知る人なら読める。固定: `ClosingScopeContentAccessMatrixIT`（R-public-41） |
| `GET /sitemap.xml`・`/sitemap-{page}.xml` | `PublicSitemapController` | 非公開チームの URL を含めない（回帰固定） |
| `GET /api/v1/public/users/{userId}/posts` | `PublicUserProfileController` | 非公開チームのスコープの投稿を含めない |
| `GET /api/v1/public/teams/search`（Discover） | `PublicDiscoverController` | 既存どおり PUBLIC のみ（回帰固定） |
| `GET /api/v1/public/teams/slug-resolve` | `PublicSlugResolveController` | 対象外（slug の実在は非機密。2026-08-04 確定） |
| `GET /api/v1/organizations/*/teams/search` | `OrganizationTeamSearchController`（F15.4） | 対象外（チームの検索 2 クラスは PR-01 の `exempt_direct_calls.txt` で既決。チームの中身を返さない） |
| `GET /api/v1/public/organizations/**`・`/api/v1/embed/organizations/**`・`/api/v1/tournaments/*/folders` | 組織・大会の公開ページ | 対象外（ORGANIZATION / TOURNAMENT スコープ。組織 PRIVATE は §20.10） |
| `GET /api/v1/public/users/{userId}`・`/api/v1/public/stats`・`/api/v1/public/billing/plans`・`/api/v1/public/feature-flags`・`/api/v1/newsletter/public/{issueId}`・`/api/v1/public/organizations/*/tournaments/**` | 公開プロフィール（表示名・アバター・登録日のみ）・ランディング集計（件数のみ）・公開価格カタログ・匿名フラグ・村ニュースレター（ログイン必須・村スコープ）・組織の公開大会 | 対象外（チームの中身を返さない・TEAM スコープでない。PR-Z3 で台帳に確定） |

実装時に `SecurityConfig` の permitAll と `@IntentionallyPublic` の全件を列挙して本表と突き合わせ、漏れがあれば本表に足す（§20.5.7）。

**実装状況（PR-P・2026-11-27）**: 本表の全行を実装・回帰固定した。突き合わせ（origin/main 2026-11-27 の `SecurityConfig` permitAll 全行と `@IntentionallyPublic` 付与 30 クラス）で、チームの中身に触れる未掲載の経路は無く、対象外の 2 行（組織内チーム検索・組織／大会の公開ページ）を追記した。
- 公開マーケット: `RecruitmentListingRepository` の市向け 6 クエリ（一覧 2・詳細 2・地域別件数 2）に同じ述語（TEAM なら `teams` に `visibility = 'MEMBERS_AND_ABOVE'` の行が無いこと）を足した。`/regions`・`/categories` は件数を返さないので不変。
- 共有リンク: `SharedFileLinkService#createLink`（403 `FILE_SHARING_021`）・アクセス時の再確認（`validateLinkForAccess` で is_active の直後、410 `FILE_SHARING_018`）・一括失効 `SharedFileLinkService#deactivateLinksForTeam(teamId)`（論理削除済みのファイル・フォルダを含む UPDATE 1 本。PR-T が呼ぶ）。
- サイネージ: `SignageAccessTokenService#issueToken`（403 `SIGNAGE_009`）・`#validateToken` の再確認（無効トークンと同一の `SIGNAGE_002`）・一括無効化 `#deactivateTokensForTeam(teamId)`（期限なし・削除済み画面を含む UPDATE 1 本。PR-T が呼ぶ）。管理画面の読み取り 4 経路（`SignageScreenReadFacade`・`SignageScreenService#listScreensForActor`・`SignageSlotService#listSlotsForActor`・`SignageEmergencyService#listEmergencyMessages`）は門に置換。購読認可は §20.5.5。
- 確認トークン: `ConfirmableNotificationConfirmService#confirmByToken` が、送り元 TEAM の通知で宛先が `isBeyondTeamContentCap` なら不在トークンと同一の `INVALID_TOKEN`。
- 公開プロフィールの投稿一覧: `BlogPostRepository#findPublicPostsByAuthorId` に同じ述語。公開記事コメント: `PublicPostCommentService#validatePublicPost` で不在の記事と同一の `PUBLIC_008`（一覧・投稿とも）。
- 論理削除済みの親チーム: JPQL で `TeamEntity` を引くと `@SQLRestriction`（論理削除済みを隠す）がサブクエリにも掛かり、非公開チームを論理削除した瞬間に `NOT EXISTS` が真へ反転して募集・記事が公開経路へ戻る。このため公開プロフィールの投稿・公開マーケットの 6 クエリ・サイネージ WS の資格照合（`SignageAccessTokenRepository#findSocketAccessByTokenHash`・`#findSocketAccessById`）は、`teams` を直接引く SQL 断片（Hibernate の `sql()` 関数）で削除状態を問わず公開範囲だけで判定する（`MembersOnlyTeamQuery` と同じ意味）。削除の前後で非表示が保たれることを `PublicRoutesMembersOnlyTeamIT`・`MarketMembersOnlyTeamCeilingIT`・`SignageWebSocketAuthorizationIT` で固定した。
- 試練: `PublicRoutesMembersOnlyTeamIT`・`MarketMembersOnlyTeamCeilingIT`・`SharedFileLinkMembersOnlyTeamIT`・`SignageMembersOnlyTeamCeilingIT`・`SignageWebSocketAuthorizationIT`。

**実装状況（PR-Z3・2026-12-12）**: 経路台帳（`scope_content_gate/routes.tsv`）の PR-P 担当 32 行を「移行済み」にし、担当を PR-Z3 に改めた。
- 門（10 行）: チーム向けの公開経路 9 本（`/teams/{slug}`・`/teams/{teamId}/posts`・`/posts/{postId}`・`/events`・`/timeline-posts`・`/activities`・`/activities/{id}`・`/api/v1/public/activities/{id}`・`/faqs`）と、チーム検索を `public.yaml`（Matrix 表）に載せ、`PublicScopeContentAccessMatrixIT` で「公開チームは見える・非公開チームは不在と同一応答（検索は 200 で目印が消える）」を 8 区分すべてで固定した。実装は従来から公開チームのみ（`findPublicTeamById`・`visibility = PUBLIC` 等）を通っていた。
- 対象外（22 行）: 組織スコープ・大会・課金カタログ・集計・匿名フラグ・村ニュースレター・公開プロフィール・チーム slug 解決（slug の実在は非機密。`PublicRoutesMembersOnlyTeamIT#チームslug解決は実データを返さない`）。
- 公開大会（`/api/v1/public/organizations/*/tournaments/**`）の順位表・対戦表に非公開チームの名前が出るのは許容する（チームの実在と名前は非機密と確定済みで、中身ではない。2026-12-12 殿裁定）。ブログプレビュートークンは PR-Z（#5726）が担当する。

#### 20.5.4 一斉配信の宛先作成（精査 M-1）

チームの中身を知らせる一斉配信の宛先は、非公開チームでは **MEMBER 以上に限る**（不変条件に頼らず上限を掛ける）。宛先解決に `AccessControlService#listActiveRegularMemberIds` 相当の集合（1 クエリ）を使う。

| 宛先作成箇所 | 現在の母集団 | 非公開チームでの扱い |
|---|---|---|
| `membership/fanout/TeamFanoutRecipientSource`（fan-out） | 在籍全員（サポーター込み） | キーセット問い合わせに「非公開チームなら role_kind=MEMBER のみ」を加える |
| `UserRoleRepository#findUserIdsByScope` を使う `ScheduleAttendanceService`・`ScheduleAttendanceSolicitationNotificationListener`・`ScheduleReminderNotificationListener`・`SurveyUniverseResolver`・`SurveyPublishNotificationListener`・`TeamSlotNoteNotifyListener`・`VisibilityTemplateEvaluator` | スコープの所属（ロール込み） | MEMBER 以上に絞る（`includeSupporters` 等のトグルが ON でも非公開チームではサポーターを含めない） |
| `social/AnnouncementBroadcastService`・`BroadcastAudienceResolver` | 配信範囲で決まる | 非公開チームを配信元・配信先とするとき MEMBER 以上に絞る |
| `recruitment/RecruitmentListingService`（宛先 SUPPORTERS） | サポーター | 非公開チームでは空集合 |
| `MembershipService#getActiveUserIdsInScopes`（検索 USER 種別） | 在籍全員 | F04.6 の母集団規則に従う |

実装時に `listActiveMemberIds` / `findUserIdsByScope` / `findActive*UserIdsByScope*` / `getActiveUserIdsInScopes` の呼び出しを grep で全件列挙し、本表と突き合わせる（§20.5.7）。

**実装済み（PR-N）**: `UserRoleRepository#findUserIdsByScope`（と COUNT 版）自体が、TEAM かつ非公開チームのとき正式メンバー以上（門の宛先判定 `filterAccessibleUserIdsInTeam` と同じ規則から、明示の GUEST ロールの人（GUEST の付与でできた MEMBER 種別の在籍を含む）を外したもの。`TeamContentAudienceEquivalenceIT` で一致を固定）に絞る（呼び出し元はすべて宛先・母集団の用途のため、生の母集団を返す版は残さない。呼び出し元の凍結署名も変えない）。`TeamFanoutRecipientSource` は非公開チームで同じ母集団（サポーター在籍＋明示の管理者は入れ、明示の GUEST は外す）の user_id 昇順キーセット、組織告知の宛先チーム（`ORGANIZATION_TEAMS`）も SQL で非公開の宛先チームを同じ母集団に限る（応援者トグル ON でも）。募集はメンバー・サポーター・フォロワーの和に `RoleService#restrictToTeamContentAudience` を掛ける。`getActiveUserIdsInScopes`（検索）は PR-S の母集団規則で対象済み。番人 `TeamContentAudienceCoverageTest` は、生の母集団（`findActiveUserIdsByScopeKeyset`・`getActiveUserIdsInScopes`・`listActiveMemberIds`・`listUserFollowerIds`・`findDistributionUserIdsForOrgTeamsAudienceKeyset`）を呼ぶメソッドが同じメソッドで絞り込みを呼ぶか、テキストの許可リスト（`team_content_audience/allowlist.tsv`。理由付き）に載ることを強制する。

#### 20.5.5 WebSocket（配信側の全 destination から棚卸し）・署名付き URL

origin/main の `convertAndSend` / `convertAndSendToUser` の全呼び出しから destination を列挙した（2026-11-25）。購読認可 Interceptor は `WebSocketConfig#configureClientInboundChannel` に登録された `MatchLiveSubscriptionInterceptor`・`EmergencyClosureSubscriptionInterceptor`・`ChatChannelSubscriptionInterceptor` の 3 つだけで、コルクボードとサイネージには無い（サイネージは CMP-261114-0713 で新設済み。下表）。コルクボードは CMP-261124-0159 PR-WS で `CorkboardSubscriptionInterceptor` を新設した。

| destination | 配信元 | 中身 | 購読認可（SUBSCRIBE） | 非公開チームでの扱い |
|---|---|---|---|---|
| `/topic/channels/{channelId}` | `ChatMessagePublisher`・`ChatTypingController` | メッセージ本文・入力中 | `ChatChannelSubscriptionInterceptor` | チーム系チャンネルは門を AND |
| `/topic/channels/{channelId}/events` | `ChatChannelEventPublisher` | チャンネルのイベント（メンバー変更等） | 同上（`/events` も同じ Interceptor の対象に**含めることを明記**して検証する） | 同上 |
| `/topic/corkboard/{boardId}` | `CorkboardEventListener` | カード本体 | `CorkboardSubscriptionInterceptor`（CMP-261124-0159 PR-WS で新設。REST と同じ門 `canAccessScopeContent`） | チームのボードは門を AND |
| `/topic/matches/{matchId}/live` | `MatchLiveBroadcastListener` | 試合速報 | `MatchLiveSubscriptionInterceptor`（匿名も F00 判定へ渡す） | Resolver 上限（§20.2）で自動 |
| `/topic/teams/{teamId}/emergency-closures/{closureId}/confirmations` | `EmergencyClosureBroadcastListener` | 臨時休業の確認状況 | `EmergencyClosureSubscriptionInterceptor` | 門を AND |
| `/topic/signage/{screenId}/emergency`・`/update` | `SignageWebSocketPublisher` | 緊急メッセージ本文・画面更新 | `SignageSubscriptionInterceptor`（CONNECT・SUBSCRIBE）と `SignageDeliveryInterceptor`（配送ごと。CMP-261114-0713 で実装）。端末は STOMP CONNECT の標準 `passcode` header にトークンを載せる（Spring がデコード時点で平文を退避・伏字化し、検証後は資格 header も除去。サーバは token ID・画面 ID・直接 peer だけを保持）。CONNECT・SUBSCRIBE・各配送で、トークンが有効（存在・未失効・期限内・許可 IP）、画面が有効（`is_active`・未削除）で購読先と一致し、画面の所属チームが非公開でない（論理削除済みのチームも公開範囲で判定）ことを DB で確かめる。`/topic/signage` 名前空間のそれ以外の宛先は `INVALID_DESTINATION`。名前空間外の wildcard 購読（`/topic/**` 等）は配送時に exact 束縛が無いため本文を配送しない（`SignageWebSocketAuthorizationIT` AC4） | 拒否（非公開化の時点で既存接続への配送も止まる。AC-0159-26b） |
| `/user/queue/notifications` | `NotificationDispatchService`・`WebSocketRelaySubscriber` | 本人宛て通知 | 本人のみ（既存） | 通知の作成時点で宛先が絞られる（§20.5.4）。送り元が非公開チームで受信者が MEMBER 未満なら送出しない（§20.3.1 と同じ述語） |
| `/topic/villages/{villageId}/lobby/presence` | `VillageLobbyPresenceService` | 村のロビー在席 | 既存 | 対象外（VILLAGE スコープ） |

- **受信資格の判定器（CMP-261124-0159 PR-WS で実装）**: チームに帰属しうる宛先ごとに `StompDestinationAuthorizer`（`common.websocket`）を 1 つ置き、購読認可（SUBSCRIBE）・送出直前の判定・既存購読の再認可の 3 か所で同じ述語を使う。`ChatChannelStompAccess`（`/topic/channels/{id}`・`/events`。REST と同じ `ChatChannelAccessGuard` の述語）・`CorkboardStompAccess`（`/topic/corkboard/{boardId}`。ボード実体のスコープで門 `canAccessScopeContent`。個人ボードは所有者だけ。REST と違い管理者ロールだけで在籍の無い利用者には配信しない）・`MatchLiveStompAccess`（`MatchAccessService#canView` に主体チームの親チーム上限を AND）・`EmergencyClosureStompAccess`（`isAdminOrAbove` に親チーム上限を AND）。**いずれも SYSTEM_ADMIN を免除しない**（§20.2 の (b)。HTTP 要求の外の WebSocket は `ReadRequestContext` で書き込みと判別できないため、免除が効く側に入れない）。新しい宛先を足したら判定器を受け持たせるか、理由つきで除外する（番人 `WebSocketTeamDestinationCoverageTest`）。
- **購読台帳と送出ガード**: inbound の最後段の `StompSubscriptionLedger` が、全ての購読認可を通った購読を「セッション × 購読 ID × 宛先」で記録する（購読者の userId〔匿名は null〕・判定器・失効キー）。outbound の `TeamContentOutboundGuardInterceptor`（範囲外機能の閉鎖・サイネージ配送の後）は、判定器が受け持つ宛先への MESSAGE フレームを送る直前に、台帳に無い購読（解除済み・記録前）への配送を落とし、台帳にある購読は判定のメモで送否を決める。メモは**セッション × 宛先**ごとに「判定結果・判定の前に読んだ失効キーの世代・有効期限 60 秒」を持ち、フレームごとに失効キーの世代を 1 回読み（relay 有効時は Valkey の `MGET` 1 回）、メモの世代と違えば DB で再判定する（1 セッション × 宛先あたり 1 回。AC-0159-96）。不合格なら落としてその購読を外す。世代を読めない（Valkey 不通）・判定が例外のときは送らない（fail-closed）。
- **失効キーと世代番号（§0 #3 の殿裁定）**: 購読は依存する失効キー（`TEAM:{id}`・`ORGANIZATION:{id}`・`CHANNEL:{id}`・`MATCH:{id}`）を持つ。試合速報は試合単位のキーも持ち、`MatchService#updateMeta` で対戦相手を変えると `StompAccessInvalidatedEvent` で失効させる。再認可で受信資格が残った購読は、失効キーを引き直す（帰属の変更後の失効を新しい帰属で受ける）。`StompAccessInvalidationListener` が次の契機で該当キーを、発行元のトランザクションの**コミット直前に処理ごとの「失効処理中」の印を足し**（`StompAccessGenerationStore#beginPending`。Valkey ではキーごとの印の集合）、**コミットかロールバックが確定した後に自分の印だけを外して世代を上げる**（世代の更新と印の取り外しは Lua で原子的。同じキーへの処理が重なっても、未確定の処理の印が 1 つでも残る間は失効処理中のまま）。失効処理中のキーに依存する購読へは、送出ガードが許可メモを使わず送らず、購読も外さない（コミット前の DB を読んだ旧資格のメモで、確定までの間に本文を届けない。失効処理中の印は印ごとに 120 秒で効力を失い（時間切れの印だけを数えない）、ノードが落ちても配信を永久には止めない）。トランザクションの外で発行されたイベントはその場で失効させる。(1) 公開範囲の変更 `TeamMembersOnlyTransitionedEvent`（外した人が 0 人でも発行される）、(2) 在籍の終了とロール変更 `MembershipChangedEvent`（除名・自主退会・ロール変更・GDPR の除名を含む）・`MembershipsBulkEndedEvent`、(3) 関連 ACL の変更 `StompAccessInvalidatedEvent`（チャンネルメンバー行の削除＝`ChatChannelEventPublisher#publishMemberKicked`）。コルクボードの共有先はボードのスコープ（チーム・組織）なので、共有先から外すことはそのスコープの在籍の終了（(2)）で失効する。世代は数値の加算でなく毎回新しい乱数値に置き換える（ストアが値を失っても古いメモと一致しない）。relay 無効（単一ノード）はノード内の表、relay 有効（複数ノード）は Valkey（`mannschaft:ws:access-gen:{key}`）に置く。**共有ストアに書けないとき**: コミット直前の「失効処理中」の書き込みに失敗したら例外で発行元のトランザクションを巻き戻す（DB だけがコミットされ他ノードに旧世代と許可メモが残る状態を作らない。Valkey 不通の間、relay 有効の構成では受信資格を減らす変更そのものが失敗する）。確定後の更新に失敗したら、キーは失効処理中のまま（全ノードで送らない）で、そのノードのメモを全て捨て、共有ストアへ届くまで 1 秒ごとに再送する（届いたら他ノードへ配り再認可する）。送出時の再判定でも失効キーを現在の帰属から引き直す。判定が一時的に失敗した（DB 障害など）ときは送らないが購読は外さず、購読を外すのは不許可が確定したときだけ。再認可の予約は失効キーの集合にまとめて重複を除き（有界）、処理中に届いた予約は 1 回の追加処理にまとめる。送出ガードは世代を読めなかったときにそのノードのメモを全て捨てる（復旧直後に旧許可を再利用しない）。一括退出をコミット後に 1 人ずつ再発行する `MembershipChangedEvent`（`appliedInIssuingTransaction`）は、`MembershipsBulkEndedEvent` で失効済みのため処理しない。
- **既存購読の再認可と解除**: `AFTER_COMMIT` で、そのキーに依存する**このノードの全購読**（外した人に限らず、匿名・部外者・他チームを含む）を台帳から列挙し、宛先ごとに一括で再認可して（チャット・チームのボードは利用者数に比例しない一括判定。組織のボードは在籍者 ID の一括取得 1 本との突き合わせ。試合速報〔Resolver に利用者複数版が無い。未ログインは 1 回にまとめる〕・臨時休業確認〔購読できるのはそのチームの ADMIN / DEPUTY_ADMIN だけで件数が管理者数で頭打ち。一括のロール解決は利用者状態の判定が単体と揃わず許可側にずれうるため使わない〕・メンバー行で判定しない横断スペース〔村・イベント・大会の各ドメインに利用者複数版の判定が無い〕は、このノードでその宛先を購読している利用者ごとの判定）、不合格の購読をブローカーの購読表から外す（`StompAccessRevoker`。専用の 1 本のスレッドで行い、要求スレッドを待たせない）。relay 有効時は失効キーを Valkey Pub/Sub（`mannschaft:ws:access-revoke`）で他ノードへ配り、各ノードが自ノードの購読を再認可する。解除は**購読単位**で、接続ごと切る ERROR フレームは送らない（同じ利用者の別の許可済み宛先は受信を続ける。AC-0159-100。当初案の「ERROR フレームで解除」は接続全体を切るため改めた）。再認可が遅れても・失効通知が欠落しても、送出ガードが世代で旧許可を使わないため、非公開化・除名・退会・ロール変更・ACL 変更をコミットした時刻以後の MESSAGE は届かない（AC-0159-37(5)・AC-0159-95）。
- **試験用の遅延フック**: 再認可の直前に呼ぶ `StompRevocationDelayHook` の実装はテストのソース（`TestStompRevocationDelayHook`。`test` プロファイル限定）にだけ置き、本番には無い（番人 `WebSocketTeamDestinationCoverageTest`）。
- **既知の制約**: (a) `AFTER_COMMIT` の世代更新はコミットと同じスレッドの直後に走るが、その間（コミット直後〜`AFTER_COMMIT` の実行までの同一スレッド内の短い区間）に、コミット前の世代で作ったメモを使う配送が出る余地は理論上残る（その区間に送られるフレームは、コミット前に発行済みの配信に限られる）。(b) `/events` の終了通知（`CHANNEL_DELETED`・`CHANNEL_ARCHIVED` と本人宛ての `MEMBER_KICKED`）は、本文の認可を緩めずに、受信資格を失った購読・外した直後 30 秒以内の購読へも届ける（FE がタブを閉じる合図。F04.2.1 §3.10。判定は `ChatChannelStompAccess#permitsTerminalNotice`。他人宛ての `MEMBER_KICKED` と本文・入力中は届けない）。(c) 除名・退会以外で受信資格を失う経路のうち、`MembershipChangedEvent` 等を発行しないもの（アカウント停止など）は、メモの有効期限 60 秒で再判定される。
- 運用（Valkey 不通時は全ノードでチームに帰属しうる宛先の配信が止まる・監視メトリクス・復旧手順）は `docs/architecture/websocket_external_broker_valkey.md` §2.8。
- 署名付き URL（R2 Presigned URL）と CDN キャッシュは、発行済みのものは**有効期限まで有効**（取り消せない既知の制約 K-6）。新たな発行は門で止める。期限の値は実装の設定値を AC-0159-37 で観測し記録する。

#### 20.5.6 FE 画面（`frontend/app/pages/teams/[slug]/` 配下 91 項目。origin/main 2026-11-25 時点の 90 項目に、F06.4.1 PR-4 の `effort-records` を足した）

`pages/teams/[slug].vue` は永続シェル（親）で、`SHELL_SEGMENTS` に一致する子ルートでだけチーム詳細を読み、`team=null` のときは `<NuxtPage/>` を描かずに `common.scopeShell.load_error_title` を出す（`handleApiError` のトーストも出る）。このため FE の実装は 2 系統に分ける。

**系統 1: シェル対象（`SHELL_SEGMENTS`。26 セグメント）— 親 `[slug].vue` で一括対応**

`info`、`members`、`invites`、`supporters`、`join-requests`、`modules`、`affiliations`、`permission-groups`、`reservations`、`nav`、`guide`、`schedule`、`todos`、`timeline`、`bulletin`、`blog`、`chat`、`member-profiles`、`activities`、`gallery`、`circulation`、`surveys`、`member-info`、`tournaments`、`match-analytics`、`projects`

- 親 `[slug].vue` の取得失敗表示: **403 も 404 も** 共通の `ScopeNotFound`（「見つかりません」。CMP-261125-1108）を出し、`handleApiError` のトーストを**出さない**。**404** は先に slug 移転のリダイレクト（`resolveSlugRedirectPath`）を試す。403 の理由表示（`TeamAccessDeniedState`）は2026-11-27 マスター裁定で取り下げた。**その他**（5xx・通信失敗）は既存の再試行表示（`load_error_title` / `load_error_body`）とトースト。
- 各子ページは個別の対応をしない（親が `<NuxtPage/>` を描かないため、子の API は呼ばれない）。

**系統 2: シェル対象外（65 セグメント）— 各ページで対応**

`activity-stats`、`activity-templates`、`admin`、`advertiser`、`analytics`、`anniversaries`、`announcements`、`annual-plan`、`audit-logs`、`billing`、`budget`、`charts`、`coin-toss`、`direct-mail`、`duties`、`effort-records`、`equipment`、`events`、`extended-profile`、`facilities`、`files`、`forms`、`friend-feed`、`friend-folders`、`friend-forward-exports`、`friends`、`gamification`、`homerooms`、`incidents`、`index`、`jobs`、`kb`、`league-transfers`、`loyalty`、`market`、`matches`、`matching`、`member-cards`、`member-fields`、`onboarding`、`parking`、`payment-requests`、`payments`、`performance`、`presence`、`queue`、`recruitment-listings`、`repair-plan`、`residents`、`safety`、`schedule-attendance`、`schedule-keeps`、`school-attendance`、`service-records`、`settings`、`shifts`、`shopping-lists`、`signage`、`skills`、`tickets`、`timeline-digest`、`timetable`、`voting`、`webhooks`、`workflows`

- 各ページは最初にチーム詳細を取得し（または共通 composable `useTeamAccessGate(slug)` を新設して使い）、403＝「見つかりません」（`ScopeNotFound`。トーストなし）、404＝slug 移転の解決が不成立なら同じ「見つかりません」、その他＝既存のエラー表示に分ける。403/404 の間は本文の API を呼ばない。
- 管理者専用画面（`settings`・`admin`・`audit-logs`・`billing`・`webhooks`・`advertiser` など）も 403 時は同じ「見つかりません」を出す（判定は既存の管理者判定のまま。理由は出さない）。
- 本文の読み込み（`onMounted` で行っていた API 呼び出し・権限取得）は `useTeamAccessGate` が返す `onOk(fn)` に渡す。`state === 'ok'` になった時点（再判定で ok に戻ったときも）でだけ呼ばれ、403/404/判定中/通信失敗の間は呼ばれない。テンプレートは `ScopeNotFound`／読み込み中／`DashboardErrorState`／本文の順に出し分ける。
- **適用状況（台帳 `teamAccessLedger.ts` の `handling` が正本）**: PR-F2a で `activity-templates`・`admin`・`advertiser`・`analytics`・`anniversaries`・`announcements`・`annual-plan`・`audit-logs`・`billing`・`budget`・`charts`・`coin-toss`・`direct-mail`・`duties`・`equipment`・`events` の 34 画面を適用済み（`gate`）。PR-F2d で `settings`（10 画面）・`shifts`（3）・`shopping-lists`・`signage`・`skills`・`tickets`・`timeline-digest`・`timetable`・`voting`・`webhooks`・`workflows`（3）の 24 画面を適用済み。F2c は下記（#4998）。F2b は台帳が正本。F06.4.1 PR-4 で新設した `effort-records` は新設時から適用済み（`gate`。台帳 `F-effort-records-1`）。人への通報の管理ページ `admin/person-reports` も系統 2 の共通ゲートを通す（台帳 `F-admin-5`）。表駆動の検証は `frontend/tests/unit/pages/teamAccessGateF2a.spec.ts`・`teamAccessGateF2b.spec.ts` と、台帳全体を入力にする `teamAccessGateAll.spec.ts`（系統 2・403/404/判定中/通信失敗で本文 API 0 回、200 は従来どおり）。
- PR-F2c で `payment-requests`・`payments`・`performance`・`presence`・`queue`・`recruitment-listings`・`repair-plan`・`residents`・`safety`・`schedule-attendance`・`schedule-keeps`・`school-attendance`・`service-records` の 23 画面を適用済み（台帳 `gate`）。検証は `frontend/tests/unit/pages/teamAccessGateF2c.spec.ts`。チーム請求 3 画面（`payment-requests/index`・`payment-requests/[id]`・`payments/advances`）は共通 composable `useTeamPaymentPage` が `useTeamAccessGate` を内蔵し、チーム判定が `ok` になるまで権限取得も本文 API も呼ばない（`gateState` で出し分け）。
- AC-0159-88 は系統 1・2 の全項目から表駆動で生成する。実装: 系統 1 は `frontend/tests/unit/pages/teamAccessShellAll.spec.ts`（親シェルの 403/404 で子ページを描かず「見つかりません」）、系統 2 は `teamAccessGateAll.spec.ts`、実ブラウザの URL 直打ちは `frontend/tests/e2e/real/team-access-gate/ac-0159-88.real.spec.ts`（`playwright-cmp261124-0159.config.ts`。不在 slug は常時、非公開チームは `AC88_PRIVATE_TEAM_SLUG` 指定時）。

#### 20.5.7 棚卸しの自動生成と突き合わせ（実装時の手順）

1. 実装 PR の作業開始時に、origin/main で次を実行して一覧を作る（各行: ファイル・行・メソッド名・呼び出し先）。
   - `git grep -n -E '\b(checkMembership|isMember)\(' -- backend/src/main/java`
   - `git grep -n -E 'listActiveMemberIds|findUserIdsByScope|findActive[A-Za-z]*UserIdsByScope|getActiveUserIdsInScopes' -- backend/src/main/java`
   - `SecurityConfig` の permitAll と `@IntentionallyPublic`、`*SubscriptionInterceptor`
   - `frontend/app/pages/teams/[slug]/` 配下のページ
2. 一覧を本節の表と突き合わせ、表に無いパッケージ・経路が出たら**本節に行を足してから**実装する（設計書を正本に保つ）。
3. 置き換え後、ArchUnit `ScopeContentAccessGateCoverageTest` が全パッケージで緑（直呼び 0・許可リストは理由付き）であることを確認する。
4. `ScopeContentAccessMatrixIT` は本節の表（門・Resolver の行）から読み取りエンドポイントを表駆動で生成し、§20.6 の検証を行う。

**実施状況（PR-Z・origin/main 2026-12-12）**:
- 直呼びの未移行リスト（`scope_content_gate/pending_direct_calls.txt`）を空にし、パッケージの見出しも消した。番人 `ScopeContentAccessGateCoverageTest` は「未移行リストに行か見出しがあれば赤」「対象外に無い直呼びは赤」に切り替えた（ラチェットの終点）。残っていた 14 行の扱い:
  - `AutomaticActivityActualPolicy#filterEligible`: `ActivityScopeAccessGuard#canAccessScopeContent`（門）を直接呼ぶ。別名 `ActivityScopeAccessGuard#isMember` は削除した（判定は同一）。
  - `AnnouncementBroadcastService#broadcast`・`BroadcastAudienceResolver#resolveForBroadcast`: 送信者の在籍確認は中身を返さない書き込みなので `checkMembershipForWrite`。`BroadcastAudienceResolver#preview`（組織スコープの宛先プレビュー）は `checkScopeContentAccess`（ORGANIZATION では `checkMembership` と同一）。宛先の上限は §20.5.4。
  - 対象外（`exempt_direct_calls.txt`。理由付き）へ分類: `AccessGuard`（`@PreAuthorize` 用の基盤。`isScopeMember` は在籍確認で、中身を返す読み取りは同クラスの `canAccessScopeContent` 系）、`PromotionService`・`DirectMailService`・`SafetyCheckService`・`TeamFriendQueryService`（TEAM の読み取りは各コントローラが門を先に通す。D-5 凍結ストアが構築子の署名を照合キーに持つため依存を足せない）、`MatchStatsController#assertCanViewOtherUserStats`（対象者の在籍の入力検証で閲覧者の認可ではない。閲覧者側は門）。
- 経路台帳（`routes.tsv`）: PR-Z でチームタグ一覧（R-quickmemo-1。`@accessGuard.canAccessScopeContent` へ置換。在籍の無い運用管理者は部外者と同一。§3.6・#4965）・下書きのプレビュー（R-public-41。§20.5.3 に行を追加）・サイネージの配信（R-ws-8・R-ws-9。`SignageWebSocketAuthorizationIT`）を移行済みにした。通知・宛先は PR-N のマージ後に突き合わせた: R-aud-*（18 行）は PR-N が分類・移行済み（宛先は `TeamContentAudienceEquivalenceIT`、対象外は `TeamContentAudienceCoverageTest` の許可リスト）。R-ws-6（`NotificationDispatchService#sendViaWebSocket`）は送り元が非公開チームで受信者が正式メンバー未満なら送らない（`NotificationDispatchTeamContentCapTest` V-0159-35-1）。R-ws-11（`WebSocketRelaySubscriber#reinjectUser`）は他ノードで送出判定を終えた本人宛てフレームの中継で、宛先の判定は送り元が行うため対象外（`WebSocketRelayMultiNodeIntegrationTest`）。`checkAdminOrAbove` だけで守る読み取り 20 経路（広告主ダッシュボード・オンボーディング・備品）は PR-Z2、PR-P 担当の公開経路は PR-Z3、残り 30 行は PR-Z4 で扱った。main で新設された人通報の管理（R-moderation-1・2。門 `checkScopeContentAccess`＋`isScopeAdminOrAbove`）も PR-Z で分類した。これで経路台帳の「未移行」は 0 件で、番人 `ScopeContentRouteLedgerCoverageTest#未移行の行が無い`（V-0159-25-1。自己検査 V-0159-25-2）が 1 行でも未移行があれば赤にする。FE 画面台帳（`teamAccessLedger.ts`）も最後の 1 件（`settings/blog.vue`。CMP-261207-0833 で新設）に `useTeamAccessGate` を適用して pending 0 件とし、`teamAccessLedger.spec.ts` が pending を 1 件でも赤にする。検証事項表（`verification_items.tsv`）の未実装は 0 件。

**PR-Z4（締めで残った経路の判定。origin/main 2026-12-12）**: 管理者・権限の判定が `user_roles` だけを見る読み取りは、在籍を失ってロールだけが残った元管理者に非公開チームの中身を読ませていたため、上限を AND した（区分 (a)。従来の判定を通過する SYSTEM_ADMIN は免除）。構築子の署名が D-5 凍結ストアの照合キーになっている Service（`ActionMemoAdminService`・`ContactableMemberService`）と、テストへの波及が大きい `AuditLogQueryService` は、コントローラで AND した（行動メモは上限だけを AND する `@accessGuard.withinTeamContentCapForRead`（既存の `withinContentCapForRead` の公開入口。管理職の判定と ACTION_MEMO_024 は従来どおり Service）、監査ログ・管理モジュールは既存の `@accessGuard.isScopeAdminWithinContentCap`、連絡先はコントローラで門の `isBeyondTeamContentCap` を見て既存と同一の 403 `CONTACT_007`）。SYSTEM_ADMIN の免除を新しい場所から呼ばない（`SysAdminBypassGuardTest` の基準線を増やさない。docs/security/03 §3.6・#4965）: Z4 で新しく付けた入口は免除なし（区分 (b)。在籍の無い運用管理者は部外者と同一応答）、ポイントのスタッフ向け読み取りは門の既存の管理権限照会（`hasScopeAdminOrPermission`・`isScopeAdmin`）に従う。固定は `ClosingZ4ScopeContentAccessMatrixIT`（`closing_z4.yaml`）。

| 経路 | 判定 | 実装 |
|---|---|---|
| 行動メモ（メンバーの WORK メモ・R-actionmemo-1） | 門（免除なし。§3.6） | コントローラの `@PreAuthorize("@accessGuard.withinTeamContentCapForRead(authentication, #teamId) and @accessGuard.isActiveAccount(authentication)")`。公開側のチームでは上限は常に真で、非管理職の 403 ACTION_MEMO_024 は従来どおり。Service の管理職の判定は `user_roles` の行の有無だけを見るため、利用停止・論理削除の後も有効な JWT と管理者ロールが残っている人を入口で拒否する（`isActiveUser`。`isAdminOrAbove` と同じ有効性の条件） |
| 管理モジュール一覧（R-admin-1）・監査ログ（R-auth-1） | 門 | コントローラの `@PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")`（非管理者の応答は従来と同一の 403 COMMON_002） |
| 連絡先申請可能メンバー（R-contact-1） | 門（区分 (b)） | コントローラで `isBeyondTeamContentCap` なら既存と同一の 403 `CONTACT_007`。在籍の無い SYSTEM_ADMIN は非公開チームでは拒否（新たな免除を足さないため） |
| ポイントのスタッフ向け読み取り（受付操作・設定・承認申請の一覧と詳細。R-loyalty-2〜5） | 門（区分 (a)） | `LoyaltyAccessPolicy#requireOperatorForRead`（門の `hasScopeAdminOrPermission`）・`#requireSettingsAdminForRead`（門の `isScopeAdmin`）。書き込みの `requireOperator`・`requireSettingsAdmin` は従来どおり |
| 帰省予定（チームに共有された他メンバーの予定。R-returnstayplan-1・2） | 門（既存で上限の内側） | `ReturnStayPlanAccessGuard#requireAuthorizedTeamId` は `role_kind='MEMBER'` の有効な在籍を必須にしており、サポーターは公開・非公開を問わず以前から拒否（コード変更なし） |
| 資格（カテゴリ・自分の資格・資格詳細・証明書 URL・マトリクス・検索・CSV。R-skill-1〜7） | 門 | カテゴリ・自分の資格は既存の `checkRegularMemberOrAbove`（在籍必須）、詳細・証明書は既存の秘匿ゲート（AC-0159-94）、マトリクス・検索・CSV は `SkillViewerAccessGuard` に上限を AND |
| 本人のポイント残高・履歴（R-loyalty-1・6） | 対象外 | 本人資産（本人が顧客として得たポイント。殿裁定の「本人資産は上限対象外」） |
| 課金の権利サマリ・ベータ特典・運営の親組織候補（R-billing-1〜3） | 対象外 | 契約・運営の情報でチームの中身ではない |
| ブログ設定（R-cms-1） | 門（PR-ALIC-BE で分類し直し。区分 (b)） | 当初は「運営の設定値」として対象外に分類したが、入口の `hasAdminOrPermissionInScope` が `user_roles` だけを見ており、在籍を失ってロールだけが残った元管理者に非公開チームの設定を返していた（アリシゼーション ALIC-2）。読み取りは `BlogScopeSettingsAccessGuard#requireScopeManagerForRead` で上限を AND し、越える人は部外者と同じ 404 `CMS_*_NOT_FOUND`。更新（PUT）は従来どおり |
| 公開設定（R-publicview-1）・支援者名の開示設定の変更履歴（R-publicview-2） | 対象外 | 運営の設定値。変更履歴の入口は `@accessGuard.isScopeAdmin`（PR-SA で非公開チームの在籍の無いロールを読み取りで拒否済み） |
| 参加申請の一覧（R-joinrequest-1）・オーナー委譲の打診（R-role-1）・再招待依頼（R-role-2） | 門（PR-ALIC-BE で分類し直し。区分 (b)） | 当初は入口・権限管理として対象外に分類したが、いずれも管理者向けに申請者・相手・依頼者（利用者 ID・申請文・表示名）を返す読み取りで、管理者の判定が `user_roles` だけを見ていた（アリシゼーション ALIC-1・2）。上限を AND し、越える人には部外者と同一応答（参加申請は 404 `JOIN_REQUEST_001`、委譲打診・再招待依頼は 403 `COMMON_002`） |
| 自分の参加申請（R-joinrequest-2） | 対象外 | 入口（申請者は非所属が前提。本人の申請だけを返す） |
| FAQ 編集画面（R-faq-1） | 対象外（殿の裁定待ち） | 公開ページに載せる FAQ の編集。入口は `@accessGuard.isScopeAdmin`（PR-SA で読み取りの在籍の無いロールを拒否済み） |

**PR-ALIC-BE（アリシゼーションの裏取り。2026-12-17）**: 経路台帳の TEAM の GET を、在籍のある ADMIN・在籍を失って `user_roles` の ADMIN だけが残った元管理者・部外者の 3 人で非公開チームに投げて比べたところ、元管理者だけが 200 を受ける管理者向けの GET が 7 本あった。番人を置いて全 GET を流すと、さらに他メンバーの試合統計（R-match-12・13）・頑張り記録のテンプレート設定（R-effortrecord-1）で元管理者だけが認可を通る経路が見つかった（「対象外」に分類されていた参加申請一覧・ブログ設定・委譲打診・再招待依頼・確認通知の下書き、「門」の回覧統計、「Resolver」のキープ一覧）。分類の誤りは台帳を読むだけでは見つからないため、**台帳の分類に依らず全 GET を実際に呼んで比べる番人** `RoleOnlyAdminTeamGetParityIT`（§20.6）を置いた。新しく上限を付けた入口は docs/security/03 §3.6 に従い SYSTEM_ADMIN も免除しない（区分 (b)。`isBeyondTeamContentCap` / `findTeamIdsBeyondContentCapWithoutExemption`）。書き込みの管理者判定は規則 9 のとおり従来と同一。

| 経路 | 判定 | 実装 |
|---|---|---|
| 参加申請の一覧（R-joinrequest-1） | 門 | `JoinRequestService#listForReviewers` の TEAM 分岐で `isBeyondTeamContentCap` を AND。越える人は部外者と同一の 404 `JOIN_REQUEST_001`（申請者・申請文・日時を返さない） |
| 回覧統計（R-circulation-2） | 門 | 台帳では門だったが、`CirculationService#getStats` は `checkAdminOrAbove`（`user_roles` のみ）だけで守っていた。`isBeyondTeamContentCap` で部外者と同一の 403 `COMMON_002` |
| ブログ設定（R-cms-1） | 門 | 上表のとおり（読み取りだけ） |
| 委譲打診（R-role-1） | 門 | `OwnershipTransferOfferController#listPendingTeamOffers` で `isBeyondTeamContentCap` なら 403 `COMMON_002`（Service の `isAdmin` の拒否と同一） |
| 再招待依頼（R-role-2） | 門 | `InviteReissueRequestService#list` で招待権限の判定の後に `isBeyondTeamContentCap` を AND（403 `COMMON_002`）。再招待・見送り（書き込み）は従来どおり |
| キープ一覧（R-schedule-15） | 門（Resolver から分類し直し） | 一覧は Resolver を通らず `hasRoleOrAbove`（`user_roles` のロールも数える）だけで守っていた。`ScheduleKeepAccessGuard#requireScopeAccess` で読み取りの要求だけ上限を AND（不在と同じ 404 `KEEP_NOT_FOUND`）。作成・並べ替えは従来どおり。個々のキープは Resolver（`canViewUuid`）が上限を課す |
| 他メンバーの試合の個人統計・タイムライン（R-match-12・13） | 門（区分 (b) を追加） | 番人が見つけた漏えい。`MatchStatsController#assertCanViewOtherUserStats` の管理者の短絡（`isAdminOrAbove`）に `MatchStatsAggregationService#isViewerBeyondTeamContentCap`（コントローラの構築子は D-5 の凍結キーのため注入済みのサービス経由）を AND。越える人は部外者と同じ 403 `MATCH_010` |
| 頑張り記録のテンプレートの指標設定（R-effortrecord-1） | 門（区分 (b) を追加） | 番人が見つけた漏えい。`EffortTeamAccessGuard#requireTemplateManagerForRead` で `checkAdminOrAbove` に上限を AND（テンプレートの検索より前。部外者と同じ 403 `COMMON_002`）。更新は従来どおり |
| 支払い明細 CSV（R-payment-9） | 門（判定順を変えた） | 上限を項目を探すより前に判定する（`TeamPaymentExportController#exportPaymentsCsv`）。元管理者は実在・不在どちらの項目 ID でも部外者と同じ 403 `COMMON_002` で、項目の実在を推測できない（殿の裁定: 存在の手がかりを残さないことを優先）。「不在 ID の応答は公開範囲で変わらない」契約（`PaymentScopeContentAccessMatrixIT#不在IDの応答は公開範囲で変わらない`）は正当な閲覧者（MEMBER 以上）についての契約として保つ。番人の許可リストからは外し、`PaymentScopeContentAccessMatrixIT#元管理者のCSVは実在不在によらず部外者と同一応答` で固定 |
| 確認通知の下書き（R-notification-8・9） | 門（PR-ALIC2 で対象外から分類し直し。区分 (b)） | 当初は本人が書いた下書きだけを返す本人資産として対象外に据え置き、番人の許可リストに載せたが、入口の `checkAdminOrHasPermissionInScope` が `user_roles` だけを見るため、非公開チームで在籍を失った元管理者は一覧 200（空）・詳細 404、部外者は 403 と応答が食い違い、「以前ロールを持っていた」手がかりになっていた（アリシゼーションの修正後の実機確認）。`TeamConfirmableNotificationDraftController#authorize` で下書きの検索・書き込みより前に `isBeyondTeamContentCap` を判定し、上限を越える人には部外者と同じ 403 `COMMON_002`（§3.6 により SYSTEM_ADMIN も免除しない）。許可リストの 2 行は削除した（縮める一方）。固定: `NotificationScopeContentAccessMatrixIT`（`notification.yaml` の R-notification-8・9 と元管理者の同一応答） |
| 自分の有効権限（R-team-6） | 対象外（応答をそろえた） | 本人の状態だけを返すが、元管理者に ADMIN と全権限を返して画面が管理者の導線を出していた（ALIC-3）。上限を越えるチームでは部外者と同じ形（`roleName: null`・`permissions: []`・管理者の旗はすべて false）を返す |
| 所属チーム一覧 `/me/teams`・業務アラート `/admin/business-alerts/summary`（TEAM の経路の外） | 上限で除外 | `user_roles` だけが残ったチームも列挙して、非公開チームの名前・人数・管理者の旗を返していた（ALIC-3）。`findTeamIdsBeyondContentCapWithoutExemption` で一括 1 回判定して外す。業務アラートは外した結果管理チームが残らなければ `@PreAuthorize` で拒否される部外者と同じ 403 `COMMON_002`（合計件数は残ったチームで数え直す） |
| チームの人数（`metadata.memberCount`・一覧の `memberCount`・`teams.member_count`）とメンバー一覧（R-team-5・R-team-1） | 定義をそろえた | F01.2 02「チーム・組織のヘッダと一覧のメンバー数」は「現役メンバーシップと役職付与の両方」を数えるが、非公開チームでは在籍の無い役職付与（元管理者・GUEST）は規則 9 で部外者と同一のため、**非公開チームでは在籍中の memberships だけ**を数え、一覧にも出さない（ALIC-6。`ScopeMemberCountSql`・`TeamRepository#recalculateMemberCounts` / `#countLiveMembers`・`TeamService#getMembers` / `#getAllMembers`）。公開範囲がメンバー限定の境界をまたぐ変更（非公開化・再公開の両方向。`TeamVisibilityTransitionFacade`）は、チーム行の公開範囲を書き換える前に在籍数を確定するため、遷移先の公開範囲を引数で渡す `#countLiveMembersAs` で数え直す（非公開化の SQL の本数は同じ。再公開で非公開の間に除いた人を戻す。`TeamVisibilityTransitionIT#非公開化の直後に人数がそろう` が往復を固定）。公開側のチームは従来どおり |

固定: `RoleOnlyAdminAlicizationRegressionIT`（各不備の回帰と公開チームの対）・`AlicizationBeScopeContentAccessMatrixIT`（`alicization_be.yaml`。門に分類し直した 4 経路の 8 区分と元管理者・親組織 ADMIN）・`RoleOnlyAdminTeamGetParityIT`（全 GET の番人）。

**PR-E2EFIX（実機 E2E #5901 の所見。2026-12-16）**: 行動メモの投稿先候補（`GET /action-memos/available-teams`）は `user_roles ∪ memberships` の所属をそのまま返していたため、在籍を失ってロールだけが残った元管理者に非公開チームの名前が出ていた。候補は投稿（書き込み）の判定と同じ区分 (b)（`findTeamIdsBeyondContentCapWithoutExemption`。SYSTEM_ADMIN の免除なし）で絞り、投稿（`publish-to-team`・`publish-daily-to-team`）も `isBeyondTeamContentCap` で非所属と同じ 404 `ACTION_MEMO_019` にする。公開側のチームは従来どおり。`ActionMemoScopeService` の構築子は D-5 凍結ストアの照合キーのため、絞り込みはトランザクションを開かない `ActionMemoPostTargetService` に置いた。固定は `ActionMemoPostTargetContentCapIT`。FE は、シェル（チーム・組織）が判定（詳細の取得）を終えて閲覧できると決まるまで `feature-display-policies` を取得しない（AC-0159-98。拒否のとき子の API は 0 本）。また、拒否・取得失敗でシェルが子ページを描かないときは、遷移の読み込み表示をシェルが終える（`useSettleNavigationWithoutChildPage`。子ページの Suspense が完了を知らせないため、全画面スピナーが残っていた）。

### 20.6 番人（ガードテスト）

- `ScopeContentAccessMatrixIT`（新設）: §20.5.2 の棚卸し表（門・Resolver の行）と §20.5.3 の公開 EP 表から読み取りエンドポイントを**表駆動**で生成し、非公開チームに対して、**期待値を「既存の認可 AND 親チーム上限」**とする（MEMBER 一律 200 とはしない）。各エンドポイントの行に既存の許可ロール・所有者条件・ACL（例: `ShiftHourlyRateAuthorizer` の他人の時給は管理者のみ、回覧の受信者 ACL、チャンネルメンバー行）を記載し、権限あり側は「本戦役前に 200 だった閲覧者は 200 のまま」、権限なし側（在籍サポーター（是正前データを模したフィクスチャ）・GUEST・部外者・他チームのメンバー・他組織のメンバー）は**部外者と同一応答**を表駆動で検証する。期待値表は本戦役前の実挙動を記録して作り（スナップショット）、上限の追加で変わるのは権限なし側だけであることを確かめる。公開チーム（`SUPPORTERS_AND_ABOVE`）では従来の結果を回帰固定する。
- `ScopeContentAccessGateCoverageTest`（新設・ArchUnit）: **全パッケージ**の Service / Guard / Controller / Facade / Listener から `AccessControlService#checkMembership` / `#isMember`（および `ActivityScopeAccessGuard` 等の同名ラッパ）を直接呼ぶと落ちる。呼び出しは `ScopeContentAccessGate` の `checkScopeContentAccess` 系か `checkMembershipForWrite` のどちらかに書き分ける（§20.5.1）。例外は理由付きの許可リスト（クラス名＋理由）だけ。
- `ScopeContentAccessGateReadOnlyArchTest`（PR-D0・ArchUnit）: 門が読み取り専用であること（§20.3「門の読み取り専用の番人」）。D-3T が門を認可境界として展開を止める前提条件。自己検査は `ScopeContentAccessGateReadOnlyGuardConditionTest`。
- `ScopeContentAccessGateEquivalenceTest`（新設）: 非公開チームで、閲覧者ロール（ADMIN / DEPUTY_ADMIN / MEMBER / SUPPORTER / GUEST / 非在籍の親組織 ADMIN / 部外者 / SYSTEM_ADMIN）ごとに、門（`canAccessScopeContent`）と Resolver（`canView(TEAM, teamId)`）の結果が一致する（SYSTEM_ADMIN は既存挙動どおりの差を許可リストで明示）。
- `TeamContentAudienceCoverageTest`（新設・ArchUnit）: §20.5.4 の宛先作成メソッドを、非公開チーム用の絞り込みを経ずに通知・fan-out へ渡す呼び出しを禁止する（許可リストは理由付き）。
- `MembersOnlyTeamEntryChokePointTest`（新設・ArchUnit）: `memberships` への SUPPORTER 在籍の作成・変更と `user_roles` への GUEST 付与が、入口の関所（F01.2 03「入口の関所」）以外から行われないこと（入口の網羅の番人。精査 S-5）。
- `MembersOnlyTeamSupporterInvariantIT`（新設）: 非公開化・招待承諾・申請承認・ロール変更の操作列の後、非公開チームに在籍中の SUPPORTER（`memberships.role_kind='SUPPORTER' AND left_at IS NULL`）と GUEST（`user_roles`）が 0 件であること。
- `RoleOnlyAdminTeamGetParityIT`（PR-ALIC-BE・新設）: 経路台帳（`routes.tsv`）の HTTP の GET 行**すべて**（分類が「対象外」「Resolver」「門」のどれでも。公開経路を含む）を、非公開チームに対して在籍を失って `user_roles` の ADMIN だけが残った元管理者と部外者で呼び、status・`error.code`（両者 2xx なら時刻の項目を除いた本文）が食い違えば赤にする（分類の誤りを台帳の外から捕まえる）。正当な例外（本人の下書きなど本人分だけを返す経路）は `scope_content_gate/role_only_admin_parity_allowlist.tsv` に補助 ID と理由を載せ、食い違わなくなった行・台帳に無い行は赤（縮める一方）。偽 green 防止に、在籍のある ADMIN で 2xx になる経路の下限を持つ。
- **入口経路の台帳の扱い（CMP-261010-1128）**: チームの `GET /api/v1/teams/{slug}/supporter-entry` は `routes.tsv`（`SCOPE_ROUTES_REGENERATE=1` で再生成）に分類「対象外」で載せる（理由: 名前と本人の申請状態だけを返し中身を返さない。資格なしは一律 404。メンバー限定のチームでは管理者を含め誰にでも 404）。`ScopeContentRouteLedgerCoverageTest`・`ScopeContentAccessMatrixIT`・検証事項表との双方向一致が緑のままで、`RoleOnlyAdminTeamGetParityIT` は在籍を失った元管理者を部外者と同じ 404 として扱う。組織の入口は台帳の対象外（TEAM スコープの GET ではない）だが同じ一律 404 の試験を持つ。入口の判定は `…AccessGate`（`SupporterEntryAccessGate`）の命名でシグナル (B) を持ち、`MembersOnlyTeamEntryChokePointTest` は自己登録の関所が `isMembersOnlyVisibility` を共用して**判定結果（enum）を返す**形を要求する（`rejection` の呼び出しの要求だけを外す。承認・招待の `TEAM_073`（`GUARDED_ENTRIES`）の監視は変えない）。
- Resolver: `AbstractContentVisibilityResolver` の上限判定の単体テスト（チーム 4 段 × 閲覧者ロール 6 種＋未ログイン＋SystemAdmin の全組合せ）と、問い合わせ本数の番人（`filterAccessible` で 50 チーム混在でも追加問い合わせ 1 本）。

### 20.7 非機能要件

- 1000 万ユーザー・チーム数十万を前提とする。上限判定の追加コストは `filterAccessible` 1 回あたり問い合わせ 1 本（`teams` の主キー IN）まで。ループ内 Repository 呼び出し禁止。
- 閲覧者のロールが既に MEMBER 以上のチームは上限が発動し得ないため、Resolver（`MembershipBatchQueryService`）は非公開チームの問い合わせに載せない。direct の TEAM すべてで MEMBER 以上なら 1 本も撃たない（在籍メンバーの閲覧の問い合わせ本数は本戦役前と同一。F03.16 AC-29 等の本数番人を維持）。委任役割で MEMBER 未満へ差し替える経路（`*Delegated*`）だけは、差し替えたチームを必要時に 1 本で引き直す。
- 検索の母集団除外は `SearchViewerResolver` の既存の定数回の問い合わせに相乗りさせ、所属スコープ数に比例させない。
- 非公開化の後始末（F01.2 03）は集合演算の UPDATE で行い、対象人数に比例した行単位の問い合わせを行わない（通知の作成のみ件数比例・非同期）。
- 検証の主手段は**問い合わせ本数の番人**（Hibernate statistics）と **`EXPLAIN` の索引確認**とする（精査 M-7）。性能の実測は補助。

### 20.8 i18n キー（FE。6 言語 ja/en/zh/ko/es/de 全てにその言語の訳を入れる）

> **取り下げ（2026-11-27）**: 403 の理由表示を廃止したため、`team.access.*`（`forbiddenTitle` / `forbiddenBody` / `notFoundTitle` / `notFoundBody` / `backToHome`）と部品 `TeamAccessDeniedState` は作らない（実装も削除済み）。チーム配下の 403/404 は既存の `common.scopeNotFound.*` を使う（CMP-261125-1108）。

非公開化の確認・統計・設定のキーは F01.2 02 / F06.4 §15 に記載する。BE のエラーメッセージ（`messages_{ja,en,zh,ko,es,de}.properties`）は新規コード（TEAM_073 / TEAM_074 / ACTIVITY_024 / ACTIVITY_025 / FILE_SHARING_021 / SIGNAGE_009）を 6 言語で登録する。非公開化で外したことを知らせる通知の題名・本文も BE の 6 言語メッセージ（F01.2 02）で持つ。

### 20.9 受け入れ条件（AC。本戦役の正本一覧）

区分の略記: **権限あり**＝そのチームの MEMBER・ADMIN（必要に応じ DEPUTY_ADMIN）／**権限なし**＝そのチームのサポーター（是正前データを模して直接 INSERT したフィクスチャ）・GUEST・部外者（ログイン済み非所属）／**他テナント**＝別チーム・別組織の ADMIN / MEMBER。「部外者と同一応答」は status・`error.code`・`error.message` の完全一致を指す。

#### 実機 E2E の前提データ

- **(a) 外されたサポーター（正規フロー）**: 公開チーム（`SUPPORTERS_AND_ABOVE`）で ADMIN が SUPPORTER 招待を発行 → サポーター用アカウントが UI で承諾 → ADMIN が `/teams/{slug}/info` で「メンバー限定」へ変更して了承、の順に UI で作る。DB を直接書かない。
- **(b) 非公開チームに在籍するサポーター・GUEST（是正前データを模したフィクスチャ）**: 正規の UI では作れない状態のため、seed スクリプト `backend/scripts/seed-cmp0159-e2e.js`（既存 `seed-f087-visibility-e2e.js` と同じ形式・`INSERT IGNORE` で冪等）で作る。SUPPORTER は `memberships`（`scope_type='TEAM'`・`role_kind='SUPPORTER'`・`left_at IS NULL`）の行だけを作り、`user_roles` には行を作らない（V60.010 以降・CMP-261124-0157 の正しい形）。GUEST は `user_roles` に GUEST の行だけを作り、`memberships` は作らない。`roles.id` は数値を直書きせず `SELECT id FROM roles WHERE name = 'SUPPORTER'`（GUEST も同様）で引く。ユーザーのメールは `e2e-0159-<役割>-<実行ID>@test.mannschaft.local` とする。
- **(c) 使い捨てチーム**: 実行ごとに E2E 専用チーム（slug `e2e-0159-<実行ID>`、公開チームと非公開チームの 2 つ）を UI または API で作り、終了時に後始末スクリプトで論理削除し、残骸（そのチーム宛ての `notifications`・`invite_tokens`・`invite_token_claims`・`supporter_applications`・`shared_file_links`・`signage_access_tokens`・seed したユーザー）を作成元を確かめたうえで削除する（テスト作成データの削除はマスター事前許可済み。既存の利用者データ・作成元不明のデータは含めない。テストユーザー 991783 / 991784 は消さない）。
- **(d) ログインアカウント（5 区分）**:

| 区分 | アカウント | 対象チームでの状態 |
|---|---|---|
| 管理者 | `e2e-0159-admin-<実行ID>` | 両チームの ADMIN |
| メンバー | `e2e-0159-member-<実行ID>` | 両チームの MEMBER |
| サポーター | `e2e-0159-supporter-<実行ID>` | (a) の正規フローで加入→非公開化で外れる／(b) のフィクスチャで非公開チームに在籍 |
| ゲスト | `e2e-0159-guest-<実行ID>` | (b) のフィクスチャで非公開チームの GUEST |
| 部外者・他テナント | `e2e-0159-outsider-<実行ID>`・`e2e-0159-otheradmin-<実行ID>` | どちらのチームにも所属しない／別チーム（別組織）の ADMIN |

未ログインは Cookie なしのブラウザで踏む。

**スクリプト（PR-Z）**: `node backend/scripts/seed-cmp0159-e2e.js users --run-id <実行ID>`（(d) のアカウント）→ UI / API で (c) のチームを作る → `register-team --run-id <実行ID> --slug e2e-0159-<実行ID>-…`（チームを記録するだけで変更しない）→ 非公開チームについて `fixture --run-id <実行ID> --slug …`（(b)）。作った行の ID は記録ファイル（既定 `~/.mannschaft-e2e/cmp0159-<実行ID>.json`。数日で消える scratchpad には置かない）に残し、後始末 `node backend/scripts/cleanup-cmp0159-e2e.js --run-id <実行ID> [--dry-run]` は記録した ID だけを、メール・slug が記録どおりであることを確かめたうえで 1 トランザクションで消す（チームは論理削除。テストユーザー 991783 / 991784 は触れない）。`users` は (d) に加えて副管理者（`deputy`）と、在籍を失ってロールだけ残った元管理者（`staleadmin`）のアカウントも作り、`stale-admin --run-id <実行ID> --slug …` で元管理者に `user_roles` の ADMIN 行だけ（`memberships` なし）を入れる。

**実機 E2E の spec**: `frontend/tests/e2e/real/team-access-gate/cmp0159-members-only.real.spec.ts`（`playwright-cmp261124-0159.config.ts`。前提データの作成から後始末までを自分で行う）が、(a) の正規フロー・公開範囲の変更（AC-0159-60・60b・60d）・開いていたタブの再判定（AC-0159-98）・外された人の一覧と直打ち（AC-0159-61）・通知（AC-0159-36）・チャットの WebSocket（AC-0159-37 の一部）・主要画面の直打ち（AC-0159-86〜88）・活動統計（AC-0159-85）・ブログ下書きのプレビュートークン・元管理者・SYSTEM_ADMIN を、各ロールの実ログインで画面から踏む。サポーターの正規フローは範囲外機能の閉鎖キー（`FEATURE_EXTENDED_SCOPE_ENABLED`）が閉じていると `FEATURE_GATE_001` で拒否されるため、spec の間だけ管理 API で開けて元に戻す。全画面の表駆動（AC-0159-88）は `ac-0159-88.real.spec.ts` を、同じ前提データ（`CMP0159_KEEP_DATA=1` で残す）に対して流す。

#### G. 上限判定・共通の門

- **AC-0159-01**: 非公開チームの TEAM コンテンツ（コンテンツ自身は PUBLIC）について、Resolver `canView` は権限ありで true、権限なし・他テナント・未ログインで false。
- **AC-0159-02**: 同じコンテンツが `SUPPORTERS_AND_ABOVE` / `GUESTS_AND_ABOVE` / `PUBLIC` のチームにあるとき、結果は本戦役前と同一（回帰）。
- **AC-0159-03**: `filterAccessible` に 50 チーム（4 段混在）のコンテンツ 500 件を渡しても、追加の問い合わせは 1 本（Hibernate statistics で計測）。
- **AC-0159-04**: `ScopeContentAccessGate#checkScopeContentAccess` は非公開チームで MEMBER / DEPUTY_ADMIN / ADMIN を通し、SUPPORTER / GUEST / 部外者を 403 `COMMON_002`（`checkMembership` の部外者拒否と同一）で拒否する。ORGANIZATION スコープでは `checkMembership` と結果が全件一致する。
- **AC-0159-05**: `checkMembership` の結果は本戦役前と全件一致（書き込み経路の回帰）。
- **AC-0159-06**: チームを公開→非公開に変更した直後の次のリクエストから上限が効く（キャッシュで旧判定が残らない）。非公開→公開も同様に即時。
- **AC-0159-07**: SYSTEM_ADMIN の各経路の結果は本戦役前と同一（新たなバイパス・拒否なし）。※incident は CMP-261225-1240 で撤去済み（所属しない SYSTEM_ADMIN は部外者と同一）。※チャットの閲覧・存在秘匿は CMP-261227-2127 で撤去済み（所属しない SYSTEM_ADMIN は部外者と同一）。
- **AC-0159-08**: §20.5.3 の表の**全行**（未ログイン・ログイン済み部外者・外されたサポーターの各閲覧者）について、非公開チームでは表の「非公開チームでの扱い」どおりの応答になり、本文に中身が出ない（表駆動）。公開チームでは本戦役前と同一。`ActivityPublicContractIT` の等価性番人（AC-32）とサイトマップの回帰が緑のまま。
- **AC-0159-09**: 非公開チームに在籍しない親組織の ADMIN は、チーム詳細・§20.5.2 の門の経路とも部外者と同一応答。そのチームに MEMBER として在籍していれば見える。
- **AC-0159-94**: `ScopeConcealingAccessGate` の所有者一致・`permitted`・在籍メンバーの成功経路でも、所属チームが非公開でスコープのロールが MEMBER 未満なら不在と同一の 404（拒否経路でもそうした在籍者は 403 ではなく不在と同一）。上限を越える所有者でも ADMIN / DEPUTY_ADMIN の資格があれば従来どおり許可。公開チームでは所有者経路の結果が本戦役前と同一（単体＋IT）。検証事項 V-0159-94-1〜4。
- **AC-0159-107**: 経路台帳（`backend/src/test/resources/scope_content_gate/routes.tsv`。補助 ID `R-<pkg>-<n>`・`R-public-<n>`・`R-aud-<n>`・`R-ws-<n>`）・Matrix 表（`scope_content_matrix/<package>.yaml`）・コード側の読み取りエンドポイント一覧（`RequestMappingHandlerMapping` が読むのと同じ合成済みマッピングから TEAM スコープ・公開経路の GET を導出）・検証事項表（`verification_items.tsv`。`V-0159-<AC>-<n>`）が双方向に一致し、どれか 1 件を削除・追加すると `ScopeContentRouteLedgerCoverageTest` が赤になる（自己検査で固定）。台帳は再生成モード（`SCOPE_ROUTES_REGENERATE=1`）でコードから導出し、手書きしない。検証事項 V-0159-107-1〜7。

#### D. ドメイン別（各行: 非公開チームで 権限あり=**既存の認可どおり**（本戦役前に 200 だった閲覧者は 200。既存の追加認可・所有者条件・ACL で拒否されていたものは拒否のまま）／権限なし・他テナント=部外者と同一応答／公開チーム SUPPORTERS_AND_ABOVE ではサポーターの結果が本戦役前と同一／FE の該当画面 URL 直打ちで権限なし・他テナントは §20.8 の理由表示、不在 slug は「見つかりません」）

- **AC-0159-10** 掲示板（スレッド一覧・詳細・返信・既読状況）
- **AC-0159-11** ファイル共有（フォルダ一覧・ファイル詳細・ダウンロード URL 発行。発行 URL が返らないこと）
- **AC-0159-12** タイムライン（チームフィード・投稿詳細・添付取得）【PR-D2 実装: `TimelineScopeContentAccessMatrixIT`（表駆動＋マイフィード・ユーザー投稿一覧の母集団）・`TimelinePostServiceTest#MembersOnlyCap`】
- **AC-0159-13** 活動記録（一覧・詳細・コメント。PUBLIC 記録も権限なしには返らない）
- **AC-0159-14** スケジュール（予定一覧・詳細・年間計画・イベントカテゴリ）【PR-D2 実装: `ScheduleScopeContentAccessMatrixIT`・`ScheduleServiceTest`・`ScheduleCrossRefServiceTest`】
- **AC-0159-15** ブログのタグ・連載一覧【PR-D2 実装: `CmsScopeContentAccessMatrixIT`・`BlogTagServiceTest`・`BlogSeriesServiceTest`】
- **AC-0159-16** アンケート（一覧・詳細・集計）【PR-D3 実装: `SurveyScopeContentAccessMatrixIT`（作成者が在籍サポーターでも結果・回答者一覧は部外者と同一応答）】
- **AC-0159-17** 回覧（一覧・詳細。受信者に指定されていても権限なしは不可）【PR-D3 実装: `CirculationScopeContentAccessMatrixIT`（読み取り本体は CMP-261206-0222）】
- **AC-0159-18** ギャラリー（アルバム一覧・写真一覧・画像 URL 発行）【PR-D2 実装: `GalleryScopeContentAccessMatrixIT`・`PhotoServiceTest#MembersOnlyCap`・`GalleryMediaUploadServiceTest#MembersOnlyCap`】
- **AC-0159-19** ナレッジベース（ページ一覧・詳細）【PR-D3 実装: `KnowledgebaseScopeContentAccessMatrixIT`】
- **AC-0159-20** TODO・プロジェクト（一覧・詳細）【PR-D3 実装: `TodoScopeContentAccessMatrixIT`】
- **AC-0159-21** チャット: チャンネルメンバー行を残したまま外されたサポーター（フィクスチャ）について、(a) 自分のチャンネル一覧にそのチームのチャンネルが出ない、(b) チャンネル詳細が部外者と同一応答、(c) メッセージ本文の取得が部外者と同一応答、を**別々に**検証する。権限ありは従来どおり。【PR-D4 実装: `ChatScopeContentAccessMatrixIT`（(a)(b)(c) を別メソッド＋`_chat.yaml` の表駆動）】
- **AC-0159-22** フォーム（テンプレート一覧・提出一覧・提出詳細）【PR-D3 実装: `FormsScopeContentAccessMatrixIT`（提出者が在籍サポーターでも PDF は部外者と同一応答）】
- **AC-0159-23** ダッシュボード（チームダッシュボードのウィジェット、個人ダッシュボードのチーム由来項目・要対応一覧に非公開チームの項目が権限なしには出ない。件数バッジも含めない）【PR-D4 実装: `DashboardScopeContentAccessMatrixIT`（チームダッシュボード・要対応の表駆動、未読件数バッジ・一括取得・チャットハブ・ウィジェット可視性設定、N+1 番人。PR-D4b で自分の投稿〔非公開チームから外された投稿者・上限を越える在籍者、除外後も 5 件を埋める、投稿チーム数に比例しない〕と直近予定のシフト〔権限なしではシフトだけ消え、本人の予約は残る。チーム数に比例しない〕を追加）・`ScopeContentAccessGateBeyondCapBatchTest`・`DashboardServiceTest`（自分の TODO を表示候補の行で判定。PR-D4b）・`TimelineOwnPostContentCapQueryServiceTest`】
- **AC-0159-24** コルクボード・ブログ記事本体（回帰固定。既存の拒否が維持される）【PR-D4 実装: `CorkboardScopeContentAccessMatrixIT`（コルクボード表駆動・記事本体）】
- **AC-0159-25** 番人: `ScopeContentAccessMatrixIT` が §20.5.2 の「門」「Resolver」の全パッケージの読み取りエンドポイントを網羅して緑（AC-0159-10〜24 はその主要部分）。`ScopeContentAccessGateCoverageTest` が、任意のパッケージで `checkMembership` / `isMember` を直接呼ぶ変更で赤になる。`ScopeContentAccessGateEquivalenceTest` が緑。【PR-W7 実装: `DirectmailScopeContentAccessMatrixIT`・`LineScopeContentAccessMatrixIT`・`NotificationScopeContentAccessMatrixIT`・`PromotionScopeContentAccessMatrixIT`（各 `scope_content_matrix/<package>.yaml` の表駆動＋別チーム ID の不在 ID 同一応答＋在籍なし・ロール残存の管理者）】【PR-W2 寄与: equipment・facility・reservation・queue・ticket・incident・safetycheck を表駆動に追加し、未移行リストから該当行を削除】
- **AC-0159-26b** サイネージ: 非公開チームの画面へのトークン発行は 403（新規 `SIGNAGE_009`）。非公開化・是正 migration の後、そのチームのトークン（期限なしを含む）は無効。フィクスチャで有効のまま残したトークンで `GET /signage/{token}` を叩くと無効トークンと同一応答で、画面名・スロット・緊急メッセージが返らない。そのトークンで `/ws/signage` から `/topic/signage/{screenId}/emergency` を購読しても拒否され、緊急メッセージ本文を 1 件も受信しない。公開チームでは従来どおり。
- **AC-0159-27** 公開マーケット: 公開募集を持つチーム（地域 A・B に属する募集 1 件、地域 A のみの募集 1 件）を非公開化すると、匿名・認証済みの `/api/v1/public/market/listings` の一覧と total からその 2 件が消え、`/listings/{id}` は不在の募集と同一応答、総件数は一覧の `total` が 2 減ることで検証し、`/summary` は `byPrefecture`・`byCity` の地域別件数で地域 A が 2・地域 B が 1 減ることを検証する（各集計の期待値を個別に検証し、地域別件数の合計と一覧 total との一致は求めない）。`/regions` の応答は前後で変わらない（マスタ）。公開に戻すと再び出る。他チームの募集は不変。
- **AC-0159-99** サイネージ画面間 IDOR: 公開チームの画面 A の有効トークンで `/ws/signage` に接続し、別画面 B の `/topic/signage/{B}/emergency`・`/update` を購読すると拒否され 1 件も受信しない。A の `/emergency`・`/update` は許可。トークンなし・無効トークン・失効トークンでの購読はすべて拒否（`SignageWebSocketAuthorizationIT`）。
- **AC-0159-26** 公開ファイルリンク: 非公開チームのファイルにリンクを発行すると 403 `FILE_SHARING_021`。非公開化（F01.2 03）と是正 migration の後、そのチームのファイルの既存リンクは `is_active = FALSE`。フィクスチャで `is_active = TRUE` のまま残したリンクでも、アクセス・ダウンロード URL 発行は無効化済みリンクと同一応答（410 `FILE_SHARING_018`）で、URL もファイル名も返らない。公開チームのリンクは従来どおり。

#### S. 全体検索（F04.6 §6）

- **AC-0159-30**: 非公開チームの権限なし（サポーター・GUEST）で検索すると、そのチームのコンテンツ（POST / THREAD / FILE / ACTIVITY / MESSAGE / ARTICLE）が結果にも `counts` にも出ない。`scopeType=TEAM&scopeId={そのチーム}` 指定時は非所属と同一の全種別 0 件応答。【PR-S 実装: `SearchViewerResolver` がロール一括解決のスナップショット（`membersOnlyTeamIds`・`isBeyondMembersOnlyTeamCap`）で母集団から外す（追加の問い合わせなし）。`GlobalSearchTeamContentMembersOnlyCapIT`（`Results`・`ScopeRestricted`）・`SearchViewerResolverTest`】
- **AC-0159-31**: 権限ありの検索結果は本戦役前と同一（回帰）。公開チームのサポーターの結果も同一。【PR-S 実装: `GlobalSearchTeamContentMembersOnlyCapIT`（ADMIN / DEPUTY_ADMIN / MEMBER・公開チーム（`SUPPORTERS_AND_ABOVE` / `PUBLIC`）のサポーター）・`SearchViewerResolverTest`】
- **AC-0159-32**: サジェスト（`/search/suggestions`）も AC-0159-30 と同じ母集団で絞られる。【PR-S 実装: 検索本体と同じ `SearchViewerResolver` を通す。`GlobalSearchTeamContentMembersOnlyCapIT`（`Suggestions`）】

#### N. 通知・フィード

- **AC-0159-35**: 非公開チームの新規コンテンツ（掲示板・タイムライン・活動記録・予定）の通知・メンション・アクティビティフィードは、権限なし（フィクスチャのサポーター）に配信されず一覧にも出ない。権限ありには従来どおり配信される。
- **AC-0159-36**: 外されたサポーターについて、(a) **非公開化の前に通知一覧を表示したままのタブ**から旧通知（掲示板・予定）を開く、(b) 非公開化の前に控えた `actionUrl`（例 `/teams/{slug}/bulletin?threadId=…`・`/teams/{slug}/schedule/{id}`）を**直打ち**する、のどちらでも、遷移先は系統 1（シェル）の画面で共通の「見つかりません」（`ScopeNotFound`。2026-11-27 マスター裁定で理由表示から変更）になり、トーストは出ず、本文の API は呼ばれない。(c) 通知一覧を**再取得**すると旧通知は消えている（AC-0159-39 と同じ述語）。外したことを知らせる通知は一覧に残り、その `actionUrl` は `/teams/{slug}`（チームのトップ）で、開くと同じ理由表示になる（クラッシュ・空表示・無限スピナーにならない）。
- **AC-0159-37**（WebSocket・署名付き URL）: 観測手順: (1) タブ A に MEMBER、タブ B に外される予定のサポーター（公開チームで正規フローで加入）、タブ C に未ログイン（公開試合を購読）を開き、各タブでチーム系チャンネル・コルクボード・試合速報・臨時休業確認を購読する。(2) 管理者が非公開化を了承した時刻を記録する。(3) その直後から 10 秒間、タブ A から 1 秒ごとにメッセージ・カード更新を送り、試合速報を更新する。(4) タブ B・C の受信ログ（ブラウザの WebSocket フレーム記録）に、非公開化の時刻以後の MESSAGE フレームが **0 件**であることを確かめる（「5 秒以内に止まる」ではなく、送出ガードにより時刻以後は 0 件）。タブ A は全件受信する。(5) 再認可・購読解除を意図的に遅らせる設定（テスト用の遅延フック 10 秒）でも (4) が 0 件であること。新たな SUBSCRIBE は拒否される。(6) **非公開チームのまま**、購読中の MEMBER（タブ D）を ADMIN が除名する・タブ D の本人が自主退会する、のそれぞれの直後から、タブ A が送るメッセージ・カード更新をタブ D が **1 件も受信しない**（メモの失効。§20.5.5）。チャンネルメンバー行だけを外した場合も同様。署名付き URL は有効期限の値（実装の設定値）を記録し、非公開化前に発行した URL が期限後に取得できないこと、非公開化後は新たな発行が拒否されることを確かめる。
- **AC-0159-38**: 非公開チームの一斉配信（fan-out・予定の出欠依頼/リマインド・アンケート公開・時間割メモ・お知らせ配信・募集のサポーター宛て）の宛先に、フィクスチャで残したサポーター・GUEST が入らない（不変条件に頼らない）。公開チームでは従来どおり（`includeSupporters` 等のトグルも従来どおり効く）。
- **AC-0159-39**: 通知一覧・未読件数・通知詳細で、送り元が非公開チームの通知は、そのチームで MEMBER 未満の閲覧者には出ない（未読件数にも数えない。詳細は不在と同一応答）。MEMBER 以上には従来どおり。外したことを知らせる通知は外された本人に見える。通知 100 件の一覧取得で追加の問い合わせは 1 本。

#### A. 活動統計（F06.4 §15 の AC-0159-70〜83 を参照）

- **AC-0159-101**: 記録 3 件（参加者 {u1,u2,u3}・{u1,u2}・{u1}、うち 1 件はテンプレートなし）で `totalParticipations=6`・`uniqueParticipants=3`・`averageParticipants=2.0`。四捨五入の境界（延べ 7／3 件 → 2.3、延べ 5／2 件 → 2.5）が仕様どおり。`byTemplate` にテンプレートなし行（`templateId=null`・`templateName=null`・件数）が最後に並ぶ。
- **AC-0159-102**: 期間内の対象記録が 0 件のとき 200 で `totalActivities=0`・`totalParticipations=0`・`uniqueParticipants=0`・`averageParticipants=null`・`byTemplate=[]`・`byPeriod` は期間内の全バケットが 0 で昇順・`topParticipants` は見せる閲覧者には `[]`（見せない閲覧者には null）。
- **AC-0159-104**: 集計の各問い合わせ（総数・バケット・参加者・上位・名前解決）のいずれかで例外を注入すると、部分集計の 200 を返さず 5xx（既存の共通エラー応答）。参加者取得の例外を空集合へ変換する旧処理が撤去されている。
- **AC-0159-105**: 期間の日数＝`date_to − date_from + 1`（両端含む）とし、1,095 日・1,096 日は 200、1,097 日は 400 `ACTIVITY_025`（うるう日をまたぐ期間でも同じ算定）。算定式は F06.4 §15.2。

#### E・T・M. サポーターの入口・非公開化・是正 migration（F01.2 03/04 の AC-0159-40〜68 を参照）

- **AC-0159-91**: 非公開チームの SUPPORTER トークンを承諾すると、grant TX（claim ロック後・在籍付与前）で 403 `TEAM_073` となり、既存の補償で claim が戻り（付与印なし）`used_count` が承諾前の値に復元され、在籍・`user_roles` は作られない。`InviteAcceptanceBoundaryArchTest`（Facade 非 TX 契約）が緑。claim TX は teams をロックしない（取得順を SQL 記録で検証）。本文の正本は F01.2 03「受け入れ条件（E: 入口）」。

#### F. 画面（AC-0159-85 は F06.4 §15.7、86 は F05.5 §6.9、87 は F05.1 §6.9）

- **AC-0159-88**: 非公開チームの他の配下画面（`/teams/{slug}/` 配下のタイムライン・スケジュール・年間計画・活動記録・ギャラリー・アンケート・回覧・KB・TODO/プロジェクト・チャット・フォーム・ダッシュボード）を、サポーター（フィクスチャ）・GUEST・部外者・他チームの ADMIN が URL 直打ちすると、共通部品 `ScopeNotFound` の「見つかりません」が出る（空表示・クラッシュ・無限スピナーにならない。理由は出さない。403 と不在 slug で表示は同じ）。§20.5.6 の一覧（実装時に §20.5.7 で再生成して突き合わせる）から表駆動の E2E で全ページを踏む。
- **AC-0159-89**: 本戦役で追加した i18n キー（F00 §20.8・F01.2 02・F06.4 §15.6）が 6 言語すべてにその言語の訳で存在し、`locale-no-japanese-residue.spec.ts` が緑。BE の新規エラーコード 6 件と通知文が 6 言語の `messages_*.properties` にある。

#### P. 性能

- **AC-0159-90**【PR-Z 実装: `MembersOnlyTeamCapPerformanceIT`（`filterAccessible` を 10 件・1 チーム／100 件・1 チーム／100 件・100 チーム／1,000 件・100 チームで、`filterAccessibleTeamIds` を 1 チーム／100 チームで比べて本数不変・非公開チームの判定は各 1 本、束縛値のまま EXPLAIN して `teams` を PRIMARY / `idx_teams_visibility` で引く。1,000 チーム × 100 コンテンツで p95 を `build/scope-content-perf/p95.tsv` に記録）。検索の母集団解決は `GlobalSearchTeamContentMembersOnlyCapIT`、通知一覧は PR-N の IT】: 主手段は番人。`filterAccessible`・`filterAccessibleTeamIds`・通知一覧・検索の母集団解決の追加問い合わせが、対象件数（10 件と 1,000 件）・チーム数（1 と 100）で変わらず各 1 本以内（Hibernate statistics）。追加の問い合わせは、実際の束縛値のまま `EXPLAIN` して `teams` を主キー（`PRIMARY`）または可視性索引（`idx_teams_visibility`）によるキー検索・範囲検索（`const` / `eq_ref` / `ref` / `range`）で引くこと（全走査 `ALL`・全索引走査 `index` は不可）。補助として 1,000 チーム × 100 コンテンツの試験データで p95 を記録する（閾値は設けず回帰比較に使う）。

### 20.10 既知課題（範囲外。握りつぶさず別課題とする）

- **K-1 組織 PRIVATE**: 組織の `PRIVATE`（SCOPE_AFFILIATED＝サポーター込み）配下の中身にサポーターを含めるかは今回対象外（裁定 1）。台帳への起票は殿が判断する（本設計 PR では起票しない）。
- **K-2 用語の表示文言**: チームの公開範囲の選択肢 `MEMBERS_AND_ABOVE` の表示は本戦役で 6 言語とも「メンバー限定」に変える（F01.2 02。K-2 には含めない）。残る課題は、schedule `MEMBERS_ONLY`・gallery `ALL_MEMBERS` がサポーター込みなのに画面上「メンバー限定」と読める文言になっていないかの棚卸し（F00.5 §2.6 用語表）。enum 名は変えない。
- **K-3 書き込み経路**: 書き込み経路の `checkMembership` は不変条件（非公開チームにサポーター・ゲストが在籍しない）に依拠する。不変条件は番人 `MembersOnlyTeamSupporterInvariantIT` で固定するが、書き込み経路そのものへの上限適用は別課題とする。
- **K-4 受信済み通知**: 通知の行は遡って削除しないが、読み出し時に除外する（§20.3.1・AC-0159-39）。**送信済みの Web Push・メール**の本文は取り消せない（既知の制約）。
- **K-6 署名付き URL・CDN**: 発行済みの署名付き URL と CDN キャッシュは有効期限まで有効（§20.5.5）。


---

## 付録 A: 主要シーケンス図

### A.1 コルクボードカード一覧取得 (filterAccessibleByType) — v0.3 改訂

```
Frontend          CorkboardController       CorkboardCardService
  │                     │                         │
  ├─ GET /cards ─▶      │                         │
  │                     ├─ listCards(boardId, userId) ─▶│
  │                     │                         ├─ findCardsByBoardId(boardId)
  │                     │                         │
  │                     │                         ├─ groupReferencesByType(cards)
  │                     │                         │  → Map<RefType, List<Long>>
  │                     │                         │
  │                     │                         ├─ visibilityChecker.filterAccessibleByType(map, userId)
  │                     │                         │   │
  │                     │                         │   for each (type, ids):
  │                     │                         │   │
  │                     │                         │   ├─ resolver.loadProjections(ids)  ── SQL #1 (e.g. blog_posts)
  │                     │                         │   │   ◀ List<P>（実存 row のみ、IDOR safe）
  │                     │                         │   │
  │                     │                         │   ├─ membershipBatchQueryService.snapshotForUser(userId, scopes, orgWideScopes)
  │                     │                         │   │   ├─ existsSystemAdminByUserId(userId) ── SQL #2
  │                     │                         │   │   ├─ findByUserIdAndScopes(...)         ── SQL #3
  │                     │                         │   │   └─ scopeAncestorResolver.resolveParentOrgIds(orgWideScopes)
  │                     │                         │   │       └─ findOrganizationIdByTeamIdIn ── SQL #4 (条件付き)
  │                     │                         │   │   ◀ UserScopeRoleSnapshot (含 sysAdmin / 親ORG非アクティブ)
  │                     │                         │   │
  │                     │                         │   ├─ rows.filter(visibleByStatus)   ── §7.5 status × visibility
  │                     │                         │   ├─ rows.filter(visibleByVisibility) ── §11.6 親ORG連鎖
  │                     │                         │   │
  │                     │                         │   ◀ Set<Long> accessible
  │                     │                         │
  │                     │                         ├─ assemble DTOs with is_accessible flag
  │                     │ ◀── List<CardDto> ──────│
  │ ◀───────────────────│                         │
```

**性能**: 4 type × 2-3 SQL = SQL 数 ≦ 12（F09.8.1 §10.4 目標 ≦ 8 は将来 caller 側で複数 type をまとめて 1 SQL にする最適化で達成）。MembershipBatchQueryService の snapshot 構築を全 type で **1 回だけ**呼ぶ最適化を Phase 2 で検討。

### A.2 Mention 通知配信 (canView による配信先フィルタ) — v0.3 改訂

```
TimelinePostService    MentionDetectionService     ContentVisibilityChecker
  │                          │                            │
  ├─ createPost(content, userId) ─▶                       │
  │                          ├─ extractMentions(content)
  │                          │  → List<Long> mentionedIds (例 50 件)
  │                          │
  │                          ├─ for each mentionedId:                  ⚠️ Phase 2 性能改善候補 (§17 Q11)
  │                          │     visibilityChecker.canView(            現状 50 回ループ → 内部 SQL は
  │                          │       TIMELINE_POST, postId, mid) ────▶ │ membershipQueryCache(@RequestScope) で
  │                          │                            │           │ 同一 userId は 2 回目以降キャッシュヒット
  │                          │ ◀─── boolean ──────────────│           │
  │                          │
  │                          ├─ filter out non-accessible
  │ ◀── allowedMentionedIds ─│
  │
  ├─ NotificationDispatchService.dispatch(allowedMentionedIds, ...)
  │   └─ ↑ ArchUnit + Mockito ガードテストで save 前 canView を強制 (§13.5)
```

**Phase 2 改善案**: 「1 contentId × N userIds」のシグネチャ `filterAccessibleViewers(refType, contentId, userIds)` を追加し、Resolver 内で 1 回の snapshot 構築で N userId 判定を実行することで N+1 を完全解消（§17.Q11）。

---

## 付録 B: 用語集

| 用語 | 定義 |
|---|---|
| ContentVisibilityResolver | reference_type 1 つを担当する Strategy 実装 |
| ContentVisibilityChecker | 全 Resolver を集約するファサード Bean |
| StandardVisibility | 機能横断で扱う標準可視性 enum |
| ReferenceType | コンテンツ種別 enum (BLOG_POST, EVENT, ...) |
| VisibilityDecision | 判定結果の値オブジェクト (allow/deny + 理由) |
| Mapper | 機能固有 enum を StandardVisibility に変換する static class |
| fail-closed | 不明・例外時に「閲覧不可」を返すセキュリティ原則 |
| 粗粒度権限 | スコープ・ロール・メンバーシップ単位の権限 (AccessControlService の責務) |
| 細粒度可視性 | コンテンツ・テンプレート単位の可視性 (本基盤の責務) |

---

**v1.0 設計完了**

履歴:
- v0.1 (2026-05-04): 初稿ドラフト 1,548 行 / 19 章 / 付録 2
- v0.2 (2026-05-04): 第 1 回精査（セキュリティ・見落とし観点）14 件全件反映
- v1.0 (2026-05-04): 第 2 回精査（保守性・拡張性・運用観点）17 件全件反映、🟢 設計完了
- v1.1 (2026-06-05): **コンテンツ可視性 `_AND_ABOVE` 統一（W0 設計統一・目標仕様確定）**。`StandardVisibility` を 9→10 値に拡張。(1) 旧 `MEMBERS_ONLY` を `SCOPE_AFFILIATED` に**改名**（名前と裏腹に SUPPORTER/GUEST 含む直接所属者全員で `SUPPORTERS_AND_ABOVE` より広いという**逆転**を解消、別軸＝直接所属であることを明確化、挙動不変）。(2) 旧 `ADMINS_ONLY` を `ADMINS_AND_ABOVE` に**改名**（挙動不変）。(3) 「メンバー以上＝応援者除外」の内輪用途のため `MEMBERS_AND_ABOVE` を**新設**。F02.6 announcement が旧 F00 `MEMBERS_ONLY` と同名なのに逆意味（応援者除外）を「F00 と同一意味論」と誤称していた問題も是正の起点とした。§5.1（enum 定義）/ §5.1.5（命名規約・別軸）/ §5.1.6（移行方式）/ §5.2（対応表）/ §15 D-2 / Q13 / 各コード例を新ラダーに整合。**コードは後続 wave で Expand→Migrate→Contract で追従**（移行ステータス注記を各所に添付）。F00.5 課題#5・F02.6 を同時是正。

次フェーズ: マスター上奏 → 御裁可後に Phase A 着手（2〜3 週見込み）→ Phase B〜F へ展開（全体 6〜8 週見込み）。
- v1.2 (2026-12-18): **FOLLOWERS_ONLY の閲覧契約を確定（CMP-261008-1704）**。§4.6 の `FollowBatchService` を一括版 `findReadableAuthorIds` に統一し、評価対象を個人記事に限定、作者本人は SPI を通さず可視、匿名名義は機能側 `adjustLevel` で PRIVATE、照会は一括・単票とも 1 回、失敗は伝播（§4.6.1）。
