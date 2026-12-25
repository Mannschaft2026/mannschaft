package com.mannschaft.app.payment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.payment.service.MembershipInitialApprovalService;
import com.mannschaft.app.payment.service.MembershipResumeApprovalService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.payment.dto.MembershipSubscriptionListItemResponse;
import com.mannschaft.app.payment.dto.MembershipSubscriptionResponse;
import com.mannschaft.app.payment.dto.SubscribeRequest;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import com.mannschaft.app.payment.service.MembershipUserCancelService;
import com.mannschaft.app.payment.service.PaymentItemAccessFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * F08.9 P5 第二波: 継続課金コントローラー（subscribe / cancel・設計書 02 §4.1）。
 *
 * <p>払い手は常に {@code SecurityUtils.getCurrentUserId()}（ログインユーザー本人）で解決する。受益者への権原は
 * サービス層 {@code PaymentAuthorizationService} が最終防衛する（二重防御）。</p>
 *
 * <h3>エンドポイント（2本）</h3>
 * <ul>
 *   <li>{@code POST /api/v1/payment-items/{itemId}/subscribe} — 継続課金 加入（案b・初回単発 charge＋次サイクル Subscription）。</li>
 *   <li>{@code DELETE /api/v1/membership-subscriptions/{id}} — 期末解約（cancel_at_period_end=true）。</li>
 * </ul>
 *
 * <h3>@WebMvcTest 非互換の回避</h3>
 * 契約テストは {@code MockMvcBuilders.standaloneSetup} + {@code MockitoExtension} で構成し Spring Security を回避する
 * （#1266 前科・P1 Wave5 と同流儀）。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@Tag(name = "継続課金", description = "F08.9 P5 継続課金 加入/期末解約")
@RequiredArgsConstructor
public class MembershipSubscriptionController {

    private final MembershipSubscriptionService membershipSubscriptionService;
    /** CMP-261203-2043: 期末解約（意図先行の 3 段）のオーケストレータ。 */
    private final MembershipUserCancelService membershipUserCancelService;
    private final PaymentItemAccessFacade paymentItemAccessFacade;
    private MembershipInitialApprovalService membershipInitialApprovalService;
    private MembershipResumeApprovalService membershipResumeApprovalService;
    @Autowired
    void setMembershipInitialApprovalService(MembershipInitialApprovalService service) {
        this.membershipInitialApprovalService = service;
    }
    @Autowired
    void setMembershipResumeApprovalService(MembershipResumeApprovalService service) {
        this.membershipResumeApprovalService = service;
    }
    public record ResumeApprovalRequest(UUID transactionId) { }


