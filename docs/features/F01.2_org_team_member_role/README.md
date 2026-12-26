# F03: 組織・チーム・メンバー・ロール管理

> **ステータス**: 🟢 設計完了／🟢 CMP-261124-0159 非公開化（→MEMBERS_AND_ABOVE）とサポーター入口の拒否 設計完了（[02](02_api_design.md)・[03](03_business_logic.md)・[04](04_security_operations.md) の CMP-261124-0159 節）
> **実装フェーズ**: Phase 2
> **最終更新**: 2026-06-14

---

## 1. 概要

組織（organizations）・チーム（teams）の作成と管理、メンバーシップの制御、ロール/パーミッション（RBAC）の定義と割り当て、招待URL/QRコードによるメンバー加入を担う中核機能。
個人・チーム・組織の3層構造と「チームAでは DEPUTY_ADMIN、チームBでは MEMBER」のようなマルチスコープ所属を実現する。
個人招待は発行時の閉鎖世代を記録し、対象の休止・削除後は物理失効処理を待たず利用を拒否する。解除しても旧招待は復元せず、組織の休止は配下チームの個人招待へ波及しない。詳細は [ビジネスロジック](03_business_logic.md) の「個人招待の閉鎖世代契約」を参照する。
チーム加盟の通知は受信者側の TEAM／ORGANIZATION スコープで保存し、本人のスコープフォルダから参照する。過去の SYSTEM 通知は補正しない。通知方向と保存契約は [F01.2.1 §6.7](../F01.2.1_org_team_groups.md#67-通知の宛先と量) を参照する。
DEPUTY_ADMIN の細粒度な権限制御は、ADMIN が名前付き「権限グループ」を作成してユーザーへ割り当てる方式で実現する。

---

## 2. スコープ

### 対象ロール
| ロール | 操作可能な範囲 |
|--------|--------------|
| SYSTEM_ADMIN | 全組織・チームの参照・強制削除・ロール変更 |
| ADMIN | 担当チーム/組織の全設定・メンバー管理・招待発行・権限グループ管理 |
| DEPUTY_ADMIN | ADMIN が付与した権限グループの範囲内のみ（招待は INVITE_MEMBERS 権限が必要）|
| MEMBER | MANAGE_SCHEDULES / MANAGE_FILES / MANAGE_POSTS はすべて初期 OFF で、対象チーム・組織の ADMIN が既定権限画面から ON にするか、権限グループに含めて割り当てた場合に該当する管理操作を許可する。権限グループを割り当てた場合は既定値を含め全権限がグループ定義で置き換わる |
| SUPPORTER | 公開チームページから招待コード不要でフォロー（サポーター登録）。チームが `supporter_enabled = TRUE` の場合のみ利用可。ブロック済みユーザーは登録不可。限定公開（チーム GUESTS_AND_ABOVE・SUPPORTERS_AND_ABOVE／組織 PRIVATE）では、受け入れ ON のとき閲覧できない人も入口（`GET …/supporter-entry`）から申請でき、管理者の承認（常に手動）で閲覧可能になる（CMP-261010-1128）|
| GUEST | 閲覧のみ（user_roles の権限ロール。招待URLでは付与できない: 共有・個人招待で付与できるのは MEMBER / SUPPORTER だけ。CMP-261124-0157）|

### 対象レベル
- [x] 組織 (Organization)
- [x] チーム (Team)
- [x] 個人 (Personal) — メンバーとして参加

---

## ドキュメント構成

| ファイル | 内容 |
|---|---|
| [01_db_design.md](01_db_design.md) | §3 DB設計 |
| [02_api_design.md](02_api_design.md) | §4 API設計 |
| [03_business_logic.md](03_business_logic.md) | §5 ビジネスロジック |
| [04_security_operations.md](04_security_operations.md) | §6 セキュリティ / §7 Flyway / §8 未解決事項 / §9 変更履歴 |
| [../F01.2.1_org_team_groups.md](../F01.2.1_org_team_groups.md) | サブ機能 F01.2.1: チーム加盟の双方向化（チームからの加盟申請・申請受付設定）とチームグループ（グループ宛てお知らせ）。🟢 設計完了 |
| [05_scope_guides.md](05_scope_guides.md) | チーム・組織別の案内ページと初回権限設定 |
