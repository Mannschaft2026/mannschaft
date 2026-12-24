package com.mannschaft.app.timeline;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261216-0924 検分の指摘「編集・削除・ピンで同じ投稿を 2 回取得している」の是正（性能条件「同じ投稿の重複取得を追加しない」）。
 *
 * <p>到達判定（Controller・トランザクションの外）で取得した投稿を Service へ渡し、Service はトランザクションの中で
 * 取り直さない。{@code open-in-view: false} なので、取り直せば 2 回目の取得になる。HTTP の入口から本番と同じく
 * コミットまで通し、Hibernate の statistics で {@link TimelinePostEntity} の読み込みが各操作 1 回であることを固定する。
 * statistics は SessionFactory 全体で共有されるため {@link Isolated}。応答と書き込みの結果も確かめる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("timeline 投稿の編集・削除・ピンは投稿を 1 回だけ取得する（CMP-261216-0924）")
class TimelinePostManagementSingleFetchIT extends AbstractMySqlIntegrationTest {

    private static final Long ADMIN = 94_601L;
    private static final Long TEAM = 72_601L;

    @Autowired private MockMvc mockMvc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    private Long postId;

    @BeforeEach
    void seed() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            MembershipTestHelper.insertActiveUser(em, ADMIN);
            MembershipTestHelper.insertMembership(em, ADMIN, ScopeType.TEAM, TEAM, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, ADMIN, "ADMIN", TEAM, null);
            TimelinePostEntity post = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM).scopeId(TEAM).userId(ADMIN)
                    .postedAsType(PostedAsType.USER).content("取得回数の確認").status(PostStatus.PUBLISHED)
                    .reactionCount(3).build();
            em.persist(post);
            em.flush();
            postId = post.getId();
        });
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM timeline_post_edits WHERE timeline_post_id IN (SELECT id FROM timeline_posts WHERE user_id = ?)",
                ADMIN);
        jdbc.update("DELETE FROM timeline_posts WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM memberships WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM users WHERE id = ?", ADMIN);
    }

    @Test
    @DisplayName("編集（PATCH）は投稿を 1 回だけ取得し、本文・編集回数を書き、ほかの列（リアクション数）は変えない")
    void edit_loadsPostOnce() throws Exception {
        long loads = loadsDuring(patch("/api/v1/timeline/posts/" + postId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"編集後\"}"), 200);

        assertThat(loads).as("TimelinePostEntity の読み込み回数").isEqualTo(1);
        Map<String, Object> row = row();
        assertThat(row.get("content")).isEqualTo("編集後");
        assertThat(((Number) row.get("edit_count")).intValue()).isEqualTo(1);
        assertThat(((Number) row.get("reaction_count")).intValue()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT content_before FROM timeline_post_edits WHERE timeline_post_id = ?",
                String.class, postId)).isEqualTo("取得回数の確認");
    }

    @Test
    @DisplayName("ピン留め（POST /pin）は投稿を 1 回だけ取得し、ピン留め状態を書く")
    void pin_loadsPostOnce() throws Exception {
        long loads = loadsDuring(post("/api/v1/timeline/posts/" + postId + "/pin").param("pinned", "true"), 200);

        assertThat(loads).as("TimelinePostEntity の読み込み回数").isEqualTo(1);
        assertThat(String.valueOf(row().get("is_pinned"))).isIn("true", "1");
    }

    @Test
    @DisplayName("削除（DELETE）は投稿を 1 回だけ取得し、論理削除する")
    void delete_loadsPostOnce() throws Exception {
        long loads = loadsDuring(delete("/api/v1/timeline/posts/" + postId), 204);

        assertThat(loads).as("TimelinePostEntity の読み込み回数").isEqualTo(1);
        Map<String, Object> row = row();
        assertThat(row.get("deleted_at")).isNotNull();
        assertThat(row.get("status")).isEqualTo("DELETED");
    }

    private long loadsDuring(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(ADMIN), null, List.of()));
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        long loads;
        MvcResult result;
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            result = mockMvc.perform(request).andReturn();
            loads = stats.getEntityStatistics(TimelinePostEntity.class.getName()).getLoadCount();
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(expectedStatus);
        return loads;
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT content, edit_count, reaction_count, is_pinned, deleted_at, status "
                + "FROM timeline_posts WHERE id = ?", postId);
    }
}
