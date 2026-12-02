package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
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
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 会費項目の購入・取得の入口（CMP-261202-0850 — 会費加入・単発決済の受益者スコープ所属チェック漏れ・P1）。
 *
 * <p>会費・支払い項目の購入は「項目のスコープ（TEAM / ORGANIZATION）に所属する受益者」に限る（fail-closed）。
 * 本クラスは対象 EP の入口で、<b>払い手の権原（{@link PaymentAuthorizationService#authorizePayment}）の後・
 * 課金/起票/二重判定の前</b>に受益者適格（{@link PaymentBeneficiaryEligibilityGate}）を課してから、
 * 既存の {@code @Transactional} サービスへ委譲する。</p>
 *
 * <h2>対象 EP と本クラスのメソッド</h2>
 * <ul>
 *   <li>{@code POST /payment-items/{id}/subscribe} → {@link #subscribe}</li>
 *   <li>{@code POST /payment-items/{id}/checkout} → {@link #createConnectCheckout}</li>
 *   <li>{@code POST /me/payable-dues/bulk-checkout} → {@link #bulkCheckout}（非適格の項目は skipped {@code NOT_AUTHORIZED}）</li>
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
 * 完全に一致する。払い手の権原欠落（403 {@code MEMBERSHIP_BILLING_001}）は据え置きで、所属判定より先に評価する
 * （先に所属を判定すると、任意のユーザー ID の所属有無を 403/404 の差で探れてしまう）。</p>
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

    /**
     * 支払い項目を ID で取得する（加入ページの表示用・Issue #2657）。
     *
     * <p>許可条件は、管理者（SYSTEM_ADMIN・当該スコープの ADMIN/DEPUTY_ADMIN）、または
     * 本人が受益者適格、あるいは承認済み保護者として子のいずれかが受益者適格（非所属の保護者が子のために開く）。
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

    /**
     * 複数の会費をまとめて決済起票する。受益者がスコープ非所属の項目は、委譲せず skipped
     * {@code NOT_AUTHORIZED} にする（結果はリクエストの項目順）。存在しない項目は従来どおり委譲先が
     * {@code ITEM_NOT_FOUND} を返す。各項目の払い手の権原・支払い済み・受領口座の判定は委譲先が行う。
     *
     * @see PayableDuesService#bulkCheckout
     */
    public BulkCheckoutResponse bulkCheckout(Long payerUserId, BulkCheckoutRequest request) {
        Long beneficiaryUserId = request.beneficiaryUserId();
        List<Long> itemIds = request.paymentItemIds();

        Set<Integer> ineligibleIndexes = new HashSet<>();
        List<Long> delegated = new ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) {
            Long itemId = itemIds.get(i);
            PaymentItemEntity item;
            try {
                item = paymentItemService.findByIdOrThrow(itemId);
            } catch (BusinessException e) {
                // 不在は委譲先が ITEM_NOT_FOUND として扱う（従来どおり）。
                delegated.add(itemId);
                continue;
            }
            if (eligibilityGate.isBeneficiaryEligible(beneficiaryUserId, item.getTeamId(), item.getOrganizationId())) {
                delegated.add(itemId);
            } else {
                log.info("まとめ払いスキップ（受益者がスコープ非所属）: payer={}, beneficiary={}, itemId={}",
                        payerUserId, beneficiaryUserId, itemId);
                ineligibleIndexes.add(i);
            }
        }

        Iterator<BulkCheckoutResultItem> delegatedResults = delegated.isEmpty()
                ? List.<BulkCheckoutResultItem>of().iterator()
                : payableDuesService.bulkCheckout(payerUserId, new BulkCheckoutRequest(beneficiaryUserId, delegated))
                        .results().iterator();

        List<BulkCheckoutResultItem> merged = new ArrayList<>(itemIds.size());
        for (int i = 0; i < itemIds.size(); i++) {
            merged.add(ineligibleIndexes.contains(i)
                    ? BulkCheckoutResultItem.skipped(itemIds.get(i), "NOT_AUTHORIZED")
                    : delegatedResults.next());
        }
        return new BulkCheckoutResponse(merged);
    }

    /**
     * 購入の前提検証: 項目の存在（不在は 404）→ 払い手の権原（無権原は 403）→ 受益者適格（非適格は 404）の順。
     * 委譲先のサービスも権原検証を再実行する（二重防御・権原はキャッシュしない）。
     */
    private void requirePurchasable(Long itemId, Long beneficiaryUserId, Long payerUserId) {
        PaymentItemEntity item = paymentItemService.findByIdOrThrow(itemId);
        paymentAuthorizationService.authorizePayment(payerUserId, beneficiaryUserId, itemId, false);
        eligibilityGate.requireBeneficiaryEligible(beneficiaryUserId, item.getTeamId(), item.getOrganizationId());
    }
}
