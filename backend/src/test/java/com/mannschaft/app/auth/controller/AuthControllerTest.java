package com.mannschaft.app.auth.controller;

import com.mannschaft.app.auth.dto.BackupCodesResponse;
import com.mannschaft.app.auth.MfaVerificationMethod;
import com.mannschaft.app.auth.PasskeyManageReauthMethod;
import com.mannschaft.app.auth.ReauthPurpose;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.auth.dto.MessageResponse;
import com.mannschaft.app.auth.dto.MfaLoginTokenResponse;
import com.mannschaft.app.auth.dto.TokenResponse;
import com.mannschaft.app.auth.dto.TotpSetupResponse;
import com.mannschaft.app.auth.dto.UpdateWebAuthnCredentialRequest;
import com.mannschaft.app.auth.dto.ValidateTotpLoginRequest;
import com.mannschaft.app.auth.dto.VerifyTotpRequest;
import com.mannschaft.app.auth.dto.WebAuthnCredentialResponse;
import com.mannschaft.app.auth.dto.WebAuthnLoginBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnLoginCompleteRequest;
import com.mannschaft.app.auth.dto.WebAuthnRegisterBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnRegisterCompleteRequest;
import com.mannschaft.app.auth.guardianship.AuthenticationCriticalOperationGuard;
import com.mannschaft.app.auth.service.Auth2faService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.AuthOAuthService;
import com.mannschaft.app.auth.service.AuthWebAuthnService;
import com.mannschaft.app.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

