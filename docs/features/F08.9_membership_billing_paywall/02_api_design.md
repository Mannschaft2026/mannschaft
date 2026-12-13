# F08.9 — 02 API設計

> money 移動は F22.1 `ConnectChargeService`/`payment.connect`/`payment.escrow` を呼ぶ。本書は membership ドメインの API（代理払い・後見切替・継続/期別・協会請求・ペイウォール・集計・領収書）を定義。
> 認可の詳細は [03_security](03_security.md)。

---

## 0. 共通

- ベースパス：`/api/v1`
- レスポンス封筒：`ApiResponse<T>`（既存規約）
- 冪等性：決済起票系は `Idempotency-Key` ヘッダ必須（Stripe idempotency_key へ橋渡し）。Webhook は `stripe_webhook_events.event_id` UNIQUE（既存）。
- **source_id 名前空間の注意（🟡2 R2-2 検分 2026-06-08）**：`escrow_transactions.source_id` の意味は呼び出し元によって異なる（P5=`payment_item_id` / P7=`team_id`）。business 冪等は `idempotencyKey`（必須・null/blank 不可）で担保しているため現状実害はないが、`findBySourceKindAndSourceId` を新規経路で使う際は名前空間の誤一致に注意。将来は `source_ref`（ドメインプレフィックス付き文字列）等での厳密化を検討する。
- 代理コンテキスト：後見切替中は `X-Proxy-For-User-Id`（子）ヘッダを付与（F14.1 `ProxyInputContextFilter` 拡張）。

---

## 1. 払い手による決済（払い手≠受益者）

### 1.1 受益者を指定して会費を決済（即時・Connect）

```
POST /api/v1/payment-items/{itemId}/checkout
Body: { beneficiaryUserId: number }
Headers: Idempotency-Key（必須）
```
- **払い手の確定**：払い手は常に `SecurityUtils.getCurrentUserId()`（＝実際にログインしている人）。**後見切替セッション中（`X-Proxy-For-User-Id` 付き）でも払い手は保護者のまま**（子になりすまさない）。この場合 `payer_relationship=GUARDIAN_PROXY` を記録し、決済が「子の自己払い」と誤読されないようにする。`beneficiaryUserId` は明示パラメータ（切替中は子＝`X-Proxy-For-User-Id` と一致を検証）。
- 認可：払い手が `beneficiaryUserId` に対し代理払い可（§03_security §2）。本人なら `beneficiaryUserId==self`。
- 処理：`ConnectChargeService.charge(MEMBERSHIP, AUTOMATIC, faceAmount, payeeConnectAccountId, payerStripeCustomerId, idempotencyKey)` を呼び、`member_payments`（PENDING→Webhook で PAID）＋`escrow_transaction_id` 連結。
- レスポンス：`ConnectCheckoutResponse { clientSecret, memberPaymentId, escrowTransactionId }`
- **再送契約**：同じ `Idempotency-Key` の再送は同じ PaymentIntent・`memberPayment` を返し、新しい決済を起票しない。Stripe confirm 前の通信断から再開できるよう、未確定の PaymentIntent では `clientSecret` も再取得して返す。`PAID` の確定は同期レスポンスではなく署名検証済み Webhook のみが行う。
- 状態照会：`GET /api/v1/payment-items/{itemId}/checkout/{memberPaymentId}` は、払い手本人または受益者本人に限り `{ memberPaymentId, status }` を返す。不在・権限外は同じ 404 とし、他人の決済有無を秘匿する。
- **受益者スコープ適格（CMP-261202-0850）**：`beneficiaryUserId` が**項目のスコープ（TEAM/ORGANIZATION）の所属者**でなければ購入できない（非所属本人・他テナント・会員のみ ON の純 SUPPORTER・退会済み・保護者の子が非所属）。判定は払い手の権原の**後**・支払い済み判定/課金/起票の**前**（支払い済みかどうかも非所属者に漏らさない）。詳細は 03_security §2.1。
- エラー：`MEMBERSHIP_PAYER_NOT_AUTHORIZED`(403・払い手の権原欠落)／`PAYMENT_ITEM_NOT_FOUND`(**404・`PAYMENT_001`**・項目の不在、または受益者がスコープ非所属。不在 ID と status・code・message が完全一致)／`MEMBERSHIP_ALREADY_PAID`(409)／`CONNECT_ACCOUNT_NOT_READY`(409)／`PAYMENT_ITEM_INACTIVE`(422)。
- **受領者 Connect 口座が READY でない場合**：払い手へは「このチーム/組織は現在お支払いの受け取り準備中です。しばらくお待ちください」と返し（払い手向け文言・04 §3）、受領者へは onboarding 督促通知（恒久/一時の別は `onboarding_status` で判定し、`DISABLED`=恒久、`PENDING/ONBOARDING/RESTRICTED`=一時）。定期監視で `is_active` な会費項目の受領口座が非 READY なものをアラート。

### 1.2 後見まとめ支払い（複数の子の会費を一括）

```
GET  /api/v1/me/payable-dues
```
- 認証ユーザーが**払える対象だけ**（本人＋後見下の子）を返す。**権原のない受益者は一切含めない**（他人の未払いを列挙させない＝IDOR 防止・03_security §2）。受益者・チーム/組織・項目・金額・期限・継続/期別区分に加え、**既に他の払い手（別の保護者/本人）が支払い済みの項目は `alreadyPaid` で示す**（共同親権の二重払い・取り違えを防ぐ）。
- レスポンス：`PayableDuesResponse { items: [{ beneficiaryUserId, beneficiaryDisplayName, scope, paymentItemId, name, faceAmount, payerSurcharge, totalCharge, dueDate, kind(ONE_TIME|RECURRING|TERM), authorizationVia, alreadyPaid: boolean, paidBy?: { userId, displayName }, paidAt? }] }`

```
POST /api/v1/payment-items/{itemId}/checkout
Body: { beneficiaryUserId: number }
Headers: Idempotency-Key（選択明細ごとに安定したキー）
```
- **まとめ払いの受益者スコープ適格（CMP-261202-0850）**：選択明細のうち、項目が不在、または受益者が項目のスコープ非所属のものは起票せず `skipped`（`skipReason=ITEM_NOT_FOUND`・**不在と非所属は同一**＝項目の存在オラクルを作らない）として結果に返す（`POST /api/v1/me/payable-dues/bulk-checkout`。結果はリクエストの項目順・`paymentItemId` キーで対応づけ）。払い手の権原欠落は項目の存否を問わず**全明細** `skipReason=NOT_AUTHORIZED`（権原は項目に依存しないため）。
- 「まとめて決済」は **1回の利用者選択・確認フロー**を意味し、Stripe上の単一 PaymentIntent を意味しない。複数受領者へ destination charge で直接着金するため、選択明細ごとに上記個別 checkout を順次起票・confirm する。1つの platform PaymentIntent を後から複数受領者へ振り分ける方式は採用しない。
- **開始前の明示同意**：確認モーダルで、決済件数・受益者/受領先・明細・合計額に加え、カード明細が複数になる可能性、順次処理であること、途中失敗時は一部だけ成功し得ること、成功済み明細は再課金せず未完了分のみ再試行することを表示する。利用者が同意するまで checkout を1件も起票しない。
- **各起票直前に再認可**（一覧取得後に権原が失効/支払い済みに変わる可能性があるため）：明細ごとに `authorizePayment(payer, beneficiary, item)` と `existsValidPaidPayment` を**都度評価**する。権原喪失/支払い済みは当該明細だけ失敗として表示し、後続を自動課金しない。
- 各明細は Payment Element で confirm し、上記状態照会を `memberPaymentId` で短時間 poll する。confirm 成功だけでは「支払い済み」と表示せず、状態が `PAID` になった明細だけ完了とする（支払済みになると未払い一覧から消えるため、`GET /me/payable-dues` は確定判定には使わない）。途中失敗時は `支払い済み / 反映待ち / 失敗 / 未処理` を区別して表示する。
- 明細ごとの `Idempotency-Key` は処理完了まで同じ値を再利用し、Webhook で `PAID` を確認した時点で破棄する。これにより画面再読込・通信再送でも二重 PaymentIntent を作らない。

---

## 2. 後見切替セッション（acting-as・年齢段階ゲート）

### 2.1 切替可能な子の一覧

```
GET /api/v1/me/guardianship/switchable-children
```
- 認証ユーザーが**後見切替できる子**（保護者リンク有効 かつ 国別ポリシーが `switchAllowed=true`）を返す。`switchAllowed=false`（自立段階）の子は **含めない**（切替封印）。
- 段階判定は `GuardianshipAgePolicy`（国別・03_security §3.1）。`stageKey` は国依存の i18n ラベルキー（日本＝`elementary`/`junior_high`、国により異なる）。
- レスポンス：`SwitchableChildrenResponse { children: [{ childUserId, displayName, stageKey, switchAllowed: true }] , blockedChildren: [{ childUserId, displayName, stageKey, switchAllowed: false, reason }] }`

### 2.2 切替開始 / 終了

```
POST   /api/v1/me/guardianship/switch
Body: { childUserId }
DELETE /api/v1/me/guardianship/switch    # 切替終了（本人へ復帰）
```
- 開始：年齢ゲート（`GuardianshipAgePolicyRegistry.forCountry(child.country_code).resolve(...).switchAllowed == true`）と保護者リンク有効を検証。成功で代理セッションを確立し、以降のリクエストに `X-Proxy-For-User-Id=childUserId` を付与（クライアントが保持）。F14.1 `proxy_input_records` に「保護者X→子Y 切替開始」を記録。
- 終了：代理コンテキスト解除・監査記録。
- エラー：`GUARDIANSHIP_SWITCH_AGE_LOCKED`(403・中学生以降)／`GUARDIANSHIP_LINK_NOT_FOUND`(403)。
- **JWT は再発行しない**（actor は保護者のまま・`subjectUserId` に子）。なりすまし防止：切替中の操作は代理として監査され、子の認証情報（パスワード変更・2FA）は**切替では操作不可**（03_security §3）。
- 用語統一：リクエスト時検証は `ProxyInputContextFilter`（F14.1・既存）の後見切替拡張で行い、Service 層は同 Filter が確立する `ProxyInputContext`（RequestScope Bean）を参照する。

