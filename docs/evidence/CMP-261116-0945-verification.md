# CMP-261116-0945 お知らせ一覧の既定導線 — 実装・単体検証

- 実施日: 2026-12-28。状態: 実装済み、実機検証待ち（完了ではない）。
- 基準: GitHub main `f0ac132f56fe1d5e1221ecc650fbf6fbca3a5773`（`c49269bc` の子）。GitHub connector は読取にのみ使用した。
- 重複確認: CMP-ID の既存 PR 検索では起票 #4562 と無関係な #5718 のみ。お知らせ・ダッシュボードの open PR 検索でも担当重複なし。
- 原因: TeamSidebar にお知らせ項目は既存だが、ScopeDashboard の既定ウィジェット定義・リンク表には無く、元の探索記録 D-1（`CMP-261103-0822-exploratory.md`）が示す既定画面内の導線は未解決だった。

## 変更と境界

チームトップの既存課金リンクの隣に `GuardedLink` を追加。実チームロール MEMBER / DEPUTY_ADMIN / ADMIN が確定し入口が ok の場合のみ候補とし、`useScopeFeatureVisibility` の `announcements` と管理者／会員レンズで絞る。既存の課金リンクの条件・URLは維持した。ウィジェット設定・API・一覧の閲覧資格は変更していない。

参照した一覧入口は auth middleware、`useTeamAccessGate`、BE `AnnouncementFeedController#getAnnouncementFeed` のスコープ門と実ロール解決を維持する。SUPPORTER 等の一覧 API による公開フィードの可視性は変更せず、追加する会員向け導線は既存 TeamSidebar の MEMBER 以上へ合わせる。

6言語の既存キー `teamSidebar.item.announcements` を原本で確認: ja お知らせ、en Announcements、zh 公告、ko 공지사항、es Anuncios、de Ankündigungen。新しい翻訳キーは追加していない。

## 検証

部分取得した原本を git hash-object で照合した。index.vue `a14790e1abbd228ae8093bb9ca8672622438fb9c`、GuardedLink.vue `0524d6ffdcf8f7635ac320cc2d33749b92c1d0b5`、useScopeFeatureVisibility.ts `65c240b3826030f0c254f4748d3433c98602795f`。

隔離 worktree の専用 `.verification` に Nuxt 3.21.11 / Vitest 4.1.0 / @nuxt/test-utils 4.0.0 / Vue Test Utils / happy-dom を用意し、実ページを mount した。

- red: 実装前は14件中4失敗・10成功（会員3ロールと別slugのお知らせリンクが存在しない）。試練 commit `e9e3b5b`。
- green: 最終22件成功。会員3ロール、その他5ロール、ロール未確定・取得失敗、入口拒否・待機・失敗、別チームslug、表示設定の結果の反映、実ロールとレンズ引数、設定未取得・失敗、既存課金リンクの保持、共通 GuardedLink 実物による閉鎖先非表示を確認。
- 表示設定・ルート可用性・シェル・API相当はモック。表示設定テストは共通部品の判定結果の反映と実ロール／レンズの結線を検証し、共通部品内部のポリシー計算自体は再実装していない。
- 変更した page/spec の ESLint: Nuxt ESLint 設定とリポジトリの追加ルールを用いた専用構成で成功。
- `git diff --check`、台帳構造検査: 成功。

## 未実施

- 実BE・実FE・認証ブラウザによるロール横断、URL直打ち、一覧への実遷移とデータ表示、390px表示、キーボード操作、アリシゼーション: 未実施。部分取得リポジトリに稼働BE・DB・認証環境がないため。単体テストの成功を実機の完了と扱わない。
- 全体の型検査・全体CI: 未実施。部分取得環境のため、完全な出荷treeで確認が必要。
- `scope-in-screen-apis.tsv` の全生成照合: 未実施。抽出スクリプトの規則と既存 index→ScopeDashboard→useScopeFeatureVisibility/isVisible、既存課金リンク→GuardedLink の経路から新規API到達集合は無い見込みだが、完全なtreeで必須検査を行うこと。
