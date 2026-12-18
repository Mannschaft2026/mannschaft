package com.mannschaft.app.cms.event;

import com.mannschaft.app.cms.repository.BlogPostPublicationRequestRepository;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.UserBlogSettingsRepository;
import com.mannschaft.app.cms.repository.BlogRanchTransportRepository;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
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
 * 本人の個人設定を30日後に強消去する。本文・共同業務データは対象外。
 *
 * <p>あわせて、掲載申請（CMP-261207-0834）の申請者 {@code applicant_id} と、本人が承認・却下・取り下げをした行の
 * {@code reviewer_id}（作者の自己取り下げでは作者本人が入る）を NULL にして本人との紐付けを断つ
 * （申請行そのものは掲載先の審査の記録として残す。AC-58c・58f・58g）。退会申請の時点で申請は取消・取り下げ済み
 * （{@link BlogPublicationWithdrawalEventListener}）。</p>
 *
 * <p>さらに退会者の記事（公開写し・チーム／組織の直接投稿・論理削除済み含む）の本名の写し
 * {@code author_real_name_snapshot} を「退会済みユーザー」へ上書きする（CMP-261217-1530。F19.1 §11.1・F12.3 Phase 2）。
 * {@code author_id} は孤児IDのまま残す。上書きは個人設定の削除と同一TXで行い、失敗時は cms ドメイン全体が巻き戻る。</p>
 */
@Component
@RequiredArgsConstructor
public class UserBlogSettingsPurgeEventListener {

    /** 退会者の記事に残る本名の写しの置換先（UserEntity の弱匿名化表示名と同じ文言）。 */
    static final String ANONYMOUS_AUTHOR_NAME = "退会済みユーザー";

    private final UserBlogSettingsRepository userBlogSettingsRepository;
    private final BlogRanchTransportRepository ranchTransport;
    private final BlogPostPublicationRequestRepository publicationRequestRepository;
    private final BlogPostRepository blogPostRepository;
    private final AccountPurgeCompletionService completionService;
    private final AccountPurgeFailureRecorder failureRecorder;

    /** 30日後の強匿名化。所有データの削除コミット後にのみ完了を記録する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "完全削除済み利用者の個人設定を消去する。停止すると設定が残留し、消去イベントは再生されない")
    @Async("purge-pool")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAccountPurged(AccountPurgedEvent event) {
        Long userId = event.getUserId();
        try {
            purgeSettings(userId);
        } catch (RuntimeException e) {
            // 匿名化 TX はロールバックして PENDING のまま。失敗は独立TXで ERROR ログ＋監査ログへ残す（§6）
            failureRecorder.record(userId, "cms", e);
            throw e;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    completionService.markDomainSuccess(userId, "cms");
                } catch (RuntimeException e) {
                    // 匿名化はコミット済み・完了記録だけ失敗（PENDING のまま）。ERROR ログ＋監査ログへ残して再試行可能にする
                    failureRecorder.record(userId, "cms", e);
                    throw e;
                }
            }
        });
    }

    /** 手動再試行。呼出元はこの新規TXのコミット成立後に完了状態を更新する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retryPurge(Long userId) {
        purgeSettings(userId);
        return true;
    }

    /** 同じ所有domain内の全削除を一つのTXで実行し、途中失敗を伝播させる。 */
    private void purgeSettings(Long userId) {
        userBlogSettingsRepository.deleteByUserId(userId);
        ranchTransport.deleteForUser(userId);
        publicationRequestRepository.anonymizeApplicant(userId);
        publicationRequestRepository.anonymizeReviewer(userId);
        blogPostRepository.anonymizeAuthorRealNameSnapshot(userId, ANONYMOUS_AUTHOR_NAME);
    }
}
