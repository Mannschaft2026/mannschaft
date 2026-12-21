package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.PaymentMapper;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.dto.BulkCheckoutResponse;
import com.mannschaft.app.payment.dto.BulkCheckoutResultItem;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.dto.MembershipSubscriptionResponse;
import com.mannschaft.app.payment.dto.PaymentItemResponse;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget.THREE;

/**
 * 会費項目の購入・取得の入口（CMP-261202-0850 — 会費加入・単発決済の受益者スコープ所属チェック漏れ・P1）。
 *
 * <p>会費・支払い項目の購入は「項目のスコープ（TEAM / ORGANIZATION）に所属する受益者」に限る（fail-closed）。
 * 本クラスは対象 EP の入口で、<b>払い手の権原（{@link PaymentAuthorizationService#authorizePayment}）→ 項目の存在 →
 * 受益者適格（{@link PaymentBeneficiaryEligibilityGate}）</b>の順に課してから（いずれも課金/起票/二重判定の前）、
 * 既存の {@code @Transactional} サービスへ委譲する。権原は項目を参照しない（{@code manualRecordByAdmin=false}）ため
 * 項目の存否に依存せず、403 から項目の存在を探れない。</p>
 *
 * <h2>対象 EP と本クラスのメソッド</h2>
 * <ul>
 *   <li>{@code POST /payment-items/{id}/subscribe} → {@link #subscribe}</li>
 *   <li>{@code POST /payment-items/{id}/checkout} → {@link #createConnectCheckout}</li>
 *   <li>{@code POST /me/payable-dues/bulk-checkout} → {@link #bulkCheckout}（権原欠落は全項目 skipped {@code NOT_AUTHORIZED}、不在・非適格は skipped {@code ITEM_NOT_FOUND}）</li>
 *   <li>{@code GET /payment-items/{id}} → {@link #getPaymentItem}（越境は 404 に畳む）</li>
 * </ul>
 *
 * <h2>対象外（意図的）</h2>
 * <p>旧 {@code createCheckout}（大会費・代表者ゲート）、協会請求の pay、ペイウォール gate-check、
 * 大会参加費の {@code TournamentFeePaymentService#checkoutFee}（主催組織の会員判定を自前で行う）は本クラスを通さない。
 * {@code createConnectCheckout} 自体へは所属判定を入れていない（大会参加費が同メソッドを再利用するため）。</p>
 *
 * <h2>{@code @Transactional} を付けない理由</h2>
 * <p>認可（所属判定・{@link ScopeConcealingAccessGate}）は {@code @Transactional} の外で評価し、課金・起票を行う
 * サービスの入口が他ドメインの Repository へ推移的に届かないようにする（D-3T・ShiftSlotFacade と同じ W6a の方針）。
 * 委譲先のサービスは自前でトランザクションを張る。</p>
 *
 * <h2>エラー契約（docs/security/01_authorization_baseline.md §3.3.2）</h2>
 * <p>受益者非適格・項目不在はいずれも 404 {@code PAYMENT_ITEM_NOT_FOUND}（PAYMENT_001）で、status・code・message が
 * 完全に一致する。払い手の権原欠落（403 {@code MEMBERSHIP_BILLING_001}）は据え置きで、<b>項目の存在確認よりも先</b>に評価する
 * （項目を先に引くと、権原のない者が 404/403 の差で項目の存在を探れる。所属判定を先に置くと任意のユーザー ID の
 * 所属有無も探れる）。権原欠落は項目の存否・所属によらず同一の 403 になる。</p>
 *
 * <h2>項目の二重取得について</h2>
 * <p>本クラスで項目を引いたあと、委譲先のサービスも項目を引き直す。Entity はサービス API の境界（D-1）を越えて
 * 渡せず、委譲先は自前のトランザクションで取得する必要があるため解消しない（読み取り 1 回の重複）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentItemAccessFacade {

    private final PaymentItemService paymentItemService;
    private final PaymentAuthorizationService paymentAuthorizationService;
    private final PaymentBeneficiaryEligibilityGate eligibilityGate;
    private final ScopeConcealingAccessGate scopeConcealingAccessGate;
    private final MemberPaymentService memberPaymentService;
    private final MembershipSubscriptionService membershipSubscriptionService;
    private final PayableDuesService payableDuesService;
    private final PaymentMapper paymentMapper;
    private final UserOperationGuard activeUsers;

    /**
     * 支払い項目を ID で取得する（加入ページの表示用・Issue #2657）。
     *
     * <p>許可条件は、管理者（SYSTEM_ADMIN・当該スコープの ADMIN/DEPUTY_ADMIN）、または
     * 本人が受益者適格、あるいは承認済み保護者として子のいずれかが受益者適格（非所属の保護者が子のために開く）。
     * 管理者は閲覧できるが、自分が当該スコープの所属者でなければ<b>購入はできない</b>（購入は受益者適格が要件）。
     * それ以外（非所属・他テナント・純 SUPPORTER で会員のみ ON・退会済み）は、項目の不在と完全に同一の
     * 404 {@code PAYMENT_001} に畳む。GET の可否が「加入の資格」と一致するため、加入ページは開けた時点で加入できる。</p>
     *
     * @param itemId 支払い項目 ID
     * @param userId 閲覧者ユーザー ID（{@code SecurityUtils.getCurrentUserId()}）
     * @return 支払い項目レスポンス（TERM 型は {@code term} に有効期間を含む）
     */
    public PaymentItemResponse getPaymentItem(Long itemId, Long userId) {
        PaymentItemEntity item = paymentItemService.findByIdOrThrow(itemId);
        Long teamId = item.getTeamId();
        Long organizationId = item.getOrganizationId();
        if (teamId == null && organizationId == null) {
            // スコープ未設定の不整合データは判定不能。fail-closed（不在と同一の 404）。
            log.warn("payment_item にスコープ（team/org）が設定されていません: itemId={}", itemId);
            throw new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);
        }
        Long scopeId = teamId != null ? teamId : organizationId;
        String scopeType = teamId != null ? "TEAM" : "ORGANIZATION";
        // 不在と同一コードに畳む: 越境・所属者の権限不足のどちらも PAYMENT_001（403 にしない）。
        scopeConcealingAccessGate.requireOrConceal(
                userId, scopeId, scopeType,
                () -> eligibilityGate.canViewAsBeneficiaryOrGuardian(userId, teamId, organizationId),
                PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND, PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);
        return paymentMapper.toPaymentItemResponse(item);
    }

    /**
     * 会費を Connect 即時決済でチェックアウトする（払い手の権原 → 受益者適格 → 起票）。
     *
     * @see MemberPaymentService#createConnectCheckout
     */
    public ConnectCheckoutResponse createConnectCheckout(Long itemId, Long beneficiaryUserId,
                                                         Long payerUserId, String idempotencyKey) {
        requirePurchasable(itemId, beneficiaryUserId, payerUserId);
        return memberPaymentService.createConnectCheckout(itemId, beneficiaryUserId, payerUserId, idempotencyKey);
    }

    /** 継続加入の確認画面と実行で同じ購入権原を再評価する。 */
    public void requireSubscriptionPurchase(Long itemId, Long payerUserId, Long beneficiaryUserId) {
        requirePurchasable(itemId, beneficiaryUserId, payerUserId);
    }

    public ConnectCheckoutResponse createApprovedConnectCheckout(Long itemId, Long beneficiaryUserId,
            Long payerUserId, String idempotencyKey,
            com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot snapshot) {
        requirePurchasable(itemId, beneficiaryUserId, payerUserId);
        var relationship = paymentAuthorizationService.authorizePayment(payerUserId, beneficiaryUserId, itemId, false);
        return memberPaymentService.createApprovedConnectCheckout(itemId, beneficiaryUserId, payerUserId,
                idempotencyKey, snapshot, relationship);
    }

    /**
     * 継続課金に加入する（払い手の権原 → 受益者適格 → 加入）。
     *
     * @see MembershipSubscriptionService#subscribe
     */
    public MembershipSubscriptionResponse subscribe(Long itemId, Long payerUserId, Long beneficiaryUserId,
                                                    Short billingAnchorDay, String idempotencyKey) {
        requirePurchasable(itemId, beneficiaryUserId, payerUserId);
        return MembershipSubscriptionResponse.from(membershipSubscriptionService.subscribe(
                itemId, payerUserId, beneficiaryUserId, billingAnchorDay, idempotencyKey));
    }

    /** 検証済みの加入意図を現役ユーザーの保護下で確定する。 */
    MembershipSubscriptionResponse subscribeApproved(MembershipInitialQuoteService.Quote quote, UUID attemptId) {
        if (quote.payerId() == null || quote.beneficiaryId() == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        // auth、加入決済、初回 escrow の独立 INSERT で最大三接続。
        return withActiveParticipants(List.of(quote.payerId(), quote.beneficiaryId()), () ->
                MembershipSubscriptionResponse.from(membershipSubscriptionService.subscribeApproved(quote, attemptId)));
    }

    /**
     * 継続課金のスキップを解除して再開する（CMP-261203-1520）。
     *
     * <p>再開は、受益者が今もスコープの適格者で、契約が ACTIVE かつ期末解約の予約がないときだけ行える。
     * 判定順（後段が前段の拒否を追い越さない）:</p>
     * <ol>
     *   <li>契約の存在と所有権＝払い手本人／受益者の後見保護者（払い手でない受益者本人は不可）。不在・無権原は
     *       どちらも 404 {@code SUBSCRIPTION_NOT_FOUND}（status・code・message が完全一致・CMP-261203-2305）</li>
     *   <li>項目の存在＋受益者適格（404 {@code PAYMENT_001}。不在・非適格は status・code・message が完全一致）</li>
     *   <li>ACTIVE 以外（409 {@code SUBSCRIPTION_NOT_ACTIVE}）</li>
     *   <li>期末解約の予約中（409 {@code SUBSCRIPTION_ENDING_AT_PERIOD_END}・スキップ中でも全件拒否）</li>
     *   <li>利用者の期末解約を処理中（意図が残存・409 {@code SUBSCRIPTION_CANCEL_IN_PROGRESS}。委譲先の
     *       {@link MembershipSubscriptionService#resume} が判定する・CMP-261203-2043）</li>
     * </ol>
     * <p>解約（DELETE）と日次バッチ・退会処理の経路には適格判定を入れない（子の退会後も保護者が解約できる必要がある）。
     * 委譲先の {@link MembershipSubscriptionService#resume} も ACTIVE・予約中を再検査して二重に守る。</p>
     *
     * @see MembershipSubscriptionService#resume
     */
    public MembershipSubscriptionService.OwnedSubscriptionView requireResumeAllowed(java.util.UUID subscriptionId, Long actorUserId) {
        MembershipSubscriptionService.OwnedSubscriptionView subscription =
                membershipSubscriptionService.findOwnedOrThrow(subscriptionId, actorUserId);
        PaymentItemEntity item = paymentItemService.findByIdOrThrow(subscription.paymentItemId());
        eligibilityGate.requireBeneficiaryEligible(
                subscription.beneficiaryUserId(), item.getTeamId(), item.getOrganizationId());
        if (subscription.status() != com.mannschaft.app.payment.MembershipSubscriptionStatus.ACTIVE) {
            throw new BusinessException(com.mannschaft.app.payment.MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
        }
        if (subscription.cancelAtPeriodEnd()) {
            throw MembershipSubscriptionService.endingAtPeriodEnd(subscription.currentPeriodEnd());
        }
        return subscription;
    }

    public MembershipSubscriptionService.ResumeTerms readResumeTerms(java.util.UUID subscriptionId, Long actorUserId) {
        requireResumeAllowed(subscriptionId, actorUserId);
        return membershipSubscriptionService.readResumeTerms(subscriptionId, actorUserId);
    }

    public MembershipSubscriptionResponse resumeReplay(java.util.UUID subscriptionId, Long actorUserId) {
        requireResumeAllowed(subscriptionId, actorUserId);
        return MembershipSubscriptionResponse.from(membershipSubscriptionService.findResumeReplay(subscriptionId, actorUserId));
    }

    public MembershipSubscriptionResponse resumeApproved(java.util.UUID subscriptionId, Long actorUserId,
            MembershipSubscriptionService.ResumeTerms expected, String idempotencyKey) {
        var subscription = requireResumeAllowed(subscriptionId, actorUserId);
        if (actorUserId == null || expected.payerId() == null || expected.beneficiaryId() == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        if (!Objects.equals(subscription.payerUserId(), expected.payerId())
                || !Objects.equals(subscription.beneficiaryUserId(), expected.beneficiaryId())) {
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);
        }
        // auth、項目の排他、短い契約トランザクションで最大三接続。
        return withActiveParticipants(List.of(actorUserId, subscription.payerUserId(), subscription.beneficiaryUserId()),
                () -> MembershipSubscriptionResponse.from(membershipSubscriptionService.resumeApproved(
                        subscriptionId, actorUserId, expected, idempotencyKey)));
    }

    private <T> T withActiveParticipants(List<Long> userIds, Supplier<T> operation) {
        try {
            return activeUsers.withActiveUsers(userIds, THREE, operation);
        } catch (BusinessException e) {
            if (e.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            throw e;
        }
    }

    public MembershipSubscriptionResponse resume(java.util.UUID subscriptionId, Long actorUserId) {
        requireResumeAllowed(subscriptionId, actorUserId);
        return MembershipSubscriptionResponse.from(membershipSubscriptionService.resume(subscriptionId, actorUserId));
    }


    /**
     * 複数の会費をまとめて決済起票する（結果はリクエストの項目順）。
     *
     * <ul>
     *   <li>払い手の権原（受益者に対するもの・項目に依存しない）が無ければ、項目の存否を問わず<b>全項目</b>
     *       skipped {@code NOT_AUTHORIZED}。</li>
     *   <li>権原が成立した上で、項目が不在、または受益者がスコープ非所属の項目は、委譲せず skipped
     *       {@code ITEM_NOT_FOUND}（<b>不在と非適格は同一</b>・項目の存在オラクルを作らない）。</li>
     *   <li>適格な項目だけを委譲先へ渡し、返却は {@code paymentItemId} をキーに元の順へ対応づける
     *       （件数・順序の一致に依存しない）。同じ項目 ID の重複指定は 1 回だけ委譲し、同じ結果を返す。</li>
     * </ul>
     *
     * @see PayableDuesService#bulkCheckout
     */
    public BulkCheckoutResponse bulkCheckout(Long payerUserId, BulkCheckoutRequest request) {
        Long beneficiaryUserId = request.beneficiaryUserId();
        List<Long> itemIds = request.paymentItemIds();

        try {
            // 権原は項目を参照しない（manualRecordByAdmin=false）。項目 ID は呼び出し規約上の引数にすぎない。
            paymentAuthorizationService.authorizePayment(payerUserId, beneficiaryUserId, itemIds.get(0), false);
        } catch (BusinessException e) {
            log.info("まとめ払い拒否（払い手の権原なし）: payer={}, beneficiary={}", payerUserId, beneficiaryUserId);
            return new BulkCheckoutResponse(itemIds.stream()
                    .map(id -> BulkCheckoutResultItem.skipped(id, "NOT_AUTHORIZED"))
                    .toList());
        }

        Set<Long> delegated = new LinkedHashSet<>();
        Set<Long> notFound = new HashSet<>();
        for (Long itemId : itemIds) {
            if (delegated.contains(itemId) || notFound.contains(itemId)) {
                continue;
            }
            PaymentItemEntity item;
            try {
                item = paymentItemService.findByIdOrThrow(itemId);
            } catch (BusinessException e) {
                notFound.add(itemId);
                continue;
            }
            if (eligibilityGate.isBeneficiaryEligible(beneficiaryUserId, item.getTeamId(), item.getOrganizationId())) {
                delegated.add(itemId);
            } else {
                log.info("まとめ払いスキップ（受益者がスコープ非所属）: payer={}, beneficiary={}, itemId={}",
                        payerUserId, beneficiaryUserId, itemId);
                notFound.add(itemId);
            }
        }

        Map<Long, BulkCheckoutResultItem> delegatedResults = new HashMap<>();
        if (!delegated.isEmpty()) {
            payableDuesService.bulkCheckout(payerUserId,
                            new BulkCheckoutRequest(beneficiaryUserId, new ArrayList<>(delegated)))
                    .results()
                    .forEach(r -> delegatedResults.put(r.paymentItemId(), r));
        }

        List<BulkCheckoutResultItem> merged = new ArrayList<>(itemIds.size());
        for (Long itemId : itemIds) {
            BulkCheckoutResultItem result = notFound.contains(itemId)
                    ? BulkCheckoutResultItem.skipped(itemId, "ITEM_NOT_FOUND")
                    : delegatedResults.get(itemId);
            // 委譲先が結果を返さなかった項目は握りつぶさず ERROR として可視化する。
            merged.add(result != null ? result : BulkCheckoutResultItem.skipped(itemId, "ERROR"));
        }
        return new BulkCheckoutResponse(merged);
    }

    /**
     * 購入の前提検証: 払い手の権原（無権原は 403）→ 項目の存在（不在は 404）→ 受益者適格（非適格は 404）の順。
     * 権原は項目を参照しないため、403 は項目の存否に依存しない。委譲先のサービスも権原検証を再実行する
     * （二重防御・権原はキャッシュしない）。
     */
    public void requirePurchasable(Long itemId, Long beneficiaryUserId, Long payerUserId) {
        paymentAuthorizationService.authorizePayment(payerUserId, beneficiaryUserId, itemId, false);
        PaymentItemEntity item = paymentItemService.findByIdOrThrow(itemId);
        eligibilityGate.requireBeneficiaryEligible(beneficiaryUserId, item.getTeamId(), item.getOrganizationId());
    }
}
