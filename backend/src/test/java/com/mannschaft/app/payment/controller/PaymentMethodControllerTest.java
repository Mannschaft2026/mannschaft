package com.mannschaft.app.payment.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.service.MembershipCardApprovalService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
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

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * PaymentMethodController 契約テスト（F08.9 P5 第二波）。
 *
 * <p>standaloneSetup + MockitoExtension で Spring Security を回避（#1266 前科・P1 Wave5 流儀）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentMethodController 契約テスト")
class PaymentMethodControllerTest {

    private static final Long USER_ID = 1L;
    private static final UUID APPROVAL_ID = UUID.fromString("81b9b5c5-612b-4237-865c-97ad33294384");
    private static final PaymentApprovalActor ACTOR = new PaymentApprovalActor(USER_ID, "actor-session");

    @Mock
    private MembershipCardApprovalService cards;
    @Mock private PaymentApprovalService approvals;
    @Mock private PaymentApprovalRateLimit rateLimit;

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private MockedStatic<PaymentApprovalActor> actorMock;

    @BeforeEach
    void setUp() {
        objectMapper.findAndRegisterModules();
        MessageSource ms = new StaticMessageSource();
        PaymentMethodController controller = new PaymentMethodController(cards, approvals, rateLimit);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .setControllerAdvice(new GlobalExceptionHandler(ms))
                .build();
        actorMock = Mockito.mockStatic(PaymentApprovalActor.class);
        actorMock.when(() -> PaymentApprovalActor.require(any())).thenReturn(ACTOR);
    }

    @AfterEach
    void tearDown() {
        actorMock.close();
    }

    @Test
    @DisplayName("setup-intent → 201・clientSecret/setupIntentId を camelCase で返す")
    void setupIntent_201() throws Exception {
        given(cards.start(eq(ACTOR), eq(APPROVAL_ID)))
                .willReturn(new StripePaymentProvider.SetupIntentInfo("seti_1", "seti_secret", "requires_payment_method"));

        mockMvc.perform(post("/api/v1/me/payment-methods/setup-intent")
                        .header("Payment-Approval-Id", APPROVAL_ID.toString()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.setupIntentId").value("seti_1"))
                .andExpect(jsonPath("$.data.clientSecret").value("seti_secret"))
                .andExpect(jsonPath("$.data.status").value("requires_payment_method"));
    }

    @Test
    @DisplayName("confirm → 200・defaultPaymentMethod/saved を返す")
    void confirm_200() throws Exception {
        StripeCustomerEntity customer = StripeCustomerEntity.builder()
                .userId(USER_ID).stripeCustomerId("cus_x").defaultPaymentMethod("pm_123").build();
        given(cards.confirm(eq(ACTOR), eq("seti_123"))).willReturn(customer);

        mockMvc.perform(post("/api/v1/me/payment-methods/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"setupIntentId\":\"seti_123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.defaultPaymentMethod").value("pm_123"))
                .andExpect(jsonPath("$.data.saved").value(true));
    }

    @Test
    @DisplayName("confirm は発行済みの登録意図が必須")
    void confirm_withoutSetupIntent_409() throws Exception {
        given(cards.confirm(eq(ACTOR), isNull())).willThrow(new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        mockMvc.perform(post("/api/v1/me/payment-methods/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict());
    }
}
