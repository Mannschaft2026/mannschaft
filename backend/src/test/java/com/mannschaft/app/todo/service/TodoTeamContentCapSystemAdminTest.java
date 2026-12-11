package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;

/**
 * CMP-261124-0159 PR-SA 回帰: 個人ダッシュボードの「自分の TODO」は担当行から集めたチームで判定するため（担当行は現在の在籍を
 * 保証しない）、非公開チームを離脱した SYSTEM_ADMIN の担当 TODO も除外する（区分 (b)。F00 §20.2 規則 6・AC-0159-23）。
 * 実物の共通の門を {@link AccessControlService} のモックの上で動かす。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-SA: 離脱した SYSTEM_ADMIN の担当 TODO を個人ダッシュボードから除く")
class TodoTeamContentCapSystemAdminTest {

    private static final Long TEAM_ID = 501L;
    private static final Long USER = 7L;

    @Mock private EntityManager entityManager;
    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @Test
    @DisplayName("非公開チームを離脱した SYSTEM_ADMIN の未完了の担当 TODO は除外対象（タイトル・期限・件数を出さない）")
    @SuppressWarnings("unchecked")
    void 離脱したSYSTEM_ADMINの担当TODOは除く() {
        TypedQuery<Long> teamQuery = mock(TypedQuery.class, RETURNS_SELF);
        given(teamQuery.getResultList()).willReturn(List.of(TEAM_ID));
        TypedQuery<Object[]> rowQuery = mock(TypedQuery.class, RETURNS_SELF);
        given(rowQuery.getResultList()).willReturn(List.<Object[]>of(new Object[]{90L, LocalDate.of(2026, 1, 1)}));
        given(entityManager.createQuery(anyString(), eq(Long.class))).willReturn(teamQuery);
        given(entityManager.createQuery(anyString(), eq(Object[].class))).willReturn(rowQuery);
        given(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).willReturn(Set.of(TEAM_ID));
        // 離脱済み（在籍なし）・SYSTEM_ADMIN
        given(accessControlService.getTeamMembershipStates(anyCollection())).willReturn(Map.of());
        given(accessControlService.isSystemAdmin(USER)).willReturn(true);
        given(accessControlService.isRegularMemberOrAbove(any(), any(), any())).willReturn(false);

        TodoTeamContentCapQueryService service = new TodoTeamContentCapQueryService(entityManager,
                new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery));
        TodoTeamContentCapQueryService.PersonalTodoExclusion exclusion =
                service.findPersonalTodoExclusion(USER, LocalDate.of(2026, 12, 1));

        assertThat(exclusion.todoIds()).containsExactly(90L);
        assertThat(exclusion.overdueCount()).isEqualTo(1L);
    }
}
