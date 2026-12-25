package com.mannschaft.app.payment.stripe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import com.stripe.model.Account;
import com.stripe.model.AccountLink;
import com.stripe.model.BalanceTransaction;
import com.stripe.model.Charge;
import com.stripe.model.Customer;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Price;
import com.stripe.model.Product;
import com.stripe.model.PaymentMethod;
import com.stripe.model.Refund;
import com.stripe.model.SetupIntent;
import com.stripe.model.StripeObject;
import com.stripe.model.Subscription;
import com.stripe.model.Transfer;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.net.Webhook;
import com.stripe.param.AccountCreateParams;
import com.stripe.param.AccountLinkCreateParams;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.CustomerUpdateParams;
import com.stripe.param.PaymentIntentCancelParams;
import com.stripe.param.PaymentIntentCaptureParams;
import com.stripe.param.PaymentIntentCreateParams;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.PaymentMethodAttachParams;
import com.stripe.param.PaymentMethodListParams;
import com.stripe.param.PriceCreateParams;
import com.stripe.param.PriceSearchParams;
import com.stripe.param.PriceUpdateParams;
import com.stripe.param.ProductCreateParams;
import com.stripe.param.ProductUpdateParams;
import com.stripe.model.PriceSearchResult;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;
import com.stripe.param.SetupIntentCreateParams;
import com.stripe.param.InvoiceCreatePreviewParams;
import com.stripe.param.InvoiceRetrieveParams;
import com.stripe.param.InvoiceLineItemCollectionListParams;
import com.stripe.param.InvoiceUpdateParams;
import com.stripe.param.SubscriptionCreateParams;
import com.stripe.param.SubscriptionListParams;
import com.stripe.param.SubscriptionRetrieveParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.TransferReversalCollectionCreateParams;
import com.stripe.param.checkout.SessionCreateParams;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Stripe 決済プロバイダー実装。Stripe Java SDK を使用した本番実装。
 */
@Slf4j
@Service
public class StripePaymentProviderImpl implements StripePaymentProvider {

    private static final String CONTRACT_CARD_GENERATION = "mannschaftContractCardGeneration";
    private static final String FIRST_CONTRACT_CARD_GENERATION = "initial";

    @Value("${mannschaft.stripe.webhook-secret:}")
    private String webhookSecret;

    /** F22.1 Connect Webhook 用の別署名シークレット（platform 用と分離・設計書 03 §2）。 */
    @Value("${mannschaft.stripe.connect-webhook-secret:}")
    private String connectWebhookSecret;

    /**
     * Webhook raw JSON フォールバック解決（basil 黙殺の根治）用の最小パーサ。
     *
     * <p>Stripe 口座の既定 API バージョンが SDK 固定（{@code 2025-02-24.acacia}）と異なる basil 系
     * （{@code 2025-03-31} 以降）の場合、{@link EventDataObjectDeserializer#getObject()} が
     * バージョン不一致で {@code Optional.empty()} を返し、{@code data.object} の型解決が成立しない。
     * その際は raw JSON から {@code id}/{@code object} のみ抽出する用途に限定して使う（業務オブジェクトの
     * 全フィールドは retrieve で再取得するため、ここでの schema 不一致は問題にならない）。</p>
     */
    private final ObjectMapper webhookObjectMapper = new ObjectMapper();

    @Override
    public String createProduct(String name, Long paymentItemId) {
        return createProductInternal(name, paymentItemId, null);
    }