### 2.3 自立移行（中学進学で切替が封じられる前後のUX）— 必須

切替が「ある日突然封印される」だけでは、それまで保護者任せだった子が**自分のアカウントにログインできない**事故が起きる。これを防ぐ移行フローを必須とする。

```
GET  /api/v1/me/guardianship/children/{childUserId}/independence-status
POST /api/v1/me/guardianship/children/{childUserId}/handover/initiate   # 引き継ぎ開始（パス設定メール送付）
```
- **進学予告**：子が国別ポリシーの「自立段階に入る直前」（`GuardianshipAgePolicy` が封印境界として返す日付の手前）になったら、保護者へ**3ヶ月前から事前通知**「◯月からお子さまが自立します。ログイン情報の引き継ぎをお願いします」。境界日もポリシーが返す（日本＝年度末、国により誕生日基準等）。
- **引き継ぎ導線**：`handover/initiate` で子のメール（無ければ保護者が子のメールを登録）へ**パスワード設定リンク**を送付（F01.9 のメール確認・パスワードリセット基盤を流用）。子は自分でパスワード/2FA を設定し、以後は本人ログイン。
- **封印の発火**：国別ポリシーの境界日（日本＝年度替わり4/1）で `switchAllowed=false` となり切替が 403。封印後も**保護者は会費の代理払いだけは継続可**（§3 の保護者リンク経由・切替なしで）。
- **未引き継ぎ時の保険**：封印時点で子がパスワード未設定なら、子のメールへ「あなたのアカウントへようこそ。パスワードを設定してください」を自動送付（取り残し防止）。保護者の会費代理払いは引き続き機能するため**会費滞納は起きない**。

#### 実装（P3c-2・2026-06-05）

- **境界日メソッド**：`GuardianshipAgePolicy.sealDate(birthDate, clock)` を追加（JP/Default 両実装）。`switchAllowed` が `false` に変わる最初の日を返す（JP＝満12歳に達する年度の翌4/1・Default＝満13歳の誕生日）。`clock` 非依存で生年月日から一意に定まる（既に封印済みの子は過去日を返す）。`resolve` の境界と整合（境界日当日に `switchAllowed=false`）。
- **`GET .../independence-status`**：`IndependenceStatusResponse { childUserId, stageKey, switchAllowed, sealDate, passwordSet }`。`passwordSet` は `users.password_hash` の有無（引き継ぎ完了の目安）。**呼び出し元が当該子の有効な保護者でない場合は 403**（`GUARDIANSHIP_LINK_NOT_FOUND`＝`MEMBERSHIP_BILLING_005`・IDOR 防止）。封印済み（`switchAllowed=false`）でも例外にせず段階・境界日・パスワード設定有無を返す（状況把握用）。生年月日解決不能の子は安全側（`switchAllowed=false`・`stageKey=independent`・`sealDate=null`）。
- **`POST .../handover/initiate`**：Body `{ childEmail? }`。子メールへパスワード設定リンクを送付（`AuthPasswordResetService.requestPasswordReset` を流用＝`PasswordResetRequestedEvent`→`EmailOutboxService.enqueue` 経由・F09.18）。**childEmail 規則**：子に既存（ルーティング可能な）メールあり×childEmail 指定 → 400（上書き拒否・`MEMBERSHIP_BILLING_006`／メール変更フローの迂回防止）。子にメールあり×指定なし → 既存メールへ送付。子にメールなし（内部プレースホルダ `*.mannschaft.internal`）×指定あり → 重複チェック（`existsByEmail`・重複は `AUTH_013`）後 `users.email` へ登録して送付。子にメールなし×指定なし → 400（`MEMBERSHIP_BILLING_006`）。**acting-as（後見切替セッション）中は 403**（保護者本人の権原で行う引き継ぎゆえ `AuthenticationCriticalOperationGuard.assertNotActingAs()` を適用・03_security §3.2 の精神）。監査は `audit_logs`（`GUARDIANSHIP_HANDOVER_INITIATED`・metadata に `registeredNewEmail`）。
#### 実装（第三波・P3c-3・2026-06-05）

自立移行の保険として日次バッチ 2 本を追加した（いずれも `Clock` 注入で date-pin テスト可能・`@SchedulerLock` で多重起動防止）。

- **進学予告バッチ**（`GuardianshipProgressionNoticeBatchService`・`guardianship-progression-notice-batch`・毎日 03:00 JST）：
  parental_consent（APPROVED）＋care_links（ACTIVE PARENT）の全 (保護者, 子) ペアをページング走査し、子の `sealDate`（境界日）を算出。
  `today ∈ [sealDate.minusMonths(3), sealDate)`（半開区間）かつ未送信の保護者へ
  「◯月からお子さまが自立します。ログイン情報の引き継ぎをお願いします」を通知する。
  チャネルは**アプリ内通知**（`NotificationHelper.notify` 正準経路・F04.11 統合インボックスに載る）＋
  **メール**（F09.18 outbox・templateKind `GUARDIANSHIP_PROGRESSION_NOTICE`・保護者メールがルーティング可能な場合のみ）。
- **封印時未設定メールバッチ**（`GuardianshipSealUnsetPasswordBatchService`・`guardianship-seal-unset-password-batch`・毎日 03:30 JST）：
  `sealDate <= today` かつ `users.password_hash` 未設定（`GuardianshipHandoverService` と同一のパスワード設定有無判定）の子へ
  パスワード設定メールを自動送付（取り残し防止）。送付は `AuthPasswordResetService.requestPasswordReset` を流用し outbox 経由。
  子のメールが内部プレースホルダ（`*.mannschaft.internal`）の場合は**送付不能としてスキップ＋件数をログに可視化**（症状を隠さない）。
- **重複送信防止**：専用テーブル `guardianship_transition_notifications`（UUIDv7・BINARY(16)・クロスドメインFKなし・Flyway V74.20260605000020）で
  `(notification_kind, recipient_user_id, child_user_id, seal_date)` を UNIQUE 化し、同一（受信者×子×境界日×種別）で 1 回限りに統制する。
  既存 notification 系には (受信者,子,境界日,種別) で 1 回限りを保証する送信記録が無く（notifications は送信ログで UNIQUE なし／
  email_outbox の idempotency_key はメールにしか効かずアプリ内通知の冪等化に使えない）ため新設。
  各バッチは「送信記録を先に保存 → UNIQUE 競合（並行/時刻境界）を `DataIntegrityViolationException` で検知 → 競合時は送信せずスキップ」で
  二重送信を物理的に排除する。
- `users.email` は NOT NULL UNIQUE ゆえ「メールなし」は内部プレースホルダ運用を前提とする（管理子アカウント本実装は将来課題）。

---

## 3. 非後見第三者への直接代理払い

第三者向けの招待・grant API は提供しない。直接支払いは本人または承認済み保護者・後見人に限定し、例外的な援助は管理者手動記録、将来の組織管理補助・免除・クレジットで扱う。

---

## 4. 継続課金（Subscription ＋ invoice 上書き）

### 4.1 加入 / 解約

