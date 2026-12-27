# CMP-261224-0723 お知らせ管理の実効権限

[実装・検分・実機・独立探索の原記録](https://github.com/Mannschaft2026/mannschaft/pull/6285) と [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/51931830921) を照合した。実装最終版は `f85fe413dd86708eb9957b3c6b3183876e4a2b48`。以下は当時の試験記録とマージ後のコードの照合結果で、今回の実機再実行ではない。

## 受け入れ条件の照合

- チームと組織の管理操作は AnnouncementManageAuthority でロールと実効権限の両方を要求する。AnnouncementManageContentAuthorizationIT は実 JWT、実フィルタ、MySQL で解除と本人資格を AC1・2、ピンを AC3、お知らせ化と本人資格を AC4・5、所属境界を AC6、権限変更を AC7、非公開チームの上限を AC8 で確認する。
- AC9 の委員会は権限判定の変更対象外。AnnouncementManageContentDecisionOrderTest で固定した。委員会の実機確認はしていない。
- V309 適用後は MANAGE_CONTENT の既定行が ADMIN のみ。AnnouncementManageContentPermissionFlywayIT で本番スキーマの既定行とグループ付与後の判定を確認する。台帳の seed 条件はこの変更後の実データに合わせた。

## 試験結果と範囲

[試験欄](https://github.com/Mannschaft2026/mannschaft/pull/6285) に実装前の失敗62件と修正後の成功を記録。対象は認可112件、判定順7件、Flyway 2件。検分は指摘なし。最終コミットの Backend CI は全8分割と集約が成功した。

実機は [画面側の修正](https://github.com/Mannschaft2026/mannschaft/pull/6286) と合わせた新規 DB。チーム・組織で API 110件の失敗なし。操作拒否時の DB 不変、付与・剥奪の即時反映、ピン上限と権限判定の順序を確認した。独立探索では他人の投稿のお知らせ化も確認し、この変更に起因する欠陥の報告はない。権限の付与経路そのものは CMP-261224-1218・1219 等の別範囲とする。
