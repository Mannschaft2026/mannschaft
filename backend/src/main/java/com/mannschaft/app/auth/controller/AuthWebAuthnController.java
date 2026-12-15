package com.mannschaft.app.auth.controller;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.auth.PasskeyManageReauthMethod;
import com.mannschaft.app.auth.ReauthPurpose;
import com.mannschaft.app.auth.service.Auth2faService;
import com.mannschaft.app.auth.service.AuthWebAuthnService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.dto.MessageResponse;
import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.PasskeyManageReauthMethodResponse;
import com.mannschaft.app.auth.dto.PasskeyManageReauthRequest;
import com.mannschaft.app.auth.dto.TokenResponse;
import com.mannschaft.app.auth.dto.UpdateWebAuthnCredentialRequest;
import com.mannschaft.app.auth.dto.WebAuthnCredentialResponse;
import com.mannschaft.app.auth.dto.WebAuthnLoginBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnLoginCompleteRequest;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginRequest;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteResponse;
import com.mannschaft.app.auth.dto.WebAuthnRegisterBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnRegisterCompleteRequest;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.time.Duration;
import com.mannschaft.app.common.SecurityUtils;

/**
 * WebAuthn（パスキー・FIDO2）コントローラー。
 * 資格情報の登録・ログイン・管理のエンドポイントを提供する。
 */
@RestController
@RequestMapping("/api/v1/auth/webauthn")
@Tag(name = "WebAuthn")
@RequiredArgsConstructor
public class AuthWebAuthnController {

    private static final int LOGIN_MAX_ATTEMPTS = 10;
    private static final Duration LOGIN_WINDOW = Duration.ofMinutes(1);

    private final AuthWebAuthnService authWebAuthnService;
    private final AuthTokenService authTokenService;
    private final Auth2faService auth2faService;

    @Value("${mannschaft.cookie.secure:false}")
    private boolean cookieSecure;