```
POST   /api/v1/me/payment-methods/setup-intent      # SetupIntent 作成（off_session PM 保存・client_secret 返却）
POST   /api/v1/me/payment-methods/confirm           # confirm 済み PM を attach＋既定設定
POST   /api/v1/payment-items/{itemId}/subscribe
Body: { beneficiaryUserId, billingAnchorDay?, idempotencyKey? }   # PM は事前に上記 2EP で Customer 既定へ保存済み
DELETE /api/v1/membership-subscriptions/{id}        # 期末解約（cancel_at_period_end=true）
GET    /api/v1/me/membership-subscriptions           # 自分が払い手の継続課金一覧
GET    /api/v1/teams/{id}/membership-subscriptions    # 管理者：チームの継続課金一覧
GET    /api/v1/payment-items/{itemId}               # 項目取得（加入ページの表示用・Issue #2657）
```
- **項目取得 `GET /api/v1/payment-items/{itemId}`（CMP-261202-0850）**：閲覧可否＝加入の資格。許可は SYSTEM_ADMIN・当該スコープの ADMIN/DEPUTY_ADMIN、または本人が受益者適格、あるいは承認済み保護者として子のいずれかが受益者適格。それ以外（非所属・他テナント・会員のみ ON の純 SUPPORTER・退会済み）は 404 `PAYMENT_ITEM_NOT_FOUND`（`PAYMENT_001`）で、不在 ID と status・code・message が完全一致する（従来の 403 `COMMON_002` は廃止＝項目の存在オラクルの解消）。FE は 404 を「この会費は見つからないか、加入対象外です」として扱い、手順・カード欄を描画しない（04 §）。
- **支払い方法保存（SetupIntent 基盤・P5 第二波で新設）**：継続課金（案b）は次サイクル以降を off_session で課金するため、加入の前に PM を保存しておく必要がある。`POST /me/payment-methods/setup-intent`（`PaymentMethodService.createSetupIntent`）が認証ユーザーの Stripe Customer を get-or-create し `usage=off_session` の SetupIntent の `client_secret` を返す。FE が Stripe.js で confirm（カード直送・PCI SAQ-A・03 §1）した `payment_method_id` を `POST /me/payment-methods/confirm`（`PaymentMethodService.confirmPaymentMethod`）へ送り、PM を Customer に attach＋`invoice_settings.default_payment_method` へ設定し、`stripe_customers.default_payment_method`（V74.20260605130030 で追加）へ焼き付ける。設計書の `subscribe` ボディにあった `paymentMethodSetup: <SetupIntent結果>` は「事前に PM を Customer 既定へ保存しておく」意であり、本実装では subscribe ボディには含めず（保存済み default PM を Service 層が参照）、未保存なら `SUBSCRIPTION_PAYMENT_METHOD_NOT_SAVED`（409）で SetupIntent 導線へ誘導する。
- **`subscribe` の受益者スコープ適格（CMP-261202-0850）**：権原評価（`authorizePayment`）の後・二重加入判定/Connect 口座解決/課金/起票の前に、受益者が項目のスコープの所属者であることを検証する（`PaymentItemAccessFacade` が `@Transactional` の外で評価してから `MembershipSubscriptionService.subscribe` へ委譲）。非所属は 404 `PAYMENT_ITEM_NOT_FOUND`（`PAYMENT_001`・不在 ID と完全一致）。払い手の権原欠落は従来どおり 403 `MEMBERSHIP_PAYER_NOT_AUTHORIZED`。**解約（DELETE）は所属を要件にしない**（子の退会後も保護者が解約できる）。**今月スキップ（`POST .../skip`）も所属は要件にしないが、期末解約の予約中は 409 `SUBSCRIPTION_ENDING_AT_PERIOD_END`（`MEMBERSHIP_BILLING_026`・resume と同じ。判定は ACTIVE の確認のあと）**。**契約一覧（`GET /me/membership-subscriptions` ほか）の `nextBillingDate` は予約中は null**（利用できる期限は `validUntil`）。**再開（`POST /membership-subscriptions/{id}/resume`）は受益者適格と「ACTIVE かつ期末解約の予約なし」が必要**（判定順は 404 `SUBSCRIPTION_NOT_FOUND`〔契約不在・所有者でない。両者は status・code・message が完全一致・CMP-261203-2305〕→ 404 `PAYMENT_001`〔受益者が非適格。不在と完全一致〕→ 409 `SUBSCRIPTION_NOT_ACTIVE` → 409 `SUBSCRIPTION_ENDING_AT_PERIOD_END`。`PaymentItemAccessFacade.resume`）。**受益者が適格を失った場合（退会・除名・降格〔会員のみ ON の MEMBER→SUPPORTER〕・チーム／組織の削除・チームのアーカイブ）は、会費契約を「今の請求期間の終わり」で期末解約する**（`cancel_at_period_end=true`・`cancel_reason=ELIGIBILITY_LOST`。支払い済みの期間はそのまま使え、日割り返金はない）。再加入は新規加入し直し（予約中の契約がある間の subscribe は 409 `SUBSCRIPTION_ENDING_AT_PERIOD_END`＝`MEMBERSHIP_BILLING_026`・期末日を文言に含む。期末日の終了後に新規加入できる）。
- `subscribe`：`is_recurring=true` 項目のみ。`MembershipSubscriptionService.subscribe(...)` が払い手→受益者の代理払い権原を `PaymentAuthorizationService.authorizePayment`（SELF/GUARDIAN/GUARDIAN_PROXY）で実評価し、SetupIntent で保存した default PM・受領者 Connect 口座・`billing_anchor_day` で Stripe Subscription を作成し、`membership_subscriptions(status=PENDING)` を起票。加入時に `FeePolicyResolver(MEMBERSHIP)` で解決した `fee_policy_key` を焼き付け（遡及防止・README §4.2）。二重加入（受益者×項目に終端でないサブスク既存）は `SUBSCRIPTION_ALREADY_EXISTS`（409）。
- **charge 後 DB 失敗の補償（§11.1 同型・P5 第二波）**：初回単発 charge（`ConnectChargeService.charge`）成功後の DB 処理（`membership_subscriptions` INSERT・`member_payments` PENDING 起票・Stripe Subscription 作成）が失敗した場合、PaymentIntent / escrow は既に作成済みのため、ERROR ログ（PaymentIntent ID・idempotencyKey）を残して**例外を握りつぶさず再 throw** する。トランザクションロールバックで `member_payments` は未起票となり、escrow succeeded webhook による PAID 反映（`applyMembershipPaidByEscrow`）は突合先なしで no-op に倒れる（escrow_transaction_id で後追い調査可能）。冪等キーにより再実行時の二重 charge は Stripe 側で拒否される。
- **初回課金は単発 destination charge、Subscription は次サイクル開始（案 b・PoC 実証 2026-06-05）**：初回 invoice（`billing_reason=subscription_create`）は即 finalize されて `application_fee_amount` の固定上書き窓が無いことを PoC で実証（HTTP 400 拒否）。よって**初回会費は P1 同型の単発 destination charge（固定 `application_fee_amount`）で徴収**し、Stripe Subscription は `billing_cycle_anchor`（または `trial_end`）で**次サイクルから起動**する。これで以降の全 invoice が更新型（`subscription_cycle`）となり、全サイクルで draft 窓の固定手数料上書きが正確に通る（初回含め誤差ゼロ・escrow AUTHORIZED→CAPTURED の複式記帳を P1 流儀で全サイクル延長）。詳細＝`scripts/poc/README_f089_p5_poc.md` §0。
- **会費額の固定（price-lock）**：加入時の額面で固定する。受領者が会費を値上げしても**既存サブスクは加入時 price のまま**継続し、値上げは新規加入者のみに適用。既存者へは「会費改定のお知らせ」を確認必須通知（F04.9）で送り、「新価格で継続する／解約する」を選ばせる移行フロー（管理者が改定 price で新項目を発行→既存者に乗り換え導線）。サイレントな自動値上げはしない。**手数料パターン（`fee_policy_key`）も加入時に固定**（料率改定は新規加入のみ反映・遡及しない）。
- 解約：`cancel_at_period_end=true`（**期末まで利用可・日割り返金なし・期末前は再有効化可**）。即時解約は別途（返金は受取側 ADMIN の F22.1 フロー）。UI には**○月○日まで利用可**と日付を明記（04 §2）。
- **解約（DELETE）の手順（CMP-261203-2043・意図先行）**：`MembershipUserCancelService`（トランザクションの外の指揮役）が ①契約の存在・権原（払い手本人 or 後見保護者。無権原と不在は同じ 404 `SUBSCRIPTION_NOT_FOUND`）・状態（ACTIVE/PAST_DUE 以外と `stripe_subscription_id` 未連結は 409 `SUBSCRIPTION_NOT_ACTIVE`）を判定 → ②tx1（`MembershipUserCancelTxService.prepare`・`REQUIRES_NEW`・行ロック）で判定をやり直し（払い手・受益者が変わっていれば 404）、意図 `user_cancel_intent_id` を記録（残っていれば使い回す。ただし作成から 23 時間〔`mannschaft.payment.user-cancel.intent-reuse-within`・既定 `PT23H`。日次整合の消去期限 24 時間より短く、Stripe の冪等キーの保持期間 24 時間の内側〕を過ぎた意図は振り直す。採番は `wallClock`） → ③Stripe `cancel_at_period_end=true`（冪等キー `sub-cancel-{意図}`。再試行は同じ意図＝同じキー。Stripe が確定的なエラー〔409・429 を除く 4xx〕を返したら意図を消してから例外を返す＝再試行は新しいキーで送る。5xx・接続断・409・429 は意図を残す）→ ④tx2（`complete`・`REQUIRES_NEW`・行ロック）で意図の世代を照合し、ACTIVE/PAST_DUE を再確認して `cancel_reason=USER` で予約（`ELIGIBILITY_LOST` は上書きしない）・期末日を反映・意図を消し、払い手退会の作業行を `SUPERSEDED` にする。判定順（404 → 409）は従来どおりで、無権原・不在・他テナントでは意図も Stripe も触らない。**tx2 が失敗したら 5xx（握り潰さない）で意図は残る**（再試行・`customer.subscription.updated`・日次整合が `USER` で確定する）。意図が残っている間（解約処理中）の今月スキップ・再開は 409 `SUBSCRIPTION_CANCEL_IN_PROGRESS`（`MEMBERSHIP_BILLING_027`）で拒否する（§4.3。利用者が「解約は失敗した」と考えて行った操作が、後の確定で無通知に上書きされるのを防ぐ・アリシゼーション欠陥1）。FE は解約の 5xx・通信失敗を「失敗」と断定せず「解約を受け付けた可能性があります。しばらくしてから一覧をご確認ください」と案内する（04 §2）。tx2 の時点で契約が終端（`customer.subscription.deleted` が先に確定した等）なら意図を消して 409、意図が別の世代に振り直されていれば 500 `COMMON_999`、updated webhook が先に確定済みなら 200。tx2 の行ロックにより、Stripe 呼び出しの間に確定した CANCELLED を古い状態で上書きしない（lost update の解消）。応答 DTO・OpenAPI は変えない。
- **解約・今月スキップ・再開の認可（CMP-261203-2305）**：払い手本人、または受益者の後見保護者（`parental_consent_links=APPROVED` か `user_care_links=ACTIVE(PARENT)`。`PaymentAuthorizationService.isGuardian`）だけが操作できる。**払い手でない受益者本人（保護者が払う契約の子）は操作できない**。それ以外（第三者・スコープ ADMIN / DEPUTY_ADMIN・SUPPORTER・他テナント会員・SYSTEM_ADMIN）も含め、無権原は不在 ID と status・code・message が完全一致する 404 `SUBSCRIPTION_NOT_FOUND`（`MEMBERSHIP_BILLING_015`）を返す（旧 403 `SUBSCRIPTION_NOT_AUTHORIZED`＝`MEMBERSHIP_BILLING_018` は存在オラクルのため廃止）。退会・適格喪失による自動解約（リスナー・バッチ）はこの判定を通らない。

### 4.3 今月スキップ／再開（pause_collection・マスター確定 2026-06-04）

