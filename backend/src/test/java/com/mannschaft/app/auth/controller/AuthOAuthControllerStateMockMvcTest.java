package com.mannschaft.app.auth.controller;

import com.mannschaft.app.auth.dto.TokenResponse;
import com.mannschaft.app.auth.service.AuthOAuthLinkageConfirmService;
import com.mannschaft.app.auth.service.AuthOAuthService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.OAuthLoginStateService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.common.GlobalExceptionHandler;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * OAuth ログインの state（CMP-261121-1332）の HTTP 契約を MockMvc で固定する。
 * state の検証は実物の {@link OAuthLoginStateService}（Redis のみモック）を通す。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AuthOAuthController state の MockMvc 契約")
class AuthOAuthControllerStateMockMvcTest {

    @Mock private AuthOAuthService authOAuthService;
    @Mock private AuthOAuthLinkageConfirmService linkageConfirmService;
    @Mock private AuthTokenService authTokenService;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOps;

    private AuthOAuthController controller;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        controller = new AuthOAuthController(authOAuthService, linkageConfirmService, authTokenService,
                new OAuthLoginStateService(redisTemplate));
        lenient().when(authTokenService.getAccessTokenExpirationSeconds()).thenReturn(900L);
        lenient().when(authTokenService.getRefreshTokenExpirationSeconds()).thenReturn(604800L);
    }

    private MockMvc mvc(boolean secure) {
        ReflectionTestUtils.setField(controller, "cookieSecure", secure);
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(new StaticMessageSource()))
                .build();
    }

    @Test
    @DisplayName("AC-1b: state の Cookie が無い→400 AUTH_090、プロバイダ交換もトークン発行もしない")
    void Cookie無しは400() throws Exception {
        mvc(false).perform(post("/api/v1/auth/oauth/GOOGLE").param("code", "c").param("state", "s1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("AUTH_090"));

        verify(authOAuthService, never()).loginWithOAuth(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("AC-1c: Cookie とクエリが一致し未使用→200。トークン Cookie と state 削除 Cookie が返る")
    void Cookieとクエリ一致は200() throws Exception {
        given(valueOps.getAndDelete("mannschaft:oauth_login_state:s1")).willReturn("1");
        given(authOAuthService.loginWithOAuth(anyString(), anyString(), anyString(), anyString()))
                .willAnswer(inv -> ApiResponse.of(new TokenResponse("acc", "ref", 900)));

        var result = mvc(false).perform(post("/api/v1/auth/oauth/GOOGLE").param("code", "c").param("state", "s1")
                        .header("User-Agent", "JUnit").cookie(new Cookie("oauth_login_state", "s1")))
                .andExpect(status().isOk())
                .andReturn();

        List<String> cookies = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        assertThat(cookies).anyMatch(c -> c.startsWith("access_token=acc"))
                .anyMatch(c -> c.startsWith("oauth_login_state=;") && c.contains("Max-Age=0"));
    }

    @Test
    @DisplayName("AC-1b: クエリと Cookie が不一致→400 AUTH_090")
    void 不一致は400() throws Exception {
        mvc(false).perform(post("/api/v1/auth/oauth/GOOGLE").param("code", "c").param("state", "attacker")
                        .cookie(new Cookie("oauth_login_state", "victim")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("AUTH_090"));
    }

    @Test
    @DisplayName("state 検証後にプロバイダ交換が失敗しても、例外は伝播し、state Cookie は削除される")
    void 交換失敗でもCookieは削除() throws Exception {
        given(valueOps.getAndDelete("mannschaft:oauth_login_state:s1")).willReturn("1");
        given(authOAuthService.loginWithOAuth(anyString(), anyString(), anyString(), anyString()))
                .willThrow(new BusinessException(AuthErrorCode.AUTH_027));

        var result = mvc(false).perform(post("/api/v1/auth/oauth/GOOGLE").param("code", "bad").param("state", "s1")
                        .header("User-Agent", "JUnit").cookie(new Cookie("oauth_login_state", "s1")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("AUTH_027"))
                .andReturn();

        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anyMatch(c -> c.startsWith("oauth_login_state=;") && c.contains("Max-Age=0"));
    }

    @Test
    @DisplayName("AC-1a: 認可 URL 取得の Cookie は HttpOnly・SameSite=Strict・Path・Max-Age=600。cookieSecure=true で Secure が付く")
    void 認可URL取得のCookie属性() throws Exception {
        given(authOAuthService.generateGoogleLoginAuthUrl(anyString())).willReturn("https://g/auth");

        String secure = mvc(true).perform(get("/api/v1/auth/oauth/google/auth-url"))
                .andExpect(status().isOk()).andReturn().getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(secure).startsWith("oauth_login_state=").contains("HttpOnly", "Secure", "SameSite=Strict",
                "Path=/api/v1/auth/oauth", "Max-Age=600");

        String plain = mvc(false).perform(get("/api/v1/auth/oauth/google/auth-url"))
                .andReturn().getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(plain).doesNotContain("Secure");
    }
}
