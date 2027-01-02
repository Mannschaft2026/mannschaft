package com.mannschaft.app.payment.controller;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.service.MemberPaymentBatchApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 表示対象の全明細と合計に対する一度の本人確認。 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me/payable-dues/batch/approvals")
@RequiredArgsConstructor
public class MemberPaymentBatchApprovalController {
    private final MemberPaymentBatchApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;

    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }
    @AuthorizedInService
    @PostMapping("/prepare")
    @Operation(operationId = "prepareMemberPaymentBatchApproval")
    public ResponseEntity<?> prepare(@Valid @RequestBody MemberPaymentBatchApprovalService.Request body,
                                     HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvals.prepare(body, actor(request))));
    }
    @AuthorizedInService
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginMemberPaymentBatchApprovalPasskey")
    public ResponseEntity<?> begin(@Valid @RequestBody MemberPaymentBatchApprovalService.Request body,
                                   HttpServletRequest request) {
        return ResponseEntity.ok(approvals.begin(body, actor(request)));
    }
    @AuthorizedInService
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeMemberPaymentBatchApprovalPasskey")
    public ResponseEntity<?> complete(@Valid @RequestBody MemberPaymentBatchApprovalService.Request body,
                                      HttpServletRequest request) {
        var actor = actor(request);
        if (body.assertion() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvals.complete(body, actor);
        return ResponseEntity.ok(ApiResponse.of("success"));
    }
    @AuthorizedInService
    @PostMapping("/email/send")
    @Operation(operationId = "sendMemberPaymentBatchApprovalEmailCode")
    public ResponseEntity<?> send(@Valid @RequestBody MemberPaymentBatchApprovalService.Request body,
                                   HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvals.sendEmail(body, actor(request))));
    }
    @AuthorizedInService
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyMemberPaymentBatchApprovalEmailCode")
    public ResponseEntity<?> verify(@Valid @RequestBody MemberPaymentBatchApprovalService.Request body,
                                    HttpServletRequest request) {
        var actor = actor(request);
        if (body.code() == null || body.code().isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvals.verifyEmail(body, actor);
        return ResponseEntity.ok(ApiResponse.of("success"));
    }
}
