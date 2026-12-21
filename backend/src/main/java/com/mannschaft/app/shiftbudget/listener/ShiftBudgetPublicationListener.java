package com.mannschaft.app.shiftbudget.listener;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCompletionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 公開とアーカイブ解除を、同一の確実配信入口から予算の業務完了まで処理する。 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetPublicationListener {

    private final ShiftBudgetPublicationCompletionService completion;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "公開した勤務表の予算取消と計上を同じ業務実行で確定する")
    @ModuleEventListener(id = "shiftbudget-publication-request")
    public void receive(ShiftBudgetPublicationRequestedEvent event) {
        completion.complete(event);
    }
}
