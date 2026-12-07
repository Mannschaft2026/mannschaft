package com.mannschaft.app.common.featuregate;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** {@link ExtendedScopeTypeInterceptor} を API 全体（{@code /api/**}）に登録する（陣 A3-5）。 */
@Configuration
@RequiredArgsConstructor
public class ExtendedScopeTypeWebConfig implements WebMvcConfigurer {

    private final ExtendedScopeTypeInterceptor interceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(interceptor).addPathPatterns("/api/**");
    }
}
