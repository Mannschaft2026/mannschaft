package com.mannschaft.app.admin.filter;

import com.mannschaft.app.admin.AdminErrorCode;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.service.MaintenanceModeSnapshot;
import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.common.i18n.EarlyErrorResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * メンテナンス中のリクエストを 503 で遮断するフィルター（F10.1）。
 *
 * <p>CORS の直後・JWT 認証の前で動く（{@code SecurityConfig}）。通す・止めるはパスとメソッドだけで決め、
 * 利用者のロールは見ない。{@code /api/v1/system-admin/**} の認可は従来どおり後段が行う。</p>
 *
 * <p>パスの照合は、間違えても止まる側へ倒れるように使い分ける。<b>通す例外</b>は送られたままの文字列（復号しない）と
 * 比べ、<b>止める GET</b> は復号したパスと比べる（ハンドラの照合は復号後に行われるため）。</p>
 *
 * <p>依存は {@link ObjectProvider} で遅延解決する。{@code @WebMvcTest} 等の縮小構成では状態の Bean が無く、素通しする。</p>
 */
@Component
@RequiredArgsConstructor
public class MaintenanceModeFilter extends OncePerRequestFilter {

    /** 両モードで配下をすべて通すパス。運営 API と、ECS のヘルスチェックが見る actuator。 */
    private static final List<String> OPEN_PREFIXES = List.of("/api/v1/system-admin", "/actuator");

    /** 両モードで通す POST。運営者が入り直して復旧するのに要るものだけ。 */
    private static final Set<String> RECOVERY_POSTS = Set.of(
            "/api/v1/auth/login",
            "/api/v1/auth/refresh",
            "/api/v1/auth/logout",
            "/api/v1/auth/2fa/validate",
            "/api/v1/auth/2fa/email/send",
            "/api/v1/auth/webauthn/login/begin",
            "/api/v1/auth/webauthn/login/complete");

    /**
     * 両モードで通す GET。画面がモードと予告を知るための公開 API と、画面が運営者かどうかを知る唯一の応答である本人情報
     * （止めると、入り直した運営者が切替の画面へ進めない）。
     */
    private static final Set<String> OPEN_GETS = Set.of("/api/v1/public/maintenance-status", "/api/v1/users/me");

    /** 閲覧のみの間も通すメソッド。 */
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    /** GET でも書き込みを伴うため、閲覧のみの間は止めるパス。 */
    private static final Set<String> WRITING_GETS = Set.of(
            "/billing/checkout/success",
            "/billing/checkout/cancel",
            "/billing/portal/return",
            "/billing/payment-action/return",
            "/api/v1/ads/unsubscribe",
            "/api/v1/ads/pixels/open");

    /** OAuth の GET（認可 URL の発行・連携の callback）は配下すべてを止める。 */
    private static final String OAUTH_PREFIX = "/api/v1/auth/oauth/";

    /** 前方一致の例外から外へ抜けうる表記。StrictHttpFirewall が先に拒否するが、その設定に依存しない。 */
    private static final Pattern ESCAPING_PATH =
            Pattern.compile("(?i)//|/\\.{1,2}(?:/|$)|[;\\\\]|%(?:2e|2f|5c|3b|25)");

    private final ObjectProvider<MaintenanceModeStateHolder> stateHolderProvider;
    private final ObjectProvider<EarlyErrorResponseWriter> errorResponseWriterProvider;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        MaintenanceModeStateHolder stateHolder = stateHolderProvider.getIfAvailable();
        if (stateHolder == null) {
            filterChain.doFilter(request, response);
            return;
        }
        MaintenanceModeSnapshot snapshot = stateHolder.current();
        if (isAllowed(snapshot.mode(), request)) {
            filterChain.doFilter(request, response);
            return;
        }
        stateHolder.secondsUntilEnd(snapshot).ifPresent(
                seconds -> response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(seconds)));
        reject(request, response, AdminErrorCode.unavailableIn(snapshot.mode()));
    }

    private static boolean isAllowed(SystemOperationMode mode, HttpServletRequest request) {
        return switch (mode) {
            case NORMAL -> true;
            case READ_ONLY -> isAlwaysOpen(request)
                    || (READ_METHODS.contains(request.getMethod()) && !isWritingGet(request));
            case MAINTENANCE -> isAlwaysOpen(request);
        };
    }

    private static boolean isAlwaysOpen(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return switch (request.getMethod()) {
            case "OPTIONS" -> true;
            case "POST" -> RECOVERY_POSTS.contains(path) || isUnderOpenPrefix(path);
            case "GET" -> OPEN_GETS.contains(path) || isUnderOpenPrefix(path);
            default -> isUnderOpenPrefix(path);
        };
    }

    private static boolean isUnderOpenPrefix(String path) {
        return OPEN_PREFIXES.stream().anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"))
                && !ESCAPING_PATH.matcher(path).find();
    }

    private static boolean isWritingGet(HttpServletRequest request) {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        return WRITING_GETS.contains(path) || path.startsWith(OAUTH_PREFIX);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, AdminErrorCode code)
            throws IOException {
        EarlyErrorResponseWriter writer = errorResponseWriterProvider.getIfAvailable();
        if (writer != null) {
            writer.write(request, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, code);
        } else {
            EarlyErrorResponseWriter.writeJapanese(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, code);
        }
    }
}
