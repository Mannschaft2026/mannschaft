package com.mannschaft.app.joinrequest.controller;

import com.mannschaft.app.joinrequest.entity.JoinRequestEntity;
import com.mannschaft.app.joinrequest.entity.JoinRequestStatus;
import com.mannschaft.app.joinrequest.repository.JoinRequestRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 参加申請の「申請者による取消」と「管理者による審査（承認/却下）」の競合を実 MySQL で固定する
 * （CMP-260909-1033）。
 *
 * <p>取消・承認・却下はいずれも {@code JoinRequestRepository#findByIdForUpdate}（行の悲観ロック）を
 * 取得してから PENDING を確認する。同じ申請へ同時に届いた場合、先にロックを取った側だけが成功し、
 * 後着はロック解放後に更新済みの状態を読んで 409 {@code JOIN_REQUEST_004} になる。
 * 「取消が成功したのにメンバーになっている」「承認されたのに WITHDRAWN になっている」の
 * どちらの不整合も起きないことを、最終状態とメンバーシップの有無で確かめる。</p>
 *
 * <p><b>{@code @Transactional} を付けない理由</b>: テストを 1 本の TX で包むと、別スレッドの
 * リクエストから未コミットのフィクスチャが見えず、行ロックの競合も起こらない。よってフィクスチャは
 * commit させ、{@link AfterEach} で作った行を明示的に後始末する
 * （金型: {@code ShiftRequestSlotUniquenessConcurrencyIT}）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("参加申請の取消×審査の競合（実MySQL・行ロック）")
class JoinRequestWithdrawReviewRaceIT extends AbstractMySqlIntegrationTest {

    /** 競合を何度試すか。毎回どちらが勝っても不整合が起きないことを確かめる。 */
    private static final int ROUNDS = 4;

    @Autowired private MockMvc mockMvc;
    @Autowired private JoinRequestRepository joinRequestRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private TransactionTemplate transactionTemplate;
    @PersistenceContext private EntityManager em;

    private final List<Long> createdUserIds = new ArrayList<>();
    private final List<Long> createdTeamIds = new ArrayList<>();
    private final List<Long> createdOrganizationIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        for (Long teamId : createdTeamIds) {
            jdbcTemplate.update("DELETE FROM join_requests WHERE team_id = ?", teamId);
            jdbcTemplate.update("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ?", teamId);
            jdbcTemplate.update("DELETE FROM user_roles WHERE team_id = ?", teamId);
        }
        for (Long orgId : createdOrganizationIds) {
            jdbcTemplate.update("DELETE FROM join_requests WHERE organization_id = ?", orgId);
            jdbcTemplate.update("DELETE FROM memberships WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", orgId);
            jdbcTemplate.update("DELETE FROM user_roles WHERE organization_id = ?", orgId);
        }
        // users / teams / organizations の行は、承認・却下の AFTER_COMMIT 非同期通知が後から
        // 参照し得るため残す（一意な名前・メールで作っており他テストと衝突しない）。
        createdUserIds.clear();
        createdTeamIds.clear();
        createdOrganizationIds.clear();
    }

    @ParameterizedTest(name = "{0} スコープで 取消 × {1}")
    @CsvSource({"TEAM,approve", "TEAM,reject", "ORGANIZATION,approve", "ORGANIZATION,reject"})
    @DisplayName("AC-8 取消と審査が同時に届いても成功は片方だけで、後着は409。最終状態とメンバーシップが勝者と一致する")
    void 取消と審査の同時実行は片方だけが成功する(String scopeType, String action) throws Exception {
        String uniq = Long.toString(System.nanoTime(), 36);
        Long adminId = transactionTemplate.execute(s -> insertUser("jrrace-admin-" + uniq + "@example.com"));
        Long scopeId = transactionTemplate.execute(s -> {
            Long id = "TEAM".equals(scopeType)
                    ? insertTeam("JRRACE チーム " + uniq, "jr-race-" + uniq)
                    : insertOrganization("JRRACE 組織 " + uniq);
            MembershipTestHelper.insertUserRole(em, adminId,
                    "ADMIN", "TEAM".equals(scopeType) ? id : null, "TEAM".equals(scopeType) ? null : id);
            return id;
        });
        (("TEAM".equals(scopeType)) ? createdTeamIds : createdOrganizationIds).add(scopeId);

        String base = "/api/v1/" + ("TEAM".equals(scopeType) ? "teams/" : "organizations/") + scopeId
                + "/join-requests/";

        for (int round = 0; round < ROUNDS; round++) {
            String email = "jrrace-applicant-" + uniq + "-" + round + "@example.com";
            Long applicantId = transactionTemplate.execute(s -> insertUser(email));
            JoinRequestEntity pending = joinRequestRepository.saveAndFlush(JoinRequestEntity.builder()
                    .teamId("TEAM".equals(scopeType) ? scopeId : null)
                    .organizationId("TEAM".equals(scopeType) ? null : scopeId)
                    .requesterUserId(applicantId)
                    .status(JoinRequestStatus.PENDING)
                    .build());
            UUID requestId = pending.getId();

            CyclicBarrier startLine = new CyclicBarrier(2);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            int withdrawStatus;
            int reviewStatus;
            try {
                Future<Integer> withdraw = executor.submit(() -> {
                    setAuth(applicantId);
                    startLine.await(10, TimeUnit.SECONDS);
                    return mockMvc.perform(post(base + requestId + "/withdraw"))
                            .andReturn().getResponse().getStatus();
                });
                Future<Integer> review = executor.submit(() -> {
                    setAuth(adminId);
                    startLine.await(10, TimeUnit.SECONDS);
                    return mockMvc.perform(post(base + requestId + "/" + action)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{}"))
                            .andReturn().getResponse().getStatus();
                });
                withdrawStatus = withdraw.get(30, TimeUnit.SECONDS);
                reviewStatus = review.get(30, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }

            assertThat(List.of(withdrawStatus, reviewStatus))
                    .as("round %d: 成功（200）はちょうど片方、もう片方は 409（500 や両方成功にならない）", round)
                    .containsExactlyInAnyOrder(200, 409);

            // TX 外の Repository 呼び出しは毎回新しい EntityManager で読むため、コミット済みの最終状態が見える。
            String finalStatus = joinRequestRepository.findById(requestId).orElseThrow().getStatus().name();
            Long memberships = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?"
                            + " AND left_at IS NULL",
                    Long.class, applicantId, scopeType, scopeId);

            if (withdrawStatus == 200) {
                assertThat(finalStatus).as("round %d: 取消が勝ったら WITHDRAWN", round).isEqualTo("WITHDRAWN");
                assertThat(memberships).as("round %d: 取消が勝ったらメンバーにならない", round).isZero();
            } else if ("approve".equals(action)) {
                assertThat(finalStatus).as("round %d: 承認が勝ったら APPROVED", round).isEqualTo("APPROVED");
                assertThat(memberships).as("round %d: 承認が勝ったらメンバーになる", round).isEqualTo(1L);
            } else {
                assertThat(finalStatus).as("round %d: 却下が勝ったら REJECTED", round).isEqualTo("REJECTED");
                assertThat(memberships).as("round %d: 却下ではメンバーにならない", round).isZero();
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // ヘルパー（フィクスチャは TransactionTemplate 内で commit させる）
    // ─────────────────────────────────────────────────────────────────────

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String email) {
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, 'JRRACE', 'テスト', 'JRRACE テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email)
                .getSingleResult()).longValue();
        createdUserIds.add(id);
        return id;
    }

    private Long insertTeam(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, lifecycle_status, supporter_enabled, version, "
                                + "member_count, slug, archived_at, created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 'ACTIVE', 1, 0, 0, :slug, NULL, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, lifecycle_status, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), 'ACTIVE', NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
