package com.mannschaft.app.schedule.service;

import com.mannschaft.app.auth.service.UserRewardDeliveryGuard;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 本体・auth正常commit後だけ有限キューへ受付する。呼出元でDB配送を代行しない。
 *
 * <p>先行リリース（陣 A3-6）: 範囲外の ranch が閉鎖中（{@link ExtendedScopeGate#isClosed()}）は、範囲内の本体操作から
 * ranch の源 outbox（witness・outbox 行）へ書かない。受付キューにも載せず、未受付の理由を計測
 * （{@code EXTENDED_SCOPE_CLOSED}）に残す。閉鎖中の操作は報酬の対象にしない（再開後にさかのぼって付与しない。
 * 範囲外の背景処理を再開時の下限つきで止めた陣 A2b と同じ扱い）。配達側 {@code RanchRewardDeliveryScheduler} は
 * 閉鎖前に積まれた分の lease 回収・再配達のために動かし続ける（keep-running K2）。</p>
 */
@Component
class ScheduleRanchCaptureQueue {
    private final UserRewardDeliveryGuard users;
    private final ScheduleRanchTransportWriter writer;
    private final ScheduleRanchCaptureTelemetry telemetry;
    private final ExtendedScopeGate extendedScope;
    private final ThreadPoolExecutor executor;
    ScheduleRanchCaptureQueue(UserRewardDeliveryGuard users,ScheduleRanchTransportWriter writer,
            ScheduleRanchCaptureTelemetry telemetry,ExtendedScopeGate extendedScope,@Value("${ranch.source.attendance.queue-capacity:0}") int capacity) {
        this.users=users;this.writer=writer;this.telemetry=telemetry;this.extendedScope=extendedScope;
        if(capacity<0 || capacity>1000) {
            telemetry.lost(ScheduleRanchCaptureTelemetry.Reason.QUEUE_CONFIGURATION_INVALID);executor=null;
        } else if(capacity==0) executor=null;
        else executor=new ThreadPoolExecutor(1,2,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(capacity),
                operation -> { var thread=new Thread(operation,"attendance-ranch-capture");thread.setDaemon(true);return thread; },
                new ThreadPoolExecutor.AbortPolicy());
    }
    void offer(ScheduleRanchCapture capture) {
        if(capture==null) return;
        if(!extendedScopeOpen()) return;
        if(executor==null) { telemetry.lost(ScheduleRanchCaptureTelemetry.Reason.QUEUE_DISABLED);return; }
        try { executor.execute(() -> receive(capture)); }
        catch(RejectedExecutionException ignored) { telemetry.lost(ScheduleRanchCaptureTelemetry.Reason.QUEUE_REJECTED); }
        catch(RuntimeException ignored) { telemetry.lost(ScheduleRanchCaptureTelemetry.Reason.QUEUE_REJECTED); }
    }
    /** 範囲外（ranch）が開いているか。閉じている・判定できないときは理由を計測に残して false。 */
    private boolean extendedScopeOpen() {
        boolean closed;
        try { closed=extendedScope.isClosed(); }
        catch(RuntimeException unknown) { telemetry.lost(ScheduleRanchCaptureTelemetry.Reason.EXTENDED_SCOPE_UNKNOWN);return false; }
        if(closed) { telemetry.lost(ScheduleRanchCaptureTelemetry.Reason.EXTENDED_SCOPE_CLOSED);return false; }
        return true;
    }
    private void receive(ScheduleRanchCapture capture) {
        try {
            users.withLockedDeliveryUser(capture.payload().recipientUserId(),state -> switch(state.lifecycle()) {
                case PURGING,PURGED,ABSENT -> false;
                case ACTIVE,FROZEN,WITHDRAWAL,INELIGIBLE -> writer.accept(capture);
            });
        } catch(RuntimeException ignored) { telemetry.lost(ScheduleRanchCaptureTelemetry.Reason.TRANSPORT_FAILED); }
    }
    @PreDestroy void close() { if(executor!=null) executor.shutdown(); }
}
