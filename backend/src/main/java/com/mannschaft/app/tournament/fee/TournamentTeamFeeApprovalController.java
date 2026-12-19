package com.mannschaft.app.tournament.fee;

import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** チーム代表が対象チームと Stripe の実額を本人確認する。 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/organizations/{orgId}/tournaments/{tournamentId}/fees/{feeId}/teams/{teamId}/checkout/approvals")
@RequiredArgsConstructor
public class TournamentTeamFeeApprovalController {
    private final TournamentTeamFeeApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;
    public record Request(UUID transactionId, WebAuthnReauthenticateCompleteRequest assertion, String code) { }
    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }
    @AuthorizedInService
    @PostMapping("/prepare")
    @Operation(operationId = "prepareTournamentTeamFeeApproval")
    public ResponseEntity<?> prepare(@PathVariable Long orgId, @PathVariable Long tournamentId,
            @PathVariable UUID feeId, @PathVariable Long teamId, HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvals.prepare(orgId, tournamentId, feeId, teamId, actor(request))));
    }
    @AuthorizedInService
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginTournamentTeamFeeApprovalPasskey")
    public ResponseEntity<?> begin(@PathVariable Long orgId, @PathVariable Long tournamentId,
            @PathVariable UUID feeId, @PathVariable Long teamId, @RequestBody Request body, HttpServletRequest request) {
        return ResponseEntity.ok(approvals.begin(orgId, tournamentId, feeId, teamId, actor(request), body.transactionId()));
    }
    @AuthorizedInService
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeTournamentTeamFeeApprovalPasskey")
    public ResponseEntity<?> complete(@PathVariable Long orgId, @PathVariable Long tournamentId,
            @PathVariable UUID feeId, @PathVariable Long teamId, @RequestBody Request body, HttpServletRequest request) {
        var actor = actor(request);
        if (body.assertion() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvals.complete(orgId, tournamentId, feeId, teamId, actor, body.transactionId(), body.assertion());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }
    @AuthorizedInService
    @PostMapping("/email/send")
    @Operation(operationId = "sendTournamentTeamFeeApprovalEmailCode")
    public ResponseEntity<?> send(@PathVariable Long orgId, @PathVariable Long tournamentId,
            @PathVariable UUID feeId, @PathVariable Long teamId, @RequestBody Request body, HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvals.sendEmail(orgId, tournamentId, feeId, teamId, actor(request), body.transactionId())));
    }
    @AuthorizedInService
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyTournamentTeamFeeApprovalEmailCode")
    public ResponseEntity<?> verify(@PathVariable Long orgId, @PathVariable Long tournamentId,
            @PathVariable UUID feeId, @PathVariable Long teamId, @RequestBody Request body, HttpServletRequest request) {
        var actor = actor(request);
        if (body.code() == null || body.code().isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvals.verifyEmail(orgId, tournamentId, feeId, teamId, actor, body.transactionId(), body.code());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }
}
