package com.mannschaft.app.auth;

import com.mannschaft.app.auth.service.OAuthLoginStateService;
import jakarta.servlet.http.Cookie;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * OAuth ログイン（{@code POST /api/v1/auth/oauth/{provider}}）の統合テスト用 state ヘルパー（CMP-261121-1332）。
 *
 * <p>本番は state 必須（クエリ・Cookie・保存記録の 3 者一致）のため、テストでも本番と同じ
 * {@link OAuthLoginStateService#issue()} で正しい state を発行し、クエリと Cookie の両方へ付ける。
 * 検証を緩めるためのバイパスではない（state を付けない呼び出しは本番どおり AUTH_090 で拒否される）。</p>
 */
public final class OAuthLoginStateTestSupport {

    private OAuthLoginStateTestSupport() {
    }

    /** 新しい state を発行し、クエリ {@code state} と Cookie の両方に付けたリクエストを返す。 */
    public static MockHttpServletRequestBuilder withValidState(
            MockHttpServletRequestBuilder builder, OAuthLoginStateService stateService) {
        String state = stateService.issue();
        return builder.param("state", state)
                .cookie(new Cookie(OAuthLoginStateService.COOKIE_NAME, state));
    }
}
