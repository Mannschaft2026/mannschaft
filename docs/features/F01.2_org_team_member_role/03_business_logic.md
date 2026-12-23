## 5. ビジネスロジック

### チーム作成フロー

```
1. POST /api/v1/teams を受付
2. リクエストボディをバリデーション
3. teams に INSERT
4. user_roles に (user_id=作成者, role_id=ADMIN, team_id=新チームID) を INSERT（権限ロール）
   + memberships に (user_id=作成者, scope_type='TEAM', scope_id=新チームID, role_kind='MEMBER', joined_at=NOW()) を INSERT（F00.5 Phase 2 以降）
5. audit_logs に TEAM_CREATED を記録（team_id = 新チームID）
6. 201 Created を返す
```

> - チームは常に独立した状態で作成される。組織への所属は作成後に組織側からの招待フロー（`POST /organizations/{id}/team-invites`）経由で行う
> - 1つのチームが複数の組織に同時所属することが可能

### 組織作成フロー

```
1. POST /api/v1/organizations を受付
2. parent_organization_id が指定された場合（子組織として作成）:
   a. 親組織が存在・未削除か確認 → 存在しない / 論理削除済みの場合は 404
   b. 操作者が親組織の ADMIN（または SYSTEM_ADMIN）か確認 → ADMIN 未満は 403
   c. 循環参照チェック + 深さチェック（`app.org.max-depth` を参照; 超過時は 422）
3. organizations に INSERT
4. user_roles に (user_id=作成者, role_id=ADMIN, organization_id=新組織ID) を INSERT（権限ロール）
   + memberships に (user_id=作成者, scope_type='ORGANIZATION', scope_id=新組織ID, role_kind='MEMBER', joined_at=NOW()) を INSERT（F00.5 Phase 2 以降）
5. audit_logs に ORGANIZATION_CREATED を記録（metadata: {"org_type": "NONPROFIT" or "FORPROFIT"}）
6. 201 Created を返す
```

> - `parent_organization_id` を指定しない場合（トップレベル組織）: 認証済みユーザーであれば誰でも作成可

### org_type 変更フロー

`org_type` は自己申告制であり、ADMIN が任意のタイミングで変更できる（SYSTEM_ADMIN の承認不要）。UI 側では NONPROFIT / FORPROFIT を色分け等で視覚的に区別する（フロントエンド実装の責務）。

```
1. PATCH /api/v1/organizations/{id} を受付（body に "org_type" フィールドが含まれる場合に本フローを適用）
2. 操作者が当該組織の ADMIN か確認（ADMIN 未満は 403）
3. org_type の値が NONPROFIT / FORPROFIT のいずれかであることをバリデーション（それ以外は 400）
4. 変更前の org_type と同値であれば 200 OK をそのまま返す（UPDATE 省略）
5. organizations.org_type を UPDATE（即時反映）
6. audit_logs に ORGANIZATION_ORG_TYPE_CHANGED を記録
   metadata: {"before": "FORPROFIT", "after": "NONPROFIT"}
7. 200 OK を返す
```

> 課金ロジックは `org_type` の現在値をそのまま参照する。変更後は次の課金サイクルから新しい種別が適用される（課金機能 feature doc で詳細設計）。

---

### チーム論理削除フロー

```
1. DELETE /api/v1/teams/{id} を受付
2. 操作者が当該チームの ADMIN か確認（ADMIN 未満は 403）
3. teams.deleted_at = NOW() を UPDATE（論理削除）
4. invite_tokens に UPDATE SET revoked_at = NOW()
   WHERE team_id = チームID AND revoked_at IS NULL
   （削除済みチームへの参加導線を即時遮断）
5. team_org_memberships を DELETE WHERE team_id = チームID
   （論理削除では ON DELETE CASCADE が発動しないため明示的に削除）
6. audit_logs に TEAM_DELETED を記録
7. 204 No Content を返す
```

> - `user_roles` はチーム論理削除後も保持する（削除済みチームはアプリ層でフィルタリング）
> - 子チームは存在しない（チームは階層を持たない）ため、カスケード処理は不要
> - チームに紐付く他のデータ（スケジュール・ファイル・投稿等）の扱いは各 feature doc で設計

### 組織論理削除フロー

```
1. DELETE /api/v1/organizations/{id} を受付
2. 操作者が当該組織の ADMIN か確認（ADMIN 未満は 403）
3. organizations.deleted_at = NOW() を UPDATE（論理削除）
4. invite_tokens に UPDATE SET revoked_at = NOW()
   WHERE organization_id = 組織ID AND revoked_at IS NULL
   （削除済み組織への参加導線を即時遮断）
5. team_org_memberships を DELETE WHERE organization_id = 組織ID
   （論理削除では ON DELETE CASCADE が発動しないため明示的に削除。チーム自体は存続）
6. audit_logs に ORGANIZATION_DELETED を記録
7. 204 No Content を返す
```

> - 当該組織に所属する子組織・チームは削除しない（子組織はそのまま存続。チームも独立して存続し引き続き他の組織に所属可能）
> - 子チームの `invite_tokens` は本フローでは失効させない（チームが独立して存続するため）。チームを合わせて削除する場合はチーム削除フローを別途実行する
> - `team_org_memberships` の当該組織エントリは step 5 で明示的に削除する（FK は V62.006〜V62.009 で DROP 済みで、DB 側で消える仕組みは無いため）。チームの所属記録は消えるが、チーム自体は独立して存続する
> - `user_roles`（`organization_id` スコープ）は組織論理削除後も保持する（削除済み組織はアプリ層でフィルタリング）

### チーム-組織所属招待フロー

> **2026-09-25 改訂（F01.2.1）**: 加盟は双方向になった。組織→チームの招待（本節①〜④）に加えて、チーム→組織の**加盟申請**（組織が受付を許可している場合のみ）と、組織による承認・拒否、チームによる取下げを追加した。状態遷移・拒否後の冷却期間とブロック・承認時のチームグループ確定・申請受付 off 時の PENDING の扱いの正本は [F01.2.1 §4・§6](../F01.2.1_org_team_groups.md) である。本節①〜⑥は次の点を F01.2.1 に合わせて読み替えること。
>
> - パスの識別子はすべて slug（`{orgId}` → `{slug}`、`{teamId}` → `{teamSlug}`）。招待の body は `{"teamSlug": ..., "groupId"?: ..., "message"?: ...}`（JSON は camelCase）
> - ②③⑤（承諾・拒否・離脱）の「チーム ADMIN か → 403」は「チームの加盟操作者（`MANAGE_ORG_AFFILIATION`）か → 403」に読み替える（F01.2.1 §3.2）
> - `team_org_memberships` に `direction`（ORG_INVITE / TEAM_APPLY）・`group_id`・`message` を追加。①で INSERT する行は `direction = ORG_INVITE`
> - ① step 4 で、招待する組織 ADMIN から visibility 上**見えないチーム**は、存在しないチームと同じステータス・同じエラーコード（404）を返す（非公開チームの存在・加盟状況を推測させない）
> - ① step 5 の前に、制限（ORG_INVITE 方向）を確認し、あれば 403 `TEAM_068`。相手チームから申請（PENDING/TEAM_APPLY）が来ていれば 409 `TEAM_066`
> - ②③④ の対象行の取得は `(id, team_id または organization_id, status=PENDING, direction=ORG_INVITE)` で行い、見つからなければ（他チーム・他組織の ID を含め）404 `TEAM_070`。状態の更新は条件付き UPDATE／DELETE で、影響行数 0 は 409 `TEAM_071`
> - ③ 拒否では行の削除に加えて、ORG_INVITE 方向に30日の冷却（body `block=true` なら無期限ブロック）を `team_org_affiliation_restrictions` に記録する。④ 取消でも ORG_INVITE 方向に24時間の冷却を記録する（通知の連打防止）
> - ② 承諾の前に、組織とチームの状態（削除・アーカイブ）を再確認する
> - ① 招待の作成は、検証の前にチーム行 → 組織行の固定順で `PESSIMISTIC_WRITE` ロックを取り、状態を再確認してから INSERT までロックを保持する。チーム加盟申請も同じ順でロックする。これにより、アーカイブと並行しても PENDING が残らない（F01.2.1 §6.9）
> - PENDING は60日応答が無ければ自動で取り消す。組織・チームの削除／アーカイブ時も PENDING を削除する（F01.2.1 §4.5・§6.8）
> - 物理削除の方針は見直したうえで維持した（理由は F01.2.1 §4.2）
> - ⑤離脱では組織 ADMIN へ `TEAM_ORG_MEMBERSHIP_LEFT`、⑥除名ではチームの加盟操作者へ `TEAM_ORG_MEMBERSHIP_REMOVED` を通知する（理由欄なし。マスター裁可 2026-09-29。F01.2.1 §6.6）
> - ① 招待の `groupId` は、グループ機能 off の組織では 400 `TEAM_072`。② 承諾時に招待のグループが削除済みなら未分類で加盟を成立させる（F01.2.1 §6.5）
> - 加盟の通知は、操作と同じトランザクションで team ドメインの outbox 表（`team_notification_outbox`）に1行書くだけにし、通知ドメインの relay がコミット後に fan-out ジョブへ取り込む。配信・取り込みの失敗で操作をロールバックしない（F01.2.1 §6.7。2026-10-10 に「同一 tx で enqueue」から改めた）
> - 本節の書き込み API は F01.2.1 の実装戦役（CMP-261011-0035）で**すべて実装済み**（2026-10-14 までにマージ。実機E2E・アリシゼーションは未実施）

**① 組織からチームへ招待を送信**

```
1. POST /api/v1/organizations/{orgId}/team-invites を受付（body: {"team_id": X}）
2. 組織が存在・未削除か確認 → なければ 404
3. 操作者が当該組織の ADMIN か確認 → ADMIN 未満は 403
4. 招待対象チームが存在・未削除か確認 → なければ 404
5. team_org_memberships に当該 (team_id, organization_id) のエントリが存在するか確認
   → ACTIVE 存在: 409（すでに所属済み）
   → PENDING 存在: 409（招待送信済み）
6. team_org_memberships に INSERT（status = PENDING）
7. チームの ADMIN に通知（通知機能 feature doc 参照）
8. audit_logs に TEAM_ORG_INVITE_SENT を記録
9. 201 Created を返す
```

**② チームが招待を承認**

```
1. POST /api/v1/teams/{teamId}/org-invites/{membershipId}/accept を受付
2. チームが存在・未削除か確認 → なければ 404
3. 操作者が当該チームの ADMIN か確認 → ADMIN 未満は 403
4. team_org_memberships の当該エントリが存在しかつ status = PENDING か確認 → なければ 404
5. team_org_memberships の status = ACTIVE、responded_by、responded_at を UPDATE
6. audit_logs に TEAM_ORG_MEMBERSHIP_CREATED を記録
7. 200 OK を返す
```

**③ チームが招待を拒否**

```
1. POST /api/v1/teams/{teamId}/org-invites/{membershipId}/reject を受付
2. チームが存在・未削除か確認 → なければ 404
3. 操作者が当該チームの ADMIN か確認 → ADMIN 未満は 403
4. team_org_memberships の当該エントリが存在しかつ status = PENDING か確認 → なければ 404
5. team_org_memberships を DELETE（物理削除）
6. audit_logs に TEAM_ORG_INVITE_REJECTED を記録
7. 200 OK を返す
```

**④ 組織が招待を取消**

```
1. DELETE /api/v1/organizations/{orgId}/team-invites/{teamId} を受付
2. 組織が存在・未削除か確認 → なければ 404
3. 操作者が当該組織の ADMIN か確認 → ADMIN 未満は 403
4. team_org_memberships の (team_id, organization_id) PENDING エントリを確認 → なければ 404
5. team_org_memberships を DELETE（物理削除）
6. audit_logs に TEAM_ORG_INVITE_CANCELLED を記録
7. 204 No Content を返す
```

**⑤ チームが組織から自主離脱**

```
1. DELETE /api/v1/teams/{teamId}/organizations/{orgId} を受付
2. チームが存在・未削除か確認 → なければ 404
3. 操作者が当該チームの ADMIN か確認 → ADMIN 未満は 403
4. team_org_memberships の (team_id, organization_id) ACTIVE エントリを確認 → なければ 404
5. team_org_memberships を DELETE（物理削除）
6. audit_logs に TEAM_ORG_MEMBERSHIP_REMOVED を記録（metadata: {"reason": "TEAM_LEFT"}）
7. 204 No Content を返す
```

**⑥ 組織がチームを除名**

```
1. DELETE /api/v1/organizations/{orgId}/teams/{teamId} を受付
2. 組織が存在・未削除か確認 → なければ 404
3. 操作者が当該組織の ADMIN か確認 → ADMIN 未満は 403
4. team_org_memberships の (team_id, organization_id) ACTIVE エントリを確認 → なければ 404
5. team_org_memberships を DELETE（物理削除）
6. audit_logs に TEAM_ORG_MEMBERSHIP_REMOVED を記録（metadata: {"reason": "ORG_REMOVED"}）
7. 204 No Content を返す
```

> - 再招待（取消後、または拒否後の冷却期間明け）は新規 INSERT で再開始する（UNIQUE KEY により (team_id, organization_id) のエントリは常に最大1件）
> - 1つのチームが複数組織に同時 ACTIVE 所属することは可能（正式に保証する。単一の親組織を前提にした既存の読み手は F01.2.1 §9 で改修する）

**⑦ チームから組織へ加盟申請／⑧ 組織が承認／⑨ 組織が拒否／⑩ チームが取下げ（F01.2.1 で追加）**

手順の正本は [F01.2.1 §6.1〜§6.4](../F01.2.1_org_team_groups.md)。要点:

- ⑦ `POST /api/v1/teams/{teamSlug}/org-applications`（チームの加盟操作者＝ `MANAGE_ORG_AFFILIATION` を持つ人。チーム ADMIN は常に持ち、DEPUTY・MEMBER は権限グループで付与されたときだけ持つ。F01.2.1 §3.2）。組織の `team_application_enabled` が FALSE なら 403 `TEAM_064`。申請時のチームグループ選択は組織設定（OFF / 任意 / 必須）に従う。1チームの同時申請は10件まで
- ⑧ `POST /api/v1/organizations/{slug}/team-applications/{membershipId}/approve`（組織 ADMIN）。希望グループを確認・上書きして承認し、承認と同時にそのグループへ所属する
- ⑨ `POST .../reject`（組織 ADMIN）。行を物理削除し、TEAM_APPLY 方向に30日の冷却（任意で無期限ブロック）を記録。チーム ADMIN に理由付きで通知
- ⑩ `DELETE /api/v1/teams/{teamSlug}/org-applications/{membershipId}`（チームの加盟操作者）。TEAM_APPLY 方向に24時間の冷却を記録する（取下げと再申請の繰り返しによる通知の連打防止）
- ⑧ 承認の前に、組織とチームの状態（削除・アーカイブ）を再確認する。承認と取下げが競合したときの応答は F01.2.1 §6.4 の判定表に従う
- 組織が受付を off にしても、届いている PENDING 申請は残り、承認・拒否できる

---

### 招待トークン作成フロー

```
1. POST /api/v1/teams/{id}/invite-tokens（または /organizations/{id}/invite-tokens）を受付
2. チーム/組織が存在・未削除・未アーカイブか確認 → なければ 404 / アーカイブ済みなら 422
3. 操作者が ADMIN か確認（DEPUTY_ADMIN の場合は INVITE_MEMBERS かつ MANAGE_INVITE_TOKENS 権限が必要）
   → 権限不足は 403
4. role_id のバリデーション:
   a. 指定された role_id が roles テーブルに存在するか確認 → なければ 404（ROLE_001）
   b. 共有招待で付与できるロールは所属ロールの MEMBER / SUPPORTER だけ。それ以外は操作者に関係なく 422（ROLE_009）
      - ADMIN / DEPUTY_ADMIN: 特権ロールの招待付与は権限昇格の経路になるため不可（C-1。承諾側でも 422 ROLE_009）
      - GUEST: 招待参加時の書き先（memberships の role_kind）が定まっていないため不可（CMP-261124-0157 で安全側に確定）
      - SYSTEM_ADMIN: プラットフォームロールで招待対象外
   （旧記載「ADMIN は priority >= 3 まで・SYSTEM_ADMIN は ADMIN 以下まで」は C-1 と CMP-261124-0157 で上記に置き換えた）
5. expires_in のバリデーション（1d / 7d / 30d / 90d / unlimited のいずれか）→ 不正値は 400
6. invite_tokens に INSERT（token_hash = SHA-256(発行時に生成した Base64URL 43字の平文)・平文は発行応答でだけ返す、expires_at を計算、scope_closure_generation = 親から取得した発行時世代）
7. audit_logs に TEAM_INVITE_TOKEN_CREATED または ORGANIZATION_INVITE_TOKEN_CREATED を記録
8. 201 Created を返す
```

> - 共有招待・個人招待（承諾型）とも、付与できるのは MEMBER / SUPPORTER だけ（ADMIN / DEPUTY_ADMIN / GUEST / SYSTEM_ADMIN は 422 ROLE_009）。管理者への引き上げは参加後のロール変更・オーナー委譲で行う
> - 実装: `InviteRolePolicy`（発行: `InviteService#createInviteToken`・`MembershipInviteService`、承諾: `InviteAcceptanceWriter`、付与: `MembershipGrantService`）
> - 非公開チーム（CMP-261124-0159）: TEAM の SUPPORTER 招待は、role 専属の発行TX（共有: `SharedInviteTokenIssuer#issue`、DM・再招待: `MembershipInviteTokenIssuer#issue` / `#stageForReissue` / `#activateStaged`）の中で、invite_tokens に触れる前にチーム行を `FOR SHARE` で読み、`MEMBERS_AND_ABOVE` なら行を作らず（有効にせず）403 `TEAM_073`。認可（ADMIN / INVITE_MEMBERS の DEPUTY_ADMIN）の判定の後に行うので、招待権限の無い者には従来の拒否が返る（AC-0159-40）
> - 共有/DM発行は非TX入口→親専属primary読取→role専属発行TXのcommit→親専属の短いFOR SHARE再確認の順に行う。201応答・DMカード投稿の前に、親の利用可能状態と発行世代一致を再確認する。事前に閉鎖済みならtoken/cardを作らない。発行commit後に閉鎖・世代前進を検出した場合は生成tokenを補償失効して拒否し、監査可能な失効行を保持する。親とtokenの更新TXは混在させない。

### 招待参加フロー