    /**
     * WebAuthn登録開始。チャレンジを生成して返す。
     *
     * <p>再認証（PASSKEY_MANAGE）済みのセッションに限る。未実施・期限切れ・別セッションは 403（AUTH_087）。</p>
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * {@code SecurityUtils.getCurrentUserId()} のみでチャレンジ保存キーを解決し、
     * リクエストに他人の識別子を指定する余地が無い。</p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみでチャレンジ保存先を解決する"
                    + "（AuthWebAuthnController#beginRegister）")
    @PostMapping("/register/begin")
    @Operation(summary = "WebAuthn登録開始")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "チャレンジ生成成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "403", description = "再認証が必要または期限切れ（AUTH_087）",
            content = @io.swagger.v3.oas.annotations.media.Content)
    public ResponseEntity<ApiResponse<WebAuthnRegisterBeginResponse>> beginRegister() {

        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(authWebAuthnService.beginRegister(userId, SecurityUtils.getCurrentSessionHash()));
    }

    /**
     * WebAuthn登録完了。再認証済みフラグを 1 回限りで消費する（無ければ 403 AUTH_087）。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * 新規資格情報は {@code SecurityUtils.getCurrentUserId()} 配下のチャレンジキーとの突合でのみ紐付けられ、
     * リクエストボディに紐付け先ユーザーを指定する項目は存在しない。</p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみで登録先ユーザーを解決する"
                    + "（AuthWebAuthnController#completeRegister）")
    @PostMapping("/register/complete")
    @Operation(summary = "WebAuthn登録完了")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "資格情報登録成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "403", description = "再認証が必要または期限切れ（AUTH_087）",
            content = @io.swagger.v3.oas.annotations.media.Content)
    public ResponseEntity<ApiResponse<MessageResponse>> completeRegister(
            @Valid @RequestBody WebAuthnRegisterCompleteRequest req) {

        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.status(HttpStatus.CREATED).body(
                authWebAuthnService.completeRegister(userId, SecurityUtils.getCurrentSessionHash(), req));
    }

    /**
     * WebAuthnログイン開始。登録済みcredential一覧とチャレンジを返す。
     *
     * <p><b>公開根拠（{@link IntentionallyPublic} メソッド付与）</b>:
     * 本エンドポイントは {@code SecurityConfig} で {@code permitAll()} 済み。</p>
     *
     * <p><b>根拠</b>:
     * SecurityConfig — requestMatchers("/api/v1/auth/webauthn/login/begin",
     * "/api/v1/auth/webauthn/login/complete").permitAll()
     * </p>
     *
     * <p><b>公開してよいと判断した理由</b>:
     * WebAuthn パスキーログインは<b>第一要素として未認証で呼ばれる</b>ため公開必須。チャレンジ・署名の検証は認証処理そのものが行う。
     * <b>クラス付与は不可</b>: 同クラスの register / reauthenticate / credentials
     * 系 7 メソッドは認証必須のためクラスへ貼ると誤った証跡になる。
     * </p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @IntentionallyPublic({
            "/api/v1/auth/webauthn/login/begin",
            "/api/v1/auth/webauthn/login/complete"
    })
    @PostMapping("/login/begin")
    @Operation(summary = "WebAuthnログイン開始")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "チャレンジ生成成功")
    public ResponseEntity<ApiResponse<WebAuthnLoginBeginResponse>> beginLogin(
            @RequestParam(required = false) String email, HttpServletRequest request) {

        String ipAddress = com.mannschaft.app.common.IpAddressUtils.getClientIp(request);
        authTokenService.checkRateLimit("mannschaft:auth:webauthn_login_begin:" + ipAddress,
                LOGIN_MAX_ATTEMPTS, LOGIN_WINDOW);
        return ResponseEntity.ok(authWebAuthnService.beginLogin(email));
    }

    /**
     * WebAuthnログイン完了。
     *
     * <p><b>公開根拠（{@link IntentionallyPublic} メソッド付与）</b>:
     * 本エンドポイントは {@code SecurityConfig} で {@code permitAll()} 済み。</p>
     *
     * <p><b>根拠</b>:
     * SecurityConfig — requestMatchers("/api/v1/auth/webauthn/login/begin",
     * "/api/v1/auth/webauthn/login/complete").permitAll()
     * </p>
     *
     * <p><b>公開してよいと判断した理由</b>:
     * WebAuthn パスキーログインは<b>第一要素として未認証で呼ばれる</b>ため公開必須。チャレンジ・署名の検証は認証処理そのものが行う。
     * <b>クラス付与は不可</b>: 同クラスの register / reauthenticate / credentials
     * 系 7 メソッドは認証必須のためクラスへ貼ると誤った証跡になる。
     * </p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @IntentionallyPublic({
            "/api/v1/auth/webauthn/login/begin",
            "/api/v1/auth/webauthn/login/complete"
    })
    @PostMapping("/login/complete")
    @Operation(summary = "WebAuthnログイン完了")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "ログイン成功")
    public ResponseEntity<ApiResponse<TokenResponse>> completeLogin(
            @Valid @RequestBody WebAuthnLoginCompleteRequest req,
            HttpServletRequest request) {

        String ipAddress = com.mannschaft.app.common.IpAddressUtils.getClientIp(request);
        String userAgent = request.getHeader("User-Agent");
        // 開始と完了を別窓にし、一度の認証でレート回数を二重に消費しない。
        authTokenService.checkRateLimit("mannschaft:auth:webauthn_login_complete:" + ipAddress,
                LOGIN_MAX_ATTEMPTS, LOGIN_WINDOW);
        ApiResponse<TokenResponse> response = authWebAuthnService.completeLogin(req, ipAddress, userAgent);
        TokenResponse tokens = response.getData();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE,
                        AuthTokenCookies.accessToken(tokens.getAccessToken(), cookieSecure,
                                authTokenService.getAccessTokenExpirationSeconds()).toString(),
                        AuthTokenCookies.refreshToken(tokens.getRefreshToken(), cookieSecure,
                                authTokenService.getRefreshTokenExpirationSeconds()).toString())
                .body(response);
    }

    /**
     * WebAuthn 再認証開始（F18 提示モード追加保護 設計書 §9.6 / パスキー登録・削除 CMP-261021-1338）。
     *
     * <p>認証済みユーザー本人を対象に、用途（{@code purpose}）に束ねた再認証用チャレンジを発行する。
     * AT/RT は発行されない。完了 API がフラグだけを 5 分 TTL で記録する。
     * レート制限は {@link com.mannschaft.app.auth.AuthWebAuthnReauthRateLimitFilter} で 10/分。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * {@code SecurityUtils.getCurrentUserId()} のみでチャレンジ保存キーを解決する。</p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみでチャレンジ保存先を解決する"
                    + "（AuthWebAuthnController#beginReauthenticate）")
    @PostMapping("/reauthenticate-begin")
    @Operation(summary = "WebAuthn 再認証開始（用途: POINTCARD_PRESENT / PASSKEY_MANAGE）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "チャレンジ生成成功")
    public ResponseEntity<ApiResponse<WebAuthnReauthenticateBeginResponse>> beginReauthenticate(
            @Valid @RequestBody(required = false) WebAuthnReauthenticateBeginRequest req) {
        Long userId = SecurityUtils.getCurrentUserId();
        ReauthPurpose purpose = req == null ? ReauthPurpose.POINTCARD_PRESENT : req.getPurpose();
        if (purpose == ReauthPurpose.PASSKEY_REGISTER
                && auth2faService.resolvePasskeyManageReauthMethod(userId, true) != PasskeyManageReauthMethod.PASSKEY) {
            throw new BusinessException(AuthErrorCode.AUTH_080);
        }
        return ResponseEntity.ok(authWebAuthnService.beginReauthenticate(
                userId, SecurityUtils.getCurrentSessionHash(), purpose));
    }

    /** 既存 F18 クライアントの本文なし開始は POINTCARD_PRESENT として互換受理する。 */
    public ResponseEntity<ApiResponse<WebAuthnReauthenticateBeginResponse>> beginReauthenticate() {
        return beginReauthenticate(null);
    }

