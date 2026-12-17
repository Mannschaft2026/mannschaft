package com.mannschaft.app.cms.event;

import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.cms.service.BlogPublicationCascadeService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 作者の退会申請で掲載を連動させる（CMP-261207-0834。裁定 Q9=(a)。軍議 AC-58a・58b・58d）。
 *
 * <p>退会申請（{@link WithdrawalRequestedEvent}）と<b>同じトランザクションの同期リスナー</b>で、退会を申請した利用者の
 * 全個人記事の写しを取り下げ、PENDING の申請を取り消し、固定画像の行を消す（{@link BlogPublicationCascadeService}）。
 * 退会申請がロールバックされれば連動も巻き戻る。退会を取り消しても写し・申請は戻さない（再申請で戻す）。
 * 同じイベントを 2 回処理しても結果は変わらない（取り下げ済み・取消済みの行は遷移の対象にならない）。</p>
 *
 * <p>退会の確定（強匿名化）で申請者の {@code applicant_id} を NULL にするのは、cms の強消去リスナー
 * {@link UserBlogSettingsPurgeEventListener} が行う。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogPublicationWithdrawalEventListener {

    private final BlogPublicationCascadeService cascadeService;

    /**
     * 退会申請と同じトランザクションで、作者の掲載を取り下げる。
     *
     * @param event 退会申請イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "退会を申請した作者の名前で掲載先に写しが載り続けないよう、退会受付と同じ取引で必ず取り下げる")
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onWithdrawalRequested(WithdrawalRequestedEvent event) {
        cascadeService.onAuthorWithdrawalRequested(event.getUserId());
    }
}
