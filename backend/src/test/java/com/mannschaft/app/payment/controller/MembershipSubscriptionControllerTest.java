package com.mannschaft.app.payment.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.payment.BillingInterval;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.MembershipSubscriptionListItemResponse;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.service.MembershipInitialApprovalService;
import com.mannschaft.app.payment.service.MembershipResumeApprovalService;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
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

import java.time.LocalDate;
import java.util.Collections;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MembershipSubscriptionController 契約テスト（F08.9 P5 第二波）。
 *
 * <p>standaloneSetup + MockitoExtension で Spring Security を回避（#1266 前科・P1 Wave5 流儀）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipSubscriptionController 契約テスト")
class MembershipSubscriptionControllerTest {

    private static final Long PAYER = 1L;
    private static final Long BENEFICIARY = 1L;
    private static final Long ITEM_ID = 100L;
    private static final UUID SUB_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000cc");

    private static final UUID APPROVAL_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000aa");
    private static final String SESSION_ID = "membership-controller-session";
    private static final PaymentApprovalActor ACTOR = new PaymentApprovalActor(PAYER, SessionHashUtil.hash(SESSION_ID));
    private static final String APPROVAL_BODY = "{\"transactionId\":\"" + APPROVAL_ID + "\"}";

    @Mock
    private MembershipSubscriptionService service;
    @Mock
    private MembershipInitialApprovalService initialApproval;
    @Mock
    private MembershipResumeApprovalService resumeApproval;

    @Mock
    private com.mannschaft.app.payment.service.PaymentItemAccessFacade facade;

    /** CMP-261203-2043: 期末解約は意図先行のオーケストレータへ移した。 */
    @Mock
    private com.mannschaft.app.payment.service.MembershipUserCancelService cancelService;

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private MockedStatic<SecurityUtils> securityUtilsMock;

