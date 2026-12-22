package com.mannschaft.app.payment.stripe;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * Stripe 決済プロバイダーインターフェース。
 * <p>
 * Stripe SDK への依存を抽象化し、テスト時にモック差し替えを可能にする。
 */
public interface StripePaymentProvider {

    /**
     * Stripe Product を作成する。
     *
     * @param name          商品名
     * @param paymentItemId 支払い項目 ID（metadata 用）
     * @return Stripe Product ID（prod_xxxxxxxxxx）
     */
    String createProduct(String name, Long paymentItemId);

    /** 継続加入の同じ永続試行で再送する Product 作成。 */
    String createProduct(String name, Long paymentItemId, String idempotencyKey);

    /**
     * Stripe Price を作成する。
     *
     * @param stripeProductId Stripe Product ID
     * @param amount          金額
     * @param currency        通貨コード（ISO 4217）
     * @return Stripe Price ID（price_xxxxxxxxxx）
     */
    String createPrice(String stripeProductId, BigDecimal amount, String currency);

    /**
     * 継続課金用の Stripe Price（{@code recurring}）を作成する（F08.9 P5・設計書 02 §4.1）。
     *
     * <p>{@link #createPrice} は一回払いの Price を作る。継続課金の Subscription には
     * {@code recurring.interval} を持つ Price が必要なため、課金周期（MONTHLY/YEARLY）を渡して別メソッドで作成する。</p>
     *
     * @param stripeProductId  Stripe Product ID
     * @param amount           金額
     * @param currency         通貨コード（ISO 4217）
     * @param billingInterval  課金周期（MONTHLY/YEARLY）
     * @return Stripe Price ID（{@code price_xxx}・{@code recurring}）
     */
    String createRecurringPrice(String stripeProductId, BigDecimal amount, String currency,
                                com.mannschaft.app.payment.BillingInterval billingInterval);

    /** 継続加入の同じ永続試行で再送する recurring Price 作成。 */
    String createRecurringPrice(String stripeProductId, BigDecimal amount, String currency,
                                com.mannschaft.app.payment.BillingInterval billingInterval, String idempotencyKey);

    /**
     * Stripe Price をアーカイブ（非アクティブ化）する。
     *
     * @param stripePriceId Stripe Price ID
     */
    void archivePrice(String stripePriceId);

    /**
     * Stripe Product をアーカイブ（非アクティブ化）する。
     *
     * @param stripeProductId Stripe Product ID
     */
    void archiveProduct(String stripeProductId);

    /**
     * Stripe Price を取得し、金額と通貨を検証する。
     *
     * @param stripePriceId Stripe Price ID
     * @return Price 情報
     */
    PriceInfo retrievePrice(String stripePriceId);

    /**
     * Stripe Customer を作成する。
     *
     * @param email ユーザーのメールアドレス
     * @param userId ユーザー ID（metadata 用）
     * @return Stripe Customer ID（cus_xxxxxxxxxx）
     */
    String createCustomer(String email, Long userId);

    /** 通知クレジット専用の組織 Customer を冪等に作成する。 */
    String createNotificationCreditCustomer(Long organizationId, String idempotencyKey);

    /**
     * Stripe Checkout Session を作成する（一回払い）。
     *
     * @param stripePriceId      Stripe Price ID
     * @param stripeCustomerId   Stripe Customer ID
     * @param memberPaymentId    支払い記録 ID（metadata 用）
     * @param successUrl         決済成功後の遷移先 URL
     * @param cancelUrl          決済キャンセル時の遷移先 URL
     * @return Checkout Session 情報
     */
    CheckoutSessionInfo createCheckoutSession(String stripePriceId, String stripeCustomerId,
                                              Long memberPaymentId, String successUrl, String cancelUrl);

    /** チーム大会費を直接受領する、現在のStripeプラットフォーム口座ID。 */
    String retrieveTeamTournamentPlatformAccountId();

    /** チーム大会費専用: 承認済み試行の同じキーで Checkout を作成する。 */
    CheckoutSessionInfo createTeamTournamentCheckoutSession(String stripePriceId, String stripeCustomerId,
            Long memberPaymentId, String successUrl, String cancelUrl, String idempotencyKey);

    /** 作成済みチーム大会費 Checkout を取得する。 */
    TeamTournamentCheckoutSessionInfo retrieveTeamTournamentCheckoutSession(String sessionId);
    record TeamTournamentCheckoutSessionInfo(String sessionId, String checkoutUrl, java.time.Instant expiresAt,
                                             String sessionStatus, String paymentStatus, String paymentIntentStatus) { }

    /** 承認済みの円額と購入単位の冪等キーを指定して通知クレジット Checkout を作成する。 */
    CheckoutSessionInfo createNotificationCreditCheckoutSession(long priceJpy, String stripeCustomerId,
                                                                Long notificationCreditPurchaseId,
                                                                String successUrl, String cancelUrl,
                                                                String idempotencyKey);

    /**
     * Stripe Refund（全額返金）を実行する。
     *
     * @param stripePaymentIntentId Stripe Payment Intent ID
     * @param memberPaymentId       支払い記録 ID（metadata 用）
     * @param refundedBy            返金操作者のユーザー ID（metadata 用）
     * @return Stripe Refund ID（re_xxxxxxxxxx）
     */
    String createRefund(String stripePaymentIntentId, Long memberPaymentId, Long refundedBy);

    /** 確定済み Charge の返金可能残額を最小通貨単位で取得する。 */
    RefundableCharge retrieveRefundableCharge(String stripePaymentIntentId);

    /** 承認した PaymentIntent・明示額で返金し、同一試行の再送は同じ Stripe 冪等キーを使う。 */
    ExplicitRefund createExplicitRefund(String stripePaymentIntentId, long amountMinor, Long memberPaymentId,
                                        Long refundedBy, String idempotencyKey);

    record RefundableCharge(String paymentIntentId, String chargeId, long capturedMinor,
                            long refundedMinor, String currency, String transferId) {
        public long remainingMinor() { return capturedMinor - refundedMinor; }
    }

    record ExplicitRefund(String refundId, String status) { }

    /** 送信結果不明時、試行固有 metadata に一致する Stripe Refund を照合する。 */
    java.util.Optional<ExplicitRefundDetails> findExplicitRefund(String paymentIntentId, String attemptKey);

    /** Stripe Refund の状態・元 Charge・額を照合する。 */
    ExplicitRefundDetails retrieveExplicitRefund(String refundId);

    record ExplicitRefundDetails(String refundId, String status, String paymentIntentId, String chargeId,
                                 long amountMinor, String currency, String attemptKey, String memberPaymentId, String refundedBy) { }


    /**
     * Stripe Checkout Session の状態を取得する（手動再同期用）。
     *
     * @param stripeCheckoutSessionId Stripe Checkout Session ID
     * @return Session の状態情報
     */
    SessionStatusInfo retrieveSessionStatus(String stripeCheckoutSessionId);

    /**
     * Stripe Webhook の署名を検証し、イベントペイロードをパースする。
     *
     * @param payload    生リクエストボディ
     * @param sigHeader  Stripe-Signature ヘッダー
     * @return パースされたイベント情報
     */
    WebhookEventInfo constructEvent(String payload, String sigHeader);

    // ========================================
    // F22.1 謝礼決済 Connect（P2-a・設計書 02 §8。既存メソッドは破壊しない追加）
    // ========================================

    /**
     * Stripe Connect Express アカウントを作成する（受領者の口座）。
     *
     * @param country   ISO 3166-1 alpha-2 国コード（例: {@code "JP"}）
     * @param scopeKind 受領主体の種別（USER/TEAM/ORG・metadata 用）
     * @param scopeId   受領主体の論理 ID（metadata 用）
     * @return Stripe Connect アカウント ID（{@code acct_xxx}）
     */
    String createConnectAccount(String country,
                                com.mannschaft.app.payment.connect.ScopeKind scopeKind,
                                Long scopeId);

    /**
     * Connect アカウントの hosted onboarding（account_onboarding）リンクを作成する。
     *
     * @param stripeAccountId Connect アカウント ID（{@code acct_xxx}）
     * @param returnUrl       onboarding 完了後の戻り URL
     * @param refreshUrl      リンク失効時の再発行 URL
     * @return AccountLink 情報（onboarding URL と失効時刻）
     */
    AccountLinkInfo createAccountLink(String stripeAccountId, String returnUrl, String refreshUrl);

    /**
     * Connect アカウントの最新状態を取得する（status 同期用）。
     *
     * @param stripeAccountId Connect アカウント ID（{@code acct_xxx}）
     * @return Connect アカウント状態
     */
    ConnectAccountInfo retrieveConnectAccount(String stripeAccountId);

    /**
     * Destination Charge の PaymentIntent を作成する（設計書 02 §5.1 / §8）。
     *
     * <p>{@code transfer_data.destination} ＋ {@code on_behalf_of} を受取側 Connect アカウントに設定し、
     * {@code application_fee_amount} で Mannschaft 手数料を控除する。{@code capture_method} は
     * {@link CaptureMethod#MANUAL}（謝礼・与信→後で capture）/ {@link CaptureMethod#AUTOMATIC}
     * （会費・即時 capture）で分岐する。返り値 {@code clientSecret} は支払者が Stripe.js で
     * confirm（カード直送・PCI SAQ-A）するために必要（設計書 03 §1）。</p>
     *
     * @param chargeAmountMinor   課金額（最小通貨単位の整数・額面+支払手数料）
     * @param currency            通貨コード（ISO 4217・例 {@code "jpy"}）
     * @param payerCustomerId     支払者の Stripe Customer ID（{@code cus_xxx}）
     * @param applicationFeeMinor Mannschaft 徴収手数料（最小通貨単位の整数）
     * @param destinationAccountId 受取側 Connect アカウント ID（{@code acct_xxx}）
     * @param captureMethod       capture 方式（MANUAL / AUTOMATIC）
     * @param idempotencyKey      冪等性キー（設計書 02 §9）
     * @return PaymentIntent 情報（id / clientSecret / status）
     */
    PaymentIntentInfo createDestinationPaymentIntent(long chargeAmountMinor, String currency,
                                                     String payerCustomerId, long applicationFeeMinor,
                                                     String destinationAccountId, CaptureMethod captureMethod,
                                                     String idempotencyKey);

    /**
     * PaymentIntent に業務相関 metadata を設定して作成する。
     *
     * <p>既存の呼出し互換性を保つため通常の destination charge は空 metadata を渡す。metadata は機密値を
     * 含めず、webhook で業務レコードを特定する UUID 等に限定する。</p>
     */
    default PaymentIntentInfo createDestinationPaymentIntent(long chargeAmountMinor, String currency,
                                                               String payerCustomerId, long applicationFeeMinor,
                                                               String destinationAccountId,
                                                               CaptureMethod captureMethod,
                                                               String idempotencyKey,
                                                               Map<String, String> metadata) {
        return createDestinationPaymentIntent(chargeAmountMinor, currency, payerCustomerId, applicationFeeMinor,
                destinationAccountId, captureMethod, idempotencyKey);
    }

