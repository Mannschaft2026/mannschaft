package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261207-0833: ブログ設定（掲載申請の承認不要設定）の並行保存が実 DB で 409（CMS_009）になることを確かめる。
 *
 * <p>テスト全体のトランザクションは置かず、実 HTTP フィルタ経由で2スレッドを CountDownLatch で同時に開始する
 * （BlogPostOptimisticLockConcurrencyIT と同じ型）。</p>
 * <ul>
 *   <li>行が無いスコープへの初回保存（version 0）の同時実行: 一意キー違反、または後発が version 照合で弾かれる</li>
 *   <li>既存行の同じ version での並行更新: 後発が version 照合で弾かれる、または flush 時の楽観ロック失敗</li>
 * </ul>
 * <p>どちらの交錯順でも「200 が1件・409 が1件」で、行は1行だけ・version は 1 つだけ進む。
 * 行は確定するので、チーム・メールはテストごとに一意にする。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0833 ブログ設定の並行保存（実 DB）")
class BlogScopeSettingsConcurrencyIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager em;

    @RepeatedTest(5)
    @DisplayName("行が無いスコープへの初回保存（version 0）を同時に2本投げると 200 と 409 が1件ずつで、行は1行だけできる")
    void 初回保存の同時実行は片方だけ成功する() throws Exception {
        Fixture f = fixture();

        race(f, 0);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM blog_scope_settings WHERE team_id = ?", Integer.class, f.teamId)).isEqualTo(1);
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT publication_auto_approve, version FROM blog_scope_settings WHERE team_id = ?", f.teamId);
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(1);
        assertThat(flag(row.get("publication_auto_approve"))).isTrue();
    }

    @RepeatedTest(5)
    @DisplayName("既存行を同じ version で並行に更新すると 200 と 409 が1件ずつで、version は 1 つだけ進む")
    void 既存行の並行更新は片方だけ成功する() throws Exception {
        Fixture f = fixture();
        MvcResult first = mockMvc.perform(put("/api/v1/teams/{teamId}/blog/settings", f.teamId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("publicationAutoApprove", false, "version", 0)))
                        .with(user(String.valueOf(f.adminId))))
                .andReturn();
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        int version = jdbcTemplate.queryForObject(
                "SELECT version FROM blog_scope_settings WHERE team_id = ?", Integer.class, f.teamId);

        race(f, version);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT publication_auto_approve, version FROM blog_scope_settings WHERE team_id = ?", f.teamId);
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(version + 1);
        assertThat(flag(row.get("publication_auto_approve"))).isTrue();
    }

    private static boolean flag(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return ((Number) value).intValue() != 0;
    }

    private record Fixture(long teamId, long adminId) {
    }

    private Fixture fixture() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        long[] ids = transactionTemplate.execute(status -> {
            Long teamId = TeamOrgFixtureHelper.insertTeam(em, "並行設定チーム", "bss-cc-" + key);
            UserEntity admin = UserEntity.builder().email("bss-cc-" + key + "@example.com")
                    .lastName("試練").firstName("admin").displayName("並行 admin").isSearchable(true)
                    .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
            em.persist(admin);
            MembershipTestHelper.insertUserRole(em, admin.getId(), "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, admin.getId(), ScopeType.TEAM, teamId, RoleKind.MEMBER);
            em.flush();
            return new long[]{teamId, admin.getId()};
        });
        return new Fixture(ids[0], ids[1]);
    }

    /** 同じ version で ON にする PUT を2本、CountDownLatch で同時に投げ、200 が1件・409（CMS_009）が1件になることを確かめる。 */
    private void race(Fixture f, int version) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("publicationAutoApprove", true, "version", version));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Callable<MvcResult> call = () -> {
                    ready.countDown();
                    go.await();
                    return mockMvc.perform(put("/api/v1/teams/{teamId}/blog/settings", f.teamId)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body)
                                    .with(user(String.valueOf(f.adminId))))
                            .andReturn();
                };
                futures.add(pool.submit(call));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            int ok = 0;
            int conflict = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(60, TimeUnit.SECONDS);
                int status = result.getResponse().getStatus();
                if (status == 200) {
                    ok++;
                } else if (status == 409) {
                    conflict++;
                    assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                            .path("error").path("code").asText()).isEqualTo("CMS_009");
                } else {
                    throw new AssertionError("想定外のステータス " + status + ": " + result.getResponse().getContentAsString());
                }
            }
            assertThat(ok).as("200 の件数").isEqualTo(1);
            assertThat(conflict).as("409 の件数").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