    @BeforeEach
    void setUp() {
        objectMapper.findAndRegisterModules();
        // 本番同様 ISO-8601 文字列で日付を出力（タイムスタンプ配列にしない）。
        objectMapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        MessageSource ms = new StaticMessageSource();
        MembershipSubscriptionController controller = new MembershipSubscriptionController(service, cancelService, facade);
        controller.setMembershipInitialApprovalService(initialApproval);
        controller.setMembershipResumeApprovalService(resumeApproval);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .defaultRequest(get("/").requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE,
                        new VerifiedAccessToken(PAYER, SESSION_ID, Long.MAX_VALUE)))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .setControllerAdvice(new GlobalExceptionHandler(ms))
                .build();
        securityUtilsMock = Mockito.mockStatic(SecurityUtils.class);
        securityUtilsMock.when(SecurityUtils::getCurrentUserId).thenReturn(PAYER);
        securityUtilsMock.when(SecurityUtils::getCurrentUserIdOrNull).thenReturn(PAYER);
        securityUtilsMock.when(SecurityUtils::getCurrentSessionHash).thenReturn(ACTOR.sessionHash());
    }

    @AfterEach
    void tearDown() {
        securityUtilsMock.close();
    }

    private MembershipSubscriptionEntity pendingSubscription() {
        MembershipSubscriptionEntity sub = MembershipSubscriptionEntity.builder()
                .paymentItemId(ITEM_ID)
                .beneficiaryUserId(BENEFICIARY).payerUserId(PAYER)
                .scopeKind(ScopeKind.TEAM).scopeId(50L)
                .payeeConnectAccountId(UUID.randomUUID())
                .billingInterval(BillingInterval.MONTHLY)
                .status(MembershipSubscriptionStatus.PENDING)
                .feePolicyKey("DEFAULT").faceAmount(3000).currency("JPY")
                .stripeSubscriptionId("sub_abc").cancelAtPeriodEnd(false)
                .build();
        sub.setId(SUB_ID);
        return sub;
    }

    @Test
    @DisplayName("subscribe 正常系 → 201・camelCase・PENDING")
    void subscribe_201() throws Exception {
        given(initialApproval.execute(ITEM_ID, BENEFICIARY, (short) 15, ACTOR, APPROVAL_ID))
                .willReturn(com.mannschaft.app.payment.dto.MembershipSubscriptionResponse.from(pendingSubscription()));

        String body = "{\"beneficiaryUserId\":1,\"billingAnchorDay\":15,\"transactionId\":\"" + APPROVAL_ID + "\"}";

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", ITEM_ID)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(SUB_ID.toString()))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.faceAmount").value(3000))
                .andExpect(jsonPath("$.data.stripeSubscriptionId").value("sub_abc"));
    }

    @Test
    @DisplayName("subscribe 無権原 → 403（MEMBERSHIP_BILLING_001）")
    void subscribe_notAuthorized_403() throws Exception {
        willThrow(new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED))
                .given(facade).requireSubscriptionPurchase(ITEM_ID, PAYER, 2L);

        String body = "{\"beneficiaryUserId\":2}";

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", ITEM_ID)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_001"));
    }

    @Test
    @DisplayName("subscribe 非継続項目 → 409（MEMBERSHIP_BILLING_019）")
    void subscribe_notRecurring_409() throws Exception {
        given(initialApproval.execute(ITEM_ID, BENEFICIARY, null, ACTOR, APPROVAL_ID))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_ITEM_NOT_RECURRING));

        String body = "{\"beneficiaryUserId\":1,\"transactionId\":\"" + APPROVAL_ID + "\"}";

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", ITEM_ID)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_019"));
    }

    @Test
    @DisplayName("subscribe PM 未保存 → 409（MEMBERSHIP_BILLING_020）")
    void subscribe_pmNotSaved_409() throws Exception {
        given(initialApproval.execute(ITEM_ID, BENEFICIARY, null, ACTOR, APPROVAL_ID))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_PAYMENT_METHOD_NOT_SAVED));

        String body = "{\"beneficiaryUserId\":1,\"transactionId\":\"" + APPROVAL_ID + "\"}";

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", ITEM_ID)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_020"));
    }

    @Test
    @DisplayName("subscribe 受領口座 非READY → 409（PAYMENT_C030）")
    void subscribe_notReady_409() throws Exception {
        given(initialApproval.execute(ITEM_ID, BENEFICIARY, null, ACTOR, APPROVAL_ID))
                .willThrow(new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY));

        String body = "{\"beneficiaryUserId\":1,\"transactionId\":\"" + APPROVAL_ID + "\"}";

        mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", ITEM_ID)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_C030"));
    }

    @Test
    @DisplayName("subscribe beneficiaryUserId 未指定 → 400")
    void subscribe_nullBeneficiary_400() throws Exception {
        mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", ITEM_ID)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("cancel 正常系 → 200・cancelAtPeriodEnd=true・期末日")
    void cancel_200() throws Exception {
        MembershipSubscriptionEntity cancelled = pendingSubscription().toBuilder()
                .status(MembershipSubscriptionStatus.ACTIVE)
                .cancelAtPeriodEnd(true)
                .currentPeriodEnd(java.time.LocalDate.of(2026, 9, 30))
                .build();
        cancelled.setId(SUB_ID);
        given(cancelService.cancel(eq(SUB_ID), eq(PAYER)))
                .willReturn(com.mannschaft.app.payment.dto.MembershipSubscriptionResponse.from(cancelled));

        mockMvc.perform(delete("/api/v1/membership-subscriptions/{id}", SUB_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cancelAtPeriodEnd").value(true))
                .andExpect(jsonPath("$.data.currentPeriodEnd").value("2026-09-30"));
    }

    @Test
    @DisplayName("cancel 無権原 → 不在と同じ 404（MEMBERSHIP_BILLING_015・存在秘匿）")
    void cancel_notAuthorized_404() throws Exception {
        given(cancelService.cancel(eq(SUB_ID), eq(PAYER)))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        mockMvc.perform(delete("/api/v1/membership-subscriptions/{id}", SUB_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_015"));
    }

    @Test
    @DisplayName("cancel 不在 → 404（MEMBERSHIP_BILLING_015）")
    void cancel_notFound_404() throws Exception {
        given(cancelService.cancel(eq(SUB_ID), eq(PAYER)))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        mockMvc.perform(delete("/api/v1/membership-subscriptions/{id}", SUB_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_015"));
    }

    @Test
    @DisplayName("CMP-261203-2043: cancel で Stripe 成功後に DB 確定が失敗（意図の振り直し）→ 500 COMMON_999（応答 DTO は変えない）")
    void cancel_tx2失敗_500() throws Exception {
        given(cancelService.cancel(eq(SUB_ID), eq(PAYER)))
                .willThrow(new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_999));

        mockMvc.perform(delete("/api/v1/membership-subscriptions/{id}", SUB_ID))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("COMMON_999"));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 第四波: skip / resume / 一覧 契約テスト
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("skip 正常系 → 200・skipUntil 反映")
    void skip_200() throws Exception {
        MembershipSubscriptionEntity skipped = pendingSubscription().toBuilder()
                .status(MembershipSubscriptionStatus.ACTIVE)
                .skipUntil(java.time.LocalDate.of(2026, 10, 30))
                .build();
        skipped.setId(SUB_ID);
        given(service.skip(eq(SUB_ID), eq(PAYER))).willReturn(skipped);

        mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/skip", SUB_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipUntil").value("2026-10-30"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
    }

    @Test
    @DisplayName("skip 既スキップ → 409（MEMBERSHIP_BILLING_017）")
    void skip_alreadySkipped_409() throws Exception {
        given(service.skip(eq(SUB_ID), eq(PAYER)))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_ALREADY_SKIPPED));

        mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/skip", SUB_ID))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_017"));
    }

    @Test
    @DisplayName("skip 無権原 → 不在と同じ 404（MEMBERSHIP_BILLING_015・存在秘匿）")
    void skip_notAuthorized_404() throws Exception {
        given(service.skip(eq(SUB_ID), eq(PAYER)))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/skip", SUB_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_015"));
    }

    @Test
    @DisplayName("resume 正常系 → 200・skipUntil=null")
    void resume_200() throws Exception {
        MembershipSubscriptionEntity resumed = pendingSubscription().toBuilder()
                .status(MembershipSubscriptionStatus.ACTIVE)
                .build();
        resumed.setId(SUB_ID);
        given(resumeApproval.execute(SUB_ID, ACTOR, APPROVAL_ID))
                .willReturn(com.mannschaft.app.payment.dto.MembershipSubscriptionResponse.from(resumed));

        mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume", SUB_ID)
                        .contentType(MediaType.APPLICATION_JSON).content(APPROVAL_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipUntil").doesNotExist());
    }

    @Test
    @DisplayName("resume スキップ未適用 → 409（MEMBERSHIP_BILLING_022）")
    void resume_notSkipped_409() throws Exception {
        given(resumeApproval.execute(SUB_ID, ACTOR, APPROVAL_ID))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_SKIPPED));

        mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume", SUB_ID)
                        .contentType(MediaType.APPLICATION_JSON).content(APPROVAL_BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("MEMBERSHIP_BILLING_022"));
    }

    @Test
    @DisplayName("listMySubscriptions 正常系 → 200・空リスト")
    void listMySubscriptions_200_empty() throws Exception {
        given(service.findForPayerWithNames(eq(PAYER))).willReturn(Collections.emptyList());

        mockMvc.perform(get("/api/v1/me/membership-subscriptions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("listMySubscriptions 正常系 → 200・1件（nextBillingDate・validUntil 確認）")
    void listMySubscriptions_200_withItem() throws Exception {
        MembershipSubscriptionListItemResponse item = MembershipSubscriptionListItemResponse.builder()
                .id(SUB_ID)
                .paymentItemId(ITEM_ID)
                .itemName("月会費")
                .beneficiaryUserId(BENEFICIARY)
                .beneficiaryDisplayName("テストユーザー")
                .payerUserId(PAYER)
                .status("ACTIVE")
                .billingInterval("MONTHLY")
                .faceAmount(3000)
                .currency("JPY")
                .nextBillingDate(LocalDate.of(2026, 9, 30))
                .validUntil(LocalDate.of(2026, 9, 30))
                .cancelAtPeriodEnd(false)
                .build();
        given(service.findForPayerWithNames(eq(PAYER))).willReturn(java.util.List.of(item));

        mockMvc.perform(get("/api/v1/me/membership-subscriptions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(SUB_ID.toString()))
                .andExpect(jsonPath("$.data[0].itemName").value("月会費"))
                .andExpect(jsonPath("$.data[0].beneficiaryDisplayName").value("テストユーザー"))
                .andExpect(jsonPath("$.data[0].nextBillingDate").value("2026-09-30"))
                .andExpect(jsonPath("$.data[0].validUntil").value("2026-09-30"));
    }
}
