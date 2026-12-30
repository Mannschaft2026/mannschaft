package com.mannschaft.app.incident.event;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.incident.service.IncidentAccessGuard;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.MessageSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * SLA 超過と定期メンテナンスの自動生成のまとめ通知で、1件の失敗が残りを止めないことの単体テスト（CMP-261230-0855）。
 * 宛先・文面・行き先は実 DB の {@code IncidentNotificationIT} が正本。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("IncidentNotificationListener 単体テスト")
class IncidentNotificationListenerTest {

    private static final Long TEAM_ID = 7L;
    private static final Long ADMIN_ID = 10L;

    @Mock private IncidentRepository incidentRepository;
    @Mock private IncidentAssignmentRepository assignmentRepository;
    @Mock private IncidentAccessGuard incidentAccessGuard;
    @Mock private UserStatusLookupService userStatusLookupService;
    @Mock private RoleService roleService;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @Mock private NotificationHelper notificationHelper;
    @Mock private MessageSource messageSource;

    @InjectMocks private IncidentNotificationListener listener;

    @Test
    @DisplayName("SLA 超過: 取得に失敗した件・送信に失敗した件があっても、残りの件は通知する")
    void SLA超過は一件の失敗で残りを止めない() {
        givenFirstTwoFail();
        given(assignmentRepository.findByIncidentIdAndAssigneeTypeOrderByIdAsc(anyLong(), eq("USER")))
                .willReturn(List.of());

        listener.onSlaBreached(new IncidentSlaBreachedEvent(List.of(1L, 2L, 3L)));

        verifyThirdNotified("INCIDENT_SLA_BREACHED", NotificationPriority.URGENT);
    }

    @Test
    @DisplayName("定期メンテナンスの自動生成: 取得に失敗した件・送信に失敗した件があっても、残りの件は通知する")
    void 自動生成は一件の失敗で残りを止めない() {
        givenFirstTwoFail();

        listener.onMaintenanceGenerated(new MaintenanceIncidentsGeneratedEvent(List.of(1L, 2L, 3L)));

        verifyThirdNotified("INCIDENT_REPORTED", NotificationPriority.NORMAL);
    }

    /** 1件目は取得に、2件目は送信に失敗し、3件目は成功する。 */
    private void givenFirstTwoFail() {
        IncidentEntity sendFails = incident(2L);
        IncidentEntity ok = incident(3L);
        given(incidentRepository.findByIdAndDeletedAtIsNull(1L)).willThrow(new IllegalStateException("DB 失敗"));
        given(incidentRepository.findByIdAndDeletedAtIsNull(2L)).willReturn(Optional.of(sendFails));
        given(incidentRepository.findByIdAndDeletedAtIsNull(3L)).willReturn(Optional.of(ok));
        given(roleService.getAdminUserIdsByTeamId(TEAM_ID)).willReturn(List.of(ADMIN_ID));
        given(userStatusLookupService.filterActive(any())).willReturn(Set.of(ADMIN_ID));
        given(incidentAccessGuard.filterDetailViewers(any(), any())).willReturn(List.of(ADMIN_ID));
        given(teamService.getSlugById(TEAM_ID)).willReturn("my-team");
        willThrow(new IllegalStateException("送信失敗")).given(notificationHelper).notifyAllLocalized(
                any(), any(), any(NotificationPriority.class), any(), eq(2L), any(), any(), any(), any(), any());
    }

    private void verifyThirdNotified(String type, NotificationPriority priority) {
        verify(notificationHelper).notifyAllLocalized(eq(List.of(ADMIN_ID)), eq(type),
                eq(priority), eq("INCIDENT"), eq(3L), eq(NotificationScopeType.TEAM), eq(TEAM_ID),
                eq("/teams/my-team/incidents?incidentId=3"), isNull(), any());
    }

    private static IncidentEntity incident(Long id) {
        IncidentEntity incident = mock(IncidentEntity.class);
        lenient().when(incident.getId()).thenReturn(id);
        lenient().when(incident.getScopeType()).thenReturn("TEAM");
        lenient().when(incident.getScopeId()).thenReturn(TEAM_ID);
        lenient().when(incident.getTitle()).thenReturn("件名");
        return incident;
    }
}
