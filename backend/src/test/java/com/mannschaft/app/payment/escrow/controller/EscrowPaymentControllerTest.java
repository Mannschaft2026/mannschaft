package com.mannschaft.app.payment.escrow.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import com.mannschaft.app.payment.escrow.EscrowQueryService;
import com.mannschaft.app.payment.escrow.EscrowCaptureMode;
import com.mannschaft.app.payment.escrow.EscrowSourceKind;
import com.mannschaft.app.payment.escrow.EscrowStatus;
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
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F22.1 謝礼決済 第二陣: {@link EscrowPaymentController} 契約テスト（T10 PCI 禁則 / 契約 / camelCase）。
 *
 * <p>StandaloneSetup + Mockito で Service をモックし、HTTP 入出力（camelCase）・clientSecret の出し分け・
 * 404 秘匿を検証する。{@code SecurityUtils.getCurrentUserId()} は {@code MockedStatic} で差し替える。
 * #1232 前科に倣い、モック stub の引数個数を Controller の実呼び出しに一致させる。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EscrowPaymentController 契約テスト（第二陣・T10）")
class EscrowPaymentControllerTest {

    @Mock private ConnectChargeService connectChargeService;
    @Mock private EscrowQueryService escrowQueryService;

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private MockedStatic<SecurityUtils> securityUtilsMock;

    private static final Long PAYER_USER_ID = 999L;
    private static final UUID ESCROW_ID = UUID.fromString("019607a0-0000-7000-8000-000000000099");

