package com.mannschaft.app.common.featuregate;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;

/**
 * パス変数 {@code scopeType}・クエリ {@code scopeType} / {@code scope_type} に範囲外のスコープ種別が来たら、
 * 閉鎖中は Controller に入る前に 403 {@code FEATURE_GATE_001} で拒否する（陣 A3-5。判定は {@link ExtendedScopeTypeGuard}）。
 *
 * <p>ハンドラ解決後の {@code preHandle} で評価するため、パス変数が取れる。認証フィルタの後なので未認証は従来どおり 401。</p>
 */
@Component
@RequiredArgsConstructor
public class ExtendedScopeTypeInterceptor implements HandlerInterceptor {

    private static final String[] PARAM_NAMES = {"scopeType", "scope_type"};

    /** WebMvc スライス試験など、判定の Bean が無い文脈では何もしない。 */
    private final ObjectProvider<ExtendedScopeTypeGuard> guardProvider;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        ExtendedScopeTypeGuard guard = guardProvider.getIfAvailable();
        if (guard == null) {
            return true;
        }
        Object vars = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (vars instanceof Map<?, ?> map) {
            guard.requireInScope(map.get("scopeType"));
        }
        for (String name : PARAM_NAMES) {
            String[] values = request.getParameterValues(name);
            if (values != null) {
                for (String value : values) {
                    guard.requireInScope(value);
                }
            }
        }
        return true;
    }
}
