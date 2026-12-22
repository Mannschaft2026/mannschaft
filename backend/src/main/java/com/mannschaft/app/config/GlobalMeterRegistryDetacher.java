package com.mannschaft.app.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.stereotype.Component;

/**
 * コンテキストを閉じるときに、そのコンテキストの {@link MeterRegistry} を Micrometer の JVM 共有の
 * {@link Metrics#globalRegistry} から外す。
 *
 * <p><b>なぜ要るか</b>: Spring Boot（3.5）の {@code MeterRegistryPostProcessor} は
 * {@code management.metrics.use-global-registry}（既定 true）に従って各 {@code MeterRegistry} を
 * 静的な {@code Metrics.globalRegistry} へ {@code Metrics.addRegistry} で登録するが、閉じるときの
 * {@code MetricsAutoConfiguration.MeterRegistryCloser} は {@code MeterRegistry#close()} を呼ぶだけで
 * 登録を外さない。{@code PrometheusMeterRegistry} は exemplar の {@code LazyTracingSpanContext} 経由で
 * {@code DefaultListableBeanFactory} を握っているため、閉じたコンテキスト全体（Bean・組み込み Tomcat・
 * Hibernate のメタモデルなど）が静的な globalRegistry から到達可能なまま GC されない。</p>
 *
 * <p>本番は 1 JVM に 1 コンテキストなので実害は出にくいが、DevTools の再起動やテストのように
 * 1 JVM でコンテキストを作り直す使い方では、閉じた数だけヒープに積み上がる（CMP-261223-0004:
 * BE CI の Test shard 6 が {@code OutOfMemoryError: Java heap space} で落ちた原因。
 * ヒープダンプで、閉じたコンテキストの GC ルートまでの経路が
 * {@code Metrics.globalRegistry → PrometheusMeterRegistry → DefaultExemplarSamplerFactory →
 * LazyTracingSpanContext → DefaultListableBeanFactory} であることを確認した）。</p>
 *
 * <p>親子コンテキストでは子の {@link ContextClosedEvent} が親にも伝わるため、自分のコンテキストの
 * イベントだけを扱う。登録されていないレジストリを外しても何も起きない。</p>
 */
@Component
public class GlobalMeterRegistryDetacher implements ApplicationListener<ContextClosedEvent> {

    private final ApplicationContext applicationContext;

    public GlobalMeterRegistryDetacher(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        if (event.getApplicationContext() != applicationContext) {
            return;
        }
        // 閉じる時点では非遅延シングルトンは生成済み。未生成の Bean を作らないよう eager init は許さない。
        applicationContext.getBeansOfType(MeterRegistry.class, false, false)
                .values()
                .forEach(Metrics::removeRegistry);
    }
}
