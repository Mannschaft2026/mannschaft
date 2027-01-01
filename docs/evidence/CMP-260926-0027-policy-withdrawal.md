# CMP-260926-0027 の旧要望の取り下げ根拠

CMP-260926-0027 は、所属のない SYSTEM_ADMIN が組織・チームページの管理操作を通れないことを、当時の「per-scope 判定を常に通す」方針との差異として起票した旧課題である。旧受け入れ条件は台帳に履歴として残す。

現在は [ロール・権限モデル §3.6](../security/03_role_authority_model.md#36-system_admin-とテナント業務情報の分離2026-11-15-マスター判断) と [CLAUDE.md のアーキテクチャ思想](../../CLAUDE.md#アーキテクチャ思想-実装時必読) が正本である。2026-11-15 の業務情報との分離、2026-11-26 の所属禁止、2026-12-11 の運用管理専用、2026-12-16 の再確認により、所属のない SYSTEM_ADMIN はテナント内で部外者と同じ応答にする。SYSTEM_ADMIN を理由とする認可の素通しを新設してはならない。

したがって、非所属 SYSTEM_ADMIN にページ更新・プロフィール更新・copy-members 等の管理操作を通す旧要望は、最新方針による取り下げとして「対応不要」にする。拒否を例外として緩和する仕様も追加しない。運営によるサポートが必要な場合は、§3.6 に従い専用のサポート用アクセス（F10.9）で扱う。

確認した実装では [TeamPageService#checkPageAdminOrNotFound](../../backend/src/main/java/com/mannschaft/app/member/service/TeamPageService.java) は `isAdminOrAbove` で管理操作を判定し、不許可には `PAGE_NOT_FOUND` を返す。[TeamPageServiceIsPageAdminTest](../../backend/src/test/java/com/mannschaft/app/member/service/TeamPageServiceIsPageAdminTest.java) にも、所属のない SYSTEM_ADMIN をページ管理者扱いしない既存テストがある。関連する直書き素通しの除去は [PR #5030](https://github.com/Mannschaft2026/mannschaft/pull/5030) でマージ済みである。

この整理は旧要望の取り下げだけであり、通常の管理者に関する別の不具合や、既存短絡の撤去全体の完了を主張しない。

変更は本書と台帳変更申告だけで、アプリの権限・拒否動作は変更しない。アプリのテスト・実機E2E・アリシゼーションは今回未実施（文書整理のみのため）とし、台帳構造・差分・文書参照と CI を確認する。
