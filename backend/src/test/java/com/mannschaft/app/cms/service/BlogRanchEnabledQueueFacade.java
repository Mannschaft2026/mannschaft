package com.mannschaft.app.cms.service;

import com.mannschaft.app.auth.service.UserRewardDeliveryGuard;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import org.springframework.context.ApplicationContext;

/**
 * 試験専用（CMP-261202-1047 AC-5）: 受付キューを有効にした {@link BlogRanchNativeOperationFacade} を、
 * 共有コンテキストの実 Bean から組み立てる。
 *
 * <p>受付キューは既定で容量 0（無効）。{@code @TestPropertySource} で容量を与えると Spring コンテキストの構成キーが
 * 増える（CMP-261111-0508 の番人が止める）ため、本クラスでテスト内だけのキューを作り、facade・writer・transport は
 * 実 Bean をそのまま使う。共有 Bean は差し替えないので、同じコンテキストを使う他のテストに影響しない。
 * 使い終わったら {@link #close()} でキューのスレッドを止める。</p>
 */
public final class BlogRanchEnabledQueueFacade implements AutoCloseable {
    private final BlogRanchCaptureQueue queue;
    private final BlogRanchNativeOperationFacade facade;

    public BlogRanchEnabledQueueFacade(ApplicationContext context, int capacity) {
        UserRewardDeliveryGuard users = context.getBean(UserRewardDeliveryGuard.class);
        BlogRanchCaptureTelemetry telemetry = context.getBean(BlogRanchCaptureTelemetry.class);
        this.queue = new BlogRanchCaptureQueue(users, context.getBean(BlogRanchTransportWriter.class), telemetry,
                context.getBean(ExtendedScopeGate.class), capacity);
        this.facade = new BlogRanchNativeOperationFacade(users, context.getBean(BlogRanchAuthorReader.class),
                context.getBean(BlogRanchNativeWriter.class), queue, telemetry);
    }

    public BlogRanchNativeOperationFacade facade() {
        return facade;
    }

    @Override
    public void close() {
        queue.close();
    }
}