/**
 * 認証コントローラー群の単体テスト。
 * SecurityContextHolder を設定してコントローラーを直接呼び出す。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("認証コントローラー 単体テスト")
class AuthControllerTest {

    private static final Long USER_ID = 1L;
    private static final Long CREDENTIAL_ID = 10L;
    private static final String SESSION_HASH = SessionHashUtil.hash("controller-test-jti");

    @BeforeEach
    void setUp() {
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of());
        // SecurityUtils.getCurrentSessionHash() の入力（再認証フラグを束ねるセッション）
        authentication.setDetails(java.util.Map.of("jti", "controller-test-jti"));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ========================================
    // Auth2faController
    // ========================================

    @Nested
    @DisplayName("Auth2faController")
    class TwoFaControllerTests {

        @Mock
        private Auth2faService auth2faService;

        @Mock
        private AuthTokenService authTokenService;

        /** F08.9 P3b: Auth2faController の新依存（mock は assertNotActingAs() を素通しする）。 */
        @Mock
        private AuthenticationCriticalOperationGuard authenticationCriticalOperationGuard;

        @InjectMocks
        private Auth2faController auth2faController;

        @Test
        @DisplayName("正常系: TOTP設定開始が201で返る")
        void setupTotp_正常_201() {
            // Given
            TotpSetupResponse setup = new TotpSetupResponse("SECRET123", "otpauth://totp/...");
            given(auth2faService.setupTotp(USER_ID)).willReturn(ApiResponse.of(setup));

            // When
            ResponseEntity<ApiResponse<TotpSetupResponse>> response = auth2faController.setupTotp();

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(response.getBody().getData().getSecret()).isEqualTo("SECRET123");
            verify(auth2faService).setupTotp(USER_ID);
        }

        @Test
        @DisplayName("正常系: TOTP検証・有効化が200で返る")
        void verifyTotpSetup_正常_200() {
            // Given
            BackupCodesResponse backupCodes = new BackupCodesResponse(
                    List.of("12345678", "23456789", "34567890", "45678901",
                            "56789012", "67890123", "78901234", "89012345"));
            given(auth2faService.verifyTotpSetup(eq(USER_ID), anyString()))
                    .willReturn(ApiResponse.of(backupCodes));

            VerifyTotpRequest req = new VerifyTotpRequest("123456");

            // When
            ResponseEntity<ApiResponse<BackupCodesResponse>> response = auth2faController.verifyTotpSetup(req);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getBackupCodes()).hasSize(8);
        }

        @Test
        @DisplayName("正常系: TOTPログイン検証が200で返る")
        void validateTotp_正常_200() {
            // Given
            // CMP-261012-0910: validate は validateMfaLogin（TOTP/BACKUP_CODE/EMAIL 共通）へ集約。
            // 旧形式 {mfaSessionToken, totpCode} は method=TOTP・code=totpCode に解決される。
            TokenResponse token = new TokenResponse("access-token", "refresh-token", 3600);
            given(auth2faService.validateMfaLogin(eq("mfa-session-token"), eq(MfaVerificationMethod.TOTP),
                    eq("123456"), any(), any()))
                    .willReturn(ApiResponse.of(new MfaLoginTokenResponse(token, MfaVerificationMethod.TOTP, null)));
            given(authTokenService.getRefreshTokenExpirationSeconds()).willReturn(604800L);

            ValidateTotpLoginRequest req = new ValidateTotpLoginRequest("mfa-session-token", "123456");

            // When
            ResponseEntity<ApiResponse<MfaLoginTokenResponse>> response = auth2faController.validateTotp(
                    req, mock(HttpServletRequest.class));

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getAccessToken()).isEqualTo("access-token");
            assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
                    .anySatisfy(cookie -> assertThat(cookie)
                            .contains("access_token=access-token", "HttpOnly", "SameSite=Strict"))
                    .anySatisfy(cookie -> assertThat(cookie)
                            .contains("refresh_token=refresh-token", "HttpOnly", "SameSite=Strict"));
        }

        @Test
        @DisplayName("正常系: バックアップコード再生成が200で返る")
        void regenerateBackupCodes_正常_200() {
            // Given
            BackupCodesResponse backupCodes = new BackupCodesResponse(
                    List.of("11111111", "22222222", "33333333", "44444444",
                            "55555555", "66666666", "77777777", "88888888"));
            given(auth2faService.regenerateBackupCodes(USER_ID, null)).willReturn(ApiResponse.of(backupCodes));

            // When
            ResponseEntity<ApiResponse<BackupCodesResponse>> response = auth2faController.regenerateBackupCodes(null);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getBackupCodes()).hasSize(8);
        }

        @Test
        @DisplayName("正常系: MFAリカバリー要求が200で返る")
        void requestMfaRecovery_正常_200() {
            // Given
            MessageResponse message = MessageResponse.of("リカバリーメールを送信しました");
            given(auth2faService.requestMfaRecovery("mfa-session-token"))
                    .willReturn(ApiResponse.of(message));

            // When
            ResponseEntity<ApiResponse<MessageResponse>> response =
                    auth2faController.requestMfaRecovery(null, "mfa-session-token");

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getMessage()).contains("リカバリーメール");
        }

        @Test
        @DisplayName("正常系: MFAリカバリー確認が200で返る")
        void confirmMfaRecovery_正常_200() {
            // Given
            TokenResponse token = new TokenResponse("recovery-access-token", "refresh-token", 3600);
            given(auth2faService.confirmMfaRecovery("recovery-token", "203.0.113.9", "RecoveryBrowser/1.0"))
                    .willReturn(ApiResponse.of(token));
            org.springframework.mock.web.MockHttpServletRequest request =
                    new org.springframework.mock.web.MockHttpServletRequest();
            request.setRemoteAddr("203.0.113.9");
            request.addHeader("User-Agent", "RecoveryBrowser/1.0");

            // When
            ResponseEntity<ApiResponse<TokenResponse>> response =
                    auth2faController.confirmMfaRecovery(null, "recovery-token", request);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getAccessToken()).isEqualTo("recovery-access-token");
            // CMP-261021-1345: 回復確認の要求元 ip/UA を発行へ渡す（渡さないとセッション一覧が「不明なデバイス」になる）
            verify(auth2faService).confirmMfaRecovery("recovery-token", "203.0.113.9", "RecoveryBrowser/1.0");
        }
    }

    // ========================================
    // AuthWebAuthnController
    // ========================================

    @Nested
    @DisplayName("AuthWebAuthnController")
    class WebAuthnControllerTests {

        @Mock
        private AuthWebAuthnService authWebAuthnService;

        @Mock
        private AuthTokenService authTokenService;

        @Mock
        private Auth2faService auth2faService;

        @InjectMocks
        private AuthWebAuthnController authWebAuthnController;

        @Test
        @DisplayName("正常系: WebAuthn登録開始が200で返る")
        void beginRegister_正常_200() {
            // Given
            WebAuthnRegisterBeginResponse beginResponse = new WebAuthnRegisterBeginResponse(
                    "challenge-abc", "mannschaft.app", "Mannschaft", USER_ID, "yamada");
            given(authWebAuthnService.beginRegister(USER_ID, SESSION_HASH)).willReturn(ApiResponse.of(beginResponse));

            // When
            ResponseEntity<ApiResponse<WebAuthnRegisterBeginResponse>> response =
                    authWebAuthnController.beginRegister();

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getChallenge()).isEqualTo("challenge-abc");
            assertThat(response.getBody().getData().getRpId()).isEqualTo("mannschaft.app");
        }

        @Test
        @DisplayName("正常系: WebAuthn登録完了が201で返る")
        void completeRegister_正常_201() {
            // Given
            MessageResponse message = MessageResponse.of("WebAuthn資格情報を登録しました");
            WebAuthnRegisterCompleteRequest req = new WebAuthnRegisterCompleteRequest(
                    "cred-id", "attestation-obj", "client-data-json",
                    "public-key", "My MacBook", "aaguid-123");
            given(authWebAuthnService.completeRegister(USER_ID, SESSION_HASH, req)).willReturn(ApiResponse.of(message));

            // When
            ResponseEntity<ApiResponse<MessageResponse>> response =
                    authWebAuthnController.completeRegister(req);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(response.getBody().getData().getMessage()).contains("登録しました");
        }

        @Test
        @DisplayName("正常系: WebAuthnログイン開始が200で返る")
        void beginLogin_正常_200() {
            // Given
            WebAuthnLoginBeginResponse beginResponse = new WebAuthnLoginBeginResponse(
                    "login-challenge", "mannschaft.app", List.of("cred-id-1"), 300000L);
            given(authWebAuthnService.beginLogin("test@example.com"))
                    .willReturn(ApiResponse.of(beginResponse));

            // When
            ResponseEntity<ApiResponse<WebAuthnLoginBeginResponse>> response =
                    authWebAuthnController.beginLogin("test@example.com",
                            new MockHttpServletRequest());

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getChallenge()).isEqualTo("login-challenge");
            assertThat(response.getBody().getData().getAllowCredentials()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: WebAuthnログイン完了が200で返る")
        void completeLogin_正常_200() {
            // Given
            TokenResponse token = new TokenResponse("webauthn-access", "refresh-token", 3600);
            WebAuthnLoginCompleteRequest req = new WebAuthnLoginCompleteRequest(
                    "cred-id", "auth-data", "client-data", "signature", 6L);
            HttpServletRequest httpRequest = mock(HttpServletRequest.class, withSettings().strictness(org.mockito.quality.Strictness.LENIENT));
            given(httpRequest.getHeader("X-Forwarded-For")).willReturn(null);
            given(httpRequest.getHeader("X-Real-IP")).willReturn(null);
            given(httpRequest.getRemoteAddr()).willReturn("127.0.0.1");
            given(httpRequest.getHeader("User-Agent")).willReturn("Mozilla/5.0");
            given(authWebAuthnService.completeLogin(eq(req), anyString(), anyString()))
                    .willReturn(ApiResponse.of(token));

            // When
            ResponseEntity<ApiResponse<TokenResponse>> response =
                    authWebAuthnController.completeLogin(req, httpRequest);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getAccessToken()).isEqualTo("webauthn-access");
        }

        @Test
        @DisplayName("正常系: WebAuthn資格情報一覧が200で返る")
        void getCredentials_正常_200() {
            // Given
            WebAuthnCredentialResponse cred = new WebAuthnCredentialResponse(
                    CREDENTIAL_ID, "cred-id", "My MacBook", "aaguid-123", null, null);
            given(authWebAuthnService.getCredentials(USER_ID))
                    .willReturn(ApiResponse.of(List.of(cred)));

            // When
            ResponseEntity<ApiResponse<List<WebAuthnCredentialResponse>>> response =
                    authWebAuthnController.getCredentials();

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData()).hasSize(1);
            assertThat(response.getBody().getData().get(0).getDeviceName()).isEqualTo("My MacBook");
        }

        @Test
        @DisplayName("正常系: WebAuthn資格情報デバイス名更新が200で返る")
        void updateCredentialName_正常_200() {
            // Given
            UpdateWebAuthnCredentialRequest req = new UpdateWebAuthnCredentialRequest("New Device");
            WebAuthnCredentialResponse cred = new WebAuthnCredentialResponse(
                    CREDENTIAL_ID, "cred-id", "New Device", "aaguid-123", null, null);
            given(authWebAuthnService.updateCredentialName(USER_ID, CREDENTIAL_ID, req))
                    .willReturn(ApiResponse.of(cred));

            // When
            ResponseEntity<ApiResponse<WebAuthnCredentialResponse>> response =
                    authWebAuthnController.updateCredentialName(CREDENTIAL_ID, req);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getDeviceName()).isEqualTo("New Device");
        }

        @Test
        @DisplayName("正常系: WebAuthn資格情報削除が204で返る")
        void deleteCredential_正常_204() {
            // When
            ResponseEntity<Void> response = authWebAuthnController.deleteCredential(CREDENTIAL_ID);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            verify(authWebAuthnService).deleteCredential(USER_ID, SESSION_HASH, CREDENTIAL_ID);
        }

        // ──────────────────────────────────────────────
        // 認可根治戦役 Wave5 ロットB — 自己スコープ契約テスト
        // AuthWebAuthnController#beginReauthenticate / AuthWebAuthnController#completeReauthenticate
        //
        // SecurityContextHolder に設定した USER_ID と厳密一致するスタブでのみ応答するため、
        // 呼び出しが失敗せず値を検証できること自体が「対象ユーザーは認証主体のみで解決される」
        // ことの証跡になる（他ユーザーIDが紛れ込めば未スタブ呼び出しとして失敗する）。
        // ──────────────────────────────────────────────

        @Test
        @DisplayName("正常系: WebAuthn再認証開始は認証主体の userId のみで解決される"
                + "（AuthWebAuthnController#beginReauthenticate）")
        void beginReauthenticate_targetsOnlyAuthenticatedUser() {
            var beginResponse = new com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse(
                    "reauth-challenge", "mannschaft.app", List.of("cred-id-1"), USER_ID, 300000L);
            given(authWebAuthnService.beginReauthenticate(USER_ID, SESSION_HASH, ReauthPurpose.PASSKEY_MANAGE))
                    .willReturn(ApiResponse.of(beginResponse));

            ResponseEntity<ApiResponse<com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse>> response =
                    authWebAuthnController.beginReauthenticate(
                            new com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginRequest(ReauthPurpose.PASSKEY_MANAGE));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getUserId()).isEqualTo(USER_ID);
            verify(authWebAuthnService).beginReauthenticate(USER_ID, SESSION_HASH, ReauthPurpose.PASSKEY_MANAGE);
        }

        @Test
        @DisplayName("正常系: WebAuthn再認証完了は認証主体の userId のみで解決される"
                + "（AuthWebAuthnController#completeReauthenticate）")
        void completeReauthenticate_targetsOnlyAuthenticatedUser() {
            var req = new com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest(
                    "cred-id", "auth-data", "client-data", "signature", 7L);
            var completeResponse = new com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteResponse(
                    java.time.OffsetDateTime.now().plusMinutes(5));
            given(authWebAuthnService.completeReauthenticate(eq(USER_ID), eq(SESSION_HASH), eq(req)))
                    .willReturn(ApiResponse.of(completeResponse));

            ResponseEntity<ApiResponse<com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteResponse>> response =
                    authWebAuthnController.completeReauthenticate(req);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(authWebAuthnService).completeReauthenticate(USER_ID, SESSION_HASH, req);
        }

        @Test
        @DisplayName("正常系: 再認証手段は認証主体の userId のみで解決される（AuthWebAuthnController#getReauthenticateMethod）")
        void getReauthenticateMethod_targetsOnlyAuthenticatedUser() {
            given(auth2faService.resolvePasskeyManageReauthMethod(USER_ID))
                    .willReturn(PasskeyManageReauthMethod.EMAIL_OTP);

            var response = authWebAuthnController.getReauthenticateMethod(false);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().getData().getMethod()).isEqualTo(PasskeyManageReauthMethod.EMAIL_OTP);
        }

        @Test
        @DisplayName("正常系: 再認証用メールOTP送信は認証主体の userId のみで解決される"
                + "（AuthWebAuthnController#sendReauthenticateEmailOtp）")
        void sendReauthenticateEmailOtp_targetsOnlyAuthenticatedUser() {
            var sendResponse = new com.mannschaft.app.auth.dto.MfaEmailSendResponse("a***@example.com", 600, 60);
            given(auth2faService.sendPasskeyManageReauthEmailOtp(USER_ID))
                    .willReturn(ApiResponse.of(sendResponse));

            var response = authWebAuthnController.sendReauthenticateEmailOtp(false);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(auth2faService).sendPasskeyManageReauthEmailOtp(USER_ID);
        }

        @Test
        @DisplayName("正常系: パスワード等の再認証は認証主体の userId と現在のセッションで解決される"
                + "（AuthWebAuthnController#reauthenticateByFactor）")
        void reauthenticateByFactor_targetsOnlyAuthenticatedUserAndSession() {
            var req = new com.mannschaft.app.auth.dto.PasskeyManageReauthRequest("pw", null, null);
            var completeResponse = new com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteResponse(
                    java.time.OffsetDateTime.now().plusMinutes(5));
            given(auth2faService.reauthenticateForPasskeyManage(USER_ID, SESSION_HASH, req))
                    .willReturn(ApiResponse.of(completeResponse));

            var response = authWebAuthnController.reauthenticateByFactor(req, false);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            verify(auth2faService).reauthenticateForPasskeyManage(USER_ID, SESSION_HASH, req);
        }
    }

    // ========================================
    // AuthOAuthController
    // ========================================

    @Nested
    @DisplayName("AuthOAuthController")
    class OAuthControllerTests {

        @Mock
        private AuthOAuthService authOAuthService;

        @Mock
        private com.mannschaft.app.auth.service.AuthOAuthLinkageConfirmService authOAuthLinkageConfirmService;

        @Mock
        private com.mannschaft.app.auth.service.AuthTokenService authTokenService;

        @Mock
        private com.mannschaft.app.auth.service.OAuthLoginStateService oAuthLoginStateService;

        @InjectMocks
        private AuthOAuthController authOAuthController;

        @Test
        @DisplayName("正常系: OAuthログインが200で返る")
        void loginWithOAuth_正常_200() {
            // Given
            TokenResponse token = new TokenResponse("oauth-access", "refresh-token", 3600);
            HttpServletRequest httpRequest = mock(HttpServletRequest.class, withSettings().strictness(org.mockito.quality.Strictness.LENIENT));
            given(httpRequest.getHeader("X-Forwarded-For")).willReturn(null);
            given(httpRequest.getHeader("X-Real-IP")).willReturn(null);
            given(httpRequest.getRemoteAddr()).willReturn("127.0.0.1");
            given(httpRequest.getHeader("User-Agent")).willReturn("Mozilla/5.0");
            given(authTokenService.getAccessTokenExpirationSeconds()).willReturn(900L);
            given(authTokenService.getRefreshTokenExpirationSeconds()).willReturn(604800L);
            org.mockito.Mockito.doReturn(ApiResponse.of(token))
                    .when(authOAuthService).loginWithOAuth(anyString(), anyString(), anyString(), anyString());

            jakarta.servlet.http.HttpServletResponse httpResponse = mock(jakarta.servlet.http.HttpServletResponse.class);

            // When
            ResponseEntity<ApiResponse<?>> response =
                    authOAuthController.loginWithOAuth("GOOGLE", "auth-code", "st", "st", httpRequest, httpResponse);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getHeaders().get(org.springframework.http.HttpHeaders.SET_COOKIE))
                    .hasSize(2)
                    .anyMatch(c -> c.startsWith("access_token=oauth-access") && c.contains("Max-Age=900"))
                    .anyMatch(c -> c.startsWith("refresh_token=refresh-token") && c.contains("Max-Age=604800"));
            verify(authOAuthService).loginWithOAuth(eq("GOOGLE"), eq("auth-code"), anyString(), anyString());
            // AC-1c: state 検証を通り、使用済みの state Cookie が削除される
            verify(oAuthLoginStateService).verifyAndConsume("st", "st");
            verify(httpResponse).addHeader(eq(org.springframework.http.HttpHeaders.SET_COOKIE),
                    org.mockito.ArgumentMatchers.argThat(c -> c.startsWith("oauth_login_state=;") && c.contains("Max-Age=0")));
        }

        @Test
        @DisplayName("AC-1b: state 検証に失敗したらプロバイダ呼び出し・トークン発行をしない")
        void loginWithOAuth_state不正_トークン発行なし() {
            HttpServletRequest httpRequest = mock(HttpServletRequest.class);
            org.mockito.Mockito.doThrow(new com.mannschaft.app.common.BusinessException(
                            com.mannschaft.app.auth.AuthErrorCode.AUTH_090))
                    .when(oAuthLoginStateService).verifyAndConsume(null, null);

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            authOAuthController.loginWithOAuth("GOOGLE", "auth-code", null, null, httpRequest, mock(jakarta.servlet.http.HttpServletResponse.class)))
                    .isInstanceOf(com.mannschaft.app.common.BusinessException.class);

            org.mockito.Mockito.verifyNoInteractions(authOAuthService);
        }

        @Test
        @DisplayName("AC-1a: 認可 URL 取得で state を発行し、URL に載せ、HttpOnly Cookie で本人のブラウザへ束縛する")
        void getGoogleAuthUrl_stateをCookieへ束縛() {
            given(oAuthLoginStateService.issue()).willReturn("issued-state");
            given(authOAuthService.generateGoogleLoginAuthUrl("issued-state")).willReturn("https://g/auth?state=issued-state");

            ResponseEntity<ApiResponse<java.util.Map<String, String>>> response = authOAuthController.getGoogleAuthUrl();

            assertThat(response.getBody().getData()).containsEntry("authUrl", "https://g/auth?state=issued-state");
            assertThat(response.getHeaders().get(org.springframework.http.HttpHeaders.SET_COOKIE))
                    .singleElement()
                    .satisfies(c -> assertThat(c).startsWith("oauth_login_state=issued-state")
                            .contains("HttpOnly").contains("SameSite=Strict").contains("Max-Age=600"));
        }

        @Test
        @DisplayName("正常系: OAuth連携確認が200で返る")
        void confirmOAuthLinkage_正常_200() {
            // Given
            TokenResponse token = new TokenResponse("link-access", "refresh-token", 3600);
            HttpServletRequest httpRequest = mock(HttpServletRequest.class, withSettings().strictness(org.mockito.quality.Strictness.LENIENT));
            given(httpRequest.getRemoteAddr()).willReturn("127.0.0.1");
            given(httpRequest.getHeader("User-Agent")).willReturn("Mozilla/5.0");
            given(authTokenService.getAccessTokenExpirationSeconds()).willReturn(900L);
            given(authTokenService.getRefreshTokenExpirationSeconds()).willReturn(604800L);
            org.mockito.Mockito.doReturn(ApiResponse.of(token))
                    .when(authOAuthLinkageConfirmService).confirmOAuthLinkage(eq("link-token"), anyString(), anyString());

            // When
            ResponseEntity<ApiResponse<?>> response =
                    authOAuthController.confirmOAuthLinkage("link-token", httpRequest);

            // Then
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getHeaders().get(org.springframework.http.HttpHeaders.SET_COOKIE)).hasSize(2);
            verify(authOAuthLinkageConfirmService).confirmOAuthLinkage(eq("link-token"), anyString(), anyString());
        }
    }
}
