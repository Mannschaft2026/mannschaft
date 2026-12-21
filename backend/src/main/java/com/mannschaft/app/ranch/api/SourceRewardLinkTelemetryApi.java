package com.mannschaft.app.ranch.api;

import com.mannschaft.app.ranch.service.SourceRewardLinkTelemetry;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 報酬源リンクの停止を記録する公開窓口。 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public final class SourceRewardLinkTelemetryApi {
    private final SourceRewardLinkTelemetry telemetry;

    /** 正準の報酬源名を受け取る。不明な値は計測タグに使用しない。 */
    public void unavailable(String sourceName) {
        telemetry.unavailable(sourceName);
    }
}
