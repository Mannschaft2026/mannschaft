package com.mannschaft.app.joinrequest.controller;

import com.mannschaft.app.joinrequest.entity.JoinRequestEntity;
import com.mannschaft.app.joinrequest.entity.JoinRequestStatus;
import com.mannschaft.app.joinrequest.repository.JoinRequestRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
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
        Long scopeId = createScopeWithAdmin(scopeType, uniq, adminId);
        String base = basePath(scopeType, scopeId);

        for (int round = 0; round < ROUNDS; round++) {
            String email = "jrrace-applicant-" + uniq + "-" + round + "@example.com";
            Long applicantId = transactionTemplate.execute(s -> insertUser(email));
            UUID requestId = createPending(scopeType, scopeId, applicantId);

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

    /**
     * 競合の両方向を決定的に固定する（スレッドの到着順に依存しない）。先着の操作を完了させてから後着を送り、
     * 後着が 409 {@code JOIN_REQUEST_004} になること、先着の結果（最終状態・メンバーシップ）が残ることを確かめる。
     *
     * <p>同時実行版（{@link #取消と審査の同時実行は片方だけが成功する}）は取消が先にロックを取る回が多く、
     * 「承認が先着」の側はたまにしか通らない。そのため承認経路の前提（roles の MEMBER 行）が欠けていても
     * 稀にしか顕在化せず、merge queue で {@code [200, 404]} として不安定に落ちていた。ここで先着の順序を
     * 固定し、どちらが先着でも後着が 409 になることを毎回確かめる。</p>
     */
    @ParameterizedTest(name = "{0} スコープで 先着={1} → 後着={2}")
    @CsvSource({
            "TEAM,withdraw,approve", "TEAM,approve,withdraw", "TEAM,withdraw,reject", "TEAM,reject,withdraw",
            "ORGANIZATION,withdraw,approve", "ORGANIZATION,approve,withdraw",
            "ORGANIZATION,withdraw,reject", "ORGANIZATION,reject,withdraw"})
    @DisplayName("AC-8 先着が確定した申請へ後着の取消・審査が届くと 409 JOIN_REQUEST_004（先着の結果は変わらない）")
    void 先着が確定した申請への後着は409(String scopeType, String first, String second) throws Exception {
        String uniq = Long.toString(System.nanoTime(), 36);
        Long adminId = transactionTemplate.execute(s -> insertUser("jrseq-admin-" + uniq + "@example.com"));
        Long scopeId = createScopeWithAdmin(scopeType, uniq, adminId);
        String base = basePath(scopeType, scopeId);
        Long applicantId = transactionTemplate.execute(s -> insertUser("jrseq-applicant-" + uniq + "@example.com"));
        UUID requestId = createPending(scopeType, scopeId, applicantId);

        int firstStatus = perform(base, requestId, first, "withdraw".equals(first) ? applicantId : adminId);
        int secondStatus = perform(base, requestId, second, "withdraw".equals(second) ? applicantId : adminId);

        assertThat(firstStatus).as("先着 %s は成功する", first).isEqualTo(200);
        assertThat(secondStatus).as("後着 %s は 409（404 にしない）", second).isEqualTo(409);

        String finalStatus = joinRequestRepository.findById(requestId).orElseThrow().getStatus().name();
        Long memberships = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?"
                        + " AND left_at IS NULL",
                Long.class, applicantId, scopeType, scopeId);
        String expectedStatus = switch (first) {
            case "withdraw" -> "WITHDRAWN";
            case "approve" -> "APPROVED";
            default -> "REJECTED";
        };
        assertThat(finalStatus).as("先着 %s の結果が残る", first).isEqualTo(expectedStatus);
        assertThat(memberships).as("承認が先着のときだけメンバーになる")
                .isEqualTo("approve".equals(first) ? 1L : 0L);
    }

    // ─────────────────────────────────────────────────────────────────────
    // ヘルパー（フィクスチャは TransactionTemplate 内で commit させる）
    // ─────────────────────────────────────────────────────────────────────

    /**
     * スコープを作り、管理者を ADMIN にする。
     *
     * <p>承認は {@code MembershipGrantService#grantMemberRole} が {@code roles} の MEMBER 行を引いて付与するため、
     * 本番の Flyway seed（V2.014）と同じく MEMBER 行を用意する。IT は {@code ddl-auto=create} で seed が無く、
     * 他クラスが先に MEMBER 行を作ったかどうかに依存すると、承認が先着した回だけ 404 {@code ROLE_001}
     * （ロール不在）で巻き戻り、後着の取消が成功して {@code [200, 404]} になる。</p>
     */
    private Long createScopeWithAdmin(String scopeType, String uniq, Long adminId) {
        Long scopeId = transactionTemplate.execute(s -> {
            RoleSeedSupport.ensureCanonical(em, "MEMBER");
            Long id = "TEAM".equals(scopeType)
                    ? insertTeam("JRRACE チーム " + uniq, "jr-race-" + uniq)
                    : insertOrganization("JRRACE 組織 " + uniq);
            MembershipTestHelper.insertUserRole(em, adminId,
                    "ADMIN", "TEAM".equals(scopeType) ? id : null, "TEAM".equals(scopeType) ? null : id);
            return id;
        });
        (("TEAM".equals(scopeType)) ? createdTeamIds : createdOrganizationIds).add(scopeId);
        return scopeId;
    }

    private static String basePath(String scopeType, Long scopeId) {
        return "/api/v1/" + ("TEAM".equals(scopeType) ? "teams/" : "organizations/") + scopeId + "/join-requests/";
    }

    private UUID createPending(String scopeType, Long scopeId, Long applicantId) {
        return joinRequestRepository.saveAndFlush(JoinRequestEntity.builder()
                .teamId("TEAM".equals(scopeType) ? scopeId : null)
                .organizationId("TEAM".equals(scopeType) ? null : scopeId)
                .requesterUserId(applicantId)
                .status(JoinRequestStatus.PENDING)
                .build()).getId();
    }

    private int perform(String base, UUID requestId, String action, Long actorId) throws Exception {
        setAuth(actorId);
        try {
            var request = post(base + requestId + "/" + action);
            if (!"withdraw".equals(action)) {
                request = request.contentType(MediaType.APPLICATION_JSON).content("{}");
            }
            return mockMvc.perform(request).andReturn().getResponse().getStatus();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, 'JRRACE', 'テスト', 'JRRACE テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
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