    /**
     * 継続課金に加入する（案b・初回単発 charge＋次サイクル Subscription・設計書 02 §4.1）。
     *
     * <p>冪等性：{@code Idempotency-Key} ヘッダ > ボディ {@code idempotencyKey} > 自動生成（UUID）。</p>
     *
     * <p><b>認可の所在（2 段・CMP-261202-0850）</b>: 払い手は {@code SecurityUtils.getCurrentUserId()} 固定。
     * ① ボディの {@code beneficiaryUserId} に対する払い手の権原は {@code PaymentItemAccessFacade.subscribe} と
     * 委譲先の {@code MembershipSubscriptionService.subscribe} が
     * {@code PaymentAuthorizationService.authorizePayment} で毎回実行時評価する。
     * SELF / 承認済み保護者 / 有効な代理払い grant のいずれも成立しなければ
     * {@code MEMBERSHIP_PAYER_NOT_AUTHORIZED}（403）。② 権原の成立後、受益者が<b>項目のスコープに所属している</b>こと
     * （{@code PaymentBeneficiaryEligibilityGate}）を検証し、非所属・他テナント・純 SUPPORTER（会員のみ ON）・退会済みは
     * 不在と同一の 404 {@code PAYMENT_001}。<b>①②とも二重加入判定・初回 charge・Stripe Subscription 作成・DB 起票の
     * すべてより前に位置する</b>ため、拒否された要求では課金も起票も一切発生しない。</p>
     *
     * @param itemId               継続課金項目 ID（{@code is_recurring=true}）
     * @param idempotencyKeyHeader {@code Idempotency-Key} ヘッダ（省略可）
     * @param request              受益者 ID・決済日・冪等キー
     * @return 201 Created + {@link MembershipSubscriptionResponse}（PENDING）
     */
    @AuthorizedInService
    @PostMapping("/api/v1/payment-items/{itemId}/subscribe")
    @Operation(summary = "継続課金 加入（F08.9 P5・案b）")
    public ResponseEntity<ApiResponse<MembershipSubscriptionResponse>> subscribe(
            @PathVariable Long itemId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @Valid @RequestBody SubscribeRequest request, HttpServletRequest httpRequest) {

        var actor = PaymentApprovalActor.require(httpRequest);
        if (request.getTransactionId() == null) {
            paymentItemAccessFacade.requireSubscriptionPurchase(itemId, actor.userId(), request.getBeneficiaryUserId());
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        MembershipSubscriptionResponse response = membershipInitialApprovalService.execute(
                itemId, request.getBeneficiaryUserId(), request.getBillingAnchorDay(), actor, request.getTransactionId());

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 継続課金を期末解約予約する（{@code cancel_at_period_end=true}・設計書 02 §4.1）。
     *
     * <p><b>認可の所在</b>: {@code MembershipUserCancelService.cancel}
     * が {@code MembershipSubscriptionService.isPayerOrGuardian} で「払い手本人 または 受益者の後見保護者」を検証する
     * （払い手でない受益者本人は不可・CMP-261203-2305）。無権原と不存在はどちらも {@code SUBSCRIPTION_NOT_FOUND}（404）で、
     * status・code・message が完全一致する（存在オラクルを作らない）。検証は解約の意図の記録・Stripe への解約予約・
     * DB 更新より<b>前</b>に位置する。</p>
     *
     * <p>CMP-261203-2043: 意図を先に記録（tx1）→ Stripe（冪等キー {@code sub-cancel-{意図}}）→ 確定（tx2）の順。
     * tx2 が失敗したら 5xx を返し、意図を残す（再試行・updated webhook・日次整合が収束させる）。</p>
     *
     * <p>応答に期末日（{@code currentPeriodEnd}）を含め UI に「○月○日まで利用可」を明示する。</p>
     *
     * @param id 継続課金 ID
     * @return 200 OK + {@link MembershipSubscriptionResponse}（cancelAtPeriodEnd=true・currentPeriodEnd に期末日）
     */
    @AuthorizedInService
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "既存継続課金の解約をGate状態にかかわらず受け付けるため")
    @DeleteMapping("/api/v1/membership-subscriptions/{id}")
    @Operation(summary = "継続課金 期末解約（F08.9 P5）")
    public ResponseEntity<ApiResponse<MembershipSubscriptionResponse>> cancel(@PathVariable UUID id) {
        Long actorUserId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(membershipUserCancelService.cancel(id, actorUserId)));
    }

