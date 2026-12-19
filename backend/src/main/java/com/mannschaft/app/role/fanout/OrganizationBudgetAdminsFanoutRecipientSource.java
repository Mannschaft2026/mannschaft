package com.mannschaft.app.role.fanout;

import com.mannschaft.app.notification.api.ShiftBudgetHourlyRateMissingNoticeApi;
import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.notification.fanout.FanoutRecipientRowMapper;
import com.mannschaft.app.notification.fanout.FanoutRecipientSource;
import com.mannschaft.app.role.repository.UserRoleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** 組織の管理者と予算管理権限を持つ利用者に時給未設定通知を配信する。 */
@Component
@RequiredArgsConstructor
public class OrganizationBudgetAdminsFanoutRecipientSource implements FanoutRecipientSource {

    private final UserRoleRepository userRoleRepository;

    @Override
    public String scopeType() {
        return ShiftBudgetHourlyRateMissingNoticeApi.RECIPIENT_SCOPE;
    }

    @Override
    public List<FanoutRecipient> nextPage(FanoutPageRequest request) {
        long organizationId = Long.parseLong(request.scopeRef());
        return FanoutRecipientRowMapper.toRecipients(userRoleRepository.findOrganizationBudgetAdminUserIdsKeyset(
                organizationId, "BUDGET_ADMIN", request.cursorSubjectId(), request.limit()));
    }
}
