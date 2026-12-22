# CMP-261119-1855 アリシゼーション（探索的テスト）観測記録

- 実施日: 2026-12-15（JST）
- 対象: origin/main 9fff2c39aa（PR #4654 取り込み済み）を verification-run で固定した検証 BE（8083）と、同じコミットの Nuxt dev（3001）。DB・Valkey は専用コンテナで、本陣 8080/3000 と共有 DB には触れていない。
- 検証 BE の CORS は `http://localhost:3001` を許可し、起動後に OPTIONS で 200 を実測した（summary 参照）。
- 住民: ペルソナ2名＋補助1名。実 UI は Chromium（Playwright・headless）で操作し、1住民1 BrowserContext。
  - 足軽1（住民・en）: 軸A=多言語ユーザー（users.locale=en）× 軸B=隙間狙い。権限の無い画面・存在しない資源・入力上限超えを URL 直打ちと入力で踏む。
  - 足軽2（住民・ja）: 軸A=一般（users.locale=ja）× 軸B=素直。同じ導線を日本語側の基準線として歩く。モバイル（390x844）の視覚検査も両名で実施。
  - 補助（住民・other）: チーム作成者。非メンバー視点の検査用にチームを作成し、入力上限超えも踏んだ。
- 画像は `docs/evidence/CMP-261119-1855/alicization/{en,ja,other}/` に保存。Cookie・トークンは含まない（利用者は検証専用の example.com 宛て）。

## 本件（ロケール）の観測: 欠陥なし

| 観点 | en 住民 | ja 住民 | 証跡 |
|---|---|---|---|
| 存在しない TODO の URL 直打ち（BE 404 のトースト） | 「An error occurred / To-do not found」 | 「エラーが発生しました / TODOが見つかりません」 | en/toast-todo404-en.png、ja/09-_todos_99999999.png |
| 存在しない団体・URL（FE 404 ページ・団体の not found） | 英語（This page could not be found / Not found） | 日本語（このページは見つかりませんでした / 見つかりません） | en/01-_admin.png、en/08-_no_such_page.png、ja/08-_no_such_page.png、en・ja/04-_teams_no_such_team_xyz.png |
| 権限の無い画面（/admin・/admin/users・/system-admin。非管理者） | /admin は 404 ページ、/admin/users と /system-admin はダッシュボードへ戻される。どちらも英語・導線の詰まりなし | 同じ動作で日本語 | en/01-_admin.png、ja/01-_admin.png |
| 非メンバーが他人のチームを URL 直打ち | 英語の注意「You are not a member of this team, so some widgets are hidden」 | （未実施） | en/perm-1-.png |
| 入力上限超え（チーム名 300 文字） | トースト「A server error occurred / A system error has occurred」（英語） | トースト「サーバーエラーが発生しました / システムエラーが発生しました」（日本語） | en/team-create-oversize-result-en.png、other/team-create-oversize-result.png |
| 言語設定の変更直後（en→ja） | 保存直後に画面全体が日本語へ追従。トースト「言語・タイムゾーンを更新しました」。続く BE エラーも日本語（users.locale が即時反映） | — | en/lang-03-after-save-ja.png、en/lang-04-todo404-after-ja.png |
| 言語設定の変更直後（ja→en） | 保存直後に英語へ追従。トースト「Language and timezone updated」。続く BE エラーも英語 | — | en/lang-05-back-to-en.png、en/lang-06-todo404-en-again.png |
| モバイル 390x844 | ページ全体の横はみ出しなし（dashboard・teams・settings/language・todos・チーム詳細）。タブ列は意図的な横スクロール | 同じ | en/m390-_dashboard.png、ja/m390-_dashboard.png、en/m390-_teams_cmp1855_alic_team.png |

PR #4654 の修正点（users.locale が前テストの値でなく本人の値で効く）に関わる範囲では、BE が返すエラー文言が利用者の言語で出て、言語切替にも即時追従した。導線の詰まり・表示崩れは観測しなかった。

## 別件の観測（本件の欠陥ではない）

裏取り済み（台帳へ申告）:

1. CMP-261215-1826: en ロケールの UI に日本語の直書き。/todos（マイTODO・完了を表示・作成・完了 0/0件・すべて/個人/チーム/組織）、/settings/profile 全体、チーム作成ダイアログのラベルとボタン、チームのメンバー一覧の列見出し、ダッシュボードの挨拶「Good evening、Hanako Tanakaさん」。証跡: en/todos-list-en.png、en/team-create-dialog-en.png、en/jp-_dashboard.png、en/perm-2-members.png。
2. CMP-261215-1827: POST /api/v1/teams が名前 300 文字で 500 を返す（400 の入力検証になっていない）。ja・en の両住民で再現。証跡: en/team-create-oversize-result-en.png、other/team-create-oversize-result.png。

未実証の気づき（昇格しない）:

- ダッシュボード表示時に GET /api/v1/spotlight/content（scopeType=PERSONAL）が全住民で 403。チーム詳細では GET /api/v1/me/favorites/check（チーム作成者本人でも）と spotlight（scopeType=TEAM）も 403。画面上のエラー表示は無く、コンソールにのみ出る。仕様（購読ゲート等）か欠陥かは未確認。
- 検証用 dev サーバーでは、ログイン直後のダッシュボードが数秒「loading」のまま（既知のハイドレーション遅延・dev 固有）。
- モバイルで 44x44px 未満の操作要素が画面ごとに 0〜7 個ある（dashboard 4、teams 2、todos 7、チーム詳細 1）。規約の確認は未実施。

## 実施しなかったこと

- ja 住民での言語切替（ja→en）の通し確認は未実施。en 住民で双方向を確認した。BE の users.locale 反映は同じ経路。
- 並行編集・負荷・時間破壊の攻め口は本件の対象外として歩いていない。
