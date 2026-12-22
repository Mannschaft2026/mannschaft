package com.mannschaft.app.common.featuregate;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Optional;

/**
 * {@link ExtendedScopeViewTargets} の一覧に当たる要求だけ、表示版を確定して応答ヘッダ
 * {@value ExtendedScopeView#HEADER_NAME} を付ける（陣 A4-7 T0）。
 *
 * <p>{@code preHandle} で付けるので、Controller の例外（404・403 など）の応答にも残る。一覧に無い API では表示版を評価しない
 * （閉鎖キーのキャッシュ参照を増やさない）。Security で終わる 401 とプリフライト（ハンドラのメソッドでない）は対象外。
 * 対象の GET には {@code Cache-Control: private, no-store} も付ける（PWA・CDN が表示版の違う応答を再利用しないため）。</p>
 *
 * <p>一覧から引いた区分は要求属性に残し、書き込みの Service が {@link ExtendedScopeView#requireMatch()} で使う。
 * 照合そのものは Service の中（認可の後）で行い、ここでは弾かない。</p>
 */
@RequiredArgsConstructor
public class ExtendedScopeViewInterceptor implements HandlerInterceptor {

    private final ExtendedScopeView view;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod)) {
            return true;
        }
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!(pattern instanceof String patternText)) {
            return true;
        }
        Optional<ExtendedScopeViewTargets.Target> target =
                ExtendedScopeViewTargets.find(request.getMethod(), patternText);
        if (target.isEmpty()) {
            return true;
        }
        request.setAttribute(ExtendedScopeView.KIND_ATTRIBUTE, target.get().kind());
        response.setHeader(ExtendedScopeView.HEADER_NAME, view.current().name());
        if (target.get().kind() == ExtendedScopeViewTargets.HeaderKind.RESPONSE_ONLY) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        }
        return true;
    }
}
