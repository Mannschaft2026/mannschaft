# ドメイン境界・DB 設計原則（モジュラーモノリス）

Mannschaft は将来のマイクロサービス分割を見据えた**モジュラーモノリス**として設計する。
以下の原則は新機能実装・DB 変更時に必ず遵守すること。CLAUDE.md「アーキテクチャ思想」節の詳細版。

> 実装記録・背景の全文は [`db_scalability.md`](db_scalability.md) を参照。

> **既存テーブルの現状は [`er/README.md`](er/README.md) を見る。** Flyway 適用済みの実スキーマからドメイン単位に自動生成した E-R 図で、同一ドメイン内 FK は実線、FK なしの ID 参照（本書の「クロスドメインFK禁止」に従った参照）は点線「ID参照(FKなし)」で描かれる。新規テーブル設計・ドメイン境界の判断・既存テーブルの把握の前に、該当ドメインの `er/<domain>.md` を開くこと。`docs/features` の手描き図は設計時点の意図、`er/` は現実のスキーマ。migration や Entity を変更したら `cd backend && ./gradlew generateErDiagrams` で再生成してコミットする（CI の ER Diagram Drift Check が検出。詳細は `backend/.claudecode.md` §10.1）。

---

## ドメイン境界の原則

パッケージはドメイン単位で分割し、ドメイン間の直接依存を最小化する。

```
com.mannschaft.app.user/
com.mannschaft.app.team/
com.mannschaft.app.schedule/
com.mannschaft.app.shift/
...
```

- 異なるドメインの Entity を直接参照しない（ID のみ保持する）
- ドメイン間のデータ取得は Service のメソッド呼び出し経由で行う

---

## DB 設計の原則

### 1. クロスドメイン FK は作らない
異なるドメインのテーブル間に Foreign Key 制約を追加してはならない。参照整合性はアプリケーション層で保証する。

```sql
-- NG: クロスドメインFK
ALTER TABLE shift_assignments
  ADD CONSTRAINT fk_user FOREIGN KEY (user_id) REFERENCES users(id);

-- OK: インデックスのみ（整合性はアプリ側で保証）
CREATE INDEX idx_shift_assignments_user_id ON shift_assignments(user_id);
```

### 2. CASCADE DELETE は同一ドメイン内のみ許可
`ON DELETE CASCADE` は**親子が同一ドメインに属する場合のみ**許可する。クロスドメインの削除連鎖は禁止。

```sql
-- OK: 同一ドメイン内（chat_channelとchat_messageは同じchatドメイン）
FOREIGN KEY (channel_id) REFERENCES chat_channels(id) ON DELETE CASCADE

-- NG: クロスドメイン（scheduleドメイン → teamドメイン）
FOREIGN KEY (team_id) REFERENCES teams(id) ON DELETE CASCADE
```

### 3. コアエンティティは論理削除（soft delete）を使う
`users` / `teams` / `organizations` は物理削除せず `deleted_at` カラムで論理削除する。これらはすでに `deleted_at` カラムを持っている。

> 例外（2026-11-17 マスター確認: 実装が正）: `users` の行は、退会から30日後に `AccountPurgeService` のバッチが物理削除する（原則4）。通常の業務処理で `users` を物理削除してはならない点は変わらない。

### 4. ユーザー退会時は匿名化（削除しない）
ユーザーが退会しても投稿・履歴・統計データは保持し、個人情報のみ消去する。

> 見出しの「削除しない」は、**投稿・履歴・統計を削除しない**という意味である。ユーザー本体の行と個人データは、退会から30日後に `AccountPurgeService` のバッチが物理削除する（2026-11-17 マスター確認: 実装が正。`backend/.claudecode.md` §8・§14 と同じ）。下のコード例は退会の受付時点の処理を示す。

```java
// ユーザー退会処理の方針
user.anonymize();        // 氏名・メール・アイコンを匿名化
user.softDelete();       // deleted_at をセット
// 投稿・ログ・ポイント等のデータは user_id=NULL にせずそのまま残す
// → 統計・履歴の価値を保持しつつ個人情報を保護（GDPR対応）
```

**PII 消去のタイミング（2026-05-18 改訂 / マスター御裁可 §13.12）:**

