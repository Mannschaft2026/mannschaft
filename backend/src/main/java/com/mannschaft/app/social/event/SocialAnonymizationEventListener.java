package com.mannschaft.app.social.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.auth.event.UserAnonymizedEvent;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.social.repository.UserSocialProfileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 退会匿名化イベントに応答して social ドメインの関連データを削除・無効化するリスナー。
 *
 * <p>処理内容:
 * <ul>
 *   <li>即時匿名化（{@link UserAnonymizedEvent}。休眠経路）: フォロー関係の全削除とソーシャルプロフィールの無効化</li>
 *   <li>30 日後の物理削除（{@link AccountPurgedEvent}。通常の退会確定経路）: フォロー関係の全削除と完了の記録
 *       （CMP-261008-1704）</li>
 * </ul>
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SocialAnonymizationEventListener {

    /** 完了トラッキングのドメイン名（AccountPurgeService・GdprSettingsPurgeRetryService と一致させる）。 */
    public static final String PURGE_DOMAIN = "social";

    private final FollowRepository followRepository;
    private final UserSocialProfileRepository userSocialProfileRepository;
    private final AccountPurgeCompletionService completionService;

    /**
     * ユーザー退会匿名化イベントを受け取り、social ドメインの関連データを削除・無効化する。
     *
     * @param event 退会匿名化イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると退会済み利用者のソーシャル連携情報に個人情報が残存し、退会済みなのに PII が残るという不整合になる")
    @Async("event-pool")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleUserAnonymized(UserAnonymizedEvent event) {
        Long userId = event.getUserId();
        try {
            followRepository.deleteAllByUserId(userId, FollowerType.USER);
            log.debug("ユーザー退会: フォロー関係削除完了: userId={}", userId);

            userSocialProfileRepository.findByUserId(userId).ifPresent(profile -> {
                profile.deactivate();
                userSocialProfileRepository.save(profile);
                log.debug("ユーザー退会: ソーシャルプロフィール無効化完了: userId={}", userId);
            });

            log.info("ユーザー退会: socialドメイン匿名化完了: userId={}", userId);
        } catch (Exception e) {
            log.warn("ユーザー退会: socialドメイン匿名化失敗: userId={}, error={}",
                    userId, e.getMessage(), e);
        }
    }

    /**
     * 30 日後の物理削除（{@link AccountPurgedEvent}。通常の退会確定経路）で、物理削除されたユーザーが絡む
     * USER のフォロー行を両方向とも削除する（CMP-261008-1704 軍議案 §2.3 高1）。削除のコミット後にだけ
     * social ドメインの完了を記録する。失敗したら例外を伝播させて取引をロールバックし、PENDING を残して
     * 管理画面からの再試行（{@link #retryPurge}）に委ねる。
     *
     * <p>削除の前でも失敗した後でも、users 行が無い（有効でない）ので FOLLOWERS_ONLY の読取判定と
     * フォローの作成は相手を弾く（{@code FollowReadabilityQueryImpl}・{@code FollowService#follow}）。</p>
     *
     * @param event 物理削除イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "完全削除済み利用者のフォロー関係を消す。停止すると削除済み利用者の ID を持つフォロー行が残留し、消去イベントは再生されない")
    @Async("purge-pool")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAccountPurged(AccountPurgedEvent event) {
        Long userId = event.getUserId();
        followRepository.deleteAllByUserId(userId, FollowerType.USER);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                completionService.markDomainSuccess(userId, PURGE_DOMAIN);
            }
        });
    }

    /**
     * 手動再試行（CMP-261008-1704 殿の補正 高1）。呼出元はこの新規取引のコミット成立後に完了状態を更新する。
     *
     * @param userId 物理削除されたユーザーID
     * @return 成功なら true
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retryPurge(Long userId) {
        followRepository.deleteAllByUserId(userId, FollowerType.USER);
        return true;
    }
}