    @Override
    public String createProduct(String name, Long paymentItemId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) throw new IllegalArgumentException("idempotencyKey is required");
        return createProductInternal(name, paymentItemId, idempotencyKey);
    }

    private String createProductInternal(String name, Long paymentItemId, String idempotencyKey) {
        try {
            ProductCreateParams params = ProductCreateParams.builder()
                    .setName(name)
                    .putMetadata("paymentItemId", paymentItemId.toString())
                    .build();
            Product product = idempotencyKey == null ? Product.create(params)
                    : Product.create(params, RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            log.info("Stripe Product 作成: id={}, name={}, paymentItemId={}", product.getId(), name, paymentItemId);
            return product.getId();
        } catch (StripeException e) {
            log.error("Stripe Product 作成失敗: name={}, paymentItemId={}", name, paymentItemId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public String createPrice(String stripeProductId, BigDecimal amount, String currency) {
        try {
            // JPY は最小通貨単位がそのまま円なので乗算不要。他の通貨は100倍する
            long unitAmount = isZeroDecimalCurrency(currency)
                    ? amount.longValue()
                    : amount.multiply(BigDecimal.valueOf(100)).longValue();

            PriceCreateParams params = PriceCreateParams.builder()
                    .setProduct(stripeProductId)
                    .setUnitAmount(unitAmount)
                    .setCurrency(currency.toLowerCase())
                    .build();
            Price price = Price.create(params);
            log.info("Stripe Price 作成: id={}, productId={}, amount={}, currency={}",
                    price.getId(), stripeProductId, amount, currency);
            return price.getId();
        } catch (StripeException e) {
            log.error("Stripe Price 作成失敗: productId={}, amount={}, currency={}",
                    stripeProductId, amount, currency, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public String createRecurringPrice(String stripeProductId, BigDecimal amount, String currency,
                                       com.mannschaft.app.payment.BillingInterval billingInterval) {
        return createRecurringPriceInternal(stripeProductId, amount, currency, billingInterval, null);
    }

    @Override
    public String createRecurringPrice(String stripeProductId, BigDecimal amount, String currency,
                                       com.mannschaft.app.payment.BillingInterval billingInterval, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) throw new IllegalArgumentException("idempotencyKey is required");
        return createRecurringPriceInternal(stripeProductId, amount, currency, billingInterval, idempotencyKey);
    }

    private String createRecurringPriceInternal(String stripeProductId, BigDecimal amount, String currency,
                                                com.mannschaft.app.payment.BillingInterval billingInterval, String idempotencyKey) {
        try {
            long unitAmount = isZeroDecimalCurrency(currency)
                    ? amount.longValue()
                    : amount.multiply(BigDecimal.valueOf(100)).longValue();

            PriceCreateParams.Recurring.Interval interval =
                    billingInterval == com.mannschaft.app.payment.BillingInterval.YEARLY
                            ? PriceCreateParams.Recurring.Interval.YEAR
                            : PriceCreateParams.Recurring.Interval.MONTH;

            PriceCreateParams params = PriceCreateParams.builder()
                    .setProduct(stripeProductId)
                    .setUnitAmount(unitAmount)
                    .setCurrency(currency.toLowerCase())
                    .setRecurring(PriceCreateParams.Recurring.builder()
                            .setInterval(interval)
                            .build())
                    .build();
            Price price = idempotencyKey == null ? Price.create(params)
                    : Price.create(params, RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            log.info("Stripe 継続課金 Price 作成: id={}, productId={}, amount={}, currency={}, interval={}",
                    price.getId(), stripeProductId, amount, currency, billingInterval);
            return price.getId();
        } catch (StripeException e) {
            log.error("Stripe 継続課金 Price 作成失敗: productId={}, amount={}, currency={}, interval={}",
                    stripeProductId, amount, currency, billingInterval, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public void archivePrice(String stripePriceId) {
        try {
            Price price = Price.retrieve(stripePriceId);
            PriceUpdateParams params = PriceUpdateParams.builder()
                    .setActive(false)
                    .build();
            price.update(params);
            log.info("Stripe Price アーカイブ: priceId={}", stripePriceId);
        } catch (StripeException e) {
            log.error("Stripe Price アーカイブ失敗: priceId={}", stripePriceId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public void archiveProduct(String stripeProductId) {
        try {
            Product product = Product.retrieve(stripeProductId);
            ProductUpdateParams params = ProductUpdateParams.builder()
                    .setActive(false)
                    .build();
            product.update(params);
            log.info("Stripe Product アーカイブ: productId={}", stripeProductId);
        } catch (StripeException e) {
            log.error("Stripe Product アーカイブ失敗: productId={}", stripeProductId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public PriceInfo retrievePrice(String stripePriceId) {
        try {
            Price price = Price.retrieve(stripePriceId);
            String currency = price.getCurrency().toUpperCase();
            BigDecimal unitAmount = isZeroDecimalCurrency(currency)
                    ? BigDecimal.valueOf(price.getUnitAmount())
                    : BigDecimal.valueOf(price.getUnitAmount()).divide(BigDecimal.valueOf(100));
            log.info("Stripe Price 取得: priceId={}, productId={}, amount={}, currency={}",
                    stripePriceId, price.getProduct(), unitAmount, currency);
            return new PriceInfo(stripePriceId, price.getProduct(), unitAmount, currency);
        } catch (StripeException e) {
            log.error("Stripe Price 取得失敗: priceId={}", stripePriceId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    /**
     * 価格改定戦役（price-revisions）決定9改訂・決定10。
     *
     * <p>{@code deterministicProductId} を Stripe Product の {@code id} に指定して create する。
     * 同時作成競合（{@code resource_already_exists}）のときのみ retrieve へ収束する
     * （AC-88c）。既存 Product の {@code tax_code} を上書きすることはない（AC-75。既存に対しては
     * create 自体を試みないため、上書き経路が存在しない）。</p>
     */
    @Override
    public ProductResolutionInfo resolveOrCreateProduct(String deterministicProductId, String productName,
                                                          Map<String, String> metadata, String taxCode,
                                                          String idempotencyKey) {
        return resolveOrCreateProduct(deterministicProductId, productName, metadata, taxCode, idempotencyKey, null);
    }

    @Override
    public ProductResolutionInfo resolveOrCreateProduct(String deterministicProductId, String productName,
            Map<String, String> metadata, String taxCode, String idempotencyKey, Runnable ownershipCheck) {
        try {
            ProductCreateParams.Builder builder = ProductCreateParams.builder()
                    .setId(deterministicProductId)
                    .setName(productName)
                    .putAllMetadata(metadata == null ? Map.of() : metadata);
            if (taxCode != null && !taxCode.isBlank()) {
                builder.setTaxCode(taxCode);
            }
            RequestOptions options = priceRevisionOptions().setIdempotencyKey(idempotencyKey).build();
            Product product = priceRevisionCall(ownershipCheck, () -> Product.create(builder.build(), options));
            log.info("価格改定 Stripe Product 新規作成: id={}, name={}", product.getId(), productName);
            return new ProductResolutionInfo(product.getId(), true);
        } catch (InvalidRequestException e) {
            if (isResourceAlreadyExists(e)) {
                try {
                    Product existing = priceRevisionCall(ownershipCheck,
                            () -> Product.retrieve(deterministicProductId, priceRevisionOptions().build()));
                    log.info("価格改定 Stripe Product 解決（競合によりretrieveへ収束）: id={}", existing.getId());
                    return new ProductResolutionInfo(existing.getId(), false);
                } catch (StripeException retrieveError) {
                    log.error("価格改定 Stripe Product retrieve失敗（競合後）: id={}", deterministicProductId,
                            retrieveError);
                    throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                }
            }
            log.error("価格改定 Stripe Product 解決失敗: id={}", deterministicProductId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        } catch (StripeException e) {
            log.error("価格改定 Stripe Product 解決失敗: id={}", deterministicProductId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    /** {@code resource_already_exists} は決定的 ID の同時作成競合を示す唯一の合図である。 */
    private boolean isResourceAlreadyExists(InvalidRequestException e) {
        return e.getStripeError() != null && "resource_already_exists".equals(e.getStripeError().getCode());
    }

    /** 価格改定戦役 E群・F群: band snapshot から Stripe Price を作成する（決定10）。 */
    @Override
    public String createPriceForRevision(String stripeProductId, long unitAmount, String currency,
                                          String recurringInterval, int recurringIntervalCount,
                                          String taxBehavior, Map<String, String> metadata,
                                          String idempotencyKey) {
        return createPriceForRevision(stripeProductId, unitAmount, currency, recurringInterval,
                recurringIntervalCount, taxBehavior, metadata, idempotencyKey, null);
    }

    @Override
    public String createPriceForRevision(String stripeProductId, long unitAmount, String currency,
            String recurringInterval, int recurringIntervalCount, String taxBehavior,
            Map<String, String> metadata, String idempotencyKey, Runnable ownershipCheck) {
        try {
            PriceCreateParams.Recurring.Interval interval = "year".equalsIgnoreCase(recurringInterval)
                    ? PriceCreateParams.Recurring.Interval.YEAR
                    : PriceCreateParams.Recurring.Interval.MONTH;
            PriceCreateParams.TaxBehavior behavior = "INCLUSIVE".equalsIgnoreCase(taxBehavior)
                    ? PriceCreateParams.TaxBehavior.INCLUSIVE
                    : PriceCreateParams.TaxBehavior.EXCLUSIVE;
            PriceCreateParams params = PriceCreateParams.builder()
                    .setProduct(stripeProductId)
                    .setUnitAmount(unitAmount)
                    .setCurrency(currency.toLowerCase())
                    .setTaxBehavior(behavior)
                    .setRecurring(PriceCreateParams.Recurring.builder()
                            .setInterval(interval)
                            .setIntervalCount((long) recurringIntervalCount)
                            .build())
                    .putAllMetadata(metadata == null ? Map.of() : metadata)
                    .build();
            RequestOptions options = priceRevisionOptions().setIdempotencyKey(idempotencyKey).build();
            Price price = priceRevisionCall(ownershipCheck, () -> Price.create(params, options));
            log.info("価格改定 Stripe Price 作成: id={}, productId={}, unitAmount={}",
                    price.getId(), stripeProductId, unitAmount);
            return price.getId();
        } catch (StripeException e) {
            log.error("価格改定 Stripe Price 作成失敗: productId={}, unitAmount={}", stripeProductId, unitAmount, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    /**
     * 価格改定戦役 F群（決定3改訂）: metadata（revisionId/bandId）で既存 Price を検索し、
     * Product の tax_code まで含めて snapshot へ写す。
     */
    @Override
    public java.util.Optional<PriceMetadataSnapshot> findPriceByRevisionAndBandMetadata(
            String revisionId, String bandId) {
        return findPriceByRevisionAndBandMetadata(revisionId, bandId, null);
    }

    @Override
    public java.util.Optional<PriceMetadataSnapshot> findPriceByRevisionAndBandMetadata(
            String revisionId, String bandId, Runnable ownershipCheck) {
        try {
            String query = "metadata['revisionId']:'" + revisionId + "' AND metadata['bandId']:'" + bandId + "'";
            PriceSearchParams params = PriceSearchParams.builder().setQuery(query).setLimit(1L).build();
            PriceSearchResult result = priceRevisionCall(ownershipCheck,
                    () -> Price.search(params, priceRevisionOptions().build()));
            if (result.getData().isEmpty()) {
                return java.util.Optional.empty();
            }
            Price price = result.getData().get(0);
            Product product = priceRevisionCall(ownershipCheck,
                    () -> Product.retrieve(price.getProduct(), priceRevisionOptions().build()));
            Price.Recurring recurring = price.getRecurring();
            long unitAmount = price.getUnitAmount() == null ? 0L : price.getUnitAmount();
            int intervalCount = recurring == null || recurring.getIntervalCount() == null
                    ? 1 : recurring.getIntervalCount().intValue();
            Map<String, String> productMetadata = product.getMetadata() == null ? Map.of() : product.getMetadata();
            Map<String, String> priceMetadata = price.getMetadata() == null ? Map.of() : price.getMetadata();
            return java.util.Optional.of(new PriceMetadataSnapshot(
                    price.getId(), unitAmount, price.getCurrency(),
                    recurring == null ? null : recurring.getInterval(), intervalCount,
                    product.getTaxCode(), price.getTaxBehavior(), productMetadata, priceMetadata));
        } catch (StripeException e) {
            log.error("価格改定 Stripe Price metadata検索失敗: revisionId={}, bandId={}", revisionId, bandId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    private static RequestOptions.RequestOptionsBuilder priceRevisionOptions() {
        return RequestOptions.builder().setConnectTimeout(8_000).setReadTimeout(8_000).setMaxNetworkRetries(1);
    }

    /** SDKの再試行制御は維持し、各通信オペレーションの境界で所有権を確認する。 */
    private static <T> T priceRevisionCall(Runnable ownershipCheck, PriceRevisionStripeOperation<T> operation)
            throws StripeException {
        if (ownershipCheck != null) {
            ownershipCheck.run();
        }
        try {
            return operation.execute();
        } finally {
            if (ownershipCheck != null) {
                ownershipCheck.run();
            }
        }
    }

    /** checked例外を保持して既存のStripeエラー処理へ返す。 */
    @FunctionalInterface
    private interface PriceRevisionStripeOperation<T> {
        T execute() throws StripeException;
    }

    @Override
    public String createCustomer(String email, Long userId) {
        try {
            CustomerCreateParams params = CustomerCreateParams.builder()
                    .setEmail(email)
                    .putMetadata("userId", userId.toString())
                    .build();
            Customer customer = Customer.create(params);
            log.info("Stripe Customer 作成: id={}, email={}, userId={}", customer.getId(), email, userId);
            return customer.getId();
        } catch (StripeException e) {
            log.error("Stripe Customer 作成失敗: email={}, userId={}", email, userId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public String createNotificationCreditCustomer(Long organizationId, String idempotencyKey) {
        try {
            CustomerCreateParams params = CustomerCreateParams.builder()
                    .putMetadata("notificationCreditOrganizationId", organizationId.toString())
                    .build();
            return Customer.create(params, RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey).build()).getId();
        } catch (StripeException e) {
            log.error("通知クレジット Customer 作成失敗: organizationId={}", organizationId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public CheckoutSessionInfo createCheckoutSession(String stripePriceId, String stripeCustomerId,
                                                     Long memberPaymentId, String successUrl, String cancelUrl) {
        try {
            SessionCreateParams params = SessionCreateParams.builder()
                    .setMode(SessionCreateParams.Mode.PAYMENT)
                    .setCustomer(stripeCustomerId)
                    .setSuccessUrl(successUrl)
                    .setCancelUrl(cancelUrl)
                    .addLineItem(SessionCreateParams.LineItem.builder()
                            .setPrice(stripePriceId)
                            .setQuantity(1L)
                            .build())
                    .putMetadata("memberPaymentId", memberPaymentId.toString())
                    .build();
            Session session = Session.create(params);

            LocalDateTime expiresAt = LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(session.getExpiresAt()),
                    UserZoneLocalDateTimeParser.SERVER_ZONE);

            log.info("Stripe Checkout Session 作成: sessionId={}, memberPaymentId={}",
                    session.getId(), memberPaymentId);
            return new CheckoutSessionInfo(session.getId(), session.getUrl(), expiresAt);
        } catch (StripeException e) {
            log.error("Stripe Checkout Session 作成失敗: priceId={}, memberPaymentId={}",
                    stripePriceId, memberPaymentId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public String retrieveTeamTournamentPlatformAccountId() {
        try { return com.stripe.model.Account.retrieve().getId(); }
        catch (StripeException e) {
            log.error("大会チーム費のプラットフォーム口座取得失敗", e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public CheckoutSessionInfo createTeamTournamentCheckoutSession(String stripePriceId, String stripeCustomerId,
            Long memberPaymentId, String successUrl, String cancelUrl, String idempotencyKey) {
        try {
            var params = SessionCreateParams.builder().setMode(SessionCreateParams.Mode.PAYMENT)
                    .setCustomer(stripeCustomerId).setSuccessUrl(successUrl).setCancelUrl(cancelUrl)
                    .addLineItem(SessionCreateParams.LineItem.builder().setPrice(stripePriceId).setQuantity(1L).build())
                    .setClientReferenceId(idempotencyKey)
                    .putMetadata("memberPaymentId", memberPaymentId.toString())
                    .putMetadata("tournamentTeamFee", "1").build();
            var session = Session.create(params, RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            return new CheckoutSessionInfo(session.getId(), session.getUrl(), LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(session.getExpiresAt()), UserZoneLocalDateTimeParser.SERVER_ZONE));
        } catch (StripeException e) {
            log.error("大会チーム費 Checkout 作成失敗: paymentId={}", memberPaymentId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public TeamTournamentCheckoutSessionInfo retrieveTeamTournamentCheckoutSession(String sessionId) {
        try {
            var session = Session.retrieve(sessionId);
            String paymentIntentStatus = session.getPaymentIntent() == null ? null
                    : com.stripe.model.PaymentIntent.retrieve(session.getPaymentIntent()).getStatus();
            return new TeamTournamentCheckoutSessionInfo(session.getId(), session.getUrl(),
                    Instant.ofEpochSecond(session.getExpiresAt()),
                    session.getStatus(), session.getPaymentStatus(), paymentIntentStatus);
        } catch (StripeException e) {
            log.error("大会チーム費 Checkout 取得失敗: sessionId={}", sessionId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public CheckoutSessionInfo createNotificationCreditCheckoutSession(long priceJpy,
                                                                       String stripeCustomerId,
                                                                       Long notificationCreditPurchaseId,
                                                                       String successUrl,
                                                                       String cancelUrl,
                                                                       String idempotencyKey) {
        try {
            var priceData = SessionCreateParams.LineItem.PriceData.builder()
                    .setCurrency("jpy")
                    .setUnitAmount(priceJpy)
                    .setProductData(SessionCreateParams.LineItem.PriceData.ProductData.builder()
                            .setName("通知クレジット")
                            .build())
                    .build();
            SessionCreateParams params = SessionCreateParams.builder()
                    .setMode(SessionCreateParams.Mode.PAYMENT)
                    .setCustomer(stripeCustomerId)
                    .setSuccessUrl(successUrl)
                    .setCancelUrl(cancelUrl)
                    .setClientReferenceId(StripePaymentProvider.notificationCreditCheckoutReference(idempotencyKey))
                    .addLineItem(SessionCreateParams.LineItem.builder().setPriceData(priceData).setQuantity(1L).build())
                    .putMetadata("notificationCreditPurchaseId", notificationCreditPurchaseId.toString())
                    .build();
            Session session = Session.create(params, RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey).build());
            LocalDateTime expiresAt = LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(session.getExpiresAt()), UserZoneLocalDateTimeParser.SERVER_ZONE);
            return new CheckoutSessionInfo(session.getId(), session.getUrl(), expiresAt);
        } catch (StripeException e) {
            log.error("通知クレジット Checkout Session 準備失敗: purchaseId={}", notificationCreditPurchaseId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public CheckoutSessionInfo createBillingSubscriptionCheckoutSession(
            String stripeCustomerId, long priceJpy, String productName, String billingContractId,
            String successUrl, String cancelUrl) {
        try {
            // F20.1 実決済: 自社受取×月額サブスク（Mode.SUBSCRIPTION）。Connect 項目
            // （transfer_data/on_behalf_of/application_fee）は一切含めない（D-2）。Price はインライン price_data
            // （月次 recurring・JPY はゼロ decimal 通貨で乗算不要）で遅延生成する。
            SessionCreateParams params = SessionCreateParams.builder()
                    .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                    .setCustomer(stripeCustomerId)
                    .setSuccessUrl(successUrl)
                    .setCancelUrl(cancelUrl)
                    .addLineItem(SessionCreateParams.LineItem.builder()
                            .setQuantity(1L)
                            .setPriceData(SessionCreateParams.LineItem.PriceData.builder()
                                    .setCurrency("jpy")
                                    .setUnitAmount(priceJpy)
                                    .setRecurring(SessionCreateParams.LineItem.PriceData.Recurring.builder()
                                            .setInterval(SessionCreateParams.LineItem.PriceData.Recurring.Interval.MONTH)
                                            .build())
                                    .setProductData(SessionCreateParams.LineItem.PriceData.ProductData.builder()
                                            .setName(productName)
                                            .build())
                                    .build())
                            .build())
                    .putMetadata("billingContractId", billingContractId)
                    .build();
            Session session = Session.create(params);

            LocalDateTime expiresAt = LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(session.getExpiresAt()),
                    UserZoneLocalDateTimeParser.SERVER_ZONE);

            log.info("F20.1 サブスク Checkout Session 作成: sessionId={}, billingContractId={}, priceJpy={}",
                    session.getId(), billingContractId, priceJpy);
            return new CheckoutSessionInfo(session.getId(), session.getUrl(), expiresAt);
        } catch (StripeException e) {
            log.error("F20.1 サブスク Checkout Session 作成失敗: customerId={}, billingContractId={}, priceJpy={}",
                    stripeCustomerId, billingContractId, priceJpy, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public void cancelBillingSubscriptionImmediately(String subscriptionId, String idempotencyKey) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            // 【残債1 冪等対応】既に canceled 済み（前回 purge retry 等で成功済み）なら再送しない。
            // GDPR purge の管理者手動 retry（GdprPurgeRetryService）は「DB は解約済みだが Stripe 解約が
            // 未確認」な契約を毎回再スキャンして cancelImmediately を呼び直す設計のため、Stripe 側で
            // 既に解約済みの subscription に対して重ねて cancel を呼ぶケースが起こり得る。Stripe の
            // subscription.cancel は「既に canceled」に対して呼ぶと StripeException（invalid_request_error）
            // になるため、事前に状態を見て安全にスキップする（二重解約にはならないが、無駄なエラーログ・
            // retry 失敗誤検知を防ぐ）。
            if ("canceled".equals(subscription.getStatus())) {
                log.info("F20.1 サブスク即時解約（purge 連動）: 既に解約済みのためスキップ id={}", subscriptionId);
                return;
            }
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            // 退会 purge 連動（AC-45）: 期末解約ではなくその場で cancel（課金継続の即時停止）。
            Subscription canceled = subscription.cancel(
                    com.stripe.param.SubscriptionCancelParams.builder().build(), options);
            log.info("F20.1 サブスク即時解約（purge 連動）: id={}, status={}", canceled.getId(), canceled.getStatus());
        } catch (StripeException e) {
            log.error("F20.1 サブスク即時解約失敗: id={}", subscriptionId, e);
            // ★cause を保持する（柱③-B PR-4 Codex検分2巡目 P1-3）。ここで握り潰すと、呼び出し側は
            //   「Stripe の 4xx（恒久・人手が要る）」と「5xx/接続断（一時・再試行で回復する）」を
            //   区別できず、経過時間のような代理指標で推測するしかなくなる。
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public BillingSubscriptionWebhookEventInfo constructBillingSubscriptionEvent(String payload, String sigHeader) {
        Event event;
        try {
            event = Webhook.constructEvent(payload, sigHeader, webhookSecret);
        } catch (SignatureVerificationException e) {
            log.error("F20.1 サブスク Webhook 署名検証失敗", e);
            throw new BusinessException(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        }

        String eventType = event.getType();
        boolean livemode = Boolean.TRUE.equals(event.getLivemode());
        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject stripeObject = resolvePlatformWebhookObject(eventType, deserializer);

        String sessionId = null;
        String billingContractId = null;
        String subscriptionId = null;
        String customerId = null;
        Long currentPeriodEndEpochSec = null;
        String billingOperationId = null;

        if (stripeObject instanceof Session session) {
            sessionId = session.getId();
            subscriptionId = session.getSubscription();
            customerId = session.getCustomer();
            if (session.getMetadata() != null) {
                billingContractId = session.getMetadata().get("billingContractId");
            }
            // checkout.session.completed: 現サイクル終了を焼き付けるため subscription を retrieve する。
            if (subscriptionId != null) {
                try {
                    Subscription sub = Subscription.retrieve(subscriptionId);
                    currentPeriodEndEpochSec = sub.getCurrentPeriodEnd();
                } catch (StripeException e) {
                    log.warn("F20.1 サブスク retrieve 失敗（current_period_end 省略）: subscriptionId={}", subscriptionId);
                }
            }
        } else if (stripeObject instanceof Invoice invoice) {
            subscriptionId = invoice.getSubscription();
            currentPeriodEndEpochSec = invoice.getPeriodEnd();
        } else if (stripeObject instanceof Subscription subscription) {
            subscriptionId = subscription.getId();
            customerId = subscription.getCustomer();
            currentPeriodEndEpochSec = subscription.getCurrentPeriodEnd();
            // PR6b-1 AC-40: pending_update_expired 等は invoice を経由せずに change を解決する必要が
            // あるため、subscription 側の metadata.billingOperationId をここで直接読む。
            if (subscription.getMetadata() != null) {
                billingOperationId = subscription.getMetadata().get("billingOperationId");
            }
        }

        log.info("F20.1 サブスク Webhook 受信: id={}, type={}, sessionId={}, billingContractId={}, subscriptionId={}",
                event.getId(), eventType, sessionId, billingContractId, subscriptionId);
        return new BillingSubscriptionWebhookEventInfo(event.getId(), eventType, livemode,
                sessionId, billingContractId, subscriptionId, customerId, currentPeriodEndEpochSec,
                billingOperationId);
    }

    @Override
    public String createRefund(String stripePaymentIntentId, Long memberPaymentId, Long refundedBy) {
        try {
            RefundCreateParams params = RefundCreateParams.builder()
                    .setPaymentIntent(stripePaymentIntentId)
                    .putMetadata("memberPaymentId", memberPaymentId.toString())
                    .putMetadata("refundedBy", refundedBy.toString())
                    .build();
            Refund refund = Refund.create(params);
            log.info("Stripe Refund 作成: refundId={}, paymentIntentId={}, memberPaymentId={}",
                    refund.getId(), stripePaymentIntentId, memberPaymentId);
            return refund.getId();
        } catch (StripeException e) {
            log.error("Stripe Refund 作成失敗: paymentIntentId={}, memberPaymentId={}",
                    stripePaymentIntentId, memberPaymentId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public RefundableCharge retrieveRefundableCharge(String stripePaymentIntentId) {
        if (stripePaymentIntentId == null || stripePaymentIntentId.isBlank()) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        try {
            PaymentIntent intent = PaymentIntent.retrieve(stripePaymentIntentId);
            if (!"succeeded".equals(intent.getStatus()) || intent.getLatestCharge() == null
                    || intent.getLatestCharge().isBlank()) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            Charge charge = Charge.retrieve(intent.getLatestCharge());
            Long captured = charge.getAmountCaptured();
            Long refunded = charge.getAmountRefunded();
            String currency = charge.getCurrency();
            if (!stripePaymentIntentId.equals(charge.getPaymentIntent()) || !Boolean.TRUE.equals(charge.getPaid())
                    || charge.getId() == null || charge.getId().isBlank() || captured == null || captured <= 0
                    || refunded == null || refunded < 0 || refunded > captured
                    || currency == null || currency.isBlank() || !currency.equalsIgnoreCase(intent.getCurrency())) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            return new RefundableCharge(stripePaymentIntentId, charge.getId(), captured, refunded, currency, charge.getTransfer());
        } catch (StripeException e) {
            log.error("Stripe 返金可能額の照会に失敗しました: paymentIntentId={}", stripePaymentIntentId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public ExplicitRefund createExplicitRefund(String stripePaymentIntentId, long amountMinor, Long memberPaymentId,
                                               Long refundedBy, String idempotencyKey) {
        if (stripePaymentIntentId == null || stripePaymentIntentId.isBlank() || amountMinor <= 0 || memberPaymentId == null
                || refundedBy == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("返金対象・正の金額・試行キーが必要です");
        }
        try {
            RefundCreateParams params = RefundCreateParams.builder().setPaymentIntent(stripePaymentIntentId)
                    .setAmount(amountMinor).putMetadata("memberPaymentId", memberPaymentId.toString())
                    .putMetadata("refundedBy", refundedBy.toString())
                    .putMetadata("mannschaftRefundAttemptKey", idempotencyKey).build();
            RequestOptions options = RequestOptions.builder().setIdempotencyKey(idempotencyKey).build();
            Refund refund = Refund.create(params, options);
            return new ExplicitRefund(refund.getId(), refund.getStatus());
        } catch (StripeException e) {
            log.error("Stripe 返金作成失敗: paymentIntentId={}, memberPaymentId={}", stripePaymentIntentId, memberPaymentId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public Optional<ExplicitRefundDetails> findExplicitRefund(String paymentIntentId, String attemptKey) {
        if (paymentIntentId == null || paymentIntentId.isBlank() || attemptKey == null || attemptKey.isBlank()) {
            throw new IllegalArgumentException("元決済と試行キーが必要です");
        }
        try {
            var params = RefundListParams.builder().setPaymentIntent(paymentIntentId).setLimit(100L).build();
            var matches = new java.util.ArrayList<ExplicitRefundDetails>();
            int scanned = 0;
            for (Refund refund : Refund.list(params).autoPagingIterable()) {
                if (++scanned > 5000) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                if (refund.getMetadata() != null && attemptKey.equals(refund.getMetadata().get("mannschaftRefundAttemptKey"))) {
                    matches.add(toExplicitRefundDetails(refund));
                }
            }
            if (matches.size() > 1) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            return matches.stream().findFirst();
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public ExplicitRefundDetails retrieveExplicitRefund(String refundId) {
        if (refundId == null || refundId.isBlank()) throw new IllegalArgumentException("返金IDが必要です");
        try {
            return toExplicitRefundDetails(Refund.retrieve(refundId));
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    private ExplicitRefundDetails toExplicitRefundDetails(Refund refund) {
        if (refund.getId() == null || refund.getStatus() == null || refund.getPaymentIntent() == null
                || refund.getCharge() == null || refund.getAmount() == null || refund.getCurrency() == null
                || refund.getMetadata() == null || refund.getMetadata().get("mannschaftRefundAttemptKey") == null) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        return new ExplicitRefundDetails(refund.getId(), refund.getStatus(), refund.getPaymentIntent(), refund.getCharge(),
                refund.getAmount(), refund.getCurrency(), refund.getMetadata().get("mannschaftRefundAttemptKey"),
                refund.getMetadata().get("memberPaymentId"), refund.getMetadata().get("refundedBy"));
    }

    @Override
    public SessionStatusInfo retrieveSessionStatus(String stripeCheckoutSessionId) {
        try {
            Session session = Session.retrieve(stripeCheckoutSessionId);
            String paymentIntentId = session.getPaymentIntent();
            String paymentIntentStatus = null;

            if (paymentIntentId != null) {
                com.stripe.model.PaymentIntent pi = com.stripe.model.PaymentIntent.retrieve(paymentIntentId);
                paymentIntentStatus = pi.getStatus();
            }

            log.info("Stripe Session 状態取得: sessionId={}, paymentStatus={}, piStatus={}",
                    stripeCheckoutSessionId, session.getPaymentStatus(), paymentIntentStatus);
            return new SessionStatusInfo(session.getPaymentStatus(), paymentIntentId, paymentIntentStatus);
        } catch (StripeException e) {
            log.error("Stripe Session 状態取得失敗: sessionId={}", stripeCheckoutSessionId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public WebhookEventInfo constructEvent(String payload, String sigHeader) {
        Event event;
        try {
            event = Webhook.constructEvent(payload, sigHeader, webhookSecret);
        } catch (SignatureVerificationException e) {
            log.error("Stripe Webhook 署名検証失敗", e);
            throw new BusinessException(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        }

        String eventType = event.getType();
        log.info("Stripe Webhook イベント受信: type={}", eventType);

        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject stripeObject = resolvePlatformWebhookObject(eventType, deserializer);

        String sessionId = null;
        String paymentIntentId = null;
        String memberPaymentId = null;
        String subscriptionId = null;
        BigDecimal amountReceived = null;
        String receiptUrl = null;
        String refundId = null;
        BigDecimal refundAmount = null;
        BigDecimal paymentIntentAmount = null;
        Long notificationCreditPurchaseId = null;
        WebhookPaymentDetails paymentDetails = null;

        if (stripeObject instanceof Session session) {
            sessionId = session.getId();
            paymentIntentId = session.getPaymentIntent();
            subscriptionId = session.getSubscription();
            Map<String, String> metadata = session.getMetadata();
            if (metadata != null) {
                memberPaymentId = metadata.get("memberPaymentId");
                notificationCreditPurchaseId = notificationCreditPurchaseId(metadata);
                if (notificationCreditPurchaseId != null || "1".equals(metadata.get("tournamentTeamFee"))) {
                    paymentDetails = new WebhookPaymentDetails(session.getCustomer(), session.getCurrency(),
                            session.getAmountTotal(), session.getPaymentStatus(), session.getMode(),
                            session.getClientReferenceId());
                }
            }
        } else if (stripeObject instanceof PaymentIntent pi) {
            paymentIntentId = pi.getId();
            paymentIntentAmount = pi.getAmount() == null ? null : BigDecimal.valueOf(pi.getAmount());
            amountReceived = pi.getAmountReceived() == null ? null : BigDecimal.valueOf(pi.getAmountReceived());
            Map<String, String> metadata = pi.getMetadata();
            if (metadata != null) {
                memberPaymentId = metadata.get("memberPaymentId");
                notificationCreditPurchaseId = notificationCreditPurchaseId(metadata);
            }
            if (notificationCreditPurchaseId != null) {
                paymentDetails = new WebhookPaymentDetails(pi.getCustomer(), pi.getCurrency(),
                        pi.getAmountReceived(), pi.getStatus(), null, null);
            } else if (pi.getLatestCharge() != null) {
                // 最新 Charge から receipt_url を取得
                try {
                    Charge charge = Charge.retrieve(pi.getLatestCharge());
                    receiptUrl = charge.getReceiptUrl();
                } catch (StripeException e) {
                    log.warn("Charge 取得失敗（receipt_url 省略）: chargeId={}", pi.getLatestCharge());
                }
            }
        } else if (stripeObject instanceof Charge charge && "charge.refunded".equals(eventType)) {
            // charge.refunded は Refund ではなく Charge が正本。累計と実キャプチャ額で全額か判定する。
            paymentIntentId = charge.getPaymentIntent();
            refundAmount = charge.getAmountRefunded() == null ? null : BigDecimal.valueOf(charge.getAmountRefunded());
            paymentIntentAmount = charge.getAmountCaptured() == null ? null : BigDecimal.valueOf(charge.getAmountCaptured());
        } else if (stripeObject instanceof Refund refundObj) {
            refundId = refundObj.getId();
            paymentIntentId = refundObj.getPaymentIntent();
            refundAmount = BigDecimal.valueOf(refundObj.getAmount());
            Map<String, String> metadata = refundObj.getMetadata();
            if (metadata != null) {
                memberPaymentId = metadata.get("memberPaymentId");
            }
        }

        return new WebhookEventInfo(eventType, sessionId, paymentIntentId,
                memberPaymentId, subscriptionId, amountReceived, receiptUrl,
                refundId, refundAmount, paymentIntentAmount, notificationCreditPurchaseId, paymentDetails);
    }

    private Long notificationCreditPurchaseId(Map<String, String> metadata) {
        String value = metadata.get("notificationCreditPurchaseId");
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            log.warn("notificationCreditPurchaseId を数値として読み取れませんでした");
            return null;
        }
    }

    // ========================================
    // F22.1 謝礼決済 Connect（P2-a 実装）
    // ========================================

    @Override
    public String createConnectAccount(String country, ScopeKind scopeKind, Long scopeId) {
        try {
            AccountCreateParams params = AccountCreateParams.builder()
                    .setType(AccountCreateParams.Type.EXPRESS)
                    .setCountry(country)
                    .setCapabilities(AccountCreateParams.Capabilities.builder()
                            .setTransfers(AccountCreateParams.Capabilities.Transfers.builder()
                                    .setRequested(true)
                                    .build())
                            .build())
                    .putMetadata("scopeKind", scopeKind.name())
                    .putMetadata("scopeId", String.valueOf(scopeId))
                    .build();
            Account account = Account.create(params);
            log.info("Stripe Connect アカウント作成: id={}, scopeKind={}, scopeId={}",
                    account.getId(), scopeKind, scopeId);
            return account.getId();
        } catch (StripeException e) {
            log.error("Stripe Connect アカウント作成失敗: scopeKind={}, scopeId={}", scopeKind, scopeId, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public AccountLinkInfo createAccountLink(String stripeAccountId, String returnUrl, String refreshUrl) {
        try {
            AccountLinkCreateParams params = AccountLinkCreateParams.builder()
                    .setAccount(stripeAccountId)
                    .setType(AccountLinkCreateParams.Type.ACCOUNT_ONBOARDING)
                    .setReturnUrl(returnUrl)
                    .setRefreshUrl(refreshUrl)
                    .build();
            AccountLink link = AccountLink.create(params);
            LocalDateTime expiresAt = LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(link.getExpiresAt()), UserZoneLocalDateTimeParser.SERVER_ZONE);
            log.info("Stripe AccountLink 作成: account={}", stripeAccountId);
            return new AccountLinkInfo(link.getUrl(), expiresAt);
        } catch (StripeException e) {
            log.error("Stripe AccountLink 作成失敗: account={}", stripeAccountId, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public ConnectAccountInfo retrieveConnectAccount(String stripeAccountId) {
        try {
            Account account = Account.retrieve(stripeAccountId);
            return toConnectAccountInfo(account);
        } catch (StripeException e) {
            log.error("Stripe Connect アカウント取得失敗: account={}", stripeAccountId, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public ConnectWebhookEventInfo constructConnectEvent(String payload, String sigHeader) {
        Event event;
        try {
            event = Webhook.constructEvent(payload, sigHeader, connectWebhookSecret);
        } catch (SignatureVerificationException e) {
            log.error("Stripe Connect Webhook 署名検証失敗", e);
            throw new BusinessException(ConnectPaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        }

        String eventType = event.getType();
        boolean livemode = Boolean.TRUE.equals(event.getLivemode());
        log.info("Stripe Connect Webhook イベント受信: id={}, type={}", event.getId(), eventType);

        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject stripeObject = resolveStripeObject(deserializer);

        String stripeAccountId = null;
        boolean chargesEnabled = false;
        boolean payoutsEnabled = false;
        List<String> requirementsDue = Collections.emptyList();

        if (stripeObject instanceof Account account) {
            stripeAccountId = account.getId();
            ConnectAccountInfo info = toConnectAccountInfo(account);
            chargesEnabled = info.chargesEnabled();
            payoutsEnabled = info.payoutsEnabled();
            requirementsDue = info.requirementsDue();
        } else {
            // deauthorized 等は account フィールド（event.account）が対象アカウントを示す
            stripeAccountId = event.getAccount();
        }

        return new ConnectWebhookEventInfo(event.getId(), eventType, livemode,
                stripeAccountId, chargesEnabled, payoutsEnabled, requirementsDue);
    }

    // ========================================
    // F22.1 謝礼決済 与信（P2-b 実装・Destination Charge）
    // ========================================

    @Override
    public PaymentIntentInfo createDestinationPaymentIntent(long chargeAmountMinor, String currency,
                                                            String payerCustomerId, long applicationFeeMinor,
                                                            String destinationAccountId, CaptureMethod captureMethod,
                                                            String idempotencyKey) {
        try {
            PaymentIntentCreateParams.CaptureMethod stripeCaptureMethod =
                    captureMethod == CaptureMethod.AUTOMATIC
                            ? PaymentIntentCreateParams.CaptureMethod.AUTOMATIC
                            : PaymentIntentCreateParams.CaptureMethod.MANUAL;

            PaymentIntentCreateParams params = PaymentIntentCreateParams.builder()
                    .setAmount(chargeAmountMinor)
                    .setCurrency(currency.toLowerCase())
                    .setCustomer(payerCustomerId)
                    .setCaptureMethod(stripeCaptureMethod)
                    .setApplicationFeeAmount(applicationFeeMinor)
                    .setOnBehalfOf(destinationAccountId)
                    .setTransferData(PaymentIntentCreateParams.TransferData.builder()
                            .setDestination(destinationAccountId)
                            .build())
                    .build();

            // idempotency_key で再送時の二重作成を Stripe 側でも防ぐ（設計書 02 §9）。
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            PaymentIntent intent = PaymentIntent.create(params, options);
            log.info("Stripe Destination PaymentIntent 作成: id={}, captureMethod={}, destination={}, amount={}, appFee={}",
                    intent.getId(), captureMethod, destinationAccountId, chargeAmountMinor, applicationFeeMinor);
            return new PaymentIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
        } catch (StripeException e) {
            log.error("Stripe Destination PaymentIntent 作成失敗: destination={}, amount={}",
                    destinationAccountId, chargeAmountMinor, e);
            throw new BusinessException(ConnectPaymentErrorCode.AUTHORIZATION_FAILED, e);
        }
    }

    @Override
    public PaymentIntentInfo createDestinationPaymentIntent(long chargeAmountMinor, String currency,
                                                            String payerCustomerId, long applicationFeeMinor,
                                                            String destinationAccountId, CaptureMethod captureMethod,
                                                            String idempotencyKey, Map<String, String> metadata) {
        try {
            PaymentIntentCreateParams.CaptureMethod stripeCaptureMethod =
                    captureMethod == CaptureMethod.AUTOMATIC
                            ? PaymentIntentCreateParams.CaptureMethod.AUTOMATIC
                            : PaymentIntentCreateParams.CaptureMethod.MANUAL;
            PaymentIntentCreateParams.Builder params = PaymentIntentCreateParams.builder()
                    .setAmount(chargeAmountMinor)
                    .setCurrency(currency.toLowerCase())
                    .setCustomer(payerCustomerId)
                    .setCaptureMethod(stripeCaptureMethod)
                    .setApplicationFeeAmount(applicationFeeMinor)
                    .setOnBehalfOf(destinationAccountId)
                    .setTransferData(PaymentIntentCreateParams.TransferData.builder()
                            .setDestination(destinationAccountId)
                            .build());
            if (metadata != null && !metadata.isEmpty()) {
                params.putAllMetadata(metadata);
            }
            PaymentIntent intent = PaymentIntent.create(params.build(), RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build());
            return new PaymentIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
        } catch (StripeException e) {
            log.error("Stripe Destination PaymentIntent の作成に失敗しました: destination={}, amount={}",
                    destinationAccountId, chargeAmountMinor, e);
            throw new BusinessException(ConnectPaymentErrorCode.AUTHORIZATION_FAILED, e);
        }
    }

    @Override
    public PaymentIntentInfo createAndConfirmDestinationPaymentIntent(long chargeAmountMinor, String currency,
                                                                      String payerCustomerId, long applicationFeeMinor,
                                                                      String destinationAccountId,
                                                                      CaptureMethod captureMethod,
                                                                      String paymentMethodId, String idempotencyKey) {
        try {
            PaymentIntentCreateParams.CaptureMethod stripeCaptureMethod =
                    captureMethod == CaptureMethod.AUTOMATIC
                            ? PaymentIntentCreateParams.CaptureMethod.AUTOMATIC
                            : PaymentIntentCreateParams.CaptureMethod.MANUAL;

            // 既存 createDestinationPaymentIntent と同一の destination/on_behalf_of/application_fee/capture_method に、
            // off-session 即時確定（payment_method + confirm + off_session）を加える（R2-1・設計書 02 §4.1）。
            PaymentIntentCreateParams params = PaymentIntentCreateParams.builder()
                    .setAmount(chargeAmountMinor)
                    .setCurrency(currency.toLowerCase())
                    .setCustomer(payerCustomerId)
                    .setCaptureMethod(stripeCaptureMethod)
                    .setApplicationFeeAmount(applicationFeeMinor)
                    .setOnBehalfOf(destinationAccountId)
                    .setTransferData(PaymentIntentCreateParams.TransferData.builder()
                            .setDestination(destinationAccountId)
                            .build())
                    .setPaymentMethod(paymentMethodId)
                    .setConfirm(true)
                    .setOffSession(true)
                    .build();

            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            PaymentIntent intent = PaymentIntent.create(params, options);
            log.info("Stripe off-session 即時確定 PaymentIntent 作成: id={}, status={}, captureMethod={}, destination={}, "
                            + "amount={}, appFee={}",
                    intent.getId(), intent.getStatus(), captureMethod, destinationAccountId, chargeAmountMinor,
                    applicationFeeMinor);

            // confirm=true でも 3DS 要求（requires_action）等で succeeded にならない場合は、off-session では完結不能。
            // 孤児 PI を残さず cancel し、専用例外で症状を露出する（症状を隠さない・R2-1）。
            String status = intent.getStatus();
            if (!"succeeded".equals(status) && !"requires_capture".equals(status) && !"processing".equals(status)) {
                log.warn("off-session 確定が succeeded に至らず（status={}）。PI を cancel して専用例外で拒否: piId={}",
                        status, intent.getId());
                safeCancelPaymentIntent(intent.getId(), "offsession-cancel-" + idempotencyKey);
                throw new OffSessionConfirmationException(
                        status, "off-session confirm did not succeed: status=" + status, null);
            }
            return new PaymentIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
        } catch (com.stripe.exception.CardException e) {
            // authentication_required / card_declined 等。Stripe が PI を生成済みなら cancel して孤児を残さない。
            String piId = (e.getStripeError() != null && e.getStripeError().getPaymentIntent() != null)
                    ? e.getStripeError().getPaymentIntent().getId() : null;
            if (piId != null) {
                safeCancelPaymentIntent(piId, "offsession-cancel-" + idempotencyKey);
            }
            log.warn("off-session 確定がカード認証要求/拒否で失敗: code={}, declineCode={}, piId={}",
                    e.getCode(), e.getDeclineCode(), piId, e);
            throw new OffSessionConfirmationException(e.getCode(), e.getMessage(), e);
        } catch (StripeException e) {
            log.error("Stripe off-session 確定 PaymentIntent 作成失敗: destination={}, amount={}",
                    destinationAccountId, chargeAmountMinor, e);
            throw new BusinessException(ConnectPaymentErrorCode.AUTHORIZATION_FAILED, e);
        }
    }

    /**
     * 確定に至らなかった PaymentIntent を cancel する（孤児を残さない・R2-1）。
     * cancel 自体の失敗は本来の確定失敗を覆い隠さないため警告ログに留め、握り潰さず元の失敗を呼び出し側へ返す。
     */
    private void safeCancelPaymentIntent(String paymentIntentId, String idempotencyKey) {
        try {
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId);
            RequestOptions options = RequestOptions.builder().setIdempotencyKey(idempotencyKey).build();
            intent.cancel(PaymentIntentCancelParams.builder().build(), options);
            log.info("off-session 確定失敗の PI を cancel（孤児防止）: piId={}", paymentIntentId);
        } catch (StripeException ce) {
            log.warn("off-session 確定失敗の PI cancel に失敗（要運用確認・本来の失敗は別途返却）: piId={}",
                    paymentIntentId, ce);
        }
    }

    @Override
    public PaymentIntentInfo captureManualPaymentIntent(String paymentIntentId, String idempotencyKey) {
        try {
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId);
            // idempotency_key で再送時の二重 capture を Stripe 側でも拒否する（設計書 02 §5.3・二重防御）。
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            PaymentIntent captured = intent.capture(PaymentIntentCaptureParams.builder().build(), options);
            log.info("Stripe PaymentIntent capture 確定: id={}, status={}", captured.getId(), captured.getStatus());
            return new PaymentIntentInfo(captured.getId(), captured.getClientSecret(), captured.getStatus());
        } catch (StripeException e) {
            log.error("Stripe PaymentIntent capture 失敗: id={}", paymentIntentId, e);
            throw new BusinessException(ConnectPaymentErrorCode.CAPTURE_FAILED, e);
        }
    }

    @Override
    public PaymentIntentInfo captureManualPaymentIntent(
            String paymentIntentId, long amountToCaptureMinor,
            Long applicationFeeAmountMinor, String idempotencyKey) {
        try {
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();

            // amount_to_capture は与信額以下でなければならない（overcapture は使わない・設計書 F03.11.1 §4.1-3）。
            // final_capture は既定の true のままとし、残額は Stripe に自動解放させる（§4.1-1・取消 API を別途呼ばない）。
            PaymentIntentCaptureParams.Builder params = PaymentIntentCaptureParams.builder()
                    .setAmountToCapture(amountToCaptureMinor);
            if (applicationFeeAmountMinor != null) {
                // 運営手数料はキャプチャ額に対して上書きする（A_eff = min(A, F)・§3.5.3）。
                // Stripe 側もキャプチャ額を上限に丸めるため二重に安全である。
                params.setApplicationFeeAmount(applicationFeeAmountMinor);
            }

            PaymentIntent captured = intent.capture(params.build(), options);
            log.info("Stripe PaymentIntent 部分 capture 確定: id={}, status={}, amount={}, applicationFee={}",
                    captured.getId(), captured.getStatus(), amountToCaptureMinor, applicationFeeAmountMinor);
            return new PaymentIntentInfo(captured.getId(), captured.getClientSecret(), captured.getStatus());
        } catch (StripeException e) {
            log.error("Stripe PaymentIntent 部分 capture 失敗: id={}, amount={}", paymentIntentId, amountToCaptureMinor, e);
            throw new BusinessException(ConnectPaymentErrorCode.CAPTURE_FAILED, e);
        }
    }

    @Override
    public PaymentIntentInfo retrievePaymentIntentClientSecret(String paymentIntentId) {
        try {
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId);
            // clientSecret はログに出さない（PCI・03 §10）。status のみ記録する。
            log.info("Stripe PaymentIntent retrieve（札主の決済確認用・clientSecret 非ログ）: id={}, status={}",
                    intent.getId(), intent.getStatus());
            return new PaymentIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
        } catch (StripeException e) {
            log.error("Stripe PaymentIntent retrieve 失敗: id={}", paymentIntentId, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public ConnectRefundInfo createConnectRefund(String paymentIntentId, long amountMinor, String reason,
                                                 boolean reverseTransfer, boolean refundApplicationFee,
                                                 String idempotencyKey) {
        try {
            RefundCreateParams.Builder builder = RefundCreateParams.builder()
                    .setPaymentIntent(paymentIntentId)
                    .setAmount(amountMinor)
                    .setReverseTransfer(reverseTransfer)
                    .setRefundApplicationFee(refundApplicationFee);
            RefundCreateParams.Reason mappedReason = toRefundReason(reason);
            if (mappedReason != null) {
                builder.setReason(mappedReason);
            }
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            Refund refund = Refund.create(builder.build(), options);
            log.info("Stripe Connect Refund 作成: refundId={}, piId={}, amount={}, reverseTransfer={}, refundAppFee={}",
                    refund.getId(), paymentIntentId, amountMinor, reverseTransfer, refundApplicationFee);
            return new ConnectRefundInfo(refund.getId(), refund.getStatus());
        } catch (StripeException e) {
            log.error("Stripe Connect Refund 作成失敗: piId={}, amount={}", paymentIntentId, amountMinor, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public ConnectRefundInfo createConnectRefund(String paymentIntentId, long amountMinor, String reason,
            boolean reverseTransfer, boolean refundApplicationFee, String idempotencyKey, Map<String, String> metadata) {
        try {
            RefundCreateParams.Builder builder = RefundCreateParams.builder().setPaymentIntent(paymentIntentId)
                    .setAmount(amountMinor).setReverseTransfer(reverseTransfer).setRefundApplicationFee(refundApplicationFee)
                    .putAllMetadata(metadata);
            RefundCreateParams.Reason mapped = toRefundReason(reason);
            if (mapped != null) builder.setReason(mapped);
            Refund refund = Refund.create(builder.build(), RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            return new ConnectRefundInfo(refund.getId(), refund.getStatus());
        } catch (StripeException e) {
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public Optional<EscrowRefundDetails> findEscrowRefund(String paymentIntentId, String attemptId) {
        if (paymentIntentId == null || paymentIntentId.isBlank() || attemptId == null || attemptId.isBlank()) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        try {
            var params = RefundListParams.builder().setPaymentIntent(paymentIntentId).setLimit(100L).build();
            var matches = new java.util.ArrayList<EscrowRefundDetails>();
            int scanned = 0;
            for (Refund refund : Refund.list(params).autoPagingIterable()) {
                if (++scanned > 5000) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                var metadata = refund.getMetadata();
                if (metadata == null || !attemptId.equals(metadata.get("mannschaftEscrowRefundAttempt"))) continue;
                matches.add(toEscrowRefundDetails(refund));
            }
            if (matches.size() > 1) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            return matches.stream().findFirst();
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public EscrowRefundDetails retrieveEscrowRefund(String refundId) {
        if (refundId == null || refundId.isBlank()) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        try {
            return toEscrowRefundDetails(Refund.retrieve(refundId));
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    private EscrowRefundDetails toEscrowRefundDetails(Refund refund) {
        if (refund.getId() == null || refund.getStatus() == null || refund.getPaymentIntent() == null
                || refund.getCharge() == null || refund.getAmount() == null || refund.getCurrency() == null) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        var metadata = refund.getMetadata() == null ? Map.<String, String>of() : Map.copyOf(refund.getMetadata());
        return new EscrowRefundDetails(refund.getId(), refund.getStatus(), refund.getPaymentIntent(),
                refund.getCharge(), refund.getAmount(), refund.getCurrency(), refund.getTransferReversal(), metadata);
    }

    @Override
    public Optional<EscrowReversalDetails> findEscrowReversal(String transferId, String attemptId) {
        if (transferId == null || transferId.isBlank() || attemptId == null || attemptId.isBlank()) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        try {
            Transfer transfer = Transfer.retrieve(transferId);
            var params = com.stripe.param.TransferReversalCollectionListParams.builder().setLimit(100L).build();
            var matches = new java.util.ArrayList<EscrowReversalDetails>();
            int scanned = 0;
            for (var reversal : transfer.getReversals().list(params).autoPagingIterable()) {
                if (++scanned > 5000) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                var metadata = reversal.getMetadata();
                if (metadata == null || !attemptId.equals(metadata.get("mannschaftEscrowRefundAttempt"))) continue;
                if (reversal.getId() == null || reversal.getTransfer() == null || reversal.getAmount() == null || reversal.getCurrency() == null) {
                    throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                }
                matches.add(new EscrowReversalDetails(reversal.getId(), reversal.getTransfer(), reversal.getAmount(),
                        reversal.getCurrency(), Map.copyOf(metadata)));
            }
            if (matches.size() > 1) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            return matches.stream().findFirst();
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public EscrowReversalDetails retrieveEscrowReversal(String transferId, String reversalId) {
        if (transferId == null || transferId.isBlank() || reversalId == null || reversalId.isBlank()) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        try {
            var reversal = Transfer.retrieve(transferId).getReversals().retrieve(reversalId);
            if (reversal.getId() == null || reversal.getTransfer() == null || reversal.getAmount() == null || reversal.getCurrency() == null) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            var metadata = reversal.getMetadata() == null ? Map.<String, String>of() : Map.copyOf(reversal.getMetadata());
            return new EscrowReversalDetails(reversal.getId(), reversal.getTransfer(), reversal.getAmount(),
                    reversal.getCurrency(), metadata, reversal.getSourceRefund());
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public String retrieveTransferDestination(String transferId) {
        if (transferId == null || transferId.isBlank()) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        try {
            return Transfer.retrieve(transferId).getDestination();
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public String resolveTransferIdFromPaymentIntent(String paymentIntentId) {
        try {
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId);
            String chargeId = intent.getLatestCharge();
            if (chargeId == null) {
                log.warn("Transfer 解決不能（latest_charge なし）: piId={}", paymentIntentId);
                return null;
            }
            Charge charge = Charge.retrieve(chargeId);
            String transferId = charge.getTransfer();
            log.info("Transfer 解決: piId={}, chargeId={}, transferId={}", paymentIntentId, chargeId, transferId);
            return transferId;
        } catch (StripeException e) {
            log.error("Transfer 解決失敗: piId={}", paymentIntentId, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public long retrieveChargeProcessingFee(String paymentIntentId) {
        try {
            // latest_charge.balance_transaction を一度の retrieve で展開し、追加往復を避ける（§6.3）。
            PaymentIntentRetrieveParams params = PaymentIntentRetrieveParams.builder()
                    .addExpand("latest_charge.balance_transaction")
                    .build();
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId, params, null);

            Charge charge = intent.getLatestChargeObject();
            if (charge == null) {
                // latest_charge 未解決（capture 前/異常）。0 と誤認させず pending 番兵で上申する。
                log.warn("実手数料未取得（latest_charge なし・pending 扱い）: piId={}", paymentIntentId);
                return PROCESSING_FEE_PENDING;
            }
            BalanceTransaction bt = charge.getBalanceTransactionObject();
            if (bt == null || bt.getFee() == null) {
                // balance_transaction 未展開/未確定。後続バッチで補完できるよう pending 番兵を返す。
                log.warn("実手数料未取得（balance_transaction 未確定・pending 扱い）: piId={}, chargeId={}",
                        paymentIntentId, charge.getId());
                return PROCESSING_FEE_PENDING;
            }
            // status='pending' の間は fee が暫定/未確定でありうるため、available 確定まで pending 番兵を返す。
            if (!"available".equals(bt.getStatus())) {
                log.warn("実手数料未確定（balance_transaction.status={}・pending 扱い）: piId={}, fee={}",
                        bt.getStatus(), paymentIntentId, bt.getFee());
                return PROCESSING_FEE_PENDING;
            }
            long fee = bt.getFee();
            log.info("Stripe 実手数料取得: piId={}, chargeId={}, btId={}, fee={}（minor）",
                    paymentIntentId, charge.getId(), bt.getId(), fee);
            return fee;
        } catch (StripeException e) {
            log.error("Stripe 実手数料取得失敗: piId={}", paymentIntentId, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public void reverseTransfer(String transferId, long amountMinor, String idempotencyKey) {
        try {
            Transfer transfer = Transfer.retrieve(transferId);
            TransferReversalCollectionCreateParams params = TransferReversalCollectionCreateParams.builder()
                    .setAmount(amountMinor)
                    // 設定A: application_fee は巻き戻さない（1.4% keep）。Stripe 既定 false だが明示しない（API 既定に従う）。
                    .build();
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            transfer.getReversals().create(params, options);
            log.info("Stripe Transfer 巻き戻し（reversal）: transferId={}, amount={}", transferId, amountMinor);
        } catch (StripeException e) {
            log.error("Stripe Transfer 巻き戻し失敗: transferId={}, amount={}", transferId, amountMinor, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public void reverseTransfer(String transferId, long amountMinor, String idempotencyKey, Map<String, String> metadata) {
        try {
            Transfer transfer = Transfer.retrieve(transferId);
            var params = TransferReversalCollectionCreateParams.builder().setAmount(amountMinor).putAllMetadata(metadata).build();
            transfer.getReversals().create(params, RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
        } catch (StripeException e) {
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    /**
     * 設計書 02 §6.1 の reason 文字列を Stripe の {@link RefundCreateParams.Reason} へ写す。
     *
     * <p>Stripe が受理する固定値は {@code duplicate}/{@code fraudulent}/{@code requested_by_customer} のみ。
     * {@code cancellation} 等の業務都合理由はこれらに含まれないため、業務理由の詳細は
     * {@code refunds.reason}/{@code reason_detail}（自社台帳）に保持し、Stripe へは
     * {@code requested_by_customer} に正規化する（マッピング不能でも握り潰さず台帳側に保持）。</p>
     */
    private RefundCreateParams.Reason toRefundReason(String reason) {
        if (reason == null) {
            return null;
        }
        return switch (reason) {
            case "duplicate" -> RefundCreateParams.Reason.DUPLICATE;
            case "fraudulent" -> RefundCreateParams.Reason.FRAUDULENT;
            default -> RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER;
        };
    }

    @Override
    public void cancelAuthorization(String paymentIntentId, String idempotencyKey) {
        try {
            PaymentIntent intent = PaymentIntent.retrieve(paymentIntentId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            intent.cancel(PaymentIntentCancelParams.builder().build(), options);
            log.info("Stripe PaymentIntent 与信取消: id={}", paymentIntentId);
        } catch (StripeException e) {
            log.error("Stripe PaymentIntent 与信取消失敗: id={}", paymentIntentId, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    // ========================================
    private static final String NOTIFICATION_CARD_REGISTRATION = "notificationCreditCardRegistration";

    @Override
    public SetupIntentInfo createNotificationCardSetup(String registrationId) {
        try {
            var intent = SetupIntent.create(SetupIntentCreateParams.builder()
                    .addPaymentMethodType("card")
                    .setUsage(SetupIntentCreateParams.Usage.ON_SESSION)
                    .putMetadata(NOTIFICATION_CARD_REGISTRATION, registrationId)
                    .build(), notificationCardOptions("notification-card-setup-" + registrationId));
            return new SetupIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
        } catch (StripeException e) {
            throw notificationCardApiError("setup creation", e);
        }
    }

    @Override
    public NotificationCardSetup getNotificationCardSetup(String setupId) {
        try {
            var intent = SetupIntent.retrieve(setupId, notificationCardOptions(null));
            return new NotificationCardSetup(intent.getMetadata() == null ? null : intent.getMetadata().get(NOTIFICATION_CARD_REGISTRATION),
                    intent.getCustomer(), intent.getStatus(), intent.getPaymentMethod());
        } catch (StripeException e) {
            throw notificationCardApiError("setup lookup", e);
        }
    }

    @Override
    public NotificationCardMethod getNotificationCardMethod(String paymentMethodId) {
        try {
            var method = PaymentMethod.retrieve(paymentMethodId, notificationCardOptions(null));
            var card = method.getCard();
            return new NotificationCardMethod(method.getCustomer(), method.getType(),
                    card == null ? null : card.getBrand(), card == null ? null : card.getLast4());
        } catch (StripeException e) {
            throw notificationCardApiError("method lookup", e);
        }
    }

    @Override
    public void attachNotificationCardMethod(String paymentMethodId, String customerId, String registrationId) {
        try {
            var method = PaymentMethod.retrieve(paymentMethodId, notificationCardOptions(null));
            if (!paymentMethodId.equals(method.getId()) || !"card".equals(method.getType())) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            if (customerId.equals(method.getCustomer())) {
                return;
            }
            if (method.getCustomer() != null) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            var attached = method.attach(PaymentMethodAttachParams.builder().setCustomer(customerId).build(),
                    notificationCardOptions("notification-card-attach-" + registrationId));
            if (!paymentMethodId.equals(attached.getId()) || !customerId.equals(attached.getCustomer())) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
        } catch (StripeException e) {
            throw notificationCardApiError("method attachment", e);
        }
    }

    private static RequestOptions notificationCardOptions(String idempotencyKey) {
        var options = RequestOptions.builder().setConnectTimeout(5_000).setReadTimeout(5_000).setMaxNetworkRetries(0);
        if (idempotencyKey != null) {
            options.setIdempotencyKey(idempotencyKey);
        }
        return options.build();
    }

    private BusinessException notificationCardApiError(String operation, StripeException e) {
        // Stripeの例外本文には支払手段やSetupIntentの機密値が含まれ得る。
        log.warn("Stripe notification card API failed: operation={}, status={}", operation, e.getStatusCode());
        return new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
    }

    // F08.9 P5 継続課金（SetupIntent 基盤＋Subscription 実装）
    // ========================================

    @Override
    public SetupIntentInfo createSetupIntent(String customerId) {
        try {
            // usage=off_session: 将来の自動課金（次サイクル以降）に再利用する PM として登録する（02 §4.1）。
            SetupIntentCreateParams params = SetupIntentCreateParams.builder()
                    .setCustomer(customerId)
                    .setUsage(SetupIntentCreateParams.Usage.OFF_SESSION)
                    .build();
            SetupIntent intent = SetupIntent.create(params);
            log.info("Stripe SetupIntent 作成: id={}, customer={}, status={}",
                    intent.getId(), customerId, intent.getStatus());
            return new SetupIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
        } catch (StripeException e) {
            log.error("Stripe SetupIntent 作成失敗: customer={}", customerId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public String createApprovedMembershipCustomer(String email, Long userId, String idempotencyKey) {
        try {
            CustomerCreateParams params = CustomerCreateParams.builder()
                    .setEmail(email)
                    .putMetadata("userId", userId.toString())
                    .build();
            return Customer.create(params, RequestOptions.builder().setIdempotencyKey(idempotencyKey).build()).getId();
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public SetupIntentInfo createApprovedMembershipSetupIntent(String customerId, String idempotencyKey) {
        try {
            SetupIntent intent = SetupIntent.create(SetupIntentCreateParams.builder()
                            .setCustomer(customerId)
                            .setUsage(SetupIntentCreateParams.Usage.OFF_SESSION)
                            .build(),
                    RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            return new SetupIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public CompletedSetupIntent inspectMembershipSetupIntent(String setupIntentId) {
        try {
            SetupIntent intent = SetupIntent.retrieve(setupIntentId);
            return new CompletedSetupIntent(intent.getCustomer(), intent.getPaymentMethod(), intent.getStatus());
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public void setApprovedMembershipDefault(String customerId, String paymentMethodId, String idempotencyKey) {
        try {
            Customer customer = Customer.retrieve(customerId);
            customer.update(CustomerUpdateParams.builder()
                            .setInvoiceSettings(CustomerUpdateParams.InvoiceSettings.builder()
                                    .setDefaultPaymentMethod(paymentMethodId).build())
                            .build(),
                    RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public void attachPaymentMethodAndSetDefault(String customerId, String paymentMethodId) {
        try {
            // (1) confirm 済み PM を Customer に attach（既に attach 済みでも冪等・Stripe が no-op 化）。
            PaymentMethod paymentMethod = PaymentMethod.retrieve(paymentMethodId);
            paymentMethod.attach(PaymentMethodAttachParams.builder().setCustomer(customerId).build());

            // (2) Customer の invoice_settings.default_payment_method に設定（次サイクル invoice の off_session 既定）。
            Customer customer = Customer.retrieve(customerId);
            customer.update(CustomerUpdateParams.builder()
                    .setInvoiceSettings(CustomerUpdateParams.InvoiceSettings.builder()
                            .setDefaultPaymentMethod(paymentMethodId)
                            .build())
                    .build());
            log.info("Stripe PaymentMethod attach＋default 設定: customer={}, pm={}", customerId, paymentMethodId);
        } catch (StripeException e) {
            log.error("Stripe PaymentMethod attach/default 設定失敗: customer={}, pm={}", customerId, paymentMethodId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public SubscriptionInfo createSubscription(String customerId, java.util.List<String> priceIds,
                                               String defaultPaymentMethodId,
                                               String destinationAccountId, BigDecimal applicationFeePercent,
                                               long billingCycleAnchorEpochSec, String idempotencyKey) {
        if (priceIds == null || priceIds.isEmpty()) {
            // 呼び出し側の契約違反（症状を隠さず即座に拒否する）。
            throw new IllegalArgumentException("priceIds must contain at least one price (会費 Price)");
        }
        try {
            // 案b: 初回会費は外側で単発 destination charge 済み。Subscription は billing_cycle_anchor=次サイクル開始で
            // 起動し proration_behavior=NONE で「初回 invoice を発生させない」（PoC 実証 2026-06-05・02 §4.1）。
            // billing_cycle_anchor は「将来時刻」かつ proration_behavior=NONE のとき初回課金を当該時刻まで遅延でき、
            // trial_end 方式よりも「次サイクルから通常課金（subscription_cycle invoice）」を確実に表現できる。
            //
            // 案C（手数料折半の根治）: 明細は「会費 Price（額面）」＋「支払側手数料 Price（payerFee）」の 2 本。
            // SubscriptionCreateParams.Builder#addItem は複数回呼べるため、素直に明細を積む
            //（stripe-java 28.2.0 で確認・putExtraParam による回避は不要）。
            SubscriptionCreateParams.Builder builder = SubscriptionCreateParams.builder()
                    .setCustomer(customerId);
            for (String priceId : priceIds) {
                builder.addItem(SubscriptionCreateParams.Item.builder()
                        .setPrice(priceId)
                        .setQuantity(1L)
                        .build());
            }
            SubscriptionCreateParams params = builder
                    .setDefaultPaymentMethod(defaultPaymentMethodId)
                    .setOffSession(true)
                    .setOnBehalfOf(destinationAccountId)
                    .setTransferData(SubscriptionCreateParams.TransferData.builder()
                            .setDestination(destinationAccountId)
                            .build())
                    .setApplicationFeePercent(applicationFeePercent)
                    .setBillingCycleAnchor(billingCycleAnchorEpochSec)
                    .setProrationBehavior(SubscriptionCreateParams.ProrationBehavior.NONE)
                    .setPaymentBehavior(SubscriptionCreateParams.PaymentBehavior.ALLOW_INCOMPLETE)
                    .build();

            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            Subscription subscription = Subscription.create(params, options);
            log.info("Stripe Subscription 作成（案b・次サイクル開始・案C 2明細）: id={}, status={}, anchor={}, "
                            + "destination={}, feePct={}, prices={}",
                    subscription.getId(), subscription.getStatus(), billingCycleAnchorEpochSec,
                    destinationAccountId, applicationFeePercent, priceIds);
            return new SubscriptionInfo(subscription.getId(), subscription.getStatus(),
                    subscription.getCurrentPeriodEnd());
        } catch (StripeException e) {
            log.error("Stripe Subscription 作成失敗: customer={}, prices={}, destination={}",
                    customerId, priceIds, destinationAccountId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public void pauseSubscriptionCollection(String subscriptionId, long resumesAtEpochSec, String idempotencyKey) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            // pause_collection={behavior:'void', resumes_at:<unix_sec>}
            // void: スキップ月の invoice を void 化（paid が発火せず valid_until が延びない・設計書 02 §4.3）。
            Subscription updated = subscription.update(
                    SubscriptionUpdateParams.builder()
                            .setPauseCollection(SubscriptionUpdateParams.PauseCollection.builder()
                                    .setBehavior(SubscriptionUpdateParams.PauseCollection.Behavior.VOID)
                                    .setResumesAt(resumesAtEpochSec)
                                    .build())
                            .build(),
                    options);
            log.info("Stripe Subscription pause_collection 設定（スキップ）: id={}, status={}, resumesAt={}",
                    updated.getId(), updated.getStatus(), resumesAtEpochSec);
        } catch (StripeException e) {
            log.error("Stripe Subscription pause_collection 設定失敗: id={}, resumesAt={}", subscriptionId, resumesAtEpochSec, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public void resumeSubscriptionCollection(String subscriptionId, String idempotencyKey) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            // pause_collection を解除するには Stripe API 上 "pause_collection" を空文字列で送信する。
            // stripe-java 28.2.0 の SubscriptionUpdateParams.Builder には setPauseCollection(null) が存在しないため、
            // putExtraParam で直接 "" を渡す方式を採用する（Stripe API docs: "Pass empty string to remove" パターン）。
            Subscription updated = subscription.update(
                    SubscriptionUpdateParams.builder()
                            .putExtraParam("pause_collection", "")
                            .build(),
                    options);
            log.info("Stripe Subscription pause_collection 解除（再開）: id={}, status={}", updated.getId(), updated.getStatus());
        } catch (StripeException e) {
            log.error("Stripe Subscription pause_collection 解除失敗: id={}", subscriptionId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public SubscriptionInfo cancelSubscriptionAtPeriodEnd(String subscriptionId, String idempotencyKey) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            Subscription updated = subscription.update(
                    SubscriptionUpdateParams.builder().setCancelAtPeriodEnd(true).build(), options);
            log.info("Stripe Subscription 期末解約予約: id={}, status={}, periodEnd={}",
                    updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd());
            return new SubscriptionInfo(updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd());
        } catch (StripeException e) {
            log.error("Stripe Subscription 期末解約予約失敗: id={}", subscriptionId, e);
            // ★cause を保持する（柱③-B PR-4 Codex検分2巡目 P1-3）。ここで握り潰すと、呼び出し側は
            //   「Stripe の 4xx（恒久・人手が要る）」と「5xx/接続断（一時・再試行で回復する）」を
            //   区別できず、経過時間のような代理指標で推測するしかなくなる。
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    /**
     * Billing Center PR6a（AC-77）: 期末解約予約と同時に metadata を<b>差分マージ</b>で焼き付ける。
     *
     * <p>{@code putAllMetadata} を使うのは、既存 metadata（引継の {@code handoverRequestId} 等）を
     * 消さないためである。{@code setMetadata} は Stripe 側で metadata 全体を置き換えるため、
     * 引継の突合キーを巻き添えで消して回復経路を壊す。</p>
     */
    @Override
    public SubscriptionInfo cancelSubscriptionAtPeriodEnd(
            String subscriptionId, String idempotencyKey, Map<String, String> metadata) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            SubscriptionUpdateParams.Builder params = SubscriptionUpdateParams.builder()
                    .setCancelAtPeriodEnd(true);
            if (metadata != null && !metadata.isEmpty()) {
                params.putAllMetadata(metadata);
            }
            Subscription updated = subscription.update(params.build(), options);
            log.info("Stripe Subscription 期末解約予約（metadata 焼き付け）: id={}, status={}, periodEnd={}, metadataKeys={}",
                    updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd(),
                    metadata == null ? 0 : metadata.size());
            return new SubscriptionInfo(updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd());
        } catch (StripeException e) {
            log.error("Stripe Subscription 期末解約予約（metadata 焼き付け）失敗: id={}", subscriptionId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public InvoiceWebhookEventInfo constructInvoiceEvent(String payload, String sigHeader) {
        Event event;
        try {
            event = Webhook.constructEvent(payload, sigHeader, webhookSecret);
        } catch (SignatureVerificationException e) {
            log.error("Stripe 継続課金 Webhook 署名検証失敗", e);
            throw new BusinessException(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        }

        String eventType = event.getType();
        boolean livemode = Boolean.TRUE.equals(event.getLivemode());

        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject stripeObject = resolveStripeObject(deserializer);

        String subscriptionId = null;
        String invoiceId = null;
        String invoiceStatus = null;
        String billingReason = null;
        Long amountPaidMinor = null;
        String paymentIntentId = null;
        String chargeId = null;
        Long periodStartEpochSec = null;
        Long periodEndEpochSec = null;

        if (stripeObject instanceof Invoice invoice) {
            // invoice.*（created/paid/payment_failed）: subscription 逆引き・draft 窓判定・記帳突合に必要な値を抽出。
            subscriptionId = invoice.getSubscription();
            invoiceId = invoice.getId();
            invoiceStatus = invoice.getStatus();
            billingReason = invoice.getBillingReason();
            amountPaidMinor = invoice.getAmountPaid();
            paymentIntentId = invoice.getPaymentIntent();
            chargeId = invoice.getCharge();
            periodStartEpochSec = invoice.getPeriodStart();
            periodEndEpochSec = invoice.getPeriodEnd();
        } else if (stripeObject instanceof Subscription subscription) {
            // customer.subscription.deleted: 対象 subscription のみ（他フィールドは null）。
            subscriptionId = subscription.getId();
        }

        log.info("Stripe 継続課金 Webhook 受信: id={}, type={}, subscriptionId={}, invoiceId={}, status={}, billingReason={}",
                event.getId(), eventType, subscriptionId, invoiceId, invoiceStatus, billingReason);
        return new InvoiceWebhookEventInfo(event.getId(), eventType, livemode, subscriptionId, invoiceId,
                invoiceStatus, billingReason, amountPaidMinor, paymentIntentId, chargeId,
                periodStartEpochSec, periodEndEpochSec);
    }

    @Override
    public void updateInvoiceApplicationFee(String invoiceId, long applicationFeeMinor, String idempotencyKey) {
        try {
            Invoice invoice = Invoice.retrieve(invoiceId);
            // draft 窓で application_fee_amount を固定円へ上書き（subscription の application_fee_percent 自動計算を
            // 完全上書き・PoC 実証 2026-06-05・README §4.2 / §4.4）。stripe-java 28.2.0（API 2025-02-24.acacia）固定条件。
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            invoice.update(InvoiceUpdateParams.builder()
                    .setApplicationFeeAmount(applicationFeeMinor)
                    .build(), options);
            log.info("Stripe invoice application_fee_amount 上書き: invoiceId={}, appFee={}", invoiceId, applicationFeeMinor);
        } catch (StripeException e) {
            // 上書き失敗は症状を隠さず例外で上申する（呼び出し側が Stripe 再送に委ねる・02 §4.2）。
            log.error("Stripe invoice application_fee_amount 上書き失敗: invoiceId={}, appFee={}",
                    invoiceId, applicationFeeMinor, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public EscrowWebhookEventInfo constructEscrowEvent(String payload, String sigHeader) {
        Event event;
        try {
            event = Webhook.constructEvent(payload, sigHeader, webhookSecret);
        } catch (SignatureVerificationException e) {
            log.error("Stripe Escrow Webhook 署名検証失敗", e);
            throw new BusinessException(ConnectPaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        }

        String eventType = event.getType();
        boolean livemode = Boolean.TRUE.equals(event.getLivemode());

        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        Optional<StripeObject> signedObject = deserializer.getObject();
        StripeObject stripeObject = signedObject.orElseGet(() -> resolveFromRawJson(deserializer.getRawJson()));

        String paymentIntentId = null;
        String paymentIntentStatus = null;
        String refundId = null;
        boolean hasSucceededRefundSnapshot = false;
        Long refundedAmountMinor = null;
        Long chargeAmountMinor = null;
        Long paymentIntentReceivedMinor = null;
        String paymentIntentCurrency = null;
        String paymentIntentCustomer = null;
        String paymentIntentDestination = null;
        String requestIdempotencyKey = event.getRequest() == null ? null : event.getRequest().getIdempotencyKey();
        Map<String, String> metadata = Map.of();
        if (stripeObject instanceof PaymentIntent pi) {
            paymentIntentId = pi.getId();
            paymentIntentStatus = pi.getStatus();
            paymentIntentReceivedMinor = pi.getAmountReceived();
            paymentIntentCurrency = pi.getCurrency();
            paymentIntentCustomer = pi.getCustomer();
            paymentIntentDestination = pi.getTransferData() == null ? null : pi.getTransferData().getDestination();
            if (pi.getMetadata() != null) {
                metadata = Map.copyOf(pi.getMetadata());
            }
        } else if (stripeObject instanceof Charge charge) {
            // charge.refunded（設計書 02 §6.1）: PI で対象 escrow を特定し、最新 Refund・返金累計・Charge 総額を渡す。
            paymentIntentId = charge.getPaymentIntent();
            chargeAmountMinor = charge.getAmount();
            refundedAmountMinor = charge.getAmountRefunded();
            if (charge.getRefunds() != null && charge.getRefunds().getData() != null
                    && !charge.getRefunds().getData().isEmpty()) {
                List<Refund> refunds = charge.getRefunds().getData();
                Refund refund = refunds.get(refunds.size() - 1);
                refundId = refund.getId();
                // 署名済みオブジェクトの個別返金だけを成功の根拠にする。
                hasSucceededRefundSnapshot = signedObject.isPresent() && "charge.refunded".equals(eventType)
                        && matchesSucceededRefundSnapshot(charge, refundId, refund.getStatus(),
                                refund.getCharge(), refund.getPaymentIntent());
            }
            if (signedObject.isEmpty() && "charge.refunded".equals(eventType)) {
                String signedRefundId = succeededRefundIdFromSignedCharge(deserializer.getRawJson(), charge);
                if (signedRefundId != null && (refundId == null || signedRefundId.equals(refundId))) {
                    refundId = signedRefundId;
                    hasSucceededRefundSnapshot = true;
                }
            }
        }

        log.info("Stripe Escrow Webhook 受信: id={}, type={}, piStatus={}, refundId={}",
                event.getId(), eventType, paymentIntentStatus, refundId);
        return new EscrowWebhookEventInfo(event.getId(), eventType, livemode, paymentIntentId, paymentIntentStatus,
                refundId, refundedAmountMinor, chargeAmountMinor, metadata, hasSucceededRefundSnapshot,
                paymentIntentReceivedMinor, paymentIntentCurrency, paymentIntentCustomer,
                paymentIntentDestination, requestIdempotencyKey);
    }

    /** 署名検証済みのバージョン違いの Charge では、明示された状態と参照だけを照合する。 */
    private String succeededRefundIdFromSignedCharge(String signedRawCharge, Charge charge) {
        if (signedRawCharge == null || signedRawCharge.isBlank() || charge.getId() == null
                || charge.getPaymentIntent() == null) return null;
        JsonNode snapshot;
        try {
            snapshot = webhookObjectMapper.readTree(signedRawCharge);
        } catch (JsonProcessingException e) {
            log.info("個別返金の署名済みスナップショットを解析できません chargeId={}", charge.getId());
            return null;
        }
        if (snapshot == null || !"charge".equals(snapshot.path("object").textValue())
                || !charge.getId().equals(snapshot.path("id").textValue())
                || !charge.getPaymentIntent().equals(snapshot.path("payment_intent").textValue())) return null;
        JsonNode refunds = snapshot.path("refunds").path("data");
        if (!refunds.isArray() || refunds.isEmpty()) return null;
        JsonNode refund = refunds.get(refunds.size() - 1);
        String refundId = refund.path("id").textValue();
        return "refund".equals(refund.path("object").textValue())
                && matchesSucceededRefundSnapshot(charge, refundId, refund.path("status").textValue(),
                        refund.path("charge").textValue(), refund.path("payment_intent").textValue()) ? refundId : null;
    }

    private boolean matchesSucceededRefundSnapshot(Charge charge, String refundId, String status,
                                                     String refundChargeId, String refundPaymentIntentId) {
        return refundId != null && !refundId.isBlank() && "succeeded".equals(status)
                && charge.getId() != null && !charge.getId().isBlank() && charge.getId().equals(refundChargeId)
                && charge.getPaymentIntent() != null && !charge.getPaymentIntent().isBlank()
                && charge.getPaymentIntent().equals(refundPaymentIntentId);
    }

    // ========================================
    // Webhook data.object 解決（basil 黙殺の根治・raw-JSON フォールバック）
    // ========================================

    /**
     * Webhook の {@code data.object} を {@link StripeObject} として解決する（4 経路共通）。
     *
     * <p>本プロジェクトは stripe-java 28.2.0（API {@code 2025-02-24.acacia} 固定）。Stripe 口座の既定 API
     * バージョンが basil 系（{@code 2025-03-31} 以降）だと {@link EventDataObjectDeserializer#getObject()} が
     * バージョン不一致で {@code Optional.empty()} を返し、{@code payment_intent.*}/{@code charge.refunded}/
     * {@code invoice.*}/{@code account.updated} 等が <b>黙殺</b>される（HTTP 200 受信のみで escrow が昇格しない・
     * 実機検出 2026-06）。</p>
     *
     * <p><b>後方互換:</b> {@code getObject()} が非空なら従来どおりそのオブジェクトを返す（完全不変）。<b>空のときのみ</b>
     * raw JSON から {@code id}/{@code object} を最小抽出し、対応する型の {@code retrieve} で実体を Stripe から
     * 再取得して返す（最新 API バージョンの schema で確実にデシリアライズされる）。retrieve の失敗は
     * <b>症状を隠さず例外で上申</b>し、Stripe 再送に委ねる既存方針に倣う。</p>
     *
     * @param deserializer Webhook イベントの {@code data.object} デシリアライザ
     * @return 解決された {@link StripeObject}（型不明・retrieve 不能時は {@code null}）
     */
    StripeObject resolveStripeObject(EventDataObjectDeserializer deserializer) {
        java.util.Optional<StripeObject> fromGetObject = deserializer.getObject();
        if (fromGetObject.isPresent()) {
            // API バージョン一致（acacia）: 従来パス。完全不変。
            return fromGetObject.get();
        }
        // バージョン不一致（basil 等）: raw JSON から id/object を抽出し retrieve で再取得する。
        return resolveFromRawJson(deserializer.getRawJson());
    }

    /** 署名確認後の専用 Checkout 照会だけを再送可能な失敗として扱う。 */
    private StripeObject resolvePlatformWebhookObject(String eventType, EventDataObjectDeserializer deserializer) {
        try {
            return resolveStripeObject(deserializer);
        } catch (BusinessException error) {
            if (isApprovedCheckoutEvent(eventType, deserializer.getRawJson())) {
                throw new StripeWebhookRetryableException("承認済み Checkout の Stripe 正本を取得できません", error);
            }
            throw error;
        }
    }

    private boolean isApprovedCheckoutEvent(String eventType, String rawObject) {
        if (eventType == null || rawObject == null) {
            return false;
        }
        try {
            JsonNode object = webhookObjectMapper.readTree(rawObject);
            String type = object.path("object").asText();
            if (("checkout.session.completed".equals(eventType) && "checkout.session".equals(type))
                    || ("customer.subscription.created".equals(eventType) && "subscription".equals(type))) {
                return hasCheckoutAttemptMarker(object);
            }
            if (!eventType.startsWith("invoice.") || !"invoice".equals(type)) {
                return false;
            }
            String billingReason = object.path("billing_reason").asText();
            return hasCheckoutAttemptMarker(object)
                    || ("invoice.paid".equals(eventType)
                        && ("subscription_create".equals(billingReason) || "subscription_cycle".equals(billingReason))
                        && (hasCheckoutAttemptMarker(object.path("subscription_details"))
                            || hasCheckoutAttemptMarker(object.path("parent").path("subscription_details"))));
        } catch (JsonProcessingException error) {
            return false;
        }
    }

    private boolean hasCheckoutAttemptMarker(JsonNode object) {
        return object.path("metadata").has("billingCheckoutAttemptId");
    }

    /**
     * Webhook の {@code data.object} の raw JSON から {@code id}/{@code object}（型判別子）を抽出し、
     * 対応する Stripe API の {@code retrieve} で実体を再取得する（basil 黙殺フォールバックの中核・テスト容易化のため分離）。
     *
     * <p>抽出するのは {@code id}（取得キー）と {@code object}（{@code payment_intent}/{@code charge}/
     * {@code refund}/{@code checkout.session}/{@code invoice}/{@code subscription}/{@code account} 等の型判別子）のみ。
     * 業務フィールドは retrieve 結果（最新 schema）から読むため、raw JSON の schema 差異の影響を受けない。</p>
     *
     * @param rawJson {@code data.object} の生 JSON 文字列
     * @return retrieve で再取得した {@link StripeObject}。{@code object} 判別不能 / {@code id} 欠落時は {@code null}
     */
    StripeObject resolveFromRawJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            log.warn("Stripe Webhook data.object の raw JSON が空のためフォールバック解決を中断");
            return null;
        }
        String objectType;
        String id;
        try {
            JsonNode node = webhookObjectMapper.readTree(rawJson);
            objectType = node.path("object").asText(null);
            id = node.path("id").asText(null);
        } catch (Exception e) {
            // 握り潰さず上申（Stripe 再送に委ねる）。
            log.error("Stripe Webhook data.object の raw JSON パース失敗（basil フォールバック）", e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
        if (objectType == null || id == null || id.isBlank()) {
            log.warn("Stripe Webhook data.object に object/id が無くフォールバック解決不能: object={}, idPresent={}",
                    objectType, id != null);
            return null;
        }
        log.info("Stripe Webhook data.object を raw JSON フォールバックで解決: object={}, id={}", objectType, id);
        try {
            return switch (objectType) {
                case "payment_intent" -> PaymentIntent.retrieve(id);
                case "charge" -> Charge.retrieve(id);
                case "refund" -> Refund.retrieve(id);
                case "checkout.session" -> Session.retrieve(id);
                case "invoice" -> Invoice.retrieve(id);
                case "subscription" -> Subscription.retrieve(id);
                case "account" -> Account.retrieve(id);
                default -> {
                    // 未対応 object は従来同様 null（各経路の if 連鎖が黙ってスキップ）。
                    log.warn("Stripe Webhook data.object のフォールバック retrieve 対象外 object: object={}, id={}",
                            objectType, id);
                    yield null;
                }
            };
        } catch (StripeException e) {
            // retrieve 失敗は症状を隠さず上申（呼び出し側が Stripe 再送に委ねる）。
            log.error("Stripe Webhook data.object のフォールバック retrieve 失敗: object={}, id={}", objectType, id, e);
            throw new BusinessException(ConnectPaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    // ========================================
    // 柱③-B PR-2 請求支払者の引継（設計書 billing_payer_handover_design.md §2.3・§3.2・§3.4）
    // ========================================

    @Override
    public CheckoutSessionInfo createBillingHandoverSubscriptionCheckoutSession(
            String stripeCustomerId, long priceJpy, String productName,
            String billingContractId, String handoverRequestId, String oldContractId,
            long trialEndEpochSec, String successUrl, String cancelUrl, String idempotencyKey) {
        try {
            // 引継用サブスク: trial_end＝旧契約の current_period_end に揃えることで、旧期末までは
            // 一切請求が発生しない（新旧併存期間の二重課金がゼロ・設計書 §2.3・AC-4/AC-5）。
            // proration_behavior=none で trial 終了時の日割りを発生させない。
            // Connect 項目（transfer_data/on_behalf_of/application_fee）は自社受取のため一切含めない（D-2）。
            SessionCreateParams params = SessionCreateParams.builder()
                    .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                    .setCustomer(stripeCustomerId)
                    .setSuccessUrl(successUrl)
                    .setCancelUrl(cancelUrl)
                    .addLineItem(SessionCreateParams.LineItem.builder()
                            .setQuantity(1L)
                            .setPriceData(SessionCreateParams.LineItem.PriceData.builder()
                                    .setCurrency("jpy")
                                    .setUnitAmount(priceJpy)
                                    .setRecurring(SessionCreateParams.LineItem.PriceData.Recurring.builder()
                                            .setInterval(SessionCreateParams.LineItem.PriceData.Recurring.Interval.MONTH)
                                            .build())
                                    .setProductData(SessionCreateParams.LineItem.PriceData.ProductData.builder()
                                            .setName(productName)
                                            .build())
                                    .build())
                            .build())
                    .setSubscriptionData(SessionCreateParams.SubscriptionData.builder()
                            .setTrialEnd(trialEndEpochSec)
                            .setProrationBehavior(SessionCreateParams.SubscriptionData.ProrationBehavior.NONE)
                            // 回復経路（§3.2・AC-7/AC-25/AC-33）の突合キー。DB へ psp_new_subscription_ref を
                            // 書き戻す前に落ちても、List 全ページ走査＋本 metadata で実物を回収できる。
                            .putMetadata("handoverRequestId", handoverRequestId)
                            .putMetadata("oldContractId", oldContractId)
                            .build())
                    .putMetadata("billingContractId", billingContractId)
                    .putMetadata("handoverRequestId", handoverRequestId)
                    .build();
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            Session session = Session.create(params, options);

            LocalDateTime expiresAt = LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(session.getExpiresAt()),
                    UserZoneLocalDateTimeParser.SERVER_ZONE);

            log.info("引継サブスク Checkout Session 作成: sessionId={}, billingContractId={}, handoverRequestId={}, trialEnd={}",
                    session.getId(), billingContractId, handoverRequestId, trialEndEpochSec);
            return new CheckoutSessionInfo(session.getId(), session.getUrl(), expiresAt);
        } catch (StripeException e) {
            log.error("引継サブスク Checkout Session 作成失敗: customerId={}, billingContractId={}, handoverRequestId={}",
                    stripeCustomerId, billingContractId, handoverRequestId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    @Override
    public PriceObservation observeSubscriptionPrice(String subscriptionId) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId, priceRevisionOptions().build());
            var response = subscription.getLastResponse();
            if (response == null || response.body() == null) {
                throw new IllegalStateException("Stripe subscription response missing");
            }
            JsonNode root = webhookObjectMapper.readTree(response.body());
            if (root == null || !root.isObject()) throw new IllegalStateException("Invalid Stripe subscription response");
            String id = observationText(root.get("id"));
            String customer = observationText(root.get("customer"));
            String status = observationText(root.get("status"));
            JsonNode collection = root.get("items");
            JsonNode data = collection == null ? null : collection.get("data");
            JsonNode more = collection == null ? null : collection.get("has_more");
            boolean complete = id != null && id.equals(subscriptionId) && customer != null
                    && java.util.Set.of("active", "trialing", "past_due").contains(status == null ? "" : status)
                    && data != null && data.isArray() && more != null && more.isBoolean() && !more.booleanValue();
            List<PriceObservationItem> items = new java.util.ArrayList<>();
            if (data != null && data.isArray()) {
                for (JsonNode item : data) {
                    JsonNode price = item.get("price");
                    String ref = price == null ? null : observationText(price.get("id"));
                    String currency = price == null ? null : observationText(price.get("currency"));
                    BigDecimal amount = null;
                    JsonNode value = price == null ? null : price.get("unit_amount_decimal");
                    if (value == null || value.isNull()) value = price == null ? null : price.get("unit_amount");
                    if (value != null && !value.isNull()) {
                        try { amount = new BigDecimal(value.asText()); }
                        catch (NumberFormatException e) { complete = false; }
                    }
                    if (observationText(item.get("id")) == null || ref == null || currency == null) complete = false;
                    items.add(new PriceObservationItem(ref, amount, currency));
                }
            }
            JsonNode pending = root.get("pending_update");
            JsonNode schedule = root.get("schedule");
            String state = (pending != null && !pending.isNull()) || (schedule != null && !schedule.isNull())
                    ? "YES" : pending == null || schedule == null ? "UNKNOWN" : "NO";
            return new PriceObservation(id, customer, List.copyOf(items), complete, state);
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Invalid Stripe subscription response", e);
        }
    }

    private static String observationText(JsonNode value) {
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    @Override
    public SubscriptionDetail retrieveSubscriptionDetail(String subscriptionId) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            return toSubscriptionDetail(subscription);
        } catch (StripeException e) {
            log.error("Stripe Subscription 取得失敗: id={}", subscriptionId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public MembershipResumeSnapshot retrieveMembershipResumeSnapshot(String subscriptionId) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            if (subscription.getCustomer() == null || subscription.getItems() == null
                    || Boolean.TRUE.equals(subscription.getItems().getHasMore())
                    || subscription.getItems().getData() == null || subscription.getItems().getData().isEmpty()
                    || subscription.getCurrentPeriodEnd() == null || subscription.getTransferData() == null
                    || subscription.getTransferData().getDestination() == null) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            // 明細以外の価格変更条件はこの見積りでは表現できないため、現段階では再開を閉じる。
            if (subscription.getSchedule() != null || subscription.getPendingUpdate() != null
                    || subscription.getPendingSetupIntent() != null || subscription.getPendingInvoiceItemInterval() != null
                    || subscription.getDiscount() != null
                    || (subscription.getDiscounts() != null && !subscription.getDiscounts().isEmpty())
                    || (subscription.getDefaultTaxRates() != null && !subscription.getDefaultTaxRates().isEmpty())
                    || (subscription.getAutomaticTax() != null && Boolean.TRUE.equals(subscription.getAutomaticTax().getEnabled()))) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            String paymentMethod = subscription.getDefaultPaymentMethod();
            if (paymentMethod == null || paymentMethod.isBlank()) {
                // Subscription の legacy default_source が Customer 既定より優先されるため、
                // PM として特定できない場合は見積もらず閉じる。
                if (subscription.getDefaultSource() != null && !subscription.getDefaultSource().isBlank()) {
                    throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                }
                Customer customer = Customer.retrieve(subscription.getCustomer());
                if (customer.getInvoiceSettings() != null) paymentMethod = customer.getInvoiceSettings().getDefaultPaymentMethod();
            }
            if (paymentMethod == null || paymentMethod.isBlank()) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            java.util.List<MembershipRecurringItem> items = new java.util.ArrayList<>();
            for (var item : subscription.getItems().getData()) {
                Price price = item.getPrice();
                if (item.getId() == null || price == null || price.getId() == null || price.getUnitAmount() == null || price.getCurrency() == null
                        || price.getRecurring() == null || price.getRecurring().getInterval() == null
                        || price.getRecurring().getIntervalCount() == null || item.getQuantity() == null
                        || item.getQuantity() <= 0 || !"per_unit".equals(price.getBillingScheme())
                        || !"licensed".equals(price.getRecurring().getUsageType())) {
                    throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                }
                items.add(new MembershipRecurringItem(item.getId(), price.getId(), item.getQuantity(), price.getUnitAmount(),
                        price.getCurrency(), price.getRecurring().getInterval(), price.getRecurring().getIntervalCount()));
            }
            items.sort(java.util.Comparator.comparing(MembershipRecurringItem::itemId));
            Invoice invoice = Invoice.createPreview(InvoiceCreatePreviewParams.builder().setSubscription(subscriptionId).build());
            if (invoice.getAmountDue() == null || invoice.getAmountDue() < 0 || invoice.getCurrency() == null
                    || invoice.getLines() == null || Boolean.TRUE.equals(invoice.getLines().getHasMore())
                    || invoice.getLines().getData() == null || invoice.getLines().getData().size() != items.size()
                    || invoice.getDiscount() != null
                    || (invoice.getDiscounts() != null && !invoice.getDiscounts().isEmpty())
                    || (invoice.getTotalTaxAmounts() != null && !invoice.getTotalTaxAmounts().isEmpty())
                    || (invoice.getAutomaticTax() != null && Boolean.TRUE.equals(invoice.getAutomaticTax().getEnabled()))) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            long total = 0;
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (var line : invoice.getLines().getData()) {
                var matched = items.stream().filter(i -> i.itemId().equals(line.getSubscriptionItem())).findFirst()
                        .orElseThrow(() -> new BusinessException(PaymentErrorCode.STRIPE_API_ERROR));
                long expected = Math.multiplyExact(matched.unitAmount(), matched.quantity());
                if (!seen.add(matched.itemId()) || !matched.currency().equalsIgnoreCase(invoice.getCurrency())
                        || line.getAmount() == null || line.getAmount() != expected
                        || Boolean.TRUE.equals(line.getProration())
                        || (line.getDiscountAmounts() != null && !line.getDiscountAmounts().isEmpty())
                        || (line.getTaxAmounts() != null && !line.getTaxAmounts().isEmpty())
                        || (line.getTaxRates() != null && !line.getTaxRates().isEmpty())) {
                    throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                }
                total = Math.addExact(total, expected);
            }
            if (total != invoice.getAmountDue()) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            var pause = subscription.getPauseCollection();
            return new MembershipResumeSnapshot(subscription.getId(), subscription.getCustomer(), subscription.getStatus(),
                    Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()), paymentMethod,
                    subscription.getTransferData().getDestination(), pause == null ? null : pause.getBehavior(),
                    pause == null ? null : pause.getResumesAt(), subscription.getCurrentPeriodEnd(),
                    invoice.getAmountDue(), invoice.getCurrency(), items);
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public List<SubscriptionDetail> listSubscriptionsByCustomer(String stripeCustomerId) {
        try {
            SubscriptionListParams params = SubscriptionListParams.builder()
                    .setCustomer(stripeCustomerId)
                    .setStatus(SubscriptionListParams.Status.ALL)
                    .setLimit(100L)
                    .build();
            // has_more を追い切る（autoPagingIterable）。1ページ目だけを見て「未作成」と判定すると
            // 二重サブスク＝二重課金に直結するため禁止（設計書 §3.2 R4-P1-1・AC-33）。
            List<SubscriptionDetail> details = new java.util.ArrayList<>();
            for (Subscription subscription : Subscription.list(params).autoPagingIterable()) {
                details.add(toSubscriptionDetail(subscription));
            }
            log.info("引継: Customer のサブスク列挙（全ページ）: customerId={}, count={}", stripeCustomerId, details.size());
            return details;
        } catch (StripeException e) {
            log.error("引継: Customer のサブスク列挙失敗: customerId={}", stripeCustomerId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    /**
     * Billing Center PR6a（AC-77 / Codex 検分 P1-1）: 期末解約予約の差し戻しと同時に
     * metadata を<b>差分マージ</b>で焼き付ける。
     *
     * <p>{@code putAllMetadata} を使うのは、引継の {@code handoverRequestId} 等の既存 metadata を
     * 消さないためである（{@code setMetadata} は Stripe 側で metadata 全体を置き換える）。</p>
     */
    @Override
    public SubscriptionInfo revertSubscriptionCancelAtPeriodEnd(
            String subscriptionId, String idempotencyKey, Map<String, String> metadata) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            SubscriptionUpdateParams.Builder params = SubscriptionUpdateParams.builder()
                    .setCancelAtPeriodEnd(false);
            if (metadata != null && !metadata.isEmpty()) {
                params.putAllMetadata(metadata);
            }
            Subscription updated = subscription.update(params.build(), options);
            log.info("Stripe Subscription 期末解約予約の差し戻し（metadata 焼き付け）: id={}, status={}, periodEnd={}",
                    updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd());
            return new SubscriptionInfo(updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd());
        } catch (StripeException e) {
            log.error("Stripe Subscription 期末解約予約の差し戻し（metadata 焼き付け）失敗: id={}", subscriptionId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public SubscriptionInfo revertSubscriptionCancelAtPeriodEnd(String subscriptionId, String idempotencyKey) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            Subscription updated = subscription.update(
                    SubscriptionUpdateParams.builder().setCancelAtPeriodEnd(false).build(), options);
            log.info("引継: Stripe Subscription 期末解約予約の差し戻し: id={}, status={}, periodEnd={}",
                    updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd());
            return new SubscriptionInfo(updated.getId(), updated.getStatus(), updated.getCurrentPeriodEnd());
        } catch (StripeException e) {
            log.error("引継: Stripe Subscription 期末解約予約の差し戻し失敗: id={}", subscriptionId, e);
            // ★cause を保持する（柱③-B PR-4 Codex検分2巡目 P1-3）。ここで握り潰すと、呼び出し側は
            //   「Stripe の 4xx（恒久・人手が要る）」と「5xx/接続断（一時・再試行で回復する）」を
            //   区別できず、経過時間のような代理指標で推測するしかなくなる。
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    // ========================================
    // Billing Center PR6b-1: プラン変更（upgrade）＋ 3DS
    // ========================================

    /** 追加認証の種別（PaymentIntent 由来であることを示す）。 */
    private static final String PAYMENT_ACTION_TYPE_PAYMENT_INTENT = "payment_intent";
    private static final String PAYMENT_ACTION_TYPE_HOSTED_INVOICE = "hosted_invoice";

    /**
     * 追加認証の余地がある PaymentIntent のステータス。
     *
     * <p>{@code succeeded}/{@code canceled}/{@code processing} は利用者が確認しても意味が無い
     * （既に決着しているか、確認を挟む余地が無い）。それらでは空を返し、呼び出し側に 409 を返させる。</p>
     */
    private static final java.util.Set<String> ACTIONABLE_PAYMENT_INTENT_STATUSES = java.util.Set.of(
            "requires_action", "requires_confirmation", "requires_payment_method", "requires_source",
            "requires_source_action");

    @Override
    public InvoicePreviewInfo previewSubscriptionPlanChange(
            String subscriptionId, String targetPriceRef, Long quantity, String prorationBehavior,
            Long prorationDateEpochSec) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            String itemId = soleSubscriptionItemId(subscription);

            InvoiceCreatePreviewParams.SubscriptionDetails.Item.Builder item =
                    InvoiceCreatePreviewParams.SubscriptionDetails.Item.builder()
                            .setId(itemId)
                            .setPrice(targetPriceRef);
            if (quantity != null) {
                item.setQuantity(quantity);
            }
            InvoiceCreatePreviewParams.SubscriptionDetails.Builder details =
                    InvoiceCreatePreviewParams.SubscriptionDetails.builder()
                            .addItem(item.build())
                            .setProrationBehavior(toPreviewProrationBehavior(prorationBehavior));
            if (prorationDateEpochSec != null) {
                // 実適用でも同じ proration_date を渡すため、見積り側でも基準日時を固定する。
                details.setProrationDate(prorationDateEpochSec);
            }
            InvoiceCreatePreviewParams params = InvoiceCreatePreviewParams.builder()
                    .setSubscription(subscriptionId)
                    .setSubscriptionDetails(details.build())
                    // 税の表示名・税率も「Stripe が返した値」として運ぶために展開する（AC-2）。
                    .addExpand("total_tax_amounts.tax_rate")
                    .build();

            Invoice preview = Invoice.createPreview(params);
            // 次回は即時按分を含めないNEXTで見積もる。長期 recurring と異なる場合は
            // 一時クーポン・追加請求等があるため、将来請求額を断定せず停止する。
            var nextDetails = InvoiceCreatePreviewParams.SubscriptionDetails.builder().addItem(item.build())
                    .setProrationBehavior(InvoiceCreatePreviewParams.SubscriptionDetails.ProrationBehavior.NONE).build();
            Invoice nextInvoice = Invoice.createPreview(InvoiceCreatePreviewParams.builder()
                    .setSubscription(subscriptionId).setSubscriptionDetails(nextDetails)
                    .setPreviewMode(InvoiceCreatePreviewParams.PreviewMode.NEXT)
                    .addExpand("total_tax_amounts.tax_rate").build());
            var recurringDetails = InvoiceCreatePreviewParams.SubscriptionDetails.builder().addItem(item.build()).build();
            Invoice recurringInvoice = Invoice.createPreview(InvoiceCreatePreviewParams.builder()
                    .setSubscription(subscriptionId).setSubscriptionDetails(recurringDetails)
                    .setPreviewMode(InvoiceCreatePreviewParams.PreviewMode.RECURRING)
                    .addExpand("total_tax_amounts.tax_rate").build());
            FutureInvoicePreview next = futureInvoice(nextInvoice);
            FutureInvoicePreview recurring = futureInvoice(recurringInvoice);
            if (!next.equals(recurring)) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            InvoicePreviewInfo info = new InvoicePreviewInfo(
                    preview.getCurrency(),
                    preview.getAmountDue(),
                    preview.getTotalExcludingTax(),
                    previewTaxAmount(preview),
                    previewTaxDisplayName(preview),
                    previewTaxPercentage(preview),
                    preview.getPeriodStart(),
                    preview.getPeriodEnd(), previewLines(preview), next);
            log.info("PR6b-1: プラン変更の見積り取得: subscriptionId={}, targetPrice={}, amountDue={}, currency={}",
                    subscriptionId, targetPriceRef, info.amountDue(), info.currency());
            return info;
        } catch (StripeException e) {
            log.error("PR6b-1: プラン変更の見積り取得失敗: subscriptionId={}, targetPrice={}",
                    subscriptionId, targetPriceRef, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    private FutureInvoicePreview futureInvoice(Invoice invoice) {
        Long tax = previewTaxAmount(invoice);
        if (invoice.getCurrency() == null || invoice.getAmountDue() == null
                || invoice.getTotalExcludingTax() == null || tax == null) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        return new FutureInvoicePreview(invoice.getCurrency(), invoice.getAmountDue(), invoice.getTotalExcludingTax(), tax,
                invoice.getPeriodStart(), invoice.getPeriodEnd(), previewLines(invoice));
    }

    /** 見積明細を比較可能な形で保持し、途中ページの欠落を拒否する。 */
    private java.util.List<InvoicePreviewLine> previewLines(Invoice preview) {
        if (preview.getLines() == null || preview.getLines().getData() == null
                || Boolean.TRUE.equals(preview.getLines().getHasMore())) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        return preview.getLines().getData().stream().map(this::toPreviewLine)
                .sorted(java.util.Comparator.comparing(InvoicePreviewLine::toString)).toList();
    }

    private InvoicePreviewLine toPreviewLine(InvoiceLineItem line) {
        return new InvoicePreviewLine(
                line.getCurrency(), line.getAmount(), line.getAmountExcludingTax(), line.getQuantity(),
                line.getPeriod() == null ? null : line.getPeriod().getStart(),
                line.getPeriod() == null ? null : line.getPeriod().getEnd(),
                line.getProration(), line.getType(), line.getPrice() == null ? null : line.getPrice().getId(), line.getDescription());
    }

    private List<InvoicePreviewLine> completePlanChangeLines(Invoice invoice) throws StripeException {
        var initial = invoice.getLines();
        if (initial == null || !Boolean.TRUE.equals(initial.getHasMore())) return previewLines(invoice);
        var all = new ArrayList<InvoicePreviewLine>();
        var params = InvoiceLineItemCollectionListParams.builder().setLimit(100L).build();
        for (var line : initial.list(params).autoPagingIterable()) {
            all.add(toPreviewLine(line));
        }
        return all.stream().sorted(java.util.Comparator.comparing(InvoicePreviewLine::toString)).toList();
    }

    @Override
    public SubscriptionPlanChangeInfo changeSubscriptionPlan(
            String subscriptionId, String targetPriceRef, Long quantity,
            String prorationBehavior, String paymentBehavior,
            Map<String, String> metadata, String idempotencyKey,
            Long prorationDateEpochSec) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            String itemId = soleSubscriptionItemId(subscription);

            SubscriptionUpdateParams.Item.Builder item = SubscriptionUpdateParams.Item.builder()
                    .setId(itemId)
                    .setPrice(targetPriceRef);
            if (quantity != null) {
                item.setQuantity(quantity);
            }
            SubscriptionUpdateParams.Builder params = SubscriptionUpdateParams.builder()
                    .addItem(item.build())
                    .setProrationBehavior(toUpdateProrationBehavior(prorationBehavior))
                    .setPaymentBehavior(toPaymentBehavior(paymentBehavior))
                    // latest_invoice を展開し、差額請求の ref/status を追加の往復なしに読む。
                    .addExpand("latest_invoice");
            if (prorationDateEpochSec != null) {
                // 見積り時と同じ基準日時で按分させる（渡さないと Stripe は「今」で按分し、
                // 利用者が承認した額と実際の請求額がずれる）。
                params.setProrationDate(prorationDateEpochSec);
            }
            if (metadata != null && !metadata.isEmpty()) {
                // 差分マージ（setMetadata は Stripe 側で metadata 全体を置き換えるため使わない）。
                params.putAllMetadata(metadata);
            }

            RequestOptions options = RequestOptions.builder()
                    .setIdempotencyKey(idempotencyKey)
                    .build();
            Subscription updated = subscription.update(params.build(), options);

            Subscription.PendingUpdate pendingUpdate = updated.getPendingUpdate();
            Invoice latestInvoice = updated.getLatestInvoiceObject();
            String latestInvoiceRef = latestInvoice != null
                    ? latestInvoice.getId() : updated.getLatestInvoice();

            SubscriptionPlanChangeInfo info = new SubscriptionPlanChangeInfo(
                    updated.getId(),
                    updated.getStatus(),
                    latestInvoiceRef,
                    latestInvoice == null ? null : latestInvoice.getStatus(),
                    pendingUpdate != null,
                    pendingUpdate == null ? null : pendingUpdate.getExpiresAt(),
                    toPendingUpdateItems(pendingUpdate),
                    updated.getCurrentPeriodStart());
            log.info("PR6b-1: プラン変更適用: subscriptionId={}, targetPrice={}, prorationBehavior={}, "
                            + "paymentBehavior={}, prorationDate={}, pendingUpdate={}, invoice={}, invoiceStatus={}",
                    subscriptionId, targetPriceRef, prorationBehavior, paymentBehavior, prorationDateEpochSec,
                    info.pendingUpdatePresent(), info.latestInvoiceRef(), info.latestInvoiceStatus());
            return info;
        } catch (StripeException e) {
            log.error("PR6b-1: プラン変更適用失敗: subscriptionId={}, targetPrice={}",
                    subscriptionId, targetPriceRef, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public java.util.Optional<SubscriptionPaymentActionInfo> retrieveSubscriptionPaymentAction(
            String subscriptionId, String invoiceId) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            String targetInvoiceId = (invoiceId == null || invoiceId.isBlank())
                    ? subscription.getLatestInvoice() : invoiceId;
            if (targetInvoiceId == null || targetInvoiceId.isBlank()) {
                log.info("PR6b-1: 追加認証の対象 Invoice が無い: subscriptionId={}", subscriptionId);
                return java.util.Optional.empty();
            }

            Invoice invoice = Invoice.retrieve(
                    targetInvoiceId,
                    InvoiceRetrieveParams.builder().addExpand("payment_intent").build(),
                    null);
            PaymentIntent intent = invoice.getPaymentIntentObject();
            if (intent == null) {
                // AC-34: 差額 0 円等で PaymentIntent が存在しない場合。追加認証は不要。
                log.info("PR6b-1: Invoice に PaymentIntent が無い（追加認証不要）: invoiceId={}", targetInvoiceId);
                return java.util.Optional.empty();
            }
            if (!ACTIONABLE_PAYMENT_INTENT_STATUSES.contains(intent.getStatus())) {
                log.info("PR6b-1: PaymentIntent は追加認証の段階にない: invoiceId={}, status={}",
                        targetInvoiceId, intent.getStatus());
                return java.util.Optional.empty();
            }
            Subscription.PendingUpdate pendingUpdate = subscription.getPendingUpdate();
            Long expiresAt = pendingUpdate == null ? null : pendingUpdate.getExpiresAt();
            String actionType = PAYMENT_ACTION_TYPE_PAYMENT_INTENT;
            String clientSecret = null;
            String hostedInvoiceUrl = null;
            if ("requires_payment_method".equals(intent.getStatus())) {
                hostedInvoiceUrl = hostedPlanChangeInvoiceUrl(subscription, invoice, intent, targetInvoiceId, expiresAt);
                if (hostedInvoiceUrl == null) return java.util.Optional.empty();
                actionType = PAYMENT_ACTION_TYPE_HOSTED_INVOICE;
            } else {
                clientSecret = intent.getClientSecret();
                if (clientSecret == null || clientSecret.isBlank()) {
                    log.warn("PR6b-1: PaymentIntent に client_secret が無い: invoiceId={}, status={}",
                            targetInvoiceId, intent.getStatus());
                    return java.util.Optional.empty();
                }
            }

            // clientSecret は決してログに出さない（AC-58・PCI）。status と期限だけ記録する。
            log.info("PR6b-1: 支払い再開情報を都度取得: subscriptionId={}, invoiceId={}, "
                            + "status={}, expiresAt={}",
                    subscriptionId, targetInvoiceId, intent.getStatus(), expiresAt);
            var subscriptionDetails = invoice.getSubscriptionDetails();
            var invoiceMetadata = subscriptionDetails == null ? null : subscriptionDetails.getMetadata();
            return java.util.Optional.of(new SubscriptionPaymentActionInfo(
                    actionType, clientSecret, expiresAt, intent.getAmount(), intent.getCurrency(),
                    invoice.getAmountDue(), invoice.getCurrency(), invoice.getCustomer(), invoice.getSubscription(), invoice.getId(),
                    invoiceMetadata == null ? null : invoiceMetadata.get("billingOperationId"), previewLines(invoice), hostedInvoiceUrl));
        } catch (StripeException e) {
            log.error("PR6b-1: 追加認証情報の取得失敗: subscriptionId={}, invoiceId={}",
                    subscriptionId, invoiceId, e);
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    private String hostedPlanChangeInvoiceUrl(Subscription subscription, Invoice invoice, PaymentIntent intent,
                                               String targetInvoiceId, Long expiresAt) {
        String customer = subscription.getCustomer();
        Long amountDue = invoice.getAmountDue();
        String currency = invoice.getCurrency();
        if (expiresAt == null || expiresAt <= Instant.now().getEpochSecond()
                || !targetInvoiceId.equals(subscription.getLatestInvoice()) || !targetInvoiceId.equals(invoice.getId())
                || !"open".equals(invoice.getStatus()) || !"subscription_update".equals(invoice.getBillingReason())
                || subscription.getId() == null || !subscription.getId().equals(invoice.getSubscription())
                || customer == null || !customer.equals(invoice.getCustomer()) || !customer.equals(intent.getCustomer())
                || amountDue == null || amountDue <= 0 || !amountDue.equals(invoice.getAmountRemaining())
                || !amountDue.equals(intent.getAmount()) || currency == null || !currency.equals(intent.getCurrency())) {
            return null;
        }
        String rawUrl = invoice.getHostedInvoiceUrl();
        if (rawUrl == null) return null;
        try {
            URI url = URI.create(rawUrl);
            return "https".equals(url.getScheme()) && "invoice.stripe.com".equals(url.getHost())
                    && url.getUserInfo() == null && url.getPort() == -1 && url.getFragment() == null
                    && url.getRawPath().startsWith("/i/") ? rawUrl : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    @Override
    public java.util.Optional<PendingPlanOutcome> inspectPendingPlanChange(String subscriptionId) {
        return inspectPlanChange(subscriptionId, null);
    }

    @Override
    public java.util.Optional<PendingPlanOutcome> inspectPlanChangeInvoice(String subscriptionId, String invoiceId) {
        if (invoiceId == null || invoiceId.isBlank()) return java.util.Optional.empty();
        return inspectPlanChange(subscriptionId, invoiceId);
    }

    private java.util.Optional<PendingPlanOutcome> inspectPlanChange(String subscriptionId, String explicitInvoiceId) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            String invoiceId = explicitInvoiceId == null ? subscription.getLatestInvoice() : explicitInvoiceId;
            if (invoiceId == null) return java.util.Optional.empty();
            var pending = invoiceId.equals(subscription.getLatestInvoice()) ? subscription.getPendingUpdate() : null;
            var items = pending != null ? pending.getSubscriptionItems()
                    : subscription.getItems() == null ? null : subscription.getItems().getData();
            if (items == null || items.size() != 1 || (pending != null && pending.getExpiresAt() == null)) {
                return java.util.Optional.empty();
            }
            Invoice invoice = Invoice.retrieve(invoiceId,
                    InvoiceRetrieveParams.builder().addExpand("payment_intent").build(), null);
            if (!invoiceId.equals(invoice.getId()) || !subscriptionId.equals(invoice.getSubscription())) {
                return java.util.Optional.empty();
            }
            var item = items.get(0);
            var details = invoice.getSubscriptionDetails();
            var metadata = details == null ? null : details.getMetadata();
            var intent = invoice.getPaymentIntentObject();
            if (item.getPrice() == null || metadata == null) return java.util.Optional.empty();
            return java.util.Optional.of(new PendingPlanOutcome(subscription.getId(), subscription.getCustomer(),
                    invoice.getId(), invoice.getCustomer(), invoice.getSubscription(), metadata.get("billingOperationId"),
                    invoice.getStatus(), invoice.getBillingReason(), intent == null ? null : intent.getStatus(), invoice.getAmountDue(),
                    invoice.getCurrency(), pending == null ? null : pending.getExpiresAt(), item.getPrice().getId(), item.getQuantity(),
                    explicitInvoiceId == null ? previewLines(invoice) : completePlanChangeLines(invoice),
                    pending != null, intent == null ? null : intent.getAmount(),
                    intent == null ? null : intent.getCurrency(), invoice.getAmountPaid()));
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public PlanChangeInvoiceSnapshot retrievePlanChangeInvoice(String subscriptionId, String invoiceId) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            Invoice invoice = Invoice.retrieve(invoiceId,
                    InvoiceRetrieveParams.builder().addExpand("payment_intent").build(), null);
            return invoiceCancellationSnapshot(subscription, invoice);
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public PlanChangeInvoiceSnapshot voidPlanChangeInvoice(
            String subscriptionId, String invoiceId, String customerId, String idempotencyKey) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            Invoice invoice = Invoice.retrieve(invoiceId);
            PlanChangeInvoiceSnapshot snapshot = invoiceCancellationSnapshot(subscription, invoice);
            if (!subscriptionId.equals(snapshot.subscriptionRef())
                    || !invoiceId.equals(snapshot.latestInvoiceRef())
                    || !customerId.equals(snapshot.customerRef())
                    || !customerId.equals(snapshot.subscriptionCustomerRef())
                    || subscription.getPendingUpdate() == null
                    || !"subscription_update".equals(invoice.getBillingReason())
                    || !"open".equals(snapshot.status())) {
                // GET と POST の間に paid/自然失効が先行しても、別請求書や確定済みを操作しない。
                return snapshot;
            }
            Invoice voided = invoice.voidInvoice(
                    com.stripe.param.InvoiceVoidInvoiceParams.builder().build(),
                    RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            return invoiceCancellationSnapshot(subscription, voided, true);
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    private PlanChangeInvoiceSnapshot invoiceCancellationSnapshot(Subscription subscription, Invoice invoice) {
        return invoiceCancellationSnapshot(subscription, invoice, false);
    }

    private PlanChangeInvoiceSnapshot invoiceCancellationSnapshot(
            Subscription subscription, Invoice invoice, boolean userVoidConfirmed) {
        List<String> priceRefs = invoice.getLines() == null ? List.of()
                : invoice.getLines().getData().stream().filter(line -> line.getPrice() != null)
                        .map(line -> line.getPrice().getId()).toList();
        PaymentIntent intent = invoice.getPaymentIntentObject();
        // 展開が無い PaymentIntent を「存在しない」とみなすと確定失敗に誤分類しうる。
        String intentStatus = intent == null || intent.getStatus() == null
                ? (invoice.getPaymentIntent() == null ? null : "unknown") : intent.getStatus();
        return new PlanChangeInvoiceSnapshot(invoice.getId(), invoice.getSubscription(), invoice.getCustomer(),
                subscription.getCustomer(), subscription.getLatestInvoice(), invoice.getStatus(), userVoidConfirmed,
                invoice.getBillingReason(), priceRefs, subscription.getPendingUpdate() != null, intentStatus);
    }

    /**
     * 契約サブスクの<b>唯一の</b> Subscription Item ID を解決する。
     *
     * <p>{@code items[0][id]} を指定せず price だけを送ると、Stripe は「項目の追加」と解釈し、
     * 旧プランと新プランが<b>同時に課金</b>される。項目が1件でない Subscription は本経路の前提外であり、
     * 推測で1件目を選ぶと誤課金に直結するため、握り潰さず例外にする。</p>
     *
     * @param subscription Stripe から取得した Subscription 実物
     * @return 唯一の Subscription Item ID
     */
    private String soleSubscriptionItemId(Subscription subscription) {
        List<SubscriptionItemDetail> items = toSubscriptionItemDetails(subscription);
        if (items.size() != 1) {
            log.error("PR6b-1: プラン変更の対象 Subscription Item を一意に決められない: id={}, itemCount={}",
                    subscription.getId(), items.size());
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        return items.get(0).itemId();
    }

    /**
     * {@code pending_update.subscription_items} を Price ref つきで写す（AC-79 の照合材料）。
     *
     * @param pendingUpdate Stripe の {@code pending_update}（null 可）
     * @return 適用予定の items（Price ref を持たないものは落とす）
     */
    private List<SubscriptionItemDetail> toPendingUpdateItems(Subscription.PendingUpdate pendingUpdate) {
        if (pendingUpdate == null || pendingUpdate.getSubscriptionItems() == null) {
            return List.of();
        }
        List<SubscriptionItemDetail> items = new java.util.ArrayList<>();
        for (com.stripe.model.SubscriptionItem item : pendingUpdate.getSubscriptionItems()) {
            String priceRef = item.getPrice() == null ? null : item.getPrice().getId();
            if (priceRef == null) {
                continue;
            }
            items.add(new SubscriptionItemDetail(item.getId(), priceRef, item.getQuantity()));
        }
        return List.copyOf(items);
    }

    /**
     * 見積り請求書の税額（{@code tax} を返さない応答では税明細の合算で補う）。
     *
     * @param preview 見積り請求書
     * @return 税額（判らなければ null）
     */
    private Long previewTaxAmount(Invoice preview) {
        if (preview.getTax() != null) {
            return preview.getTax();
        }
        if (preview.getTotalTaxAmounts() == null) {
            return null;
        }
        long sum = 0L;
        for (Invoice.TotalTaxAmount amount : preview.getTotalTaxAmounts()) {
            if (amount.getAmount() == null) return null;
            sum += amount.getAmount();
        }
        return sum;
    }

    /**
     * 税の表示名（{@code tax_rate} を展開できたときだけ得られる）。
     *
     * @param preview 見積り請求書
     * @return 税の表示名（無ければ null）
     */
    private String previewTaxDisplayName(Invoice preview) {
        com.stripe.model.TaxRate rate = firstTaxRate(preview);
        return rate == null ? null : rate.getDisplayName();
    }

    /**
     * 税率（パーセント。{@code tax_rate} を展開できたときだけ得られる）。
     *
     * @param preview 見積り請求書
     * @return 税率（無ければ null）
     */
    private BigDecimal previewTaxPercentage(Invoice preview) {
        com.stripe.model.TaxRate rate = firstTaxRate(preview);
        return rate == null ? null : rate.getPercentage();
    }

    /**
     * 見積り請求書の先頭の税明細に紐づく TaxRate。
     *
     * @param preview 見積り請求書
     * @return TaxRate（展開されていなければ null）
     */
    private com.stripe.model.TaxRate firstTaxRate(Invoice preview) {
        if (preview.getTotalTaxAmounts() == null || preview.getTotalTaxAmounts().isEmpty()) {
            return null;
        }
        return preview.getTotalTaxAmounts().get(0).getTaxRateObject();
    }

    /**
     * {@code proration_behavior} の生値を見積り API の enum へ写す（未知の値は推測せず弾く）。
     *
     * @param prorationBehavior Stripe の生値
     * @return enum
     */
    private InvoiceCreatePreviewParams.SubscriptionDetails.ProrationBehavior toPreviewProrationBehavior(
            String prorationBehavior) {
        for (InvoiceCreatePreviewParams.SubscriptionDetails.ProrationBehavior value
                : InvoiceCreatePreviewParams.SubscriptionDetails.ProrationBehavior.values()) {
            if (value.getValue().equals(prorationBehavior)) {
                return value;
            }
        }
        log.error("PR6b-1: 未知の proration_behavior: {}", prorationBehavior);
        throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
    }

    /**
     * {@code proration_behavior} の生値を更新 API の enum へ写す。
     *
     * @param prorationBehavior Stripe の生値
     * @return enum
     */
    private SubscriptionUpdateParams.ProrationBehavior toUpdateProrationBehavior(String prorationBehavior) {
        for (SubscriptionUpdateParams.ProrationBehavior value
                : SubscriptionUpdateParams.ProrationBehavior.values()) {
            if (value.getValue().equals(prorationBehavior)) {
                return value;
            }
        }
        log.error("PR6b-1: 未知の proration_behavior: {}", prorationBehavior);
        throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
    }

    /**
     * {@code payment_behavior} の生値を更新 API の enum へ写す。
     *
     * @param paymentBehavior Stripe の生値
     * @return enum
     */
    private SubscriptionUpdateParams.PaymentBehavior toPaymentBehavior(String paymentBehavior) {
        for (SubscriptionUpdateParams.PaymentBehavior value
                : SubscriptionUpdateParams.PaymentBehavior.values()) {
            if (value.getValue().equals(paymentBehavior)) {
                return value;
            }
        }
        log.error("PR6b-1: 未知の payment_behavior: {}", paymentBehavior);
        throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
    }
    /**
     * Stripe {@link Subscription} を {@link SubscriptionDetail} へ写す（柱③-B PR-2）。
     *
     * <p>{@code cancel_at_period_end} は Stripe が {@code null} を返しうるため false 扱いにし、
     * {@code metadata} は {@code null} を返さず空 Map に正規化する（呼び出し側の NPE を作らない）。</p>
     */
    private SubscriptionDetail toSubscriptionDetail(Subscription subscription) {
        Map<String, String> metadata = subscription.getMetadata() == null
                ? Collections.emptyMap()
                : Map.copyOf(subscription.getMetadata());
        return new SubscriptionDetail(
                subscription.getId(),
                subscription.getStatus(),
                Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()),
                subscription.getCurrentPeriodStart(),
                subscription.getCurrentPeriodEnd(),
                subscription.getPendingSetupIntent(),
                metadata,
                toSubscriptionItemDetails(subscription),
                subscription.getPendingUpdate() == null
                        ? null : subscription.getPendingUpdate().getExpiresAt());
    }

    /**
     * Billing Center PR6b-1（AC-99）: Subscription の items を Price ref つきで写し取る。
     *
     * <p>upgrade の回収が「現在の items が target の Price へ切り替わっているか」を測るための
     * 判定材料である。price が展開されていない items は Price ref を持てないため落とす
     * （null の Price ref を運ぶと「切り替わっていない」と誤判定するため）。</p>
     */
    private List<SubscriptionItemDetail> toSubscriptionItemDetails(Subscription subscription) {
        if (subscription.getItems() == null || subscription.getItems().getData() == null) {
            return List.of();
        }
        List<SubscriptionItemDetail> items = new java.util.ArrayList<>();
        for (com.stripe.model.SubscriptionItem item : subscription.getItems().getData()) {
            String priceRef = item.getPrice() == null ? null : item.getPrice().getId();
            if (priceRef == null) {
                continue;
            }
            items.add(new SubscriptionItemDetail(item.getId(), priceRef, item.getQuantity()));
        }
        return List.copyOf(items);
    }

    /**
     * Stripe {@link Account} を {@link ConnectAccountInfo} へ写す。
     */
    private ConnectAccountInfo toConnectAccountInfo(Account account) {
        boolean charges = Boolean.TRUE.equals(account.getChargesEnabled());
        boolean payouts = Boolean.TRUE.equals(account.getPayoutsEnabled());
        List<String> requirementsDue = Collections.emptyList();
        if (account.getRequirements() != null && account.getRequirements().getCurrentlyDue() != null) {
            requirementsDue = List.copyOf(account.getRequirements().getCurrentlyDue());
        }
        return new ConnectAccountInfo(charges, payouts, requirementsDue);
    }

    /**
     * ゼロデシマル通貨（最小単位が1の通貨）かどうかを判定する。
     * JPY, KRW など最小通貨単位に小数がない通貨が該当する。
     */
    private boolean isZeroDecimalCurrency(String currency) {
        return switch (currency.toUpperCase()) {
            case "JPY", "KRW", "VND", "BIF", "CLP", "DJF", "GNF", "ISK",
                 "KMF", "MGA", "PYG", "RWF", "UGX", "VUV", "XAF", "XOF", "XPF" -> true;
            default -> false;
        };
    }
    @Override
    public java.util.Optional<BillingContractCards> readBillingContractCards(String subscriptionId, String customerId) {
        try {
            var options = billingContractCardOptions(null);
            var subscription = retrieveBillableContract(subscriptionId, customerId, options);
            if (subscription == null) {
                return java.util.Optional.empty();
            }
            var saved = new java.util.ArrayList<BillingContractCard>();
            var params = PaymentMethodListParams.builder().setCustomer(customerId)
                    .setType(PaymentMethodListParams.Type.CARD).setLimit(100L).build();
            for (var method : PaymentMethod.list(params, options).autoPagingIterable()) {
                if (isOwnedBillingCard(method, customerId)) {
                    saved.add(new BillingContractCard(method.getId(), method.getCard().getBrand(),
                            method.getCard().getLast4()));
                }
            }
            // Customer の既定手段へはフォールバックせず、この Subscription が実際に固定した手段を確認する。
            return saved.stream().filter(card -> card.reference().equals(subscription.getDefaultPaymentMethod()))
                    .findFirst().map(current -> new BillingContractCards(current, java.util.List.copyOf(saved),
                            billingContractCardGeneration(subscription)));
        } catch (StripeException e) {
            throw contractCardApiError("read", e);
        }
    }

    @Override
    public void updateBillingContractCard(String subscriptionId, String customerId, String cardId,
                                          String expectedCurrentCard, String expectedGeneration, String approvedMarker) {
        try {
            var readOptions = billingContractCardOptions(null);
            var subscription = retrieveBillableContract(subscriptionId, customerId, readOptions);
            if (subscription == null || !expectedCurrentCard.equals(subscription.getDefaultPaymentMethod())
                    || !expectedGeneration.equals(billingContractCardGeneration(subscription))
                    || !isOwnedBillingCard(PaymentMethod.retrieve(cardId, readOptions), customerId)) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            // 同一世代の二つの変更は同じキーに集約する。通信断で順序が逆転しても一方しか適用されない。
            var writeOptions = billingContractCardOptions("billing-contract-card-" + subscriptionId + "-"
                    + expectedGeneration);
            var updated = subscription.update(SubscriptionUpdateParams.builder()
                    .setDefaultPaymentMethod(cardId)
                    .setProrationBehavior(SubscriptionUpdateParams.ProrationBehavior.NONE)
                    .putMetadata(CONTRACT_CARD_GENERATION, approvedMarker)
                    .build(), writeOptions);
            if (!subscriptionId.equals(updated.getId()) || !customerId.equals(updated.getCustomer())
                    || !cardId.equals(updated.getDefaultPaymentMethod())
                    || !approvedMarker.equals(billingContractCardGeneration(updated))) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
        } catch (StripeException e) {
            throw contractCardApiError("update", e);
        }
    }

    private Subscription retrieveBillableContract(String subscriptionId, String customerId, RequestOptions options)
            throws StripeException {
        var subscription = Subscription.retrieve(subscriptionId,
                SubscriptionRetrieveParams.builder().addExpand("latest_invoice").build(), options);
        if (!subscriptionId.equals(subscription.getId()) || !customerId.equals(subscription.getCustomer())
                || !"active".equals(subscription.getStatus())
                || !"charge_automatically".equals(subscription.getCollectionMethod())
                || Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())
                || subscription.getPendingSetupIntent() != null || subscription.getPendingUpdate() != null
                || subscription.getSchedule() != null || subscription.getDefaultPaymentMethod() == null) {
            return null;
        }
        var invoice = subscription.getLatestInvoiceObject();
        // 引継ぎ試用の0円請求書や支払いがまだ確定していない請求書ではカード変更を始めない。
        if (invoice == null || !"paid".equals(invoice.getStatus()) || invoice.getAmountPaid() == null
                || invoice.getAmountPaid() <= 0 || !customerId.equals(invoice.getCustomer())
                || !subscriptionId.equals(invoice.getSubscription())) {
            return null;
        }
        return subscription;
    }

    private boolean isOwnedBillingCard(PaymentMethod method, String customerId) {
        var card = method.getCard();
        return customerId.equals(method.getCustomer()) && "card".equals(method.getType()) && method.getId() != null
                && card != null && card.getBrand() != null && card.getLast4() != null;
    }

    private String billingContractCardGeneration(Subscription subscription) {
        var metadata = subscription.getMetadata();
        String generation = metadata == null ? null : metadata.get(CONTRACT_CARD_GENERATION);
        return generation == null ? FIRST_CONTRACT_CARD_GENERATION : generation;
    }

    private RequestOptions billingContractCardOptions(String idempotencyKey) {
        var options = RequestOptions.builder().setConnectTimeout(5_000).setReadTimeout(5_000).setMaxNetworkRetries(0);
        if (idempotencyKey != null) {
            options.setIdempotencyKey(idempotencyKey);
        }
        return options.build();
    }

    private BusinessException contractCardApiError(String operation, StripeException error) {
        log.warn("Stripe contract card API failed: operation={}, status={}", operation, error.getStatusCode());
        return new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
    }

    @Override
    public CancelResumeQuote previewCancelResume(String subscriptionId, String customerId) {
        return previewCancelResume(subscriptionId, customerId, false);
    }

    @Override
    public CancelResumeQuote previewDedicatedCancelResume(String subscriptionId, String customerId) {
        return previewCancelResume(subscriptionId, customerId, true);
    }

    private CancelResumeQuote previewCancelResume(String subscriptionId, String customerId, boolean dedicated) {
        try {
            Subscription subscription = Subscription.retrieve(subscriptionId);
            if (!subscriptionId.equals(subscription.getId()) || !customerId.equals(subscription.getCustomer())
                    || !Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())
                    || !("active".equals(subscription.getStatus()) || "past_due".equals(subscription.getStatus()))
                    || subscription.getSchedule() != null || subscription.getPendingUpdate() != null) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            String methodId = subscription.getDefaultPaymentMethod();
            if (methodId == null) {
                if (dedicated || subscription.getDefaultSource() != null) {
                    throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                }
                Customer customer = Customer.retrieve(customerId);
                if (customer.getInvoiceSettings() != null) {
                    methodId = customer.getInvoiceSettings().getDefaultPaymentMethod();
                }
            }
            if (methodId == null || methodId.isBlank()) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            PaymentMethod method = PaymentMethod.retrieve(methodId);
            if (!customerId.equals(method.getCustomer()) || method.getCard() == null
                    || method.getCard().getBrand() == null || method.getCard().getLast4() == null) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            var details = InvoiceCreatePreviewParams.SubscriptionDetails.builder().setCancelAtPeriodEnd(false).build();
            Invoice next = Invoice.createPreview(InvoiceCreatePreviewParams.builder().setSubscription(subscriptionId)
                    .setSubscriptionDetails(details).setPreviewMode(InvoiceCreatePreviewParams.PreviewMode.NEXT).build());
            Invoice recurring = Invoice.createPreview(InvoiceCreatePreviewParams.builder().setSubscription(subscriptionId)
                    .setSubscriptionDetails(details).setPreviewMode(InvoiceCreatePreviewParams.PreviewMode.RECURRING).build());
            CancelResumeQuote a = cancelResumeQuote(subscriptionId, customerId, methodId, method, next);
            CancelResumeQuote b = cancelResumeQuote(subscriptionId, customerId, methodId, method, recurring);
            if (!a.equals(b)) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            return a;
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    private CancelResumeQuote cancelResumeQuote(String subscriptionId, String customerId, String methodId,
                                                 PaymentMethod method, Invoice invoice) {
        Long tax = previewTaxAmount(invoice);
        if (invoice.getCurrency() == null || invoice.getAmountDue() == null || invoice.getTotalExcludingTax() == null
                || tax == null || invoice.getPeriodStart() == null || invoice.getPeriodEnd() == null
                || invoice.getLines() == null || invoice.getLines().getData() == null || invoice.getLines().getData().isEmpty()
                || !Boolean.FALSE.equals(invoice.getLines().getHasMore())) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        var lines = invoice.getLines().getData().stream().map(line -> new CancelResumeLine(
                line.getCurrency(), line.getAmount(), line.getAmountExcludingTax(), line.getQuantity(),
                line.getPeriod() == null ? null : line.getPeriod().getStart(),
                line.getPeriod() == null ? null : line.getPeriod().getEnd(), line.getProration(),
                line.getPrice() == null ? null : line.getPrice().getId(), line.getDescription()))
                .sorted(java.util.Comparator.comparing(CancelResumeLine::toString)).toList();
        return new CancelResumeQuote(subscriptionId, customerId, methodId, method.getCard().getBrand(),
                method.getCard().getLast4(), invoice.getCurrency(), invoice.getAmountDue(),
                invoice.getTotalExcludingTax(), tax, invoice.getPeriodStart(), invoice.getPeriodEnd(), lines);
    }

    @Override
    public java.util.Optional<BillingResumeEvidence> readBillingResumeEvidence(
            String subscriptionId, String customerId, java.util.UUID operationId) {
        try {
            return new BillingResumeEvidenceReader(Subscription::retrieve).read(subscriptionId, customerId, operationId);
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    @Override
    public java.util.Optional<BillingResumeEvidence> readApprovedHandoverRevertEvidence(
            String subscriptionId, String customerId, java.util.UUID approvalId) {
        try {
            return new BillingResumeEvidenceReader(Subscription::retrieve)
                    .read(subscriptionId, customerId, approvalId, "billingHandoverRevertApprovalId");
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

}