PII（個人識別情報）の消去は **GDPR Art.17 の 30 日タイムリミット内であれば段階的実施を許容する**。
退会フローは「即時消去対象（弱匿名化）」と「猶予対象（強匿名化）」の二段モデルを採用する。

| 区分 | 対象ドメイン | タイミング | 根拠 |
|---|---|---|---|
| **即時消去（弱匿名化）** | 通知・カレンダー連携・天気設定・お気に入り 等の「再設定で復旧可能」かつ「個人特定リスクが残る」データ | `requestWithdrawal` 受付直後（`UserAnonymizedEvent` 即時発火）| 退会撤回時は再設定で対応可。漏洩リスクを最小化 |
| **猶予対象（強匿名化）** | auth（OAuth/2FA）・social・village 所有権・scopefolder 等の「復旧不可能」または「業務整合性に重大影響」のあるデータ | `requestWithdrawal` 受付から最大 30 日後（`AccountPurgeService` バッチ）| 退会撤回ウィンドウを保持しつつ GDPR Art.17 を遵守 |

設計詳細: [`withdrawal_flow_immediate_anonymization_fix.md`](withdrawal_flow_immediate_anonymization_fix.md) §1.3 / §13.12（PR #793 main マージ済）。

### 5. @Transactional はドメイン内に閉じる
`@Transactional` メソッドが複数ドメインの Repository をまたぐ場合は設計を見直す。やむを得ずまたぐ場合はコメントで理由を明記し、将来のイベント駆動化候補として記録する。

```java
@Transactional
// TODO: ScheduleドメインとUserドメインをまたいでいる。将来はUserUpdatedEventで分離予定
public void createSchedule(...) { ... }
```

**越境読み取り専用の認可境界（CMP-261124-0159 PR-D0）**: 推移的な番人 D-3T（`CrossDomainTransactionalTransitiveArchTest`）は `@Transactional` 入口から呼び出しを辿り、common の中継も通り抜けて他ドメインの Repository への到達を検出する。ただし、裁定済みの読み取り専用ポート 3 件（完全修飾名で列挙する）だけは、ドメインの外の情報を Service 経由で問い合わせる読み取り専用の認可ポートとして扱い、そこで展開を止める（ポートの先の Repository の読み取りは、書き込みの整合性を他ドメインへ広げないという本原則の趣旨に反しない）。

| 境界（完全修飾名） | 裁定 | 内容 |
|---|---|---|
| `com.mannschaft.app.common.ScopeContentAccessGate` | CMP-261124-0159 PR-D0（殿の裁定） | F00 §20.3 の共通の門。role / membership を読む |
| `com.mannschaft.app.common.featuregate.ExtendedScopeGate` | CMP-261201-2347 陣 A3 | 範囲外機能の閉鎖判定。admin の機能フラグを読む |
| `com.mannschaft.app.common.visibility.FollowBatchService` | CMP-261008-1704（マスター御裁可（最終）1、2026-12-18） | FOLLOWERS_ONLY の読取判定の SPI（IF）。唯一の実装 `com.mannschaft.app.social.visibility.FollowReadabilityQueryImpl` が social / user / auth を各ドメインの readOnly な公開 Service・Repository 経由で読む。実装に `@Transactional` は付けない |

境界はこの表のほかへ広げない（ワイルドカード・パッケージ単位の指定はしない）。前提条件として、各ポートが `@Transactional` を readOnly でしか持たず、Repository の書き込み系メソッドへ推移的に到達せず、悲観ロックを使わず、推移先のメソッド・所属クラスにも readOnly でない `@Transactional` が無いことを `ScopeContentAccessGateReadOnlyArchTest` が強制する。IF のポートは取込集合から唯一の具象実装を解決して検査し、実装が 0 件・2 件以上なら赤にする。門へ移行した PR で D-3T の凍結行が消えるのは返済ではなく境界の定義による付け替えである（[`archunit_freeze_history.md`](archunit_freeze_history.md)）。

**越境トランザクションの監査済み例外（D-3T の `AUDITED_CROSS_DOMAIN_TRANSACTIONS`）**: 設計書が 1 トランザクションに閉じることを定めた越境だけを、入口メソッドと到達してよい Repository の組で列挙する（入口全体の免除ではない）。CMP-261008-1704 では次の 2 件を加えた（Codex 検分で規則上可と判定、マスター御裁可）。

