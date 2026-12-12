package com.mannschaft.app.team.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.organization.dto.ChildOrganizationResponse;
import com.mannschaft.app.organization.dto.OrganizationSummaryResponse;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.service.OrgTeamMembershipView;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.team.dto.TeamSummaryResponse;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import com.mannschaft.app.team.service.TeamOrgMembershipSummary;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** CMP-261005-1055: 詳細・検索に表示する直属の人数を既存の再集計と照合する。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261005-1055: 組織・チームの直属人数")
class ScopeMemberCountConsistencyIT extends AbstractMySqlIntegrationTest {

    private static final int ACTIVE_COUNT = 5;
    private static final PageRequest FIRST_PAGE = PageRequest.of(0, 10);

    @PersistenceContext
    private EntityManager em;

    @Autowired
    private TeamRepository teamRepository;

    @Autowired
    private TeamService teamService;

    @Autowired
    private OrganizationService organizationService;

    private String keyword;
    private TeamEntity team;
    private TeamEntity emptyTeam;
    private OrganizationEntity organization;
    private OrganizationEntity emptyOrganization;

    @BeforeEach
    void setUp() {
        keyword = "cmp1055-" + UUID.randomUUID().toString().substring(0, 12);
        team = persistTeam("t");
        emptyTeam = persistTeam("te");
        organization = persistOrganization("o");
        emptyOrganization = persistOrganization("oe");
    }

    @Test
    @DisplayName("チーム詳細は夜間再集計と同じ5人を数え、応援者専用数は変えない")
    void teamDetailMatchesThePersistedRecalculation() {
        seed(ScopeType.TEAM, team.getId(), persistTeam("other").getId());
        teamRepository.recalculateMemberCounts();
        flushClear();

        assertThat(teamRepository.findById(team.getId()).orElseThrow().getMemberCount())
                .as("実DBに書かれた夜間再集計。期待値はフィクスチャの5人で固定する")
                .isEqualTo((long) ACTIVE_COUNT);
        var response = teamService.getTeam(team.getSlug()).getData();
        assertThat(response.getSocial().supporterCount()).isEqualTo(1L);
        assertThat(response.getMetadata().memberCount()).isEqualTo(ACTIVE_COUNT);
    }

    @Test
    @DisplayName("チーム検索は同じページの直属5人と0人を別々に数える")
    void teamSearchKeepsSeparateCountsForEachResult() {
        seed(ScopeType.TEAM, team.getId(), persistTeam("other", "other-team-").getId());

        assertThat(teamService.searchTeams(keyword, FIRST_PAGE).getData())
                .extracting(TeamSummaryResponse::getSlug, TeamSummaryResponse::getMemberCount,
                        TeamSummaryResponse::getSupporterCount)
                .containsExactlyInAnyOrder(tuple(team.getSlug(), ACTIVE_COUNT, 1L),
                        tuple(emptyTeam.getSlug(), 0, 0L));
    }

    @Test
    @DisplayName("組織詳細は在籍・役職を重複なしで数え、別組織や退会済みを含めない")
    void organizationDetailCountsActiveDirectUsersOnce() {
        seed(ScopeType.ORGANIZATION, organization.getId(), persistOrganization("other").getId());

        assertThat(organizationService.getOrganization(organization.getSlug()).getData()
                .getMetadata().memberCount()).isEqualTo(ACTIVE_COUNT);
    }

    @Test
    @DisplayName("組織検索は同じページの直属5人と0人を別々に数える")
    void organizationSearchKeepsSeparateCountsForEachResult() {
        seed(ScopeType.ORGANIZATION, organization.getId(),
                persistOrganization("other", "other-org-").getId());

        assertThat(organizationService.searchOrganizations(keyword, FIRST_PAGE).getData())
                .extracting(OrganizationSummaryResponse::getSlug, OrganizationSummaryResponse::getMemberCount)
                .containsExactlyInAnyOrder(tuple(organization.getSlug(), ACTIVE_COUNT),
                        tuple(emptyOrganization.getSlug(), 0));
    }

    @Test
    @DisplayName("双方向の加盟一覧は加盟先の直属人数を表示する")
    void affiliationListsUseTheSameDirectCount() {
        seed(ScopeType.TEAM, team.getId(), persistTeam("other").getId());
        seed(ScopeType.ORGANIZATION, organization.getId(), persistOrganization("other-org").getId());
        affiliate(team, organization);
        affiliate(emptyTeam, organization);
        affiliate(team, emptyOrganization);
        flushClear();

        assertThat(teamService.getOrganizations(team.getId()))
                .extracting(TeamOrgMembershipSummary::slug, TeamOrgMembershipSummary::memberCount)
                .containsExactlyInAnyOrder(tuple(organization.getSlug(), ACTIVE_COUNT),
                        tuple(emptyOrganization.getSlug(), 0));
        assertThat(organizationService.getTeams(organization.getId()))
                .extracting(OrgTeamMembershipView::slug, OrgTeamMembershipView::memberCount)
                .containsExactlyInAnyOrder(tuple(team.getSlug(), ACTIVE_COUNT),
                        tuple(emptyTeam.getSlug(), 0));
    }