    /**
     * WebAuthn 再認証完了。
     *
     * <p>署名検証（UV・UP 必須）+ sign_count 判定 + 「再認証済みフラグ」を 5 分 TTL で記録。
     * フラグは用途・ユーザー・再認証したセッションに束縛される。
     * <strong>AT/RT は再発行しない</strong>。提示モード開始 / パスキー登録・削除が本フラグを 1 回限りで消費する。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * {@code SecurityUtils.getCurrentUserId()} のみでチャレンジ・再認証フラグの対象を解決する。</p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみで再認証対象ユーザーを解決する"
                    + "（AuthWebAuthnController#completeReauthenticate）")
    @PostMapping("/reauthenticate-complete")
    @Operation(summary = "WebAuthn 再認証完了")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "再認証成功")
    public ResponseEntity<ApiResponse<WebAuthnReauthenticateCompleteResponse>> completeReauthenticate(
            @Valid @RequestBody WebAuthnReauthenticateCompleteRequest req) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(authWebAuthnService.completeReauthenticate(
                userId, SecurityUtils.getCurrentSessionHash(), req));
    }

    /**
     * パスキー登録・削除前の再認証手段を返す（パスキー保有→PASSKEY / パスワードあり→PASSWORD
     * （2FA 有効なら PASSWORD_AND_SECOND_FACTOR）/ いずれも無し→EMAIL_OTP）。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * {@code SecurityUtils.getCurrentUserId()} のみで対象ユーザーを解決する。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみで対象ユーザーを解決する"
                    + "（AuthWebAuthnController#getReauthenticateMethod）")
    @GetMapping("/reauthenticate-method")
    @Operation(summary = "パスキー登録・削除前の再認証手段取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<PasskeyManageReauthMethodResponse>> getReauthenticateMethod(
            @RequestParam(defaultValue = "false") boolean forRegistration) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(
                new PasskeyManageReauthMethodResponse(forRegistration
                        ? auth2faService.resolvePasskeyManageReauthMethod(userId, true)
                        : auth2faService.resolvePasskeyManageReauthMethod(userId))));
    }

    /**
     * パスキー登録・削除前の再認証（パスワード／パスワード＋2FA 要素／メールOTP 経路）。
     * 成功すると用途 PASSKEY_MANAGE の再認証済みフラグを、このセッションに限り 5 分 TTL で立てる。
     * 登録専用の場合は PASSKEY_REGISTER を使用する。5 回/15 分のレート制限、失敗は 400 AUTH_080。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * {@code SecurityUtils.getCurrentUserId()} のみで対象ユーザーを解決する。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみで再認証対象ユーザーを解決する"
                    + "（AuthWebAuthnController#reauthenticateByFactor）")
    @PostMapping("/reauthenticate-factor")
    @Operation(summary = "パスキー登録・削除前の再認証（パスワード／2FA／メールOTP）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "再認証成功")
    public ResponseEntity<ApiResponse<WebAuthnReauthenticateCompleteResponse>> reauthenticateByFactor(
            @Valid @RequestBody PasskeyManageReauthRequest req,
            @RequestParam(defaultValue = "false") boolean forRegistration) {
        Long userId = SecurityUtils.getCurrentUserId();
        String sessionHash = SecurityUtils.getCurrentSessionHash();
        return ResponseEntity.ok(forRegistration
                ? auth2faService.reauthenticateForPasskeyManage(userId, sessionHash, req, true)
                : auth2faService.reauthenticateForPasskeyManage(userId, sessionHash, req));
    }

    /**
     * パスキー登録・削除前の再認証用に本人確認用メールOTP を送る（手段が EMAIL_OTP の利用者のみ。それ以外は 400 AUTH_080）。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * {@code SecurityUtils.getCurrentUserId()} のみで送信先（本人の登録アドレス）を解決する。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみで送信先（本人の登録アドレス）を解決する"
                    + "（AuthWebAuthnController#sendReauthenticateEmailOtp）")
    @PostMapping("/reauthenticate-email-otp")
    @Operation(summary = "パスキー登録・削除前の再認証用メールOTP送信")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "送信成功")
    public ResponseEntity<ApiResponse<MfaEmailSendResponse>> sendReauthenticateEmailOtp(
            @RequestParam(defaultValue = "false") boolean forRegistration) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(forRegistration ? auth2faService.sendPasskeyRegistrationEmailOtp(userId)
                : auth2faService.sendPasskeyManageReauthEmailOtp(userId));
    }

    /**
     * 登録済みWebAuthn資格情報一覧取得。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.SelfScopedEndpoint} メソッド付与）</b>:
     * {@code SecurityUtils.getCurrentUserId()} のみを検索条件に用いる
     * （{@code AuthWebAuthnService#getCredentials} が {@code findByUserId(userId)} のみで解決）。</p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @SelfScopedEndpoint(
            "SecurityUtils.getCurrentUserId() のみで検索対象ユーザーを解決する"
                    + "（AuthWebAuthnController#getCredentials）")
    @GetMapping("/credentials")
    @Operation(summary = "WebAuthn資格情報一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<WebAuthnCredentialResponse>>> getCredentials() {

        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(authWebAuthnService.getCredentials(userId));
    }

    /**
     * WebAuthn資格情報のデバイス名更新。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.AuthorizedInService} メソッド付与）</b>:
     * {@code AuthWebAuthnService#updateCredentialName} がパス変数 {@code id} で
     * {@code WebAuthnCredentialEntity} を取得し、{@code credential.getUserId().equals(userId)} で
     * 所有者が呼出ユーザーであることを検証してから改名する。</p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @AuthorizedInService
    @PatchMapping("/credentials/{id}")
    @Operation(summary = "WebAuthn資格情報デバイス名更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<WebAuthnCredentialResponse>> updateCredentialName(
            @PathVariable Long id,
            @Valid @RequestBody UpdateWebAuthnCredentialRequest req) {

        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(authWebAuthnService.updateCredentialName(userId, id, req));
    }

    /**
     * WebAuthn資格情報削除。登録と同じ再認証済みフラグを 1 回限りで消費する（無ければ 403 AUTH_087）。
     *
     * <p><b>認可方式（{@link com.mannschaft.app.common.security.AuthorizedInService} メソッド付与）</b>:
     * {@code AuthWebAuthnService#deleteCredential} がパス変数 {@code id} で
     * {@code WebAuthnCredentialEntity} を取得し、{@code credential.getUserId().equals(userId)} で
     * 所有者が呼出ユーザーであることを検証してから削除する。</p>
     *
     * <p>認可根治戦役 Wave5 監査済。</p>
     */
    @AuthorizedInService
    @DeleteMapping("/credentials/{id}")
    @Operation(summary = "WebAuthn資格情報削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "403", description = "再認証が必要または期限切れ（AUTH_087）",
            content = @io.swagger.v3.oas.annotations.media.Content)
    public ResponseEntity<Void> deleteCredential(@PathVariable Long id) {

        Long userId = SecurityUtils.getCurrentUserId();
        authWebAuthnService.deleteCredential(userId, SecurityUtils.getCurrentSessionHash(), id);
        return ResponseEntity.noContent().build();
    }
}