```
POST /api/v1/membership-subscriptions/{id}/skip     # 今月スキップ
POST /api/v1/membership-subscriptions/{id}/resume   # スキップ解除（再開）
```
- **skip**：`MembershipSubscriptionService.skip(id)` が Stripe `Subscription.update(pause_collection={behavior:'void', resumes_at: 次回サイクル+1})` を呼び、`membership_subscriptions.skip_until` に再開予定日をセット。**スキップ月は invoice が void → `invoice.paid` が発火せず `valid_until` を延ばさない**（閲覧も延びない＝ペイウォール無改修で整合・README §4.5）。`status` は `ACTIVE` のまま（解約とは独立）。
- **resume**：`pause_collection` 解除（Stripe 28.x `putExtraParam("pause_collection","")` 方式）＋`skip_until` クリア。次サイクルから通常課金・延長再開。
- 認可：払い手本人 / 受益者の後見保護者（サブスク所有権 `payer_user_id`・03 §1）。払い手でない受益者本人は不可。無権原は不在と完全一致の 404 `SUBSCRIPTION_NOT_FOUND`（`MEMBERSHIP_BILLING_015`・§4.1）。
- エラー：`SUBSCRIPTION_NOT_FOUND`（404・`MEMBERSHIP_BILLING_015`・契約不在または無権原。両者は区別しない）／`SUBSCRIPTION_NOT_ACTIVE`（409・PENDING/CANCELLED/EXPIRED ではスキップ不可）／`SUBSCRIPTION_ALREADY_SKIPPED`（409・既に skip_until セット済）／`SUBSCRIPTION_NOT_SKIPPED`（409・`MEMBERSHIP_BILLING_022`・スキップ未適用時の resume）／`SUBSCRIPTION_ENDING_AT_PERIOD_END`（409・`MEMBERSHIP_BILLING_026`・期末解約の予約中）／`SUBSCRIPTION_CANCEL_IN_PROGRESS`（409・`MEMBERSHIP_BILLING_027`・利用者の期末解約を処理中＝`user_cancel_intent_id` が残っている。CMP-261203-2043）。
- **判定順（skip・resume 共通）**：不在・無権原（404 `015`。両者を区別しない）→ ACTIVE 以外（409 `016`）→ 期末解約の予約中（409 `026`）→ 解約処理中（409 `027`）→ スキップの有無（skip は 409 `017`、resume は 409 `022`）。解約処理中の判定は必ず認可の後に置き、無権原に「処理中」の存在を漏らさない（resume は入口 `PaymentItemAccessFacade.resume` の受益者適格 404 `PAYMENT_001` も 026 判定の前）。`027` を `026` と分けるのは、`026` が確定した期末日で終わることを告げ再加入を案内する文言なのに対し、処理中は Stripe が一時的に失敗して意図だけが残る場合もあり、期末解約が確定したかがまだ分からないためである。
- **resumes_at 計算（第四波実装確定 2026-06-06）**：`current_period_end + 1 billing_interval`（MONTHLY=+1ヶ月 / YEARLY=+1年・period_end 起点・Clock 不要）。`StripePaymentProvider.pauseSubscriptionCollection(subscriptionId, resumesAtEpochSec, idempotencyKey)` に unix 秒で渡す。
- **UX（04 §2）**：「今月スキップ／解約（○月○日まで利用可）／再開」を継続課金管理に出し、**次回課金日・利用期限を明示**＋確認ダイアログ。i18n 6言語。

### 4.2 Stripe Webhook フロー（継続）

```
POST /api/v1/webhooks/stripe   （既存 StripeWebhookController を拡張）
```

| イベント | 処理 |
|---|---|
| `invoice.created` | **★固定手数料上書き（PoC で実証済 2026-06-05）**：該当 subscription の `face_amount` と焼き付けた `fee_policy_key`（F22.1 `fee_policies` で `total_fee=round(percent×face)+flat`・DEFAULT なら `round(face×0.05)`）を算出し、その invoice の `application_fee_amount` を `POST /v1/invoices/{id}` で固定上書き。**draft 窓で上書き→finalize→pay 後の charge へ確実に伝播することを実機確認済**（subscription の percent 自動計算を完全上書き）。**SDK バージョン固定条件あり**（Stripe API `2025-02-24.acacia`／stripe-java 28.2.0・basil 系では invoice にこのフィールドが無く黙殺されるため stripe-java 29.x 以降へ上げる際は機構再設計が必要）。**スキップ月（pause_collection void）は invoice 自体が void ゆえ上書き対象外** |
| `invoice.paid` | `escrow_transaction(MEMBERSHIP, CAPTURED)`＋`ledger_entries` 起票・`member_payments(PAID)` 生成・受益者の `valid_until` を1サイクル延長・`membership_subscriptions.current_period_*` 更新。**帳簿注意（PoC 実証）**：destination charge では `transfer.amount` は**額面全額**で起票され、application fee は受取側残高から別途回収される（純着金=額面−fee・「transfer=額面−fee」ではない）。`ledger_entries` の複式記帳はこの 2 段（transfer 全額＋fee 回収）を意識した起票にする |
| `invoice.payment_failed` | `membership_subscriptions.status=PAST_DUE`・払い手へ「お支払いが一時失敗しました。Stripe からのカード更新メールをご確認ください」通知（§6）・grace カウント開始・Stripe smart retries に委譲 |
| `invoice.paid`（再試行成功） | `PAST_DUE → ACTIVE` 復帰・`valid_until` を現在から1サイクル延長・ペイウォール復活 |
| `customer.subscription.deleted` | `status=CANCELLED`・以降ペイウォール失効 |

**状態遷移（継続課金）**

