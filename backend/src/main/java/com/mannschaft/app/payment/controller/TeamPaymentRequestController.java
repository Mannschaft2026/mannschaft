package com.mannschaft.app.payment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.RequestBody;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.common.TeamContentCapGuard;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.dto.PaymentRequestPayResponse;
import com.mannschaft.app.payment.dto.PaymentRequestResponse;
import com.mannschaft.app.payment.entity.PaymentRequestEntity;
import com.mannschaft.app.payment.service.PaymentRequestPayResult;
import com.mannschaft.app.payment.service.PaymentRequestPaymentCoordinator;
import com.mannschaft.app.payment.service.PaymentRequestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * F08.9 P7 第二波: チーム（請求先）視点の協会請求コントローラー（02_api §7）。
 *
 * <p>チーム ADMIN が受信した請求を一覧・詳細（初閲覧で VIEWED 遷移）・支払い（案3 立替課金）する。
 * 支払い開始の認可・IDOR は {@link PaymentRequestPaymentCoordinator} が短い DB transaction 内で検証する。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/payment-requests")
@Tag(name = "協会請求（チーム視点）", description = "F08.9 P7 受信した請求の一覧・詳細・支払い")
@RequiredArgsConstructor
public class TeamPaymentRequestController {

    private final PaymentRequestService paymentRequestService;
    private final PaymentRequestPaymentCoordinator paymentCoordinator;
    /** サービス内の管理者判定（user_roles のロールだけ）に親チーム上限を AND する（在籍なし・ロール残存の管理者を除く。F00 §20.4）。 */
    private final TeamContentCapGuard teamContentCapGuard;

    /**
     * チームが受信した請求一覧を取得する（新しい順）。
     */
    @GetMapping
    @Operation(summary = "受信した協会請求の一覧")
    public ResponseEntity<ApiResponse<List<PaymentRequestResponse>>> list(@PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        // 上限を越える者は、サービスが非管理者に返す拒否（PAYMENT_REQUEST_NOT_FOR_THIS_TEAM・403）と同一応答にする
        teamContentCapGuard.requireWithinCap(userId, teamId, MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
        List<PaymentRequestEntity> requests = paymentRequestService.findForTeam(teamId, userId);
        List<PaymentRequestResponse> content = requests.stream()
                .map(PaymentRequestResponse::from)
                .toList();
        return ResponseEntity.ok(ApiResponse.of(content));
    }

    /**
     * 受信した請求の詳細を取得する（初閲覧なら SENT → VIEWED に遷移・冪等）。
     */
    @GetMapping("/{id}")
    @Operation(summary = "受信した協会請求の詳細（初閲覧で VIEWED 遷移）")
    public ResponseEntity<ApiResponse<PaymentRequestResponse>> detail(
            @PathVariable Long teamId,
            @PathVariable UUID id) {
        Long userId = SecurityUtils.getCurrentUserId();
        // 存在・帰属の確認（不在 404／他チーム宛 403。読み取りのみ）→ 上限 → VIEWED への遷移（書き込み）の順。
        // 上限を存在確認より先に置くと、不在 ID の応答が公開範囲で変わるため
        paymentRequestService.requireRequestOfTeam(teamId, id);
        teamContentCapGuard.requireWithinCap(userId, teamId, MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
        PaymentRequestEntity request = paymentRequestService.viewByTeam(teamId, id, userId);
        return ResponseEntity.ok(ApiResponse.of(PaymentRequestResponse.from(request)));
    }

    /**
     * 請求の支払いを開始する（SENT/VIEWED/OVERDUE → PROCESSING）。
     *
     * <p>冪等性: {@code Idempotency-Key} は必須で、空白および 255 文字超を拒否する。成功 webhook だけが PAID を確定する。</p>
     */
    public record PayRequest(UUID approvalId) { }

    @PostMapping("/{id}/pay")
    @Operation(summary = "協会請求の支払い開始")
    @AuthorizedInService
    public ResponseEntity<ApiResponse<PaymentRequestPayResponse>> pay(
            @PathVariable Long teamId,
            @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String idempotencyKeyHeader,
            @RequestBody(required = false) PayRequest body, HttpServletRequest request) {
        if (idempotencyKeyHeader.isBlank() || idempotencyKeyHeader.length() > 255) {
            return ResponseEntity.badRequest().build();
        }
        var actor = PaymentApprovalActor.require(request);
        teamContentCapGuard.requireWithinCap(actor.userId(), teamId, MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
        PaymentRequestPayResult result = paymentCoordinator.pay(
                teamId, id, actor.userId(), actor.sessionHash(), idempotencyKeyHeader,
                body == null ? null : body.approvalId());
        return ResponseEntity.ok(ApiResponse.of(PaymentRequestPayResponse.from(result)));
    }
}
