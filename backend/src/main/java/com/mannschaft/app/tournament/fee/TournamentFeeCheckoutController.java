package com.mannschaft.app.tournament.fee;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.tournament.fee.dto.MyTournamentFeesResponse;
import com.mannschaft.app.tournament.fee.dto.TournamentFeeCheckoutRequest;
import com.mannschaft.app.tournament.fee.dto.TournamentFeeCheckoutResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * 大会参加費 Connect 決済コントローラー（F08.7.1 Connect 決済連携）。
 *
 * <p>認証ユーザー個人の未払い参加費一覧と、Connect 決済チェックアウトの2エンドポイントを提供する。</p>
 *
 * <p>エンドポイント:</p>
 * <ul>
 *   <li>GET  /api/v1/tournament-fees/my           認証ユーザーの参加費一覧</li>
 *   <li>POST /api/v1/tournament-fees/{feeId}/checkout  Connect 決済チェックアウト</li>
 * </ul>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/tournament-fees")
@Tag(name = "大会参加費（個人）", description = "F08.7.1 Connect 決済 — 認証ユーザー個人の参加費支払い導線")
@RequiredArgsConstructor
public class TournamentFeeCheckoutController {

    private final TournamentFeePaymentService tournamentFeePaymentService;
    private final TournamentFeeApprovalService approvalService;
    private final PaymentApprovalRateLimit approvalRateLimit;

    public record ApprovalRequest(UUID transactionId, WebAuthnReauthenticateCompleteRequest assertion, String code) { }
    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        approvalRateLimit.check(request, actor);
        return actor;
    }

    @AuthorizedInService
    @PostMapping("/{feeId}/checkout/approvals/prepare")
    @Operation(operationId = "prepareTournamentMemberFeeApproval")
    public ResponseEntity<?> prepare(@PathVariable UUID feeId, HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvalService.prepare(feeId, actor(request))));
    }
    @AuthorizedInService
    @PostMapping("/{feeId}/checkout/approvals/passkey/begin")
    @Operation(operationId = "beginTournamentMemberFeeApprovalPasskey")
    public ResponseEntity<?> begin(@PathVariable UUID feeId, @RequestBody ApprovalRequest body, HttpServletRequest request) {
        return ResponseEntity.ok(approvalService.begin(feeId, actor(request), body.transactionId()));
    }
    @AuthorizedInService
    @PostMapping("/{feeId}/checkout/approvals/passkey/complete")
    @Operation(operationId = "completeTournamentMemberFeeApprovalPasskey")
    public ResponseEntity<?> complete(@PathVariable UUID feeId, @RequestBody ApprovalRequest body, HttpServletRequest request) {
        var actor = actor(request);
        if (body.assertion() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvalService.complete(feeId, actor, body.transactionId(), body.assertion());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }
    @AuthorizedInService
    @PostMapping("/{feeId}/checkout/approvals/email/send")
    @Operation(operationId = "sendTournamentMemberFeeApprovalEmailCode")
    public ResponseEntity<?> sendEmail(@PathVariable UUID feeId, @RequestBody ApprovalRequest body, HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvalService.sendEmail(feeId, actor(request), body.transactionId())));
    }
    @AuthorizedInService
    @PostMapping("/{feeId}/checkout/approvals/email/verify")
    @Operation(operationId = "verifyTournamentMemberFeeApprovalEmailCode")
    public ResponseEntity<?> verifyEmail(@PathVariable UUID feeId, @RequestBody ApprovalRequest body, HttpServletRequest request) {
        var actor = actor(request);
        if (body.code() == null || body.code().isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvalService.verifyEmail(feeId, actor, body.transactionId(), body.code());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }

    /**
     * 認証ユーザーが対象となっている大会参加費一覧を取得する。
     */
    @SelfScopedEndpoint("一覧のスコープは SecurityUtils.getCurrentUserId() で確定した認証主体の"
            + "所属組織／チームに限定される（TournamentFeePaymentService#getMyTournamentFees）")
    @GetMapping("/my")
    @Operation(summary = "自分の大会参加費一覧",
            description = "認証ユーザーが属する組織／チームを対象とした参加費を返す。支払い済みフラグ付き")
    public ResponseEntity<ApiResponse<MyTournamentFeesResponse>> getMyTournamentFees() {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(
                tournamentFeePaymentService.getMyTournamentFees(userId)));
    }

    /**
     * 大会参加費の Connect 決済チェックアウトを実行する。
     *
     * <p><b>認可根拠（{@link AuthorizedInService}）</b>:
     * {@code TournamentFeePaymentService#requireEligible} が {@code getMyTournamentFees} と
     * 同一基準（主催組織のアクティブメンバーであること、{@code SPECIFIC_TEAMS} の場合は対象チームの
     * アクティブメンバーであること）を fee 実体から検証し、対象外は不存在と同じ
     * {@code FEE_NOT_FOUND}（404）で存在を秘匿する。</p>
     */
    @AuthorizedInService
    @PostMapping("/{feeId}/checkout")
    @Operation(summary = "大会参加費 Connect 決済チェックアウト",
            description = "指定した参加費を Stripe Connect 経由で支払う。clientSecret を返すので Stripe.js で confirm する")
    public ResponseEntity<ApiResponse<TournamentFeeCheckoutResponse>> checkout(
            @PathVariable UUID feeId,
            @RequestBody(required = false) TournamentFeeCheckoutRequest request,
            HttpServletRequest servletRequest) {
        var actor = PaymentApprovalActor.require(servletRequest);
        UUID id = request == null ? null : request.approvalId();
        String key = request == null ? null : request.idempotencyKey();
        if (id == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        if (key == null || key.isBlank() || key.length() > 255) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key は必須です");
        }
        return ResponseEntity.ok(ApiResponse.of(approvalService.checkout(feeId, actor, id, key.trim())));
    }
}
