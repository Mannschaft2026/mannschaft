# CMP-261127-1120 求人管理のサイドバー導線

## 状態

実装・ローカル検証済み。**実機E2Eとアリシゼーションは保留であり、戦役完了ではない。** この環境では実BE・認証済み利用者を使えないため、権限あり・なし・他チームで画面から到達する実機確認を実施していない。専用fixtureの描画確認を実機や探索の代替に数えていない。

## 変更と根拠

- チームサイドバーの「運営業務」に `/teams/{slug}/jobs` へのリンクを1件追加した。既存BaseSidebarのリンク生成・ロール取得・表示設定・ルート可用性の判定を使う。
- 共通可視関数に `jobs-manage` を追加し、対象チームのADMINまたは `jobs.manage` を持つDEPUTY_ADMINだけに表示する。メンバーレンズ中、組織スコープ、許可リスト外のロールには出さない。
- 実権限名はmain f0ac132fの `JobPolicy.PERMISSION_MANAGE_JOBS = "jobs.manage"` と照合した。BEの権限・API・入口ガードは変更していない。
- `featureDisplay.ts` に求人の表示設定項目は存在しない。既存の管理項目と同じ扱いを維持し、新たな表示設定は増やしていない。表示ポリシーと閉鎖・機能ゲートの共通判定は、access分岐より先に通る。
- 正本 `F13.1_short_term_job_matching/03_ui_payment.md` §7.1に入口・表示資格を追記した。
- GitHub connectorで担当重複を照合した。CMP検索で既存実装PRは見つからず、#6612はTeamSidebarKb.spec.tsのmock2行のみ、#6621はjobs/new.vue・new.spec.ts・types/jobmatching.ts・申告のみ、#6633はチームダッシュボードindex.vue等で、本差分との変更ファイル重複はない。

## 原本照合

指定の台帳スナップショット `f2a991b` からworktreeを分離。正式な着手申告は #6635（P2 実装中）に分離した。

main `f0ac132f` の原本をGitHub connectorから読み取り、Git blob SHA完全一致を確認して別の基準commitへ分離した。製品差分の比較元は `f1ac9ff`（コード原本commit `11feaaa` に設計書原本だけを追加したもの）。

| 変更する原本 | Git blob SHA |
|---|---|
| TeamSidebar.vue | `a15b0153597c9085c89c9312f7295051de60b583` |
| useSidebarItemVisibility.ts | `bd644e198e4c318135c9ef9880289e14d604c7e5` |
| types/sidebar.ts | `fa6a6697cc4fbe7f67066d3126dadb606332a685` |
| 03_ui_payment.md | `c9cb28abcfa8465078d8dfb786818d08998c0c51` |

検証用の既存依存 `featureDisplay.ts`・`useShiftPermission.ts`・`receiptAccess.ts` も `11feaaa` に原本SHA一致で取り込んだ。製品差分では変更していない。

## 6言語

一覧画面と同じ `jobmatching.list.teamTitle` を再利用するため、ロケールの追加・変更はない。以下はmain f0ac132fの各 `frontend/app/locales/{locale}/jobmatching.json` を個別取得して確認した値。

| 言語 | 表示名 | 原本Git blob SHA |
|---|---|---|
| ja | チーム内求人一覧 | `c6a85951bfafc6e4b26a6b72ce284787872ba9f0` |
| en | Team Job Postings | `e7dd19f09ec72bddfb73c078b6bf83a2759ebf4c` |
| zh | 团队招募列表 | `4c37abbbe6db4424affa9ad5f2b67312f47ae0d3` |
| ko | 팀 내 구인 목록 | `f29a05b4537b9b22601c319e223ba8a08847e88a` |
| es | Publicaciones del equipo | `5183a2a3a4ca3c080f58030400bbfc65c3396b4d` |
| de | Team-Stellenanzeigen | `33f278de818cf045774e55e9b4e623b4a2387a29` |

## テスト

| 受け入れ条件・観点 | 確認 | 結果 |
|---|---|---|
| ADMIN・権限付き副管理者に表示、権限なし副管理者には非表示 | 追跡する `sidebar-jobs-nav.spec.ts` | 最終13件green |
| MEMBER・SUPPORTER・GUEST・SYSTEM_ADMIN・未知・null、レンズ、組織、表示ポリシー、閉鎖 | 同上 | green |
| TeamSidebarの実カテゴリから項目が抜ける退行 | 追跡する `TeamSidebarJobs.spec.ts`、mockNuxtImport + mountSuspendedでBaseSidebarに渡る実propsを検査 | green |
| 実TeamSidebarと原本BaseSidebarの組み合わせ | 専用Vue/Vite fixture（API・権限はモック） | 8件green |
| 6言語、360px/1280px、ADMIN・権限付き/なし副管理者・MEMBER・閉鎖 | 専用Chromium fixture、実部品を描画 | 60件green。訳キー露出なし、表示する求人リンクは高さ44px以上・画面内 |
| 権限の取得先チーム切替 | 純関数へ切替後の値を渡して確認。取得状態の失効は既存useRoleAccessに依存 | 単体green、実機未確認 |
| 実BEでの権限あり・なし・他チームの画面とURL直打ち | 実BE・認証環境なし | 未実施 |
| 実機後の独立探索 | 実機保留のため | 未実施 |

失敗を先に確認した。最終純関数テストを原本可視関数に差し替えて実行すると、権限なし副管理者・組織ADMINの2件が失敗し、11件が成功した。実装後は13件が成功した。最初の実装前の配線確認でも求人項目欠落の失敗を確認した。追跡する配線テストも原本TeamSidebarで失敗、実装後で成功することを別に確認した。

専用最小環境: Vue 3.5.43 / Nuxt 3.21.11 / Vitest 4.1.0 / Chromium 158。Nuxt配線テストでは既存composable3件と管理メニューをモックし、BaseSidebarはstubにしてTeamSidebarの実propsだけを検査する。別の8件のfixtureでは原本BaseSidebarまで描画する。どちらも実BEとの通信ではない。

フルリポジトリの依存・Nuxt全体typecheck・既存全体テスト・eslint・CIは、この部分取得環境では未実施。SFCの専用Viteビルドと `git diff --check` は成功した。

## 実機環境で残す確認

ADMINとjobs.manage副管理者がチーム画面の「運営業務」から求人一覧を開けること、権限なし副管理者・一般メンバー・他チームの利用者に導線が出ないことを確認する。閉鎖/機能OFF/未取得・メンバーレンズも確認する。求人一覧の既知slug→数値IDの欠陥はCMP-261123-1830に追跡され、本件で広げて修正していない。