```
1. GET /api/v1/invite/{token} でプレビュー（オプション）
2. POST /api/v1/invite/{token}/join を受付
3. ACTIVE user行→invite_tokensの順でSELECT ... FOR UPDATEを取得する
4. 有効性チェック: revoked_at IS NULL かつ
   (expires_at IS NULL OR expires_at > NOW()) かつ
   (max_uses IS NULL OR used_count < max_uses)
   → いずれか失敗で 400
5. 親専属REQUIRES_NEWのprimary TXで最新commit済み状態を単独nonlocking SELECTし、
   親が存在・未削除・未休止・通常利用可能、かつ記録世代 = 現在世代であることを確認する。
   閉鎖中/世代不一致はROLE_002（404）で加入前に拒否し、在籍・role・group・used_countを変更しない。
6. ブロック済みチェック:
   - チーム招待（invite_tokens.team_id IS NOT NULL）の場合:
     team_blocks に (team_id = invite_tokens.team_id, user_id = current_user_id) が存在すれば 403
   - 組織招待（invite_tokens.organization_id IS NOT NULL）の場合:
     organization_blocks に (organization_id = invite_tokens.organization_id, user_id = current_user_id) が存在すれば 403
7. memberships に当該スコープのアクティブエントリが既存か確認（left_at IS NULL） → 存在すれば 409
7a. 非公開チームへの SUPPORTER 招待（CMP-261124-0159・AC-0159-41/91）: TEAM の SUPPORTER 招待では、grant TX
    （`MembershipGrantService#grantRole`。user 行 → claim 行のロックの後、user_roles・memberships のロック付き読み取りの前）で
    チーム行を `FOR SHARE` で読み、`MEMBERS_AND_ABOVE` なら付与せず 403 `TEAM_073`。TX ごと巻き戻るので claim に付与印は立たず、
    Facade の既存の補償（`InviteAcceptanceFacade` の T8）が claim を戻し `used_count` を承諾前の値に戻す。claim TX（T6）はチーム行を
    ロックしない（invite_tokens → invite_token_claims の後にチーム行を取らない）。在籍済み（409）・claim 失効（ROLE_002）の判定はこの前に行い、
    結果を変えない。保留承認（`/me/pending-invite/accept`）は `UNAVAILABLE`（失敗コード TEAM_073）
8. user_roles に INSERT（role_id = invite_tokens.role_id）（権限ロールが ADMIN/DEPUTY_ADMIN の場合）
   + memberships に INSERT（scope_type/scope_id/role_kind/joined_at。role_kind は MEMBER または SUPPORTER）（F00.5 Phase 2 以降）
   - 招待ロール → 書き先（CMP-261124-0157。`MembershipGrantService` / `InviteRolePolicy`）:
     | 招待ロール | memberships.role_kind | user_roles |
     |---|---|---|
     | SUPPORTER | SUPPORTER | 作らない（SUPPORTER 行は V60.010 で廃止済み。フォロー型の応援者と同じ所属のみ） |
     | MEMBER | MEMBER | **暫定で MEMBER 行を作る**（設計上は不要。除名 `RoleService#removeMember`・ロール変更 `changeRole` が user_roles 行を前提にしており、行が無いと ROLE_001 になるため。CMP-261020-1558 の解消後に作らない形へ移す。参加申請の承認 `grantMemberRole` も同じ） |
     | ADMIN / DEPUTY_ADMIN | MEMBER | 当該ロールの行を作る（招待では手順 4・承諾の C-1 で弾かれるため、招待経路からは到達しない） |
     | GUEST / SYSTEM_ADMIN ほか | — | — （付与せず 422 ROLE_009。旧データの招待で参加しても在籍・権限・使用回数を変えない） |
   - 是正: CMP-261124-0157 以前に SUPPORTER 招待で MEMBER 在籍＋SUPPORTER の user_roles 行になった在籍は、migration V267.20261124005850 で SUPPORTER に直し当該行を消す（対象の判定は migration のコメント参照）
9. invite_tokens.used_count を +1 UPDATE
10. audit_logs に TEAM_MEMBER_JOINED または ORGANIZATION_MEMBER_JOINED を記録
    metadata: {"join_method": "INVITE", "invite_token_id": トークンID}
11. 200 OK を返す
```

> - `invite_token_id` をメタデータに含めることで、どの招待トークン経由で参加したかを事後追跡可能にする（トークン発行者の特定・悪用調査に有用）

#### 個人招待の閉鎖世代契約

- preview・join・未加入者のDMカード・管理一覧・重複PENDING判定は、物理失効の完了を待たず親状態と発行世代を照合する。古いDMカードはREVOKED、既加入者はJOINED優先を維持する。旧世代の未失効PENDINGは解除後の再発行を妨げない。
- 受諾の判定点は手順5のfresh primary readとする。操作時間が休止と重なり、開いている親を検証済みなら受諾先行として成立しうる（在籍commitが親の休止commitより後になる場合を含む）。休止完了後に開始したjoinは拒否する。user/token lockを保持したjoinでは親共有lockを取らない。
- 休止・削除はその親の`closure_generation`を同じ親TXで進める。AFTER_COMMITで捕捉済み世代をrole専属新TXへ渡し、scope一致・`scope_closure_generation < 捕捉世代 AND revoked_at IS NULL`だけを`UTC_TIMESTAMP()`で失効する。期限/使用上限/宛先で除外せず、既失効日時は維持する。解除・復元後に同世代で新規発行したtokenは対象外とする。
- イベント未配送・失効失敗は日次03:40 JSTの`invite-token-closure-cleanup`が、親専属primary readとrole専属失効TXを分けて回復する。失敗scopeは記録して次回へ残し、他scopeの処理を継続する。親欠落時は利用を拒否し、不明な世代を推測して一括失効しない。
- 解除・復元は世代を戻さず旧tokenを復元しない。組織休止では所属team自身の状態・世代・個人招待・既存在籍を変更しない。月次の非活動休止実装は別課題#3915で追跡し、本件で実装済みとはしない。

### 再招待依頼の受け手側フロー（CMP-261107-1833 PR3）

失効した招待から登録した利用者の再招待依頼（`registration_pending_invites.status = REISSUE_REQUESTED`）を、招待権限者
（ADMIN、または `INVITE_MEMBERS` を持つ DEPUTY_ADMIN）が再招待または見送りする。司令塔は
`InviteReissueRequestService`（role・`@Transactional` なし）。保留の状態は auth の短TX（`PendingInviteStore`）、
招待の仮発行と有効化は role の短TX（`MembershipInviteTokenIssuer#stageForReissue`/`#activateStaged`）、監査は TX の外で行う。

#### 再招待の手順

1. slug→スコープ ID。`InviteIssuerPolicy#canIssue` が偽なら 403 `COMMON_002`
2. `PendingInviteStore#findForScope`（id・スコープ一致）。無し・他スコープは 404 `ROLE_016`、`REISSUE_REQUESTED` 以外は 409 `ROLE_017`、
   依頼者が非 ACTIVE（退会・停止・論理削除）またはブロック中なら 409 `ROLE_018`
3. 依頼者が既に在籍していれば `REISSUE_REQUESTED`→`JOINED`（条件付き UPDATE）で 200 `ALREADY_MEMBER`。招待は作らない
4. 招待先の状態（閉鎖中は 404 `ROLE_002`）。PROVISIONED の招待先は手順1の slug 解決（ACTIVE の招待先だけを引く）で 404 `TEAM_001`/`ORG_001` になる（`ProvisioningGate#requireActive` は二重防御として残す）
5. **仮発行**: 宛先付き招待を、宛先=依頼者・`max_uses=1`・期限7日・現在の閉鎖世代・作成者=管理者で作り、同じ TX で
   `revoked_at = created_at`（仮発行の印）にする。平文は破棄し、ハッシュだけを持つ。続けて閉鎖世代を再確認し、偽なら仮発行は放置して `ROLE_002`
6. **auth の確定**: 条件付き UPDATE（id・スコープ一致・`status=REISSUE_REQUESTED`・依頼者 ACTIVE）で `PENDING` にし、`token_hash` を新しい
   ハッシュに替え、`failure_code`・`accept_attempt_id`・`accepting_started_at`・`reissue_requested_at` を NULL に戻す
7. **有効化**: `UPDATE invite_tokens SET revoked_at = NULL WHERE id = ? AND target_user_id = ? AND used_count = 0 AND revoked_at = created_at`
   （作成から60秒を過ぎたものは有効にしない。窓は参照時の判定と同じ SQL 断片 `InviteValidity#STAGING_OPEN_SQL`・6 桁精度の DB 時刻）
   同じ TX で `InviteReissuedEvent` を発行し、コミット後に依頼者へ `INVITE_REISSUED` を通知する。0 行・DB 例外は 500 `ROLE_019`
8. 監査 `TEAM_INVITE_REISSUED` / `ORGANIZATION_INVITE_REISSUED`（metadata `{pending_id, token_id}`。表示名・ハッシュは載せない）→ 200 `REISSUED`・`expiresAt`

有効化の後に保留を再確認・補償失効しない（殿の裁定・PR3 再検分。再確認は本人の正常な承認（`ACCEPTING`）を競合と取り違え、
補償失効の失敗は有効な招待を残したまま回収できなかったため撤去）。

**有効化と参照時の失効は CAS で取り合う（PR3 3 回目の検分・殿の裁定）**: 仮発行の行の上で、有効化
（`InviteTokenRepositoryCustom#ACTIVATE_STAGED_SQL`: `revoked_at = NULL`。印あり・窓の内・未使用が条件）と、参照時の失効
（`#REVOKE_EXPIRED_STAGED_SQL`: `revoked_at = UTC_TIMESTAMP(6)` で印を消す。印あり・窓の外が条件）の 2 つの条件付き UPDATE のうち、
先にコミットした 1 つだけが勝つ。参照（GET・承認。`InviteAcceptanceFacade#findInviteValidity`）は、招待を失効と読んだら role の短TXで
失効の CAS を打つ。1 行なら失効が勝ったので保留を `EXPIRED` にする（`token_hash` 照合は従来どおり）。0 行なら読み直し、有効化が先に
コミットしていれば `VALID` として `EXPIRED` にしない。未コミットの有効化と同じ行への UPDATE は InnoDB の行ロックで待たされ、
コミット後の値で条件を評価し直すので、必ずどちらか一方に決まる。失効の CAS と 0 行だったときの確定読みは、1 つの読み書きの短TX
（`InviteAcceptanceWriter#revokeExpiredStaged`。メソッドレベルの読み書き `@Transactional` なので `ReplicaRoutingAspect` が PRIMARY に固定する）で行い、
replica には向かわない（4 回目の検分）。最初の判定の読み（readOnly・replica でありうる）は古くてもよい: 古い「仮発行のまま窓の外」を読めば
CAS に進み primary 上で決着し、古い「処理中」なら `PENDING` のまま返すだけで誤って `EXPIRED` にはしない。有効化が 0 行（失効が先に勝った・窓の外）なら 500 `ROLE_019` で、
保留は `EXPIRED` になっていて再依頼できる。

- 窓の述語（`InviteValidity#STAGING_OPEN_SQL`）の役割は「有効化が長く遅れたときに参照側が失効させてよいか」の判断基準だけである。
  `UTC_TIMESTAMP(6)` は文の開始時刻で固定され、ロック待ちの後に成功した UPDATE の時刻とも一致しないので、時刻の述語だけでは競合を防げない
  （前版の「DB 時刻の単調性で保証」という説明は撤回する）。境界値（60 秒ちょうどは内、60.5 秒は外）は DB 試験で固定している。
- auth の確定の後、保留は新しいハッシュの `PENDING` である。見送り・再招待・dismiss は `REISSUE_REQUESTED` か `EXPIRED` 系にしか作用せず、
  ハッシュを書き換える経路は無い。本人が承認を押しても窓の内なので `AUTH_086` で `PENDING` に戻り、有効化の後に承認できる。
- **リスク（許容）**: 確定から有効化までに本人の辞退（`PENDING`→`DECLINED`）が割り込むと、本人宛ての1回限りの招待が有効なまま残る。
  本人が tokenId を明示して承諾しない限り使われない（期限7日で失効する）。

#### 失敗時の扱い（補償による失効は行わない）

| 失敗箇所 | 応答 | 保留 | 招待 | 通知・監査 |
|---|---|---|---|---|
| auth の確定が0行（見送り・別の再招待が先に確定） | 409 `ROLE_017` | 勝った側の状態 | 仮発行の印のまま無効（tokenId 指定の承諾は `ROLE_002`、DM 招待の重複判定にも入らない） | なし |
| auth の確定で DB 例外 | 500 | 不変（`REISSUE_REQUESTED`） | 無効のまま | なし |
| 有効化が0行・DB 例外 | 500 `ROLE_019`（ERROR ログ） | `PENDING`（使えない招待を指す） | 無効のまま | なし |
| 監査の記録に失敗 | 200（確定は維持） | 確定どおり | 確定どおり | 通知は届く |

有効化に失敗した保留は、60秒の窓を過ぎた次の参照（GET）または承認で `EXPIRED`（`ROLE_002`）になる。`reissue_requested_at` は
NULL に戻っているので、依頼者はすぐ再依頼でき、招待権限者へ再び通知が届く（回復する）。

#### 仮発行の窓（60秒）

仮発行の印（`revoked_at = created_at`）があり作成から60秒以内の招待は「処理中」として扱う: 保留の承認は 409 `AUTH_086`
（保留は `PENDING` のまま）、GET は `PENDING` のまま返す。60秒を過ぎたら失効扱いで、GET で `EXPIRED`（`ROLE_002`）になる。
判定は `InviteValidity`（窓は SQL 断片 `STAGING_OPEN_SQL` を参照時と有効化で共用し、6 桁精度の DB 時刻で比べる）。
参照時の判定は、本人がその招待に `CLAIMED` の確保を持っていれば上限を判定しない（承認の途中失敗で使用回数だけ進んだ保留を
`EXPIRED` にせず、承認の `claimOrResume` で再開できるようにする。承認経路と同じ規則）。参照時の `PENDING`→`EXPIRED` は
判定に使った `token_hash` を条件に含め、止まっていた参照が再招待で替わった新しい `PENDING` を上書きしない。印は既存の `revoked_at` 列の意味に乗る規約なので、印のある招待は
既存の失効判定（`isValidState`・`RevokedAtIsNull` の検索・閉鎖時の一括失効 `revoked_at IS NULL`）からは失効として見え、
誰にも使えない。`revoked_at` を書く他の経路（手動失効・補償失効・閉鎖時の一括失効）はいずれも `revoked_at IS NULL` のときだけ書くため、
印を上書きしない。

#### 付与ロール

元の招待のロールが招待で付与できるロール（MEMBER/SUPPORTER。`InviteRolePolicy`・CMP-261124-0157）なら引き継ぐ。
ADMIN/DEPUTY_ADMIN/GUEST/SYSTEM_ADMIN（承諾では `ROLE_009`＝`UNAVAILABLE` になる）や、元の招待・ロールが引けない場合は MEMBER。一覧の `roleName` と発行で同じ `resolveGrantRole` を使う。

#### 見送り

条件付き UPDATE で `REISSUE_REQUESTED`→`REISSUE_DECLINED`。同じ TX で `PendingInviteReissueDeclinedEvent` を発行し、コミット後に
依頼者へ `INVITE_REISSUE_DECLINED` を通知する。監査 `TEAM_INVITE_REISSUE_DECLINED` / `ORGANIZATION_INVITE_REISSUE_DECLINED`
（metadata `{pending_id}`）。招待は作らない。依頼者側は `REISSUE_DECLINED` の案内を閉じられる（`DISMISSED`）が、再依頼はできない（`AUTH_085`）。
依頼済み（`REISSUE_REQUESTED`）の間は閉じられない（`REISSUE_REQUESTED`→`DISMISSED` の遷移は無い。dismiss は 409 `AUTH_085`）。
閉じても依頼の取り下げにはならず、管理者の欄に残る（実機 D-1・殿の裁定。依頼の取り下げは機能として用意しない）。

#### 競合

勝敗は auth の条件付き UPDATE（`REISSUE_REQUESTED` のときだけ効く）で決まる。再招待が勝てば有効な招待1件・`INVITE_REISSUED` だけ、
見送りが勝てば有効な招待0件・`INVITE_REISSUE_DECLINED` だけになり、負けた側は 409 `ROLE_017`。同時の再招待（二重押し）でも
200 は1件で、負けた側の仮発行は無効のまま残る。FE は処理中の行のボタンを押せなくし、409 なら一覧を取り直す。

### オーナー委譲 承諾フロー（2ステップ・承諾型 / 2026-07-18 マスター御裁可）

**方針転換の背景**: 従来のオーナー委譲は「即時型」（操作者が押した瞬間に対象ユーザーを ADMIN 昇格＋自分を降格し、事後通知のみ）だった。しかし **指名相手の承諾がないまま管理責任を押し付けられる** 問題があり、[`account_purge_last_admin_succession.md` §10.11](../../architecture/account_purge_last_admin_succession.md) で未解決事項として残されていた。**2026-07-18 のマスター御裁可により、オーナー委譲も承諾型（オファー→承諾）に統一する。** これは F04.12（チャットからの承諾型招待）・team-invites/org-invites の PENDING→ACTIVE と同一の「承諾型オファー」思想である。

#### 状態機械

```
        打診(POST transfer-ownership-offers)
              │
              ▼
          [PENDING]
          /   │    \   \
   accept  decline expire cancel(発行者取消)
      │       │      │      │
      ▼       ▼      ▼      ▼
 [ACCEPTED][DECLINED][EXPIRED][CANCELLED]
 = 委譲実行   = いずれも現状維持（ロール不変）
```

**指名相手だけが承諾できる（宛先照合 = IDOR 防止）。** 承諾があって初めて対象ユーザーを ADMIN 昇格＋発行者を降格する。辞退・期限切れ・取消のいずれでもロールは一切変わらない。

#### ステップ1: オファー作成

```
1. POST /api/v1/teams/{slug}/transfer-ownership-offers を受付（body: {"targetUserId": X}）
2. 操作者が対象チームの ADMIN か確認 → ADMIN 未満は 403
3. チームがアーカイブ済みでないか確認 → アーカイブ済みは 422
4. 対象ユーザーが当該チームのメンバーか、かつ操作者 ≠ 対象 か確認 → 否なら 404 / 422
5. 【2FA必須チェック】対象ユーザーが 2FA を設定済みか確認 → 未設定は 422
   （承諾時に再チェックもするが、無駄なオファー作成を防ぐため作成時にも確認）
6. 同一スコープに PENDING オファーが既存なら 409（重複打診防止・古いものを取消してから）
7. ownership_transfer_offers に INSERT（status=PENDING, target_user_id=X, expires_at=発行から7日）
8. audit_logs に TEAM_OWNERSHIP_TRANSFER_OFFERED を記録
   metadata: {"from_user_id": 操作者ID, "to_user_id": 対象ユーザーID}
9. 対象ユーザーへ到達通知（F04.3/F04.9）「管理者への就任を打診されています」
10. 201 Created を返す（オファー ID・PENDING）
```

#### ステップ2: 承諾（委譲実行）／辞退／取消

```
承諾: POST /api/v1/teams/{slug}/transfer-ownership-offers/{offerId}/accept
1. オファーを取得。status=PENDING かつ未期限か確認 → 否なら 409/410（EXPIRED/CANCELLED/既処理）
2. 【宛先照合 = IDOR 防止】offer.target_user_id == 実行ユーザー ID か確認 → 不一致は 403
3. 【2FA再チェック】実行ユーザーが 2FA 設定済みか確認 → 未設定は 422（FE は 2FA 設定画面へ誘導・U2）
4. チームが依然アーカイブ済みでないか・発行者が依然 ADMIN か再確認 → 否なら 409
5. 【薄いラッパで既存 RoleService#transferOwnership を呼ぶ（H-3・下記「実装ノート」参照）】
   a. transferOwnership(scopeId, scopeType, currentUserId=発行者ID, targetUserId=実行ユーザーID) を呼ぶ
      → 対象ユーザーを ADMIN 昇格・発行者を MEMBER 降格・MembershipChangedEvent(CHANGED)×2（既存挙動）
   b. offer.status を ACCEPTED に UPDATE、accepted_at=NOW()
6. audit_logs に TEAM_ADMIN_TRANSFERRED を記録（metadata に offer_id を含める）
7. 200 OK を返す

辞退: POST .../transfer-ownership-offers/{offerId}/decline
- 宛先照合（target_user_id == 実行ユーザー）→ status を DECLINED に。ロール不変。発行者へ通知。

取消: DELETE .../transfer-ownership-offers/{offerId}
- 発行者（または対象スコープ ADMIN）のみ。status を CANCELLED に。ロール不変。
```

