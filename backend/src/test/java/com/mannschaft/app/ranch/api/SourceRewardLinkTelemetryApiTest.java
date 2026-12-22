package com.mannschaft.app.ranch.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.ranch.reward.RanchRewardSourceType;
import com.mannschaft.app.ranch.service.SourceRewardLinkTelemetry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

class SourceRewardLinkTelemetryApiTest {

    private static final String METRIC = "ranch.source.link.unavailable";
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Logger logger = (Logger) LoggerFactory.getLogger("com.mannschaft.app.common.ranchsource.SourceRewardLinkTelemetry");
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private Level originalLevel;

    @BeforeEach
    void captureWarnings() {
        originalLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        events.start();
        logger.addAppender(events);
    }

    @AfterEach
    void restoreLogger() {
        logger.detachAppender(events);
        events.stop();
        logger.setLevel(originalLevel);
        registry.close();
    }

    @Test
    void 旧入口と所有側を同時に登録して固定の分類ラベルを記録する() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getDefaultListableBeanFactory().setAllowBeanDefinitionOverriding(false);
            context.registerBean(SimpleMeterRegistry.class, () -> registry);
            context.register(com.mannschaft.app.common.ranchsource.SourceRewardLinkTelemetry.class,
                    SourceRewardLinkTelemetryApi.class, SourceRewardLinkTelemetry.class);
            context.refresh();

            var bridge = context.getBean(com.mannschaft.app.common.ranchsource.SourceRewardLinkTelemetry.class);
            for (RanchRewardSourceType source : RanchRewardSourceType.values()) {
                bridge.unavailable(source);
                assertThat(registry.get(METRIC).tag("source", source.name()).counter().count()).isEqualTo(1);
            }
            assertThat(registry.getMeters()).hasSize(RanchRewardSourceType.values().length);
            assertThat(events.list).isEmpty();
        }
    }

    @Test
    void 未知の分類とnullはラベルに使わず固定警告を記録する() {
        var api = new SourceRewardLinkTelemetryApi(new SourceRewardLinkTelemetry(registry));
        var bridge = new com.mannschaft.app.common.ranchsource.SourceRewardLinkTelemetry(api);

        api.unavailable("UNRECOGNIZED_SOURCE");
        bridge.unavailable(null);

        assertThat(registry.getMeters()).isEmpty();
        assertFixedWarnings(2);
    }

    @Test
    void メトリクス記録失敗は例外の内容を含めず呼び出し元に波及させない() {
        registry.config().meterFilter(new MeterFilter() {
            @Override
            public Meter.Id map(Meter.Id id) {
                throw new IllegalStateException("内部の例外内容");
            }
        });
        var api = new SourceRewardLinkTelemetryApi(new SourceRewardLinkTelemetry(registry));

        api.unavailable(RanchRewardSourceType.BLOG_FIRST_PUBLISH.name());

        assertThat(registry.getMeters()).isEmpty();
        assertFixedWarnings(1);
    }

    private void assertFixedWarnings(int count) {
        assertThat(events.list).hasSize(count).allSatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).isEqualTo("SOURCE_LINK_TELEMETRY_FAILED");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }
}
