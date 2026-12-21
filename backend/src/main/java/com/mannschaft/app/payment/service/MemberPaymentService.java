package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.PayerRelationship;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentMapper;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.BulkPaymentRequest;
import com.mannschaft.app.payment.dto.BulkPaymentResponse;
import com.mannschaft.app.payment.dto.CheckoutResponse;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.dto.ConnectCheckoutStatusResponse;
import com.mannschaft.app.payment.dto.CreateManualPaymentRequest;
import com.mannschaft.app.payment.dto.MemberPaymentResponse;
import com.mannschaft.app.payment.dto.ReconcileResponse;
import com.mannschaft.app.payment.dto.RemindResponse;
import com.mannschaft.app.payment.dto.UpdatePaymentRequest;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import com.mannschaft.app.payment.escrow.MembershipChargeCommand;
import com.mannschaft.app.payment.escrow.MembershipChargeResult;
import com.mannschaft.app.payment.event.PaymentRemindNotificationEvent;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 支払い記録サービス。手動記録・Stripe 決済・返金・CSV エクスポート等を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MemberPaymentService {

    private final MemberPaymentRepository memberPaymentRepository;
    private final StripeCustomerRepository stripeCustomerRepository;
    private final PaymentItemService paymentItemService;
    private final StripePaymentProvider stripePaymentProvider;
    private final PaymentMapper paymentMapper;
    private final NameResolverService nameResolverService;
    // Issue #2990 L7: 未払いリマインドの通知は業務TXの外（AFTER_COMMIT）へ移したため、
    // 本サービスは通知コラボレータ（NotificationHelper / UserLocaleCache / MessageSource）を持たない。
    // 受信者 locale の解決と文面の組み立ては PaymentRemindNotificationListener が行う。
    private final ApplicationEventPublisher eventPublisher;

    // === F08.9 P1 Wave4: 払い手分離・Connect 即時 charge 連携 ===
    private final PaymentAuthorizationService paymentAuthorizationService;
    private final ConnectChargeService connectChargeService;
    private final ConnectAccountRepository connectAccountRepository;
    private final MemberPaymentCheckoutPersistenceService memberPaymentCheckoutPersistenceService;

    // === F08.9 認可 AC-6: 受益者のスコープ所属検証（判定は PaymentBeneficiaryEligibilityGate に一元化・CMP-261202-0850）===
    private final PaymentBeneficiaryEligibilityGate paymentBeneficiaryEligibilityGate;

    @Value("${app.base-url}")
    private String baseUrl;

    /**
     * 支払い項目ごとの支払い記録をページング取得する。
     */
    public Page<MemberPaymentResponse> listPayments(Long paymentItemId, String statusFilter, Pageable pageable) {
        Page<MemberPaymentEntity> page;
        if (statusFilter != null) {
            PaymentStatus status = PaymentStatus.valueOf(statusFilter);
            page = memberPaymentRepository.findByPaymentItemIdAndStatus(paymentItemId, status, pageable);
        } else {
            page = memberPaymentRepository.findByPaymentItemId(paymentItemId, pageable);
        }
        Map<Long, String> nameMap = nameResolverService.resolveUserFullNames(
                page.getContent().stream().map(MemberPaymentEntity::getUserId).collect(Collectors.toSet()));
        return page.map(entity -> enrichUserName(paymentMapper.toMemberPaymentResponse(entity), nameMap));
    }

    /**
     * 手動支払い記録を作成する。
     *
     * <p><b>F08.9 P1 Wave4: 払い手分離・ADMIN_MANUAL 認可。</b> {@code recordedBy}（記録した管理者）が
     * 当該 payment_item スコープ（team/org）の ADMIN であることを {@link PaymentAuthorizationService} で検証し
     * （{@code manualRecordByAdmin=true}）、成立した関係（通常 {@link PayerRelationship#ADMIN_MANUAL}、
     * 受益者本人が記録した場合は {@link PayerRelationship#SELF}）を払い手列に埋める。Connect は通さず
     * 手動記録（即 PAID）のままとする（02 §1.1）。権原なき記録は {@code MEMBERSHIP_PAYER_NOT_AUTHORIZED}（403）。</p>
     */
    @Transactional
    public MemberPaymentResponse createManualPayment(Long paymentItemId, Long recordedBy,
                                                      CreateManualPaymentRequest request) {
        PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(paymentItemId);

        // DONATION 以外は重複チェック
        if (paymentItem.getType() != PaymentItemType.DONATION) {
            if (memberPaymentRepository.existsValidPaidPayment(request.getUserId(), paymentItemId)) {
                throw new BusinessException(PaymentErrorCode.ALREADY_PAID);
            }
        }

        // 払い手分離の認可（02 §1.1 / 03 §2）: 記録者が受益者本人（SELF）か、scope ADMIN（ADMIN_MANUAL）かを検証。
        // 権原が成立しなければ MEMBERSHIP_PAYER_NOT_AUTHORIZED（403）。recorded_by は従来通り記録者を保持する。
        PayerRelationship relationship = paymentAuthorizationService.authorizePayment(
                recordedBy, request.getUserId(), paymentItemId, true);

        // AC-6: 受益者が当該スコープのメンバー（MEMBER 以上・純 SUPPORTER 除外・組織配下チーム所属者は許容・
        // 退会/inactive は除外）であることを検証する。非所属は USER_NOT_MEMBER（PAYMENT_027）。
        verifyBeneficiaryMembership(request.getUserId(), paymentItem);

        LocalDate validFrom = request.getValidFrom() != null
                ? request.getValidFrom()
                : request.getPaidAt().toLocalDate();
        LocalDate validUntil = request.getValidUntil() != null
                ? request.getValidUntil()
                : calculateValidUntilWithItem(paymentItem, validFrom);

        MemberPaymentEntity entity = MemberPaymentEntity.builder()
                .userId(request.getUserId())
                .paymentItemId(paymentItemId)
                .amountPaid(request.getAmountPaid())
                .currency(paymentItem.getCurrency())
                .paymentMethod(resolveManualPaymentMethod(request.getPaymentMethod()))
                .status(PaymentStatus.PAID)
                .validFrom(validFrom)
                .validUntil(validUntil)
                .paidAt(request.getPaidAt())
                .recordedBy(recordedBy)
                .payerUserId(recordedBy)
                .payerRelationship(relationship)
                .note(request.getNote())
                .build();

        MemberPaymentEntity saved = memberPaymentRepository.save(entity);
        log.info("手動支払い記録: id={}, userId={}, paymentItemId={}, payer={}, relationship={}",
                saved.getId(), request.getUserId(), paymentItemId, recordedBy, relationship);
        return enrichUserName(paymentMapper.toMemberPaymentResponse(saved));
    }

    /**
     * 手動記録の決済手段を解決する。未指定（null）時は {@link PaymentMethod#MANUAL}（その他／不明）にフォールバックする。
     *
     * <p>{@link PaymentMethod#STRIPE} は手動記録では DTO の BeanValidation
     * （{@link CreateManualPaymentRequest#isPaymentMethodAllowedForManual()}）で 400 に弾かれるが、
     * 多層防御として Service 層でも明示的に拒否する（{@code @Valid} を経由しない内部呼び出し・
     * 将来の別経路でも不変条件を Service 自身が保証するため）。STRIPE 指定時は
     * {@link PaymentErrorCode#STRIPE_NOT_ALLOWED_FOR_MANUAL}（400）を投げる。</p>
     */
    private PaymentMethod resolveManualPaymentMethod(PaymentMethod requested) {
        if (requested == PaymentMethod.STRIPE) {
            throw new BusinessException(PaymentErrorCode.STRIPE_NOT_ALLOWED_FOR_MANUAL);
        }
        return requested != null ? requested : PaymentMethod.MANUAL;
    }

    /**
     * 支払い記録を修正する。
     */
    @Transactional
    public MemberPaymentResponse updatePayment(Long paymentItemId, Long paymentId, UpdatePaymentRequest request) {
        MemberPaymentEntity entity = memberPaymentRepository.findByIdAndPaymentItemId(paymentId, paymentItemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));

        entity.updateManualPayment(request.getAmountPaid(), request.getValidFrom(),
                request.getValidUntil(), request.getNote());
        MemberPaymentEntity saved = memberPaymentRepository.save(entity);
        log.info("支払い記録修正: id={}", paymentId);
        return enrichUserName(paymentMapper.toMemberPaymentResponse(saved));
    }

    /**
     * 支払い記録を取り消す（CANCELLED）。
     */
    @Transactional
    public void cancelPayment(Long paymentItemId, Long paymentId) {
        MemberPaymentEntity entity = memberPaymentRepository.findByIdAndPaymentItemId(paymentId, paymentItemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));

        if (entity.getStatus() == PaymentStatus.REFUNDED || entity.getStatus() == PaymentStatus.CANCELLED) {
            throw new BusinessException(PaymentErrorCode.ALREADY_REFUNDED);
        }

        entity.markAsCancelled();
        memberPaymentRepository.save(entity);
        log.info("支払い記録取り消し: id={}", paymentId);
    }

    /**
     * 一括手動支払い記録を作成する。
     */
    @Transactional
    public BulkPaymentResponse createBulkPayments(Long paymentItemId, Long recordedBy,
                                                   BulkPaymentRequest request) {
        PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(paymentItemId);

        // 欠落① 根治: 一括入金は ADMIN によるバッチ操作。ループに入る前に1度だけ払い手（記録者）の
        // スコープ ADMIN 権原を検証する。非 ADMIN は MEMBERSHIP_PAYER_NOT_AUTHORIZED（403）を投げ、
        // @Transactional により一括処理全体をロールバックする（1件も保存しない・部分保存しない）。
        paymentAuthorizationService.authorizeBulkPaymentByAdmin(recordedBy, paymentItemId);

        int createdCount = 0;
        List<BulkPaymentResponse.SkippedEntry> skipped = new ArrayList<>();

        for (CreateManualPaymentRequest payment : request.getPayments()) {
            try {
                // DONATION 以外は重複チェック
                if (paymentItem.getType() != PaymentItemType.DONATION
                        && memberPaymentRepository.existsValidPaidPayment(payment.getUserId(), paymentItemId)) {
                    skipped.add(new BulkPaymentResponse.SkippedEntry(payment.getUserId(), "ALREADY_PAID"));
                    continue;
                }

                // AC-6: 受益者が当該スコープのメンバー（MEMBER 以上・純 SUPPORTER 除外・配下許容・退会除外）で
                // なければ当該要素を USER_NOT_MEMBER 理由でスキップする（所属分は created）。
                if (!paymentBeneficiaryEligibilityGate.isBeneficiaryEligible(
                        payment.getUserId(), paymentItem.getTeamId(), paymentItem.getOrganizationId())) {
                    skipped.add(new BulkPaymentResponse.SkippedEntry(
                            payment.getUserId(), PaymentErrorCode.USER_NOT_MEMBER.getCode()));
                    continue;
                }

                LocalDate validFrom = payment.getValidFrom() != null
                        ? payment.getValidFrom()
                        : payment.getPaidAt().toLocalDate();
                LocalDate validUntil = payment.getValidUntil() != null
                        ? payment.getValidUntil()
                        : calculateValidUntilWithItem(paymentItem, validFrom);

                MemberPaymentEntity entity = MemberPaymentEntity.builder()
                        .userId(payment.getUserId())
                        .paymentItemId(paymentItemId)
                        .amountPaid(payment.getAmountPaid())
                        .currency(paymentItem.getCurrency())
                        .paymentMethod(resolveManualPaymentMethod(payment.getPaymentMethod()))
                        .status(PaymentStatus.PAID)
                        .validFrom(validFrom)
                        .validUntil(validUntil)
                        .paidAt(payment.getPaidAt())
                        .recordedBy(recordedBy)
                        .note(payment.getNote())
                        .build();

                memberPaymentRepository.save(entity);
                createdCount++;
            } catch (Exception e) {
                skipped.add(new BulkPaymentResponse.SkippedEntry(payment.getUserId(), e.getMessage()));
            }
        }

        log.info("一括支払い記録: paymentItemId={}, created={}, skipped={}", paymentItemId, createdCount, skipped.size());
        return new BulkPaymentResponse(createdCount, skipped.size(), skipped);
    }

    /**
     * 全額返金を実行する。
     */
    @Transactional
    public MemberPaymentResponse refundPayment(Long paymentItemId, Long paymentId, Long refundedBy) {
        MemberPaymentEntity entity = memberPaymentRepository.findByIdAndPaymentItemId(paymentId, paymentItemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));

        // STRIPE（オンライン決済）以外は返金不可（CASH/BANK_TRANSFER/MANUAL のオフライン記録は取り消しで運用）。
        if (entity.getPaymentMethod() != PaymentMethod.STRIPE) {
            throw new BusinessException(PaymentErrorCode.MANUAL_PAYMENT_NOT_REFUNDABLE);
        }
        if (entity.getStatus() == PaymentStatus.REFUNDED || entity.getStatus() == PaymentStatus.CANCELLED) {
            throw new BusinessException(PaymentErrorCode.ALREADY_REFUNDED);
        }
        if (entity.getStatus() == PaymentStatus.PENDING) {
            throw new BusinessException(PaymentErrorCode.PENDING_PAYMENT_NOT_REFUNDABLE);
        }

        // Stripe 先、DB 後
        String refundId = stripePaymentProvider.createRefund(
                entity.getStripePaymentIntentId(), paymentId, refundedBy);

        entity.markAsRefunded(refundId);
        MemberPaymentEntity saved = memberPaymentRepository.save(entity);
        log.info("返金実行: id={}, refundId={}", paymentId, refundId);
        return enrichUserName(paymentMapper.toMemberPaymentResponse(saved));
    }

    /**
     * Stripe Checkout セッションを作成する。
     */
    @Transactional
    public CheckoutResponse createCheckout(Long paymentItemId, Long userId) {
        PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(paymentItemId);

        if (paymentItem.getStripePriceId() == null) {
            throw new BusinessException(PaymentErrorCode.STRIPE_PRICE_NOT_SET);
        }

        // DONATION 以外は重複チェック
        if (paymentItem.getType() != PaymentItemType.DONATION) {
            if (memberPaymentRepository.existsValidPaidPayment(userId, paymentItemId)) {
                throw new BusinessException(PaymentErrorCode.ALREADY_PAID);
            }
        }

        // Stripe Customer の取得または作成
        StripeCustomerEntity stripeCustomer = getOrCreateStripeCustomer(userId);

        // PENDING レコードを作成
        MemberPaymentEntity payment = MemberPaymentEntity.builder()
                .userId(userId)
                .paymentItemId(paymentItemId)
                .amountPaid(paymentItem.getAmount())
                .currency(paymentItem.getCurrency())
                .paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.PENDING)
                .build();
        payment = memberPaymentRepository.save(payment);

        // Checkout Session を作成
        String successUrl = baseUrl + "/payment/complete?session_id={CHECKOUT_SESSION_ID}";
        String cancelUrl = baseUrl + "/payment/cancelled";

        StripePaymentProvider.CheckoutSessionInfo sessionInfo =
                stripePaymentProvider.createCheckoutSession(
                        paymentItem.getStripePriceId(),
                        stripeCustomer.getStripeCustomerId(),
                        payment.getId(),
                        successUrl,
                        cancelUrl
                );

        payment.setStripeCheckoutSessionId(sessionInfo.sessionId());
        memberPaymentRepository.save(payment);

        log.info("Checkout セッション作成: paymentId={}, sessionId={}", payment.getId(), sessionInfo.sessionId());
        return new CheckoutResponse(sessionInfo.checkoutUrl(), sessionInfo.sessionId(), sessionInfo.expiresAt());
    }

    /**
     * F08.9 P1 Wave4 (T7): 会費を払い手分離＋Connect 即時 charge でチェックアウトする（設計書 02 §1.1）。
     *
     * <p><b>既存の素 Checkout（自社集金・{@link #createCheckout}）は壊さず、会費の新規決済を Connect 即時へ
     * 切り替える専用経路。</b> 受領者（チーム/組織）の Connect 口座へ destination charge し、手数料を
     * application_fee で控除する。払い手は受益者と別人でもよい（IDOR は権原検証で防ぐ）。</p>
     *
     * <p>フロー（02 §1.1）:</p>
     * <ol>
     *   <li><b>払い手の確定</b>: {@code payerUserId}（呼出側が {@code SecurityUtils.getCurrentUserId()} で解決）。
     *       後見切替（X-Proxy-For-User-Id）でも払い手はログインユーザーのまま（P1 では考慮不要）。</li>
     *   <li><b>権原検証</b>: {@link PaymentAuthorizationService#authorizePayment}（{@code manualRecordByAdmin=false}）。
     *       P1 では SELF のみ通過し、他は {@code MEMBERSHIP_PAYER_NOT_AUTHORIZED}（403）。</li>
     *   <li><b>重複チェック</b>: {@code existsValidPaidPayment(beneficiary, item)} 真なら
     *       {@code MEMBERSHIP_ALREADY_PAID}（409）。</li>
     *   <li><b>受領者 Connect 口座解決</b>: payment_item のスコープ（team/org）→ {@link ScopeKind} で口座を引き、
     *       READY（{@code payouts_enabled}）でなければ {@code ONBOARDING_NOT_READY}（409）。即時モードゆえ HELD にしない。</li>
     *   <li><b>払い手 Stripe Customer の get-or-create</b>。</li>
     *   <li><b>charge</b>: {@link ConnectChargeService#charge} で Destination PaymentIntent を作成し
     *       {@code clientSecret} を払い手本人へ返す。</li>
     *   <li><b>PENDING 起票</b>: {@code member_payments} を PENDING で起票し、払い手列・{@code escrow_transaction_id}
     *       を埋める（受益者＝{@code userId}）。CAPTURED→PAID 反映は escrow の {@code payment_intent.succeeded}
     *       webhook → {@code EscrowCapturedEvent} → {@link com.mannschaft.app.payment.escrow.MembershipPaymentCaptureListener}
     *       が行う。</li>
     * </ol>
     *
     * @param paymentItemId     支払い対象の会費項目
     * @param beneficiaryUserId 受益者（会費の対象者）
     * @param payerUserId       払い手（実際に支払うログインユーザー・呼出側で SecurityUtils 解決）
     * @param idempotencyKey    冪等性キー（Idempotency-Key ヘッダ起源・Stripe へ橋渡し）
     * @return clientSecret / memberPaymentId / escrowTransactionId
     */
    @Transactional
    public ConnectCheckoutResponse createConnectCheckout(Long paymentItemId, Long beneficiaryUserId,
                                                         Long payerUserId, String idempotencyKey) {
        PayerRelationship relationship = paymentAuthorizationService.authorizePayment(
                payerUserId, beneficiaryUserId, paymentItemId, false);
        return createApprovedConnectCheckout(paymentItemId, beneficiaryUserId, payerUserId, idempotencyKey, null, relationship);
    }

    @Transactional
    public ConnectCheckoutResponse createApprovedConnectCheckout(Long paymentItemId, Long beneficiaryUserId,
            Long payerUserId, String idempotencyKey,
            com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot snapshot, PayerRelationship relationship) {
        PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(paymentItemId);

        // 同じキーの完了後再送だけは既存結果を返す。新しいキーによる重複支払いは外部I/Oより前に拒否する。
        boolean idempotentReplay = connectChargeService.hasExistingIdempotencyKey(idempotencyKey);
        if (!idempotentReplay && paymentItem.getType() != PaymentItemType.DONATION
                && memberPaymentRepository.existsValidPaidPayment(beneficiaryUserId, paymentItemId)) {
            throw new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_ALREADY_PAID);
        }

        // 3. 受領者 Connect 口座をスコープから解決し READY を判定（即時モードゆえ非 READY は HELD にせず 409）。
        ConnectAccountEntity payee = resolvePayeeConnectAccount(paymentItem);
        if (!Boolean.TRUE.equals(payee.getPayoutsEnabled())) {
            log.warn("会費 Connect checkout 拒否（受領口座が未 READY）: itemId={}, payeeAccount={}, payoutsEnabled={}",
                    paymentItemId, payee.getStripeAccountId(), payee.getPayoutsEnabled());
            throw new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY);
        }

        // 4. 払い手の Stripe Customer を get-or-create（払い手＝決済者の Customer）。
        StripeCustomerEntity payerCustomer = getOrCreateStripeCustomer(payerUserId);

        // 5. 同じキーの再送は PAID 後も既存結果を返す。新しいキーだけ重複支払いを拒否する。
        long faceAmount = paymentItem.getAmount().longValueExact();
        MembershipChargeCommand chargeCommand = new MembershipChargeCommand(
                faceAmount,
                payee.getId(),
                payerCustomer.getStripeCustomerId(),
                payerUserId,
                paymentItemId,
                paymentItem.getOrganizationId(),
                idempotencyKey, null, null, false, beneficiaryUserId, java.util.Map.of(), snapshot);

        var replay = connectChargeService.findExistingMembershipCharge(chargeCommand);
        MembershipChargeResult chargeResult = replay.isPresent()
                ? replay.get()
                : connectChargeService.charge(chargeCommand);

        var existingPayment = memberPaymentRepository.findByEscrowTransactionId(chargeResult.escrowTransactionId());
        if (existingPayment.isPresent()) {
            MemberPaymentEntity existing = existingPayment.get();
            if (!existing.getUserId().equals(beneficiaryUserId)
                    || !existing.getPaymentItemId().equals(paymentItemId)
                    || !existing.getPayerUserId().equals(payerUserId)) {
                throw new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_IDEMPOTENCY_KEY_REUSED);
            }
            String clientSecret = chargeResult.clientSecret();
            if (clientSecret == null && chargeResult.paymentIntentId() != null) {
                clientSecret = stripePaymentProvider
                        .retrievePaymentIntentClientSecret(chargeResult.paymentIntentId()).clientSecret();
            }
            return new ConnectCheckoutResponse(clientSecret, existing.getId(), chargeResult.escrowTransactionId());
        }

        // 7. member_payments を PENDING で起票（払い手列・escrow_transaction_id を埋める。受益者＝userId）。
        MemberPaymentCheckoutRecord payment = new MemberPaymentCheckoutRecord(
                null, beneficiaryUserId, paymentItemId, paymentItem.getAmount(), paymentItem.getCurrency(),
                PaymentMethod.STRIPE, PaymentStatus.PENDING, payerUserId, relationship,
                chargeResult.escrowTransactionId());
        payment = memberPaymentCheckoutPersistenceService.persist(payment);
        if (!payment.userId().equals(beneficiaryUserId)
                || !payment.paymentItemId().equals(paymentItemId)
                || !payment.payerUserId().equals(payerUserId)) {
            throw new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_IDEMPOTENCY_KEY_REUSED);
        }

        log.info("会費 Connect checkout 起票（PENDING・PAID は webhook で反映）: paymentId={}, beneficiary={}, payer={}, "
                        + "relationship={}, escrowId={}",
                payment.id(), beneficiaryUserId, payerUserId, relationship, chargeResult.escrowTransactionId());
        return new ConnectCheckoutResponse(
                chargeResult.clientSecret(), payment.id(), chargeResult.escrowTransactionId());
    }

    public ConnectCheckoutStatusResponse getConnectCheckoutStatus(Long paymentItemId, Long memberPaymentId,
                                                                   Long currentUserId) {
        MemberPaymentEntity payment = memberPaymentRepository.findOneByIdAndPaymentItemId(memberPaymentId, paymentItemId)
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_CHECKOUT_NOT_FOUND));
        if (!currentUserId.equals(payment.getPayerUserId()) && !currentUserId.equals(payment.getUserId())) {
            throw new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_CHECKOUT_NOT_FOUND);
        }
        return new ConnectCheckoutStatusResponse(payment.getId(), payment.getStatus().name());
    }

    /**
     * F08.9 P5 第二波: 継続課金（subscribe）の初回単発 charge 由来の支払いを {@code member_payments} に
     * PENDING で起票する（設計書 02 §4.1・初回は P1 同型の単発 destination charge）。
     *
     * <p>{@link MembershipSubscriptionService#subscribe} が初回 charge（{@link ConnectChargeService#charge}）の後に呼ぶ。
     * P1 の {@link #createConnectCheckout} と同じ列（払い手分離・{@code escrow_transaction_id}）を埋めつつ、
     * 継続課金由来であることを示す {@code membership_subscription_id} を連結する。PENDING→PAID 反映は
     * 既存の escrow CAPTURED 連動（{@link #applyMembershipPaidByEscrow}）に相乗りする。</p>
     *
     * @param beneficiaryUserId      受益者（会費の対象者・{@code member_payments.user_id}）
     * @param paymentItemId          会費項目 ID
     * @param amount                 額面（起票額・P1 同型で payment_item の amount）
     * @param currency               通貨
     * @param payerUserId            払い手ユーザー ID
     * @param relationship           払い手・受益者の関係（権原評価結果）
     * @param escrowTransactionId    初回 charge で作成した escrow の ID
     * @param membershipSubscriptionId 親サブスクリプション ID（継続課金連結キー）
     * @return 起票した PENDING の {@code member_payments.id}
     */
    @Transactional
    public Long recordSubscriptionInitialChargePending(Long beneficiaryUserId, Long paymentItemId,
                                                        java.math.BigDecimal amount, String currency,
                                                        Long payerUserId, PayerRelationship relationship,
                                                        UUID escrowTransactionId, UUID membershipSubscriptionId) {
        MemberPaymentEntity payment = MemberPaymentEntity.builder()
                .userId(beneficiaryUserId)
                .paymentItemId(paymentItemId)
                .amountPaid(amount)
                .currency(currency)
                .paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.PENDING)
                .payerUserId(payerUserId)
                .payerRelationship(relationship)
                .escrowTransactionId(escrowTransactionId)
                .membershipSubscriptionId(membershipSubscriptionId)
                .build();
        payment = memberPaymentRepository.save(payment);
        log.info("継続課金 初回 charge 起票（PENDING・PAID は escrow webhook 連動）: paymentId={}, beneficiary={}, "
                        + "payer={}, escrowId={}, subscriptionId={}",
                payment.getId(), beneficiaryUserId, payerUserId, escrowTransactionId, membershipSubscriptionId);
        return payment.getId();
    }

    /**
     * F08.9 P1 Wave4 (T8): escrow が MEMBERSHIP を CAPTURED にしたとき、{@code member_payments} を
     * PENDING→PAID に反映する（設計書 02 §1.1 / §4.2）。
     *
     * <p>{@link com.mannschaft.app.payment.escrow.MembershipPaymentCaptureListener} が
     * {@code EscrowCapturedEvent}（BEFORE_COMMIT）を受けて呼ぶ。{@code escrow_transaction_id} で member_payment を
     * 突合し、PENDING のときのみ PAID 化して有効期間（type 別: ANNUAL_FEE+365 / MONTHLY_FEE+31 / ITEM・DONATION=null）
     * を設定する。</p>
     *
     * <p><b>冪等（二重反映防止）:</b> 対象が見つからない／既に PENDING でない（PAID 等）場合は no-op で正常終了する
     * （webhook 再送・同期確定の二経路で二度呼ばれても二重 PAID にしない）。escrow 側の CAPTURED 冪等
     * （行ロック＋status 再判定）と相まって二重課金・二重反映を防ぐ。</p>
     *
     * @param escrowTransactionId CAPTURED になった escrow の ID（member_payments との突合キー）
     * @return 本呼び出しで新規に PENDING→PAID にした member_payment が継続課金由来（{@code membership_subscription_id}
     *         連結）の場合はその継続課金 ID（呼び出し側＝リスナが PENDING→ACTIVE 化の起点に用いる・F08.9 P5 第三波）。
     *         会費外/未連結/既に PAID/後段状態/単発（subscription 連結なし）の場合は {@code null}。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID applyMembershipPaidByEscrow(UUID escrowTransactionId) {
        MemberPaymentEntity payment = memberPaymentRepository
                .findByEscrowTransactionIdForUpdate(escrowTransactionId)
                .orElse(null);
        if (payment == null) {
            // 会費以外の escrow（RECRUITMENT 等）や、Connect checkout を経由しない記録には member_payment が無い。no-op。
            log.info("会費 PAID 反映: escrow に対応する member_payment なし（会費外/未連結）。no-op: escrowId={}",
                    escrowTransactionId);
            return null;
        }
        if (payment.getStatus() != PaymentStatus.PAID
                && payment.getStatus() != PaymentStatus.PENDING) {
            // CANCELLED/REFUNDED 等の後段状態は触らない（症状を隠さず情報ログ）。
            log.info("会費 PAID 反映: member_payment が後段状態のため反映しない: paymentId={}, status={}",
                    payment.getId(), payment.getStatus());
            return null;
        }
        if (payment.getStatus() == PaymentStatus.PAID) {
            // 既に PAID（webhook 再送・同期確定の二経路）。冪等 no-op。PENDING→ACTIVE 化は subscription 側の冪等で防ぐため
            // ここで subscription ID を返さない（二重 ACTIVE トリガを避ける・既に活性化済みのはず）。
            log.info("会費 PAID 反映: 既に PAID（冪等 no-op）: paymentId={}, escrowId={}",
                    payment.getId(), escrowTransactionId);
            return null;
        }

        PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(payment.getPaymentItemId());
        LocalDate validFrom = LocalDate.now();
        LocalDate validUntil = calculateValidUntilWithItem(paymentItem, validFrom);
        payment.markAsPaidByEscrowCapture(validFrom, validUntil);
        memberPaymentRepository.save(payment);
        log.info("会費 PAID 反映完了（escrow CAPTURED 連動）: paymentId={}, escrowId={}, validUntil={}, subscriptionId={}",
                payment.getId(), escrowTransactionId, validUntil, payment.getMembershipSubscriptionId());
        // 継続課金の初回単発 charge 由来（membership_subscription_id 連結）なら、その ID を返して
        // 呼び出し側（MembershipPaymentCaptureListener）が PENDING→ACTIVE 化を起こす（案b の活性化点・F08.9 P5 第三波）。
        return payment.getMembershipSubscriptionId();
    }

    /**
     * 受益者が payment_item のスコープのメンバー（AC-6）であることを検証する。非所属は
     * {@link PaymentErrorCode#USER_NOT_MEMBER}（PAYMENT_027・403/404 系の WARN）を投げる（単一記録用・死にコード解消）。
     *
     * <p>判定は {@link PaymentBeneficiaryEligibilityGate#isBeneficiaryEligible} に委譲し、一括（skip）・購入（加入/決済）と
     * 検証ロジックを共通化する（CMP-261202-0850）。</p>
     */
    private void verifyBeneficiaryMembership(Long beneficiaryUserId, PaymentItemEntity paymentItem) {
        if (!paymentBeneficiaryEligibilityGate.isBeneficiaryEligible(
                beneficiaryUserId, paymentItem.getTeamId(), paymentItem.getOrganizationId())) {
            log.info("会費受益者がスコープ非所属（手動入金拒否）: userId={}, itemId={}",
                    beneficiaryUserId, paymentItem.getId());
            throw new BusinessException(PaymentErrorCode.USER_NOT_MEMBER);
        }
    }

    /**
     * payment_item のスコープ（team/org）から受領者の Connect 口座を解決する。
     *
     * <p>team_id 設定時は {@link ScopeKind#TEAM}、organization_id 設定時は {@link ScopeKind#ORG} で
     * {@link ConnectAccountRepository#findByScopeKindAndScopeIdAndDeletedAtIsNull} を引く。口座が無ければ
     * {@code ONBOARDING_NOT_READY}（受領者が口座未登録＝READY でない・409）。スコープ未設定の不整合データは
     * 解決不能のため同コードで拒否する（症状を隠さない）。</p>
     */
    private ConnectAccountEntity resolvePayeeConnectAccount(PaymentItemEntity paymentItem) {
        ScopeKind scopeKind;
        Long scopeId;
        if (paymentItem.getTeamId() != null) {
            scopeKind = ScopeKind.TEAM;
            scopeId = paymentItem.getTeamId();
        } else if (paymentItem.getOrganizationId() != null) {
            scopeKind = ScopeKind.ORG;
            scopeId = paymentItem.getOrganizationId();
        } else {
            log.warn("payment_item にスコープ（team/org）が無く Connect 口座を解決できません: itemId={}", paymentItem.getId());
            throw new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY);
        }
        return connectAccountRepository
                .findByScopeKindAndScopeIdAndDeletedAtIsNull(scopeKind, scopeId)
                .orElseThrow(() -> {
                    log.warn("受領者の Connect 口座が未登録（READY でない）: itemId={}, scope={}/{}",
                            paymentItem.getId(), scopeKind, scopeId);
                    return new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY);
                });
    }

    /**
     * ユーザーの Stripe Customer を取得、無ければ作成する（F08.9 P1 Wave4・払い手の Customer）。
     */
    private StripeCustomerEntity getOrCreateStripeCustomer(Long userId) {
        return stripeCustomerRepository.findByUserId(userId)
                .orElseGet(() -> {
                    String customerId = stripePaymentProvider.createCustomer("user@example.com", userId);
                    return stripeCustomerRepository.save(StripeCustomerEntity.builder()
                            .userId(userId)
                            .stripeCustomerId(customerId)
                            .build());
                });
    }

    /**
     * 未払いリマインドを送信する。
     */
    @Transactional
    public RemindResponse sendRemind(Long paymentItemId) {
        PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(paymentItemId);

        if (paymentItem.getType() == PaymentItemType.DONATION) {
            throw new BusinessException(PaymentErrorCode.DONATION_REMIND_NOT_ALLOWED);
        }

        // 未払いメンバーの取得。通知は業務TXに参加させず、commit 後に
        // PaymentRemindNotificationListener が受信者ごと独立トランザクションで配送する（#2990 L7）。
        List<Long> unpaidUserIds = memberPaymentRepository.findUnpaidUserIdsByPaymentItemId(paymentItemId);
        Long scopeId = paymentItem.getTeamId() != null
                ? paymentItem.getTeamId() : paymentItem.getOrganizationId();
        eventPublisher.publishEvent(new PaymentRemindNotificationEvent(
                paymentItemId, paymentItem.getTeamId(), scopeId, unpaidUserIds));
        log.info("リマインド送信: paymentItemId={}, notifiedCount={}", paymentItemId, unpaidUserIds.size());
        return new RemindResponse(unpaidUserIds.size(), paymentItem.getName());
    }

    /**
     * 支払い状況を CSV バイト列で取得する。
     */
    public byte[] exportPaymentsCsv(Long paymentItemId) {
        paymentItemService.findByIdOrThrow(paymentItemId);
        List<MemberPaymentEntity> payments = memberPaymentRepository.findByPaymentItemId(paymentItemId);

        // メンバー名をバッチ解決
        Set<Long> userIds = payments.stream()
                .map(MemberPaymentEntity::getUserId)
                .collect(Collectors.toSet());
        Map<Long, String> nameMap = nameResolverService.resolveUserDisplayNames(userIds);

        StringBuilder sb = new StringBuilder();
        // BOM 付き UTF-8
        sb.append('\uFEFF');
        sb.append("メンバーID,メンバー名,ステータス,支払い金額,通貨,支払い方法,支払い日時,有効期間開始,有効期間終了,備考\n");

        for (MemberPaymentEntity payment : payments) {
            sb.append(payment.getUserId()).append(',');
            sb.append(escapeCsv(nameMap.getOrDefault(payment.getUserId(), "不明"))).append(',');
            sb.append(payment.getStatus().name()).append(',');
            sb.append(payment.getAmountPaid()).append(',');
            sb.append(payment.getCurrency()).append(',');
            sb.append(payment.getPaymentMethod().name()).append(',');
            sb.append(payment.getPaidAt() != null ? payment.getPaidAt() : "").append(',');
            sb.append(payment.getValidFrom() != null ? payment.getValidFrom() : "").append(',');
            sb.append(payment.getValidUntil() != null ? payment.getValidUntil() : "").append(',');
            sb.append(payment.getNote() != null ? payment.getNote().replace(",", "，") : "");
            sb.append('\n');
        }

        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 自分の支払い記録をページング取得する。
     */
    public Page<MemberPaymentResponse> listMyPayments(Long userId, Pageable pageable) {
        Page<MemberPaymentEntity> page =
                memberPaymentRepository.findByUserIdOrderByPaidAtDescCreatedAtDesc(userId, pageable);
        Map<Long, String> nameMap = nameResolverService.resolveUserFullNames(
                page.getContent().stream().map(MemberPaymentEntity::getUserId).collect(Collectors.toSet()));
        return page.map(entity -> enrichUserName(paymentMapper.toMemberPaymentResponse(entity), nameMap));
    }

    /**
     * Stripe 手動再同期を実行する。
     */
    @Transactional
    public ReconcileResponse reconcile(Long paymentId) {
        MemberPaymentEntity entity = memberPaymentRepository.findById(paymentId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));

        // STRIPE（オンライン決済）以外は再同期不可（CASH/BANK_TRANSFER/MANUAL のオフライン記録は対象外）。
        if (entity.getPaymentMethod() != PaymentMethod.STRIPE) {
            throw new BusinessException(PaymentErrorCode.STRIPE_PAYMENT_ONLY);
        }

        String previousStatus = entity.getStatus().name();
        StripePaymentProvider.SessionStatusInfo statusInfo =
                stripePaymentProvider.retrieveSessionStatus(entity.getStripeCheckoutSessionId());

        boolean reconciled = false;
        if ("succeeded".equals(statusInfo.paymentIntentStatus())
                && entity.getStatus() == PaymentStatus.PENDING) {
            PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(entity.getPaymentItemId());
            LocalDate validFrom = LocalDate.now();
            LocalDate validUntil = calculateValidUntilWithItem(paymentItem, validFrom);
            entity.markAsPaid(statusInfo.paymentIntentId(), entity.getAmountPaid(),
                    validFrom, validUntil, null);
            reconciled = true;
        } else if ("expired".equals(statusInfo.paymentIntentStatus())
                && entity.getStatus() == PaymentStatus.PENDING) {
            entity.markAsCancelled();
            reconciled = true;
        }

        if (reconciled) {
            memberPaymentRepository.save(entity);
        }

        log.info("Stripe 再同期: paymentId={}, reconciled={}", paymentId, reconciled);
        return new ReconcileResponse(paymentId, previousStatus, entity.getStatus().name(),
                statusInfo.paymentIntentStatus(), reconciled);
    }

    /**
     * 単一レスポンスに会員実名（userName）を充填する。退会者は「不明なユーザー」。
     */
    private MemberPaymentResponse enrichUserName(MemberPaymentResponse response) {
        if (response == null) {
            return null;
        }
        return response.toBuilder()
                .userName(nameResolverService.resolveUserFullName(response.getUserId()))
                .build();
    }

    /**
     * バッチ解決済みの名前マップを使ってレスポンスに会員実名（userName）を充填する。
     */
    private MemberPaymentResponse enrichUserName(MemberPaymentResponse response, Map<Long, String> nameMap) {
        if (response == null) {
            return null;
        }
        return response.toBuilder()
                .userName(nameMap.getOrDefault(response.getUserId(), "不明なユーザー"))
                .build();
    }

    /**
     * CSV 出力用のエスケープ処理。カンマを全角カンマに置換する。
     */
    private String escapeCsv(String value) {
        if (value == null) {
            return "";
        }
        return value.replace(",", "，");
    }

    /**
     * 有効期限を計算する。
     *
     * <p>TERM 型の場合は {@code termEndsOn} を返す（単発 destination charge の有効期間は期別設定値）。
     * TERM 型で {@code termEndsOn} が設定されていない場合は null（通常はバリデーションで防ぐ）。</p>
     */
    private LocalDate calculateValidUntil(PaymentItemType type, LocalDate validFrom) {
        return switch (type) {
            case ANNUAL_FEE -> validFrom.plusDays(365);
            case MONTHLY_FEE -> validFrom.plusDays(31);
            case ITEM, DONATION -> null;
            case TERM -> null; // TERM は paymentItem.termEndsOn を使う（calculateValidUntilWithItem で解決）
        };
    }

    /**
     * 有効期限を PaymentItemEntity の情報を含めて計算する。TERM 型は {@code termEndsOn} を返す。
     */
    private LocalDate calculateValidUntilWithItem(PaymentItemEntity paymentItem, LocalDate validFrom) {
        if (paymentItem.getType() == PaymentItemType.TERM) {
            return paymentItem.getTermEndsOn(); // null の場合はバリデーションで防止済み
        }
        return calculateValidUntil(paymentItem.getType(), validFrom);
    }
}