    /**
     * Destination Charge の PaymentIntent を作成し、保存済み PaymentMethod で<b>server-side off-session 即時確定</b>する
     * （F08.9 P5 継続課金の初回会費・R2-1 根治・設計書 02 §4.1）。
     *
     * <p>{@link #createDestinationPaymentIntent} は PaymentMethod 無し・未 confirm の PI を作るため、FE が
     * カード入力で on-session confirm する P1 では機能するが、P5 の継続課金は「保存済み既定 PM での off-session 課金」
     * であり FE は confirm しない。本メソッドは {@code setPaymentMethod(pm)}＋{@code setConfirm(true)}＋
     * {@code setOffSession(true)} を加えて<b>サーバ側で即時確定</b>する。{@code transfer_data.destination}・
     * {@code on_behalf_of}・{@code application_fee_amount}・{@code capture_method} は {@link #createDestinationPaymentIntent}
     * と同一（会費は {@link CaptureMethod#AUTOMATIC}）。確定が成功すると Stripe から {@code payment_intent.succeeded}
     * webhook が飛び、既存 {@link com.mannschaft.app.payment.escrow.EscrowWebhookService} 経路で AUTHORIZED→CAPTURED 化＋
     * 複式記帳が行われる（escrow は呼び出し側で AUTHORIZED 起票・二重記帳しない・P1 流儀と整合）。</p>
     *
     * <p><b>3DS/カード拒否（症状を隠さない・R2-1）:</b> off-session confirm が {@code authentication_required}
     * （off-session では 3DS 実行不能）/{@code card_declined} 等で失敗した場合、Stripe 側で確定した PI が残らないよう
     * 当該 PI を cancel（孤児を作らない）したうえで {@link OffSessionConfirmationException} を投げる。呼び出し側は
     * これを専用業務エラー（MEMBERSHIP_BILLING_023・402）へ変換し、Stripe 例外を握り潰さない。</p>
     *
     * @param chargeAmountMinor    課金額（最小通貨単位の整数・額面+支払手数料）
     * @param currency             通貨コード（ISO 4217・例 {@code "jpy"}）
     * @param payerCustomerId      支払者の Stripe Customer ID（{@code cus_xxx}）
     * @param applicationFeeMinor  Mannschaft 徴収手数料（最小通貨単位の整数）
     * @param destinationAccountId 受取側 Connect アカウント ID（{@code acct_xxx}）
     * @param captureMethod        capture 方式（会費は AUTOMATIC）
     * @param paymentMethodId      off-session 確定に用いる保存済み PaymentMethod（{@code pm_xxx}）
     * @param idempotencyKey       冪等性キー（設計書 02 §9）
     * @return 確定後の PaymentIntent 情報（id / clientSecret / status＝通常 {@code succeeded}）
     * @throws OffSessionConfirmationException off-session confirm がカード認証要求/拒否で失敗した場合（PI は cancel 済み）
     */
    PaymentIntentInfo createAndConfirmDestinationPaymentIntent(long chargeAmountMinor, String currency,
                                                              String payerCustomerId, long applicationFeeMinor,
                                                              String destinationAccountId, CaptureMethod captureMethod,
                                                              String paymentMethodId, String idempotencyKey);

    /**
     * off-session の即時確定（{@link #createAndConfirmDestinationPaymentIntent}）が、カードの追加認証要求
     * （{@code authentication_required}）またはカード拒否（{@code card_declined} 等）で成立しなかったことを表す
     * 非チェック例外（R2-1）。
     *
     * <p>{@code stripeErrorCode} は Stripe のエラーコード（例 {@code authentication_required}）。確定前の
     * PaymentIntent はプロバイダ側で cancel 済み（孤児を残さない）。呼び出し側はこれを業務エラー
     * （MEMBERSHIP_BILLING_023・402）へ変換し、症状を隠さず払い手へ「カード再認証/別カード登録」を促す。</p>
     */
    class OffSessionConfirmationException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient String stripeErrorCode;

        public OffSessionConfirmationException(String stripeErrorCode, String message, Throwable cause) {
            super(message, cause);
            this.stripeErrorCode = stripeErrorCode;
        }