#### 実装ノート: accept は既存 `transferOwnership` の「薄いラッパ」であり無改修流用ではない（H-3）

現行 `RoleService#transferOwnership(scopeId, scopeType, currentUserId, targetUserId)` は退会・即時委譲を前提に作られており、accept から流用する際は**以下の差分を薄いラッパ層（承諾 Service）で埋める**こと。「既存流用」の一語で無改修と誤読しないための明示:

1. **引数の組み替え**: `currentUserId` には **発行者（オファーの `issued_by`）** を渡す（実行ユーザー=承諾者ではない）。`targetUserId` には実行ユーザー（承諾者）を渡す。現行実装は `currentUserId` が ADMIN であることを前提に降格対象とするため、発行者を渡さないと降格対象を誤る。
2. **2FA チェックの新規追加**: 現行 `transferOwnership` は **2FA を一切チェックしない**。ADMIN 昇格には 2FA 必須（§6 セキュリティ）のため、**ラッパ層で承諾者の 2FA 設定を検証**してから呼ぶ（未設定は 422）。
3. **エラーの再マッピング**: 現行 `transferOwnership` は違反（自己譲渡・ADMIN でない・対象未所属・ロール未検出）を**すべて `ROLE_001` で投げる**。承諾 API では文脈に応じて **403（宛先/権限）/ 404（スコープ・メンバー不在）/ 409（状態不整合）/ 422（2FA・アーカイブ）** に再マッピングして返す（`ROLE_001` を素通しにしない）。
4. **降格先は MEMBER**（現行実装どおり。下記「降格先ロール」参照）。

> - 組織の場合（`.../organizations/{slug}/transfer-ownership-offers`）も同一フロー（`team_id` → `organization_id` に読み替え、イベントは `ORGANIZATION_OWNERSHIP_TRANSFER_OFFERED` / `ORGANIZATION_ADMIN_TRANSFERRED`）
> - 複数 ADMIN が存在する場合でも委譲は可能（承諾時に発行者のみ降格し、他の ADMIN はそのまま）
> - 承諾（accept）は `checkLastAdmin` を呼ばない（委譲完了後は新 ADMIN が存在するため正当）
>
> **⚠️ 降格先ロールは MEMBER（実装が正・旧 doc 記述が誤り / 実装時に統一）**: 実装 `RoleService#transferOwnership` は発行者を **MEMBER** に降格している（コード確認済み・javadoc「現オーナーは MEMBER にダウングレード」）。旧 F01.2 記述の「DEPUTY_ADMIN 降格」は実装と乖離した誤記であり、マスター御裁可（2026-07-18「発行者 MEMBER 降格」）とも一致する **MEMBER に統一**する。02_api_design のレスポンス例（`previous_admin.role`）も MEMBER に修正済み。
>
> **⚠️ FE-BE 不一致は「方式ごとの乖離」で既存バグ（M-4・実装時に刷新）**: 旧 BE `POST /{scope}/{slug}/transfer-ownership` は **`@RequestParam Long targetUserId`（クエリパラメータ）** でボディを読まない（`TeamController.transferOwnership` 実装確認済み）。一方 FE composable [`useTeamCrud.ts`](../../../frontend/app/composables/team/useTeamCrud.ts) は `transferOwnership(slug, newAdminUserId)` で **body `{ newAdminUserId }` のみ**送っており、**クエリ未付与のため現行は 400 になる既存バグ**。承諾型化に伴い FE を 2 ステップ API（オファー作成→承諾/辞退）へ**方式ごと刷新**し、新 API は **JSON body `{ targetUserId }`** に統一する（クエリパラメータ方式は廃止）。

#### 退会 purge 経由の承継は「承諾スキップの強制委譲」（H-2・GDPR 30日タイムリミット順守）

通常のオーナー委譲は上記の承諾型2段だが、**退会（アカウント purge）に伴う最後の ADMIN 承継だけは承諾を待てない**。承諾待ちで退会が詰まる／承継先が 2FA 未設定で承諾不能なら退会不能となり、GDPR Art.17 の 30 日タイムリミットに抵触する（[`account_purge_last_admin_succession.md` §10.11](../../architecture/account_purge_last_admin_succession.md) で決着）。よって:

| 経路 | 委譲方式 | 承諾 | 2FA | 監査 |
|---|---|---|---|---|
| 通常のオーナー委譲（本節）| 承諾型2段（オファー→accept）| **必要**（指名相手が accept）| accept 時に必須チェック | `*_ADMIN_TRANSFERRED`（metadata に offer_id）|
| 退会 purge 経由の最後の ADMIN 承継 | **システム強制の即時委譲**（承諾スキップ）| **不要**（本人不在で完結）| **チェックしない**（退会完遂を優先）| `*_ADMIN_TRANSFERRED`（metadata に `forced=true` / 承継元退会 user_id）|

- purge 経路は既存 `AccountPurgeService` / `RolePurgeEventListener` から `transferOwnership`（または承継バッチ）を**同期即時**で呼ぶ現行設計を維持し、承諾型オファーを介さない。強制委譲であることを **audit に FORCED（`forced=true`）で明示**する。
- 通常委譲との使い分けを実装・レビューで取り違えないため、**承諾型 accept と強制委譲は別メソッド**（例: 承諾 Service の `acceptOffer` と purge 経路の `forceTransferForPurge`）として分離する。

#### i18n 新規キー（承諾/辞退 UI・打診通知 / U1・U2・6言語 ja 初版同値）

オーナー委譲の承諾型化で必要な UI 文言は直書き禁止。以下を 6 言語（ja/en/zh/ko/es/de）に追加（未翻訳は ja 同値で投入）:

| キー | ja 値（初版）| 用途 |
|---|---|---|
| `role.transfer.offer.button` | 管理者を引き継ぐ | 打診ボタン（ADMIN 側）|
| `role.transfer.offer.notification` | {scope} の管理者への就任を打診されています | 打診到達通知（宛先）|
| `role.transfer.offer.pending` | 管理者就任の打診が届いています | オファーカード見出し |
| `role.transfer.offer.accept` | 引き受ける | 承諾ボタン |
| `role.transfer.offer.decline` | 辞退する | 辞退ボタン |
| `role.transfer.offer.accepted` | 管理者を引き継ぎました | 承諾完了 |
| `role.transfer.offer.declined` | 打診を辞退しました | 辞退完了 |
| `role.transfer.offer.expired` | 打診は期限切れです | EXPIRED |
| `role.transfer.offer.cancelled` | 打診は取り消されました | CANCELLED |
| `role.transfer.error.notTarget` | この打診はあなた宛てではありません | 宛先不一致 403 |
| `role.transfer.error.need2fa` | 管理者になるには2段階認証の設定が必要です | 2FA 未設定 422（U2）|
| `role.transfer.error.need2fa.cta` | 2段階認証を設定する | 2FA 設定画面への導線（U2）|

> **U2（2FA 未設定で accept 422 の導線）**: 承諾者が 2FA 未設定で accept が 422 になった場合、エラー表示に留めず **2FA 設定画面（`/settings/security` 等）への CTA** を提示し、設定後に再度承諾できる導線を UX 要件とする。上記 `role.transfer.error.need2fa` / `.cta` を用いる。

---

### ロール変更フロー

```
1. PATCH /api/v1/teams/{id}/members/{userId}/role を受付
2. 操作者が対象チームの ADMIN か確認
3. 変更先ロールが priority >= 3（DEPUTY_ADMIN 以下）か確認
   → ADMIN への昇格（priority <= 2）は SYSTEM_ADMIN のみ
4. 【2FA必須チェック】変更先ロールが ADMIN の場合:
   two_factor_auth に対象ユーザーの有効な TOTP レコードが存在するか確認
   → 存在しない（2FA 未設定）であれば 422（「ADMIN ロールには2FA設定が必要です」）
5. 【最後のADMIN保護】変更先ロールが ADMIN でない場合:
   user_roles WHERE team_id = X AND role_id = ADMIN の件数を確認
   → 1件（対象ユーザーのみ）であれば 422（「最後の管理者は降格できません」）
6. 変更先ロールが現在のロールと同一の場合: DB 更新・audit_logs 記録をスキップし 200 OK を返す（冪等処理）
7. user_roles を付け替える（既存行を DELETE → flush → 新しい行を INSERT）。変更先が SUPPORTER のときは user_roles 行を作らない
   （SUPPORTER は memberships だけの所属ロール。V60.010）。対象は「user_roles 行がある」か「在籍中の memberships がある」利用者で、
   どちらも無い（当該スコープの範囲外の）利用者は従来どおり ROLE_001
7a. 【所属の区分の整合（CMP-261124-0159 PR-RC）】memberships.role_kind を変更先ロールにそろえる:
   ADMIN / DEPUTY_ADMIN / MEMBER → MEMBER、SUPPORTER → SUPPORTER、GUEST → 在籍なし。区分が変わるときは旧在籍を
   leave_reason=TRANSFER で終え（MembershipService#endForRoleKindChange）、新しい区分の在籍行を作る（関所 MembershipService#join。
   F00.5 EC-10「新行 INSERT」）。これにより降格した人が所属側の MEMBER（実効ロールの解決で優先。F00.5 §8.3）で
   メンバー限定の閲覧権限を持ち続けない。所属だけのサポーター（user_roles 行なし）も昇格できる（MEMBER 行の作成＋在籍の付け替え）。
   - 終了側（endForRoleKindChange）: TEAM の加入期間は REVOKED（明示終了）。現役役職の離任は membership ドメインの同一 TX リスナー
     （MembershipRoleKindTransferredEvent）。降格・GUEST への変更（変更後が MEMBER 以外）は退出と同じく MembershipChangedEvent（REMOVED）・
     MembershipEndedEvent・監査（MEMBER 区分の REMOVED）を発行し、チャット参加行・個人時間割のリンク等の後始末を退出と同じにする。
     昇格（SUPPORTER → MEMBER）はスコープを離れないので REMOVED・MembershipEndedEvent を発行しない（後始末で昇格した人の状態を消さない）
   - 開始側（join）: ASSIGNED・監査（MEMBER 区分の JOINED）。認可キャッシュの世代は REMOVED / ASSIGNED / CHANGED の各イベントで進み、
     member_count は REMOVED / ASSIGNED で在籍実勢から再集計される
   - 原子性: すべて changeRole の 1 トランザクション。同期の購読者は同じトランザクションで動く（個人時間割のリンク解除も PR-RC で
     REQUIRES_NEW から MANDATORY に変更。途中で失敗すればロール・在籍・リンクごと巻き戻る。解除は所有者とリンク先チームが今も一致する行への
     条件付きの UPDATE で行い、発行元の古いスナップショットに依らず並行して確定したリンクも解除する）
   - D-3T: changeRole から届く他ドメインの Repository は従来どおり（auth の UserRepository・membership の MembershipRepository）。
     役職の Repository へ届く退出の窓口（MembershipService#leave）は使わない
   - ロック順: users → teams（TEAM はロール行・在籍行に触れる前に常に FOR SHARE）→ user_roles・memberships。在籍の読み取りは、
     在籍が無いときに挿入先のギャップをロックしない（スナップショットで行が見えたときだけ主キーで FOR UPDATE して最新行を読む。
     在籍行を作る経路はすべて users 行をロックするので、在籍が無いことはスナップショットで確定できる）。在籍の無い GUEST の同時昇格で循環待ちにならない
7b. 【閉鎖中の SUPPORTER（CMP-261212-1852・early_release A3-4）】先行リリースで範囲外が閉じている間は、変更先が SUPPORTER の
   変更を 403 FEATURE_GATE_001 で拒否し、user_roles・memberships・権限グループ・認可キャッシュの世代を変えない（閉鎖中に新しい応援者を
   作らない。招待・申請の承認と同じ InviteRolePolicy#requireOpenFor）。チーム・組織・管理ダッシュボード（PATCH /api/v1/admin/dashboard/
   users/{userId}/role）の 3 入口とも changeRole で判定する。実際の判定位置は 7 より前（副作用・対象の在籍の有無 ROLE_001 より前）で、
   判定順は「操作者の認可（2・ADMIN の降格は ADMIN だけ・ADMIN 専用権限を含む割当の剥奪は ADMIN だけ）→ 閉鎖 → 非公開チームの関所
   （TEAM_073）」。権限のない人・他テナントには閉鎖の状態・公開範囲を示さない（従来どおり COMMON_002）。閉鎖は全体にかかるので、
   非公開チームでも TEAM_073 より FEATURE_GATE_001 を先に返す。SUPPORTER 以外のロール間の変更（→GUEST を含む）は閉鎖の影響を受けない
7c. 【既存データの是正（CMP-261212-1852・V298）】PR-RC より前の changeRole が残した不整合（user_roles の SUPPORTER 行と在籍 MEMBER の
   組、GUEST 行と在籍中の在籍の組）は、migration V298 で 7a の形にそろえる（旧在籍を TRANSFER で終えて SUPPORTER の在籍を新しい行で
   作る。非公開チームでは SUPPORTER にせず REMOVED で終える。GUEST は在籍を終えて GUEST 行を残す。在籍の無い SUPPORTER 行は行だけ消す）。
   役職の離任・ロールに合わない権限グループ割当・スコープのチャット参加行・個人時間割のチームリンク・認可キャッシュの世代・
   teams.member_count も同じ migration で合わせる。冪等で、正常な行は変えない
8. 権限グループのクリーンアップ:
   - 変更前ロールが DEPUTY_ADMIN かつ変更後ロールが MEMBER の場合:
     `user_permission_groups` のうち `target_role = 'DEPUTY_ADMIN'` のグループ割り当てを削除（MEMBER 用グループは存在しないためクリア後は割り当てなし）
   - 変更前ロールが MEMBER かつ変更後ロールが DEPUTY_ADMIN の場合:
     `user_permission_groups` のうち `target_role = 'MEMBER'` のグループ割り当てを削除（DEPUTY_ADMIN 用グループへの再割り当ては ADMIN が別途実施）
   - 変更後ロールが DEPUTY_ADMIN でも MEMBER でもない場合（SUPPORTER / GUEST 等）:
     `user_permission_groups` を全削除
9. audit_logs に TEAM_MEMBER_ROLE_CHANGED を記録（target_user_id = 対象ユーザー）
10. 200 OK を返す
```

> **手順 3 の実装（CMP-261212-2146）**: 変更先ロールは名前の許可リスト **ADMIN・DEPUTY_ADMIN・MEMBER・SUPPORTER・GUEST** に限る（`RoleService#changeRole` の、操作者の認可〔手順 2〕と変更先ロールの存在確認の直後。完全一致で判定する）。SYSTEM_ADMIN・その他の登録外ロールを指定すると、存在しない roleId と同じ **404 `ROLE_001`** で拒否し、user_roles・memberships・権限グループは何も変えない。チーム（`PATCH /teams/{slug}/members/{userId}/role`）・組織（`PATCH /organizations/{slug}/members/{userId}/role`）・管理ダッシュボード（`PATCH /admin/dashboard/users/{userId}/role`）の 3 経路とも同じ `changeRole` を通る。権限のない利用者・他テナントの管理者には、この判定より前に従来どおり 403 `COMMON_002` を返す（変更先の可否を教えない）。ADMIN への昇格は当該スコープの ADMIN だけができる（DEPUTY_ADMIN は 403。手順 3 の「SYSTEM_ADMIN のみ」は旧記述で、実装は ADMIN 限定ガード）。
> 修正前は ADMIN・DEPUTY_ADMIN が自分や部員を SYSTEM_ADMIN の roleId に変えられ、team_id / organization_id 付きの SYSTEM_ADMIN 行（スコープ付き SYSTEM_ADMIN）ができて、そのスコープで有効ロールが最強（`hasRoleOrAbove(ADMIN)` が真）になっていた。既にできた行は是正 migration `V297.20261212125109__fix_scoped_system_admin_user_roles.sql` が、同じスコープに MEMBER の在籍があれば暫定の MEMBER 行へ、無ければ行の削除へ直す（権限グループ割当の後始末と認可キャッシュ世代の更新を含む。冪等）。

### メンバー除名フロー

```
1. DELETE /api/v1/teams/{id}/members/{userId} を受付
2. 操作者が対象チームの ADMIN か確認
3. 【最後のADMIN保護】対象ユーザーのロールが ADMIN の場合:
   user_roles WHERE team_id = X AND role_id = ADMIN の件数を確認
   → 1件（対象ユーザーのみ）であれば 422（「最後の管理者は除名できません」）
4. 対象ユーザーの user_roles（team_id スコープ）を DELETE
5. user_permission_groups（当該チームのグループ）を DELETE
6. audit_logs に TEAM_MEMBER_REMOVED を記録（target_user_id = 対象ユーザー）
7. 204 No Content を返す
```

### 権限解決ロジック

リクエストごとに以下の手順で実効パーミッションを決定する:

```
1. JWT から user_id を取得
2. JWT の is_system_admin = true → SYSTEM_ADMIN として全権限付与（DB 参照不要）
3. 対象 team_id / organization_id に対応する user_roles を SELECT
4. ロールが ADMIN →
     role_permissions WHERE role_id = ADMIN から全パーミッションを取得
5. ロールが DEPUTY_ADMIN →
     user_permission_groups（当該ユーザー・スコープ）
       → permission_group_permissions
       → permissions
     を結合して実効パーミッションセットを取得
     ※ role_permissions は参照しない（権限グループ未割り当ての場合は実効パーミッション 0）
     ※ スコープ: team_id スコープなら permission_groups.team_id = チームID で絞り込み
               organization_id スコープなら permission_groups.organization_id = 組織ID で絞り込み
6. ロールが MEMBER →
   a. user_permission_groups（当該ユーザー・スコープ）に割り当てグループが存在するか確認
   b. 割り当てグループなし →
        role_permissions WHERE role_id = MEMBER AND is_default = TRUE を基準値として取得し、
        team_role_permissions WHERE scope_type / scope_id / role_id = MEMBER の ON/OFF を上書きする
        （スコープ上書き行が無い設定対象3件はグローバル既定値を継承。
         MANAGE_SCHEDULES / MANAGE_FILES / MANAGE_POSTS はすべて初期 OFF）
   c. 割り当てグループあり（1件以上）→
        is_default を完全に無視し、user_permission_groups
          → permission_groups WHERE target_role = 'MEMBER'（AND team_id/organization_id でスコープ絞り込み）
          → permission_group_permissions → permissions
        の UNION のみを実効パーミッションとする（グループに既定権限が含まれていなければそれらも失われる）
        ※ ADMIN がお知らせ権限だけ追加したい場合は MANAGE_FILES/MANAGE_POSTS も含むグループを作成する必要がある。
           MANAGE_SCHEDULES を付与する場合はグループにも含める
7. ロールが SUPPORTER / GUEST → パーミッションなし（ロールチェックのみで制御）
8. パーミッションセットを元に操作可否を判定
```

### 権限解決キャッシュ戦略

権限解決ロジックは全 API リクエストで実行されるため、Valkey キャッシュによるパフォーマンス最適化を行う。

**キャッシュ設計**

