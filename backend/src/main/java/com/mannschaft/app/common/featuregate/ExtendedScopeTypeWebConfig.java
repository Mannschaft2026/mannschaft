package com.mannschaft.app.common.featuregate;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * {@link ExtendedScopeTypeInterceptor} を API 全体（{@code /api/**}）に登録する（陣 A3-5）。
 *
 * <p>{@link WebMvcConfigurer} を実装せず {@code @Bean} で返すのは、{@code @WebMvcTest} のスライスが
 * 「{@code WebMvcConfigurer} 型の設定クラス」を自動で拾って判定の Bean を要求し、全スライス試験が組めなくなるのを避けるため。
 * 通常の起動では判定が必須（無ければ起動に失敗＝閉鎖側に倒れる。黙って素通しにはならない）。</p>
 */
@Configuration
public class ExtendedScopeTypeWebConfig {

    @Bean
    WebMvcConfigurer extendedScopeTypeInterceptorConfigurer(ExtendedScopeTypeGuard guard) {
        ExtendedScopeTypeInterceptor interceptor = new ExtendedScopeTypeInterceptor(guard);
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor).addPathPatterns("/api/**");
            }
        };
    }
}
