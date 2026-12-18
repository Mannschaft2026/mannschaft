package com.mannschaft.app.social.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.social.repository.UserSocialProfileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261008-1704 試練（PR-A / BE①）: 30 日後の物理削除（{@link AccountPurgedEvent}）で social のフォロー行を
 * 両方向とも削除する購読と、その手動再試行（軍議案 §2.3 高1・殿の補正 高1）。
 *
 * <p>形は既存の purge リスナー（{@code ActivityStatsSettingsPurgeEventListener}）に揃える:
 * {@code @Async("purge-pool")}・REQUIRES_NEW・AFTER_COMMIT・{@code @BackgroundFeaturePolicy}、
 * 削除のコミット後にだけ {@code AccountPurgeCompletionService#markDomainSuccess(userId, "social")}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261008-1704 SocialAnonymizationEventListener — 退会確定の購読（試練）")
class SocialAccountPurgeListenerTest {

    @Mock
    private FollowRepository followRepository;
    @Mock
    private UserSocialProfileRepository userSocialProfileRepository;
    @Mock
    private AccountPurgeCompletionService completionService;
    @InjectMocks
    private SocialAnonymizationEventListener listener;

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("AC-20a: AccountPurgedEvent で両方向の USER フォローを削除し、コミット後にだけ social の完了を記録する")
    void onAccountPurged_deletesAndMarksAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();

        listener.onAccountPurged(new AccountPurgedEvent(42L, "a".repeat(64)));

        verify(followRepository).deleteAllByUserId(42L, FollowerType.USER);
        verifyNoInteractions(completionService);
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        verify(completionService).markDomainSuccess(42L, "social");
    }

    @Test
    @DisplayName("AC-20c: 再試行はフォロー行を両方向とも削除して成功を返す（完了記録は呼出元が行う）")
    void retryPurge_deletes() {
        assertThat(listener.retryPurge(42L)).isTrue();
        verify(followRepository).deleteAllByUserId(42L, FollowerType.USER);
        verifyNoInteractions(completionService);
    }

    @Test
    @DisplayName("§2.3: 購読の形は既存の purge リスナーに揃える（purge-pool・REQUIRES_NEW・AFTER_COMMIT・背景機能の理由）")
    void listenerShape() throws NoSuchMethodException {
        Method method = SocialAnonymizationEventListener.class.getMethod("onAccountPurged", AccountPurgedEvent.class);

        assertThat(method.getAnnotation(Async.class)).isNotNull();
        assertThat(method.getAnnotation(Async.class).value()).isEqualTo("purge-pool");
        assertThat(method.getAnnotation(Transactional.class)).isNotNull();
        assertThat(method.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.REQUIRES_NEW);
        assertThat(method.getAnnotation(TransactionalEventListener.class)).isNotNull();
        assertThat(method.getAnnotation(TransactionalEventListener.class).phase())
                .isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(method.getAnnotation(BackgroundFeaturePolicy.class)).isNotNull();
        assertThat(method.getAnnotation(BackgroundFeaturePolicy.class).reason()).isNotBlank();

        Method retry = SocialAnonymizationEventListener.class.getMethod("retryPurge", Long.class);
        assertThat(retry.getAnnotation(Transactional.class)).isNotNull();
        assertThat(retry.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.REQUIRES_NEW);
    }
}