| 項目 | 値 |
|------|-----|
| キーフォーマット | `perm:{user_id}:{scope_key}` （例: `perm:42:team:1`）|
| 値 | パーミッション名の Set（JSON 配列）|
| TTL | 5分（`app.permission-cache.ttl`）|
| ストア | Valkey（Spring Cache + `@Cacheable`）|

スコープ既定権限を更新したトランザクション内で `role_permission_cache_generations` の世代を進める。
キャッシュキーに世代を含めるため、更新前の値は TTL を待たず次の認可判定から到達不能になる。

**キャッシュ無効化タイミング**

以下の操作時に該当ユーザー・スコープのキャッシュを `@CacheEvict` で明示的に削除する:

| 操作 | 無効化対象 |
|------|-----------|
| ロール変更（`PATCH /members/{userId}/role`）| 対象ユーザーの該当スコープ |
| 権限グループ割り当て変更（`PUT /members/{userId}/permission-groups`）| 対象ユーザーの該当スコープ |
| 権限グループ内容更新（`PATCH /permission-groups/{groupId}`）| そのグループに割り当てられた全ユーザーの該当スコープ |
| 権限グループ削除（`DELETE /permission-groups/{groupId}`）| 同上 |
| メンバー除名 / 退会 | 対象ユーザーの該当スコープ |
| ADMIN 権限移譲 | 移譲元・移譲先ユーザーの該当スコープ |

> - キャッシュミス時は DB から権限解決ロジックを実行し結果をキャッシュに書き込む
> - SYSTEM_ADMIN はキャッシュ不要（JWT 判定で全権限付与のためスキップ）
> - グループ内容更新時のバルク無効化: `user_permission_groups WHERE group_id = X` で対象ユーザーリストを取得し、各キーを個別に削除する

---

### 論理削除復元フロー

```
1. PATCH /api/v1/teams/{slug}/restore（または /organizations/{slug}/restore）を受付
2. 操作者が SYSTEM_ADMIN か確認 → SYSTEM_ADMIN 以外は 403
3. 対象エンティティが存在するか確認 → なければ 404
4. deleted_at IS NULL → 論理削除されていない → 409（チームは行ロックの下で判定し、同時復元の後続も409）
5. deleted_at = NULL で UPDATE（復元）
6. audit_logs に TEAM_RESTORED（または ORGANIZATION_RESTORED）を記録
   metadata: {"restored_by": SYSTEM_ADMIN の user_id, "originally_deleted_at": 元の deleted_at}
7. 204 No Content を返す
```

チームは認可後の専用slug検索で論理削除済み・PROVISIONEDも解決する。通常slug検索の生存・ACTIVE条件は維持する。
チーム復元の元deleted_atを片付け前に捕捉し、既存の加盟・制限の片付けと復元更新を同一txで確定する。
チーム監査は成功コミット後の `AFTER_COMMIT` から既存best-effort基盤へ渡し、拒否・失敗・rollbackでは記録しない。
組織の409は既存実装との仕様同期であり、組織の復元処理・監査・文言を本修正では変更しない。

> - 復元後、招待トークンは自動復元しない（論理削除時に失効済み）。ADMIN が必要に応じて新規トークンを発行すること
> - 復元後、`user_roles` は論理削除後も保持されているためそのまま利用可能
> - `team_org_memberships` は論理削除時に明示的に DELETE されているため復元されない。必要に応じて再招待が必要
> - 誤削除からの復旧を想定した運用機能。通常の ADMIN には公開しない（SYSTEM_ADMIN 専用）
> - 復元後に残る削除前の予定の掃除手順: [`docs/operations/team_schedule_orphan_cleanup.md`](../../operations/team_schedule_orphan_cleanup.md)

---

### サポーター登録フロー（フォロー）

```
1. POST /api/v1/teams/{slug}/follow を受付
2. 閲覧検査: 閲覧できる、または入口資格（下の「限定公開へのサポーター申請（CMP-261010-1128）」）がある → 続行。どちらでもなければ 403 VISIBILITY_001
3. teams.supporter_enabled = TRUE か確認 → FALSE で 403 MEMBERSHIP_SUPPORTER_DISABLED
4. 運営アカウント（SYSTEM_ADMIN 単独）→ 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN
5. memberships に当該チームのアクティブエントリがあるか確認（left_at IS NULL） → 存在すれば 409 SUPPORTER_002（既に何らかのロールで所属済み）
6. 関所（users FOR UPDATE → teams FOR SHARE。判定結果の enum を返す）:
   不在 404 TEAM_001 / アーカイブ 403 VISIBILITY_001 / メンバー限定 403 VISIBILITY_001 /
   team_blocks に user_id が存在（ブロック済み）→ 限定公開は 403 VISIBILITY_001、PUBLIC は 403 TEAM_004 /
   受け入れ OFF → 限定公開は 403 VISIBILITY_001、PUBLIC は 403 MEMBERSHIP_SUPPORTER_DISABLED
7. 在籍をロック後に非ロック読みで再確認 → 在籍済みなら 409 SUPPORTER_002。申請済み（状態不問）なら 409 SUPPORTER_001
8. 限定公開（GUESTS_AND_ABOVE / SUPPORTERS_AND_ABOVE）: autoApprove に関わらず supporter_applications に PENDING を INSERT（在籍は作らない。管理者の承認待ち）
   PUBLIC: autoApprove = TRUE なら memberships に (role_kind='SUPPORTER', joined_at=NOW()) を INSERT して即時承認（F00.5 Phase 2 以降）、FALSE なら PENDING
9. 即時承認のときは audit_logs に TEAM_MEMBER_JOINED を記録（metadata: {"join_method": "FOLLOW"}）
10. 201 Created を返す（status は PENDING または APPROVED）
```

> 条件の変遷: 以前は「PUBLIC のみ」で限定公開は 403 だったが、CMP-261010-1128 で限定公開への**申請**を足した（上の 2・6・8）。メンバー限定（MEMBERS_AND_ABOVE）は不変条件（サポーター 0 人）のため対象外で、403 VISIBILITY_001。

### フォロー解除フロー

```
1. DELETE /api/v1/teams/{id}/follow を受付（READ COMMITTED）
1b. users（本人）を FOR UPDATE → teams を FOR SHARE（読むだけ。メンバー限定・OFF・アーカイブを理由に拒否しない。行が無ければ既存の処理に任せる）。承認・自己登録と同じロック順（CMP-261010-1128）
2. memberships に SUPPORTER ロールのアクティブエントリが存在するか確認（scope_type='TEAM' AND scope_id=X AND role_kind='SUPPORTER' AND left_at IS NULL） → なければ PENDING の申請（supporter_applications）を確認し、それも無ければ 404（SUPPORTER_007）。MEMBER・ADMIN 等の所属と user_roles には触れない（CMP-261001-0835）
3. memberships を UPDATE SET left_at=NOW()（F00.5 Phase 2 以降）
4. audit_logs に TEAM_MEMBER_REMOVED を記録（metadata: {"reason": "UNFOLLOW"}）
5. 204 No Content を返す
```

### サポーター数の表示とキャッシュ無効化（CMP-261004-1942・チーム / 組織共通）

組織・チーム詳細 GET（`social.supporterCount`。仕様は 02_api_design.md）は slug キーで 10 分キャッシュ（`team-detail` / `org-detail`）されるため、所属変更をキャッシュへ反映する仕組みを持つ。

組織のサポーター数は membership ドメインの集計なので、`OrganizationService`（organization のトランザクション）では数えず、トランザクションを持たない `OrganizationDetailFacade` が `OrganizationService` の応答（キャッシュ済みでもよい）を `toBuilder()` で複製し、`MembershipService#countActiveSupporters` の結果を `social` に合成する（D-3T・原則 5。`TeamAffiliationFacade` と同じ形）。このため組織のサポーター数は `org-detail` キャッシュの外にあり、下記の evict を待たずに常に実数を返す。下記の仕組みは組織ではメンバー数など他の所属依存値、チームではサポーター数を含む詳細全体のためにある。

```
1. 応援（フォロー）・解除・申請承認／一括承認・入退会で MembershipService#join / leave が MembershipChangedEvent を発火
2. 呼び出し元トランザクションがコミットされた後（AFTER_COMMIT）にだけ、以下が受信する
   - scope_type = TEAM          → TeamDetailCacheMembershipListener（team ドメイン）
   - scope_type = ORGANIZATION  → OrganizationDetailCacheMembershipListener（organization ドメイン）
3. 自ドメインの Repository で scope_id → slug を解決（論理削除済みで引けなければ何もしない。コミット直後の値をレプリカ遅延で古く読まないよう readOnly を付けず primary を読む）
4. CacheManager 経由で当該 slug の 1 件だけを evict（allEntries は使わない）
5. 次の詳細 GET が DB の実数を集計し直してキャッシュを温め直す
```

- ロールバック（一括承認の途中失敗など）では手順 2 が起きないため evict しない。温めたキャッシュは DB と同じ旧値のまま
- Valkey 障害で evict が失敗しても FailOpen キャッシュ層がログに残して握り、応援・解除の結果には影響しない（TTL で自然収束）
- 申請（PENDING）・申請取消・却下は所属を変えないので人数は不変。サポーター数は SUPPORTER 所属（退会していないもの）だけを数える
- キャッシュは認可判定より内側にあり、解除後や別テナントの非所属者がキャッシュ経由で人数を取得することはできない（詳細 GET の可視性判定で 403）

### ブロックフロー

```
1. POST /api/v1/teams/{id}/blocks を受付（body: {"user_id": 42, "reason": "迷惑行為のため"}）
2. 操作者が ADMIN、または REMOVE_MEMBERS 権限を持つ DEPUTY_ADMIN か確認
3. 対象ユーザーが自分自身でないか確認
4. 対象ユーザーが ADMIN / SYSTEM_ADMIN でないか確認（上位ロールはブロック不可）
5. 対象ユーザーが当該チームのアクティブメンバー（memberships WHERE scope_type='TEAM' AND scope_id=X AND user_id=対象 AND left_at IS NULL）であれば memberships を UPDATE SET left_at=NOW()（自動除名）
6. user_permission_groups（当該チームのグループに紐付く対象ユーザーの割り当て）を DELETE
7. team_blocks に INSERT（reason は任意。既にブロック済みの場合は 409）
8. audit_logs に TEAM_MEMBER_BLOCKED を記録（target_user_id = 対象ユーザー、metadata に reason を含む）
9. 204 No Content を返す
```

### ブロック解除フロー（チーム）

```
1. DELETE /api/v1/teams/{id}/blocks/{userId} を受付
2. 操作者が ADMIN、または REMOVE_MEMBERS 権限を持つ DEPUTY_ADMIN か確認
3. team_blocks に当該ユーザーのレコードが存在するか確認 → なければ 404
4. team_blocks から DELETE
5. audit_logs に TEAM_MEMBER_UNBLOCKED を記録（target_user_id = 対象ユーザー）
6. 204 No Content を返す
```

### 組織ロール変更・除名フローの最後のADMIN保護

組織メンバーのロール変更（`PATCH /organizations/{id}/members/{userId}/role`）および除名（`DELETE /organizations/{id}/members/{userId}`）は、チームフローと同一の手順を適用する。**2FA必須チェック・最後のADMIN保護チェックも同様に必須**:

- ロール変更: ADMIN 昇格時は対象ユーザーの 2FA 有効状態を確認（未設定なら 422）。`user_roles WHERE organization_id = X AND role_id = ADMIN` が1件のみの場合、その ADMIN の降格を 422 で拒否
- 除名: 対象ユーザーが唯一の ADMIN の場合、除名を 422 で拒否

---

### 組織サポーター登録フロー（フォロー）

```
1. POST /api/v1/organizations/{slug}/follow を受付
2. 閲覧検査: 閲覧できる、または入口資格がある → 続行。どちらでもなければ 403 VISIBILITY_001
3. organizations.supporter_enabled = TRUE か確認 → FALSE で 403 MEMBERSHIP_SUPPORTER_DISABLED
4. 運営アカウント → 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN
5. memberships に当該組織のアクティブエントリがあるか確認（left_at IS NULL） → 存在すれば 409 SUPPORTER_002
6. 関所（users FOR UPDATE → organizations FOR SHARE）: 不在 404 ORG_001 / アーカイブ 403 VISIBILITY_001 /
   organization_blocks に user_id が存在 → PRIVATE は 403 VISIBILITY_001、PUBLIC は 403 TEAM_004 /
   受け入れ OFF → PRIVATE は 403 VISIBILITY_001、PUBLIC は 403 MEMBERSHIP_SUPPORTER_DISABLED
7. 在籍の再確認（409 SUPPORTER_002）・申請済み（409 SUPPORTER_001）
8. PRIVATE: autoApprove に関わらず PENDING を INSERT。PUBLIC: autoApprove = TRUE なら memberships に SUPPORTER を INSERT（即時承認）、FALSE なら PENDING
9. 即時承認のときは audit_logs に ORGANIZATION_MEMBER_JOINED を記録（metadata: {"join_method": "FOLLOW"}）
10. 201 Created を返す
```

### 組織フォロー解除フロー

```
1. DELETE /api/v1/organizations/{id}/follow を受付（READ COMMITTED）
1b. users（本人）を FOR UPDATE → organizations を FOR SHARE（上のチームと同じ）
2. memberships に当該組織の SUPPORTER アクティブエントリが存在するか確認（scope_type='ORGANIZATION' AND role_kind='SUPPORTER' AND left_at IS NULL） → なければ PENDING の申請（supporter_applications）を確認し、それも無ければ 404（SUPPORTER_007）。MEMBER・ADMIN 等の所属と user_roles には触れない（CMP-261001-0835）
3. memberships を UPDATE SET left_at=NOW()（F00.5 Phase 2 以降）
4. audit_logs に ORGANIZATION_MEMBER_REMOVED を記録（metadata: {"reason": "UNFOLLOW"}）
5. 204 No Content を返す
```

### 組織ブロックフロー

```
1. POST /api/v1/organizations/{id}/blocks を受付（body: {"user_id": 42, "reason": "迷惑行為のため"}）
2. 操作者が ADMIN、または REMOVE_MEMBERS 権限を持つ DEPUTY_ADMIN か確認
3. 対象ユーザーが自分自身・ADMIN・SYSTEM_ADMIN でないか確認
4. 対象ユーザーが当該組織のアクティブメンバー（memberships WHERE scope_type='ORGANIZATION' AND scope_id=X AND user_id=対象 AND left_at IS NULL）であれば memberships を UPDATE SET left_at=NOW()（自動除名）
5. user_permission_groups（当該組織のグループに紐付く対象ユーザーの割り当て）を DELETE
6. organization_blocks に INSERT（reason は任意。既にブロック済みの場合は 409）
7. audit_logs に ORGANIZATION_MEMBER_BLOCKED を記録（target_user_id = 対象ユーザー、metadata に reason を含む）
8. 204 No Content を返す
```

### ブロック解除フロー（組織）

```
1. DELETE /api/v1/organizations/{id}/blocks/{userId} を受付
2. 操作者が ADMIN、または REMOVE_MEMBERS 権限を持つ DEPUTY_ADMIN か確認
3. organization_blocks に当該ユーザーのレコードが存在するか確認 → なければ 404
4. organization_blocks から DELETE
5. audit_logs に ORGANIZATION_MEMBER_UNBLOCKED を記録（target_user_id = 対象ユーザー）
6. 204 No Content を返す
```

### 自主退会フロー（チーム）

```
1. DELETE /api/v1/teams/{id}/me を受付
2. memberships に当該チームの自ユーザーのアクティブエントリが存在するか確認（left_at IS NULL） → なければ 404
3. ロールが SUPPORTER の場合 → 422（「SUPPORTER のフォロー解除は DELETE /api/v1/teams/{id}/follow を使用してください」）
4. 【最後のADMIN保護】ロールが ADMIN の場合:
   user_roles WHERE team_id = X AND role_id = ADMIN の件数を確認（権限ロールは user_roles で管理）
   → 1件（自分のみ）であれば 422（「最後の管理者のため退会できません。先に別のメンバーを ADMIN に昇格させるか、チームを削除してください」）
5. memberships を UPDATE SET left_at=NOW()（F00.5 Phase 2 以降）
6. user_permission_groups（当該チームのグループに紐付く自ユーザーの割り当て）を DELETE
7. audit_logs に TEAM_MEMBER_LEFT を記録（metadata: {"reason": "SELF_DEPARTURE"}）
8. 支払いデータ（member_payments 等）は削除しない（F04 詳細設計参照）
9. 204 No Content を返す
```

> - 再参加した場合は「新規加入」として扱う。以前の支払い有効期限の引き継ぎ等は F04 で設計する
> - チームへの直接所属のみ対象（組織経由の子チームへの所属は変更しない）

### 自主退会フロー（組織）

```
1. DELETE /api/v1/organizations/{id}/me を受付
2. memberships に当該組織の自ユーザーのアクティブエントリが存在するか確認（left_at IS NULL） → なければ 404
3. ロールが SUPPORTER の場合 → 422（「SUPPORTER のフォロー解除は DELETE /api/v1/organizations/{id}/follow を使用してください」）
4. 【最後のADMIN保護】ロールが ADMIN の場合:
   user_roles WHERE organization_id = X AND role_id = ADMIN の件数を確認（権限ロールは user_roles で管理）
   → 1件（自分のみ）であれば 422（「最後の管理者のため退会できません。先に別のメンバーを ADMIN に昇格させるか、組織を削除してください」）
5. memberships を UPDATE SET left_at=NOW()（organization スコープ）（F00.5 Phase 2 以降）
6. user_permission_groups（当該組織のグループに紐付く自ユーザーの割り当て）を DELETE
7. audit_logs に ORGANIZATION_MEMBER_LEFT を記録（metadata: {"reason": "SELF_DEPARTURE"}）
8. 支払いデータ（member_payments 等）は削除しない（F04 詳細設計参照）
9. 204 No Content を返す
```

> - 組織退会は組織スコープの memberships（`scope_type='ORGANIZATION' AND scope_id=X`）の left_at をセットするのみ。当該組織配下のチームへの所属（scope_type='TEAM' の memberships）は独立して残る。組織と配下チームの両方から抜けたい場合はそれぞれ個別に操作する
> - 再参加・支払いデータの扱いはチームフローに同じく F04 参照

**エラーレスポンス（自主退会共通）**
| ステータス | 条件 |
|-----------|------|
| 401 | 未認証 |
| 404 | 対象チーム/組織に所属していない |
| 422 | SUPPORTER が `/me` を呼んだ（`/follow` を案内。エラーコード ROLE_015。所属・user_roles は変更しない）|
| 422 | 唯一の ADMIN が退会しようとした（先に昇格または削除を促す）|

---

### DEPUTY_ADMIN / MEMBER 権限の 3 層制御

README 記載の 3 層制御は DEPUTY_ADMIN と MEMBER の両ロールに適用される。チームスコープ・組織スコープともに同一の仕組みを使用する（`permission_groups.team_id` または `permission_groups.organization_id` でスコープを区別）。

**DEPUTY_ADMIN の 3 層制御**

1. **SYSTEM_ADMIN が天井を設定**: `role_permissions WHERE role_id = DEPUTY_ADMIN AND is_default = FALSE`（Phase 2 時点で11件、Phase 3 以降 12件）が付与可能な上限。ADMIN は天井に含まれるパーミッションのみを権限グループに追加できる
2. **ADMIN が権限グループを構成**: `permission_groups（target_role = 'DEPUTY_ADMIN', team_id/organization_id = スコープID）` + `permission_group_permissions` で天井内のパーミッションを選択して名前付きグループを作成
3. **ADMIN がユーザーへ割り当て**: `user_permission_groups` で DEPUTY_ADMIN ユーザーと権限グループを紐付け（未割り当て = 実効パーミッション 0）

