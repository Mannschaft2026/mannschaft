package com.mannschaft.app.ranch.service;

import com.mannschaft.app.ranch.reward.RanchRewardSourceType;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 源リンクの既知停止を固定分類だけで記録する。本文・ID・例外メッセージは記録しない。 */
@Service("ranchSourceRewardLinkTelemetry")
@RequiredArgsConstructor
public class SourceRewardLinkTelemetry {
    private static final Logger log = LoggerFactory.getLogger("com.mannschaft.app.common.ranchsource.SourceRewardLinkTelemetry");
    private final MeterRegistry meters;

    public void unavailable(String sourceName) {
        try {
            var source = RanchRewardSourceType.valueOf(sourceName);
            meters.counter("ranch.source.link.unavailable", "source", source.name()).increment();
        } catch (RuntimeException ignored) {
            log.warn("SOURCE_LINK_TELEMETRY_FAILED");
        }
    }
}
