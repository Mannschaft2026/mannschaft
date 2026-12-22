package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 運営宛て人通報の処理者を現役のシステム管理者に限定する。 */
@Component
@RequiredArgsConstructor
public class PlatformPersonReportAccess {
    private final AccessControlService access;

    public void check(Long actor) {
        access.checkSystemAdmin(actor);
        if (!access.isActiveUser(actor)) throw new BusinessException(CommonErrorCode.COMMON_002);
    }
}
