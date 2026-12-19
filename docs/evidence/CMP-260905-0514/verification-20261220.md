# CMP-260905-0514 ログイン回帰の検証記録

対象sourceは `7828999f8d2ca62a295249493105f2935caeff37`。以下の旧source証拠を、後続main統合HEADの試験成功へ読み替えない。統合後のCI結果はPR #4445へ別記する。

## 静的検分・自動試験

Claudeを読み取り専用で1回起動したが、実行制限と主要テスト未読で品質ゲート未達。Codex本人が不足を補完し、要修正finding 0。追加の検分者起動は行っていない。

exact sourceの [Backend CI 49819434836](https://github.com/Mannschaft2026/mannschaft/actions/runs/49819434836) はsuccess。実XMLの対象6family計95件はfailure/error/skipすべて0（並行Service3、並行HTTP2、AuthService22、AuthSession18、備品14、駐車場36）。既存旧sourceのREDはService `07658f` が意図fail3/control39成功、HTTP `5f25` が意図fail2/control39成功。起動・fixture失敗をREDへ換算していない。旧REDの原証跡とroot採択を再確認し、重複再実行していない。

| 契約 | 裏付け |
|---|---|
| 実commit近接ログイン・0+2/9+2/10+1 | AuthConcurrentLoginFlywayIT、HTTP版。新token生存・最古失効・有効件数・lastLoginを新接続で確認 |
| fresh READ_COMMITTED・commit含む最大3試行・対象例外限定 | AuthServiceTest.LoginTransactionRetry。副作用1回・別user流用拒否を含む |
| 発行済みtoken保持・条件付きscalar revoke・後継pointer保持 | AuthSessionServiceTestの10/11/12件・0件更新・不収束、HTTP実DB競合 |
| 独立TX化の既存fixture・認可 | EquipmentTeamDetailHttpContractIT、ParkingVisitorParentScopeHttpContractIT。実filterと元期待を維持 |

## 実機E2E（2026-12-19〜20 JST）

実FE/BE・MySQL・Cookieを使用。対象loginは画面入力と送信で実行し、API補助は前提9セッション作成と結果の受動確認。

| 経路 | 画面操作と結果 |
|---|---|
| 通常login | `/login` のemail/password入力→送信200→本人dashboard。AT/RT CookieはHttpOnly・SameSite=Strict・Path=/、ローカルsecure=false |
| 近接2login | 独立2contextの送信が重複し両200。既存9→有効10、既存最古1件だけ失効、新2件有効。SQL1213発生自体は主張しない |
| 再読込 | 追加2loginの別断面後、両context再読込で本人見出し・sessions200・有効10を確認。最初の9→10断面と区別 |
| 誤passwordと回復 | 390×844で400/AUTH_001の文言を確認、loginに留まり正入力200で本人表示へ回復 |
| 匿名・別本人 | 匿名dashboard直URLはloginへ。別本人のaccount表示を確認。認証は全利用者共通のためテナント管理ロール差なし |

rootが画像を実見して採択。遷移直後のloading画像だけを最終成功の根拠にせず、後続本人見出しで確認した。dashboard全機能・長時間expiry・全認可網羅の合格は主張しない。個人値・資格情報・画面rawは公開しない。原記録のhashは[選別観測](resident-observations-20261220.json)に保持。

## 独立探索

実機後に手順・既知指摘を渡さず独立3住民を配役し、各専用contextで実施。全3目的をrootが採択。一般住民はlogin→TODO作成/完了→logout、中断住民は短時間の同一context内復帰、スマホ住民は390/360幅のlogin→個人設定へ到達した。

TODO完了と未着手ラベル、小control、旧sourceの閉鎖機能403・設定取得失敗は未実証観測として既存気づきboxへ登録する。押印履歴はmain #5967で解消済みだが、全403を同じ原因と断定しない。新確定不具合へ昇格せず、`trusted=false / observed-unverified / coveragePassed=false`を維持する。選別6画像のroot実見と原run/sourceの来歴を[選別観測](resident-observations-20261220.json)へ記録。

撤収はrootが所有プロセス・context・DB・専用scratchの停止/撤去を確認。原retained receiptを改変せず保持し、残存sourceを新検証へ流用しない。

## B0登録の限定検証と残ゲート

[登録検算](overlay-registration-checks.json)で、旧正本115/115/201件の全field保持、旧data97/97/164件の共通ID値変更0・削除0、既存差18/18/37件の同期と今回3/3/3件追加、dataのoverlay以外deepEqualを確認した。元run/source・trusted=false・未実証状態を維持する。

既存validatorのoverlay宣言部分限定検査はexit0・不正10例拒否。通常generatorは既存Phase2分類と45機能/能力集合の不一致でexit1、通常validatorと`--self-test-overlay`全体は既存CMP行数不一致L79で各exit1。snapshot同期・分類修復はこの認証修正の範囲に含めず、全体を合格にしない。新しい静的ボードUI試験は未実施。

最新main `659064a7028faefff7a20d7bc9b9ea5d6cf2cc47` の通常mergeは `073d01cb8ee2731e1be4084c361cd7e30c09bf10`。認証製品3ファイルは旧検証sourceからbytes不変。main側の監査リスナー等との統合HEAD CIと出荷判定は別ゲートであり、本証跡に新HEAD成功を先取りしない。
