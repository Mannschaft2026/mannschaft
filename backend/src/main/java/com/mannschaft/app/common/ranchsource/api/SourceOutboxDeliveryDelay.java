package com.mannschaft.app.common.ranchsource.api;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import java.time.Instant;
import java.util.UUID;

/** 既存の遅延変換呼出を所有側へ委譲する互換入口。 */
@Deprecated
@TransitionalBridge(reason = "既存の配送遅延変換呼出を移行まで維持するため", removalLane = "L5")
public final class SourceOutboxDeliveryDelay {
    private SourceOutboxDeliveryDelay() { }

    public static int positiveCeilingSeconds(Instant from, Instant to) {
        return com.mannschaft.app.ranch.reward.api.source.SourceOutboxDeliveryDelay.positiveCeilingSeconds(from, to);
    }
    static void time(Instant time) {
        com.mannschaft.app.ranch.reward.api.source.SourceOutboxDeliveryDelay.validateTime(time);
    }

    static void command(UUID eventId, UUID token, Instant time) {
        com.mannschaft.app.ranch.reward.api.source.SourceOutboxDeliveryDelay.validateCommand(eventId, token, time);
    }

    static IllegalArgumentException invalid() {
        return com.mannschaft.app.ranch.reward.api.source.SourceOutboxDeliveryDelay.invalidInput();
    }
}
