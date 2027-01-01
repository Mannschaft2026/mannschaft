package com.mannschaft.app.todo.event;

import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.repository.ProjectMilestoneRepository;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.security.ProjectAccessGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.MessageSource;

import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * マイルストーン解除の通知の行き先（CMP-261230-1946）。どの行き先も、画面に実在するページにする。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MilestoneNotificationListenerTest {

    private static final Long USER_ID = 5L;
    private static final Long SCOPE_ID = 9L;

    @Mock
    private NotificationService notificationService;
    @Mock
    private NotificationDispatchService notificationDispatchService;
    @Mock
    private ProjectMilestoneRepository milestoneRepository;
    @Mock
    private ProjectRepository projectRepository;
    @Mock
    private TodoRepository todoRepository;
    @Mock
    private TodoAssigneeRepository todoAssigneeRepository;
    @Mock
    private ProjectAccessGuard projectAccessGuard;
    @Mock
    private TeamService teamService;
    @Mock
    private OrganizationService organizationService;
    @Mock
    private MessageSource messageSource;
    @Mock
    private UserLocaleCache userLocaleCache;
    @InjectMocks
    private MilestoneNotificationListener listener;

    @ParameterizedTest(name = "{0} slug={1} → {2}")
    @DisplayName("通知を押したときの行き先は、所ごとのプロジェクト詳細。所が消えていて slug が無ければマイページの一覧")
    @CsvSource({
            "PERSONAL, , /my/projects/7?milestone=70",
            "TEAM, blue, /teams/blue/projects/7?milestone=70",
            "ORGANIZATION, green, /organizations/green/projects/7?milestone=70",
            "TEAM, , /my/projects",
            "ORGANIZATION, , /my/projects"
    })
    void actionUrlPointsToExistingPage(TodoScopeType scopeType, String slug, String expected) {
        ProjectEntity project = ProjectEntity.builder().id(7L).scopeType(scopeType).scopeId(SCOPE_ID)
                .title("企画").createdBy(USER_ID).build();
        ProjectMilestoneEntity milestone = ProjectMilestoneEntity.builder().id(70L).projectId(7L).title("節目").build();
        given(milestoneRepository.findById(70L)).willReturn(Optional.of(milestone));
        given(projectRepository.findByIdAndDeletedAtIsNull(7L)).willReturn(Optional.of(project));
        given(projectAccessGuard.filterViewers(eq(project), any())).willReturn(Set.of(USER_ID));
        given(teamService.getSlugById(SCOPE_ID)).willReturn(slug);
        given(organizationService.getSlugById(SCOPE_ID)).willReturn(slug);

        listener.onMilestoneUnlocked(new MilestoneUnlockedEvent(7L, 70L, null, true));

        verify(notificationService).createNotification(eq(USER_ID), eq("MILESTONE_FORCE_UNLOCKED"), any(), any(), any(),
                eq("MILESTONE"), eq(70L), any(), eq(SCOPE_ID), eq(expected), any());
    }
}
