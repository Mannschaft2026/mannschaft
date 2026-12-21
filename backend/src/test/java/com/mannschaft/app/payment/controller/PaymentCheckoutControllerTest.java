package com.mannschaft.app.payment.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.dto.ConnectCheckoutStatusResponse;
import com.mannschaft.app.payment.service.MemberPaymentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.MessageSource;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * PaymentCheckoutController 契約テスト（F08.9 P1 Wave5 T-CC-01〜04）。
 *
 * <h3>テスト観点</h3>
 * <ul>
 *   <li>T-CC-01: 正常系（SELF 払い）→ 201 Created / clientSecret・memberPaymentId が camelCase で返る</li>
 *   <li>T-CC-02: 無権原（払い手 ≠ 受益者 かつ 権原なし）→ 403（MEMBERSHIP_BILLING_001）</li>
 *   <li>T-CC-03: 重複払い（既に PAID な記録あり）→ 409（MEMBERSHIP_BILLING_002）</li>
 *   <li>T-CC-04: 受領口座が READY でない → 409（PAYMENT_C030）</li>
 * </ul>
 *
 * <h3>@WebMvcTest 非互換の回避</h3>
 * {@code @WebMvcTest + @EnableMethodSecurity} は SecurityConfig の完全ロードを要求し
 * テスト環境では多くの Bean 依存で失敗する（#1266 前科）。
 * 本テストは {@code MockMvcBuilders.standaloneSetup} + {@code @ExtendWith(MockitoExtension.class)} で
 * Controller・AdviceLayer のみを構成し、Spring Security コンテキストを完全回避する。
 * {@code SecurityUtils.getCurrentUserId()} は {@code MockedStatic} で差し替える。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentCheckoutController 契約テスト（T-CC-01〜04）")
class PaymentCheckoutControllerTest {

    private static final Long PAYER_USER_ID = 1L;
    private static final Long BENEFICIARY_USER_ID = 1L; // SELF
    private static final Long ITEM_ID = 100L;
    private static final UUID APPROVAL_ID = UUID.fromString("019607a0-0000-7000-8000-000000000003");
    private static final VerifiedAccessToken VERIFIED_ACCESS =
            new VerifiedAccessToken(PAYER_USER_ID, "checkout-contract-session", 4_102_444_800L);
    private static final PaymentApprovalActor ACTOR =
            new PaymentApprovalActor(PAYER_USER_ID, SessionHashUtil.hash(VERIFIED_ACCESS.jti()));

    @Mock
    private MemberPaymentService memberPaymentService;

    @Mock
    private com.mannschaft.app.payment.service.PaymentItemAccessFacade paymentItemAccessFacade;

    @Mock
    private com.mannschaft.app.payment.service.MemberPaymentApprovalService approvalService;
    @Mock
    private com.mannschaft.app.auth.service.PaymentApprovalRateLimit approvalRateLimit;

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private MockedStatic<SecurityUtils> securityUtilsMock;

    @BeforeEach
    void setUp() {
        objectMapper.findAndRegisterModules();
        MessageSource ms = new StaticMessageSource();
        PaymentCheckoutController controller = new PaymentCheckoutController(memberPaymentService, paymentItemAccessFacade, approvalService, approvalRateLimit);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .setControllerAdvice(new GlobalExceptionHandler(ms))
                .build();

        // SecurityUtils.getCurrentUserId() をモックして認証済みユーザーを差し替え
        securityUtilsMock = Mockito.mockStatic(SecurityUtils.class);
        securityUtilsMock.when(SecurityUtils::getCurrentUserId).thenReturn(PAYER_USER_ID);
        securityUtilsMock.when(SecurityUtils::getCurrentUserIdOrNull).thenReturn(PAYER_USER_ID);
        securityUtilsMock.when(SecurityUtils::getCurrentSessionHash).thenReturn(ACTOR.sessionHash());
    }

    @AfterEach
    void tearDown() {
        securityUtilsMock.close();
    }