    @BeforeEach
    void setUp() {
        objectMapper.findAndRegisterModules();
        MessageSource ms = new StaticMessageSource();
        EscrowPaymentController controller = new EscrowPaymentController(connectChargeService, escrowQueryService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .setControllerAdvice(new GlobalExceptionHandler(ms))
                .build();

        securityUtilsMock = Mockito.mockStatic(SecurityUtils.class);
        securityUtilsMock.when(SecurityUtils::getCurrentUserId).thenReturn(PAYER_USER_ID);
    }

    @AfterEach
    void tearDown() {
        securityUtilsMock.close();
    }

    @Test
    @DisplayName("GET 決済確認: 札主本人×PENDING_CONFIRMATION→200・手数料内訳と承認要否")
    void recruitmentPaymentIntent_payer_returnsApprovalRequirement() throws Exception {
        // 引数個数を Controller の呼び出し（sourceKind, listingId, participantId, actorUserId の 4 個）に一致させる。
        given(escrowQueryService.getRecruitmentPaymentView(
                eq(EscrowSourceKind.RECRUITMENT), eq(100L), eq(200L), eq(PAYER_USER_ID)))
                .willReturn(new EscrowQueryService.PaymentView(
                        ESCROW_ID, EscrowStatus.PENDING_CONFIRMATION, null,
                        10_000L, 10_250L, 500L, "JPY", true));

        mockMvc.perform(get("/api/v1/payment/escrow/recruitment/100/200/payment-intent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.clientSecret").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.confirmationRequired").value(true))
                .andExpect(jsonPath("$.data.status").value("PENDING_CONFIRMATION"))
                .andExpect(jsonPath("$.data.escrowTransactionId").value(ESCROW_ID.toString()))
                .andExpect(jsonPath("$.data.faceAmount").value(10_000))
                .andExpect(jsonPath("$.data.chargeAmount").value(10_250))
                .andExpect(jsonPath("$.data.applicationFeeAmount").value(500))
                // PCI 禁則: pi_xxx / acct_xxx は本文に載せない（clientSecret 値の pi_ プレフィックスは別物=client_secret 自体）。
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("\"acct_"))));
    }

    @Test
    @DisplayName("GET 照会: 受取側 ADMIN→200・clientSecret は null（出し分け・camelCase）")
    void getEscrow_payeeAdmin_clientSecretNull() throws Exception {
        given(escrowQueryService.getEscrowView(eq(ESCROW_ID), eq(PAYER_USER_ID)))
                .willReturn(new EscrowQueryService.PaymentView(
                        ESCROW_ID, EscrowStatus.PENDING_CONFIRMATION, null,
                        10_000L, 10_250L, 500L, "JPY", false));

        mockMvc.perform(get("/api/v1/payment/escrow/" + ESCROW_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.clientSecret").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.status").value("PENDING_CONFIRMATION"))
                .andExpect(jsonPath("$.data.faceAmount").value(10_000));
    }

    @Test
    @DisplayName("GET 照会: 無関係者→404 秘匿（PAYMENT_C002）")
    void getEscrow_unrelated_notFound() throws Exception {
        given(escrowQueryService.getEscrowView(any(), any()))
                .willThrow(new BusinessException(ConnectPaymentErrorCode.PAYMENT_RESOURCE_NOT_FOUND));

        mockMvc.perform(get("/api/v1/payment/escrow/" + ESCROW_ID))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET 決済確認: escrow 未存在（リスナ未起票の競合）→404（準備中）")
    void recruitmentPaymentIntent_notReady_notFound() throws Exception {
        given(escrowQueryService.getRecruitmentPaymentView(any(), any(), any(), any()))
                .willThrow(new BusinessException(ConnectPaymentErrorCode.PAYMENT_RESOURCE_NOT_FOUND));

        mockMvc.perform(get("/api/v1/payment/escrow/recruitment/100/200/payment-intent"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("GET 受取側一覧: USER 本人→200・ページ＋camelCase・clientSecret フィールド非含有")
    void receivedList_userSelf_returnsPagedCamelCase() throws Exception {
        EscrowQueryService.ReceivedEscrow row = new EscrowQueryService.ReceivedEscrow(
                ESCROW_ID, EscrowSourceKind.RECRUITMENT, 100L, 200L, EscrowCaptureMode.MANUAL,
                EscrowStatus.CAPTURED, 10_000L, 10_250L, 500L, 0L, "JPY",
                LocalDateTime.of(2026, 6, 11, 12, 0, 0));
        // 引数個数を Controller の呼び出し（scopeKind, scopeId, status, actorUserId, pageable の 5 個）に一致させる。
        given(escrowQueryService.listReceivedEscrows(
                eq(ScopeKind.USER), eq(PAYER_USER_ID), isNull(), eq(PAYER_USER_ID), any()))
                .willReturn(new PageImpl<>(List.of(row), PageRequest.of(0, 20), 1));

        mockMvc.perform(get("/api/v1/payment/escrow/received")
                        .param("scopeKind", "USER")
                        .param("scopeId", String.valueOf(PAYER_USER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].escrowTransactionId").value(ESCROW_ID.toString()))
                .andExpect(jsonPath("$.data[0].sourceKind").value("RECRUITMENT"))
                .andExpect(jsonPath("$.data[0].sourceId").value(100))
                .andExpect(jsonPath("$.data[0].sourceParticipantId").value(200))
                .andExpect(jsonPath("$.data[0].captureMode").value("MANUAL"))
                .andExpect(jsonPath("$.data[0].status").value("CAPTURED"))
                .andExpect(jsonPath("$.data[0].faceAmount").value(10_000))
                .andExpect(jsonPath("$.data[0].chargeAmount").value(10_250))
                .andExpect(jsonPath("$.data[0].applicationFeeAmount").value(500))
                .andExpect(jsonPath("$.data[0].refundedAmount").value(0))
                .andExpect(jsonPath("$.meta.total").value(1))
                .andExpect(jsonPath("$.meta.page").value(0))
                .andExpect(jsonPath("$.meta.size").value(20))
                // PCI 禁則: 受取側一覧に clientSecret / acct_ / pi_ は一切載せない。
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("clientSecret"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("acct_"))));
    }

    @Test
    @DisplayName("GET 受取側一覧: TEAM ADMin→200・status フィルタを Service へ伝播")
    void receivedList_teamAdmin_withStatusFilter() throws Exception {
        EscrowQueryService.ReceivedEscrow row = new EscrowQueryService.ReceivedEscrow(
                ESCROW_ID, EscrowSourceKind.RECRUITMENT, 100L, 200L, EscrowCaptureMode.MANUAL,
                EscrowStatus.PARTIALLY_REFUNDED, 10_000L, 10_250L, 500L, 4_000L, "JPY",
                LocalDateTime.of(2026, 6, 11, 12, 0, 0));
        given(escrowQueryService.listReceivedEscrows(
                eq(ScopeKind.TEAM), eq(55L), eq(EscrowStatus.PARTIALLY_REFUNDED), eq(PAYER_USER_ID), any()))
                .willReturn(new PageImpl<>(List.of(row), PageRequest.of(0, 20), 1));

        mockMvc.perform(get("/api/v1/payment/escrow/received")
                        .param("scopeKind", "TEAM")
                        .param("scopeId", "55")
                        .param("status", "PARTIALLY_REFUNDED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("PARTIALLY_REFUNDED"))
                .andExpect(jsonPath("$.data[0].refundedAmount").value(4_000));
    }

    @Test
    @DisplayName("GET 受取側一覧: 非 ADMin/他人 scope→403（PAYMENT_C001）")
    void receivedList_unrelated_forbidden() throws Exception {
        given(escrowQueryService.listReceivedEscrows(any(), any(), any(), any(), any()))
                .willThrow(new BusinessException(ConnectPaymentErrorCode.PAYMENT_FORBIDDEN));

        mockMvc.perform(get("/api/v1/payment/escrow/received")
                        .param("scopeKind", "TEAM")
                        .param("scopeId", "77"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("GET 受取側一覧: 受取実績ゼロ→200・空ページ")
    void receivedList_empty_returnsEmptyPage() throws Exception {
        given(escrowQueryService.listReceivedEscrows(
                eq(ScopeKind.ORG), eq(33L), isNull(), eq(PAYER_USER_ID), any()))
                .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));

        mockMvc.perform(get("/api/v1/payment/escrow/received")
                        .param("scopeKind", "ORG")
                        .param("scopeId", "33"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.meta.total").value(0));
    }
}