    @Test
    @DisplayName("組織階層一覧は親の人数を合算せず子ごとの直属人数を表示する")
    void childOrganizationsKeepTheirOwnCounts() {
        var withMembers = persistOrganization("child", keyword, organization.getId());
        var emptyChild = persistOrganization("empty-child", keyword, organization.getId());
        seed(ScopeType.ORGANIZATION, withMembers.getId(), organization.getId());
        Long requesterId = activeUser();
        flushClear();

        assertThat(organizationService.getChildren(organization.getId(), requesterId, null, 10).getData())
                .extracting(ChildOrganizationResponse::getSlug, ChildOrganizationResponse::getMemberCount)
                .containsExactlyInAnyOrder(tuple(withMembers.getSlug(), ACTIVE_COUNT),
                        tuple(emptyChild.getSlug(), 0));
    }

    private void affiliate(TeamEntity team, OrganizationEntity org) {
        em.persist(TeamOrgMembershipEntity.builder()
                .teamId(team.getId())
                .organizationId(org.getId())
                .status(TeamOrgMembershipEntity.Status.ACTIVE)
                .invitedAt(LocalDateTime.now())
                .build());
    }

    private void seed(ScopeType scope, Long scopeId, Long otherId) {
        // 対象の5人: 一般2名、応援者1名、役職のみ1名、在籍と役職の両方を持つ1名。
        Long adminRole = roleId("ADMIN");
        Long deputyRole = roleId("DEPUTY_ADMIN");
        addMembership(scope, scopeId, activeUser(), RoleKind.MEMBER, null);
        addMembership(scope, scopeId, activeUser(), RoleKind.MEMBER, null);
        addMembership(scope, scopeId, activeUser(), RoleKind.SUPPORTER, null);
        addRole(scope, scopeId, activeUser(), adminRole);
        Long dual = activeUser();
        addMembership(scope, scopeId, dual, RoleKind.MEMBER, null);
        addRole(scope, scopeId, dual, deputyRole);

        addMembership(scope, scopeId, activeUser(), RoleKind.MEMBER, LocalDateTime.now().minusDays(1));
        Long frozen = persistUser(UserEntity.UserStatus.FROZEN);
        addMembership(scope, scopeId, frozen, RoleKind.MEMBER, null);
        addRole(scope, scopeId, frozen, adminRole);
        Long deleted = activeUser();
        addMembership(scope, scopeId, deleted, RoleKind.MEMBER, null);
        addRole(scope, scopeId, deleted, adminRole);
        addMembership(scope, otherId, activeUser(), RoleKind.MEMBER, null);
        addRole(scope, otherId, activeUser(), adminRole);

        em.flush();
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", deleted)
                .executeUpdate();
        flushClear();
    }

    private TeamEntity persistTeam(String suffix) {
        return persistTeam(suffix, keyword);
    }

    private TeamEntity persistTeam(String suffix, String namePrefix) {
        TeamEntity result = TeamEntity.builder()
                .slug(keyword + "-" + suffix)
                .name(namePrefix + "-" + suffix)
                .visibility(TeamEntity.Visibility.PUBLIC)
                .supporterEnabled(true)
                .memberCount(0L)
                .build();
        em.persist(result);
        return result;
    }

    private OrganizationEntity persistOrganization(String suffix) {
        return persistOrganization(suffix, keyword);
    }

    private OrganizationEntity persistOrganization(String suffix, String namePrefix) {
        return persistOrganization(suffix, namePrefix, null);
    }

    private OrganizationEntity persistOrganization(String suffix, String namePrefix, Long parentId) {
        OrganizationEntity result = OrganizationEntity.builder()
                .slug(keyword + "-" + suffix)
                .name(namePrefix + "-" + suffix)
                .orgType(OrganizationEntity.OrgType.OTHER)
                .parentOrganizationId(parentId)
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                .supporterEnabled(true)
                .build();
        em.persist(result);
        return result;
    }

    private Long activeUser() {
        return persistUser(UserEntity.UserStatus.ACTIVE);
    }

    private Long persistUser(UserEntity.UserStatus status) {
        UserEntity user = UserEntity.builder()
                .email("cmp1055-" + UUID.randomUUID() + "@example.com")
                .lastName("集計")
                .firstName("対象")
                .displayName("集計対象")
                .status(status)
                .locale("ja")
                .timezone("Asia/Tokyo")
                .isSearchable(true)
                .build();
        em.persist(user);
        return user.getId();
    }

    private Long roleId(String role) {
        RoleSeedSupport.ensureCanonical(em, role);
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :name")
                .setParameter("name", role)
                .getSingleResult()).longValue();
    }

    private void addMembership(ScopeType scope, Long scopeId, Long userId, RoleKind role, LocalDateTime leftAt) {
        em.persist(MembershipEntity.builder()
                .userId(userId)
                .scopeType(scope)
                .scopeId(scopeId)
                .roleKind(role)
                .joinedAt(LocalDateTime.now().minusDays(2))
                .leftAt(leftAt)
                .build());
    }

    private void addRole(ScopeType scope, Long scopeId, Long userId, Long roleId) {
        var grant = UserRoleEntity.builder().userId(userId).roleId(roleId);
        if (scope == ScopeType.TEAM) {
            grant.teamId(scopeId);
        } else {
            grant.organizationId(scopeId);
        }
        em.persist(grant.build());
    }

    private void flushClear() {
        em.flush();
        em.clear();
    }
}
