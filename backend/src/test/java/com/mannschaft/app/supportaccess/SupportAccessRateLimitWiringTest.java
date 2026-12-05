package com.mannschaft.app.supportaccess;

import com.mannschaft.app.common.ratelimit.RateLimitSubjectOverride;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.supportaccess.context.SupportAccessContext;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.core.type.filter.TypeFilter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 代理閲覧中のレートリミット主体の差し替えが、本物の部品スキャンと {@link ValkeyRateLimiter} の
 * コンストラクタ注入を通って結線されていること（@Component の外し・スキャン漏れを検出する）。
 *
 * <p>全体起動はせず、アプリのパッケージ全体を部品スキャンしつつ {@link RateLimitSubjectOverride} の実装だけを
 * 取り込む（ステレオタイプ注釈が無ければ登録されない）。Valkey は差し替えのモックで、実際に使われたキーを確かめる。</p>
 */
@SpringJUnitConfig(SupportAccessRateLimitWiringTest.Config.class)
@DisplayName("サポート閲覧のレートリミット主体の結線（部品スキャン→ValkeyRateLimiter）")
class SupportAccessRateLimitWiringTest {

    @Configuration
    @Import(ValkeyRateLimiter.class)
    @ComponentScan(basePackages = "com.mannschaft.app",
            excludeFilters = @Filter(type = FilterType.CUSTOM, classes = NotSubjectOverride.class))
    static class Config {
        @Bean
        @SuppressWarnings("unchecked")
        StringRedisTemplate redisTemplate() {
            StringRedisTemplate template = mock(StringRedisTemplate.class);
            when(template.execute(any(RedisScript.class), any(List.class), any())).thenReturn(1L);
            return template;
        }
    }

    /** RateLimitSubjectOverride の実装でないクラスを部品スキャンから外す（実装は @Component の有無で決まる）。 */
    static class NotSubjectOverride implements TypeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
            if (reader.getClassMetadata().getClassName().equals(ValkeyRateLimiter.class.getName())) {
                return true; // Import で登録する
            }
            // 直接の interface だけでなく、親クラス・親 interface 経由の実装も実装とみなす
            return !new AssignableTypeFilter(RateLimitSubjectOverride.class).match(reader, factory);
        }
    }

    @Autowired
    private ValkeyRateLimiter limiter;
    @Autowired
    private StringRedisTemplate redisTemplate;

    @AfterEach
    void clear() {
        SupportAccessContextHolder.clear();
    }

    @Test
    @DisplayName("代理中は ValkeyRateLimiter が op:{運営者ID} で数える（本人の枠を消費しない）")
    @SuppressWarnings("unchecked")
    void limiterCountsByOperatorWhileActing() {
        SupportAccessContextHolder.set(new SupportAccessContext(
                UUID.randomUUID(), 7L, 42L, Instant.parse("2030-01-01T00:00:00Z")));

        limiter.tryConsume("wiring-zone", "u:42", 60, Duration.ofSeconds(60));

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate).execute(any(RedisScript.class), keys.capture(), any());
        assertThat(keys.getValue()).hasSize(1);
        assertThat(keys.getValue().get(0)).startsWith("mannschaft:rate:wiring-zone:op:7:");
    }
}