**MEMBER の 3 層制御**

1. **SYSTEM_ADMIN が天井を設定**: `role_permissions WHERE role_id = MEMBER`（is_default 問わず全6件）が権限グループに含められる上限
2. **ADMIN が権限グループを構成**: `permission_groups（target_role = 'MEMBER', team_id/organization_id = スコープID）` + `permission_group_permissions` で天井内のパーミッションを選択してグループを作成
3. **ADMIN がユーザーへ割り当て**: `user_permission_groups` で対象 MEMBER と権限グループを紐付け
   - 未割り当て → `is_default = TRUE` の権限のみが実効パーミッション（V223 以降の MEMBER は管理権限0件）
   - 1件以上割り当て → グループ内権限の UNION のみが実効パーミッション（管理権限3件を含むかどうかはグループ定義次第）

> **オーバーライドモデル**: グループが1件以上割り当てられると `is_default` は無視され、グループ内権限のみが実効パーミッションとなる。これにより「ADMIN がグループを割り当てるだけでデフォルト権限を含む完全な権限セットを上書き設定できる」設計になっている。権限を絞りたい場合は管理権限3件を含まないグループを割り当てればよく、マイナス計算のロジックが不要。
>
> **`DELETE_OTHERS_CONTENT` の扱い**: DEPUTY_ADMIN / MEMBER 双方の天井に含める。いかなるデフォルト権限グループにも含めない。ADMIN が意図的に付与した場合のみ有効。

**担当スタッフの権限 `SERVE_AS_STAFF`（表示名「担当スタッフになれる」。CMP-261216-1048・V308）**

- カルテ・施術記録の担当者（`staff_user_id`）になれる資格を MEMBER に渡すための権限。新しいロールは作らない。V308 でカタログへ登録し、ADMIN にだけ `is_default=1` で既定付与する。DEPUTY_ADMIN・MEMBER には `role_permissions` 行（天井行を含む）を作らない（MEMBER に行を置くと `team_role_permissions` の上書きで、グループを持たないメンバー全員の `hasPermission` が真になり、担当者の判定とずれるため）。権限グループの作成・更新は `role_permissions` の天井を見ないので、行が無くても MEMBER 向け・DEPUTY_ADMIN 向けのグループに含められる。
- ADMIN 専用（`ADMIN_ONLY_GRANTABLE_PERMISSIONS`）にはしない。DEPUTY_ADMIN も MEMBER 向けグループに含めて割り当てられる（マスター裁定 A）。DEPUTY_ADMIN 向けグループにも含められるが、DEPUTY_ADMIN は権限が無くても担当者になれるので画面で注記する（裁定 B）。組織のグループに含めても担当者の判定では数えない（画面で注記する）。
- **担当者の判定で数えるのは、削除されていないチームの MEMBER 向け（`target_role='MEMBER'`）グループだけ**。判定の正本は `TeamRecipientAccessQuery#findActiveTeamStaff` で、在籍（アーカイブなし・SUPPORTER 行なし）と本人の有効（未削除かつ ACTIVE）も要求する。上の「権限解決ロジック」（実効権限）とは別の判定で、`hasPermission(SERVE_AS_STAFF)` とは一致しない（違いは `docs/security/03_role_authority_model.md`「担当スタッフの権限」）。
- **MEMBER に一致するグループを割り当てると、既定の権限からグループの権限に切り替わる**（上の手順 6c・オーバーライドモデル。規則は変えない）。`SERVE_AS_STAFF` だけのグループを割り当てると、そのメンバーの既定の権限（MANAGE_SCHEDULES・MANAGE_FILES・MANAGE_POSTS と、チームの上書きで ON にした権限）は外れる。既定の権限も要るなら同じグループに含める。権限グループの作成・編集ダイアログは、対象ロールがメンバーのとき常にこの注記を出す。最後のグループを外すと既定に戻り、担当者にはなれなくなる（`ServeAsStaffPermissionIT`）。

### MEMBER 権限グループ設定フロー

チーム・組織の権限グループは、同じパーミッションを保持したまま名前を変更できる。更新時の名前とパーミッション紐付けの差し替えは同じトランザクションで行い、途中で失敗した場合は両方を旧状態へ戻す。他スコープのグループには影響しない。

**例1: MANAGE_ANNOUNCEMENTS を追加しつつ基本権限も維持したい場合**
```
1. ADMIN が MEMBER 用権限グループを作成
   POST /api/v1/teams/{id}/permission-groups  body: { "target_role": "MEMBER", "name": "お知らせ編集担当" }
2. 権限グループにパーミッションを設定（必要な管理権限3件 + MANAGE_ANNOUNCEMENTS を含める）
   PATCH /api/v1/teams/{id}/permission-groups/{groupId}
   body: { "permission_ids": [MANAGE_SCHEDULES, MANAGE_FILES, MANAGE_POSTS, MANAGE_ANNOUNCEMENTS の各 id] }
3. 対象 MEMBER に権限グループを割り当て
   PUT /api/v1/teams/{id}/members/{userId}/permission-groups  body: { "group_ids": [groupId] }
4. 権限解決ロジックがグループ内パーミッション（4件）のみを実効権限として返す
5. audit_logs に TEAM_MEMBER_PERMISSION_GROUP_ASSIGNED を記録
```

**例2: 特定 MEMBER を制限（読み取り専用に近い状態）にしたい場合**
```
1. ADMIN が空（または最小限）の権限グループを作成・割り当て
   POST /api/v1/teams/{id}/permission-groups  body: { "target_role": "MEMBER", "name": "閲覧専用" }
2. パーミッションを設定しない（または最小限のみ）
3. 対象 MEMBER に割り当て → グループ未設定 MEMBER でデフォルト3件が消え実効権限0（または最小限）に
4. audit_logs に TEAM_MEMBER_PERMISSION_GROUP_ASSIGNED を記録
```

---

### 組織階層とカスケード通知

#### 階層構造

`organizations.parent_organization_id`（自己参照 FK）により任意深さの組織ツリーを構成する。上限は `app.org.max-depth` 設定値（デフォルト: 5）で管理する。スキーマを変更することなく設定値の変更だけで深さを調整可能にするための設計。

```
例（全国規模連盟 / depth 0〜4）:
  全国協会（組織 / depth 0）
    └── 関東支部（組織 / depth 1）
          └── 東京都連盟（組織 / depth 2）
                └── 渋谷区支部（組織 / depth 3）
                      └── 渋谷FC（組織 / depth 4）
                            └── 渋谷FCユース（チーム）── 個人メンバー
```

- **循環参照防止**: 親組織設定時にアプリ層で祖先を遡り、自組織が含まれないことを確認する
- **最大深さ**: `app.org.max-depth`（デフォルト: 5）。depth が `max-depth - 1` の組織を親とする組織の作成は 422 エラー。チームは depth に関係なく任意の組織に所属可
- **深度チェック**: 組織作成・`parent_organization_id` 更新時に祖先を遡って depth を計算し、`max-depth` を超える場合は 422（`"組織階層の最大深さを超えています"`）を返す

#### カスケード通知フロー

通知発行時に2つのスコープを独立して指定することで、**プッシュ通知の宛先**と**掲示板への表示範囲**をそれぞれ制御できる。

**① `notification_scope`（プッシュ通知の宛先範囲）**

| 値 | 収集対象 | ユースケース例 |
|----|---------|-------------|
| `ORGANIZATION` | サブツリー内の**組織に直接所属するメンバー**のみ | 学年の代表・管理者に連絡し、クラス内周知は各組織に任せる |
| `TEAM` | サブツリー内の**チームに所属するメンバー**のみ | クラスの全生徒・部員に直接プッシュ送信 |
| `INDIVIDUAL` | 組織直属 ＋ チームメンバー（全員）| 全関係者に一括プッシュ送信 |

**② `announcement_scope`（お知らせ掲示板への表示範囲）**

| 値 | 掲示板への投稿先 | ユースケース例 |
|----|---------------|-------------|
| `SELF` | 送信元組織の掲示板のみ（子には伝搬しない）| 組織内部向けの連絡 |
| `ORGANIZATIONS` | 送信元組織 ＋ サブツリー内の全子組織の掲示板 | 学校→各学年の掲示板に表示（クラスには出さない）|
| `TEAMS` | 送信元組織 ＋ サブツリー内の全組織 ＋ 全チームの掲示板 | 学校→学年→クラス全掲示板に表示 |

```
1. ADMIN（または SEND_SAFETY_CONFIRMATION / MANAGE_ANNOUNCEMENTS 権限を持つ DEPUTY_ADMIN）が
   上位組織から一括通知を発行し、以下を指定:
   - notification_scope（ORGANIZATION / TEAM / INDIVIDUAL）: プッシュ通知の宛先範囲
   - announcement_scope（SELF / ORGANIZATIONS / TEAMS）: お知らせ掲示板への表示範囲
2. WITH RECURSIVE CTE で対象組織のサブツリー（全子組織 ID）を再帰取得
3. [プッシュ通知] notification_scope に応じてメンバーを収集（下記 CTE 参照）
4. [掲示板投稿] announcement_scope に応じて投稿先エンティティリストを収集し、お知らせレコードを作成
   - SELF        → 起点組織のみ
   - ORGANIZATIONS → サブツリー内の全組織
   - TEAMS       → サブツリー内の全組織 ＋ 全チーム
5. 通知サービスに user_id リストを渡して一括プッシュ送信
6. audit_logs に発行組織・notification_scope・announcement_scope・対象メンバー数を記録
```

**MySQL 8.0 WITH RECURSIVE CTE（スコープ別メンバー取得）**

```sql
WITH RECURSIVE org_subtree AS (
  -- ベースケース: 起点組織
  SELECT id, 0 AS depth
  FROM organizations
  WHERE id = :rootOrgId AND deleted_at IS NULL

  UNION ALL

  -- 再帰ケース: 子組織を追加（:maxDepth - 1 まで; app.org.max-depth を Spring 側で bind）
  SELECT o.id, ot.depth + 1
  FROM organizations o
  INNER JOIN org_subtree ot ON o.parent_organization_id = ot.id
  WHERE o.deleted_at IS NULL AND ot.depth < :maxDepth - 1
)

-- scope = ORGANIZATION: 組織直属メンバーのみ（チームメンバーは含めない）
SELECT DISTINCT ur.user_id FROM user_roles ur
WHERE ur.organization_id IN (SELECT id FROM org_subtree);

-- scope = TEAM: 所属チームメンバーのみ（組織直属は含めない）
-- チームと組織の関係は team_org_memberships（status = ACTIVE）で解決する
SELECT DISTINCT ur.user_id FROM user_roles ur
INNER JOIN teams t ON ur.team_id = t.id
INNER JOIN team_org_memberships tom
  ON t.id = tom.team_id AND tom.status = 'ACTIVE'
WHERE tom.organization_id IN (SELECT id FROM org_subtree)
  AND t.deleted_at IS NULL AND t.archived_at IS NULL;

-- scope = INDIVIDUAL: 上記2クエリの UNION（全員）
SELECT DISTINCT ur.user_id FROM user_roles ur
WHERE ur.organization_id IN (SELECT id FROM org_subtree)
UNION
SELECT DISTINCT ur.user_id FROM user_roles ur
INNER JOIN teams t ON ur.team_id = t.id
INNER JOIN team_org_memberships tom
  ON t.id = tom.team_id AND tom.status = 'ACTIVE'
WHERE tom.organization_id IN (SELECT id FROM org_subtree)
  AND t.deleted_at IS NULL AND t.archived_at IS NULL;
```

> **パフォーマンス注意**: 大規模組織（数百チーム・数千メンバー）への同期実行はタイムアウトのリスクあり。通知発行は Spring `@Async` または MQ を使った非同期処理を推奨（詳細は通知機能 feature doc で設計）。

#### お知らせ掲示板への伝搬

`announcement_scope` は**送信時に1度だけ決定**し、お知らせレコードとともに保存する。各組織/チームの掲示板ロード時に、上位組織からの伝搬対象かどうかを動的に判定する（プルモデル）。

**掲示板表示の解決ロジック（お知らせ機能で実装・F03 はスコープ定義のみ規定）**

```
組織/チームの掲示板ロード時:
1. 当該エンティティ自身が発行したお知らせを取得
2. WITH RECURSIVE で祖先組織を上方向に遡り、各祖先のお知らせを取得
3. 各お知らせの announcement_scope に基づき表示可否を判定:
   - SELF        → 発行元エンティティのみに表示（子孫には表示しない）
   - ORGANIZATIONS → 発行元 + 子孫「組織」に表示（チームには表示しない）
   - TEAMS       → 発行元 + 子孫「組織」「チーム」すべてに表示
4. 表示対象のお知らせを発行日時降順でマージして返す
```

**スコープ × 表示先エンティティの対応表**

| announcement_scope | 発行元組織 | 子組織 | 子チーム |
|-------------------|:---:|:---:|:---:|
| `SELF` | ✓ | - | - |
| `ORGANIZATIONS` | ✓ | ✓ | - |
| `TEAMS` | ✓ | ✓ | ✓ |

> `announcement_scope` は通知発行後に変更不可とする（変更すると掲示板の表示/非表示が事後に変わり、ユーザーの混乱を招くため）。

#### `hierarchy_visibility` による上位組織閲覧制御

子組織・チームのメンバーが上位組織を参照する場合（`GET /api/v1/organizations/{id}`）、上位組織の `hierarchy_visibility` に従って返却内容を制限する。

| hierarchy_visibility | 返却内容（リクエスト者が子孫メンバーの場合）|
|---------------------|------------------------------------------|
| `NONE` | 404（組織の存在自体を露出しない）|
| `BASIC` | `id` / `name` / `description` / `icon_url` のみ |
| `FULL` | `visibility` 設定に従った通常レスポンス |

- 組織に**直接所属**しているメンバー（`user_roles.organization_id = 対象組織`）には `hierarchy_visibility` は影響しない
- 外部ユーザー（どの子孫にも所属していない）には `visibility` による通常制御を適用

```
閲覧制御判定フロー:
1. GET /api/v1/organizations/{targetOrgId} を受付
2. リクエスト者が targetOrgId に直接所属（user_roles に当該組織エントリあり）
   → visibility に従い通常レスポンス
3. リクエスト者が targetOrgId の子孫（子組織または子チーム）のメンバー:
   a. hierarchy_visibility = NONE  → 404
   b. hierarchy_visibility = BASIC → id / name / description / icon_url のみ返却
   c. hierarchy_visibility = FULL  → visibility に従い通常レスポンス
4. いずれにも該当しない外部ユーザー → visibility による通常制御
```

---

### アーカイブのスコープ独立性

組織のアーカイブ（手動・自動）は、加盟チームのアーカイブ状態・個人加入用の招待（`invite_tokens`）・既存在籍に影響しない。組織にのみ加盟するチームも、複数組織に加盟するチームも同じである。チームは自身の手動操作または自動アーカイブ判定条件によってのみアーカイブされる。組織のアーカイブを理由としたチームの連動アーカイブ・招待失効・在籍削除は行わない。

組織自身の個人招待は組織のアーカイブで全失効し、解除しても復元しない。既存の組織・チーム在籍と ACTIVE 加盟は維持する。F01.2.1 §4.5 の PENDING 加盟申請・招待の取消は個人加入用招待とは別契約であり、この非連動規定では変更しない。

### 自動アーカイブバッチ（チーム）

**スケジュール**: 毎月1日 03:00 JST（Spring `@Scheduled(cron = "0 0 3 1 * *")`）

**アーカイブ判定条件**: チームに所属する全メンバー（任意ロール・`user_roles.team_id = 対象チームID`）の最終ログイン日時（`users.last_login_at`）のうち最大値が 12ヶ月以上前である場合にアーカイブ対象とする。

> - `users.last_login_at` は F02 スコープのカラム。本バッチは F02 テーブルをクロスフィーチャーで参照する
> - `last_login_at` が NULL のユーザー（ログイン記録なし）は `COALESCE(last_login_at, '1970-01-01')` で処理し、未ログインユーザーを最も古い日時として扱う
> - SUPPORTER / GUEST を含む全ロールのメンバーを対象とする（「アクティブな関係者」の基準を広く取る）

**バッチ SQL**（概略）:
```sql
UPDATE teams t
SET archived_at = NOW()
WHERE t.archived_at IS NULL
  AND t.deleted_at IS NULL
  AND (
    SELECT COALESCE(MAX(u.last_login_at), '1970-01-01')
    FROM user_roles ur
    JOIN users u ON u.id = ur.user_id
    WHERE ur.team_id = t.id
  ) < DATE_SUB(NOW(), INTERVAL 12 MONTH);
```

**バッチフロー**:
```
1. 上記 SQL で対象チームを一括 UPDATE（archived_at = NOW()）
2. 対象team自身の閉鎖世代を親休止と同じTXで進め、commit後に「個人招待の閉鎖世代契約」のstrict旧世代失効を行う
3. audit_logs に TEAM_ARCHIVED（reason: AUTO_INACTIVE）を件数分 INSERT
4. バッチ実行ログにアーカイブ件数を記録
```

> バッチの排他制御は ShedLock 等の分散ロックライブラリで保証する（複数インスタンス構成での二重実行を防止）

---

### 自動アーカイブバッチ（組織）

**スケジュール**: チームバッチと同一（毎月1日 03:00 JST）。チームバッチの完了後に実行する。

**アーカイブ判定条件**: 以下の**すべて**を満たす組織をアーカイブ対象とする。

| # | 条件 |
|---|------|
| C1 | 組織に**直接所属する全メンバー**（`user_roles.organization_id = 対象組織ID`）の最終ログイン最大値が 12ヶ月以上前 |
| C2 | 組織に **ACTIVE 所属する全チーム**（`team_org_memberships.status = 'ACTIVE'`）の**全メンバー**の最終ログイン最大値が 12ヶ月以上前 |
| C3 | 当該組織に関連する**有効な支払い**（`member_payments.valid_until >= CURDATE()` または `valid_until IS NULL`）が存在しない（F04 クロスフィーチャー参照）|

> - C1・C2 の `last_login_at` NULL 処理は `COALESCE(last_login_at, '1970-01-01')` で統一
> - 子組織（`parent_organization_id` で連なる下位組織）はカスケード対象外。子組織は独自の条件でバッチ判定される
> - `member_payments` は F04 スコープ。F04 設計完了まで C3 はバッチに組み込まず、C1・C2 のみで先行実装可