- `FollowService#follow`（→ `auth.repository.UserRepository`・`user.repository.UserBlockRepository`）: フォローは両端の users 行を auth の公開 Service `UserRowLockService#lockAll` で ID 昇順にロックし、ロックの下で user の公開 Service `UserBlockQueryService` でブロックの有無を読んでから、自ドメインの follows にだけ書く。
- `UserBlockService#block`（→ `auth.repository.UserRepository`・`social.repository.FollowRepository`）: ブロックは同じ users 行のロックの下でブロック行を作り、同じ取引で social の公開 Service `FollowService#removeUserFollowsBetween` で両方向の USER→USER フォローを消す。

原子性が要る理由: F04.1・F04.4 の不変条件「ブロック関係とフォロー関係は併存しない」をコミットの時点で成立させるため。ブロックとフォローの削除を別取引に分けると、途中失敗でブロックだけが残ってフォローと併存する（FOLLOWERS_ONLY の記事が読める）か、フォローだけが消える。フォロー側も users 行のロックの下でブロックを確かめないと、並行するブロックの直後にフォローが作られて併存する。退会申請・取消・即時匿名化も同じ users 行のロックを取るため、すべての操作が同じ順序で直列化される。

CMP-261217-2355（陣 A4-7 T3a）では、管理用の権限グループ単件割当・解除の 2 入口を加えた（到達先を 3 Repository に限ることを条件にオーナー裁可済み（2026-12-22））。

- `PermissionGroupService#addUserPermissionGroup`・`#removeUserPermissionGroup`（→ `auth.repository.UserRepository`・`membership.repository.MembershipRepository`・`auth.repository.AuditLogRepository`）: 操作者と対象の users 行を `UserRowLockService#lockAll` でロックし、ロックの下で在籍・実効ロールを `AccessControlService` で読み、課金権限グループの割当の拒否・成功を `BillingPermissionGroupGuard` が `AuditLogService` で監査する。書き込みは自ドメインの user_permission_groups だけ。(user_id, group_id) に一意制約が無いため、ロックの下で割当の有無を確かめて重複行を作らない（全件置換の入口と同じ型。全件置換の入口は凍結済みの負債のままで、免除しない）。

**ドメインをまたぐ処理順序の制御（CMP-261004-1821）**: チーム・組織の論理削除と対応する業務書き込みは、双方が自ドメインのトランザクション内で `scope_lifecycle_locks` の同じスコープ行を先にロックする。行を識別するのは `(scope_kind, scope_id)` の一意キーで、主キーは UUIDv7。技術テーブルは業務データや外部キーを持たない。親スコープの生存確認はトランザクション外で所有ドメインに委ねる。論理削除が進めた世代を業務トランザクションの先頭で認可前の値と照合し、世代をまたいだ操作を拒否する。アーカイブはこの世代に含めず、復元でも世代は巻き戻さない。

### 6. 新規テーブルの主キーは UuidV7Entity を継承する（2026-05-11〜）
**新規に作成するテーブルの Entity** は `UuidV7Entity` を継承し、主キーを UUIDv7 にすること。既存テーブルの BIGINT ID は原則として変更しない。変更する場合は、公開APIと参照先を同一リリースで一括移行し、既存行を保全する実DB migrationテストを必須とする。CMP-008 では `csp_reports` と `schedule_media_uploads` にこの条件を適用した。

> 2026-09-15 の CMP-008 CI で、既存 `UuidV7Entity` の Hibernate TIME 方式は
> 実際には UUIDv1 を生成すると確認した。この継承規約と「真正の UUIDv7」要件は
> 2026-09-17 に共通 `UuidV7Entity` を `UuidV7.generate()` と `@PrePersist` へ切り替え、
> BINARY(16)・CHAR(36)の新規採番が真正UUIDv7であることと、既存UUIDv1との混在CRUDを実MySQLで検証した。

```java
// 新規 Entity はこれを継承する
public class MyNewEntity extends UuidV7Entity {
    // id フィールドは UuidV7Entity が持つ（UUID型、自動生成）
    ...
}
```