```
PENDING ──(初回 invoice.paid)──▶ ACTIVE
ACTIVE ──(invoice.payment_failed)──▶ PAST_DUE ──(再試行 invoice.paid)──▶ ACTIVE
PAST_DUE ──(grace 超過 = valid_until + payment_items.grace_period_days < 今日)──▶ ペイウォール失効
PAST_DUE ──(Stripe 再試行尽き subscription.deleted)──▶ CANCELLED
ACTIVE/PAST_DUE ──(期末解約 cancel_at_period_end)──▶ 期末に CANCELLED
```
- **期末解約の由来（`cancel_reason`・CMP-261203-1520）**：`USER`（払い手本人・後見保護者の明示解約。上書きしない）／`PAYER_WITHDRAWAL`（払い手の退会に伴う予約。退会取消で解除される）／`ELIGIBILITY_LOST`（受益者が適格を失った。退会取消でも戻らない＝払い手退会の予約を上書きし、作業行を SUPERSEDED にする）。`cancel_at_period_end=false` のときは NULL。
- **適格喪失による期末解約（CMP-261203-1520）**：きっかけは ①所属終了（`MembershipEndedEvent`）②所属の変更・削除（`MembershipChangedEvent` CHANGED/REMOVED）③チーム削除・組織削除・チームのアーカイブ・組織のアーカイブ（`OrganizationArchivedEvent`。スコープが論理削除・アーカイブ済みなら所属が残っていても非適格） ④「会員のみ」設定の ON 切替（`MembershipEligibilityScopeChangedEvent`）で、いずれも commit 後（`AFTER_COMMIT`・`event-pool`）に受益者（または スコープ）の ACTIVE/PAST_DUE 契約を再判定する（`MembershipEligibilityLossListener` → `MembershipEligibilityLossService`）。判定は Stripe を跨がず、契約ごとに「適格判定（tx 外）→ 発行の意図を永続化（`eligibility_cancel_intent_id`）→ Stripe `cancel_at_period_end=true`（冪等キー `sub-elig-cancel-{意図}-{試行ごとの UUID}`。試行ごとに新しい＝Stripe 側で戻されたあとの再送も実際に届く。true/false は状態として冪等なので二重の副作用はない）→ 行ロック下で DB 反映・意図の消去（`REQUIRES_NEW`）」。Stripe 先・DB 後で、Stripe 失敗時は DB の予約を変えず（意図だけが残り）次回の再判定が同じ意図・同じキーで拾い直す。Stripe 成功後に DB 確定が失敗して意図が残り、その後に受益者が適格を取り戻した場合は、Stripe へ `cancel_at_period_end=false`（冪等キー `sub-elig-revert-{意図}-{試行}`。戻したあとに契約を読み直し、DB が予約中（由来を問わない）になっていれば `sub-elig-reassert-…` の true を送り直して補償する）を発行して揃え、意図を消す（DB が払い手退会由来で予約済みなら Stripe は退会処理の予約なので戻さず意図だけ消す）。**払い手退会の取消による復旧（作業行 `RESTORING`）の最中は上書きも作業行の無効化もせず、次回の再判定へ回す**（`ApplyOutcome.RETRY_LATER`／`Outcome.DEFERRED`。復旧は Stripe を false にしてから DB を外す 2 段で、窓に入ると DB だけ予約中・Stripe は予約なしのずれが永続するため。確定側も行ロックの下で再検証する）。払い手退会由来の予約を上書きするときも Stripe へ `true` を発行し直す。意図は世代として扱う: ①復旧（`RESTORING`）の最中は `prepareIntent` が意図を作らない ②復旧の着手（`prepareRestore`）は残っている意図を消さずに新しく振り直す ③確定（`apply`）は渡された意図が契約の現在の意図と一致しなければ `RETRY_LATER`（Stripe の true のあとに復旧の false が届き、確定が復旧の DB 解除のあとに来る到着順の窓で、DB だけ予約中になるのを防ぐ。見送ったあとは次回の再判定が現在の意図で Stripe へ発行し直す）。復旧の確定が由来違いで DB を戻さなかったときは、Stripe を false にしたあとなので `withdrawal-restore-reassert-…` の true を送り直して揃える。逆順（適格喪失が先に予約済み）では、払い手退会の確定・復旧は予約の由来が `PAYER_WITHDRAWAL` のときだけ解除し、それ以外なら作業行を `SUPERSEDED` にする（退会取消で適格喪失の予約を消さない）。PAST_DUE は期末解約を予約し回収（smart retries）は継続、回収後も予約は残る。スキップ中（`pause_collection`）は pause を触らず `cancel_at_period_end` だけを立てる（Stripe の 2 属性は独立。`pause_collection` は status を変えない）。受益者に GDPR 退会が保留中なら処理しない（即時解約が優先）。**日次整合バッチ**（`MembershipEligibilityReconcileBatchService`・毎日 03:40 JST・`@SchedulerLock`）が、イベントの出ない経路（直接 UPDATE・イベント消失）を補い、さらに**収束の安全網**として、①**予約中の契約**（`cancel_at_period_end=true`＝由来を問わない、または発行の意図が残っている契約）は件数の上限・カーソルと無関係に**毎回すべて** Stripe の実状態（`retrieveSubscriptionDetail`）を突き合わせ、DB=予約中・Stripe=予約なしのずれを新しい冪等キー（`sub-elig-resync-…`）の true で収束させる（どの窓が漏れても翌日には揃う）。突き合わせは Stripe を**先に**読み（揃っている契約には書き込みもロックも掛けない）、ずれがあったときだけ**意図に載せる**: 行ロックの下で「DB=予約中・払い手退会の復旧（`RESTORING`）中でない」を再確認して意図を記録 → true を送る → 自分で作った意図なら消す（既存の意図は別の発行が使っているため消さない）。この間に復旧が着手すると復旧（`prepareRestore`）が意図を振り直すため、遅れて届く true による「DB=解除・Stripe=予約中」は痕跡（意図）として残り、次回の再判定（適格なら Stripe を false へ・非適格なら新しい意図で true を発行し DB も予約）が収束させる。突き合わせの失敗は適格の判定（払い手退会由来から ELIGIBILITY_LOST への上書きを含む）を止めない。②**未予約の契約**は適格を再判定する。Stripe 側が終端・不在（404・`incomplete_expired`）の契約には true を送らず、同じ回では再試行しない（固定接頭辞 `適格喪失[STRIPE_TERMINAL]` の WARN のみ。通常の判定でも同じ。状態が続く間は翌日以降も毎回 WARN が出る。DB 側を終端化する経路は別件）。上限（`mannschaft.payment.eligibility-reconcile.max-per-run`・既定 5,000）は**未予約の契約の評価件数**にだけ掛かり、超えた分は翌回へ回す。前回の最後に評価した契約 ID を `membership_eligibility_reconcile_cursors`（キーごとに 1 行）に永続化して翌回はその次から始め、末尾まで読み切ったら先頭へ戻す（上限ちょうどで末尾に達したときも、次の 1 件を引いて残りが無いことを確かめて先頭へ戻す）。全体には経過時間の期限（`max-duration`・既定 PT30M。`@SchedulerLock` の最大保持は 40 分）があり、**期限は 2 つの走査で分ける**: 予約中の走査は期限の 2/3（20 分）まで、未予約の走査は全体の期限まで。予約中の走査が期限で打ち切られても未予約の走査は残り時間で走る（予約中の件数が多くても、所属を失った契約の予約が飢えない）。Stripe 呼び出しの連続失敗が閾値（`max-consecutive-stripe-failures`・既定 20）を超えたときは、未予約の走査も止める。打ち切った位置はカーソルに残り、予約中の走査は残した位置の次から末尾、続けて先頭からその位置までを読む（打ち切りが続いても全契約へ届く）。**件数の限界**: Stripe の取得を 1 件 300ms と見積もると、予約中の走査は 1 回あたり約 4,000 件（ずれの無い契約は取得だけ）。予約中の契約がこの規模を超えると、1 回では全件に届かず、日をまたいで巡回するため収束が「翌日」から「数日」に延びる。その規模に近づいたら取得の並列化か期限の延長を検討する。同じスコープの契約は「スコープの存続」「『会員のみ』設定」を再判定の間キャッシュして問い合わせを減らす。スコープ単位のイベント（削除・アーカイブ・設定切替）の対象が閾値（`mannschaft.payment.eligibility.scope-inline-limit`・既定 200 件）を超える大きなスコープは、event-pool を占有しないようリスナー側では処理せず日次バッチへ委ねる（WARN ログに残る）。
- **利用者の解約の意図の収束（CMP-261203-2043）**：日次整合バッチの予約中の走査は、`user_cancel_intent_id` が残る契約も対象にする（未予約の走査からは外す）。適格の再判定より先に `MembershipUserCancelRunner.reconcileIntent` が Stripe の実状態を読み、Stripe=予約中なら行ロックの下で、読む前に控えた意図と同じ世代であることを確かめて `USER` として確定し意図を消す（払い手退会の復旧中・払い手退会の非終端の作業行・適格喪失の意図・払い手退会/適格喪失由来の予約があるときは、Stripe の true がそちらに由来しうるので確定しない）。Stripe=予約なしのままなら、記録から 24 時間（既定）を過ぎた意図だけを消して WARN を残す（それより新しい意図は tx2 の遅延・再試行を待つ）。Stripe 側が終端・不在なら `利用者解約[STRIPE_TERMINAL]` の WARN のみ。収束の失敗は適格の再判定を止めない。
- **`customer.subscription.updated`（会費側・CMP-261203-2043）**：billing（`psp_subscription_ref`）が所有しない updated のうち、`stripe_subscription_id` で会費契約が見つかるものは会費側が処理する（`MembershipSubscriptionWebhookService.handleSubscriptionUpdatedIfMembership`。どちらも所有しなければ従来どおり `RECEIVED` のまま保留＝billing の AC-83/AC-87 は不変）。所有判定はエンティティを読み込まない `exists` で行い、照合は `REQUIRES_NEW`（新しい永続化コンテキスト）で行ロックを取る（先に読み込んだ古い状態で `customer.subscription.deleted` の CANCELLED を上書きしない）。Stripe を読む<b>前</b>に利用者解約の意図を控え、payload は信用せず `retrieveSubscriptionDetail` で読み直し、行ロックの下で ①Stripe=予約中・利用者の意図が控えた世代と同じ・他由来の処理（払い手退会の復旧中・非終端の作業行・適格喪失の意図・払い手退会/適格喪失由来の予約）が無い → `USER` で確定して意図を消す（世代が違う＝振り直し・読んだ後の作成、または他由来の処理がある → 確定も警報もしない）②意図が無く、適格喪失の意図も払い手退会の非終端の作業行も無い → 由来不明のずれとして固定接頭辞 `会費契約[STRIPE_DB_DRIFT]` の ERROR とメトリクス `membership.subscription.stripe_drift{direction=stripe_ahead,origin=unknown}` を +1（DB は変えない・イベントは PROCESSED）③適格喪失の意図・払い手退会の作業行がある → そちらの処理に任せて何もしない。**警報の対象は Stripe が先行する向き（Stripe=予約中・DB=予約なし）だけ**で、逆向き（DB=予約中・Stripe=予約なし）は日次整合の突き合わせが true を送り直して収束させるため警報の対象外。Stripe の読み直しが失敗したら FAILED にして 5xx（Stripe の再送で拾い直す）。Stripe 側が終端・不在なら WARN のみ（DB の終端化は別件）。
- **通知**：払い手・受益者（別人なら両方）・スコープの管理者（ADMIN/DEPUTY_ADMIN）へ、期末日を添えて通知する（`MembershipEligibilityLossNotificationListener`。個人向けと管理者向けは別文面）。
- **grace の出所**：既存 `payment_items.grace_period_days`（V8.010・実在）を用いる。`PAST_DUE` でも `valid_until + grace_period_days >= 今日` の間はペイウォール閲覧可（既存 `existsValidPaidPayment` の判定式と同一・二重定義しない）。失効トリガーは「期限切れ」一本に統一（PAST_DUE は督促状態であって即失効ではない）。
- **smart retries の役割分担**：カード失効/残高不足の再試行・カード更新督促メールは**Stripe が自動**。Mannschaft は `invoice.payment_failed` 受信で状態反映＋アプリ内通知のみ（Stripe の dunning と二重送信しない文言調整）。
- **実装（第三波・P5-3・2026-06-05）:** `MembershipSubscriptionWebhookService`（platform Webhook）を新設し、`StripeWebhookService` が `invoice.*` / `customer.subscription.deleted` を委譲（既存 EP `POST /api/v1/webhooks/stripe` にイベント種別を追加するのみ・新 EP は作らない）。`invoice.created` は subscription を `stripe_subscription_id` で逆引きし、焼き付けた `fee_policy_key` を `FeePolicyRepository.findByPolicyKeyAndEnabledTrue`＋`FeePolicyEntity.toFeePolicy()` で復元（`FeePolicyResolver`/`PaymentFeeCalculator`/`fee_policies` は consume のみ・改変しない）→ `PaymentFeeCalculator.calculate(faceAmount, policy).applicationFeeAmount()` で price-lock 焼き付けの `face_amount` から固定手数料を算出 → `StripePaymentProvider.updateInvoiceApplicationFee`（`Invoice.update(application_fee_amount)`・stripe-java 28.2.0）で上書き。`billing_reason=subscription_cycle` かつ `draft` のみ対象（それ以外＝subscription_create / 非 draft / 対象 subscription 不在は no-op＋WARN・IGNORED）。`invoice.paid` は `escrow(MEMBERSHIP, CAPTURED)`＋`ledger_entries`（CAPTURE 借方=額面 / TRANSFER_OUT 貸方=額面−fee / FEE 貸方=fee）＋`member_payments(PAID)` を起票し、PAST_DUE→ACTIVE は `markRecovered`・ACTIVE は `current_period` 前進（PI ID 既存チェックで二重起票防止）。`invoice.payment_failed`=`markPastDue`、`customer.subscription.deleted`=`markCancelled`。
- **★上書き失敗時の再送設計（第三波で確定）:** `invoice.created` の `application_fee_amount` 上書き API が失敗した場合、ERROR ログ（invoiceId/subscriptionId/期待手数料/feePolicyKey/face）を残し `StripeWebhookRetryableException` を投げる。既存 `StripeWebhookController#handleWebhook`（platform）は F08.2 の設計で全例外を握って 200 を返すが、本例外型**のみ**は再送出して 5xx を返すよう改修した（他の F08.2 既存イベントの予期せぬ例外は従来どおり 200 で握る＝再送ストーム回避・他処理に影響なし）。これにより Stripe の at-least-once 再送（指数バックオフ）が走り、**draft 窓（約1時間）内に上書きをリトライ**できる（握り潰すと率手数料のまま finalize→pay されて折半が崩れる損失が確定するため・症状を隠さない）。記帳系（`invoice.paid` 等）の失敗も冪等ゲートが `FAILED` を再処理可と判定するため同様に再送で回復する。冪等ゲート（`event_id`）の `markFailed`/`markProcessed` は `EscrowWebhookService` と同型。
- **★PENDING→ACTIVE の活性化点（第三波で1箇所に確定）:** 案b では初回会費を単発 destination charge で徴収し Subscription は次サイクルから起動するため**初回 `invoice.paid` は発生しない**。よって PENDING→ACTIVE の発火点は「**初回単発 charge の CAPTURED**」を唯一の起点とし、`MemberPaymentService.applyMembershipPaidByEscrow`（PAID 反映時に連結 `membership_subscription_id` を戻す）→ `MembershipPaymentCaptureListener` → `MembershipSubscriptionService.activateOnInitialChargeIfPending`（行ロック＋PENDING のときのみ markActive・冪等）の 1 経路に限定する。Webhook 側（`MembershipSubscriptionWebhookService`）は `invoice.paid` で PENDING を観測しても**自前で markActive せず同じ活性化メソッドへ委譲**する（二重発火防止）。
- 冪等性：`stripe_webhook_events.event_id` UNIQUE（既存）＋ subscription 行 `PESSIMISTIC_WRITE`（`findByStripeSubscriptionIdForUpdate`/`findByIdForUpdate`）。擬似コード：