**バッチ SQL**（概略）:
```sql
-- Step 1: 対象組織 ID リストを取得
SELECT o.id FROM organizations o
WHERE o.archived_at IS NULL
  AND o.deleted_at IS NULL
  -- C1: 直接所属メンバー全員が 12ヶ月超ログインなし
  AND NOT EXISTS (
    SELECT 1 FROM user_roles ur
    JOIN users u ON u.id = ur.user_id
    WHERE ur.organization_id = o.id
      AND COALESCE(u.last_login_at, '1970-01-01') >= DATE_SUB(NOW(), INTERVAL 12 MONTH)
  )
  -- C2: ACTIVE 所属チームの全メンバーも 12ヶ月超ログインなし
  AND NOT EXISTS (
    SELECT 1 FROM user_roles ur
    JOIN users u ON u.id = ur.user_id
    JOIN team_org_memberships tom
      ON tom.team_id = ur.team_id AND tom.status = 'ACTIVE'
    WHERE tom.organization_id = o.id
      AND COALESCE(u.last_login_at, '1970-01-01') >= DATE_SUB(NOW(), INTERVAL 12 MONTH)
  )
  -- C3: 有効な支払いなし（F04 確定後に追加）
  -- AND NOT EXISTS (
  --   SELECT 1 FROM member_payments mp
  --   JOIN payment_items pi ON pi.id = mp.payment_item_id
  --   WHERE pi.organization_id = o.id
  --     AND mp.status = 'PAID'
  --     AND (mp.valid_until IS NULL OR mp.valid_until >= CURDATE())
  -- )
;
```

**バッチフロー**:
```
1. 上記 SQL で対象組織 ID リストを取得
2. organizations.archived_at = NOW() を一括 UPDATE
3. 対象組織自身の閉鎖世代を親休止と同じTXで進め、commit後に「個人招待の閉鎖世代契約」のstrict旧世代失効を行う
4. 加盟チームの archived_at・個人招待・既存在籍は変更しない
5. audit_logs に ORGANIZATION_ARCHIVED（reason: AUTO_INACTIVE）を件数分 INSERT
6. バッチ実行ログに組織のアーカイブ件数を記録
```

---

### 手動アーカイブフロー

**チームの場合:**
```
1. PATCH /api/v1/teams/{slug}/archive を受付
2. 対象チームの ADMIN / DEPUTY_ADMIN 割当チェック → それ以外は 403
3. archived_at IS NOT NULL → すでにアーカイブ済み → 422
4. teams.archived_at = NOW() で UPDATE
5. team自身の閉鎖世代を親休止と同じTXで進め、commit後に「個人招待の閉鎖世代契約」のstrict旧世代失効を行う
6. audit_logs に TEAM_ARCHIVED（reason: MANUAL）を記録
7. 200 OK を返す
```

**組織の場合（加盟チームへ非連動）:**
```
1. PATCH /api/v1/organizations/{id}/archive を受付
2. ADMIN 権限チェック → ADMIN 未満は 403
3. archived_at IS NOT NULL → すでにアーカイブ済み → 422
4. organizations.archived_at = NOW() で UPDATE
5. 組織自身の閉鎖世代を親休止と同じTXで進め、commit後に「個人招待の閉鎖世代契約」のstrict旧世代失効を行う
6. 加盟チームの archived_at・個人招待・既存在籍は変更しない
7. audit_logs に ORGANIZATION_ARCHIVED（reason: MANUAL）を記録
8. 204 No Content を返す
```

---

### チーム画面の操作導線（CMP-261011-0035）

- チームヘッダーのアーカイブ操作は、デスクトップのボタンとモバイルの「その他」メニューから開く。確認を承諾するまで PATCH は送らない。
- 操作可否は `GET /api/v1/me/teams` の `canManageArchive` を使う。これは生存・ACTIVE な本人の対象チーム ADMIN / DEPUTY_ADMIN 割当から求める。SYSTEM_ADMIN 単独は false、同時に対象チームの ADMIN / DEPUTY_ADMIN を持つ本人は true。表示用 `role=SYSTEM_ADMIN` とは独立している。既に取得した本人のチーム割当を使い、ロールマスタと利用者状態は一覧全体で一括解決する。
- アーカイブで PENDING の加盟申請・招待は取り消すが、ACTIVE の加盟は維持する（F01.2.1 §4.5）。通常の管理者はアーカイブ済み詳細を取得できないため、成功後は `/teams` へ移動する。
- `/teams` の「アーカイブ済みチームを表示」は `GET /api/v1/me/teams?includeArchived=true` の `isArchived=true` の行を表示する。操作可否が true の行から解除を確認し、既存 `PATCH /api/v1/teams/{slug}/unarchive`（対象チームの ADMIN / DEPUTY_ADMIN、200 OK）を実行する。成功後に正規一覧を再取得する。取り消した PENDING と失効済み招待リンクは解除しても復元しない。
- 更新直前にも本人の正規一覧で状態と操作権限を確認する。二重送信、確認中のチーム切替・権限剥奪を防ぎ、取得・更新失敗は明示エラーとして表示する。

### アーカイブ解除フロー（チーム / 組織共通）

```
1. PATCH /api/v1/teams/{id}/unarchive（または /organizations/{id}/unarchive）を受付
2. ADMIN 権限チェック → ADMIN 未満は 403
3. archived_at IS NULL → アーカイブ状態でない → 422
4. archived_at = NULL で UPDATE
5. audit_logs に TEAM_UNARCHIVED（または ORGANIZATION_UNARCHIVED）を記録
6. 204 No Content を返す
```

> - アーカイブ解除後、招待トークンは自動復元しない（アーカイブ時に失効済み）。ADMIN が必要に応じて新規トークンを発行すること
> - アーカイブ解除後、書き込み制限は即時解除される

---

### アーカイブ状態における書き込み制限

アーカイブ済みチーム / 組織（`archived_at IS NOT NULL`）に対する以下の書き込み操作は、Service 層の入り口で `archived_at` を確認し 422（`"TEAM_ARCHIVED"` / `"ORGANIZATION_ARCHIVED"`）を返してブロックする。

**F03 スコープでのブロック対象操作:**

| 操作 | 対象エンドポイント |
|------|-----------------|
| チーム情報更新 | `PATCH /teams/{id}` |
| メンバーロール変更 | `PATCH /teams/{id}/members/{userId}/role` |
| 権限グループ割り当て | `PUT /teams/{id}/members/{userId}/permission-groups` |
| 招待トークン新規発行 | `POST /teams/{id}/invite-tokens` |
| 招待 URL 参加 | `POST /invite/{token}/join`（招待先チーム / 組織がアーカイブ済みの場合）|
| SUPPORTER 自己登録 | `POST /teams/{id}/follow` |
| 組織からのチーム招待送信 | `POST /organizations/{id}/team-invites`（招待先チームがアーカイブ済みの場合）|
| チームへの組織招待承認 | `POST /teams/{id}/org-invites/{id}/accept`（承認するチームがアーカイブ済みの場合）|
| 組織情報更新 | `PATCH /organizations/{id}` |
| 組織メンバーロール変更 | `PATCH /organizations/{id}/members/{userId}/role` |
| 組織権限グループ割り当て | `PUT /organizations/{id}/members/{userId}/permission-groups` |
| 組織招待トークン新規発行 | `POST /organizations/{id}/invite-tokens` |
| 組織 SUPPORTER 自己登録 | `POST /organizations/{id}/follow` |
| 組織権限グループ作成 | `POST /organizations/{id}/permission-groups` |
| 組織権限グループ更新 | `PATCH /organizations/{id}/permission-groups/{groupId}` |

**アーカイブ中も許可する操作（読み取り・クリーンアップ系）:**

| 操作 | 理由 |
|------|------|
| 全 GET 操作 | 読み取り専用のため影響なし |
| `DELETE /teams/{id}` | 論理削除は引き続き可（アーカイブ済みチームも削除可能）|
| `DELETE /teams/{id}/members/{userId}` | ADMIN によるクリーンアップ目的 |
| `DELETE /teams/{id}/me` | メンバー自身の離脱意思は尊重する |
| `DELETE /teams/{id}/follow` | フォロー解除は常に許可 |
| `PATCH /teams/{id}/unarchive` | 解除操作自体はアーカイブ中に呼ばれるべき |
| `DELETE /teams/{id}/invite-tokens/{id}` | 残存トークンの手動失効は許可 |
| `DELETE /organizations/{id}` | 論理削除は引き続き可（アーカイブ済み組織も削除可能）|
| `DELETE /organizations/{id}/members/{userId}` | ADMIN によるクリーンアップ目的 |
| `DELETE /organizations/{id}/me` | メンバー自身の離脱意思は尊重する |
| `DELETE /organizations/{id}/follow` | 組織フォロー解除は常に許可 |
| `PATCH /organizations/{id}/unarchive` | 解除操作自体はアーカイブ中に呼ばれるべき |
| `DELETE /organizations/{id}/invite-tokens/{id}` | 残存トークンの手動失効は許可 |
| ブロック操作（`/teams/{id}/blocks`・`/organizations/{id}/blocks` 系）| ADMIN によるアカウント管理目的 |

> F04（支払い）・F05（スケジュール）等の他フィーチャーの書き込み操作も同様にアーカイブチェックが必要。各フィーチャードキュメントで `archived_at IS NOT NULL` の場合に 422 を返すよう明記すること


---

### 非公開化フロー（CMP-261124-0159・2026-11-25 マスター裁定 MC-261125-0010）

> **ステータス**: 🟢 設計完了。API 契約は [02_api_design.md](02_api_design.md)「CMP-261124-0159」節、閲覧上限は [F00 §20](../F00_content_visibility_resolver.md)。

**不変条件**: `teams.visibility = MEMBERS_AND_ABOVE` のチームには、在籍中のサポーター（`memberships.role_kind='SUPPORTER' AND left_at IS NULL`）と GUEST（`user_roles` の GUEST 行）が 0 件。PENDING のサポーター申請と有効な SUPPORTER 招待トークンも 0 件。

#### 状態遷移

| 現在 → 変更後 | 確認 | 後始末 |
|---|---|---|
| 公開側（PUBLIC / GUESTS_AND_ABOVE / SUPPORTERS_AND_ABOVE）→ `MEMBERS_AND_ABOVE` | `confirmSupporterRemoval=true` 必須（人数 0 でも） | サポーター・ゲストを外す／通知／PENDING 申請を却下／SUPPORTER 招待トークンを無効化 |
| `MEMBERS_AND_ABOVE` → `MEMBERS_AND_ABOVE`（他項目だけの更新） | 不要 | なし |
| `MEMBERS_AND_ABOVE` → 公開側 | 不要 | なし（外した人・却下した申請・無効化したトークンは戻さない） |
| 公開側 → 公開側 | 不要 | なし（従来どおり） |

#### 手順（チームドメインの `TeamVisibilityTransitionFacade`）

1. 認可（`PATCH /teams/{slug}` と同じ）。
2. `SELECT ... FROM teams WHERE id = ? FOR UPDATE` でチーム行を排他ロックし、`version` を照合する（不一致は既存の楽観ロック競合 409）。**ロック順の規則（2026-11-25 第 2 版で改訂・PR-E で確定。2026-12-02 追記: サポーター承認・一括承認・自己登録の入口は、チーム行より前に申請者の `users` 行をロックする（`users` → `teams` → 申請・在籍）。招待承諾の `MembershipGrantService#grantRole` が `users` 行を先に取るため、承認側が `teams` の共有ロックを持ったまま `users` 行を待つと、非公開化の排他ロック要求を挟んで循環する。一括承認は対象ユーザーを ID 昇順で全員ロックしてからチーム行を取る）: 各トランザクションで、非公開化のトランザクションも取る行（memberships・user_roles・invite_tokens・supporter_applications・shared_file_links・signage_access_tokens）より前に `teams` 行をロックする。** 非公開化のトランザクションが取らない行（users・invite_token_claims）の後でよい（精査 M-3。非公開化と同じ行を逆順で取る経路を作らないことでデッドロックを起こさない）。非公開化のトランザクション自身は `teams` 行を最初に取る。
3. 遷移が「公開側 → MEMBERS_AND_ABOVE」で `confirmSupporterRemoval` が true でなければ 409 `TEAM_074`（何も変えずにロールバック）。
4. `teams.visibility` を更新する。
5. **同一トランザクション内**で、次を集合演算で行う（行単位のループ問い合わせをしない）。
   - membership ドメイン `MembershipService`: 当該チームの在籍サポーター全員の `left_at = 現在時刻`・`leave_reason = 'REMOVED'` を一括 UPDATE し、対象 user_id を返す。**イベントは人数に比例させず一括イベント `MembershipsBulkEndedEvent(scopeType=TEAM, scopeId, userIds, reason=MEMBERS_ONLY_TRANSITION)` を 1 件発行する**（精査 M-4）。既存の `MembershipChangedEvent` の後始末リスナー（チャンネルメンバー・権限キャッシュ・サポーター数キャッシュの無効化 CMP-261004-1942 等）は、一括イベントを受けるアダプタ（AFTER_COMMIT・非同期・1000 人単位）から同じ処理を呼ぶ。同期で人数分のイベントを発行しない。
   - role ドメイン `RoleService`: 当該チームの GUEST 行を一括 DELETE（最後の ADMIN 保護の対象外。GUEST のみ）。GUEST は在籍を持たないため `MembershipChangedEvent` は発行せず、チーム単位の権限キャッシュ無効化を 1 回だけ行う。
   - filesharing ドメイン `SharedFileLinkService`: 当該チームのフォルダにあるファイルの共有リンクを一括で `is_active = FALSE` にする（F00 §20.5.3。精査 S-2）。
   - signage ドメイン `SignageAccessTokenService`: 当該チームのサイネージ画面（`signage_screens.scope_type = 'TEAM'`）のアクセストークンを一括で `is_active = FALSE` にする（期限なしトークンを含む。F00 §20.5.3）。
   - コミット直後（同期・AFTER_COMMIT の最初）に、WebSocket の**対象チームに帰属する全 destination の全購読者**（外した人だけでなく、匿名・部外者を含む）を再認可し、不合格の購読を解除する（F00 §20.5.5）。切断が終わるまでの配信は送出側のガードで止まるため、後始末の遅れで本文が届くことはない。
   - supporter ドメイン `SupporterService`: `supporter_applications` の当該チーム PENDING を一括で REJECTED にする。
   - role ドメイン `InviteService`: 当該チームの SUPPORTER ロールで `revoked_at IS NULL` のトークンに `revoked_at = 現在時刻` を一括設定する（MEMBER ロールのトークンは触らない）。
6. 通知: `TeamMembersOnlyTransitionedEvent`（外した user_id 一覧・ゲスト user_id 一覧・チーム ID）を `@TransactionalEventListener(phase = AFTER_COMMIT)` で notification ドメインが受け、外した各人に 1 通ずつ通知（BE メッセージ `notification.team.membersOnlyRemoved.*`、受信者本人のスコープで保存）を非同期で作る。chat ドメインも同じイベントで、外した利用者のチーム系チャンネルの既存 WebSocket 購読を切る（F00 §20.5.5）。ロールバック時は通知しない。1000 件単位で分割投入する。
7. 応答に実数（`visibilityTransition`）を返す。

**@Transactional の越境（理由の明記）**: 手順 4〜5 はチーム・membership・role・supporter の 4 ドメインにまたがるが、「非公開チームにサポーター・ゲストが在籍しない」不変条件をコミットの時点で成立させるため、1 トランザクションに閉じる（`domain_db_design_principles.md` 原則 5 の例外。Facade のクラス Javadoc と該当メソッドに理由コメントを書く）。各ドメインには公開 Service メソッド経由でのみ触れ、他ドメインの Repository を直接使わない。通知は可用性のため AFTER_COMMIT のイベントに分離する（通知が失敗しても後始末は確定済み・中身の閲覧は F00 §20 の上限で既に拒否される）。

**並行・二重実行**:
- 入口側（下の「入口の関所」を通る全経路）は、在籍・ロール・招待・申請の行を作る（変える）同じトランザクションで、手順 2 のロック順の規則に従い、非公開化も取る行より前に `SELECT visibility FROM teams WHERE id = ? FOR SHARE`（共通部品 `MembersOnlyTeamEntryGuard`）でチーム行を共有ロックしてから公開範囲を判定する。非公開化の排他ロック（手順 2）と直列化され、「非公開化の直後に古い判定で在籍が作られる」競合を起こさない。
- 招待承諾は同期 Saga（claim TX と grant TX が別コミット。`InviteAcceptanceFacade`）なので、判定は grant TX（user 行 → claim 行のロックの後・在籍付与の前）で行う。claim TX はチーム行をロックしない。拒否は既存の補償に乗せる（「招待参加フロー」手順 7a。旧記載「招待承諾は claims 行のロックより前」は Saga の取得順 user → claim と衝突していたため、第 2 版 §0 #1 の裁定で改めた）。
- 同じ `version` での二重送信は 2 回目が楽観ロック競合で 409 になり、後始末・通知は 1 回だけ。
- 後始末の各 UPDATE は「在籍中」「PENDING」「未失効」を条件に持つため、再実行しても追加の変更は起きない（冪等）。

**ドメイン境界**: 新しいクロスドメイン FK は作らない。

**実装（PR-T）**: 入口は team ドメインの `TeamVisibilityTransitionFacade#updateTeam`（`PATCH /teams/{slug}` の全更新が通る。公開範囲を変える要求だけ `version` を照合）と `#preview`（事前問い合わせ。トランザクションを開かない）。手順 5 の各ドメイン側は、各ドメインの Repository だけを使う `MembersOnlyTransitionMembershipService`（在籍の一括終了・現役役職の一括離任・`MembershipsBulkEndedEvent` 1 件）・`MembersOnlyTransitionRoleService`（GUEST の一括削除・外した利用者のパーミッショングループ割当の削除（1,000 人単位で 1 文）・SUPPORTER 招待トークンの一括失効・認可キャッシュ世代を 1 回）・`MembersOnlyTransitionSupporterService`（PENDING の一括却下）と、PR-P の `SharedFileLinkService#deactivateLinksForTeam`・`SignageAccessTokenService#deactivateTokensForTeam`。一括退出の後始末は `MembershipsBulkEndedEventAdapter`（AFTER_COMMIT・非同期・1,000 人単位のトランザクションで、1 件ずつの退出と同じ `MembershipChangedEvent`（REMOVED）・`MembershipEndedEvent` を一括退出の再発行である印つきで既存リスナーへ渡す。非同期（event-pool）の購読側〔頑張り記録の共有の失効・会費の受益者適格の見直し〕は人数分のタスクで待ち行列（5 ワーカー・待ち 100）を溢れさせないよう `MembershipsBulkEndedEvent` を 1 件のタスクとして処理し、再発行分は見送る。退出から後始末までに同じスコープへ再加入した利用者は `FOR SHARE` で判定して利用者単位の後始末から外し、`MembershipEndedEvent` は終了時刻 `endedAt` つきで常に渡す。購読側のうち、期間に依らない今の状態の後始末〔マイスコープフォルダ・Google カレンダー連携〕は自分の後始末と同じ tx で共通の門により今の在籍を確かめて再加入済みなら何もしない。終えた加入期間に由来するものの後始末〔確認通知の受信者行・ベルの行、行事／予定の代理〕は `endedAt` 以前に届いた／作られたものだけを対象にし、再加入しても脱退前の分は必ず失効させ、再加入後の分は残す）。GUEST / SUPPORTER からのロール変更（昇格）とチームの除名・自主退会も、ロール行・在籍行を変える前にチーム行を `FOR SHARE` で取り、非公開化と直列化する（逆順のロックによる循環待ちを作らない）。Google カレンダー連携の無効化は同期設定の行をロックしてから今の在籍を確かめる（再加入後の有効化を上書きしない）。匿名化済み（user_id NULL）の在籍サポーター行も終了の対象に含め、利用者 ID が要る通知・イベントからだけ除く。チャンネルへのメンバー追加も在籍行を利用者 ID の昇順でロックする。チャンネル作成は、在籍で作れる種別の作成者も指定メンバーと 1 つの集合にまとめ、利用者 ID の昇順で在籍行をロックして再確認する。GUEST の割当は在籍（`role_kind=MEMBER`。`RoleService#changeRole` / `#assignRole` の `joinMembershipForRoleGrant`）を伴うことがあるため、GUEST の割当を持つ利用者の在籍もサポーターと一緒に終える（チームでのロールは 1 人 1 つなので、正式メンバーの在籍を外すことはない）。遅れて届くと再加入・再招待と取り違える同期の後始末（認可キャッシュ世代 1 回・外した人のチーム系チャンネル参加行の削除〔`MembersOnlyTransitionChatService`〕・`teams.member_count` の再集計〔既存の夜次集計と同じ条件。`TeamMemberCountListener` も ±1 をやめチーム行のロック下で再集計するので反映の順序に依らず収束〕）は退出と同じトランザクションで確定し、再発行する `MembershipChangedEvent` に `appliedInIssuingTransaction` を立てて購読側（認可キャッシュ・チャット・在籍数のリスナー）に重ねて処理させない。`TeamMembersOnlyTransitionedEvent` は外した人が 0 人でも遷移ごとに必ず 1 件発行する（WebSocket の既存購読の再認可の契機。PR-WS）。`PATCH` の応答の `metadata.version` は flush 後の確定した版を返す。通知は notification ドメインの `TeamMembersOnlyTransitionNotificationListener`（通知種別 `TEAM_MEMBERS_ONLY_REMOVED`・`PERSONAL` スコープ・遷移先 `/teams/{slug}`・1,000 件単位のバルク INSERT。失敗は ERROR ログとメトリクス `mannschaft.team.members_only_transition.notification.failures`）。越境トランザクションは D-3T（`CrossDomainTransactionalTransitiveArchTest`）に入口と到達してよい Repository を列挙した監査済み例外として登録する（入口全体の免除ではない）。

