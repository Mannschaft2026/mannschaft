package com.mannschaft.app.common.featuregate;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.aop.support.AopUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.lang.reflect.Method;

/**
 * {@link RequireFeature} を Spring MVC の引数解決より前（{@code preHandle}）で評価する機能ゲート（CMP-261012-2339）。
 *
 * <p>{@link FeatureGateAspect} は Controller プロキシへの AOP なので、{@code @Valid} 本文の 400、JSON 読取失敗、
 * 型変換失敗、必須パラメータ欠落、パス変数 Converter の 404 などが閉鎖 403 より先に返っていた（閉じた機能の存在や入力仕様が漏れる）。
 * 本 Interceptor はハンドラ決定後・引数解決前に判定し、閉じていれば {@code BusinessException(FEATURE_GATE_001)} を投げる
 * （{@code HandlerExceptionResolver} → {@code GlobalExceptionHandler} で従来と同じ 403）。</p>
 *
 * <ul>
 *   <li>{@link HandlerMethod} 以外（静的リソース、{@code /error} 以外の任意ハンドラ等）は素通しする。</li>
 *   <li>実クラスは {@link AopUtils#getTargetClass(Object)}、実メソッドは {@link AopUtils#getMostSpecificMethod} で解決する
 *       （CGLIB・JDK 動的プロキシのどちらでも実装クラス側の宣言を読む）。</li>
 *   <li>判定は {@link FeatureGateEvaluator}（Aspect と共用）。宣言の無いハンドラではフラグ Service を呼ばない。</li>
 * </ul>
 *
 * <p>登録は {@link FeatureGateWebConfig}（全パス、{@code Ordered.HIGHEST_PRECEDENCE + 1}＝表示版
 * {@link ExtendedScopeViewInterceptor} の直後、他の拒否系 Interceptor より前）。</p>
 */
public class FeatureGateHandlerInterceptor implements HandlerInterceptor {

    private final FeatureGateEvaluator evaluator;

    public FeatureGateHandlerInterceptor(FeatureGateEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }
        Object bean = handlerMethod.getBean();
        Class<?> targetClass = bean instanceof String ? handlerMethod.getBeanType() : AopUtils.getTargetClass(bean);
        Method targetMethod = AopUtils.getMostSpecificMethod(handlerMethod.getMethod(), targetClass);
        evaluator.requireEnabled(targetClass, targetMethod);
        return true;
    }
}