```java
@Transactional
public void onWebhook(Event ev) {
    try { webhookEventRepo.save(new StripeWebhookEventEntity(ev.getId())); }   // event_id UNIQUE 冪等ゲート
    catch (DataIntegrityViolationException dup) { return; }                    // 処理済み/処理中は即 return（握りつぶしでなく冪等）
    var sub = subscriptionRepo.lockByStripeSubscriptionId(stripeSubId);        // PESSIMISTIC_WRITE
    // ev 種別で分岐（invoice.created=手数料上書き / invoice.paid=起票・延長 / ...）。失敗は記録＋再試行、握りつぶさない
}
```
- **退避策（PoC 成立済につき不要・ただし温存）**：PoC 成立（2026-06-05・§4.4 / README §11-3）のため本線は Stripe Subscription。将来 stripe-java を 29.x（basil）以降へ上げ invoice 上書き機構が使えなくなった場合の退避余地として、`MembershipSubscriptionService` を自前バッチ実装に差し替え可能に閉じ込めておく：`@Scheduled`＋ShedLock が `status=ACTIVE AND current_period_end<=今日` を拾い off_session PaymentIntent（固定 application_fee_amount）で都度決済し、Webhook 4本のうち `invoice.created` 上書きが不要になる構成。

---

## 5. 期別課金（単発）

```
POST /api/v1/payment-items/{itemId}/checkout
Body: { beneficiaryUserId }   # itemId.type=TERM
```
- §1.1 と同経路（単発 destination charge・固定 application_fee_amount）。有効期間は `term_starts_on`〜`term_ends_on` に一致。サブスク・Webhook の invoice 上書きは不要。

---

## 6. ペイウォール判定

```
GET /api/v1/content-gates/check
Query: contentType, contentId   # 受益者はログインユーザー本人に固定（beneficiaryUserId 等の受益者指定は受け付けない・03_security §4）
```
- レスポンス：`GateCheckResponse { accessible: boolean, requiredItems: [{ paymentItemId, name, faceAmount, satisfied: boolean, payable: boolean }], titleHidden: boolean }`
- `payable`（CMP-261203-1523）：閲覧者**本人が受益者として**その項目を購入（加入）できるか。判定根拠は購入経路と同じ `PaymentBeneficiaryEligibilityGate.isBeneficiaryEligible(viewer, コンテンツの teamId, organizationId)`（「受益者は会員のみ」設定 ON では純 SUPPORTER は false、OFF では TEAM の応援者も true。03_security §2.1）。ゲートの支払い項目はコンテンツと同スコープに限られるため、判定は応答ごとに 1 回で全項目に同じ値を詰める。保護者リンク経由（子が所属）では判定しない（ペイウォールは閲覧者本人の支払いでしか解錠されないため、非所属の保護者は false）。
  - 判定するのは `accessible=false` かつ `requiredItems` が空でないロック応答だけ。`accessible=true`・SYSTEM_ADMIN／スコープ ADMIN の素通しでは判定しない。
  - 判定中の例外は `payable=false`＋エラーログ（スタックトレース付き）に倒し、ロック表示（200）を保つ（404/500 にしない）。`payable` を判定しない生成元（`PaymentGateService` 内部）では既定 false（fail-closed）。
  - `payable` は購入導線の出し分け用で認可ではない。購入の認可は従来どおり加入・決済の入口（`PaymentItemAccessFacade`）で受益者適格を課し、非適格は 404 `PAYMENT_001`。
  - FE（`PaywallLock.vue`）は `payable===true` の項目にだけ購入ボタンを出し、それ以外は案内文＋チーム／組織のページへのリンクを出す（04_ui_i18n §1）。`payable` が欠落した旧 BE の応答ではボタンが出ないため、**BE を FE より先にデプロイする**。
  - **お知らせ本文プレビューの LOCKED への流用（CMP-261205-0005）**：`GET /api/v1/{teams|organizations}/{scopeId}/announcements/{feedId}/preview`（F02.6 §4.1）の LOCKED 応答は、同じ形の `paywall`（`GateCheckResponse`。FULL は null）を返す。中身は `ContentGateAccessService#describeLock(viewer, target, gates)` が、ロックしているゲート（お知らせ自体の ANNOUNCEMENT ゲートと元ブログの POST ゲート）の**未充足項目**を paymentItemId で重複除去した和集合にし、gate-check と同じ `withPayable`（`isBeneficiaryEligible` を 1 回・例外は payable=false＋error ログ）で `payable` を詰めたもの。どちらのゲートが原因かは返さない。gate-check 自体の契約は変えない。
  - **gate-check の失敗は fail-closed（CMP-261205-0005）**：お知らせ一覧（チームのお知らせページ・ダッシュボードのウィジェット）は LOCKED の項目で gate-check を呼び、失敗時に遷移を許さない。404 `PAYMENT_015`（`PaymentErrorCode.CONTENT_NOT_FOUND`）は一覧から外し、それ以外は通知のみ（従来は catch が `accessible:true` を返す fail-open だった）。
