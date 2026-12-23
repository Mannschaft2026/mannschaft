package com.mannschaft.app.gdpr.service;

import com.mannschaft.app.gdpr.event.AccountPurgeDomainFailedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * 退会30日後の強匿名化リスナー（非同期）の失敗を、ERROR ログと監査ログへ残す（backend/.claudecode.md §6 の
 * 「非同期リスナーの失敗時は ERROR ログ＋監査ログ記録を必須」。CMP-261217-1530 検分是正）。
 *
 * <p>呼び出し元リスナーの匿名化 TX は失敗でロールバックし、完了記録は PENDING のまま残る
 * （管理画面の再試行で回復する）。監査行がその巻き戻しに巻き込まれないよう、ERROR ログは同期に、
 * 監査ログはイベント経由で別スレッド・別 TX（{@code AccountPurgeFailureAuditListener}）に書く。
 * 呼び出し元は本メソッドのあとで元の例外を再送出すること（失敗を隠さない）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountPurgeFailureRecorder {

    private final ApplicationEventPublisher eventPublisher;

    /**
     * @param userId     退会者（監査の対象ユーザー）
     * @param domainName 失敗したドメインキー（例: {@code "publicview"}）
     * @param cause      失敗の原因（メッセージは SQL・個人情報を含みうるため監査には型名だけを残す）
     */
    public void record(Long userId, String domainName, Throwable cause) {
        log.error("退会強匿名化リスナー失敗（PENDING のまま残る。管理画面の再試行で回復）: event=account_purge_domain_failed, "
                + "userId={}, domain={}", userId, domainName, cause);
        try {
            eventPublisher.publishEvent(new AccountPurgeDomainFailedEvent(
                    userId, domainName, cause.getClass().getName()));
        } catch (RuntimeException e) {
            log.error("退会強匿名化リスナー失敗の監査イベント発行に失敗: userId={}, domain={}", userId, domainName, e);
        }
    }
}
