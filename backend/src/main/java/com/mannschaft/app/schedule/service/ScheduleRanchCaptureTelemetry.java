package com.mannschaft.app.schedule.service;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.LongAdder;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** ゲーム専用記録の故障も元の記事保存へ伝播させない。 */
@Component
@RequiredArgsConstructor
class ScheduleRanchCaptureTelemetry {
    enum Reason { CAPTURE_FAILED, UNSUPPORTED_CAPTURE, POST_NATIVE_FAILURE, QUEUE_DISABLED,
        QUEUE_REJECTED, QUEUE_CONFIGURATION_INVALID, TRANSPORT_FAILED, KEY_UNAVAILABLE,
        /** 先行リリースで範囲外（ranch）が閉鎖中のため源 outbox へ書かない（陣 A3-6）。 */
        EXTENDED_SCOPE_CLOSED,
        /** 閉鎖判定の読取に失敗した。閉鎖キーの既定（フェイルクローズ）に合わせて書かない（陣 A3-6）。 */
        EXTENDED_SCOPE_UNKNOWN }
    private static final Logger LOG=LoggerFactory.getLogger(ScheduleRanchCaptureTelemetry.class);
    private final MeterRegistry registry;
    private final LongAdder losses=new LongAdder();
    void lost(Reason reason) {
        losses.increment();
        try { registry.counter("ranch.source.capture.lost", "source", "ATTENDANCE_RESPONSE",
                "classification", reason.name()).increment(); } catch (RuntimeException ignored) { }
        // 先行リリースの閉鎖中（EXTENDED_SCOPE_CLOSED）は期間中ずっと続く予定どおりの状態なので DEBUG（計測 counter は上で数える）。
        // 判定の読取失敗（EXTENDED_SCOPE_UNKNOWN）を含む他の理由は WARN のまま。
        try {
            if(reason==Reason.EXTENDED_SCOPE_CLOSED) LOG.debug("タイムライン報酬捕捉未受付 classification={}",reason.name());
            else LOG.warn("タイムライン報酬捕捉未受付 classification={}",reason.name());
        }
        catch (RuntimeException ignored) {
            try { System.err.println("TIMELINE_RANCH_CAPTURE_LOGGING_FAILED"); } catch (RuntimeException ignoredAgain) { }
        }
    }
    long lossCount() { return losses.sum(); }
}
