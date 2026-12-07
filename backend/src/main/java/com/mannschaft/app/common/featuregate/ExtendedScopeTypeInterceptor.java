package com.mannschaft.app.common.featuregate;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;

/**
 * パス変数 {@code scopeType}・クエリ {@code scopeType} / {@code scope_type} に範囲外のスコープ種別が来たら、
 * 閉鎖中は Controller に入る前に 403 {@code FEATURE_GATE_001} で拒否する（陣 A3-5。判定は {@link ExtendedScopeTypeGuard}）。
 *
 * <p>ハンドラ解決後の {@code preHandle} で評価するため、パス変数が取れる。認証フィルタの後なので未認証は従来どおり 401。</p>
 */
@RequiredArgsConstructor
public class ExtendedScopeTypeInterceptor implements HandlerInterceptor {

    private static final String[] PARAM_NAMES = {"scopeType", "scope_type"};

    /** Bean ではなく {@link ExtendedScopeTypeWebConfig} が生成する（判定が無ければ起動に失敗する＝閉鎖側に倒れる）。 */
    private final ExtendedScopeTypeGuard guard;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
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