#### 入口の関所（精査 S-5）

非公開チームへの SUPPORTER 在籍・GUEST 付与を作れる最下層を関所とし、そこで一律に判定する。個々の入口（下表）は関所を通るだけで、判定を重複実装しない。

| 関所 | 判定 |
|---|---|
| `MembershipService#join` / 在籍の `role_kind` 変更（SUPPORTER を作る・MEMBER→SUPPORTER へ変える） | scope=TEAM かつチームが非公開なら 403 `TEAM_073`（チーム行を FOR SHARE で先に読む） |
| `RoleService#assignRole` / `#changeRole`（GUEST・SUPPORTER の付与・降格） | 同上。`#changeRole` は在籍の区分も変更先ロールにそろえる（MEMBER→SUPPORTER は在籍の付け替え、→GUEST は在籍の終了。PR-RC。上記「ロール変更フロー」7a） |
| `archived_membership_grants` の復元 | 非公開チームへの SUPPORTER / GUEST 行は復元対象から外す（例外にしない）。**2026-11-27 時点で復元処理（F14.3 §9.4）は未実装**（退避表と Entity だけがある）。復元を実装する PR が本規則と AC-0159-49 を同時に満たすこと |

- ArchUnit `MembersOnlyTeamEntryChokePointTest`（F00 §20.6）で、関所以外から `memberships` の SUPPORTER 在籍・`user_roles` の GUEST 行を作れないことを固定する（入口の網羅の番人）。実装（PR-E）: `MembershipEntity` を組み立てられるのは `MembershipService#join` だけ、`UserRoleEntity` を組み立てられるのは関所（`RoleService#assignRole` / `#changeRole`）と理由付きの許可リスト（ADMIN / MEMBER 固定の付与・招待ポリシーで GUEST を作れない付与）だけ、関所と入口表の全経路が判定部品 `MembersOnlyTeamEntryGuard` を呼ぶこと、を固定し、迂回する見本で赤になることを自己検査する。
- 番人と `MembersOnlyTeamSupporterInvariantIT` を条件に、中身を返さない書き込み経路は不変条件に依拠する（F00 §20.5.1）。

#### サポーター入口の拒否（非公開チーム）

| 入口 | 実装位置 | 判定 |
|---|---|---|
| SUPPORTER 招待トークンの発行 | `InviteService`・`InviteRolePolicy` | 権限判定の後、チームが非公開なら 403 `TEAM_073` |
| SUPPORTER 招待の承諾（共有・個人・保留承認） | `InviteAcceptanceFacade`・`PendingInviteService` | チーム行を FOR SHARE で読み、非公開なら 403 `TEAM_073`（保留承認は `UNAVAILABLE`）。claims・`used_count` を変えない |
| サポーター申請の承認・一括承認 | `SupporterService#approve` / `bulkApprove` | チーム行を FOR SHARE で読み、非公開なら 403 `TEAM_073`。一括は全体を拒否 |
| フォロー（自己申請） | `TeamController` → `assertCanView(TEAM)` | 既存どおり（変更なし） |
| ロール変更・割当（GUEST・SUPPORTER への付与・降格） | `RoleService#assignRole` / `#changeRole`（関所） | 403 `TEAM_073`（`#changeRole` の SUPPORTER への変更は、先行リリースの閉鎖中なら先に 403 `FEATURE_GATE_001`。上記「ロール変更フロー」7b） |
| 参加申請の承認・組織経由の付与 | `JoinRequestService` ほか（関所を通る） | 403 `TEAM_073` |
| アーカイブ復元 | `archived_membership_grants` の復元（関所） | SUPPORTER / GUEST 行を除外して復元 |
| `TeamService#followTeam` | 死蔵 | 撤去（PR-E で削除済み） |
| 再招待の仮発行・有効化（CMP-261107-1833） | `MembershipInviteTokenIssuer#stageForReissue` / `#activateStaged` | SUPPORTER の再招待は 403 `TEAM_073`（仮発行の後に非公開化された場合は有効にしない） |

組織スコープの入口（組織の PRIVATE）は今回変えない（F00 §20.10 K-1）。

#### 受け入れ条件（E: 入口）

- **AC-0159-40**: 非公開チームで ADMIN が SUPPORTER の招待トークンを発行すると 403 `TEAM_073`、トークン行は作られない。MEMBER の招待トークンは 201。公開チームでは SUPPORTER も 201（回帰）。招待権限のない MEMBER・サポーター・部外者・他チームの ADMIN には `TEAM_073` ではなく従来の拒否が返る。
- **AC-0159-41**: 公開時に発行された有効な SUPPORTER トークン（フィクスチャで `revoked_at` を NULL のまま残したもの）で、非公開チームに `POST /invite/{token}/join` すると 403 `TEAM_073`、在籍・claims・`used_count` は不変。保留承認 `/me/pending-invite/accept` は `UNAVAILABLE` で在籍を作らない。
- **AC-0159-42**: 非公開チームの PENDING 申請（フィクスチャ）を ADMIN が承認すると 403 `TEAM_073`、申請は PENDING のまま・在籍は作られない。
- **AC-0159-43**: 一括承認に 3 件を渡すと 403 `TEAM_073` で 1 件も承認されない。
- **AC-0159-44**: 非公開チームへのフォローは従来どおり 403 `VISIBILITY_001`（回帰）。
- **AC-0159-45**: 申請承認と非公開化を同時に実行（2 スレッド・CountDownLatch、各 20 回）しても、両方が終わった時点で非公開チームの在籍サポーターは 0（どちらの順でも）。招待承諾（claims 行のロックを伴う）と非公開化でも同様で、**デッドロック（MySQL 1213）が 1 回も起きない**。
- **AC-0159-46**: 公開チームでは招待発行・承諾・申請承認・一括承認・フォローの結果が本戦役前と同一（回帰）。
- **AC-0159-47**: `TeamService#followTeam` がコードから消えている（コンパイル・ArchUnit）。
- **AC-0159-48**: 非公開チームで ADMIN が `PATCH /teams/{slug}/members/{userId}/role` で MEMBER を SUPPORTER へ降格・非所属者に GUEST を付与すると 403 `TEAM_073`、在籍・`user_roles` は不変。ADMIN / DEPUTY_ADMIN / MEMBER 間の変更は 200。参加申請の承認・組織経由の付与で SUPPORTER を作る経路も 403 `TEAM_073`。`MembersOnlyTeamEntryChokePointTest` が緑で、関所を迂回する呼び出しを足すと赤になる。
- **AC-0159-91**: 非公開チームの SUPPORTER トークンを承諾すると、grant TX（claim ロック後・在籍付与前）で 403 `TEAM_073` となり、既存の補償で claim が戻り（付与印なし）`used_count` が承諾前の値に復元され、在籍・`user_roles` は作られない。`InviteAcceptanceBoundaryArchTest`（Facade 非 TX 契約）が緑。claim TX は teams をロックしない（取得順を SQL 記録で検証）。
- **AC-0159-49**: 非公開チームの `archived_membership_grants`（MEMBER 1・SUPPORTER 1・GUEST 1）を復元すると MEMBER だけが戻り、SUPPORTER・GUEST は戻らず、除外件数 2 が応答・監査ログに残る。公開チームでは 3 件とも戻る（回帰）。

#### 受け入れ条件（T: 非公開化）

- **AC-0159-50**: 事前問い合わせ `visibility=MEMBERS_AND_ABOVE` を公開チームの ADMIN が呼ぶと 200、サポーター 3・ゲスト 1・PENDING 2・SUPPORTER トークン 1（MEMBER トークン 1 は数えない）のフィクスチャで各人数が一致し `requiresConfirmation=true`。サポーター 0 人でも `requiresConfirmation=true`・各 0。既に非公開・または公開側を指定したときは `requiresConfirmation=false`・各 0。副作用が無い（呼ぶ前後で DB 不変）。
- **AC-0159-51**: 事前問い合わせを MEMBER・サポーター・部外者・他チームの ADMIN が呼ぶと `PATCH` の拒否と同一応答。不在 slug は 404 `TEAM_001`。不正な `visibility` は 400 `COMMON_001`。
- **AC-0159-52**: `confirmSupporterRemoval` 無し・false で公開→非公開の `PATCH` は 409 `TEAM_074`、公開範囲・在籍・申請・トークン・他の更新項目すべて不変。
- **AC-0159-53**: `confirmSupporterRemoval=true` なら 200。公開範囲が `MEMBERS_AND_ABOVE`、サポーター全員が `left_at` 設定・`leave_reason='REMOVED'`、ゲスト行が削除、PENDING は REJECTED、SUPPORTER トークンは `revoked_at` 設定、MEMBER トークン・MEMBER/ADMIN の在籍は不変。そのチームのサイネージのアクセストークン（期限なしを含む）が `is_active = FALSE`。そのチームのファイルの共有リンクが `is_active = FALSE`（他チームのリンクは不変）。`supporterEnabled` の値は不変。`MembershipsBulkEndedEvent` は 1 件だけ発行される（サポーター 3 人でも 3 件にならない）。`visibilityTransition` の各数が実数と一致。
- **AC-0159-54**: コミット後、外したサポーター・ゲストの各人に通知が 1 通ずつ届く（ほかの人には届かない）。後始末の途中で例外を起こすと全体がロールバックされ（公開範囲も元のまま）、通知は 0 通（**AC-0159-55**）。
- **AC-0159-56**: 同じ `version` で 2 回送ると 2 回目は 409、通知は 1 人 1 通のまま。
- **AC-0159-57**: 非公開チームの名前だけを更新しても確認不要・後始末なし。
- **AC-0159-58**: 非公開→公開に戻しても確認不要、外した人・却下した申請・無効化したトークンは戻らない。
- **AC-0159-59**: 事前問い合わせの後にサポーターが 1 人増えてから了承しても、その人も外れ、`visibilityTransition.removedSupporters` は増えた後の実数。
- **AC-0159-60**: `/teams/{slug}/info` で ADMIN・DEPUTY_ADMIN・SYSTEM_ADMIN と ADMIN の兼任者・SYSTEM_ADMIN と DEPUTY_ADMIN の兼任者には `team-visibility-select` と `team-visibility-save` が出て、MEMBER・サポーター・チームのロール割当の無い SYSTEM_ADMIN には出ない（5 区分を別々に検証し、`me/permissions` の `scopeAdminOrDeputy` が BE の `PATCH` の可否と一致すること）。「メンバー限定」を選んで保存すると `team-visibility-confirm-dialog` が人数つき（`team-visibility-confirm-counts`）で出る。キャンセルで `PATCH` が送られない（ネットワーク記録）。了承で `PATCH` が `confirmSupporterRemoval: true` と事前問い合わせの `version` で送られ、応答の `TeamResponse` で画面の公開範囲表示が再取得なしに「メンバー限定」へ変わり、トーストに実数が出る。選択肢の表示が 6 言語とも「メンバー限定」相当の訳になっている。
- **AC-0159-60c**: 別タブで先にチーム名を更新してから保存すると 409（楽観ロック）になり、`conflictReload` のトーストが出て、事前問い合わせからやり直せる（古い version で再送しない）。`TEAM_074` の応答を模した場合は `confirmRequired` のトースト。
- **AC-0159-60d**: 非公開チームの `/teams/{slug}/invites` のロール選択に SUPPORTER が出ない。`/teams/{slug}/members` のロール変更の選択肢に SUPPORTER・GUEST が出ない。API を直接叩いた場合は 403 `TEAM_073` がトーストに出る。公開チームの招待では従来どおり出る。
  - 現状（2026-12-12）: `/teams/{slug}/members` のロール変更の候補は、F4（#5673）で公開・非公開を問わず DEPUTY_ADMIN ⇔ MEMBER だけに絞ってある（降格が在籍の区分を変えない欠陥があったため）。BE の降格・昇格は PR-RC で在籍の区分とそろうよう直した（「ロール変更フロー」7a）。公開チームで SUPPORTER・GUEST への降格を UI に出し直すのは別の FE の変更で扱う（それまで公開チームでも出ない）。
- **AC-0159-RC**（PR-RC）: 公開チームで MEMBER・DEPUTY_ADMIN を SUPPORTER に降格すると、在籍が SUPPORTER に付け替わり（旧在籍は TRANSFER で終了・user_roles 行なし）実効ロールが SUPPORTER になり、チームを非公開にすると中身を読めない。GUEST への降格は在籍を終え（user_roles は GUEST 行だけ）同様に読めない。非公開チームでは SUPPORTER・GUEST への変更が 403 `TEAM_073`（AC-0159-48）。所属だけのサポーターを MEMBER に昇格できる（MEMBER 行の作成・在籍の付け替え）。ロール行も在籍も無い利用者は ROLE_001 で何も作られない。いずれも認可キャッシュの世代が進み、`member_count` は在籍実勢と一致する。昇格は REMOVED を出さない。降格の途中で失敗すると、ロール・在籍・個人時間割のリンクがすべて元のまま残る。在籍の無い GUEST を同じチームで同時に昇格してもデッドロックしない（`RoleChangeMembershipKindIT`・`RoleServiceTest$ChangeRoleMembershipKind`・`MembershipServiceRoleKindTransferTest`）。ロール変更で作った GUEST は変更の直後から在籍が無い（`TeamVisibilityTransitionIT`）。
- **AC-0159-60b**: 人数がすべて 0 の事前問い合わせ結果では確認ダイアログが「外れる人はいません」（`bodyNone`）になり、了承しないと `PATCH` は送られない。非公開の間、サポーター設定のスイッチは操作不可で `supporterSettingInactive` が出る。（CMP-261010-1127 の注記: 閉鎖前の「スイッチは表示のみ」は 1127 で編集可能になった。操作不可の扱いは変わらない。サポーター関連は先行リリースの閉鎖中は出さない。）
- **AC-0159-61**: 外されたサポーターがチーム画面・配下画面を URL 直打ちすると「見つかりません」（F00 §20.8。403 の理由表示は2026-11-27 マスター裁定で取り下げ）。「自分のチーム」一覧・フォロー中一覧にそのチームが出ない。サポーター数の表示が 0 になる（キャッシュ無効化）。

### サポーター受け入れの切替と自己登録の関所（CMP-261010-1127・2026-12-22 マスター御裁可）

> API は [02_api_design.md](02_api_design.md)「CMP-261010-1127」節。実装は BE コミット d815cdb3。

#### supporterEnabled を OFF にする意味（C1''）

- OFF は「新しい自己登録（follow）を止める」だけ。既存のサポーター・PENDING の申請・SUPPORTER 招待には触れない。
- 開放中なら、OFF でも既存の PENDING の承認・却下、本人の解除・取消、既存の招待の承諾は従来どおりできる。管理タブと子ページは supporterEnabled に関係なく管理権限者に出す。
- OFF ではヘッダのサポーター数を出さない（表示条件は `extendedScopeOpen && supporterEnabled` のまま）。ON に戻すと同じ人数が出る（データは保つ）。基本情報のメンバー数は変わらない。

#### 自己登録の関所とロック順

- `MembersOnlyTeamEntryGuard#lockUsersThenAssertSelfRegistrationAllowed`（`SupporterService#follow` から呼ぶ）。supporter ドメインから team・organization の Repository は使わず、ネイティブクエリで読む。
- ロック順: 申請者の `users`（`FOR UPDATE`）→ `teams` / `organizations`（`WHERE id = ? AND deleted_at IS NULL FOR SHARE`）→ 申請・在籍の書き込み。組織でも users を先に取る。判定はロックして読んだ値だけで行う。
- 判定順: 不在 404（`TEAM_001`／`ORG_001`）→ アーカイブ 403 `VISIBILITY_001` → チームのメンバー限定 → ブロック → OFF → 許可。（1127 時点の「メンバー限定 403 `TEAM_073`」「PUBLIC 以外 403 `VISIBILITY_001`」は CMP-261010-1128 で改めた。関所は判定結果の enum を返し、外部応答はメンバー限定 403 `VISIBILITY_001`、限定公開 × ON は申請として許可、ブロック・OFF は限定公開 403 `VISIBILITY_001`／PUBLIC は 403 `TEAM_004`・`MEMBERSHIP_SUPPORTER_DISABLED`。下の「限定公開へのサポーター申請（CMP-261010-1128）」が正本。）
- follow 全体の順は、閲覧検査（閲覧できる、または入口資格。CMP-261010-1128 で緩めた）→ 受け入れ検査 → 運営アカウント → 既存在籍 409 `SUPPORTER_002`（関所より前。在籍付きの GUEST も 409）→ 関所。
- 承認・一括承認・招待承諾には当てない（従来の 0159 の関所のみ。承認の排他は CMP-261010-1128 で改めた）。これで OFF との競合、公開範囲の変更との競合、削除・アーカイブとの競合を閉じる。SQL は users の `FOR UPDATE` 1 本とスコープの `FOR SHARE` 1 本。実測の増分は自己登録 1 件あたり チーム +1・組織 +3（下の追補の在籍の再確認を含む）。

#### 自己登録の取引と競合の扱い（追補・BE コミット 6743baa4 / 448d274c / c9174472 / 93d7e4ba）

