# CMP-261126-2258 アリシゼーション記録（修正後）

runId: alicization-cmp2258-post-20261205。実装 PR #5077（下書きの可視性）のマージ後、2026-12-05 夜に実施した探索的テスト。スクリーンショットと操作スクリプトは実施セッションの作業ファイルにあり、リポジトリには取り込んでいない。

## 実施した版

origin/main ffa79deb2、実 BE 8081・実 FE 3001・実 MySQL／Valkey、モックなし。チーム fc-u-18、組織 s-c6151c64。下書き専用スレッドのお知らせ化の修正（別行で台帳化済み）も取り込み済みの版である。

環境事故: 途中まで BE が削除済みの worktree から動いており、遅延ロードのクラスが NoClassDefFoundError となって 500 を返した（/me/storage/usage・/dashboard/action-required・announcements・confirmable-notifications など）。BE を別の worktree から再起動し、同じ API が 200 になることを確認した。住民が見た 500 はこれに由来し、不備ではない。403 FEATURE_GATE_001（scope-folders・spotlight・favorites）は検証環境の機能ゲート設定による。

## 配役

| 住民 | 人格 | 攻め口 | ユーザー | 目的 |
|---|---|---|---|---|
| 1 | 一般 | 隙間狙い | 9 チーム一般メンバー | 最近のアンケート・回覧に目を通す（ID 差し替え・検索・通知で下書きの気配を探る） |
| 2 | 一般 | 素直 | 8 チーム一般メンバー（作成者） | 画面だけでアンケートを作り下書き保存し見直す（作成 ID=5） |
| 3 | スマホ片手 | 表示崩れ | 11 チーム DEPUTY（MANAGE_SURVEYS なし） | 390x844・360x800 で公開アンケートに回答し、回覧を確認 |
| 4 | 高齢・低リテラシー | 素直 | 20 組織一般メンバー | 組織の回覧を読んで押印し、アンケートに答える |

## 本戦役の観点（下書きの可視性）: 合格

- 住民 1: ID 1〜12 の差し替え（surveys・circulations・results・bulletin threads）、検索、通知、インボックス、ダッシュボードのいずれにも、下書きの題名・本文・件数は出なかった。stats の draft は 0。下書き専用スレッドは 404。
- 住民 2: 自分の下書きは一覧・詳細で「下書き」と分かる表示で見え、設問も保存されていた。
- 住民 4: 組織で下書きは見えなかった。
- 住民 3（DEPUTY）: 回覧の下書きが一覧に見えたのは、「回覧は DEPUTY 以上に見せる」仕様どおり（実機E2E の記録と一致）。

本戦役による退行は見つからなかった。

## 本戦役の範囲外の確定不備（5 件。別行で台帳化する）

裏取りで再現を確認した。本 PR では直さない。

1. 組織の回覧板画面で行を押しても詳細が開かず、本文を読めず押印もできない（導線の欠落）。pages/organizations/[slug]/circulation.vue が CirculationList の select を受けず、CirculationDetailModal を置いていない（チーム版は置いている。モーダルも teamId 前提）。実機E2E と住民 4 で再現。
2. 回覧の一覧 API が、詳細を 403 VISIBILITY_001 で拒む相手（あて先でないメンバー・DEPUTY）にも本文（body）まで返す。例: チーム DEPUTY が GET /teams/fc-u-18/circulations で下書き回覧の body を取得でき、同じ人の詳細 GET は 403。組織でも同様。あて先でない ADMIN も詳細が 403 で、F05.2 の「回覧先＋作成者＋ADMIN」と食い違う（CirculationDocumentVisibilityResolver の CUSTOM 判定が作成者＋あて先のみ）。
3. 回覧板一覧（CirculationList）がスマホ幅（390・360）で崩れる。右側の「0/1 押印済み」と取消・削除ボタンが幅を取り、下書き行の題名が幅 0 で見えず、「下書き」「作成者名」「40分前」が 1 字ずつ縦に積まれる。
4. アンケート公開通知の actionUrl が scope なしの "/surveys/{id}" で、通知から押すとアンケート詳細ページに弾かれ、何も表示されずダッシュボードへ戻る（SurveyPublishNotificationListener）。通知から回答画面へ行けない。
5. チーム回覧板の「クイック確認を開く」案内が DEPUTY にも出るが、遷移先の confirmable-notifications は ADMIN または SEND_NOTIFICATION を要求するため、権限のない DEPUTY は押すとチームトップへ戻される（行き止まり）。

## 未実証の気づき（台帳には載せない）

- 検索 q=CD の didYouMean が "SD" を提案する。下書きの語が検索の索引・候補に入っている疑い（存在の手がかり）。
- 回覧の /circulations/{id}/recipients・/comments が、不在 ID では 404 VISIBILITY_004、存在するが見えない ID では 403 VISIBILITY_001（存在オラクル）。
- /surveys/{id}/responses/me が不在 ID でも 200 の空配列。
- 下書き保存時の通知「設問を追加して公開してください」と、詳細の「設問がないアンケートは公開できません」が、設問がある状態でも出る。
- 「必須」バッジが 390 幅で 2 行に割れる。ラジオ 20x20 など 44px 未満のタップ領域がある。
- ドロワーのチーム一覧ポップオーバーがドロワーからはみ出す。
- 一般メンバー・権限なし DEPUTY にも「アンケート作成」ボタンが出る（一般メンバーが作成できるのは仕様の可能性）。
- 「0/1 押印済み」が自分の状態か全体の進捗か読み分けにくい。
- ログイン済みで / を開くと公開トップのまま。ログイン済みで /login を直接開くと読み込みが終わらない。Hydration mismatch の警告。
- 組織メニューの「すべて表示」が /notifications へ飛ぶ。
- 403 FEATURE_GATE_001 でもダッシュボードに「サーバーエラーが発生しました」トーストが出る。error-reports が 429 で連発する。
- 「掲示板で議論する」のリンクが数字 ID（/organizations/4/bulletin）。
