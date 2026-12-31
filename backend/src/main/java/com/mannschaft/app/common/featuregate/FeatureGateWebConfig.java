package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.service.FeatureFlagService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * {@link FeatureGateHandlerInterceptor} を全パスに登録する（CMP-261012-2339）。
 *
 * <p>{@code /api} 外の Controller（{@code /billing} 等）にもゲート宣言があるため、パスを絞らない。
 * 順序は {@code Ordered.HIGHEST_PRECEDENCE + 1}: 表示版の {@link ExtendedScopeViewInterceptor}（{@code HIGHEST_PRECEDENCE}。
 * 403 にも表示版ヘッダを付ける）の直後で、範囲外スコープ種別・代理閲覧・タイムライン・アンケート代理回答など
 * 他の拒否系 Interceptor（既定順序 0）より前。閉鎖 403 は MVC の拒否系 Interceptor の中で最優先になる。</p>
 *
 * <p>{@link WebMvcConfigurer} を実装せず {@code @Bean} で返すのは {@link ExtendedScopeTypeWebConfig} と同じ理由
 * （{@code @WebMvcTest} のスライスが {@code WebMvcConfigurer} 型の設定クラスを自動で拾って依存の Bean を要求し、
 * スライス試験が組めなくなるのを避ける）。通常の起動では {@link FeatureFlagService} が必須（無ければ起動に失敗＝閉鎖側に倒れる）。</p>
 */
@Configuration
public class FeatureGateWebConfig {

    @Bean
    WebMvcConfigurer featureGateInterceptorConfigurer(FeatureFlagService featureFlagService) {
        FeatureGateHandlerInterceptor interceptor =
                new FeatureGateHandlerInterceptor(new FeatureGateEvaluator(featureFlagService));
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor).order(Ordered.HIGHEST_PRECEDENCE + 1);
            }
        };
    }
}