```sql
-- 新規テーブルの DDL も UUID に合わせる
CREATE TABLE my_new_table (
    id BINARY(16) NOT NULL,  -- または CHAR(36)
    ...
    PRIMARY KEY (id)
);
```

**なぜ変更したか:**
BIGINT AUTO_INCREMENT は単一の発番サーバーが必要なため、水平分割（シャーディング）ができない。
UUIDv7 は時刻順ソート可能でインデックス効率が高く、複数 DB ノードで独立して発番できる。
1000 万ユーザー規模でシャーディングが必要になったとき、既存テーブルの ID 変更は超侵襲的な作業になるため、
**新規テーブルから先行して UUIDv7 に移行することで、段階的にシャーディング対応を進める**方針とした。

**例外（UUIDv7 を適用しなくてよいテーブル）:**

原則 6 の意図は「将来シャーディングしたときに各ノードで独立発番できるようにする」ことである。
シャーディングの対象にならないテーブルは原則 6 の意図に該当しないため、自然キー / 固定値 ID のままで構わない。

| 例外区分 | 説明 | 主キーの推奨 |
|---|---|---|
| **マスタテーブル** | 全テナント・全ユーザー共通の参照データ。書き込みは運用バッチのみ、シャーディング時は全シャードに同じデータをコピーする運用。例: 郵便番号→緯度経度マスタ、国コード表、税率表 | 自然キー（複合キーでも可） |
| **シングルトン表** | 行が常に 1 行のみ存在する設定/運用状態テーブル。`CHECK (id = 1)` 等で行数を制約する。例: 取り込みバッチのメタデータ、初回マイグレーションの冪等フラグ | 固定値 ID（`TINYINT UNSIGNED CHECK (id = 1)` 等） |
| **1:1 従属表（主キーが親の UUIDv7 そのもの）** | 親テーブルの行に高々 1 行が従属し、独立発番の代理キーを持たない表。主キーに親の UUIDv7 をそのまま使う（DDL に `id` 列が存在しない）。原則 6 の意図（各ノードが独立して発番できる）は親の採番で既に満たされており、代理キーを足すと「親 1 行につき 1 行」を別途 UNIQUE で守る必要が生じて不変条件の担保が弱くなる。例: `active_billing_contract_operation_pointers`（`PRIMARY KEY (contract_id)`・契約操作 Saga の lease・V196） | 親の主キー（UUIDv7）をそのまま |

判定基準: 「テナントごと・ユーザーごとに行が増えていくテーブル」=原則 6 適用。
「全テナント共通で読み取られるテーブル」「行が 1 件で固定のテーブル」「主キーが親の UUIDv7 そのものである 1:1 従属表」=例外。

いずれの例外も、番人 `EntityUuidV7ConventionArchTest` の凍結ストアへ<b>理由つきで</b>登録すること
（登録は「違反隠蔽」ではなく「設計是認例外の正規化」である。理由を Javadoc に書かない登録は認めない）。

迷ったら**原則 6 を適用**しておけば後悔しない（BINARY(16) なら 16 バイト/行のオーバーヘッドだけで済む）。
ただし、上記 2 区分に該当するテーブルでは UUIDv7 化の利点が完全にゼロなので、設計書に「マスタ例外」「シングルトン例外」と明記して自然キーで設計してよい。

### 7. テナントスコープのリポジトリは AbstractTenantAwareRepository を実装する（2026-05-11〜）
`organization_id` で絞り込む Repository は `AbstractTenantAwareRepository<T, ID>` を継承すること。

```java
// Before
public interface MyRepository extends JpaRepository<MyEntity, Long> {

// After（organization_id カラムを持つ Entity の場合）
public interface MyRepository extends AbstractTenantAwareRepository<MyEntity, Long> {
```

`AbstractTenantAwareRepository` が提供するメソッド:
- `findByOrganizationIdAndDeletedAtIsNull(Long organizationId)`
- `findByOrganizationIdAndDeletedAtIsNull(Long organizationId, Pageable pageable)`
- `findByIdAndOrganizationIdAndDeletedAtIsNull(ID id, Long organizationId)`
- `countByOrganizationIdAndDeletedAtIsNull(Long organizationId)`

**なぜ変更したか:**
将来の水平シャーディングでは `organization_id` をシャードキーとして使う。
リポジトリ層で `organization_id` 絞り込みを統一しておくことで、シャーディング導入時にルーティングロジックを
一箇所（基底クラス）に追加するだけで全テナント対応が完了する設計とした。

