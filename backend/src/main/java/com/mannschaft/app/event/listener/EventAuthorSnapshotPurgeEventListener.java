package com.mannschaft.app.event.listener;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.event.repository.EventAuthorSnapshotRepository;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.gdpr.service.AccountPurgeFailureRecorder;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 退会30日後の強匿名化で、本人が作成したイベントの本名スナップショット（{@code events.author_real_name_snapshot}）を
 * 固定文字列「退会済みユーザー」へ上書きする（CMP-261217-1530・F12.3 Phase 2）。
 *
 * <p>イベント行は共同業務データとして残し、作成者 ID も孤児 ID のまま残す。{@code updated_at}・{@code version} は変えない。
 * ドメインキーは {@code "event"}。他ドメインのパージリスナーと同じく非同期・別TX（REQUIRES_NEW）で処理し、
 * コミット成立後にだけ完了を記録する。失敗時は管理画面の再試行（{@link #retryPurge}）で再実行できる。</p>
 */
@Component
@RequiredArgsConstructor
public class EventAuthorSnapshotPurgeEventListener {

    /** 完了記録・再試行のドメインキー。 */
    public static final String DOMAIN_KEY = "event";
    private static final String WITHDRAWN_LABEL = "退会済みユーザー";

    private final EventAuthorSnapshotRepository eventRepository;
    private final AccountPurgeCompletionService completionService;
    private final AccountPurgeFailureRecorder failureRecorder;

    /** 30日後の強匿名化。上書きのコミット後にのみ完了を記録する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "完全削除済み利用者の本名スナップショットを消去する。停止すると本名が残留し、消去イベントは再生されない")
    @Async("purge-pool")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAccountPurged(AccountPurgedEvent event) {
        Long userId = event.getUserId();
        try {
            purge(userId);
        } catch (RuntimeException e) {
            // 匿名化 TX はロールバックして PENDING のまま。失敗は独立TXで ERROR ログ＋監査ログへ残す（§6）
            failureRecorder.record(userId, DOMAIN_KEY, e);
            throw e;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    completionService.markDomainSuccess(userId, DOMAIN_KEY);
                } catch (RuntimeException e) {
                    // 匿名化はコミット済み・完了記録だけ失敗（PENDING のまま）。ERROR ログ＋監査ログへ残して再試行可能にする
                    failureRecorder.record(userId, DOMAIN_KEY, e);
                    throw e;
                }
            }
        });
    }

    /** 手動再試行。呼出元はこの新規TXのコミット成立後に完了状態を更新する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retryPurge(Long userId) {
        purge(userId);
        return true;
    }

    private void purge(Long userId) {
        eventRepository.anonymizeAuthorRealNameSnapshot(userId, WITHDRAWN_LABEL);
    }
}
