package com.mannschaft.app.schedule.service;

import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.auth.service.UserRewardDeliveryGuard;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import org.springframework.context.ApplicationContext;

/**
 * 試験専用（CMP-261201-2347 陣 A3-6: 牧場の源 outbox の閉鎖 IT）: 受付キューを有効にした {@link ScheduleRanchNativeOperationFacade} を、
 * 共有コンテキストの実 Bean から組み立てる。
 *
 * <p>受付キューは既定で容量 0（無効）。{@code @TestPropertySource} で容量を与えると Spring コンテキストの構成キーが
 * 増える（CMP-261111-0508 の番人が止める）ため、本クラスでテスト内だけのキューを作り、facade・writer・transport は
 * 実 Bean をそのまま使う。共有 Bean は差し替えないので、同じコンテキストを使う他のテストに影響しない。
 * 使い終わったら {@link #close()} でキューのスレッドを止める。</p>
 */
public final class ScheduleRanchEnabledQueueFacade implements AutoCloseable {
    private final ScheduleRanchCaptureQueue queue;
    private final ScheduleRanchNativeOperationFacade facade;

    public ScheduleRanchEnabledQueueFacade(ApplicationContext context, int capacity) {
        UserRewardDeliveryGuard users = context.getBean(UserRewardDeliveryGuard.class);
        ScheduleRanchCaptureTelemetry telemetry = context.getBean(ScheduleRanchCaptureTelemetry.class);
        this.queue = new ScheduleRanchCaptureQueue(users, context.getBean(ScheduleRanchTransportWriter.class), telemetry,
                context.getBean(ExtendedScopeGate.class), capacity);
        this.facade = new ScheduleRanchNativeOperationFacade(context.getBean(ScheduleRanchNativeWriter.class),
                context.getBean(UserOperationGuard.class), queue, telemetry);
    }

    public ScheduleRanchNativeOperationFacade facade() {
        return facade;
    }

    @Override
    public void close() {
        queue.close();
    }
}