### 8. 新規テーブルは照合順序を明示宣言する（2026-08-04〜 / issue #2589）

`CREATE TABLE` の末尾で文字セットと照合順序を必ず明示すること。

```sql
-- Before（禁止）: 宣言なし ＝ サーバ変数 collation_server を継承する
) ENGINE=InnoDB COMMENT='...';

-- After: 統一値を明示宣言する
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='...';
```

統一値は **`utf8mb4` / `utf8mb4_0900_ai_ci`** の一択。列単位の `COLLATE` 上書きも禁止する
（JOIN 相手との不一致を生むため）。

**なぜこの原則があるか:**
照合順序を宣言しない表は MySQL のサーバ変数 `collation_server` を継承する。
本番 RDS（`utf8mb4_0900_ai_ci`）とローカル docker（当時 `utf8mb4_unicode_ci`）でこの値が違ったため、
**同じ DDL から環境ごとに違う照合順序のスキーマが生まれていた**。
その結果、照合順序の異なる文字列列同士を比較する JOIN が
**ローカルでは通るのに本番だけ `Illegal mix of collations` で落ちる**という障害になった
（`MyScopeFolderItemRepository#aggregateFolderUnreadCounts`）。
通常のテストは `ddl-auto=create` かつ Flyway 無効で走るため、この差は原理的に検知できない。

**現在の防御（多重）:**

| 層 | 実体 | 役割 |
|---|---|---|
| スキーマ統一 | `V175.20260804134628__unify_table_collation.sql` | 既存の全表・全文字列列を統一値へ変換し、`ALTER DATABASE` でデータベース既定も固定（以後 `collation_server` に依存しない） |
| 環境の一致 | `docker-compose.yml` の `--collation-server` | ローカルのサーバ既定を本番 RDS と同値に揃える |
| 静的番人 | `MigrationCollationDeclarationGuardTest` | 新規 migration の `CREATE TABLE` が宣言を欠いたら Docker 不要で即 fail |
| 動的番人 | `SchemaCollationConsistencyIT` | 本番と同じ照合順序で Flyway を実際に流し、適用後の実スキーマ全体を検証 |

⚠️ **V175 の適用・失敗時の対応は必ず [`collation_unification_runbook.md`](collation_unification_runbook.md) を参照すること。**
全表再構築であり、**巻き戻しは実質不可能**（逆変換も同規模の再構築で、かつ逆変換自体が一意制約違反を起こしうる）。
また「照合順序を粗い方へ／細かい方へ寄せれば安全」といった理屈で判断してはならない
— `utf8mb4_unicode_ci` → `utf8mb4_0900_ai_ci` は**双方向に**等価判定が変わることが実測で確認されている
（新たに等価化 666 グループ／新たに区別 44 グループ、65,502 コードポイント中）。
危険なのは**異なる字体系の数字**（ASCII `0` と NKo `߀` など）や**縦書き用の異体**であり、
全角/半角の素の形（`,` と `，`、`A` と `Ａ`）・アクセント・濁点・かな種別は
**どちらの照合順序でも既に等価**で危険軸ではない（直感に反するので注意）。
安全性は理屈ではなく、V175 の STEP 1（実データに対する UNIQUE 衝突の事前検査）で担保する。

---

## なぜこの設計か

**1000 万ユーザー規模**で発生する具体的な問題を防ぐために段階的に設計を整備している。

| 問題 | 対応原則 |
|---|---|
| クロスドメイン FK でシャード分割不能 | 原則 1・2（FK 撤廃、CASCADE 制限）|
| 退会トリガーの連鎖削除で統計破壊 | 原則 2・3・4（CASCADE 制限、論理削除、匿名化）|
| 巨大テーブルの B-Tree 破綻 | Phase 3（パーティショニング・アーカイブ）|
| 単一 DB ノードの書き込み上限 | 原則 6・7 + Phase 4（UUID・テナント設計・レプリカ）|
| @Transactional 越境でデッドロック頻発 | 原則 5（ドメイン内 @Transactional）|

詳細な実装記録は [`db_scalability.md`](db_scalability.md) を参照。
