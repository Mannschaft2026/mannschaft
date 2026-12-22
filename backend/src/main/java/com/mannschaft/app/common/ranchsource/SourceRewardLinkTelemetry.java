package com.mannschaft.app.common.ranchsource;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.mannschaft.app.ranch.api.SourceRewardLinkTelemetryApi;
import com.mannschaft.app.ranch.reward.RanchRewardSourceType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 源リンクの既知停止を ranch 所有の計測へ委譲する互換入口。 */
@Service
@RequiredArgsConstructor
@TransitionalBridge(reason = "既存の源リンク提供元を移行するまで呼出契約を維持するため", removalLane = "L5")
public class SourceRewardLinkTelemetry {
    private final SourceRewardLinkTelemetryApi api;

    public void unavailable(RanchRewardSourceType source) {
        api.unavailable(source == null ? null : source.name());
    }
}
