package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.api.ShiftBudgetThresholdNoticeApi;
import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.notification.fanout.FanoutRecipientSource;
import com.mannschaft.app.shiftbudget.repository.BudgetThresholdAlertRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** 公開処理が閾値発火時に保存した宛先をキーセットで供給する。 */
@Component
@RequiredArgsConstructor
class ShiftBudgetThresholdFanoutRecipientSource implements FanoutRecipientSource {

    private final BudgetThresholdAlertRepository alerts;
    private final UserLocaleCache locales;

    @Override
    public String scopeType() {
        return ShiftBudgetThresholdNoticeApi.RECIPIENT_SCOPE;
    }

    @Override
    public List<FanoutRecipient> nextPage(FanoutPageRequest request) {
        if (request.shardCount() != 1) {
            throw new IllegalArgumentException("予算閾値の固定宛先は単一シャードで読みます");
        }
        var ids = alerts.findPublicationRecipients(Long.parseLong(request.scopeRef()),
                request.cursorSubjectId(), request.limit());
        var resolved = locales.getLocales(ids);
        return ids.stream().map(id -> new FanoutRecipient(id, resolved.getOrDefault(id, "ja"))).toList();
    }
}
