package com.mannschaft.app.cms;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostSeriesEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261218-1621 PR3 是正: シリーズ更新（{@code PUT /api/v1/blog/series/{id}}）の<b>実コミット境界</b>の試練。
 *
 * <p>テスト全体を {@code @Transactional} で包むと MockMvc の更新がテスト TX に参加し、コミット境界を再現できない
 * （TEST_CONVENTION §9.7）。そこでこのクラスは外側 TX を張らず、前提データを {@link TransactionTemplate} で明示コミットし、
 * 要求後の状態は別 TX（{@link JdbcTemplate}）から読む。後始末は自分が作った行だけを削除する。</p>
 *
 * <ul>
 *   <li>作成者の照会が失敗して 500 になっても、更新は確定していない（作成者の照会は更新より前）。</li>
 *   <li>更新権限が無い要求（他チーム管理者・SYSTEM_ADMIN）では、作成者を照会せず従来どおり 403
 *       （照会障害を注入しても 403 のまま）。</li>
 * </ul>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 PR3 シリーズ更新の実コミット境界（作成者照会の失敗で更新が残らない・権限なしは 403）")
class BlogSeriesUpdateCommitBoundaryIT extends AbstractMySqlIntegrationTest {

    private static final String SERIES = "/api/v1/blog/series/{id}";
    private static final Pattern SELECT_USERS = Pattern.compile("^\\s*select\\b.*\\b(from|join)\\s+users\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Autowired private MockMvc mockMvc;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private Long otherTeamId;
    private Long adminId;
    private Long otherAdminId;
    private Long systemAdminId;
    private Long creatorId;
    private Long seriesId;
    private String originalName;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        transactionTemplate.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "境界のチーム", "series-commit-team-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "境界の他チーム", "series-commit-other-" + key);
            adminId = saveUser("admin");
            otherAdminId = saveUser("other-admin");
            systemAdminId = saveUser("sysadmin");
            creatorId = saveUser("creator");
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, otherAdminId, "ADMIN", otherTeamId, null);
            MembershipTestHelper.insertMembership(em, otherAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
            originalName = "更新前の連載-" + key;
            BlogPostSeriesEntity series = BlogPostSeriesEntity.builder().teamId(teamId).name(originalName)
                    .createdBy(creatorId).build();
            em.persist(series);
            em.flush();
            seriesId = series.getId();
        });
    }

    @AfterEach
    void cleanUp() {
        List<Long> users = List.of(adminId, otherAdminId, systemAdminId, creatorId);
        List<Long> teams = List.of(teamId, otherTeamId);
        jdbc.update("DELETE FROM blog_post_series WHERE id = ?", seriesId);
        for (Long u : users) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", u);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", u);
        }
        for (Long u : users) {
            jdbc.update("DELETE FROM users WHERE id = ?", u);
        }
        for (Long t : teams) {
            jdbc.update("DELETE FROM teams WHERE id = ?", t);
        }
    }

    @Test
    @DisplayName("AC-9: 更新権限のある要求で作成者の照会が例外なら 500 で、別 TX から見てもシリーズ名は変わっていない")
    void 作成者照会の失敗で更新は確定しない() throws Exception {
        // 作成者は退会受付中（deleted_at あり）にしておき、照会が必要な状態にする（コミット済み）
        jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", creatorId);

        MvcResult res = performFailingUsersAfter(adminId);

        assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(500);
        assertThat(res.getResponse().getContentAsString()).doesNotContain("\"createdBy\"");
        assertThat(jdbc.queryForObject("SELECT name FROM blog_post_series WHERE id = ?", String.class, seriesId))
                .as("別 TX（確定済みの状態）から見たシリーズ名").isEqualTo(originalName);
    }

    @Test
    @DisplayName("AC-10: 他チーム管理者・SYSTEM_ADMIN の更新は、作成者の照会障害を注入しても 403 のまま（作成者を照会しない）で、シリーズ名は変わらない")
    void 権限なしは照会せず403() throws Exception {
        jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", creatorId);

        for (Long outsider : List.of(otherAdminId, systemAdminId)) {
            MvcResult res = performFailingUsersAfter(outsider);
            assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(403);
            assertThat(res.getResponse().getContentAsString()).doesNotContain("\"createdBy\"");
        }
        assertThat(jdbc.queryForObject("SELECT name FROM blog_post_series WHERE id = ?", String.class, seriesId))
                .isEqualTo(originalName);
    }

    /** シリーズ本体（blog_post_series）を読んだ後の users の SELECT を失敗させて更新を呼ぶ。 */
    private MvcResult performFailingUsersAfter(Long viewer) throws Exception {
        AtomicBoolean bodyRead = new AtomicBoolean(false);
        MockHttpServletRequestBuilder request = put(SERIES, seriesId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改題されてはならない\",\"description\":null}");
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String s = sql.toLowerCase(Locale.ROOT);
            // 更新者本人の有効判定（select count(*) from users ...）は認可の一部なので対象外。作成者の表示名照会だけを失敗させる
            if (bodyRead.get() && SELECT_USERS.matcher(s).find() && !s.contains("count(")) {
                throw new IllegalStateException("AC-9 試練: 差し込んだ利用者照会の失敗");
            }
            if (s.startsWith("select") && s.contains("blog_post_series")) {
                bodyRead.set(true);
            }
        })) {
            return mockMvc.perform(request.with(user(viewer.toString()))).andReturn();
        }
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("series-commit-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("境界 " + role).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }
}
