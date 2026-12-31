package com.mannschaft.app.social.announcement;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261224-0722 AC10b: チーム・組織ダッシュボードのお知らせは、閲覧者が登録者かを {@code mine} で返し、作者 ID は返さない。
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("ダッシュボードのお知らせの mine")
class AnnouncementDashboardMineIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @PersistenceContext private EntityManager em;

    private Long viewerId;
    private Long otherId;

    @BeforeEach
    void setUp() {
        viewerId = saveUser("mine-viewer-" + UUID.randomUUID().toString().substring(0, 8));
        otherId = saveUser("mine-other-" + UUID.randomUUID().toString().substring(0, 8));
    }

    @Test
    @DisplayName("チームダッシュボード: 自分が登録者の項目だけ mine=true、他人・作者なしは false、作者 ID は返さない")
    void チームダッシュボード() throws Exception {
        String slug = "mine-team-" + UUID.randomUUID().toString().substring(0, 8);
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "mine試練チーム", slug);
        MembershipTestHelper.insertMembership(em, viewerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);

        assertMine("/api/v1/dashboard/team/" + slug, "$.data.teamNotices", AnnouncementScopeType.TEAM, teamId);
    }

    @Test
    @DisplayName("組織ダッシュボード: 自分が登録者の項目だけ mine=true、他人・作者なしは false、作者 ID は返さない")
    void 組織ダッシュボード() throws Exception {
        String slug = "mine-org-" + UUID.randomUUID().toString().substring(0, 8);
        Long orgId = TeamOrgFixtureHelper.insertOrganization(em, "mine試練組織", slug);
        MembershipTestHelper.insertMembership(em, viewerId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);

        assertMine("/api/v1/dashboard/organization/" + slug, "$.data.orgNotices",
                AnnouncementScopeType.ORGANIZATION, orgId);
    }

    private void assertMine(String path, String jsonPath, AnnouncementScopeType scope, Long scopeId) throws Exception {
        Long own = saveFeed(scope, scopeId, viewerId);
        Long others = saveFeed(scope, scopeId, otherId);
        Long noAuthor = saveFeed(scope, scopeId, null);
        em.flush();
        em.clear();

        String json = mockMvc.perform(get(path).servletPath(path).with(user(viewerId.toString())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        List<Map<String, Object>> items = JsonPath.read(json, jsonPath);
        assertThat(items).extracting(item -> ((Number) item.get("id")).longValue(), item -> item.get("mine"))
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(own, true),
                        org.assertj.core.groups.Tuple.tuple(others, false),
                        org.assertj.core.groups.Tuple.tuple(noAuthor, false));
        assertThat(items).allSatisfy(item -> assertThat(item).doesNotContainKeys("author_id", "authorId"));
    }

    private Long saveFeed(AnnouncementScopeType scope, Long scopeId, Long authorId) {
        // CMP-261231-1620: ダッシュボードは元スレッドの資格（実在・所有スコープ・F00）を本文プレビューと同じく見るので、
        // 告知と同じ所有スコープの実在するスレッドを元にする（実在しない ID の告知はプレビューが 404 で、ダッシュボードにも出ない）
        com.mannschaft.app.bulletin.entity.BulletinThreadEntity thread =
                com.mannschaft.app.bulletin.entity.BulletinThreadEntity.builder()
                        .scopeType(com.mannschaft.app.bulletin.ScopeType.valueOf(scope.name())).scopeId(scopeId)
                        .authorId(viewerId).title("mine試練のスレッド").body("mine試練の本文").build();
        em.persist(thread);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(scope).scopeId(scopeId)
                .sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(thread.getId())
                .authorId(authorId).titleCache("mine試練").visibility(AnnouncementVisibility.MEMBERS_AND_ABOVE)
                .build();
        em.persist(feed);
        return feed.getId();
    }

    private Long saveUser(String name) {
        UserEntity entity = UserEntity.builder().email(name + "@mine.example.com")
                .lastName("試練").firstName("本人").displayName(name).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
