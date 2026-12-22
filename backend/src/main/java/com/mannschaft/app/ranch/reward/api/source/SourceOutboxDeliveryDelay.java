package com.mannschaft.app.ranch.reward.api.source;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** 保存時計を渡さず、正の有限遅延だけをDB時計へ加算するための純粋変換。 */
public final class SourceOutboxDeliveryDelay {
    private SourceOutboxDeliveryDelay() {
    }

    /** 小数秒を切り上げる。負値・ゼロ・overflowを補完せず拒否する。 */
    public static int positiveCeilingSeconds(Instant from, Instant to) {
        SourceOutboxDeliveryInputs.time(from);
        SourceOutboxDeliveryInputs.time(to);
        if (!to.isAfter(from)) {
            throw SourceOutboxDeliveryInputs.invalid();
        }
        Duration duration = Duration.between(from, to);
        try {
            long seconds = Math.addExact(duration.getSeconds(), duration.getNano() == 0 ? 0 : 1);
            return Math.toIntExact(seconds);
        } catch (ArithmeticException invalid) {
            throw SourceOutboxDeliveryInputs.invalid();
        }
    }

    /** 既存の配送命令が共有する時刻検証。 */
    public static void validateTime(Instant time) {
        SourceOutboxDeliveryInputs.time(time);
    }

    /** 既存の配送命令が共有する識別子と時刻の検証。 */
    public static void validateCommand(UUID eventId, UUID token, Instant time) {
        SourceOutboxDeliveryInputs.command(eventId, token, time);
    }

    /** 配送命令の不正入力に共通する例外。 */
    public static IllegalArgumentException invalidInput() {
        return SourceOutboxDeliveryInputs.invalid();
    }
}
