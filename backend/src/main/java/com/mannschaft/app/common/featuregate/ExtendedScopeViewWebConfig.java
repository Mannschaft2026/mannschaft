package com.mannschaft.app.common.featuregate;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * {@link ExtendedScopeViewInterceptor} を API 全体（{@code /api/**}）に登録する（陣 A4-7 T0）。
 *
 * <p>{@link WebMvcConfigurer} を実装せず {@code @Bean} で返すのは {@link ExtendedScopeTypeWebConfig} と同じ理由
 * （{@code @WebMvcTest} のスライスが「{@code WebMvcConfigurer} 型の設定クラス」を自動で拾って依存の Bean を要求し、
 * スライス試験が組めなくなるのを避ける）。範囲外のスコープ種別を 403 にする {@link ExtendedScopeTypeInterceptor} より先に動かすので、
 * 閉鎖の 403 の応答にも表示版のヘッダが付く。</p>
 */
@Configuration
public class ExtendedScopeViewWebConfig {

    @Bean
    WebMvcConfigurer extendedScopeViewInterceptorConfigurer(ExtendedScopeView view) {
        ExtendedScopeViewInterceptor interceptor = new ExtendedScopeViewInterceptor(view);
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor).addPathPatterns("/api/**").order(Ordered.HIGHEST_PRECEDENCE);
            }
        };
    }
}
