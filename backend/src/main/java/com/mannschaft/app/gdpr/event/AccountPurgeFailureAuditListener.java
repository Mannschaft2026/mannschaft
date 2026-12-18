package com.mannschaft.app.gdpr.event;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * {@link AccountPurgeDomainFailedEvent} を監査ログへ書く（CMP-261217-1530。§6「非同期リスナー失敗時は監査ログ記録」）。
 *
 * <p>失敗した匿名化 TX はロールバック中なので、通常の {@code @EventListener}（TX 同期なし）で受けて別スレッド
 * （{@code event-pool}）から書く。これで監査行が元 TX の巻き戻しに巻き込まれない。
 * 書き込み失敗は {@link AuditLogService#recordSync} が ERROR ログに残す。</p>
 */
@Component
@RequiredArgsConstructor
public class AccountPurgeFailureAuditListener {

    /** 監査ログのイベント種別。 */
    public static final String EVENT_TYPE = "ACCOUNT_PURGE_DOMAIN_FAILED";

    private final AuditLogService auditLogService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると退会パージの匿名化失敗が監査ログに残らず、GDPR 第17条の消去義務の履行状況を追跡できなくなる")
    @Async("event-pool")
    @EventListener
    public void onFailed(AccountPurgeDomainFailedEvent event) {
        String metadata = "{\"domain\":\"" + event.domainName() + "\",\"exception\":\""
                + event.exceptionClass() + "\"}";
        auditLogService.recordSync(EVENT_TYPE, null, event.userId(), null, null, null, null, null, metadata);
    }
}
