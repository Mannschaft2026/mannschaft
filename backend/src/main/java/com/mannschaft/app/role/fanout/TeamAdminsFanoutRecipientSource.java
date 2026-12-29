package com.mannschaft.app.role.fanout;

import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.notification.fanout.FanoutRecipientRowMapper;
import com.mannschaft.app.notification.fanout.FanoutRecipientSource;
import com.mannschaft.app.role.repository.UserRoleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * チーム ADMIN 全員（在籍中・ACTIVE のユーザー）を受信者とする受信者ソース
 * （{@link OrganizationAdminsFanoutRecipientSource} のチーム版）。副管理者は含めない。
 *
 * <p>{@code scope_ref} はチーム ID の文字列。受信者は数名のため、シャード分割は行わない。</p>
 */
@Component
@RequiredArgsConstructor
public class TeamAdminsFanoutRecipientSource implements FanoutRecipientSource {

    /** レジストリ解決キー（{@code notification_fanout_jobs.scope_type} VARCHAR(20)）。 */
    public static final String SCOPE_TYPE = "TEAM_ADMINS";

    private final UserRoleRepository userRoleRepository;

    @Override
    public String scopeType() {
        return SCOPE_TYPE;
    }

    @Override
    public List<FanoutRecipient> nextPage(FanoutPageRequest request) {
        return FanoutRecipientRowMapper.toRecipients(userRoleRepository.findTeamAdminUserIdsKeyset(
                Long.parseLong(request.scopeRef()), request.cursorSubjectId(), request.limit()));
    }
}