        /** Stripe のエラーコード（例 {@code authentication_required}/{@code card_declined}）。null 可。 */
        public String getStripeErrorCode() {
            return stripeErrorCode;
        }
    }

    /**
     * manual-capture の PaymentIntent を確定（capture）する（設計書 02 §5.3 / §8）。
     *
     * <p>{@code capture_method='manual'} で与信済み（{@code requires_capture}）の PaymentIntent を確定する。
     * capture と同時に {@code transfer_data.destination} への送金（{@code application_fee_amount} 控除後）が
     * 起こり、Mannschaft は資金を保持しない（Destination Charge・README §1.0）。</p>
     *
     * <p>{@code idempotencyKey="capture-{escrowId}"} を渡し、ネットワーク再送でも二重 capture を Stripe 側で
     * 拒否する（札行 PESSIMISTIC_WRITE ロックとの二重防御・設計書 02 §5.3）。返り値は確定後の
     * {@link PaymentIntentInfo}（{@code status} は通常 {@code succeeded}）。</p>
     *
     * @param paymentIntentId 対象 PaymentIntent ID（{@code pi_xxx}・{@code requires_capture}）
     * @param idempotencyKey  冪等性キー（{@code capture-{escrowId}}・設計書 02 §9）
     * @return capture 後の PaymentIntent 情報（id / clientSecret / status）
     */
    PaymentIntentInfo captureManualPaymentIntent(String paymentIntentId, String idempotencyKey);

    /**
     * manual-capture の PaymentIntent を<b>部分額</b>で確定（capture）する
     * （F03.11.1 募集キャンセル料の徴収・設計書 §4.2 / §4.3 / §3.5.3）。
     *
     * <p>与信額のうち {@code amountToCaptureMinor} だけを確定し、残額は Stripe が自動的に解放する
     * （部分キャプチャの残額自動解放・§4.1-1）。解放のための API を別途呼ぶ必要はない。
     * 部分キャプチャ後に差額を追加キャプチャすることはできないため、キャプチャは 1 回で決め切る（§4.1-2）。</p>
     *
     * <p>{@code applicationFeeAmountMinor} を渡すと Capture 時に運営手数料を明示的に上書きする
     * （{@code A_eff = min(A, F)}・§3.5.3）。{@code null} を渡した場合は PaymentIntent 作成時の額のまま。</p>
     *
     * <p>既存の 2 引数版（全額キャプチャ）はシグネチャを変えずに残す（呼び出し元を壊さない・§4.2）。</p>
     *
     * @param paymentIntentId           対象 PaymentIntent ID（{@code pi_xxx}・{@code requires_capture}）
     * @param amountToCaptureMinor      確定する額（最小通貨単位・与信額以下であること・§4.1-3）
     * @param applicationFeeAmountMinor 上書きする運営手数料（最小通貨単位・{@code null} なら上書きしない）
     * @param idempotencyKey            冪等性キー（{@code canfee-{cancellationRecordId}}・§7.1）
     * @return capture 後の PaymentIntent 情報（id / clientSecret / status）
     */
    PaymentIntentInfo captureManualPaymentIntent(
            String paymentIntentId, long amountToCaptureMinor,
            Long applicationFeeAmountMinor, String idempotencyKey);

    /**
     * 既存 PaymentIntent を retrieve し、支払者本人へ返すための {@code clientSecret} を取得する
     * （F22.1 第二陣・札主の決済確認 EP・設計書 02 §1 行#8 / 03 §1）。
     *
     * <p>謝礼の与信（{@link #createDestinationPaymentIntent}）は応募成立リスナが事前起票するため、札主の
     * 決済確認画面（同期 GET）が {@code clientSecret} を後から取得するには、escrow が保持する PaymentIntent ID
     * から Stripe で {@code PaymentIntent.retrieve} して {@code client_secret} を引く必要がある（escrow には
     * {@code client_secret} を保存しない・PCI SAQ-A・03 §1）。返り値の {@code clientSecret} は<b>支払者本人のみ</b>へ
     * 返し、ログに出さない（03 §10）。</p>
     *
     * <p>{@code status} も併せて返し、呼び出し側が「未 confirm（{@code requires_confirmation}/
     * {@code requires_action}）か、既に与信確定（{@code requires_capture}）か、capture 済み（{@code succeeded}）か」を
     * 判断できるようにする（与信確定後に確認画面を出さないなどの分岐）。Stripe 通信失敗は症状を隠さず
     * {@link com.mannschaft.app.payment.connect.ConnectPaymentErrorCode#STRIPE_API_ERROR}（500）で投げる。</p>
     *
     * @param paymentIntentId 対象 PaymentIntent ID（{@code pi_xxx}）
     * @return PaymentIntent 情報（id / clientSecret / status）
     */
    PaymentIntentInfo retrievePaymentIntentClientSecret(String paymentIntentId);

    /**
     * 与信を取消す（capture 前の PaymentIntent.cancel・設計書 02 §6 / §8）。
     *
     * <p>札下げ / hold 失効 / 72h 猶予超過などで与信を取り消す。capture 後は対象外（返金で対応）。</p>
     *
     * @param paymentIntentId 対象 PaymentIntent ID（{@code pi_xxx}）
     * @param idempotencyKey  冪等性キー（{@code cancel-{escrowId}}・設計書 02 §9）
     */
    void cancelAuthorization(String paymentIntentId, String idempotencyKey);

    /**
     * Connect（Destination Charge）の返金を実行する（設計書 02 §6.1・設定A）。
     *
     * <p>capture 済みの謝礼/会費を返金する。{@code reverse_transfer=true} で<b>返金原資を受取側 Connect
     * 残高から戻す</b>ため Mannschaft は立替・自社負担しない。{@code refund_application_fee=false} で
     * <b>徴収済み Mannschaft 手数料は返金しない</b>（設定A・マスター確定）。Stripe 決済手数料（≈3.6%）は
     * Stripe 仕様上そもそも返らない（規約・決済画面で事前周知済・03 §10）。</p>
     *
     * <p>金を動かすのは Stripe であり、Mannschaft 側は自前の逆仕訳を作らない（{@code refunds}/{@code ledger_entries}
     * は記録・監査のみ・設計書 02 §6.1）。{@code idempotencyKey="refund-{escrowId}-{seq}"} で部分返金の連番ごとに
     * 二重返金を Stripe 側でも拒否する（設計書 02 §9・既存全額 {@link #createRefund(String, Long, Long)} とは
     * 別メソッドで非破壊に追加）。</p>
     *
     * <p><b>支払者負担モデル（マスター確定・2026-06-03 改訂）:</b> 全額返金で支払者へ戻す額は
     * <b>受取側が実際に受け取った正味＝transferAmount（{@code amount − application_fee}）</b>であり、
     * 支払者上乗せ手数料（2.5%）は戻らない。Mannschaft±0・受取側±0 を同時に満たすため
     * <b>{@code reverse_transfer=false}</b>（比例 reverse の取りこぼしを避ける）で支払者へ {@code amountMinor}
     * を返金し、送金の巻き戻しは {@link #reverseTransfer} で<b>明示的に同額</b>行う（decouple 方式）。
     * {@code refund_application_fee=false}（1.4% keep）は維持する。比例 reverse（{@code reverse_transfer=true}）
     * では送金の巻き戻し額が返金額と一致せず Mannschaft が持ち出しになるため採用しない（設計書 02 §6.1）。</p>
     *
     * @param paymentIntentId      返金対象 PaymentIntent ID（{@code pi_xxx}・capture 済み）
     * @param amountMinor          支払者へ戻す返金額（最小通貨単位・transferAmount ベースの部分/全額）
     * @param reason               返金理由（{@code requested_by_customer}/{@code duplicate}/{@code fraudulent} 等）
     * @param reverseTransfer      受取側 Connect 残高から比例 reverse するか（支払者負担モデルでは {@code false}）
     * @param refundApplicationFee 徴収済み application_fee を返金するか（設定A では {@code false}）
     * @param idempotencyKey       冪等性キー（{@code refund-{escrowId}-{seq}}・設計書 02 §9）
     * @return Connect 返金情報（refundId / status）
     */
    ConnectRefundInfo createConnectRefund(String paymentIntentId, long amountMinor, String reason,
                                          boolean reverseTransfer, boolean refundApplicationFee,
                                          String idempotencyKey);

    /** 手動承認済み試行の復旧に必要な metadata を Stripe 側にも固定する。 */
    ConnectRefundInfo createConnectRefund(String paymentIntentId, long amountMinor, String reason,
                                          boolean reverseTransfer, boolean refundApplicationFee,
                                          String idempotencyKey, java.util.Map<String, String> metadata);

    /** 同一試行 metadata を持つ既存返金・明示巻戻しを読み取る。外部書込みは行わない。 */
    record EscrowRefundDetails(String refundId, String status, String paymentIntentId, String chargeId,
                               long amountMinor, String currency, String transferReversalId,
                               java.util.Map<String, String> metadata) { }
    record EscrowReversalDetails(String reversalId, String transferId, long amountMinor, String currency,
                                 java.util.Map<String, String> metadata, String sourceRefundId) {
        public EscrowReversalDetails(String reversalId, String transferId, long amountMinor, String currency,
                                     java.util.Map<String, String> metadata) {
            this(reversalId, transferId, amountMinor, currency, metadata, null);
        }
    }
    java.util.Optional<EscrowRefundDetails> findEscrowRefund(String paymentIntentId, String attemptId);
    EscrowRefundDetails retrieveEscrowRefund(String refundId);
    java.util.Optional<EscrowReversalDetails> findEscrowReversal(String transferId, String attemptId);
    EscrowReversalDetails retrieveEscrowReversal(String transferId, String reversalId);

    /**
     * Destination Charge の PaymentIntent に紐づく Stripe Transfer ID（{@code tr_xxx}）を解決する
     * （支払者負担モデルの decouple 返金・設計書 02 §6.1）。
     *
     * <p>capture（Destination Charge）時に受取側 Connect 口座へ送られた送金（Transfer）の ID を
     * {@code PaymentIntent → latest_charge → charge.transfer} の経路で取得する。送金が存在しない
     * （未 capture / transfer_data 未設定など）場合は {@code null} を返す。</p>
     *
     * @param paymentIntentId 対象 PaymentIntent ID（{@code pi_xxx}・capture 済み）
     * @return Stripe Transfer ID（{@code tr_xxx}）。解決不能なら {@code null}
     */
    String resolveTransferIdFromPaymentIntent(String paymentIntentId);

    /** Stripe Transfer の実際の destination account を照会する。 */
    String retrieveTransferDestination(String transferId);


    /**
     * {@link #retrieveChargeProcessingFee} が「balance_transaction が未確定（{@code pending}）で実手数料を
     * まだ取得できない」ことを表す番兵値（{@code -1}・F22.1 §6.3 第二陣 C1）。
     *
     * <p>capture 後の charge は通常即座に balance_transaction が確定（{@code available}）し正の {@code fee} が
     * 立つが、返金直後や少額・特殊カードでごく稀に確定が遅延する。その場合に 0（手数料ゼロ）と誤認すると
     * 未回収残高を取りこぼすため、0 と明確に区別できる負の番兵を返す（症状を隠さない・後続バッチで補完可能）。
     * 呼び出し側は本値を検知したら残高計上をスキップしリコンシリエーション（§6.3）に委ねる。</p>
     */
    long PROCESSING_FEE_PENDING = -1L;

    /**
     * 元 charge（Destination Charge）の Stripe 決済手数料（{@code balance_transaction.fee}・minor・正値）を取得する
     * （F22.1 §6.3 第二陣 C1・ModeB 返金の真値台帳化）。
     *
     * <p>ModeB 返金では支払者へ満額返金し {@code refund_application_fee:true} で application_fee を返金するため、
     * <b>Stripe は元取引の決済手数料（≈369・minor）を返さない</b>。これが Mannschaft の真の一時負担額であり、
     * 受取側（payee）から回収すべき額である。{@code PaymentIntent.retrieve(id, expand=[latest_charge.balance_transaction])}
     * で展開した {@code charge.balance_transaction.fee} を返す（Destination Charge は platform 上に balance_transaction が
     * 立つため platform 文脈の retrieve でよい）。</p>
     *
     * <p><b>未確定（pending）の扱い（症状を隠さない・正直設計）:</b> balance_transaction がまだ確定していない
     * （{@code status='pending'}）／latest_charge・balance_transaction が解決できない場合は、0（手数料ゼロ）と
     * 誤認させず {@link #PROCESSING_FEE_PENDING}（{@code -1}）を返す。呼び出し側は残高計上をスキップし、後続の
     * リコンシリエーション（§6.3）で補完する。Stripe 通信失敗は握り潰さず
     * {@link com.mannschaft.app.payment.connect.ConnectPaymentErrorCode#STRIPE_API_ERROR}（500）で上申する。</p>
     *
     * @param paymentIntentId 元取引の PaymentIntent ID（{@code pi_xxx}・capture 済み）
     * @return Stripe 決済手数料（minor・正値）。未確定/未取得なら {@link #PROCESSING_FEE_PENDING}（{@code -1}）
     */
    long retrieveChargeProcessingFee(String paymentIntentId);

    /**
     * 受取側 Connect 口座への送金を<b>明示的に</b>巻き戻す（{@code TransferReversal}・支払者負担モデル・設計書 02 §6.1）。
     *
     * <p>{@link #createConnectRefund}（{@code reverse_transfer=false}）で支払者へ返金した額と<b>同額</b>を
     * 受取側送金から巻き戻すことで「Mannschaft±0」「受取側±0（受け取った分だけ戻す）」を同時達成する
     * （比例 reverse の取りこぼし回避）。{@code idempotency_key} で再送時の二重巻き戻しを Stripe 側でも拒否する。</p>
     *
     * @param transferId     対象 Stripe Transfer ID（{@code tr_xxx}・{@link #resolveTransferIdFromPaymentIntent} で解決）
     * @param amountMinor    巻き戻し額（最小通貨単位・支払者へ戻す額と同額）
     * @param idempotencyKey 冪等性キー（{@code reversal-{escrowId}-{seq}}・設計書 02 §9）
     */
    void reverseTransfer(String transferId, long amountMinor, String idempotencyKey);

    /** 手動返金時の明示巻戻しを元の試行へ紐付ける。 */
    void reverseTransfer(String transferId, long amountMinor, String idempotencyKey,
                         java.util.Map<String, String> metadata);

    // ========================================
    /** 決済に使わず、完了時にも Customer へ自動保存しない通知カード登録を開始する。 */
    SetupIntentInfo createNotificationCardSetup(String registrationId);

    NotificationCardSetup getNotificationCardSetup(String setupId);

    NotificationCardMethod getNotificationCardMethod(String paymentMethodId);

    /** 確認済み SetupIntent から得たカードを、通知専用 Customer にだけ紐付ける。 */
    void attachNotificationCardMethod(String paymentMethodId, String customerId, String registrationId);

    record NotificationCardSetup(String registrationId, String customerId, String status, String paymentMethodId) {}

    /** 保存や監査には利用せず、カードの照合と画面上の末尾表示だけに使う。 */
    record NotificationCardMethod(String customerId, String type, String brand, String last4) {}

    // F08.9 P5 継続課金（SetupIntent 基盤＋Subscription・設計書 02 §4.1。既存メソッドは破壊しない追加）
    // ========================================

    /**
     * off_session 再利用用の SetupIntent を作成する（設計書 F08.9 02 §4.1）。
     *
     * <p>継続課金（案b）は次サイクル以降を off_session（カード保持者不在）で課金するため、加入前に
     * SetupIntent でカードを保存する。{@code usage=off_session} で「将来の自動課金に使う PM」として登録する。
     * 返り値 {@code clientSecret} を払い手本人へ返し、FE が Stripe.js で confirm（カード直送・PCI SAQ-A・03 §1）する。</p>
     *
     * @param customerId 払い手の Stripe Customer ID（{@code cus_xxx}）
     * @return SetupIntent 情報（id / clientSecret / status）
     */
    SetupIntentInfo createSetupIntent(String customerId);

    String createApprovedMembershipCustomer(String email, Long userId, String idempotencyKey);

    SetupIntentInfo createApprovedMembershipSetupIntent(String customerId, String idempotencyKey);

    CompletedSetupIntent inspectMembershipSetupIntent(String setupIntentId);

    void setApprovedMembershipDefault(String customerId, String paymentMethodId, String idempotencyKey);

    record CompletedSetupIntent(String customerId, String paymentMethodId, String status) {}

    /**
     * confirm 済みの PaymentMethod を Customer に attach し、既定（invoice の default_payment_method）に設定する
     * （設計書 F08.9 02 §4.1）。
     *
     * <p>FE で SetupIntent を confirm して得た {@code payment_method_id} を、(1) {@link com.stripe.model.PaymentMethod#attach}
     * で Customer に紐付け、(2) {@code Customer.update(invoice_settings.default_payment_method=pm)} で既定に設定する。
     * これにより次サイクルの Subscription invoice が off_session で本 PM を使う。</p>
     *
     * @param customerId      払い手の Stripe Customer ID（{@code cus_xxx}）
     * @param paymentMethodId confirm 済みの PaymentMethod ID（{@code pm_xxx}）
     */
    void attachPaymentMethodAndSetDefault(String customerId, String paymentMethodId);

    /**
     * 継続課金の Stripe Subscription を作成する（案b・次サイクル開始・設計書 02 §4.1）。
     *
     * <p><b>初回会費は本メソッドの外で単発 destination charge（P1 同型）で徴収済み</b>であり、Subscription は
     * {@code billing_cycle_anchor=次サイクル開始（unix 秒）}＋{@code proration_behavior=NONE} で起動するため
     * <b>初回 invoice を発生させない</b>（PoC 実証 2026-06-05・§4.1）。これにより以降の全 invoice が更新型
     * （{@code subscription_cycle}）となり draft 窓の固定手数料上書きが全サイクルで正確に通る。</p>
     *
     * <p>{@code transfer_data.destination}＝受領者 Connect 口座・{@code on_behalf_of}＝同口座・
     * {@code default_payment_method}＝保存済み PM・{@code application_fee_percent}＝安全側既定（invoice 上書きが正・
     * 第四波 webhook が {@code fee_policy_key} で固定額へ上書き）。{@code payment_behavior=ALLOW_INCOMPLETE} で
     * 初回 invoice なしの作成を許容する。</p>
     *
     * <p><b>複数明細（案C・手数料折半の根治）:</b> {@code priceIds} には「会費 Price（額面）」と
     * 「支払側手数料 Price（{@code FeeBreakdown.payerFee}）」を渡し、invoice 合計を初回サイクルの
     * PaymentIntent 金額（{@code chargeAmount}）と一致させる。{@code payerFee == 0} の契約では
     * 会費 Price のみの 1 要素になる。</p>
     *
     * @param customerId               払い手の Stripe Customer ID（{@code cus_xxx}）
     * @param priceIds                 継続課金の Stripe Price ID 群（{@code price_xxx}・会費＋任意で手数料・1 要素以上）
     * @param defaultPaymentMethodId   off_session 課金に使う PaymentMethod ID（{@code pm_xxx}）
     * @param destinationAccountId     受領者 Connect アカウント ID（{@code acct_xxx}）
     * @param applicationFeePercent    application_fee の率（安全側既定・invoice 上書きが正）
     * @param billingCycleAnchorEpochSec 次サイクル開始の unix 秒（この時刻に最初の課金 invoice が発生）
     * @param idempotencyKey           冪等性キー（設計書 02 §9）
     * @return Subscription 情報（id / status / currentPeriodEnd）
     */
    SubscriptionInfo createSubscription(String customerId, java.util.List<String> priceIds,
                                        String defaultPaymentMethodId,
                                        String destinationAccountId, java.math.BigDecimal applicationFeePercent,
                                        long billingCycleAnchorEpochSec, String idempotencyKey);

    /**
     * 継続課金の platform Webhook イベント（{@code invoice.*} / {@code customer.subscription.deleted}）を検証・パースする
     * （F08.9 P5 第三波・設計書 02 §4.2）。
     *
     * <p>platform 署名シークレット（{@link #constructEvent} と同一）で検証する。継続課金の Subscription は
     * platform 上に作成されるため、各サイクルの invoice 系イベント・解約イベントは platform Webhook で届く。
     * {@code eventId}（冪等キー）・{@code subscriptionId}（{@code membership_subscriptions} 逆引きキー）・
     * {@code billingReason}（{@code subscription_cycle}/{@code subscription_create} 判定）・{@code invoiceStatus}
     * （{@code draft} 窓判定）・{@code invoiceId}（上書き対象）・{@code paymentIntentId}/{@code chargeId}（記帳の突合）・
     * 現サイクル期間（{@code periodStartEpochSec}/{@code periodEndEpochSec}）を含む専用 record を返す。</p>
     *
     * @param payload   生リクエストボディ
     * @param sigHeader {@code Stripe-Signature} ヘッダー
     * @return 継続課金 Webhook イベント情報
     */
    InvoiceWebhookEventInfo constructInvoiceEvent(String payload, String sigHeader);

    /**
     * draft 状態の invoice の {@code application_fee_amount} を固定円で上書きする（F08.9 P5 第三波・★核心・設計書 02 §4.2）。
     *
     * <p>継続課金の各サイクル invoice は subscription の {@code application_fee_percent} で率手数料が自動計算される。
     * {@code invoice.created}（draft 窓）でこの率を固定円に<b>上書き</b>することで、{@code fee_policy_key} で焼き付けた
     * 固定手数料を全サイクルで正確に徴収する（PoC 実証 2026-06-05）。{@code POST /v1/invoices/{id}} を
     * {@code application_fee_amount} 付きで呼ぶ。<b>SDK バージョン固定条件あり</b>（Stripe API {@code 2025-02-24.acacia}／
     * stripe-java 28.2.0。basil 系ではこのフィールドが invoice に存在せず黙殺されるため、29.x 以降へ上げる際は機構再設計が必要・
     * README §4.4）。上書きが失敗した場合は症状を隠さず例外を投げ、呼び出し側が Stripe 再送に委ねる。</p>
     *
     * @param invoiceId            上書き対象 invoice ID（{@code in_xxx}・draft）
     * @param applicationFeeMinor  固定 application_fee（最小通貨単位・{@code fee_policy} 算出値）
     * @param idempotencyKey       冪等性キー（設計書 02 §9）
     */
    void updateInvoiceApplicationFee(String invoiceId, long applicationFeeMinor, String idempotencyKey);

    /**
     * 継続課金 platform Webhook イベント情報（F08.9 P5 第三波・設計書 02 §4.2）。
     *
     * <p>{@code eventId} は冪等キー（{@code evt_xxx}）。{@code subscriptionId} で {@code membership_subscriptions} を
     * 逆引きする。{@code invoice.*} 系では invoice の各フィールドを格納し、{@code customer.subscription.deleted} では
     * {@code subscriptionId} のみ（他は null）。</p>
     *
     * @param eventId              Stripe イベント ID（{@code evt_xxx}・冪等キー）
     * @param type                 イベント種別（{@code invoice.created}/{@code invoice.paid}/{@code invoice.payment_failed}/
     *                             {@code customer.subscription.deleted}）
     * @param livemode             本番/テスト区分
     * @param subscriptionId       Stripe Subscription ID（{@code sub_xxx}・逆引きキー）
     * @param invoiceId            invoice ID（{@code in_xxx}・{@code invoice.*} のみ）
     * @param invoiceStatus        invoice 状態（{@code draft}/{@code open}/{@code paid} 等・上書き窓判定）
     * @param billingReason        課金理由（{@code subscription_cycle}/{@code subscription_create} 等・対象判定）
     * @param amountPaidMinor      支払済額（最小通貨単位・{@code invoice.paid} の記帳元）
     * @param paymentIntentId      invoice に紐づく PaymentIntent ID（{@code pi_xxx}・記帳突合）
     * @param chargeId             invoice に紐づく Charge ID（{@code ch_xxx}・記帳突合）
     * @param periodStartEpochSec  現サイクル開始 unix 秒（null 可）
     * @param periodEndEpochSec    現サイクル終了 unix 秒（valid_until 延長元・null 可）
     */
    record InvoiceWebhookEventInfo(String eventId, String type, boolean livemode,
                                   String subscriptionId, String invoiceId, String invoiceStatus,
                                   String billingReason, Long amountPaidMinor,
                                   String paymentIntentId, String chargeId,
                                   Long periodStartEpochSec, Long periodEndEpochSec) {}

    /**
     * 継続課金の Stripe Subscription を今月スキップする（{@code pause_collection・behavior=void}・設計書 02 §4.3）。
     *
     * <p>{@code pause_collection={behavior:'void', resumes_at:<unix_sec>}} を設定し、スキップ月の invoice を void 化する。
     * void 化により {@code invoice.paid} は発火せず {@code valid_until} は延びない（ペイウォール無改修で整合・README §4.5）。
     * {@code resumes_at} は再開予定日（{@code current_period_end + 1 billing_interval} で計算・呼出側が算出して渡す）。</p>
     *
     * @param subscriptionId   対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param resumesAtEpochSec 再開予定日の unix 秒（pause_collection.resumes_at）
     * @param idempotencyKey   冪等性キー（設計書 02 §9）
     */
    void pauseSubscriptionCollection(String subscriptionId, long resumesAtEpochSec, String idempotencyKey);

    /**
     * 継続課金の Stripe Subscription のスキップ（{@code pause_collection}）を解除して再開する（設計書 02 §4.3）。
     *
     * <p>{@code SubscriptionUpdateParams.pauseCollection(EmptyParam.EMPTY)} で pause_collection を明示的に解除する
     * （{@code null} セット）。次サイクルから通常課金が再開される。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param idempotencyKey 冪等性キー（設計書 02 §9）
     */
    void resumeSubscriptionCollection(String subscriptionId, String idempotencyKey);

    /**
     * Stripe Subscription を期末解約予約する（{@code cancel_at_period_end=true}・設計書 02 §4.1）。
     *
     * <p>期末まで利用可・日割り返金なし・期末前は再有効化可。即時解約はしない（README §4.1）。
     * 返り値で現サイクル終了（{@code current_period_end}）を返し、応答に「○月○日まで利用可」を明示するため使う。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param idempotencyKey 冪等性キー（設計書 02 §9）
     * @return Subscription 情報（id / status / currentPeriodEnd）
     */
    SubscriptionInfo cancelSubscriptionAtPeriodEnd(String subscriptionId, String idempotencyKey);

    /**
     * Stripe Subscription を期末解約予約し、<b>同時に metadata を焼き付ける</b>
     * （Billing Center PR6a・AC-77）。
     *
     * <p>PR6a の operation Saga は「tx1 commit → Stripe 呼び出し → tx2 反映」に分割されるため、
     * Stripe 呼び出しの成否が DB に書かれないままプロセスが落ちる窓が構造的に存在する（D8）。
     * その窓を回収する唯一の手掛かりが、Stripe 側に残る
     * {@code metadata.billingOperationId}（{@code BillingContractOperationRecoveryService
     * #STRIPE_METADATA_OPERATION_ID_KEY}）である。既存の
     * {@link #cancelSubscriptionAtPeriodEnd(String, String)} は {@code cancel_at_period_end=true}
     * しか送っておらず metadata を書かないため、回収が原理的に成立しない。</p>
     *
     * <p><b>既存の metadata を消してはならない</b>（引継の {@code handoverRequestId} が同じ
     * subscription に載っていることがある）。{@code SubscriptionUpdateParams} の
     * {@code putAllMetadata} で<b>差分マージ</b>すること。</p>
     *
     * <p>既定実装は {@link UnsupportedOperationException} を投げる（既存呼び出し元の挙動を変えない
     * ために default としている）。実体は {@code StripePaymentProviderImpl} が override 済みであり、
     * metadata を書けない実装がこの経路に紛れ込んだら握り潰さず fail-fast させる。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param idempotencyKey 冪等性キー（{@code billing-operation-{operationId}}）
     * @param metadata       焼き付ける metadata（既存キーは保持・差分マージ）
     * @return Subscription 情報（id / status / currentPeriodEnd）
     */
    default SubscriptionInfo cancelSubscriptionAtPeriodEnd(
            String subscriptionId, String idempotencyKey, java.util.Map<String, String> metadata) {
        throw new UnsupportedOperationException(
                "Billing Center PR6a: 第10隊が実装する（試練Dの発注書）");
    }

    /**
     * SetupIntent 情報（設計書 F08.9 02 §4.1）。
     *
     * <p>{@code clientSecret} は払い手本人のみへ返す（他人へ漏らさない・03 §1）。</p>
     */
    record SetupIntentInfo(String setupIntentId, String clientSecret, String status) {
        @Override
        public String toString() {
            return "SetupIntentInfo[setupIntentId=" + setupIntentId + ", clientSecret=redacted, status=" + status + "]";
        }
    }

    /**
     * Stripe Subscription 情報（設計書 F08.9 02 §4.1）。
     *
     * <p>{@code currentPeriodEnd} は現サイクル終了の unix 秒（解約応答の「○月○日まで利用可」算出に用いる・null 可）。</p>
     */
    record SubscriptionInfo(String subscriptionId, String status, Long currentPeriodEnd) {}

    /**
     * 与信系（escrow）の platform Webhook イベントを検証・パースする（設計書 02 §4.2）。
     *
     * <p>platform 署名シークレット（{@link #constructEvent} と同一）で検証する。
     * {@code payment_intent.amount_capturable_updated}（与信確定）/{@code payment_intent.canceled}
     * （取消）/{@code payment_intent.succeeded}（capture・次Phase）を扱うため、{@code eventId}
     * （冪等キー）と PaymentIntent の {@code id}/{@code status} を含む専用 record を返す。</p>
     *
     * @param payload   生リクエストボディ
     * @param sigHeader {@code Stripe-Signature} ヘッダー
     * @return 与信系イベント情報
     */
    EscrowWebhookEventInfo constructEscrowEvent(String payload, String sigHeader);

    /**
     * Destination PaymentIntent 情報（設計書 02 §8）。
     *
     * <p>{@code clientSecret} は支払者本人のみへ返す（他人へ漏らさない・03 §1）。</p>
     */
    record PaymentIntentInfo(String paymentIntentId, String clientSecret, String status) {}

    /**
     * 与信系 platform Webhook イベント情報（設計書 02 §4.2 / §6.1）。
     *
     * <p>{@code eventId} は冪等キー（{@code evt_xxx}）。{@code paymentIntentId}/{@code paymentIntentStatus}
     * で対象 escrow を特定し状態確定する。</p>
     *
     * <p>{@code charge.refunded}（設計書 02 §6.1）では Charge の {@code payment_intent} を
     * {@code paymentIntentId} に、最新の Refund を {@code refundId} に、当該 Refund 額と Charge 総額を
     * {@code refundedAmountMinor}/{@code chargeAmountMinor} に格納する（{@code payment_intent.*} 系では
     * これら refund フィールドは null）。{@code hasSucceededRefundSnapshot} は署名済みイベントに
     * 同じ PaymentIntent・Charge に属する個別返金の成功が明示された場合だけ true。</p>
     */
    record EscrowWebhookEventInfo(String eventId, String type, boolean livemode,
                                  String paymentIntentId, String paymentIntentStatus,
                                  String refundId, Long refundedAmountMinor, Long chargeAmountMinor,
                                  Map<String, String> metadata, boolean hasSucceededRefundSnapshot,
                                  Long paymentIntentReceivedMinor, String paymentIntentCurrency, String paymentIntentCustomer,
                                  String paymentIntentDestination, String requestIdempotencyKey) {
        public EscrowWebhookEventInfo(String eventId, String type, boolean livemode,
                                      String paymentIntentId, String paymentIntentStatus,
                                      String refundId, Long refundedAmountMinor, Long chargeAmountMinor,
                                      Map<String, String> metadata, boolean hasSucceededRefundSnapshot) {
            this(eventId, type, livemode, paymentIntentId, paymentIntentStatus, refundId, refundedAmountMinor,
                    chargeAmountMinor, metadata, hasSucceededRefundSnapshot, null, null, null, null, null);
        }

        public EscrowWebhookEventInfo(String eventId, String type, boolean livemode,
                                      String paymentIntentId, String paymentIntentStatus,
                                      String refundId, Long refundedAmountMinor, Long chargeAmountMinor,
                                      Map<String, String> metadata) {
            this(eventId, type, livemode, paymentIntentId, paymentIntentStatus,
                    refundId, refundedAmountMinor, chargeAmountMinor, metadata, false);
        }
    }

    /**
     * Connect 返金情報（設計書 02 §6.1・設定A）。
     *
     * <p>{@code refundId} は {@code re_xxx}（{@code refunds.stripe_refund_id} UNIQUE）。{@code status} は
     * Stripe の Refund ステータス（{@code pending}/{@code succeeded} 等）。確定は {@code charge.refunded}
     * Webhook で行うため、本 record は INSERT 時の {@code stripe_refund_id} 記録に用いる。</p>
     */
    record ConnectRefundInfo(String refundId, String status) {}

    /**
     * Connect Webhook の署名を検証し、イベントをパースする。
     *
     * <p>platform 用 {@link #constructEvent} と別の署名シークレット
     * （{@code mannschaft.stripe.connect-webhook-secret}）で検証する（設計書 03 §2）。
     * {@code account.updated} 等の Connect 固有イベントを扱うため専用 record を返す。</p>
     *
     * @param payload   生リクエストボディ
     * @param sigHeader {@code Stripe-Signature} ヘッダー
     * @return Connect イベント情報
     */
    ConnectWebhookEventInfo constructConnectEvent(String payload, String sigHeader);

    /**
     * Connect Webhook イベント情報。
     *
     * <p>{@code eventId} は冪等性キー（{@code evt_xxx}）。{@code stripeAccountId} は
     * {@code account.updated}/{@code account.application.deauthorized} の対象アカウント。
     * {@code requirementsDue} は KYC 要件不足項目。</p>
     */
    record ConnectWebhookEventInfo(String eventId, String type, boolean livemode,
                                   String stripeAccountId,
                                   boolean chargesEnabled, boolean payoutsEnabled,
                                   java.util.List<String> requirementsDue) {}

    /**
     * AccountLink（hosted onboarding 遷移リンク）情報。
     */
    record AccountLinkInfo(String url, java.time.LocalDateTime expiresAt) {}

    /**
     * Connect アカウント状態（{@code account.updated} Webhook / 同期取得用）。
     *
     * <p>{@code requirementsDue} は KYC 要件不足項目（RESTRICTED 時のみ非空）。</p>
     */
    record ConnectAccountInfo(boolean chargesEnabled, boolean payoutsEnabled,
                              java.util.List<String> requirementsDue) {}

    /**
     * Stripe Price 情報。
     */
    record PriceInfo(String priceId, String productId, BigDecimal unitAmount, String currency) {}

    /**
     * Checkout Session 情報。
     */
    record CheckoutSessionInfo(String sessionId, String checkoutUrl, java.time.LocalDateTime expiresAt) {}

    /**
     * Session 状態情報（手動再同期用）。
     */
    record SessionStatusInfo(String paymentStatus, String paymentIntentId, String paymentIntentStatus) {}

    /**
     * Webhook イベント情報。
     *
     * <p>{@code notificationCreditPurchaseId} は F09.13 通知クレジット購入のみセットされる。
     * {@code memberPaymentId} と排他利用（どちらか一方のみ null でない）。</p>
     */
    record WebhookEventInfo(String type, String sessionId, String paymentIntentId,
                            String memberPaymentId, String subscriptionId,
                            BigDecimal amountReceived, String receiptUrl, String refundId,
                            BigDecimal refundAmount, BigDecimal paymentIntentAmount,
                            Long notificationCreditPurchaseId, WebhookPaymentDetails paymentDetails) {
        public WebhookEventInfo(String type, String sessionId, String paymentIntentId,
                                String memberPaymentId, String subscriptionId,
                                BigDecimal amountReceived, String receiptUrl, String refundId,
                                BigDecimal refundAmount, BigDecimal paymentIntentAmount,
                                Long notificationCreditPurchaseId) {
            this(type, sessionId, paymentIntentId, memberPaymentId, subscriptionId, amountReceived,
                    receiptUrl, refundId, refundAmount, paymentIntentAmount, notificationCreditPurchaseId, null);
        }
    }

    /** Stripe の署名済み Session または PaymentIntent から取得する通知購入の照合項目。 */
    record WebhookPaymentDetails(String customerId, String currency, Long amount,
                                 String status, String checkoutMode, String checkoutReference) {}

    /** Session の保存前に到着したイベントを、同じ購入予約に限って復旧するための照合参照。 */
    static String notificationCreditCheckoutReference(String reservationKey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(reservationKey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ========================================
    // F20.1 実決済（自社受取×月額サブスク・D-1〜D-4・2026-07-10 御裁可。既存メソッドは破壊しない追加）
    // ========================================

    /**
     * 月額サブスクの Stripe Checkout Session を作成する（{@code Mode.SUBSCRIPTION}・<b>Connect 不使用</b>・設計書 02）。
     *
     * <p>F08.9 会費（Connect destination charge）と異なり、{@code transfer_data}/{@code on_behalf_of}/
     * {@code application_fee} を<b>一切含めない</b>（自社受取・D-2）。Price は毎月の recurring をインライン
     * {@code price_data}（{@code product_data.name}＝表示名・{@code unit_amount}＝円額・{@code recurring.interval=month}）で
     * 生成する（F09.13 の Product/Price 遅延生成の思想を Checkout インライン化）。{@code metadata.billingContractId} に
     * 契約 ID を焼き付け、{@code checkout.session.completed} webhook で PENDING→ACTIVE を突合する。</p>
     *
     * @param stripeCustomerId 決済者の Stripe Customer ID（{@code cus_xxx}・get-or-create 済み）
     * @param priceJpy         月額（円・ゼロ decimal 通貨のため乗算不要）
     * @param productName      Stripe Product 表示名（プラン/機能の表示名）
     * @param billingContractId {@code billing_contracts.id}（{@code metadata.billingContractId}）
     * @param successUrl       決済成功時の遷移先
     * @param cancelUrl        決済中断時の遷移先
     * @return Checkout Session 情報（sessionId / checkoutUrl / expiresAt）
     */
    CheckoutSessionInfo createBillingSubscriptionCheckoutSession(
            String stripeCustomerId, long priceJpy, String productName, String billingContractId,
            String successUrl, String cancelUrl);

    /**
     * Stripe Subscription を<b>即時解約</b>する（F20.1 実決済・退会 purge 連動 AC-45）。
     *
     * <p>{@link #cancelSubscriptionAtPeriodEnd} の期末解約と異なり、その場で subscription を cancel する
     * （退会確定＝purge 後のユーザーへの課金継続を止める・日割り返金なし）。失敗は
     * {@code STRIPE_API_ERROR} で上申し、呼び出し側（purge リスナー）が ERROR ログで手動照合に委ねる
     * （症状を隠さない）。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param idempotencyKey 冪等性キー（{@code billing-purge-{subscriptionId}}）
     */
    void cancelBillingSubscriptionImmediately(String subscriptionId, String idempotencyKey);

    /**
     * F20.1 実決済の Webhook イベントを検証・パースする（{@code checkout.session.completed}/{@code .expired}・
     * {@code invoice.paid}/{@code invoice.payment_failed}・{@code customer.subscription.deleted}）。
     *
     * <p>platform 署名シークレット（{@link #constructEvent} と同一）で検証する。billing 固有の突合に必要な
     * {@code billingContractId}（session.metadata）・{@code subscriptionId}（逆引きキー）・{@code customerId}・
     * {@code currentPeriodEndEpochSec}（valid_until 延長/失効時刻）を抽出した専用 record を返す。既存の
     * {@code WebhookEventInfo}/{@code InvoiceWebhookEventInfo} は billing 固有フィールドを持たないため専用パースを設ける。</p>
     *
     * @param payload   生リクエストボディ
     * @param sigHeader {@code Stripe-Signature} ヘッダー
     * @return billing 決済イベント情報
     */
    BillingSubscriptionWebhookEventInfo constructBillingSubscriptionEvent(String payload, String sigHeader);

    /**
     * F20.1 実決済 Webhook イベント情報（設計書 02）。
     *
     * <p>{@code eventId} は冪等キー（{@code evt_xxx}）。{@code checkout.session.*} では {@code sessionId}/
     * {@code billingContractId}（metadata）/{@code subscriptionId}/{@code customerId} を格納する。
     * {@code invoice.*} と {@code customer.subscription.*} には {@code subscriptionId}/{@code currentPeriodEndEpochSec} を、
     * {@code customer.subscription.*} には契約の所有確認用の {@code customerId} も格納する（非該当フィールドは null）。</p>
     *
     * @param eventId                  Stripe イベント ID（{@code evt_xxx}・冪等キー）
     * @param type                     イベント種別
     * @param livemode                 本番/テスト区分
     * @param sessionId                Checkout Session ID（{@code cs_xxx}・{@code checkout.session.*} のみ）
     * @param billingContractId        {@code session.metadata.billingContractId}（billing 所有判定・{@code checkout.session.*} のみ）
     * @param subscriptionId           Stripe Subscription ID（{@code sub_xxx}・逆引きキー）
     * @param customerId               Stripe Customer ID（{@code cus_xxx}・焼付用・{@code checkout.session.completed} のみ）
     * @param currentPeriodEndEpochSec 現サイクル終了の unix 秒（valid_until 延長/失効時刻・null 可）
     * @param billingOperationId       {@code data.object.metadata.billingOperationId}（PR6b-1 AC-40。
     *                                 {@code customer.subscription.*} のみ・invoice を経由せず change を
     *                                 解決するための痕跡。無ければ {@code null}）
     */
    record BillingSubscriptionWebhookEventInfo(
            String eventId, String type, boolean livemode,
            String sessionId, String billingContractId, String subscriptionId, String customerId,
            Long currentPeriodEndEpochSec, String billingOperationId) {}

    // ========================================
    // 柱③-B PR-2 請求支払者の引継（設計書 billing_payer_handover_design.md §2.3・§3.2・§3.4）
    // ========================================

    /**
     * 引継用の月額サブスク Checkout Session を作成する（{@code Mode.SUBSCRIPTION}・設計書 §2.3）。
     *
     * <p>{@link #createBillingSubscriptionCheckoutSession} との差分は3点:</p>
     * <ol>
     *   <li>{@code subscription_data.trial_end} に<b>旧契約の {@code current_period_end}</b>（unix 秒）を指定し、
     *       新サブスクを {@code trialing} で作成する。旧期末までは一切請求が発生しないため、新旧併存期間の
     *       <b>二重課金がゼロ</b>になる（設計書 §2.3・AC-4/AC-5 の核心）。</li>
     *   <li>{@code subscription_data.metadata.handoverRequestId} を焼き付ける。DB へ
     *       {@code psp_new_subscription_ref} を書き戻す前にプロセスが落ちた場合、
     *       {@link #listSubscriptionsByCustomer} の全ページ走査＋本 metadata の突合で実物を回収し、
     *       二重作成を防ぐ（設計書 §3.2・AC-7/AC-25/AC-33）。</li>
     *   <li>{@code Idempotency-Key}（{@code billing-handover-create-{handoverRequestId}}）を付与する。
     *       ただし Key は<b>24時間で失効する補助防御</b>にすぎず、一次防衛は上記 DB＋List 照合である
     *       （設計書 §3.2 P0-2 根治）。</li>
     * </ol>
     *
     * <p>{@code proration_behavior=none} を指定し、trial 終了時の日割りを発生させない（設計書 §2.3）。
     * {@code metadata.billingContractId} は従来どおり焼き付け、{@code checkout.session.completed} で
     * 契約を突合する（引継の新契約は {@code PENDING_HANDOVER} 状態で待機している）。</p>
     *
     * @param stripeCustomerId  新 payer の Stripe Customer ID（{@code cus_xxx}・get-or-create 済み）
     * @param priceJpy          月額（円）
     * @param productName       Stripe Product 表示名
     * @param billingContractId 引継先の {@code billing_contracts.id}（{@code metadata.billingContractId}）
     * @param handoverRequestId {@code billing_payer_handover_requests.id}（回復経路の突合キー）
     * @param oldContractId     引継元の {@code billing_contracts.id}（監査用 metadata）
     * @param trialEndEpochSec  旧契約の {@code current_period_end}（unix 秒・<b>未来時刻でなければならない</b>）
     * @param successUrl        決済成功時の遷移先
     * @param cancelUrl         決済中断時の遷移先
     * @param idempotencyKey    冪等性キー（{@code billing-handover-create-{handoverRequestId}}）
     * @return Checkout Session 情報（sessionId / checkoutUrl / expiresAt）
     */
    CheckoutSessionInfo createBillingHandoverSubscriptionCheckoutSession(
            String stripeCustomerId, long priceJpy, String productName,
            String billingContractId, String handoverRequestId, String oldContractId,
            long trialEndEpochSec, String successUrl, String cancelUrl, String idempotencyKey);

    /**
     * Stripe Subscription の実物を取得する（設計書 §3.6.1(b)・§3.6 二段検証の2段目）。
     *
     * <p>DB の記録を信用せず Stripe 側の実値を突合するために用いる。切替バッチの実行前チェックでは
     * {@code cancelAtPeriodEnd}（旧の期末終了が予約済みか）と {@code currentPeriodStart}（期末境界越えの判定）を、
     * {@code pending_setup_intent} の二段検証では {@code pendingSetupIntentId} を参照する。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID（{@code sub_xxx}）
     * @return Subscription 実物のスナップショット
     */
    SubscriptionDetail retrieveSubscriptionDetail(String subscriptionId);

    /** 再開で確認する Stripe 上の実際の支払条件。金額は最小通貨単位。 */
    record MembershipRecurringItem(String itemId, String priceId, long quantity, long unitAmount,
                                   String currency, String interval, long intervalCount) { }
    record MembershipResumeSnapshot(String subscriptionId, String customerId, String status,
                                    boolean cancelAtPeriodEnd, String paymentMethodId, String destination,
                                    String pauseBehavior, Long resumesAt, long nextChargeAt,
                                    long amountDue, String currency, java.util.List<MembershipRecurringItem> items) {
        public MembershipResumeSnapshot { items = java.util.List.copyOf(items); }
    }
    MembershipResumeSnapshot retrieveMembershipResumeSnapshot(String subscriptionId);

    /** Read-only price observation. Incomplete responses must not be treated as a match. */
    PriceObservation observeSubscriptionPrice(String subscriptionId);
    record PriceObservationItem(String priceRef, java.math.BigDecimal unitAmountDecimal, String currency) {}
    record PriceObservation(String subscriptionRef, String customerRef, java.util.List<PriceObservationItem> items,
                            boolean itemsComplete, String pendingChange) {}


    /**
     * Customer に紐づく Subscription を<b>全ページ走査</b>して列挙する（設計書 §3.2・R4-P1-1・AC-33）。
     *
     * <p>{@code customer} 指定・{@code status=all}（{@code trialing}/{@code canceled} を含む）で照会する。
     * <b>Search API は用いない</b>（Stripe 公式が「read-after-write フローにはリストアップ API を使え。
     * これらは Search の鮮度遅延の影響を受けない」と明記しているため・設計書 §3.2 R3-P0 の裁定）。</p>
     *
     * <p><b>実装は必ず {@code autoPagingIterable()} を用いて {@code has_more} を追い切ること。</b>
     * List は1リクエスト最大100件のページング型 API であり、対象 Customer が多数のサブスクを持つ場合、
     * 目的のサブスクは2ページ目以降に存在しうる。<b>1ページ目だけを見て「未作成」と判定する実装は禁止</b>
     * （そう判定すると二重サブスクを作ってしまい、二重課金に直結する）。</p>
     *
     * @param stripeCustomerId 対象 Stripe Customer ID（{@code cus_xxx}）
     * @return 当該 Customer の全 Subscription（全ページ・全ステータス）
     */
    java.util.List<SubscriptionDetail> listSubscriptionsByCustomer(String stripeCustomerId);

    /**
     * Stripe Subscription の期末解約予約を<b>差し戻す</b>（{@code cancel_at_period_end=false}・設計書 §3.4）。
     *
     * <p>引継が旧期末前に {@code FAILED} 確定した場合、承諾確定時に予約した旧サブスクの期末終了を取り消し、
     * 旧契約を継続させる（設計書 §2.3・§3.6.1・AC-32）。呼び出し側は本メソッドの成功後に
     * {@code old_cancel_scheduled_at} を NULL クリアする責務を負う（対で行わないと夜次照合が誤判定する）。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param idempotencyKey 冪等性キー（{@code billing-handover-revert-cancel-{handoverRequestId}}）
     * @return Subscription 情報（id / status / currentPeriodEnd）
     */
    SubscriptionInfo revertSubscriptionCancelAtPeriodEnd(String subscriptionId, String idempotencyKey);

    /**
     * Stripe Subscription の期末解約予約を差し戻し、<b>同時に metadata を焼き付ける</b>
     * （Billing Center PR6a・AC-77 / Codex 検分 P1-1）。
     *
     * <p>撤回（{@code RESUME}）も解約と同じ停止窓を持つ。metadata を書かずに差し戻すと、
     * Stripe 側には<b>直前の解約 operation の ID が残ったまま</b>になり、撤回成功後〜tx2 前に
     * プロセスが停止したときの回収で {@code traceMatches} が必ず偽になる。その結果、
     * 正常に撤回済みの契約が {@code RECONCILIATION_REQUIRED} へ永久隔離される。</p>
     *
     * <p><b>既存の metadata を消してはならない</b>（引継の {@code handoverRequestId} が同じ
     * subscription に載っていることがある）。{@code putAllMetadata} で<b>差分マージ</b>すること。</p>
     *
     * <p>既定実装は {@link UnsupportedOperationException} を投げる（既存呼び出し元の挙動を変えない
     * ために default としている）。実体は {@code StripePaymentProviderImpl} が override 済みであり、
     * metadata を書けない実装がこの経路に紛れ込んだら握り潰さず fail-fast させる。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param idempotencyKey 冪等性キー（{@code billing-operation-{operationId}}）
     * @param metadata       焼き付ける metadata（既存キーは保持・差分マージ）
     * @return Subscription 情報（id / status / currentPeriodEnd）
     */
    default SubscriptionInfo revertSubscriptionCancelAtPeriodEnd(
            String subscriptionId, String idempotencyKey, java.util.Map<String, String> metadata) {
        throw new UnsupportedOperationException(
                "Billing Center PR6a: metadata を書ける実装で override すること");
    }

    // ========================================
    // Billing Center PR6b-1: プラン変更（upgrade）＋ 3DS
    // ========================================

    /**
     * Billing Center PR6b-1（AC-1/AC-2）: プラン変更の<b>見積り請求書</b>を Stripe に作らせる。
     *
     * <p>Stripe の {@code POST /v1/invoices/create_preview} を {@code subscription} ＋
     * {@code subscription_details.items} ＋ {@code subscription_details.proration_behavior} で呼ぶ。
     * <b>日割りをこちらで計算してはならない</b>（AC-2: 金額の唯一の出所は Stripe）。</p>
     *
     * <p>対象の Subscription Item は<b>実物から解決する</b>（{@code items[0][id]} を指定しないと
     * Stripe は「項目の追加」と解釈し、旧プランと新プランの二重課金になる）。契約用の Subscription は
     * 項目1件で作られるため、項目が1件でない場合は推測せず例外にする。</p>
     *
     * @param subscriptionId    対象 Stripe Subscription ID（{@code sub_xxx}）
     * @param targetPriceRef    変更後の Stripe Price ID（{@code price_xxx}）
     * @param quantity          数量（人数band課金。個人契約は 1・null 可）
     * @param prorationBehavior {@code always_invoice} 等（Stripe の生値）
     * @param prorationDateEpochSec 按分の基準日時（{@code proration_date}・unix 秒）。
     *                              <b>実適用でも同じ値を渡すこと</b>で見積り額と請求額が一致する
     * @return 見積り請求書から読み取った金額・税・期間
     */
    InvoicePreviewInfo previewSubscriptionPlanChange(
            String subscriptionId, String targetPriceRef, Long quantity, String prorationBehavior,
            Long prorationDateEpochSec);

    /**
     * Billing Center PR6b-1（AC-29/AC-30/AC-31）: Subscription の項目を差し替えてプラン変更を適用する。
     *
     * <p>{@code proration_behavior=always_invoice}（差額を即時請求）＋
     * {@code payment_behavior=pending_if_incomplete}（支払いが通らなければ適用を保留）で呼ぶ。
     * <b>支払いが同期的に成功した場合 {@code pending_update} は返らない</b>。追加認証（3DS）や
     * カード拒否で支払いが完了しなかったときだけ {@code pending_update} が返る
     * （Stripe 公式「更新の保留」）。</p>
     *
     * <p>metadata は {@code putAllMetadata} で<b>差分マージ</b>する（既存の
     * {@code handoverRequestId} 等を巻き添えで消さない）。</p>
     *
     * @param subscriptionId    対象 Stripe Subscription ID
     * @param targetPriceRef    変更後の Stripe Price ID
     * @param quantity          数量（null 可）
     * @param prorationBehavior {@code always_invoice}
     * @param paymentBehavior   {@code pending_if_incomplete}
     * @param metadata          焼き付ける metadata（既存キーは保持）
     * @param idempotencyKey    冪等性キー（{@code billing-operation-{operationId}}）
     * @param prorationDateEpochSec 按分の基準日時（{@code proration_date}・unix 秒）。
     *                              見積り時に渡した値と<b>同一</b>でなければ、利用者へ見せた額と
     *                              実際の請求額がずれる
     * @return 適用結果（最新 Invoice ＋ {@code pending_update}）
     */
    SubscriptionPlanChangeInfo changeSubscriptionPlan(
            String subscriptionId, String targetPriceRef, Long quantity,
            String prorationBehavior, String paymentBehavior,
            java.util.Map<String, String> metadata, String idempotencyKey,
            Long prorationDateEpochSec);

    /**
     * Billing Center PR6b-1（AC-48/AC-54）: 追加認証（3DS）の client secret を<b>都度取得</b>する。
     *
     * <p>{@code pending_update} を生んだ差額請求の Invoice から PaymentIntent を辿り、
     * その {@code client_secret} を返す。<b>返り値をログ・DB へ出してはならない</b>（AC-57/AC-58）。
     * 既に決済済み／取り消し済みで追加認証の余地が無い場合は空を返す。</p>
     *
     * @param subscriptionId 対象 Stripe Subscription ID
     * @param invoiceId      差額請求の Invoice ID（未確定なら null。その場合は {@code latest_invoice} を辿る）
     * @return 追加認証情報（不要なら空）
     */
    java.util.Optional<SubscriptionPaymentActionInfo> retrieveSubscriptionPaymentAction(
            String subscriptionId, String invoiceId);

    /** 応答喪失後の同一operationと未決済invoiceを、変更を起こさず読み取る。 */
    default java.util.Optional<PendingPlanOutcome> inspectPendingPlanChange(String subscriptionId) {
        return java.util.Optional.empty();
    }

    /** 通知が指す差額請求書を最新請求書へ置き換えず、支払額と明細まで照合する。 */
    default java.util.Optional<PendingPlanOutcome> inspectPlanChangeInvoice(String subscriptionId, String invoiceId) {
        return java.util.Optional.empty();
    }

    record PendingPlanOutcome(String subscriptionRef, String subscriptionCustomerRef, String invoiceRef,
                              String invoiceCustomerRef, String invoiceSubscriptionRef, String operationRef,
                              String invoiceStatus, String billingReason, String paymentIntentStatus,
                              Long amountDue, String currency, Long pendingExpiresAt, String pendingPriceRef,
                              Long pendingQuantity, java.util.List<InvoicePreviewLine> invoiceLines, boolean pending,
                              Long intentAmount, String intentCurrency, Long invoiceAmountPaid) {
        public PendingPlanOutcome(String subscriptionRef, String subscriptionCustomerRef, String invoiceRef,
                                  String invoiceCustomerRef, String invoiceSubscriptionRef, String operationRef,
                                  String invoiceStatus, String billingReason, String paymentIntentStatus,
                                  Long amountDue, String currency, Long pendingExpiresAt, String pendingPriceRef,
                                  Long pendingQuantity, java.util.List<InvoicePreviewLine> invoiceLines, boolean pending,
                                  Long intentAmount, String intentCurrency) {
            this(subscriptionRef, subscriptionCustomerRef, invoiceRef, invoiceCustomerRef, invoiceSubscriptionRef,
                    operationRef, invoiceStatus, billingReason, paymentIntentStatus, amountDue, currency,
                    pendingExpiresAt, pendingPriceRef, pendingQuantity, invoiceLines, pending, intentAmount, intentCurrency, null);
        }
        public PendingPlanOutcome(String subscriptionRef, String subscriptionCustomerRef, String invoiceRef,
                                  String invoiceCustomerRef, String invoiceSubscriptionRef, String operationRef,
                                  String invoiceStatus, String billingReason, String paymentIntentStatus,
                                  Long amountDue, String currency, Long pendingExpiresAt, String pendingPriceRef,
                                  Long pendingQuantity, java.util.List<InvoicePreviewLine> invoiceLines) {
            this(subscriptionRef, subscriptionCustomerRef, invoiceRef, invoiceCustomerRef, invoiceSubscriptionRef,
                    operationRef, invoiceStatus, billingReason, paymentIntentStatus, amountDue, currency,
                    pendingExpiresAt, pendingPriceRef, pendingQuantity, invoiceLines, true, null, null);
        }
        public PendingPlanOutcome(String subscriptionRef, String subscriptionCustomerRef, String invoiceRef,
                                  String invoiceCustomerRef, String invoiceSubscriptionRef, String operationRef,
                                  String invoiceStatus, String billingReason, String paymentIntentStatus,
                                  Long amountDue, String currency, Long pendingExpiresAt, String pendingPriceRef,
                                  Long pendingQuantity, java.util.List<InvoicePreviewLine> invoiceLines, boolean pending) {
            this(subscriptionRef, subscriptionCustomerRef, invoiceRef, invoiceCustomerRef, invoiceSubscriptionRef,
                    operationRef, invoiceStatus, billingReason, paymentIntentStatus, amountDue, currency,
                    pendingExpiresAt, pendingPriceRef, pendingQuantity, invoiceLines, pending, null, null);
        }
    }

    /** 取消前に invoice と subscription の保存済み参照を照合するための読み取り。 */
    PlanChangeInvoiceSnapshot retrievePlanChangeInvoice(String subscriptionId, String invoiceId);

    /** 照合済みの差額請求書だけを永続 operation 由来のキーで void する。 */
    PlanChangeInvoiceSnapshot voidPlanChangeInvoice(String subscriptionId, String invoiceId,
                                                  String customerId, String idempotencyKey);

    /** Stripe の生 payload や決済秘密を持たない、照合に必要な値だけのスナップショット。 */
    record PlanChangeInvoiceSnapshot(String invoiceRef, String subscriptionRef, String customerRef,
                                    String subscriptionCustomerRef, String latestInvoiceRef, String status,
                                    boolean userVoidConfirmed, String billingReason,
                                    java.util.List<String> priceRefs, boolean pendingUpdatePresent,
                                    String paymentIntentStatus) {
        public PlanChangeInvoiceSnapshot(String invoiceRef, String subscriptionRef, String customerRef,
                                        String subscriptionCustomerRef, String latestInvoiceRef, String status,
                                        boolean userVoidConfirmed, String billingReason,
                                        java.util.List<String> priceRefs) {
            this(invoiceRef, subscriptionRef, customerRef, subscriptionCustomerRef, latestInvoiceRef, status,
                    userVoidConfirmed, billingReason, priceRefs, false, null);
        }

        public PlanChangeInvoiceSnapshot(String invoiceRef, String subscriptionRef, String customerRef,
                                        String subscriptionCustomerRef, String latestInvoiceRef, String status,
                                        boolean userVoidConfirmed) {
            this(invoiceRef, subscriptionRef, customerRef, subscriptionCustomerRef, latestInvoiceRef, status,
                    userVoidConfirmed, null, java.util.List.of());
        }
    }

    /**
     * Billing Center PR6b-1（AC-2）: 見積り請求書から読み取った値。
     *
     * <p>時刻は Stripe 由来の unix 秒のまま保持する（変換は呼び出し側の責務）。</p>
     *
     * @param currency            通貨（小文字の ISO コード）
     * @param amountDue           今すぐ請求される額（最小貨幣単位・税込）
     * @param totalExcludingTax   税抜額（取得できなければ null）
     * @param taxAmount           税額（取得できなければ null）
     * @param taxDisplayName      税の表示名（{@code total_tax_amounts.tax_rate} 展開時のみ・null 可）
     * @param taxPercentage       税率（パーセント・展開時のみ・null 可）
     * @param periodStartEpochSec 見積り対象期間の開始（null 可）
     * @param periodEndEpochSec   見積り対象期間の終了（null 可）
     */
    record InvoicePreviewLine(String currency, Long amount, Long amountExcludingTax, Long quantity,
                              Long periodStart, Long periodEnd, Boolean proration, String type, String priceRef, String description) {}
    record FutureInvoicePreview(String currency, Long amountDue, Long totalExcludingTax, Long taxAmount,
                                Long periodStartEpochSec, Long periodEndEpochSec, java.util.List<InvoicePreviewLine> lines) {}
    record InvoicePreviewInfo(String currency, Long amountDue, Long totalExcludingTax, Long taxAmount,
                              String taxDisplayName, BigDecimal taxPercentage,
                              Long periodStartEpochSec, Long periodEndEpochSec, java.util.List<InvoicePreviewLine> lines,
                              FutureInvoicePreview nextInvoice) {
        public InvoicePreviewInfo(String currency, Long amountDue, Long totalExcludingTax, Long taxAmount,
                                  String taxDisplayName, BigDecimal taxPercentage,
                                  Long periodStartEpochSec, Long periodEndEpochSec) {
            this(currency, amountDue, totalExcludingTax, taxAmount, taxDisplayName, taxPercentage,
                    periodStartEpochSec, periodEndEpochSec, java.util.List.of(), null);
        }
    }

    /**
     * Billing Center PR6b-1（AC-32/AC-33）: プラン変更適用の結果。
     *
     * @param subscriptionId                Stripe Subscription ID
     * @param status                        Subscription のステータス
     * @param latestInvoiceRef              差額請求の Invoice ID（発行されなければ null）
     * @param latestInvoiceStatus           その Invoice のステータス（{@code paid}/{@code open} 等・null 可）
     * @param pendingUpdatePresent          {@code pending_update} が返ったか（＝支払い未了・追加認証が要る）
     * @param pendingUpdateExpiresAtEpochSec {@code pending_update.expires_at}（null 可）
     * @param pendingUpdateItems            {@code pending_update.subscription_items}（無ければ空）
     * @param currentPeriodStartEpochSec    現サイクル開始（null 可）
     */
    record SubscriptionPlanChangeInfo(String subscriptionId, String status,
                                      String latestInvoiceRef, String latestInvoiceStatus,
                                      boolean pendingUpdatePresent,
                                      Long pendingUpdateExpiresAtEpochSec,
                                      java.util.List<SubscriptionItemDetail> pendingUpdateItems,
                                      Long currentPeriodStartEpochSec) {

        /** null を運ばせない。 */
        public SubscriptionPlanChangeInfo {
            pendingUpdateItems = pendingUpdateItems == null
                    ? java.util.List.of() : java.util.List.copyOf(pendingUpdateItems);
        }
    }

    /**
     * Billing Center PR6b-1（AC-48）: 追加認証の情報。
     *
     * <p>クライアントシークレットと支払い用URLはStripeから都度取得し、保存やログ出力をしない。</p>
     *
     * @param type              追加認証の種別（{@code payment_intent}）
     * @param clientSecret      PaymentIntent の client secret
     * @param expiresAtEpochSec 追加認証の期限（{@code pending_update.expires_at}・null 可）
     * @param hostedInvoiceUrl カード再選択が可能な同じStripe請求書のURL
     */
    record SubscriptionPaymentActionInfo(String type, String clientSecret, Long expiresAtEpochSec,
            Long intentAmount, String intentCurrency, Long invoiceAmount, String invoiceCurrency,
            String customerRef, String subscriptionRef, String invoiceRef, String operationRef,
            java.util.List<InvoicePreviewLine> lines, String hostedInvoiceUrl) {
        public SubscriptionPaymentActionInfo(String type, String clientSecret, Long expiresAtEpochSec) {
            this(type, clientSecret, expiresAtEpochSec, null, null, null, null, null, null, null, null, null);
        }

        public SubscriptionPaymentActionInfo(String type, String clientSecret, Long expiresAtEpochSec,
                Long intentAmount, String intentCurrency, Long invoiceAmount, String invoiceCurrency,
                String customerRef, String subscriptionRef, String invoiceRef, String operationRef,
                java.util.List<InvoicePreviewLine> lines) {
            this(type, clientSecret, expiresAtEpochSec, intentAmount, intentCurrency, invoiceAmount, invoiceCurrency,
                    customerRef, subscriptionRef, invoiceRef, operationRef, lines, null);
        }

        @Override
        public String toString() {
            return "SubscriptionPaymentActionInfo[type=" + type + ", expiresAtEpochSec=" + expiresAtEpochSec + "]";
        }
    }

    /**
     * Stripe Subscription 実物のスナップショット（設計書 §3.6.1・§3.2）。
     *
     * <p>時刻は Stripe 由来の unix 秒のまま保持する（変換は呼び出し側の責務）。{@code metadata} は
     * 回復経路の {@code handoverRequestId} 突合に用いる（設計書 §3.2）。</p>
     *
     * @param subscriptionId      Stripe Subscription ID（{@code sub_xxx}）
     * @param status              Stripe ステータス（{@code trialing}/{@code active}/{@code canceled} 等）
     * @param cancelAtPeriodEnd   期末解約が予約済みか（Stripe が null を返した場合は false 扱い）
     * @param currentPeriodStart  現サイクル開始の unix 秒（期末境界越え判定に用いる・null 可）
     * @param currentPeriodEnd    現サイクル終了の unix 秒（null 可）
     * @param pendingSetupIntentId 未解決の SetupIntent ID（SCA/3DS 未完了時のみ非 null・設計書 §3.6）
     * @param metadata            Subscription の metadata（{@code handoverRequestId} を含む・null 不可）
     */
    record SubscriptionDetail(String subscriptionId, String status, boolean cancelAtPeriodEnd,
                              Long currentPeriodStart, Long currentPeriodEnd,
                              String pendingSetupIntentId,
                              java.util.Map<String, String> metadata,
                              java.util.List<SubscriptionItemDetail> items,
                              Long pendingUpdateExpiresAtEpochSec) {

        /**
         * Billing Center PR6b-1（AC-99）: items / pending_update を運ばない従来の7項目版。
         *
         * @param subscriptionId       Stripe Subscription ID
         * @param status               Stripe ステータス
         * @param cancelAtPeriodEnd    期末解約が予約済みか
         * @param currentPeriodStart   現サイクル開始（epoch 秒・null 可）
         * @param currentPeriodEnd     現サイクル終了（epoch 秒・null 可）
         * @param pendingSetupIntentId 未解決 SetupIntent（null 可）
         * @param metadata             metadata
         */
        public SubscriptionDetail(String subscriptionId, String status, boolean cancelAtPeriodEnd,
                                  Long currentPeriodStart, Long currentPeriodEnd,
                                  String pendingSetupIntentId,
                                  java.util.Map<String, String> metadata) {
            this(subscriptionId, status, cancelAtPeriodEnd, currentPeriodStart, currentPeriodEnd,
                    pendingSetupIntentId, metadata, java.util.List.of(), null);
        }

        /** null を運ばせない。 */
        public SubscriptionDetail {
            items = items == null ? java.util.List.of() : java.util.List.copyOf(items);
        }
    }

    /**
     * Billing Center PR6b-1（AC-99）: Subscription Item 1件（Price ref を運ぶ）。
     *
     * @param itemId   Stripe Subscription Item ID
     * @param priceRef Stripe Price ID
     * @param quantity 数量（null 可）
     */
    record SubscriptionItemDetail(String itemId, String priceRef, Long quantity) {}

    /**
     * 価格改定戦役（price-revisions）決定9改訂・決定10: 決定的 Stripe Product ID で Product を
     * 解決または新規作成する。
     *
     * <p>{@code deterministicProductId} を Stripe Product の {@code id} にそのまま指定して
     * {@code create} する。既に同一 ID の Product が存在する場合（同時作成競合）は
     * {@code resource_already_exists} を捕捉して {@code retrieve} へ収束する。</p>
     *
     * @param deterministicProductId 決定的 Stripe Product ID（決定10）
     * @param productName            Product 名（表示用）
     * @param metadata               Product の metadata（productKind/productKey を含む）
     * @param taxCode                Stripe 側税コード（null 可）。既存 Product には上書きしない
     * @param idempotencyKey         {@code price-product-create:{deterministicProductId}}
     * @return 解決結果
     */
    ProductResolutionInfo resolveOrCreateProduct(String deterministicProductId, String productName,
            Map<String, String> metadata, String taxCode, String idempotencyKey);

    /** 価格準備セッション用。通信ごとの所有確認に対応しない実装は操作全体の前後で確認する。 */
    default ProductResolutionInfo resolveOrCreateProduct(String deterministicProductId, String productName,
            Map<String, String> metadata, String taxCode, String idempotencyKey, Runnable ownershipCheck) {
        ownershipCheck.run();
        try {
            return resolveOrCreateProduct(deterministicProductId, productName, metadata, taxCode, idempotencyKey);
        } finally {
            ownershipCheck.run();
        }
    }

    /**
     * 価格改定戦役 E群・F群: band snapshot から Stripe Price を作成する。
     *
     * @param stripeProductId        紐づける Stripe Product
     * @param unitAmount             band の {@code inputAmount}
     * @param currency               通貨コード（{@code jpy} 想定）
     * @param recurringInterval      {@code month}/{@code year}
     * @param recurringIntervalCount 周期回数
     * @param taxBehavior            {@code INCLUSIVE}/{@code EXCLUSIVE}
     * @param metadata               {@code revisionId}/{@code bandId} を含む metadata
     * @param idempotencyKey         {@code price-band-create:{bandId}}
     * @return 作成された Stripe Price ID
     */
    String createPriceForRevision(String stripeProductId, long unitAmount, String currency,
            String recurringInterval, int recurringIntervalCount, String taxBehavior,
            Map<String, String> metadata, String idempotencyKey);

    /** 既存callerの引数とSDK再試行設定を維持し、実行所有者だけを追加する。 */
    default String createPriceForRevision(String stripeProductId, long unitAmount, String currency,
            String recurringInterval, int recurringIntervalCount, String taxBehavior,
            Map<String, String> metadata, String idempotencyKey, Runnable ownershipCheck) {
        ownershipCheck.run();
        try {
            return createPriceForRevision(stripeProductId, unitAmount, currency, recurringInterval,
                    recurringIntervalCount, taxBehavior, metadata, idempotencyKey);
        } finally {
            ownershipCheck.run();
        }
    }

    /**
     * 価格改定戦役 F群: {@code revisionId}/{@code bandId} の metadata で既存 Stripe Price を検索する。
     *
     * <p>Stripe Search API（{@code Price.search}）を用いる。見つかった Price の Product を retrieve し、
     * {@code tax_code} も含めて snapshot へ写す（決定3改訂・reconcile の全属性再照合に用いる）。</p>
     *
     * @param revisionId metadata の {@code revisionId}
     * @param bandId     metadata の {@code bandId}
     * @return 見つかった Price の snapshot（無ければ empty）
     */
    java.util.Optional<PriceMetadataSnapshot> findPriceByRevisionAndBandMetadata(String revisionId, String bandId);

    /** 検索後のProduct取得にも所有確認を引き継ぐための価格準備専用overload。 */
    default java.util.Optional<PriceMetadataSnapshot> findPriceByRevisionAndBandMetadata(
            String revisionId, String bandId, Runnable ownershipCheck) {
        ownershipCheck.run();
        try {
            return findPriceByRevisionAndBandMetadata(revisionId, bandId);
        } finally {
            ownershipCheck.run();
        }
    }

    /**
     * 価格改定戦役: 決定的 Product ID の解決結果。
     *
     * @param stripeProductId 解決された Stripe Product ID
     * @param newlyCreated    true: この呼び出しで新規作成された。false: 同時作成競合により retrieve へ収束した
     */
    record ProductResolutionInfo(String stripeProductId, boolean newlyCreated) {}

    /**
     * 価格改定戦役: metadata 検索で見つかった Price + その Product の snapshot。
     *
     * @param stripePriceId          Stripe Price ID
     * @param unitAmount             unit_amount
     * @param currency               currency
     * @param recurringInterval      recurring.interval
     * @param recurringIntervalCount recurring.interval_count
     * @param productTaxCode         Product 実体の tax_code
     * @param taxBehavior            tax_behavior
     * @param productMetadata        Product の metadata（productKind/productKey を含む）
     */
    record PriceMetadataSnapshot(String stripePriceId, long unitAmount, String currency,
            String recurringInterval, int recurringIntervalCount, String productTaxCode,
            String taxBehavior, Map<String, String> productMetadata, Map<String, String> priceMetadata) {

        /** null を運ばせない。 */
        public PriceMetadataSnapshot {
            productMetadata = productMetadata == null ? Map.of() : Map.copyOf(productMetadata);
            priceMetadata = priceMetadata == null ? Map.of() : Map.copyOf(priceMetadata);
        }
    }
    /** 解約撤回時の次回請求を Stripe から読み取る。見積り以外の変更は行わない。 */
    CancelResumeQuote previewCancelResume(String subscriptionId, String customerId);

    default CancelResumeQuote previewDedicatedCancelResume(String subscriptionId, String customerId) {
        throw new UnsupportedOperationException("専用契約のカードを固定した復帰見積に対応していません");
    }

    /** Stripe が保管するカードの参照と画面表示に必要な情報。 */
    record BillingContractCard(String reference, String brand, String last4) { }

    record BillingContractCards(BillingContractCard currentCard, java.util.List<BillingContractCard> savedCards,
                                String generation) { }

    java.util.Optional<BillingContractCards> readBillingContractCards(String subscriptionId, String customerId);

    void updateBillingContractCard(String subscriptionId, String customerId, String cardId, String expectedCurrentCard,
                                   String expectedGeneration, String approvedMarker);


    record CancelResumeLine(String currency, Long amount, Long amountExcludingTax, Long quantity,
                            Long periodStart, Long periodEnd, Boolean proration, String priceId,
                            String description) { }
    record CancelResumeQuote(String subscriptionId, String customerId, String paymentMethodId,
                             String cardBrand, String cardLast4, String currency, Long amountDue,
                             Long amountExcludingTax, Long taxAmount, Long periodStart, Long periodEnd,
                             java.util.List<CancelResumeLine> lines) { }

    /** 既存 RESUME 操作の撤回済み証拠。Stripe への変更は行わない。 */
    java.util.Optional<BillingResumeEvidence> readBillingResumeEvidence(
            String subscriptionId, String customerId, java.util.UUID operationId);
    /** 承認世代と旧契約が一致する引継ぎ差し戻しの証拠を、変更 API を呼ばずに取得する。 */
    java.util.Optional<BillingResumeEvidence> readApprovedHandoverRevertEvidence(
            String subscriptionId, String customerId, java.util.UUID approvalId);

    record BillingResumeEvidence(String subscriptionId, String customerId, java.util.UUID operationId, long periodEnd) { }

}
