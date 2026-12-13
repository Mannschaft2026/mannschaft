package com.mannschaft.app.common.featuregate;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanWrapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.PropertyAccessorFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.lang.reflect.Type;
import java.util.Collection;
import java.util.Map;

/**
 * リクエストボディが {@code scopeType} プロパティを持ち、その値が範囲外のスコープ種別なら、閉鎖中は 403
 * {@code FEATURE_GATE_001} で拒否する（陣 A3-5。判定は {@link ExtendedScopeTypeGuard}）。
 *
 * <p>ボディ（掲示板のグローバル作成・タイムライン投稿作成・既読一括など）の {@code scopeType} を 1 箇所で評価するため、
 * DTO ごとに個別の判定を書かない。getter を持つ Bean のみが対象（{@code scopeType} が無い・読めないボディは素通し）。</p>
 */
@ControllerAdvice
@RequiredArgsConstructor
public class ExtendedScopeTypeBodyAdvice extends RequestBodyAdviceAdapter {

    /**
     * 判定は使うときに取得する。Bean が無ければ例外（500）になり、黙って素通しにはしない（閉鎖側に倒れる）。
     * 遅延取得にするのは、{@code @WebMvcTest} のスライスが {@code @ControllerAdvice} を自動で拾うため、
     * 構築時に要求すると scopeType を持つ本文を送らない大半のスライス試験まで組めなくなるから。
     * 取得するのは値が範囲外のときだけ（範囲内の {@code scopeType} を送るスライス試験も判定 Bean なしで組める）。
     */
    private final ObjectProvider<ExtendedScopeTypeGuard> guardProvider;

    @Override
    public boolean supports(MethodParameter methodParameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
                                Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        if (body != null && !(body instanceof Collection<?>) && !(body instanceof Map<?, ?>)
                && !(body instanceof String) && !(body instanceof byte[])) {
            BeanWrapper wrapper = PropertyAccessorFactory.forBeanPropertyAccess(body);
            if (wrapper.isReadableProperty("scopeType")) {
                Object scopeType = wrapper.getPropertyValue("scopeType");
                // 範囲内の値（TEAM 等）は閉鎖状態に関係なく決して拒否されないため、判定 Bean を引かずに通す。
                // 範囲外の値のときだけ Bean を取得し、無ければ例外（500）で閉鎖側に倒す。
                if (ExtendedScopeTypeGuard.isOutOfScopeType(scopeType)) {
                    guardProvider.getObject().requireInScope(scopeType);
                }
            }
        }
        return body;
    }
}
