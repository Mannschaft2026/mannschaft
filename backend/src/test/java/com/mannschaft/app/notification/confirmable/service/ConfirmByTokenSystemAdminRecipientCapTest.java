package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-SA 回帰: 未認証の公開確認トークンでは、宛先が SYSTEM_ADMIN でも親チーム上限を免除しない
 * （宛先＝本人以外の資格判定は区分 (b)。F00 §20.2 規則 6「免除は閲覧者本人の既存許可の回復に限る」・§20.5.3）。
 *
 * <p>実物の {@link ScopeContentAccessGate} を {@link AccessControlService} のモックの上で動かし、門の区分の取り違えを検出する。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-SA: 公開確認トークンの宛先は SYSTEM_ADMIN でも上限を免除しない")
class ConfirmByTokenSystemAdminRecipientCapTest {

    private static final Long TEAM_ID = 501L;
    private static final Long RECIPIENT = 7L;
    private static final String TOKEN = "3f0e2c1a-0000-4000-8000-000000000001";

    @Mock private ConfirmableNotificationRepository notificationRepository;
    @Mock private ConfirmableNotificationRecipientRepository recipientRepository;
    @Mock private UserRepository userRepository;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @Test
    @DisplayName("非公開チームで閲覧資格を失った宛先が SYSTEM_ADMIN でも INVALID_TOKEN（確認を記録しない）")
    void 宛先がSYSTEM_ADMINでも免除しない() {
        ScopeContentAccessGate gate = new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery);
        ConfirmableNotificationConfirmService service = new ConfirmableNotificationConfirmService(
                notificationRepository, recipientRepository, userRepository, eventPublisher, gate);
        ConfirmableNotificationRecipientRepository.ConfirmTokenGateView view =
                mock(ConfirmableNotificationRecipientRepository.ConfirmTokenGateView.class);
        given(view.getNotificationId()).willReturn(100L);
        given(view.getRecipientUserId()).willReturn(RECIPIENT);
        given(view.getScopeType()).willReturn(ScopeType.TEAM);
        given(view.getScopeId()).willReturn(TEAM_ID);
        given(recipientRepository.findGateViewByConfirmToken(TOKEN)).willReturn(Optional.of(view));
        given(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).willReturn(Set.of(TEAM_ID));
        given(accessControlService.isRegularMemberOrAbove(RECIPIENT, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isSystemAdmin(RECIPIENT)).willReturn(true);

        assertThatThrownBy(() -> service.confirmByToken(TOKEN))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ConfirmableNotificationErrorCode.INVALID_TOKEN));
        verify(notificationRepository, never()).findByIdForUpdate(any());
        verify(recipientRepository, never()).findByConfirmTokenForUpdate(any());
    }
}