- **存在秘匿の判定順（CMP-261125-2120）**：`contentType` は POST／ANNOUNCEMENT だけ（明示表。表外は 404）→ Resolver で実在と所有スコープを解決（POST は PROVISIONED スコープの記事、ANNOUNCEMENT は表示開始前・期限切れを不在扱い）→ **スコープの門**（チーム／組織が ACTIVE・未削除で、閲覧者に可視であること。アーカイブ済みは SYSTEM_ADMIN だけ可視）→ F00（コンテンツ）→ SYSTEM_ADMIN／スコープ ADMIN の素通し → 課金判定。どの段の拒否・例外も不在 ID と同一の 404 `PAYMENT_015`（03_security §4）。未ログインは 401 `COMMON_000`。
- 判定：`contentType,contentId` に紐づく全 `content_payment_gates` の payment_items について `existsValidPaidPayment(beneficiaryUserId, itemId)`。全充足で `accessible=true`。
- F00 連結：blog/お知らせのリゾルバ（`evaluateCustom`）が `PaymentGateService.isAccessibleByBeneficiary(viewerUserId, ref)` を内部呼び。可視性(visibility) と ペイウォール の **AND**。
- 既存の content gate 設定 API（`Team/OrganizationContentPaymentGateController`）は流用、受益者キー判定に統一。
- **先行リリース中（決済無効＝閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` OFF）は無料扱い（戦役 CMP-261201-2347 陣 A3-2）**：`PaymentGateService` の全入口（`checkAccess`・`checkAccessForPreview`・`checkAccessBatch`・`checkAccessBatchForPreview`・`findGatedContentIds`・`hasGate`）は、閉鎖中はゲートが無いコンテンツと同じ `accessible=true, titleHidden=false, requiredItems=[]` を返し、決済系テーブルを読まない（対象が不正なときの HIDDEN・可視性の 404 はそのまま）。gate-check は範囲内のブログ・お知らせの閲覧判定なので閉じない（`@AlwaysReachable`）。閉鎖キー ON では本節の契約どおり。閉鎖中は支払い項目の妥当性を見ず無料扱いで、ON に戻すと従来の fail-closed（HIDDEN）に戻る。ただし visibility=CUSTOM（有料会員限定）の可否は、閉鎖中は所有スコープの所属者（MEMBER 以上・組織は配下チームの MEMBER 以上）だけを可とし、非所属・他テナントには 404 で存在を伏せる（`ClosedPaywallAudience`。検分【高】・マスター裁可 2026-12-06）。

---

## 7. 協会→加盟チーム請求

### 支払い確定と冪等性（P7）

`POST /api/v1/teams/{teamId}/payment-requests/{id}/pay` は `Idempotency-Key` を必須とし、blank または 255 文字超を 400 とする。開始レスポンスは `PROCESSING` の PaymentIntent client secret を返し、成功 webhook を受けるまで `PAID` を返さない。同一 key は既存 attempt/PaymentIntent を返し、PROCESSING 中の別 key は 409。`payment_intent.payment_failed` は同じ PaymentIntent を再確認できるため `PROCESSING` のまま保持し、終端の `payment_intent.canceled` だけが現行 attempt を元の `SENT`/`VIEWED`/`OVERDUE` へ戻す。古い attempt の webhook は現在の request を変更しない。

PaymentIntent metadata の `paymentRequestId`/`paymentAttemptId` は webhook 相関に必須とする。metadata が P7 attempt を示すのに escrow attachment が未保存なら webhook handler は retryable 5xx を返す。

```
POST   /api/v1/organizations/{orgId}/payment-requests           # 発行（DRAFT）
PATCH  /api/v1/organizations/{orgId}/payment-requests/{id}/send # 配信（SENT・通知一斉送信）
GET    /api/v1/organizations/{orgId}/payment-requests           # 協会：自分の発行一覧・集計
GET    /api/v1/teams/{teamId}/payment-requests                  # チーム：受信した請求一覧
POST   /api/v1/teams/{teamId}/payment-requests/{id}/pay         # チーム管理者が支払い（Connect・payer=TEAM 案3）
PATCH  /api/v1/organizations/{orgId}/payment-requests/{id}/cancel
GET    /api/v1/teams/{teamId}/payment-advances                  # 立替/精算記録一覧（案3・§2.5）
POST   /api/v1/teams/{teamId}/payment-advances/{id}/confirm-settlement  # 精算確認（F04.9 確認必須通知から）
```
- 発行：`payment_requests(DRAFT)`。`send` で `ConfirmableNotificationService.send(teamAdminUserIds)`（`actionUrl`＝支払い画面・`deadlineAt`＝due_date・自動リマインド）。`PaymentRequestInboxAdapter` で inbox 集約。
- **支払い（payer=TEAM 案3・README §6.3）**：`ConnectChargeService.charge(...)` で `payer_scope_kind=TEAM`/`payee_kind=ORG`。**Stripe の課金 Customer は操作した当該チーム ADMIN 個人の `stripe_customers`**（チームの法人 Customer は持たない）。`status=PAID`・`escrow_transaction_id` 連結。
  - **Stripe Customer 解決（`getOrCreateStripeCustomer`）の挙動と既知の負債:** 操作 ADMIN の `stripe_customers` を `findByUserId` で get-or-create する（同一 ADMIN が複数回支払っても Customer は増殖しない＝find 経路）。Customer 新規作成時に Stripe へ渡す `email` は **現状プレースホルダ `"user@example.com"`** であり、ユーザーの実メールではない。これは **P1（`MemberPaymentService.getOrCreateStripeCustomer`・origin/main）と同一挙動**であり、P7 はそれを写経して整合させている（`metadata.userId` で Mannschaft ユーザーとの突合は確実に取れるため決済機能上の不具合はない）。**実メール反映は P1 側の既知負債**として別途修正対象とする（P7 単独では P1 と挙動を揃えるため変更しない）。同時に `team_payment_advances` を **`PENDING` で起票**（`payer_user_id`＝操作 ADMIN・`team_id`・`advanced_amount`＝課金額・`payment_request_id`/`escrow_transaction_id` 連結）。**領収書はチーム名義**（`on_behalf_of`＝協会）。手数料は `fee_policies`（協会請求パターン or DEFAULT・README §6.1）で解決。
- **精算確認**：チームから ADMIN へ精算（立替金の返金）が行われたら、`confirm-settlement` で `team_payment_advances.settlement_status=SETTLED`・`settled_at`・`settled_confirmed_by` を記録。精算依頼は **F04.9 確認必須通知**でチーム ADMIN（または会計担当）へ配信。
- 認可：発行＝協会 ADMIN／支払い＝当該チーム ADMIN／精算確認＝当該チーム ADMIN（03_security §1）。
- **状態遷移と支払い可否（P7 第一波で確定・2026-06-05）:** 支払い可能な状態は **`SENT`/`VIEWED`/`OVERDUE`**。期限超過（`OVERDUE`）でも実運用上は支払えるべきため**支払い可**とする。`DRAFT`（未配信）/`PAID`/`CANCELLED` からの支払いは不可（409）。取消は `DRAFT`/`SENT` のみ（`PAID` 後不可）。READY（着金口座 `payouts_enabled`）検証は**支払い時**に行う（発行時ではない・即時モードゆえ HELD にしない）。再請求は CANCELLED 後に新行を起票し旧行 `superseded_by_id` に新行を指す（**CANCELLED の行のみ supersede 可**＝循環防止）。
- **実装スコープ（P7 第一波）:** `PaymentRequestService.create/cancel/pay/findForTeam/findForOrg` と `TeamPaymentAdvanceService.createAdvance/confirmSettlement/findForTeam` をサービス層まで実装（Service UT 13＋6 件）。`pay` は設計書どおり charge 成功で `status=PAID`（webhook 厳密化は第二波の検討事項）。
- **実装スコープ（P7 第二波・2026-06-05）:** 配信 `send`・チーム閲覧 `viewByTeam`（VIEWED 遷移）・`OVERDUE` バッチ・Controller 3 本・精算確認通知を実装。
  - **配信（`send`・DRAFT→SENT）:** ORG ADMIN 権原。請求先チームの ADMIN/DEPUTY_ADMIN 全員（`UserRoleRepository.findAdminUserIdsByTeamIds` 経由＝role ドメイン・Entity 直接参照しない）へ **F04.9 確認必須通知（`ConfirmableNotificationService.send`・priority=HIGH）** を一斉配信し、戻り値の通知 ID を `confirmable_notification_id` に連結する。`deadlineAt`＝due_date の当日 23:59:59、`actionUrl`＝`/teams/{teamId}/payment-requests/{id}`。通知文言は 6 言語の `messages*.properties`（`notification.payment_request.send.title/body`・`notification.payment_request.issuer.organization`）。**DRAFT 以外の配信は `PAYMENT_REQUEST_INVALID_STATUS`(409)、受信者ゼロ（チーム ADMIN 不在）は専用の `PAYMENT_REQUEST_NO_RECIPIENTS`(409) に分離**（状態制約と体制不備を混同しない・症状を隠さない）。配信は **DRAFT のみ**（再配信なし）。
  - **VIEWED 遷移のタイミング:** チーム側の **詳細取得（`GET /teams/{teamId}/payment-requests/{id}`）で初閲覧時に `SENT→VIEWED`**（冪等・`markAsViewedIfSent`。VIEWED/OVERDUE/PAID/CANCELLED では無変化）。一覧 GET では遷移しない（個別の閲覧確定のみ VIEWED とする）。
  - **`OVERDUE` バッチ:** `PaymentRequestOverdueBatchService`・**毎日 23:30 JST**（`@Scheduled(cron="0 30 23 * * *", zone="Asia/Tokyo")`）・`@SchedulerLock`・`@BatchEndpoint(name="payment-request-overdue-batch")`・`Clock` 注入（date-pin テスト）。`due_date < today`（**当日は猶予・対象外**）かつ `SENT`/`VIEWED` を `OVERDUE` へ（`Slice` 境界ページング・Entity 側 `markAsOverdueIfDue` が二重防御）。
  - **精算確認通知:** `confirmSettlement` 成功時に協会 ADMIN（`findAdminUserIdsByOrganizationId`）へ **軽量通知（`NotificationHelper.notifyAll`・確認必須までは不要）**。文言は `notification.payment_advance.settled.title/body`。通知失敗・ADMIN 不在は補助チャネルとして握って継続（精算確定は確定済み）。
  - **Controller（3 本・認可は Service 層 `AccessControlService` で実施＝既存 payment コントローラー同様に `@PreAuthorize` を付けず薄く保つ）:** `PaymentRequestOrgController`（POST 発行 / PATCH send / PATCH cancel / GET 一覧[status フィルタ・ページング]）・`TeamPaymentRequestController`（GET 受信一覧 / GET 詳細[VIEWED 遷移] / POST pay[`Idempotency-Key` ヘッダ]）・`TeamPaymentAdvanceController`（GET 立替一覧 / POST confirm-settlement）。Response DTO は `@Builder`・camelCase 1:1。
  - **Inbox 統合（F04.11）の設計判断:** 協会請求は `send` が作る **CONFIRMABLE 通知**が `ConfirmableInboxAdapter` 経由で既にインボックスに載るため、**専用 `PAYMENT_REQUEST` ソースアダプタは追加しない**（同一請求の二重計上を避けるため・根治）。`InboxSourceType.CONFIRMABLE` の `sourceId` は Long（recipient.id）だが `payment_requests.id` は UUID で、両者を `InboxDedupeKeyResolver` で畳む共通 Long 終端キーが取れない（UUID は載らない）ことも、別ソース化を避ける技術的根拠。インボックス上の「種類」を将来 PAYMENT_REQUEST として区別したい場合は、confirmable の `source_type` 拡張（Long source_id 制約の解消が前提）を別途検討する。
- エラー：`PAYMENT_REQUEST_NOT_FOR_THIS_TEAM`(403)／`PAYMENT_REQUEST_ALREADY_PAID`(409)／`PAYMENT_REQUEST_INVALID_STATUS`(409・取消/配信の状態制約＝DRAFT 以外の配信・取消可能状態違反)／`PAYMENT_REQUEST_NO_RECIPIENTS`(409・配信先チームに ADMIN 不在＝受信者ゼロ。状態制約と分離)／`PAYMENT_REQUEST_CONNECT_NOT_READY`(409)／`PAYMENT_ADVANCE_NOT_FOUND`(404)／`PAYMENT_ADVANCE_ALREADY_SETTLED`(409)。

---

## 8. 可視化・集計・領収書

### 8.1 集計（拡張）
```
GET /api/v1/teams/{id}/payment-summary                 # 既存拡張：払い手/受益者・3区分・期別
GET /api/v1/teams/{id}/payment-items/{itemId}/payments  # 明細（払い手列・受益者列・状態）
GET /api/v1/teams/{id}/payment-items/{itemId}/payments/export  # CSV（BOM付UTF-8・既存拡張）
```
- 状態3区分：`UNPAID`/`PAID`/`EXPIRED`（`valid_until + grace_period_days < CURDATE()`）。
- 継続課金：次回請求日・`PAST_DUE` をハイライト。

### 8.2 領収書（受領者名義）
```
GET /api/v1/member-payments/{id}/receipt        # 受益者/払い手向け：会費領収書（受領者名義・金額のみ）
GET /api/v1/member-payments/{id}/receipt/pdf    # Stripe URL が無い場合の自前 PDF fallback
GET /api/v1/teams/{id}/fee-statements?period=YYYY-MM   # 受領者向け：Mannschaft 名義の月次手数料明細
GET /api/v1/teams/{id}/fee-statements/pdf?period=YYYY-MM # TEAM ADMIN向け月次手数料明細PDF
```
- 会費領収書：`PAID` かつ正金額のみ。`stripe_receipt_url`（受領者ブランド）優先、無ければ自前 PDF（F12.1）。取得者は払い手/受益者本人に限定し、不在・第三者・不適格状態はいずれも404で存在を秘匿する。税内訳/登録番号は**拡張枠**（既定非表示・`NoOpTaxPolicy`）。
- **名義の出所**：`stripe_receipt_url` の表示名は Stripe Connect onboarding 登録情報に依存し**Mannschaft からは制御不可**。自前 PDF を出す場合の名義は `organizations.name` / `teams.name`（個人運営チームは onboarding 時の屋号/法人名＝Connect 登録名に揃える）を用い、Stripe 表示名との不一致を避ける。
- 手数料明細：当月の `application_fee_amount` 合計を Mannschaft 名義で（仕入税額控除の枠・税からくり）。

---

## 9. DTO 一覧（骨子）

- `CheckoutResponse`／`BulkCheckoutResponse`／`PayableDuesResponse`
- `SwitchableChildrenResponse`
- `MembershipSubscriptionResponse { id, beneficiaryUserId, payerUserId, paymentItemId, billingInterval, status, currentPeriodEnd, cancelAtPeriodEnd, skipUntil, feePolicyKey }`
- `PaymentRequestResponse { id, issuerScope, payerScope, title, faceAmount, dueDate, status, paidAt }`
- `TeamPaymentAdvanceResponse { id, teamId, payerUserId, paymentRequestId, advancedAmount, advancedAt, settlementStatus, settledAt }`
- `GateCheckResponse`／`PaymentSummaryResponse(拡張)`／`ReceiptResponse`

---

## 10. エラーコード（`MembershipBillingErrorCode`・新規）

| コード | HTTP | 意味 |
|---|---|---|
| `MEMBERSHIP_PAYER_NOT_AUTHORIZED` | 403 | 払い手が受益者の代理払い権原を欠く |
| `GUARDIANSHIP_SWITCH_AGE_LOCKED` | 403 | 中学生以降の子は切替不可 |
| `GUARDIANSHIP_LINK_NOT_FOUND` | 403 | 有効な保護者リンクなし |
| `MEMBERSHIP_ALREADY_PAID` | 409 | 受益者×項目に有効な支払い済 |
| `CONNECT_ACCOUNT_NOT_READY` | 409 | 受領者の Connect 口座が READY でない |
| `SUBSCRIPTION_INVOICE_FEE_OVERRIDE_FAILED` | 500 | invoice 手数料上書き失敗（要再試行・監視） |
| `PAYMENT_REQUEST_NOT_FOUND` | 404 | 協会請求が見つからない（IDOR 秘匿・`MEMBERSHIP_BILLING_007`） |
| `PAYMENT_REQUEST_INVALID_STATUS` | 409 | 現在の状態では取消/配信/支払い不可（状態制約・`MEMBERSHIP_BILLING_008`） |
| `PAYMENT_REQUEST_NO_RECIPIENTS` | 409 | 配信先チームに ADMIN が居らず配信不能（受信者ゼロ・`MEMBERSHIP_BILLING_014`） |
| `PAYMENT_REQUEST_NOT_FOR_THIS_TEAM` | 403 | 請求先チーム不一致／支払い権限なし（`MEMBERSHIP_BILLING_011`） |
| `PAYMENT_REQUEST_ALREADY_PAID` | 409 | 請求が支払い済（`MEMBERSHIP_BILLING_009`） |
| `PAYMENT_REQUEST_CONNECT_NOT_READY` | 409 | 着金先（協会 Connect 口座）が未 READY（支払い時に検証・`MEMBERSHIP_BILLING_010`） |
| `PAYMENT_ADVANCE_NOT_FOUND` | 404 | 立替記録が見つからない（IDOR 秘匿・`MEMBERSHIP_BILLING_012`） |
| `SUBSCRIPTION_NOT_FOUND` | 404 | 継続課金が見つからない、または操作の権原がない（払い手本人・受益者の後見保護者以外。不在と status・code・message が完全一致・`MEMBERSHIP_BILLING_015`） |
| `SUBSCRIPTION_NOT_AUTHORIZED` | （非推奨） | 旧 403（`MEMBERSHIP_BILLING_018`）。無権原を不在と区別できる存在オラクルだったため CMP-261203-2305 で廃止し、どこからも投げない。enum と写像は互換のため残置 |
| `SUBSCRIPTION_NOT_ACTIVE` | 409 | スキップ/再開対象が ACTIVE でない |
| `SUBSCRIPTION_ALREADY_SKIPPED` | 409 | 既に今月スキップ済（skip_until セット済） |
| `ADVANCE_ALREADY_SETTLED`（実装名 `PAYMENT_ADVANCE_ALREADY_SETTLED`） | 409 | 立替が既に精算済（重複確認防止・`MEMBERSHIP_BILLING_013`） |

---

## 11. 冪等性・障害方針（根治原則）

- 決済起票：`Idempotency-Key` 必須・Stripe へ橋渡し。二重押下で二重課金しない。
- Webhook：`event_id` UNIQUE で二重処理を封じ、subscription/payment 行を悲観ロック。
- **症状を隠さない**：invoice 上書き失敗は握りつぶさず `SUBSCRIPTION_INVOICE_FEE_OVERRIDE_FAILED` を記録し再試行＋アラート（手数料取りこぼし＝Mannschaft 損失を可視化）。`reverse_transfer`/`refund_application_fee` の設定齟齬は起票時に検証。
- Connect 口座未 READY（`payouts_enabled=false`）の受領者への会費は **HELD でなくエラー返却**（即時モードゆえ保留しない）。受領者へ onboarding 督促。

### 11.1 協会請求 `pay()` の charge 成功後 DB 失敗時の補償方針（既知リスク・P7 第二波で明記）

`PaymentRequestService.pay()` は `ConnectChargeService.charge()`（Stripe PaymentIntent 作成＝外部呼び出し）→ 請求 `markAsPaid`／`team_payment_advances` 起票（DB 書き込み）を**単一トランザクション**で行う（`charge()` は `@Transactional` で呼び出し元 Tx に participate する＝`REQUIRES_NEW` ではない）。

- **構造上のリスク（正直報告）:** charge 成功（Stripe PI 作成成立）後に DB 書き込みで例外が起きると、Tx ロールバックにより **escrow 行の INSERT も巻き戻る**。Stripe の PaymentIntent は外部 HTTP 呼び出しで作成済みのため、**「Stripe では課金されたが Mannschaft 側には escrow も `payment_requests.PAID` も残らない」**孤児 PI が生じうる。
- **webhook 突合が効かない理由:** 会費（P1）は `member_payments(PENDING)` を別行で起票し escrow 行が commit されるため `payment_intent.succeeded` webhook で `findByStripePaymentIntentId` → CAPTURED → PAID 反映が後追いできる。一方 P7 `pay()` は escrow 行が pay 本体と同一 Tx でロールバックされるため、webhook（`EscrowWebhookService.applySucceeded`）が `findByStripePaymentIntentId` で対象 escrow を見つけられず **「未登録。無視します」で no-op** となる（自動リカバリ不可）。
- **対処（既知リスクとして受容＋検出可能性を確保）:** charge 後の DB 処理（`markAsPaid`／立替起票）を try-catch し、**専用 ERROR ログ（`paymentIntentId`・`requestId`・`idempotencyKey` を含む）を吐いてから例外を再 throw する**（症状を隠さずロールバックは維持）。`idempotencyKey` は `Idempotency-Key` ヘッダ（FE 由来）または未指定時に Controller が生成する UUID で、Stripe へそのまま橋渡しされる（PI の Idempotency キーと一致）。発生時は **Stripe ダッシュボードの孤児 PI を、ログに記録した `paymentIntentId`／`idempotencyKey` で特定し `requestId` の `payment_requests` と突合して運用で手動補正**（請求を PAID 化＋立替起票、または PI を返金）する。
- **将来の根治候補:** P1 と同様に「charge 前に `payment_requests` を `PENDING` 相当の中間状態で起票し、webhook で `PAID` 確定する」二段モデルへ移行すれば自動リカバリ可能になる。ただし `payment_requests` には現状 PENDING 状態語彙が無く、状態機械・FE・Inbox 連携への影響が大きいため、本波では上記の「ERROR ログ＋手動補正」を既知リスクとして受容する（Tx 設計変更は別軍議）。
