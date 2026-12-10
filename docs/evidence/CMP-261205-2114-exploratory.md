# アリシゼーション CMP-261205-2114（カルテの顧客の在籍検証 / PR #5581）— 合格（確定した不備 ALIC-1 は同じ PR で修正）

- 環境: 実 BE（localhost:8080）・実 FE（Nuxt dev、localhost:3001）・実 DB、モックなし。実施は 2026-12-06。ログファイルの更新時刻は 09:58〜10:01（UTC。JST では 18:58〜19:01）
- 対象は当時の `feature/cmp-261205-2114-chart-customer-membership`（統合前、ALIC-1 の修正 a4db9550 より前。実機E2E と同じ版）。**統合後の head `0ae249ab` での再実施と、ALIC-1 の修正後の画面での再実施はしていない（未実施）**
- 閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` は開始時 `false` を記録して ON にし（PUT 200）、終了時に false へ戻した（PUT 200、`isEnabled=false` を確認）
- スクリーンショットはリポジトリに取り込んでいない

## ペルソナ
1. 隙間狙い（チームの ADMIN、e2e-dummy-1、API 直打ち）: チーム外の人を顧客にしたカルテを作れないか試す
2. 高齢・低リテラシーの店主（ADMIN、スマホ 390px）: 画面からカルテを作って見返す
3. 多言語の利用者（ADMIN、英語 `html lang=en`）: 画面で送信本文の顧客をチーム外の人に書き換える

## 観測（事実。ログに残っているもの）
1. 隙間狙い・作成（`POST /api/v1/teams/42/charts`）:
   - 顧客を部外者（6）・別チームのみ（12）・SYSTEM_ADMIN（4）・存在しない ID（999999999）・0・-1・文字列 `"6"`・小数 `6.5` にすると、すべて 422 `CHART_015`「顧客がこのチームに所属していません」（同じ本文）。
   - 本文に `teamId: 99`・`organizationId: 1` を足しても 422 `CHART_015`（URL のチームで判定される）。
   - `customerUserId` が `"abc"`・配列・`"99999999999999999999"`・null・欠落、または `userId`・`customerId` で渡すと 400 `COMMON_001`。
   - URL を team 2・team 43・team 99999 にすると 403 `COMMON_002`、`abc` は 404 `COMMON_005`、slug（`r4993ta-mx4qc9hw`）は 422 `CHART_015`。
   - URL を team 1 にすると 422 `CHART_015`（403 ではない）。PR #5581 本文では、このテスト利用者が team 1 の ADMIN ロールを持っていたためで誤報と判断している（確認スクリプト v1.cjs の出力はログに残っていない）。
   - `POST /api/v1/charts`（チームを本文で渡す経路）は 404 `COMMON_005`。
2. 隙間狙い・コピー（`POST .../charts/184/copy`。184 は在籍 MEMBER（3）を顧客にした基準カルテで 201）:
   - 本文に `customerUserId`・`newCustomerUserId`・`targetCustomerUserId`・`customerId` で 6・12・4・999999999 を入れても、空の本文でも 201 で、顧客は元カルテの 3 のまま（本文の顧客は無視される）。
   - URL を team 1 にすると 404 `CHART_001`、team 2・team 43 は 403 `COMMON_002`。
3. 隙間狙い・更新: `PUT .../charts/{id}` に顧客を入れると、`version` が無い本文では 400 `COMMON_001`。`PATCH` は 405 `COMMON_004`。`version` を付けた PUT の結果（スクリプト p1/b.cjs）はログに残っていない。顧客を変えられないことは `ChartCustomerMembershipIT`（AC11）で確かめている。
4. 店主（スマホ 390px）: ログイン → `/teams/{slug}/charts` → 新規作成 → 顧客を選択（候補は「佐藤花子」「鈴木一郎」「E2E一般ユーザー」）→ 保存で POST 201、トースト「カルテを作成しました」、一覧に 1 行 → 行をタップして詳細 → 編集、まで進めた。横スクロールは無し（scrollW=clientW=390）。
   - 作成フォームで 44px 未満の部品: 顧客の選択欄 306×40、担当スタッフ欄 306×40。顧客候補の選択肢も 338×40。
   - 詳細・編集のボタンの中に複製（コピー）の操作は無かった。
   - ログイン前の `GET /api/v1/me/teams` の 401 がコンソールエラーに出た（ログイン前の呼び出し）。
5. 多言語（英語）: 画面の文言は英語（Chart Records・New chart など）。送信本文の `customerUserId` を在籍者（8）から部外者（6）に書き換えると POST 422 `CHART_015`。トーストは「An error occurred」の下に **日本語の「顧客がこのチームに所属していません」** が出た。入力内容（主訴・顧客の選択）は残った。コンソールエラーは 2 件（422 の resource エラーと `[ErrorReport:quiet]` の FetchError）。

## 確定した不備（同じ PR で修正。PR #5581 本文の記載による）
- **ALIC-1**: 観測 5。英語の画面で CHART_015 のトーストに日本語が出た。回帰テスト `resolveApiErrorMessage.chart.spec.ts` を書き（修正前は 8 件中 7 件が失敗）、`resolveApiErrorMessage.ts` に `CHART_I18N_KEYS` を足して、利用中の言語の文言を BE の message より優先するようにした。6 言語の `chart_record.json` に文言を入れ、ja 以外は利用者の有無を漏らさない一文にした。修正後の画面でのアリシゼーションの再実施はしていない。

## 範囲外の観測
- 観測 4 の 40px の部品、複製の導線が無いことは、この CMP の変更とは関係しない既存の画面の状態である（PR #5581 本文で範囲外とした）。
- 存在しない ID・チーム外の人・SYSTEM_ADMIN は同じ 422 と同じ文言で返り、利用者の有無は漏れていない。

## 後始末
- 作成したカルテ: 隙間狙いが 184〜197、店主が 198。削除用のスクリプト（p1/b.cjs は本文の印が `ASHI1-` か顧客 3・team 42 のものだけ、p2/clean.cjs は主訴に `E2E2114-足軽2` を含むものだけを削除する）は残っているが、**その実行結果はログに残っていない**ため、削除の完了はこの記録では確認できない。多言語のペルソナの POST は 422 で、カルテは作られていない。