    /**
     * 継続課金を今月スキップする（{@code pause_collection・behavior=void}・設計書 02 §4.3）。
     *
     * <p><b>認可の所在</b>: {@code MembershipSubscriptionService.skip}
     * が {@code isOwnerOrGuardian} で払い手本人／受益者の後見保護者を検証し（払い手でない受益者本人は不可）、
     * 無権原・不存在はどちらも不在と完全一致の 404（{@code SUBSCRIPTION_NOT_FOUND}）。検証は Stripe の集金停止・
     * DB 更新より<b>前</b>に位置する。</p>
     *
     * <p>スキップ月は invoice が void になり {@code valid_until} は延びない（ペイウォール無改修で整合）。</p>
     *
     * @param id 継続課金 ID
     * @return 200 OK + {@link MembershipSubscriptionResponse}（skipUntil に再開予定日）
     */
    @AuthorizedInService
    @PostMapping("/api/v1/membership-subscriptions/{id}/skip")
    @Operation(summary = "継続課金 今月スキップ（F08.9 P5 第四波）")
    public ResponseEntity<ApiResponse<MembershipSubscriptionResponse>> skip(@PathVariable UUID id) {
        Long actorUserId = SecurityUtils.getCurrentUserId();
        MembershipSubscriptionEntity subscription = membershipSubscriptionService.skip(id, actorUserId);
        return ResponseEntity.ok(ApiResponse.of(MembershipSubscriptionResponse.from(subscription)));
    }

    /**
     * 継続課金のスキップを解除して再開する（設計書 02 §4.3）。
     *
     * <p><b>認可の所在</b>: {@code MembershipSubscriptionService.resume}
     * （入口は {@code PaymentItemAccessFacade.resume} の {@code findOwnedOrThrow}）が {@code isOwnerOrGuardian} で
     * 払い手本人／受益者の後見保護者を検証し（払い手でない受益者本人は不可）、無権原・不存在はどちらも不在と完全一致の
     * 404（{@code SUBSCRIPTION_NOT_FOUND}）。検証は Stripe の集金再開・DB 更新より<b>前</b>に位置する。</p>
     *
     * <p>スキップ未適用の場合は 409（MEMBERSHIP_BILLING_022）。</p>
     *
     * @param id 継続課金 ID
     * @return 200 OK + {@link MembershipSubscriptionResponse}（skipUntil=null）
     */
    @AuthorizedInService
    @PostMapping("/api/v1/membership-subscriptions/{id}/resume")
    @Operation(summary = "継続課金 スキップ解除・再開（F08.9 P5 第四波）")
    public ResponseEntity<ApiResponse<MembershipSubscriptionResponse>> resume(
            @PathVariable UUID id, @RequestBody(required = false) ResumeApprovalRequest body,
            HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        // 承認の状態を返す前に、不在と無権原を同じ 404 に揃える。
        membershipSubscriptionService.findOwnedOrThrow(id, actor.userId());
        if (body == null || body.transactionId() == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        return ResponseEntity.ok(ApiResponse.of(membershipResumeApprovalService.execute(id, actor, body.transactionId())));
    }

    /**
     * 自分（払い手）の継続課金一覧を取得する（設計書 02 §4.1）。
     *
     * <p>認証ユーザーが払い手の全サブスクを返す。会費項目名・受益者表示名を名前解決済みで返す。</p>
     *
     * <p><b>自己スコープ</b>: 検索条件は
     * {@code findByPayerUserIdAndDeletedAtIsNullOrderByCreatedAtDesc(認証主体の userId)} のみで、
     * エンドポイントは引数を一切取らない。名前解決は引き当て済みの自分のサブスクに対してのみ行う。</p>
     *
     * @return 200 OK + 継続課金一覧（作成日時降順）
     */
    @SelfScopedEndpoint("検索条件が findByPayerUserIdAndDeletedAtIsNullOrderByCreatedAtDesc(認証主体の userId) のみ"
            + "（MembershipSubscriptionService#findForPayerWithNames・エンドポイントは引数を取らない）")
    @GetMapping("/api/v1/me/membership-subscriptions")
    @Operation(summary = "自分の継続課金一覧（F08.9 P5 第四波）")
    public ResponseEntity<ApiResponse<List<MembershipSubscriptionListItemResponse>>> listMySubscriptions() {
        Long payerUserId = SecurityUtils.getCurrentUserId();
        List<MembershipSubscriptionListItemResponse> list =
                membershipSubscriptionService.findForPayerWithNames(payerUserId);
        return ResponseEntity.ok(ApiResponse.of(list));
    }
}
