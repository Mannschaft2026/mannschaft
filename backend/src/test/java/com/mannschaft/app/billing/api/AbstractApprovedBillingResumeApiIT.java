package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.billing.api.dto.BillingResumeRequest;
import com.mannschaft.app.common.util.SessionHashUtil;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;

import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

/** 撤回の業務ルールを検証する試練用。承認そのものは BillingCancelResumePaymentApprovalIT が検証する。 */
abstract class AbstractApprovedBillingResumeApiIT extends AbstractBillingCancelResumeApiIT {

    private static final String APPROVAL_CONTEXT = "prepared-cancel-resume-approval";

    @Autowired private AuthTokenService tokens;
    @MockitoSpyBean private BillingCancelResumeApprovalService approvals;

    private final Map<Long, String> accessTokens = new HashMap<>();
    private final Map<ResumeAttempt, UUID> approvedTransactions = new HashMap<>();

    private record ResumeAttempt(long actorId, UUID contractId, long version, String idempotencyKey) { }

    protected ResultActions resume(long actorId, UUID contractId, long version, String idempotencyKey)
            throws Exception {
        // 再送は署名済みJWTのセッションと、承認情報を含む本文を揃える。
        String token = accessTokens.computeIfAbsent(actorId, id -> tokens.issueAccessToken(id, List.of("USER")));
        var actor = new PaymentApprovalActor(actorId, SessionHashUtil.hash(tokens.parseAccessToken(token).getId()));
        var attempt = new ResumeAttempt(actorId, contractId, version, idempotencyKey);
        UUID transactionId = approvedTransactions.computeIfAbsent(attempt, key -> UUID.randomUUID());

        // 承認済みの状態だけを補助する。予約照合、認可、競合、期末、冪等台帳は実装を通す。
        doNothing().when(approvals).consume(actor, contractId, version, idempotencyKey, transactionId, APPROVAL_CONTEXT);
        doReturn(null).when(approvals).requireCurrentQuote(actor, contractId, version, idempotencyKey, APPROVAL_CONTEXT);

        return mockMvc.perform(delete(String.format(CANCEL_PATH, contractId))
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new BillingResumeRequest(version, transactionId, APPROVAL_CONTEXT))));
    }
}
