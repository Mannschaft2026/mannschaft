package com.mannschaft.app.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.support.GenericApplicationContext;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GlobalMeterRegistryDetacher} の試験（CMP-261223-0004）。
 *
 * <p>Spring Boot は MeterRegistry を静的な {@link Metrics#globalRegistry} へ登録するが、閉じるときに外さない。
 * 外さないと閉じたコンテキスト全体が globalRegistry から到達可能なまま残り、1 JVM でコンテキストを作り直す
 * テストでヒープが尽きる（BE CI Test shard 6 の OOM）。実際の自動構成でコンテキストを作って閉じ、
 * 登録が外れることを確かめる。</p>
 */
@DisplayName("GlobalMeterRegistryDetacher: 閉じたコンテキストの MeterRegistry を globalRegistry から外す")
class GlobalMeterRegistryDetacherTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    MetricsAutoConfiguration.class,
                    CompositeMeterRegistryAutoConfiguration.class,
                    SimpleMetricsExportAutoConfiguration.class))
            .withBean(GlobalMeterRegistryDetacher.class);

    @Test
    @DisplayName("起動中は globalRegistry に登録され、閉じると外れる")
    void removesRegistriesOnClose() {
        AtomicReference<List<MeterRegistry>> registries = new AtomicReference<>();
        runner.run(context -> {
            List<MeterRegistry> own = List.copyOf(context.getBeansOfType(MeterRegistry.class).values());
            registries.set(own);
            assertThat(own).isNotEmpty();
            // 前提: Boot の既定（use-global-registry=true）で globalRegistry に登録されていること
            assertThat(Metrics.globalRegistry.getRegistries()).containsAnyElementsOf(own);
        });
        // runner.run は終了時にコンテキストを閉じる
        assertThat(Metrics.globalRegistry.getRegistries()).doesNotContainAnyElementsOf(registries.get());
    }

    @Test
    @DisplayName("子コンテキストが閉じても、親コンテキストの登録は外さない")
    void ignoresChildContextClose() {
        runner.run(parent -> {
            List<MeterRegistry> own = List.copyOf(parent.getBeansOfType(MeterRegistry.class).values());
            GenericApplicationContext child = new GenericApplicationContext();
            child.setParent(parent);
            child.refresh();
            child.close();
            assertThat(Metrics.globalRegistry.getRegistries()).containsAnyElementsOf(own);
        });
    }
}
