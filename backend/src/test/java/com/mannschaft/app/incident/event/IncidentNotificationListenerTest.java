package com.mannschaft.app.incident.event;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.NameResolverService;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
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
 * 名前を引けないときと、名前・件名に記号が入るときの本文もここで見る（CMP-261230-1619）。
 * そのほかの宛先・文面・行き先は実 DB の {@code IncidentNotificationIT} が正本。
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
    @Mock private NameResolverService nameResolverService;
    @Spy private ResourceBundleMessageSource messageSource = messages();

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

    @ParameterizedTest(name = "名前の取得が{0}")
    @ValueSource(strings = {"例外", "該当なし", "空白"})
    @DisplayName("1619 AC-5: 名前を引けないときは、接頭辞なしの本文で届ける")
    void 名前が引けなくても接頭辞なしで届ける(String failure) {
        givenReported(incident(3L));
        if ("例外".equals(failure)) {
            given(nameResolverService.resolveTeamNames(List.of(TEAM_ID))).willThrow(new IllegalStateException("失敗"));
        } else {
            given(nameResolverService.resolveTeamNames(List.of(TEAM_ID)))
                    .willReturn("空白".equals(failure) ? Map.of(TEAM_ID, " ") : Map.of());
        }

        listener.onReported(reported(3L));

        assertThat(deliveredMessage(3L, Locale.JAPANESE).body())
                .isEqualTo("「件名」が報告されました。内容を確認してください。");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ja | チーム「%s」: 「%s」が報告されました。内容を確認してください。
            en | Team "%s": "%s" has been reported. Please review the details.
            zh | 团队“%s”：“%s”已被报告。请查看详情。
            ko | 팀 "%s": "%s" 인시던트가 보고되었습니다. 내용을 확인해 주세요.
            es | Equipo «%s»: Se ha notificado el incidente «%s». Revise los detalles.
            de | Team „%s“: „%s“ wurde gemeldet. Bitte prüfen Sie die Einzelheiten.
            """)
    @DisplayName("1619 AC-6: 名前や件名の {0}・'・<・& はそのまま表示される。名前は1回の配送で1回だけ引く")
    void 記号を含む名前と件名はそのまま表示される(String language, String expected) {
        String name = "O'Brien {0} {1} <b> & ''";
        String title = "it's {0} {1} <i> & ''";
        IncidentEntity incident = incident(3L);
        given(incident.getTitle()).willReturn(title);
        givenReported(incident);
        given(nameResolverService.resolveTeamNames(List.of(TEAM_ID))).willReturn(Map.of(TEAM_ID, name));

        listener.onReported(reported(3L));

        NotificationHelper.LocalizedMessageBuilder builder = deliveredBuilder(3L);
        Locale locale = Locale.forLanguageTag(language);
        assertThat(builder.build(ADMIN_ID, locale).body()).isEqualTo(expected.formatted(name, title));
        builder.build(ADMIN_ID, locale);
        verify(nameResolverService).resolveTeamNames(List.of(TEAM_ID));
    }

    private void givenReported(IncidentEntity incident) {
        given(incidentRepository.findByIdAndDeletedAtIsNull(3L)).willReturn(Optional.of(incident));
        given(roleService.getAdminUserIdsByTeamId(TEAM_ID)).willReturn(List.of(ADMIN_ID));
        given(userStatusLookupService.filterActive(any())).willReturn(Set.of(ADMIN_ID));
        given(incidentAccessGuard.filterDetailViewers(any(), any())).willReturn(List.of(ADMIN_ID));
        given(teamService.getSlugById(TEAM_ID)).willReturn("my-team");
    }

    private static IncidentReportedEvent reported(Long id) {
        IncidentReportedEvent event = mock(IncidentReportedEvent.class);
        given(event.getIncidentId()).willReturn(id);
        given(event.getPriority()).willReturn("MEDIUM");
        return event;
    }

    private NotificationHelper.LocalizedMessageBuilder deliveredBuilder(Long incidentId) {
        ArgumentCaptor<NotificationHelper.LocalizedMessageBuilder> captor =
                ArgumentCaptor.forClass(NotificationHelper.LocalizedMessageBuilder.class);
        verify(notificationHelper).notifyAllLocalized(any(), any(), any(NotificationPriority.class), any(),
                eq(incidentId), any(), any(), any(), any(), captor.capture());
        return captor.getValue();
    }

    private NotificationHelper.LocalizedMessage deliveredMessage(Long incidentId, Locale locale) {
        return deliveredBuilder(incidentId).build(ADMIN_ID, locale);
    }

    private static ResourceBundleMessageSource messages() {
        ResourceBundleMessageSource source = new ResourceBundleMessageSource();
        source.setBasename("messages");
        source.setDefaultEncoding("UTF-8");
        source.setFallbackToSystemLocale(false);
        return source;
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
