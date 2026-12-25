package com.mannschaft.app.onboarding.event;

import com.mannschaft.app.auth.event.UserProfileUpdatedEvent;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.onboarding.service.OnboardingProgressFacade;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * プロフィール（表示名・アバター）の更新を受けて、本人の PROFILE_COMPLETION ステップを自動完了する。
 *
 * <p>プロフィールは利用者に 1 つなので、チーム・組織を問わず進行中の進捗すべてを評価する。
 * 失敗は握りつぶさず、非同期の未捕捉例外として記録させる。</p>
 */
@Component
@RequiredArgsConstructor
public class OnboardingProfileCompletionListener {

    private final OnboardingProgressFacade progressFacade;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。プロフィール更新によるオンボーディング進捗の反映。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleProfileUpdated(UserProfileUpdatedEvent event) {
        progressFacade.evaluateProfileOf(event.getUserId());
    }
}
