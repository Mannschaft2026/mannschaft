package com.mannschaft.app.billing.api;

import com.mannschaft.app.advertising.operational.MethodSecurityTestConfig;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.api.dto.BillingQuoteResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * PR4: quote / Checkout API の <b>実 Spring Security（メソッドセキュリティ）経由</b>の認可検証。
 *
 * <p>{@code addFilters = false} で URL ルール層を外し、{@code @PreAuthorize} 単体で守られることを確認する
 * （金型: {@link BillingApiRuntimeAuthorizationTest}）。本 API は scope をパスではなく本文・quote から
 * 受け取るため、認可は「入口の認証必須」と「サービス層の scope guard」の二段になっている。
 * 拒否側は<b>両方</b>を通す（未認証で入口が閉じること／認証済みでも scope 権限が無ければ 403 になること）。</p>
 */
@DisplayName("PR4 quote/Checkout API 実 Security 認可検証")
@WebMvcTest(BillingCheckoutController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(MethodSecurityTestConfig.class)
class BillingCheckoutControllerAuthorizationTest {

    private static final UUID QUOTE_ID = UUID.fromString("01999d74-5130-7000-8000-000000000020");
    private static final String QUOTE_BODY =
            "{\"scopeKind\":\"TEAM\",\"scopeId\":91,\"productKind\":\"PLAN\",\"productKey\":\"PRO\"}";
    private static final String TOKEN_ID = "checkout-authorization-test";
    private static final UUID APPROVAL_ID = UUID.fromString("01999d74-5130-7000-8000-000000000022");
    private static final String CHECKOUT_BODY =
            "{\"quoteId\":\"" + QUOTE_ID + "\",\"approvalId\":\"" + APPROVAL_ID + "\"}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CampaignCheckoutService campaignCheckoutService;

    @MockitoBean
    private BillingQuoteService quoteService;
    @MockitoBean
    private BillingCheckoutApprovalService checkoutApprovals;
    @MockitoBean private BillingCheckoutApprovedFlow approvedFlow;
    /**
     * BC-23 根治で入口が耐久冪等性を通るようになったため、slice へ mock を供給する。
     * 本クラスが測るのは<b>認可</b>であり、冪等性は素通り（ACQUIRED）に固定して影響を与えない
     * （冪等性そのものの検証は {@link BillingCheckoutControllerIdempotencyTest}）。
     */
    @MockitoBean
    private BillingDurableIdempotencyService idempotencyService;

    // ---- @WebMvcTest コンテキスト用: フィルタ・SpEL ガードの依存解決 mock ----
    @MockitoBean
    private AuthTokenService authTokenService;
    @MockitoBean
    private UserLocaleCache userLocaleCache;
    @MockitoBean
    private ProxyInputConsentRepository proxyInputConsentRepository;
    @MockitoBean
    private ProxyInputContext proxyInputContext;

    @BeforeEach
    void acquireIdempotencyLease() {
        given(idempotencyService.begin(anyLong(), anyString(), anyString(), anyString(),
                anyString(), anyString()))
                .willReturn(new BillingIdempotencyDecision(
                        BillingIdempotencyDecisionKind.ACQUIRED,
                        UUID.fromString("01999d74-5130-7000-8000-000000000021"), null, null, 0L));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════
    // 拒否側: 未認証は入口の @PreAuthorize で閉じる（サービスへ到達しない）
    // ═════════════════════════════════════════════════════════════

    @Test
    @DisplayName("見積り発行: 未認証は 403 でサービスへ到達しない")
    void createQuote_未認証_403() throws Exception {
        anonymous();

        mockMvc.perform(post("/api/v1/me/billing/quotes")
                        .header("Idempotency-Key", "quote-anon")
                        .contentType(MediaType.APPLICATION_JSON).content(QUOTE_BODY))
                .andExpect(status().isForbidden());

        verify(quoteService, never()).create(anyLong(), any(), any());
    }

    @Test
    @DisplayName("Checkout 作成: 未認証は 403 でサービスへ到達しない")
    void createCheckoutSession_未認証_403() throws Exception {
        anonymous();

        mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                        .header("Idempotency-Key", "checkout-anon")
                        .contentType(MediaType.APPLICATION_JSON).content(CHECKOUT_BODY))
                .andExpect(status().isForbidden());

        verify(checkoutApprovals, never()).requireConfirmed(anyLong(), anyString(), any(), any());
    }

    // ═════════════════════════════════════════════════════════════
    // 拒否側: 認証済みでも scope 権限が無ければ 403（サービス層 guard）
    // ═════════════════════════════════════════════════════════════

    @Test
    @DisplayName("見積り発行: scope 管理権限が無ければ 403")
    void createQuote_scope権限なし_403() throws Exception {
        authenticate("100", "ROLE_USER");
        willThrow(new BusinessException(EntitlementErrorCode.SCOPE_FORBIDDEN))
                .given(quoteService).create(eq(100L), any(), eq("quote-forbidden"));

        mockMvc.perform(post("/api/v1/me/billing/quotes")
                        .header("Idempotency-Key", "quote-forbidden")
                        .contentType(MediaType.APPLICATION_JSON).content(QUOTE_BODY))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Checkout 作成: quote の scope 管理権限が無ければ 403")
    void createCheckoutSession_scope権限なし_403() throws Exception {
        authenticate("100", "ROLE_USER");
        willThrow(new BusinessException(EntitlementErrorCode.SCOPE_FORBIDDEN))
                .given(checkoutApprovals).requireConfirmed(100L, SessionHashUtil.hash(TOKEN_ID), QUOTE_ID, APPROVAL_ID);

        mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                        .header("Idempotency-Key", "checkout-forbidden")
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedToken())
                        .contentType(MediaType.APPLICATION_JSON).content(CHECKOUT_BODY))
                .andExpect(status().isForbidden());
    }

    // ═════════════════════════════════════════════════════════════
    // 許可側: 認証済みかつ scope 権限ありでメソッドへ到達し 201
    // ═════════════════════════════════════════════════════════════

    @Test
    @DisplayName("見積り発行: 認証済みはメソッドに到達し 201・actor は認証主体から解決される")
    void createQuote_認証済み_201() throws Exception {
        authenticate("100", "ROLE_USER");
        given(quoteService.create(eq(100L), any(), eq("quote-ok"))).willReturn(quoteResponse());

        mockMvc.perform(post("/api/v1/me/billing/quotes")
                        .header("Idempotency-Key", "quote-ok")
                        .contentType(MediaType.APPLICATION_JSON).content(QUOTE_BODY))
                .andExpect(status().isCreated());

        verify(quoteService).create(eq(100L), any(), eq("quote-ok"));
    }

    @Test
    @DisplayName("Checkout 作成: 現セッションの承認を検証し、未照合の起票を停止する")
    void createCheckoutSession_現セッションの承認を照合する() throws Exception {
        authenticate("100", "ROLE_USER");

        mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                        .header("Idempotency-Key", "checkout-ok")
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedToken())
                        .contentType(MediaType.APPLICATION_JSON).content(CHECKOUT_BODY))
                .andExpect(status().isBadGateway());

        verify(checkoutApprovals).requireConfirmed(100L, SessionHashUtil.hash(TOKEN_ID), QUOTE_ID, APPROVAL_ID);
    }

    // ═════════════════════════════════════════════════════════════
    // 冪等キー必須（M-1: 二重押下で二重課金させない）
    // ═════════════════════════════════════════════════════════════

    @Test
    @DisplayName("Checkout 作成: Idempotency-Key 欠落は 400 でサービスへ到達しない")
    void createCheckoutSession_冪等キー欠落_400() throws Exception {
        authenticate("100", "ROLE_USER");

        mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                        .contentType(MediaType.APPLICATION_JSON).content(CHECKOUT_BODY))
                .andExpect(status().isBadRequest());

        verify(checkoutApprovals, never()).requireConfirmed(anyLong(), anyString(), any(), any());
    }

    @Test
    void test環境かつ明示許可の本人確認済み購入は正規入口から起票する() throws Exception {
        authenticate("100", "ROLE_USER");
        org.mockito.Mockito.when(checkoutApprovals.approvedCheckoutTestEnabled()).thenReturn(true);
        org.mockito.Mockito.when(approvedFlow.create(eq(100L), eq(SessionHashUtil.hash(TOKEN_ID)), eq(QUOTE_ID), eq(APPROVAL_ID), eq(APPROVAL_ID.toString())))
                .thenReturn(new BillingCheckoutApplicationService.CheckoutSessionResponse("https://checkout.stripe.com/c/pay/test", Instant.parse("2028-02-10T03:10:00Z")));
        try {
            mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                    .header("Idempotency-Key", APPROVAL_ID.toString()).requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedToken())
                    .contentType(MediaType.APPLICATION_JSON).content(CHECKOUT_BODY)).andExpect(status().isCreated());
            mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                    .header("Idempotency-Key", APPROVAL_ID.toString()).requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedToken())
                    .contentType(MediaType.APPLICATION_JSON).content(CHECKOUT_BODY)).andExpect(status().isCreated());
            org.mockito.Mockito.verify(approvedFlow, org.mockito.Mockito.times(2)).create(eq(100L), eq(SessionHashUtil.hash(TOKEN_ID)), eq(QUOTE_ID), eq(APPROVAL_ID), eq(APPROVAL_ID.toString()));
            org.mockito.Mockito.verify(checkoutApprovals, never()).requireConfirmed(anyLong(), anyString(), any(), any());
        } finally { org.mockito.Mockito.reset(approvedFlow, checkoutApprovals); }
    }

    @Test
    void 共通ゲート閉鎖中は起票しない() throws Exception {
        authenticate("100", "ROLE_USER");
        org.mockito.Mockito.when(checkoutApprovals.approvedCheckoutTestEnabled()).thenReturn(true);
        org.mockito.Mockito.when(checkoutApprovals.approvedCheckoutTestEnabled()).thenReturn(false);
        try {
            mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                    .header("Idempotency-Key", "live-denied").requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedToken())
                    .contentType(MediaType.APPLICATION_JSON).content(CHECKOUT_BODY)).andExpect(status().isBadGateway());
            org.mockito.Mockito.verifyNoInteractions(approvedFlow);
        } finally { org.mockito.Mockito.reset(approvedFlow, checkoutApprovals); }
    }

    @Test
    void campaign確認には本人の署名済みsessionとapprovalIdが必要() throws Exception {
        authenticate("100", "ROLE_USER");
        UUID purchase = UUID.randomUUID();
        var actor = new com.mannschaft.app.auth.service.PaymentApprovalActor(100L, SessionHashUtil.hash(TOKEN_ID));
        var result = new CampaignCheckoutService.Result(purchase, "PENDING", null, null, Instant.parse("2028-02-10T03:10:00Z"), null, null);
        given(campaignCheckoutService.confirm(actor, purchase, APPROVAL_ID)).willReturn(result);
        mockMvc.perform(post("/api/v1/me/billing/campaign-purchases/{id}/confirm", purchase)
                .header("Idempotency-Key", "campaign-confirm").contentType(MediaType.APPLICATION_JSON)
                .content("{\"approvalId\":\"" + APPROVAL_ID + "\"}"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(post("/api/v1/me/billing/campaign-purchases/{id}/confirm", purchase)
                .header("Idempotency-Key", "campaign-confirm").requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedToken())
                .contentType(MediaType.APPLICATION_JSON).content("{\"approvalId\":\"" + APPROVAL_ID + "\"}"))
                .andExpect(status().isCreated());
        verify(campaignCheckoutService).confirm(actor,purchase,APPROVAL_ID);
    }

    @Test
    void campaign確認のfingerprintは承認IDと署名sessionで変わる() throws Exception {
        authenticate("100", "ROLE_USER"); UUID purchase=UUID.randomUUID(); UUID other=UUID.randomUUID();
        var actor = new com.mannschaft.app.auth.service.PaymentApprovalActor(100L, SessionHashUtil.hash(TOKEN_ID));
        var result = new CampaignCheckoutService.Result(purchase, "PENDING", null, null, Instant.parse("2028-02-10T03:10:00Z"), null, null);
        given(campaignCheckoutService.confirm(any(com.mannschaft.app.auth.service.PaymentApprovalActor.class),eq(purchase),any())).willReturn(result);
        for (UUID value : java.util.List.of(APPROVAL_ID,other)) {
            mockMvc.perform(post("/api/v1/me/billing/campaign-purchases/{id}/confirm", purchase)
                    .header("Idempotency-Key", "campaign-key").requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedToken())
                    .contentType(MediaType.APPLICATION_JSON).content("{\"approvalId\":\""+value+"\"}"))
                    .andExpect(status().isCreated());
        }
        var auth=(UsernamePasswordAuthenticationToken)SecurityContextHolder.getContext().getAuthentication();
        auth.setDetails(Map.of("jti","another-session"));
        mockMvc.perform(post("/api/v1/me/billing/campaign-purchases/{id}/confirm", purchase)
                .header("Idempotency-Key", "campaign-key")
                .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, new VerifiedAccessToken(100L,"another-session",2_000_000_000L))
                .contentType(MediaType.APPLICATION_JSON).content("{\"approvalId\":\""+APPROVAL_ID+"\"}"))
                .andExpect(status().isCreated());
        var hashes=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(idempotencyService,org.mockito.Mockito.times(3)).begin(eq(100L),eq("POST"),anyString(),eq("campaign-key"),hashes.capture(),anyString());
        org.assertj.core.api.Assertions.assertThat(hashes.getAllValues()).doesNotHaveDuplicates();
    }

    private BillingQuoteResponse quoteResponse() {
        BillingQuoteResponse.Money money =
                new BillingQuoteResponse.Money("JPY", 1000, 909, 91, "消費税", 1000);
        return new BillingQuoteResponse(QUOTE_ID, BillingProductKind.PLAN, "PRO", money, money,
                Instant.parse("2028-02-10T03:10:00Z"), Instant.parse("2028-01-31T15:00:00Z"),
                Instant.parse("2028-02-29T15:00:00Z"));
    }

    /**
     * 未認証（匿名）状態を作る。{@code addFilters = false} では
     * {@code AnonymousAuthenticationFilter} が走らず SecurityContext が空のままになり、
     * {@code isAuthenticated()} の評価が {@code AuthenticationCredentialsNotFoundException}
     * （＝認可拒否ではなく「認証情報が無い」内部エラー）になってしまう。実運用のフィルタ鎖が
     * 必ず置く匿名トークンを自前で置くことで、<b>メソッド注釈単体が拒否すること</b>を測る。
     */
    private void anonymous() {
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "anonymous-key", "anonymousUser",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
    }

    private void authenticate(String userId, String... roles) {
        List<SimpleGrantedAuthority> auths = Arrays.stream(roles)
                .map(SimpleGrantedAuthority::new).toList();
        var auth = new UsernamePasswordAuthenticationToken(userId, null, auths);
        auth.setDetails(Map.of("jti", TOKEN_ID));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private VerifiedAccessToken verifiedToken() {
        return new VerifiedAccessToken(100L, TOKEN_ID, 2_000_000_000L);
    }

}