    // -------------------------------------------------------------------------
    // T-CC-01: 正常系（SELF払い）→ 201 Created
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("T-CC-01: 正常系（SELF払い）→ 201 Created・camelCase・memberPaymentId 返却")
    void createConnectCheckout_self_201() throws Exception {
        UUID escrowId = UUID.fromString("019607a0-0000-7000-8000-000000000001");
        ConnectCheckoutResponse serviceResponse =
                new ConnectCheckoutResponse("pi_test_secret_001", 42L, escrowId);

        given(approvalService.checkout(
                eq(ITEM_ID), eq(BENEFICIARY_USER_ID), eq(ACTOR), eq(APPROVAL_ID), anyString()))
                .willReturn(serviceResponse);

        String body = approvedBody(BENEFICIARY_USER_ID);

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .header("Idempotency-Key", "idem-self-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.clientSecret").value("pi_test_secret_001"))
                .andExpect(jsonPath("$.data.memberPaymentId").value(42))
                .andExpect(jsonPath("$.data.escrowTransactionId").value(escrowId.toString()));
    }

    @Test
    @DisplayName("T-CC-01b: Idempotency-Key ヘッダが付いていれば Service にそのまま渡す")
    void createConnectCheckout_idempotencyHeader_forwarded() throws Exception {
        String fixedKey = "idem-key-from-header-001";
        UUID escrowId = UUID.fromString("019607a0-0000-7000-8000-000000000002");
        ConnectCheckoutResponse serviceResponse =
                new ConnectCheckoutResponse("pi_test_secret_002", 43L, escrowId);

        given(approvalService.checkout(
                eq(ITEM_ID), eq(BENEFICIARY_USER_ID), eq(ACTOR), eq(APPROVAL_ID), eq(fixedKey)))
                .willReturn(serviceResponse);

        String body = approvedBody(BENEFICIARY_USER_ID);

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .header("Idempotency-Key", fixedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.memberPaymentId").value(43));
    }

    // -------------------------------------------------------------------------
    // T-CC-02: 無権原 → 403（MEMBERSHIP_BILLING_001）
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("T-CC-02: 無権原（払い手 ≠ 受益者・権原なし）→ 403（MEMBERSHIP_BILLING_001）")
    void createConnectCheckout_notAuthorized_403() throws Exception {
        Long otherUserId = 999L;
        given(approvalService.checkout(
                eq(ITEM_ID), eq(otherUserId), eq(ACTOR), eq(APPROVAL_ID), anyString()))
                .willThrow(new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED));

        String body = approvedBody(otherUserId);

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .header("Idempotency-Key", "idem-auth-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_001"));
    }

    // -------------------------------------------------------------------------
    // T-CC-03: 重複払い → 409（MEMBERSHIP_BILLING_002）
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("T-CC-03: 重複払い（既に PAID 記録あり）→ 409（MEMBERSHIP_BILLING_002）")
    void createConnectCheckout_alreadyPaid_409() throws Exception {
        given(approvalService.checkout(
                eq(ITEM_ID), eq(BENEFICIARY_USER_ID), eq(ACTOR), eq(APPROVAL_ID), anyString()))
                .willThrow(new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_ALREADY_PAID));

        String body = approvedBody(BENEFICIARY_USER_ID);

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .header("Idempotency-Key", "idem-paid-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_002"));
    }

    // -------------------------------------------------------------------------
    // T-CC-04: 受領口座が READY でない → 409（PAYMENT_C030）
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("T-CC-04: 受領口座 READY でない → 409（PAYMENT_C030）")
    void createConnectCheckout_connectAccountNotReady_409() throws Exception {
        given(approvalService.checkout(
                eq(ITEM_ID), eq(BENEFICIARY_USER_ID), eq(ACTOR), eq(APPROVAL_ID), anyString()))
                .willThrow(new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY));

        String body = approvedBody(BENEFICIARY_USER_ID);

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .header("Idempotency-Key", "idem-onboarding-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_C030"));
    }

    // -------------------------------------------------------------------------
    // バリデーション: beneficiaryUserId 未指定 → 400
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("beneficiaryUserId が null → 400 Bad Request（バリデーションエラー）")
    void createConnectCheckout_nullBeneficiary_400() throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("approvalId", APPROVAL_ID));

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .header("Idempotency-Key", "00000000-0000-4000-8000-000000000227")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Webhook 反映後のチェックアウト状態を払い手本人へ返す")
    void getConnectCheckoutStatus_paid_200() throws Exception {
        given(memberPaymentService.getConnectCheckoutStatus(ITEM_ID, 42L, PAYER_USER_ID))
                .willReturn(new ConnectCheckoutStatusResponse(42L, "PAID"));

        mockMvc.perform(get("/api/v1/payment-items/{itemId}/checkout/{memberPaymentId}", ITEM_ID, 42L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.memberPaymentId").value(42))
                .andExpect(jsonPath("$.data.status").value("PAID"));
    }

    @Test
    @DisplayName("Idempotency-Key ヘッダ未指定は 400 で拒否する")
    void createConnectCheckout_missingIdempotencyKey_400() throws Exception {
        String body = approvedBody(BENEFICIARY_USER_ID);

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Idempotency-Key ヘッダが空白なら 400 で拒否する")
    void createConnectCheckout_blankIdempotencyKey_400() throws Exception {
        String body = approvedBody(BENEFICIARY_USER_ID);

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, VERIFIED_ACCESS)
                        .header("Idempotency-Key", " ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("署名済みの本人情報がないチェックアウトは承認サービスを呼び出さない")
    void createConnectCheckout_withoutVerifiedActor_409() throws Exception {
        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", ITEM_ID)
                        .header("Idempotency-Key", "idem-unverified-actor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(approvedBody(BENEFICIARY_USER_ID)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        verifyNoInteractions(approvalService);
    }

    private String approvedBody(Long beneficiaryUserId) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "beneficiaryUserId", beneficiaryUserId, "approvalId", APPROVAL_ID));
    }
}
