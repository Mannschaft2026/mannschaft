package com.mannschaft.app.timeline.service;

import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.auth.service.UserRewardDeliveryGuard;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import org.springframework.context.ApplicationContext;

/**
 * 試験専用（CMP-261201-2347 陣 A3-6: 牧場の源 outbox の閉鎖 IT）: 受付キューを有効にした {@link TimelineRanchNativeOperationFacade} を、
 * 共有コンテキストの実 Bean から組み立てる。
 *
 * <p>受付キューは既定で容量 0（無効）。{@code @TestPropertySource} で容量を与えると Spring コンテキストの構成キーが
 * 増える（CMP-261111-0508 の番人が止める）ため、本クラスでテスト内だけのキューを作り、facade・writer・transport は
 * 実 Bean をそのまま使う。共有 Bean は差し替えないので、同じコンテキストを使う他のテストに影響しない。
 * 使い終わったら {@link #close()} でキューのスレッドを止める。</p>
 */
public final class TimelineRanchEnabledQueueFacade implements AutoCloseable {
    private final TimelineRanchCaptureQueue queue;
    private final TimelineRanchNativeOperationFacade facade;

    public TimelineRanchEnabledQueueFacade(ApplicationContext context, int capacity) {
        UserRewardDeliveryGuard users = context.getBean(UserRewardDeliveryGuard.class);
        TimelineRanchCaptureTelemetry telemetry = context.getBean(TimelineRanchCaptureTelemetry.class);
        this.queue = new TimelineRanchCaptureQueue(users, context.getBean(TimelineRanchTransportWriter.class), telemetry,
                context.getBean(ExtendedScopeGate.class), capacity);
        this.facade = new TimelineRanchNativeOperationFacade(context.getBean(UserOperationGuard.class),
                context.getBean(TimelineRanchNativeWriter.class), queue, telemetry);
    }

    public TimelineRanchNativeOperationFacade facade() {
        return facade;
    }

    @Override
    public void close() {
        queue.close();
    }
}