- **分離レベル**: `SupporterService#follow` の取引は READ COMMITTED。users 行のロック待ちより前の snapshot を持ち越さず、在籍・申請の INSERT を妨げるギャップロックも取らない（別利用者どうしの自己登録が同じ隙間へ INSERT して互いに待つデッドロックの回避。`VillageMembershipSlotService` と同じ方式）。
- **在籍の再確認**: 関所（users `FOR UPDATE` → スコープ行 `FOR SHARE`）の**後**に、在籍を**非ロック読み**で読み直し、在籍済みなら 409 `SUPPORTER_002`（招待承諾との競合対策。在籍と PENDING を併存させない）。冒頭の在籍判定は users ロックより前の読みなので、それだけでは招待承諾のコミットを見落とす。在籍行をロック読みしないのは、行が無いと REPEATABLE READ ではギャップロックを取るため。この方式は、在籍を作る全経路（招待承諾・参加申請承認・承認・自己登録）が先に同じ users 行を `FOR UPDATE` で取ることを前提とする（取らない新経路を足すと破れる）。
- **自動承認 OFF の重複判定**: 一意制約 `uq_supporter_app (scope_type, scope_id, user_id)` と同じ単位で、**ステータス不問**で既存の申請があれば 409 `SUPPORTER_001`。PENDING に限らず、REJECTED・APPROVED の行が残っている場合も 409（INSERT の一意制約違反による 500 を避ける）。却下後・承認後の解除の利用者の**再申請の扱いは未決**（台帳に別行。当面は再申請できない）。
- **却下（reject）のロック順**: 申請者の users 行を先に `FOR UPDATE` で取ってから申請を更新する（`MembersOnlyTeamEntryGuard#lockUsersInIdOrder`）。ロック順は users → 申請で、自己登録・承認と同じ。自己登録が users を握った後に却下が PENDING → REJECTED をコミットして重複検査が PENDING を見失う競合を、直列化で閉じる。申請行は非ロックで読んで申請者を知るだけ（対象スコープの申請に限る）。
- **SQL の増分**（自己登録 1 件あたり。AC-24 の試験が実測で固定）: チーム +1、組織 +3。

#### 組織の公開範囲の遷移表（D1）

| 現在 → 変更後 | 確認 | 後始末 |
|---|---|---|
| PUBLIC → PRIVATE | FE が確認ダイアログを出す | なし（既存のサポーター・申請・招待は残る。以後の自己登録だけが関所で 403 `VISIBILITY_001`） |
| PRIVATE → PUBLIC | FE が確認ダイアログを出す | なし |
| 同値（他項目だけの更新） | 不要 | なし |

組織 PATCH は行を `FOR UPDATE` で取り、アーカイブ確認 → `version` 照合（不一致は 409 `COMMON_003`・何も変えない）→ `saveAndFlush` → 確定した版を応答する。チームは supporterEnabled を指定した要求で `version` を照合する。

#### 認可（B1）

公開範囲・supporterEnabled の変更とサポーター管理（一覧・承認・却下・設定）は、そのスコープの ADMIN と DEPUTY_ADMIN の全員に許す（`checkAdminOrAbove`）。F10.1.1 §4.1 の「設定変更は DEPUTY に権限グループ」の例外で、チームの公開範囲（AC-0159-60）と揃える。SYSTEM_ADMIN 単独は含まない。

#### 受け入れ条件（要点）

- **AC-1127-A**: OFF にしたスコープへの follow は 403 `MEMBERSHIP_SUPPORTER_DISABLED`。既存の在籍者は 409 `SUPPORTER_002`、閲覧資格の無い人は 403 `VISIBILITY_001`。いずれも行は作られない。
- **AC-1127-B**: 公開範囲の変更と同時に届いた自己登録は、ロックして読んだ公開範囲で判定される。メンバー限定・受け入れ OFF・削除・アーカイブへの変更が先なら作られない（関所で拒否）。（CMP-261010-1128 で改訂: 1127 時点の「限定公開への自己登録は作られない」は、限定公開 3 種 × 受け入れ ON なら PENDING の申請として作られる、に変わった。）
- **AC-1127-C**: 組織 PATCH で古い `version` は 409 `COMMON_003`（何も変えない）。成功時の応答の版は確定後の値。
- **AC-1127-D**: 申請一覧は `status` で絞れ、不正値は 400 `COMMON_001`。並びは `created_at DESC, id DESC`。

### 限定公開へのサポーター申請（CMP-261010-1128・2026-12-23 マスター御裁可）

> API は [02_api_design.md](02_api_design.md)「CMP-261010-1128」節。陣立て書は第7版。御裁可: A1・B1・C1・D1 修正版・E1（下の各項）。

#### 用語と入口資格

- **限定公開（申請可の段）**: チーム `GUESTS_AND_ABOVE`・`SUPPORTERS_AND_ABOVE`、組織 `PRIVATE`（以下「限定公開 3 種」）。
- **メンバー限定**: チーム `MEMBERS_AND_ABOVE`。不変条件（サポーター・ゲスト・PENDING・SUPPORTER 招待が 0 件。上の 0159）があるので 1128 の対象外で、入口も申請も成立しない。
- **入口資格**: 未削除・未アーカイブ・プロビジョニング済み・`supporter_enabled = 1`・メンバー限定でない・呼び出し者がブロックされていない。限定公開での名前の開示は、**管理者が限定公開のまま受け入れを ON にしたこと**を根拠とする（F00 §20.4 の「拒否応答に段を載せない」とは別の、資格ありの応答）。資格の判定は common の `SupporterEntryAccessGate`（固定の問い合わせ。`lifecycle_status` を条件に含め、プロビジョニング前を 404 にする）。
- 入口の出し方（B1）: slug の直リンク（親・子ルート）で詳細が拒否されたログイン済みの利用者にだけ入口カードを出す。**検索・一覧・公開ページには出さない**（検索は PUBLIC のみのまま。名前の列挙を管理者が ON にした範囲に限る）。レート制限（E1。30 回／1 時間・利用者単位。入口 GET と申請 POST の共通枠）で速度を抑える。時間をかけた総当たりは残るので、受け入れスイッチの注意書きで管理者に知らせる。

#### 申請の流れ（A1）

1. 利用者が URL を直打ちして詳細が拒否される → 入口 API が 200 → 入口カードの「サポーター申請」→ `POST …/follow`。
2. 限定公開 3 種 × 受け入れ ON の申請は **`autoApprove`（既定 ON）を見ずに常に PENDING**（在籍なし。設定の取得も省く）。理由: 完了条件「管理者の承認で閲覧可能になる」と整合させ、既定 ON による事故（管理者が意図せず限定公開の中身を見せる）を防ぐ。PUBLIC は従来どおり `autoApprove` に従う。
3. 管理者（ADMIN・DEPUTY_ADMIN）が管理パネルで承認（個別・一括）すると SUPPORTER 在籍ができ、申請者の詳細 GET が 403 → 200 になる。各子コンテンツは各自の公開範囲で判定される（SUPPORTERS_AND_ABOVE の記事は見え、MEMBERS_ONLY の記事は見えない）。却下では閲覧できないまま。
4. PENDING の間は中身の API（詳細・メンバー一覧・掲示板など）は部外者と同一の拒否のまま。
5. 本人は `DELETE …/follow` で取り消せる（受け入れ OFF の後も。FE は入口 404 かつ状態 PENDING のとき名前を出さない**取消カード**を出す）。
6. 招待リンク（管理者が発行する SUPPORTER 招待）の経路は BE を変えない: 限定公開 3 種でも SUPPORTER 招待の発行・承諾 → 閲覧可（受け入れ OFF でも成立。招待の発行・承諾は `supporterEnabled` に依らない）。参加後の着地は招待プレビューの `targetSlug`。

#### 検査の順と応答の優先順位

- 入口 GET: 未認証 401 → レート制限 429 → 閉鎖中 403 `FEATURE_GATE_001` → 資格なし 404（不在 slug と同一）／資格あり 200。
- 申請 POST: 閲覧検査（閲覧できる、または入口資格）→ 受け入れ検査 → 運営アカウント → 在籍 409 → 関所（enum）→ 重複 409 `SUPPORTER_001` → INSERT。外部応答への変換は `SupporterService#follow` の一箇所（表は 02「`follow` の外部応答」。内部の理由は関所の判定結果（`NOT_FOUND`・`ARCHIVED`・`MEMBERS_ONLY`・`BLOCKED`・`DISABLED`・`ALLOW_RESTRICTED`・`ALLOW_PUBLIC` 等の enum）で持ち、メンバー限定の `TEAM_073` を外へ出さない）。承認・一括承認・招待の `TEAM_073`（0159 の関所。`lockUsersThenAssertSupporterEntryAllowed` 等）は変えない。

#### ブロック（C1）

- ブロックの照会は関所の中で、users のロックの後に `team_blocks`／`organization_blocks` を固定 1 本で読む。`blockUser` は対象の users を先に `FOR UPDATE` で取るので、申請とブロックは直列化され、ブロック先行なら申請は下の応答・行なし、申請先行なら PENDING が残る。
- 申請前からのブロック: **限定公開**は入口資格なしと同一（入口 404・申請 403 `VISIBILITY_001`。限定公開の部外者にブロックの事実も名前も渡さない）、**PUBLIC** は招待経路と同じ 403 `TEAM_004`（自動承認 ON・OFF とも行なし）。1704 の裁可（F04.1。ブロックされた側への応答は存在しない ID と同じ 404）は USER→USER のブロックが対象で、チーム・組織のブロックへの適用は 1128 の新しい裁可。F00.5 の 422 `MEMBERSHIP_BLOCKED` は 403 `TEAM_004` に改めた。
- PENDING の後にブロックした場合: 承認・一括承認は管理者向けの 403 `TEAM_004`（申請は PENDING のまま・在籍なし。一括は全体を巻き戻す）。却下はできる。ブロック（`blockUser`）は申請行に触れない。

#### 承認・一括承認・却下・取消の排他（両スコープ）

- **分離レベル**: `approve`・`bulkApprove`・`reject`・`unfollow` は READ COMMITTED。users のロック待ちの後の**非ロック読み**（ブロック・在籍）が、待っている間にコミットされたブロック・招待承諾を確実に見る（REPEATABLE READ では最初の読みの snapshot が残る）。在籍・ブロックの行をロック読みにするとギャップロックを取って別利用者の INSERT とデッドロックしうるので、ロック読みにしない。
- **申請者の投影**: 投影は `(applicationId, userId)` の組で、**要求のスコープで絞る**（`WHERE a.id IN :ids AND a.scopeType = :t AND a.scopeId = :s`。スカラー投影）。承認・一括承認は Controller が取引の外で投影を 1 回だけ取り（従来のスコープで絞らない `findApplicantUserIds` を置き換える）、その userId 集合で運営アカウントを判定し（`runJudged`）、**同じ投影を Service に渡す**。判定した申請者と処理する申請者が構成上一致する。却下は Service が取引の中の最初の読みとして投影を取る。**投影に無い要求 ID**（不在・他スコープ・投影の後にコミットされた申請）は処理せず 404 `SUPPORTER_003`（ロック・書き込みなし。一括は全体を拒否）。
- **手順**（各取引の中で、この順。最初の書き込みより前に 1〜3 を終える）:

  | # | 内容 |
  |---|---|
  | 1 | 投影と要求の照合。投影に無い ID があれば 404 `SUPPORTER_003`。**この判定は users・スコープ行のロックより前なので、投影欠落とメンバー限定（`TEAM_073`）が重なれば 404 `SUPPORTER_003` が優先する** |
  | 2 | 申請者の users を **ID 昇順で `FOR UPDATE`**（重複を除く。**組織でも行う**）。承認・一括承認のチームだけ続けてチーム行を `FOR SHARE` で読み、メンバー限定なら 403 `TEAM_073`（0159）。**却下にはチーム行の判定をかけない**（メンバー限定のチームに残った PENDING も却下できる） |
  | 3 | 申請行を**ロック読みで確定**（`SELECT … WHERE id IN (:投影の ID) AND scope_type = :t AND scope_id = :s ORDER BY id FOR UPDATE` の 1 本）。処理は要求の並び順に 1 件ずつ、ID → 行の対応表で引く。行なしは 404 `SUPPORTER_003`、PENDING でなければ 409 `SUPPORTER_004`（同じ ID の 2 回目は 1 回目で APPROVED にした行を見て 409。一括は 1 件でも該当すれば全体を巻き戻す）。この手順の前に同じ取引で申請の実体を読まない（Hibernate が古い実体を返してロック読みの結果を上書きしないため） |
  | 3b | 承認だけ: 確定した承認対象の**全員**に運営アカウントの拒否（`PlatformAccountAffiliationPolicy#assertJudgedAffiliatable`）。1 人でもいれば 403 `MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN`（一括は全体を拒否）。4・5 の在籍分岐より前なので、在籍の有無にかかわらず拒否が効く |
  | 4 | 承認だけ: ブロックを最新値で確定 → ブロック済みなら 403 `TEAM_004` |
  | 5 | 承認だけ: 在籍を最新値で確定 → なし: `join` で SUPPORTER 在籍を作る／アクティブな **SUPPORTER** 在籍あり: 在籍は作らず申請を APPROVED（D1）／ **MEMBER 等の正規在籍**あり: 409 `MEMBERSHIP_ACTIVE_EXISTS` |
  | 6 | 申請の状態を更新（承認 APPROVED・却下 REJECTED） |

- **D1（承認時に申請者が既に在籍しているとき。PENDING の後で招待を承諾した場合など）**: SUPPORTER 在籍があれば 204（個別・一括とも。在籍は 1 人 1 行のまま。状態取得は在籍優先で APPROVED なので表示と食い違わない）。MEMBER 等の正規在籍があれば 409 `MEMBERSHIP_ACTIVE_EXISTS`（`SUPPORTER_002` は文言が合わないので使わない。申請は PENDING のまま。一括は全体を巻き戻し、管理者は却下で片付ける）。処理済み（APPROVED・REJECTED）の再承認は D1 に関係なく 409 `SUPPORTER_004`。
- **本人の取消**: users（本人）→ スコープ行 `FOR SHARE`（チーム・組織とも。読むだけ）→ 在籍・PENDING の読み。**正規所属（MEMBER・ADMIN 等）があれば 404 `SUPPORTER_007` で何も変えない既存の判定は、ロックの後の読みで最初に行う**。SUPPORTER 在籍があれば退会し、PENDING の申請も消す（`followStatus` は NONE）。承認が先に APPROVED にしていれば、取消は SUPPORTER 在籍を終え申請行（APPROVED）は残す（PENDING だけを消す既存どおり）。
- **ロック順**: users → スコープ行 → 申請・在籍（自己登録・ブロック・招待承諾・解除・承認と同じ。新しい循環を作らない）。
- **競合の帰結**:
  - ブロックが先に users を握る → 承認は待ち、ブロックのコミット後に 4 で 403 `TEAM_004`。
  - 招待承諾が先に users を握る → 承認は待ち、5 で SUPPORTER 在籍を見て D1（在籍は 1 行のまま）。承認が先 → 招待承諾は在籍済みで 409 `TEAM_003`（確保した使用回数は戻る）。
  - 却下が先 → 承認は待ち、3 で REJECTED を見て 409 `SUPPORTER_004`（上書きしない）。承認が先 → 却下が 409 `SUPPORTER_004`。
  - 本人の取消が先 → 承認は 3 で行なしを見て 404 `SUPPORTER_003`。
  - メンバー限定化が先にチーム行を握る → 承認は 2 の `FOR SHARE` で待ち、コミット後に 403 `TEAM_073`（申請は変更側が却下済み）。承認が先 → 変更は待ち、承認の後で SUPPORTER 在籍を終える。メンバー限定化と解除・取消も同様に、変更が先なら解除は 404 `SUPPORTER_007`。
  - 公開範囲の変更との競合: 自己登録はロックして読んだ公開範囲で決まる（限定公開なら PENDING、PUBLIC なら即時承認）。限定公開の値を読んだ申請が即時承認されることはない。受け入れ OFF が先なら申請は 403 `VISIBILITY_001`（限定公開）で行なし、申請が先なら PENDING が残り承認・取消ができる。削除が先なら 404、アーカイブが先なら 403 `VISIBILITY_001`、申請が先なら PENDING が残りその後の削除・アーカイブは申請行を変えない（後始末は別行）。
  - いずれも 500・`MEMBERSHIP_ALREADY_LEFT`・デッドロックを起こさない（競合は実 MySQL の試験で両順序を固定）。

#### 招待プレビューの `targetSlug`

`valid` を計算した同じ判定結果が true のときだけ `targetSlug` を返し、false（失効・期限切れ・使用回数上限到達・招待先のアーカイブ・削除・プロビジョニング前・閉鎖世代の不一致）なら `null`。トークン不在は 404 `ROLE_002`。FE は参加後に `targetSlug` のページへ遷移する（`null` なら `/dashboard`）。

#### 権限・SYSTEM_ADMIN

SYSTEM_ADMIN には新しい分岐を足さない。入口 API は部外者と同一の応答で、申請・SUPPORTER 招待の承諾は 403 `MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN`（行なし・使用回数は戻る）。承認・却下・招待発行は従来どおり ADMIN・DEPUTY_ADMIN。

#### 別行に回した事項（1128 の完了条件に含めない）

却下・承認後解除の**再申請**（永久に 409 `SUPPORTER_001`。状態取得が REJECTED を NONE と返す契約を含む）、申請・承認・却下の**通知**、申請者が自分の申請を追う一覧の導線、招待発行 UI のロール ID 直書き、削除・アーカイブされたスコープに残る PENDING の片付け、招待プレビューの仕様（未認証可）と実装（認証必須）の食い違い。台帳に別行で起票する。

#### 受け入れ条件（要点）

- **AC-1128-A**: 限定公開 3 種 × 受け入れ ON の部外者の申請は 201 PENDING（`autoApprove` が既定・true 明示でも）。承認で SUPPORTER 在籍ができ詳細が 403 → 200、却下では 403 のまま。PUBLIC は従来どおり即時承認。
- **AC-1128-B**: 入口 API は資格ありで 200（キーは `scopeType`・`name`・`followStatus` のみ）、資格なしの全パターン（不在・削除・アーカイブ・メンバー限定・限定公開 × OFF・PUBLIC × OFF・プロビジョニング前・ブロック済み）で不在 slug と同一の 404。優先順位は 401 → 429 → 403 `FEATURE_GATE_001` → 404／200。
- **AC-1128-C**: レート制限は 30 回目まで通常の応答、31 回目が 429（`Retry-After` 付き。Controller は実行されない）。未認証は消費しない。入口 GET と申請 POST・チームと組織を合わせて同じ枠。
- **AC-1128-D**: ブロック済みの申請は、限定公開で入口 404・申請 403 `VISIBILITY_001`、PUBLIC で 403 `TEAM_004`（行なし）。PENDING の後のブロックは承認 403 `TEAM_004`（一括は全体を巻き戻す）で、却下はできる。
- **AC-1128-E**: D1（SUPPORTER 在籍済みの承認は 204・在籍 1 行のまま、MEMBER 等は 409 `MEMBERSHIP_ACTIVE_EXISTS`・PENDING のまま）、投影の後に作られた申請と投影欠落は 404 `SUPPORTER_003`（メンバー限定でも `TEAM_073` より先）、運営アカウントは在籍の有無にかかわらず 403 `MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN`、一括の重複 ID は 409 `SUPPORTER_004` で全件巻き戻し。
- **AC-1128-F**: 招待プレビューの `targetSlug` は `valid=true` のときだけ。SUPPORTER 招待の発行・承諾は限定公開 3 種で成立し（受け入れ OFF でも）、招待で在籍済みの人の申請は 409 `SUPPORTER_002`。
- **AC-1128-G**（FE）: 詳細が拒否された 3 経路（シェル・親の `childNotFound`・子自身のゲート）で入口カード、入口 404 かつ PENDING で取消カード、それ以外・閉鎖中は「見つかりません」（閉鎖中は入口・状態を呼ばない）。存在秘匿の画面が不在 slug と同一。
