package com.mannschaft.app.timeline.config;

import com.mannschaft.app.timeline.service.TimelinePostScopeInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** {@link TimelinePostScopeInterceptor} を投稿 ID 指定の経路に登録する（陣 A3-5）。 */
@Configuration
@RequiredArgsConstructor
public class TimelinePostScopeWebConfig implements WebMvcConfigurer {

    /** WebMvc スライス試験では投稿ゲートの Bean が無いため、無ければ登録しない。 */
    private final ObjectProvider<TimelinePostScopeInterceptor> interceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        interceptor.ifAvailable(i -> registry.addInterceptor(i)
                .addPathPatterns("/api/v1/timeline/posts/**", "/api/v1/timeline/bookmarks/**"));
    }
}
