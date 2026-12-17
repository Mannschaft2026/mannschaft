package com.mannschaft.app.publicview.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.gdpr.service.AccountPurgeFailureRecorder;
import com.mannschaft.app.publicview.repository.OrganizationNameDisclosureChangeLogRepository;
import com.mannschaft.app.publicview.repository.PublicPostCommentRepository;
import com.mannschaft.app.publicview.repository.TeamNameDisclosureChangeLogRepository;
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
 * 退会30日後の強匿名化で、publicview ドメインに残る本人の紐付けを断つ（CMP-261217-1530。F19.1 §11.1・F12.3 Phase 2）。
 *
 * <ul>
 *   <li>{@code public_post_comments.author_real_name_snapshot} を「退会済みユーザー」にする（論理削除行も対象）</li>
 *   <li>{@code team/organization_name_disclosure_change_logs.changed_by} を NULL にする（履歴行そのものは監査のため残す）</li>
 * </ul>
 *
 * <p>3表の UPDATE は同一トランザクション・同一の完了記録キー {@code "publicview"} で行う。いずれかが失敗したら
 * 全体をロールバックして PENDING のまま残し、管理画面の再試行で回復できる。</p>
 */
@Component
@RequiredArgsConstructor
public class PublicViewPurgeEventListener {

    private final PublicPostCommentRepository commentRepository;
    private final TeamNameDisclosureChangeLogRepository teamLogRepository;
    private final OrganizationNameDisclosureChangeLogRepository organizationLogRepository;
    private final AccountPurgeCompletionService completionService;
    private final AccountPurgeFailureRecorder failureRecorder;

    /** 30日後の強匿名化。匿名化のコミット後にのみ完了を記録する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "完全削除済み利用者の本名スナップショットと名義切替ログの変更者を匿名化する。停止すると本名が残留し、消去イベントは再生されない")
    @Async("purge-pool")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAccountPurged(AccountPurgedEvent event) {
        Long userId = event.getUserId();
        try {
            anonymize(userId);
        } catch (RuntimeException e) {
            // 匿名化 TX はロールバックして PENDING のまま。失敗は独立TXで ERROR ログ＋監査ログへ残す（§6）
            failureRecorder.record(userId, "publicview", e);
            throw e;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    completionService.markDomainSuccess(userId, "publicview");
                } catch (RuntimeException e) {
                    // 匿名化はコミット済み・完了記録だけ失敗（PENDING のまま）。ERROR ログ＋監査ログへ残して再試行可能にする
                    failureRecorder.record(userId, "publicview", e);
                    throw e;
                }
            }
        });
    }

    /** 手動再試行。呼出元はこの新規TXのコミット成立後に完了状態を更新する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retryPurge(Long userId) {
        anonymize(userId);
        return true;
    }

    /** 同じ所有domain内の全更新を一つのTXで実行し、途中失敗を伝播させる。 */
    private void anonymize(Long userId) {
        commentRepository.anonymizeRealNameSnapshot(userId);
        teamLogRepository.anonymizeChangedBy(userId);
        organizationLogRepository.anonymizeChangedBy(userId);
    }
}
