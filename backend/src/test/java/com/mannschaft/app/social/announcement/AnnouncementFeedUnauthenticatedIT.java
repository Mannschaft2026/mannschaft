package com.mannschaft.app.social.announcement;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261206-1822: お知らせ一覧 API の U0（未ログイン）を、<b>本物のセキュリティフィルタ</b>で確かめる受け入れテスト。
 *
 * <p>{@link AnnouncementFeedScopeGateIT} は {@code addFilters=false} のため、トークン無しの要求はフィルタの 401 に届かず、
 * Controller の {@code @PreAuthorize("isAuthenticated()")} の例外になる（本番の挙動ではない）。そこで U0 だけを
 * フィルタ有効の本 IT に分けた。構成は {@link AbstractMySqlIntegrationTest} の既定（{@code @AutoConfigureMockMvc}・
 * {@code @Transactional}・BeanOverride なし）で、既存の IT（例: {@code ShiftHourlyRateScopeContractIT}）と同じコンテキストキーを使う。</p>
 *
 * <p>トークン無しは、実在する公開スコープ・見えないスコープ（MEMBERS_AND_ABOVE / PRIVATE）・PROVISIONED・論理削除・
 * 不在の、数値 ID・slug のいずれでも、cursor／limit の有無・正否にかかわらず同じ 401（応答本文も完全一致）になること。
 * フィルタが Controller・slug 変換器・スコープの門より前で止めるので、スコープの実在は 401 から分からない。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("お知らせ一覧のスコープ門: 未ログインは実フィルタで 401（CMP-261206-1822）")
class AnnouncementFeedUnauthenticatedIT extends AbstractMySqlIntegrationTest {

    private static final long ABSENT_ID = 987_654_321_012L;

    /** cursor／limit の付け方（なし・数値・非数値）。 */
    private static final List<Map<String, String>> PARAMS = List.of(
            Map.of(), Map.of("cursor", "1", "limit", "50"), Map.of("cursor", "abc"), Map.of("limit", "abc"));

    @Autowired private MockMvc mockMvc;
    @PersistenceContext private EntityManager em;

    private String tag;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    @Test
    @DisplayName("[T-U0] チーム: 公開・MEMBERS_AND_ABOVE・PROVISIONED・論理削除・不在の数値 ID／slug すべてで、トークン無しは同じ 401")
    void チームの未ログインは401() throws Exception {
        List<String> paths = new ArrayList<>();
        for (Long id : List.of(insertTeam("PUBLIC", "ACTIVE", false), insertTeam("MEMBERS_AND_ABOVE", "ACTIVE", false),
                insertTeam("PUBLIC", "PROVISIONED", false), insertTeam("PUBLIC", "ACTIVE", true))) {
            paths.add("/api/v1/teams/" + id + "/announcements");
            paths.add("/api/v1/teams/" + slugOf("teams", id) + "/announcements");
        }
        paths.add("/api/v1/teams/" + ABSENT_ID + "/announcements");
        paths.add("/api/v1/teams/absent-" + tag + "/announcements");
        assertAllUnauthorized(paths);
    }

    @Test
    @DisplayName("[O-U0] 組織: 公開・PRIVATE・PROVISIONED・論理削除・不在の数値 ID／slug すべてで、トークン無しは同じ 401")
    void 組織の未ログインは401() throws Exception {
        List<String> paths = new ArrayList<>();
        for (Long id : List.of(insertOrganization("PUBLIC", "ACTIVE", false), insertOrganization("PRIVATE", "ACTIVE", false),
                insertOrganization("PUBLIC", "PROVISIONED", false), insertOrganization("PUBLIC", "ACTIVE", true))) {
            paths.add("/api/v1/organizations/" + id + "/announcements");
            paths.add("/api/v1/organizations/" + slugOf("organizations", id) + "/announcements");
        }
        paths.add("/api/v1/organizations/" + ABSENT_ID + "/announcements");
        paths.add("/api/v1/organizations/absent-" + tag + "/announcements");
        assertAllUnauthorized(paths);
    }

    /** すべての経路・パラメータで 401 になり、応答本文が不在 ID（パラメータなし）の 401 と完全一致すること。 */
    private void assertAllUnauthorized(List<String> paths) throws Exception {
        MockHttpServletResponse reference = perform(get(paths.get(paths.size() - 2)));
        assertThat(reference.getStatus()).as("不在 ID の 401").isEqualTo(401);
        String referenceBody = reference.getContentAsString();
        List<String> failures = new ArrayList<>();
        for (String path : paths) {
            for (Map<String, String> params : PARAMS) {
                MockHttpServletRequestBuilder request = get(path);
                params.forEach(request::param);
                MockHttpServletResponse response = perform(request);
                if (response.getStatus() != 401 || !referenceBody.equals(response.getContentAsString())) {
                    failures.add(path + " " + params + ": 401（本文 \"" + referenceBody + "\"）を期待したが "
                            + response.getStatus() + " " + response.getContentAsString());
                }
            }
        }
        assertThat(failures).isEmpty();
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        // Authorization ヘッダを付けない（トークン無し）。SecurityContext も空のまま
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private String slugOf(String table, Long id) {
        return (String) em.createNativeQuery("SELECT slug FROM " + table + " WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }

    /** slug は VARCHAR(30) のため {@code t-} + 16 桁に収める。 */
    private Long insertTeam(String visibility, String lifecycle, boolean deleted) {
        String slug = "t-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "lifecycle_status, archived_at, deleted_at, created_at, updated_at) "
                                + "VALUES (:name, :vis, 1, 0, 0, :slug, :lifecycle, NULL, "
                                + (deleted ? "NOW()" : "NULL") + ", NOW(), NOW())")
                .setParameter("name", "AFU0 チーム " + slug)
                .setParameter("vis", visibility)
                .setParameter("slug", slug)
                .setParameter("lifecycle", lifecycle)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    /** slug は VARCHAR(30) のため {@code o-} + 16 桁に収める。 */
    private Long insertOrganization(String visibility, String lifecycle, boolean deleted) {
        String slug = "o-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, lifecycle_status, archived_at, deleted_at, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', :vis, 'NONE', 1, 0, :slug, :lifecycle, NULL, "
                                + (deleted ? "NOW()" : "NULL") + ", NOW(), NOW())")
                .setParameter("name", "AFU0 組織 " + slug)
                .setParameter("vis", visibility)
                .setParameter("slug", slug)
                .setParameter("lifecycle", lifecycle)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
