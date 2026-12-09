package com.mannschaft.app.timeline.config;

import com.mannschaft.app.timeline.service.TimelinePostScopeGate;
import com.mannschaft.app.timeline.service.TimelinePostScopeInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * {@link TimelinePostScopeInterceptor} を投稿 ID 指定の経路に登録する（陣 A3-5）。
 *
 * <p>{@link WebMvcConfigurer} を実装せず {@code @Bean} で返すのは、{@code @WebMvcTest} のスライスが
 * 「{@code WebMvcConfigurer} 型の設定クラス」を自動で拾ってゲートの Bean を要求し、全スライス試験が組めなくなるのを避けるため。
 * 通常の起動ではゲートが必須（無ければ起動に失敗＝閉鎖側に倒れる。黙って素通しにはならない）。</p>
 */
@Configuration
public class TimelinePostScopeWebConfig {

    @Bean
    WebMvcConfigurer timelinePostScopeInterceptorConfigurer(TimelinePostScopeGate gate) {
        TimelinePostScopeInterceptor interceptor = new TimelinePostScopeInterceptor(gate);
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor)
                        .addPathPatterns("/api/v1/timeline/posts/**", "/api/v1/timeline/bookmarks/**");
            }
        };
    }
}
