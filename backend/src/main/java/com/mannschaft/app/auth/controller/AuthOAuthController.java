package com.mannschaft.app.auth.controller;

import com.mannschaft.app.auth.service.AuthOAuthLinkageConfirmService;
import com.mannschaft.app.auth.dto.TokenResponse;
import com.mannschaft.app.auth.service.AuthOAuthService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.OAuthLoginStateService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * OAuth認証コントローラー。
 * OAuthプロバイダ連携によるログイン・アカウント連携確認のエンドポイントを提供する。
 *
 * <p><b>公開根拠（{@link IntentionallyPublic} クラス付与・凍結ストア該当 3 EP）</b>:
 * 本 Controller の全 Mapping エンドポイントは {@code SecurityConfig} で
 * {@code permitAll()} 済み。</p>
 *
 * <p><b>根拠</b>:
 * SecurityConfig — requestMatchers("/api/v1/auth/oauth/**").permitAll()
 * </p>
 *
 * <p><b>公開してよいと判断した理由</b>:
 * OAuth ログインは<b>認証を確立するための入口</b>であり、認証前に未認証で到達できなければ機能しない。資格情報（認可コード・ID
 * トークン）の検証は認証処理そのものが行う。
 * </p>
 *
 * <p>認可根治戦役 Wave5 監査済。レスポンス項目が将来増えた場合は公開の妥当性が崩れうるため、
 * 当該 DTO の変更時は本注釈の妥当性を再評価すること。</p>
 */
@IntentionallyPublic("/api/v1/auth/oauth/**")
@RestController
@RequestMapping("/api/v1/auth/oauth")
@Tag(name = "OAuth")
@RequiredArgsConstructor
public class AuthOAuthController {

    private final AuthOAuthService authOAuthService;
    /** 連携確認（TX を持たない入口。roles 解決を TX の外へ出す）。 */
    private final AuthOAuthLinkageConfirmService authOAuthLinkageConfirmService;
    private final AuthTokenService authTokenService;
    /** ログイン CSRF 対策の state（CMP-261121-1332）。 */
    private final OAuthLoginStateService oAuthLoginStateService;

    @Value("${mannschaft.cookie.secure:false}")
    private boolean cookieSecure;

    /**
     * Google OAuth 認証 URL を取得する。
     * 認証不要エンドポイント。フロントエンドはこの URL に遷移してOAuth認証フローを開始する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "OAuthログイン開始経路をGate状態にかかわらず維持するため")
    @GetMapping("/google/auth-url")
    @Operation(summary = "Google OAuth 認証URL取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Google OAuth 認証URL")
    // F10.9 第2回検分: OAuth の認可 URL（state 付き）は本人としてログインを始める材料のため、代理閲覧中は拒否する（SUPPORT_ACCESS_004）
    @SupportAccessDenied
    public ResponseEntity<ApiResponse<Map<String, String>>> getGoogleAuthUrl() {
        // 推測不能な state を発行し、認可 URL に載せると同時に本人のブラウザへ HttpOnly Cookie で束縛する
        String state = oAuthLoginStateService.issue();
        String authUrl = authOAuthService.generateGoogleLoginAuthUrl(state);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, stateCookie(state, 600).toString())
                .body(ApiResponse.of(Map.of("authUrl", authUrl)));
    }

    /**
     * OAuthプロバイダを使用してログインする。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "利用者の認証経路をGate状態にかかわらず維持するため")
    @PostMapping("/{provider}")
    @Operation(summary = "OAuthログイン")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "ログイン成功またはアカウント競合")
    public ResponseEntity<ApiResponse<?>> loginWithOAuth(
            @PathVariable String provider,
            @RequestParam String code,
            @RequestParam(required = false) String state,
            @CookieValue(name = OAuthLoginStateService.COOKIE_NAME, required = false) String cookieState,
            HttpServletRequest request,
            HttpServletResponse response) {

        // state が欠落・不一致・期限切れ・使用済みなら認可コードを交換する前に拒否する（トークンを発行しない）
        oAuthLoginStateService.verifyAndConsume(state, cookieState);
        // state は検証と同時に使用済みになるため、以降の成否にかかわらず Cookie を消す。
        // 例外は握りつぶさず従来どおり伝播させる（ヘッダーは例外応答にも残る）
        response.addHeader(HttpHeaders.SET_COOKIE, stateCookie("", 0).toString());
        String ipAddress = com.mannschaft.app.common.IpAddressUtils.getClientIp(request);
        String userAgent = request.getHeader("User-Agent");
        return withTokenCookies(authOAuthService.loginWithOAuth(
                provider, code, ipAddress, userAgent));
    }

    private ResponseCookie stateCookie(String value, long maxAgeSeconds) {
        return ResponseCookie.from(OAuthLoginStateService.COOKIE_NAME, value)
                .httpOnly(true)
                .secure(cookieSecure)
                .path("/api/v1/auth/oauth")
                .sameSite("Strict")
                .maxAge(maxAgeSeconds)
                .build();
    }

    /**
     * OAuth連携を確認する。連携トークンを検証し、アカウントを連携してトークンを発行する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "開始済みOAuth連携確認をGate状態にかかわらず完了するため")
    @PostMapping("/link/confirm")
    @Operation(summary = "OAuth連携確認")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "連携完了")
    public ResponseEntity<ApiResponse<?>> confirmOAuthLinkage(
            @RequestParam String token,
            HttpServletRequest request) {

        String ipAddress = com.mannschaft.app.common.IpAddressUtils.getClientIp(request);
        String userAgent = request.getHeader("User-Agent");
        return withTokenCookies(authOAuthLinkageConfirmService.confirmOAuthLinkage(token, ipAddress, userAgent));
    }

    /**
     * 実トークン（{@link TokenResponse}）が発行された応答にだけ access_token / refresh_token Cookie を付ける。
     * MFA 要求・連携競合の応答には付けない（HTTP ステータスではなくデータ型で判断）。本文のトークンは残す。
     */
    private ResponseEntity<ApiResponse<?>> withTokenCookies(ApiResponse<?> apiResponse) {
        if (apiResponse.getData() instanceof TokenResponse tokens
                && tokens.getAccessToken() != null && tokens.getRefreshToken() != null) {
            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE,
                            AuthTokenCookies.accessToken(tokens.getAccessToken(), cookieSecure,
                                    authTokenService.getAccessTokenExpirationSeconds()).toString(),
                            AuthTokenCookies.refreshToken(tokens.getRefreshToken(), cookieSecure,
                                    authTokenService.getRefreshTokenExpirationSeconds()).toString())
                    .body(apiResponse);
        }
        return ResponseEntity.ok(apiResponse);
    }
}
