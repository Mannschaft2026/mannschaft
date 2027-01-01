package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftPositionEntity;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.repository.ShiftPositionRepository;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;


import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * shift ドメイン（{@code ShiftRequestController} / {@code ShiftPositionController}）認可契約テスト。
 *
 * <p>認可根治 Wave6 で per-scope 認可を固定し、CMP-260923-0954 W1 で<b>存在オラクル</b>を解消した。
 * 個別 ID（パスの requestId / positionId、クエリ・本文の scheduleId）を受け取る EP は、
 * 越境（当該チームに所属しない利用者）への応答を<b>不在 ID への応答と完全に一致</b>させる
 * （status・error.code・error.message）。同一チーム内の権限不足は従来どおり 403。
 * {@code ?teamId=} 一覧型は非メンバーに常に同一の 403 のまま（01_authorization_baseline.md §3.3.1）。</p>
 *
 * <h2>EP 別許可主体表（本クラスが固定する契約）</h2>
 * <pre>
 * EP                               | 許可                                         | 同チーム権限不足 | 越境・不在・親削除済み
 * GET  /shifts/requests?scheduleId | ADMIN・DEPUTY_ADMIN                          | 403 COMMON_002   | 404 SHIFT_001
 * GET  /shifts/requests/summary    | 同上                                          | 403 COMMON_002   | 404 SHIFT_001
 * POST /shifts/requests            | 在籍メンバー（SUPPORTER 除く）               | 403 COMMON_002 ※ | 404 SHIFT_001
 * PATCH・DELETE /shifts/requests/id | 提出者本人 / ADMIN・DEPUTY                   | 404 SHIFT_003 ※2 | 404 SHIFT_003
 * PATCH・DELETE /shifts/positions/id| ADMIN・DEPUTY_ADMIN                          | 403 COMMON_002   | 404 SHIFT_004
 * GET・POST /shifts/positions?teamId| 変更なし                                      | 403 COMMON_002   | 常に同一の 403 COMMON_002
 * ※ user_roles のみの ADMIN（在籍なし）は提出を許可しないが 403（404 に化けない）
 * ※2 CMP-261229-1304: 他人の希望の更新・削除は、他人の希望を管理者の形で閲覧できない所属者（一般メンバー・SUPPORTER・
 *    user_roles のみの元管理者）にも不在と同一の 404 SHIFT_003（403 COMMON_002 を残すのは閲覧切替 ON の権限なし
 *    DEPUTY_ADMIN だけ。全主体の網羅は ShiftRequestUpdateDeleteConcealmentContractIT）
 * </pre>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("shift ドメイン（シフト希望・ポジション）認可契約テスト")
class ShiftRequestPositionScopeContractIT extends AbstractMySqlIntegrationTest {

    /** どのテーブルにも存在しない ID（採番が届かない値）。 */
    private static final long MISSING_ID = 987_654_321L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ShiftScheduleRepository scheduleRepository;

    @Autowired
    private ShiftRequestRepository requestRepository;

    @Autowired
    private ShiftPositionRepository positionRepository;

    @Autowired private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;

    private Long adminTeamAId;
    private Long adminTeamBId;
    private Long memberTeamAId;
    private Long member2TeamAId;
    private Long supporterTeamAId;
    private Long userRolesOnlyAdminAId;
    private Long userRolesOnlyDeputyAId;
    private Long systemAdminId;
    private Long outsiderId;

    private Long scheduleAId;        // TEAM A の COLLECTING スケジュール
    private Long requestAId;         // TEAM A のシフト希望（提出者 = memberTeamA）
    private Long positionAId;        // TEAM A のポジション
    private Long deletedScheduleId;  // TEAM A の論理削除済みスケジュール
    private Long orphanRequestId;    // 論理削除済みスケジュールに属する希望（提出者 = memberTeamA）

    @BeforeTransaction
    void createCommittedLifecycleParents() {
        teamAId = insertTeam("WAVE6REQ チームA");
        teamBId = insertTeam("WAVE6REQ チームB");
    }

    @BeforeEach
    void setUp() {

        adminTeamAId = insertUser("wave6-req-admin-team-a@example.com");
        adminTeamBId = insertUser("wave6-req-admin-team-b@example.com");
        memberTeamAId = insertUser("wave6-req-member-team-a@example.com");
        member2TeamAId = insertUser("wave6-req-member2-team-a@example.com");
        supporterTeamAId = insertUser("wave6-req-supporter-team-a@example.com");
        userRolesOnlyAdminAId = insertUser("wave6-req-ur-admin-team-a@example.com");
        userRolesOnlyDeputyAId = insertUser("wave6-req-ur-deputy-team-a@example.com");
        systemAdminId = insertUser("wave6-req-system-admin@example.com");
        outsiderId = insertUser("wave6-req-outsider@example.com");

        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, member2TeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterTeamAId, ScopeType.TEAM, teamAId, RoleKind.SUPPORTER);
        // user_roles のみの管理者（memberships 行なし）
        MembershipTestHelper.insertUserRole(em, userRolesOnlyAdminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, userRolesOnlyDeputyAId, "DEPUTY_ADMIN", teamAId, null);
        // SYSTEM_ADMIN はプラットフォーム級。当該チームの memberships は張らない。
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);

        scheduleAId = saveCollectingSchedule(teamAId, "WAVE6REQ 希望収集中シフト");

        requestAId = saveRequest(scheduleAId, memberTeamAId, LocalDate.of(2026, 3, 2));

        positionAId = positionRepository.save(ShiftPositionEntity.builder()
                .teamId(teamAId)
                .name("キッチン")
                .displayOrder(1)
                .isActive(true)
                .build()).getId();

        ShiftScheduleEntity deleted = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamAId)
                .title("WAVE6REQ 削除済みシフト")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 4, 1))
                .endDate(LocalDate.of(2026, 4, 7))
                .status(ShiftScheduleStatus.COLLECTING)
                .requestDeadline(LocalDateTime.now().plusDays(30))
                .createdBy(adminTeamAId)
                .build());
        deletedScheduleId = deleted.getId();
        orphanRequestId = saveRequest(deletedScheduleId, memberTeamAId, LocalDate.of(2026, 4, 2));
        deleted.softDelete();
        scheduleRepository.save(deleted);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET /shifts/requests?scheduleId=（他メンバー分を含む一覧）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /shifts/requests?scheduleId=（希望一覧）")
    class ListRequests extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-2: 非ADMINメンバー・SUPPORTERは403 COMMON_002")
        void 同チーム権限不足は403() throws Exception {
            for (Long actor : List.of(memberTeamAId, supporterTeamAId)) {
                setAuth(actor);
                expectError(get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()),
                        403, "COMMON_002");
            }
        }

        @Test
        @DisplayName("AC-1: 別チームADMIN・部外者は、実在IDと不在IDで応答が一致（404 SHIFT_001）")
        void 越境は不在と同一応答() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(
                        get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()),
                        get("/api/v1/shifts/requests").param("scheduleId", String.valueOf(MISSING_ID)),
                        404, "SHIFT_001");
            }
        }

        @Test
        @DisplayName("正当ADMINは200（正常系）")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1));
        }

        @Test
        @DisplayName("AC-3（CMP-261125-2114 で改訂）: user_rolesのみのADMIN（在籍なし）も、user_rolesのみのDEPUTY_ADMIN（MANAGE_SHIFTS 無し・切替OFF）も所属者として403")
        void userRolesOnly管理者() throws Exception {
            setAuth(userRolesOnlyAdminAId);
            expectError(get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()), 403, "COMMON_002");
            // CMP-261125-2114: DEPUTY_ADMIN は MANAGE_SHIFTS（かつ在籍）が無ければ管理者の形で見られない。404 には化けさせない。
            setAuth(userRolesOnlyDeputyAId);
            expectError(get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()), 403, "COMMON_002");
        }

        @Test
        @DisplayName("AC-5（CMP-261125-2114 で改訂）: チームロールを持たないSYSTEM_ADMINは部外者と同じ404、親が論理削除済みでも不在と同一の404")
        void SYSTEM_ADMIN() throws Exception {
            setAuth(systemAdminId);
            expectError(get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()), 404, "SHIFT_001");
            assertSameAsMissing(
                    get("/api/v1/shifts/requests").param("scheduleId", deletedScheduleId.toString()),
                    get("/api/v1/shifts/requests").param("scheduleId", String.valueOf(MISSING_ID)),
                    404, "SHIFT_001");
        }

        @Test
        @DisplayName("AC-5: 親が論理削除済みの一覧は、越境者にも不在と同一の404")
        void 親削除済みは越境者にも不在と同一() throws Exception {
            setAuth(adminTeamBId);
            assertSameAsMissing(
                    get("/api/v1/shifts/requests").param("scheduleId", deletedScheduleId.toString()),
                    get("/api/v1/shifts/requests").param("scheduleId", String.valueOf(MISSING_ID)),
                    404, "SHIFT_001");
        }

        @Test
        @DisplayName("AC-9: scheduleId 省略・非数値は400、0・負数・Long.MAXは404 SHIFT_001（500にならない）")
        void ID境界() throws Exception {
            for (Long actor : List.of(adminTeamAId, outsiderId)) {
                setAuth(actor);
                mockMvc.perform(get("/api/v1/shifts/requests")).andExpect(status().isBadRequest());
                mockMvc.perform(get("/api/v1/shifts/requests").param("scheduleId", "abc"))
                        .andExpect(status().isBadRequest());
                for (String id : List.of("0", "-1", String.valueOf(Long.MAX_VALUE))) {
                    expectError(get("/api/v1/shifts/requests").param("scheduleId", id), 404, "SHIFT_001");
                }
            }
        }

        @Test
        @DisplayName("AC-12: 0件・1件・複数件で発行SQL数が一定（認可がN+1にならない）")
        void SQL回数が件数に依存しない() throws Exception {
            Long empty = saveCollectingSchedule(teamAId, "WAVE6REQ 0件");
            Long many = saveCollectingSchedule(teamAId, "WAVE6REQ 3件");
            saveRequest(many, memberTeamAId, LocalDate.of(2026, 3, 2));
            saveRequest(many, member2TeamAId, LocalDate.of(2026, 3, 3));
            saveRequest(many, adminTeamAId, LocalDate.of(2026, 3, 4));
            em.flush();
            em.clear();

            setAuth(adminTeamAId);
            // 暖機（初回のみのキャッシュ充填を計測から外す）
            mockMvc.perform(get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()));

            SqlCount c0 = countStatements(get("/api/v1/shifts/requests").param("scheduleId", empty.toString()), 0);
            SqlCount c1 = countStatements(get("/api/v1/shifts/requests").param("scheduleId", scheduleAId.toString()), 1);
            SqlCount c3 = countStatements(get("/api/v1/shifts/requests").param("scheduleId", many.toString()), 3);
            // 認可はすべてクエリ実行（リポジトリ問い合わせ）なので、その回数が 0・1・3 件で一定であること。
            assertThat(c1.queries()).as("1件のクエリ実行数").isEqualTo(c0.queries());
            assertThat(c3.queries()).as("3件のクエリ実行数").isEqualTo(c0.queries());
            // 発行 SQL 総数も件数に比例しない（N+1 でない）こと。0件→1件では、結果が空でないときだけ
            // 1 回走るエンティティ読込（認可ではない）が加わるため、比較は 1件と3件で行う。
            assertThat(c3.prepared()).as("3件の発行SQL数").isEqualTo(c1.prepared());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. GET /shifts/requests/summary?scheduleId=（提出サマリー）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. GET /shifts/requests/summary?scheduleId=（提出サマリー）")
    class GetRequestSummary extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-2: 非ADMINメンバー・SUPPORTERは403 COMMON_002")
        void 同チーム権限不足は403() throws Exception {
            for (Long actor : List.of(memberTeamAId, supporterTeamAId)) {
                setAuth(actor);
                expectError(get("/api/v1/shifts/requests/summary").param("scheduleId", scheduleAId.toString()),
                        403, "COMMON_002");
            }
        }

        @Test
        @DisplayName("AC-1: 別チームADMIN・部外者は、実在IDと不在IDで応答が一致（404 SHIFT_001）")
        void 越境は不在と同一応答() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(
                        get("/api/v1/shifts/requests/summary").param("scheduleId", scheduleAId.toString()),
                        get("/api/v1/shifts/requests/summary").param("scheduleId", String.valueOf(MISSING_ID)),
                        404, "SHIFT_001");
            }
        }

        @Test
        @DisplayName("正当ADMINは200、user_rolesのみのADMIN（在籍なし）は403、チームロールを持たないSYSTEM_ADMINは404（CMP-261125-2114）")
        void 許可主体は200() throws Exception {
            for (Long actor : List.of(adminTeamAId)) {
                setAuth(actor);
                mockMvc.perform(get("/api/v1/shifts/requests/summary").param("scheduleId", scheduleAId.toString()))
                        .andExpect(status().isOk());
            }
            setAuth(userRolesOnlyAdminAId);
            expectError(get("/api/v1/shifts/requests/summary").param("scheduleId", scheduleAId.toString()),
                    403, "COMMON_002");
            setAuth(systemAdminId);
            expectError(get("/api/v1/shifts/requests/summary").param("scheduleId", scheduleAId.toString()),
                    404, "SHIFT_001");
        }

        @Test
        @DisplayName("AC-5: SYSTEM_ADMINでも親が論理削除済みなら不在と同一の404")
        void 親削除済みは404() throws Exception {
            setAuth(systemAdminId);
            assertSameAsMissing(
                    get("/api/v1/shifts/requests/summary").param("scheduleId", deletedScheduleId.toString()),
                    get("/api/v1/shifts/requests/summary").param("scheduleId", String.valueOf(MISSING_ID)),
                    404, "SHIFT_001");
        }

        @Test
        @DisplayName("AC-9: scheduleId 省略は400、0・負数・Long.MAXは404 SHIFT_001")
        void ID境界() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/shifts/requests/summary")).andExpect(status().isBadRequest());
            for (String id : List.of("0", "-1", String.valueOf(Long.MAX_VALUE))) {
                expectError(get("/api/v1/shifts/requests/summary").param("scheduleId", id), 404, "SHIFT_001");
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. POST /shifts/requests（希望提出・本文の scheduleId）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. POST /shifts/requests（希望提出）")
    class SubmitRequest extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-1: 別チームADMIN・部外者は、実在scheduleIdと不在scheduleIdで応答が一致（404 SHIFT_001）")
        void 越境は不在と同一応答() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(submit(submitBody(scheduleAId)), submit(submitBody(MISSING_ID)),
                        404, "SHIFT_001");
            }
        }

        @Test
        @DisplayName("AC-11: 越境で404にした提出はDBを一切変えない")
        void 越境はDB不変() throws Exception {
            long before = countRequests();
            setAuth(adminTeamBId);
            mockMvc.perform(submit(submitBody(scheduleAId))).andExpect(status().isNotFound());
            em.flush();
            em.clear();
            assertThat(countRequests()).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-2: SUPPORTERは403 COMMON_002")
        void SUPPORTERは403() throws Exception {
            setAuth(supporterTeamAId);
            expectError(submit(submitBody(scheduleAId)), 403, "COMMON_002");
        }

        @Test
        @DisplayName("AC-3: user_rolesのみのADMIN（在籍なし）は提出不可だが403のまま（404に化けない）")
        void userRolesOnlyADMINは403() throws Exception {
            setAuth(userRolesOnlyAdminAId);
            expectError(submit(submitBody(scheduleAId)), 403, "COMMON_002");
        }

        @Test
        @DisplayName("正当メンバーは201（正常系）")
        void 正当メンバーは201() throws Exception {
            setAuth(member2TeamAId);
            mockMvc.perform(submit(submitBody(scheduleAId))).andExpect(status().isCreated());
        }

        @Test
        @DisplayName("AC-5（CMP-261125-2114 で改訂）: チームロールを持たないSYSTEM_ADMINは部外者と同じ404、親が論理削除済みでも不在と同一の404")
        void SYSTEM_ADMIN() throws Exception {
            setAuth(systemAdminId);
            expectError(submit(submitBody(scheduleAId)), 404, "SHIFT_001");
            assertSameAsMissing(submit(submitBody(deletedScheduleId)), submit(submitBody(MISSING_ID)),
                    404, "SHIFT_001");
        }

        @Test
        @DisplayName("AC-9: 本文scheduleIdがnullなら400、0・負数・Long.MAXは404 SHIFT_001")
        void ID境界() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(submit(submitBody(null))).andExpect(status().isBadRequest());
            for (Long id : List.of(0L, -1L, Long.MAX_VALUE)) {
                expectError(submit(submitBody(id)), 404, "SHIFT_001");
            }
        }

        private Map<String, Object> submitBody(Long scheduleId) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scheduleId", scheduleId);
            body.put("slotDate", LocalDate.of(2026, 3, 3).toString());
            body.put("preference", "PREFERRED");
            body.put("note", "契約テスト");
            return body;
        }

        private RequestBuilder submit(Map<String, Object> body) throws Exception {
            return post("/api/v1/shifts/requests")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. PATCH /shifts/requests/{requestId}（希望更新）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. PATCH /shifts/requests/{requestId}（希望更新）")
    class UpdateRequest extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-2（CMP-261229-1304 で改訂）: 同じチームでも提出者でない一般メンバー・SUPPORTERは、実在IDと不在IDで応答が一致（404 SHIFT_003）")
        void 同チーム権限不足は不在と同一応答() throws Exception {
            for (Long actor : List.of(member2TeamAId, supporterTeamAId)) {
                setAuth(actor);
                assertSameAsMissing(patchRequest(requestAId), patchRequest(MISSING_ID), 404, "SHIFT_003");
            }
        }

        @Test
        @DisplayName("AC-1: 別チームADMIN・部外者は、実在IDと不在IDで応答が一致（404 SHIFT_003）")
        void 越境は不在と同一応答() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(patchRequest(requestAId), patchRequest(MISSING_ID), 404, "SHIFT_003");
            }
        }

        @Test
        @DisplayName("AC-5: 親スケジュールが論理削除済みの希望は、本人・ADMIN・SYSTEM_ADMIN・越境者のいずれにも不在と同一の404")
        void 親削除済みは不在と同一() throws Exception {
            for (Long actor : List.of(memberTeamAId, adminTeamAId, systemAdminId, adminTeamBId)) {
                setAuth(actor);
                assertSameAsMissing(patchRequest(orphanRequestId), patchRequest(MISSING_ID), 404, "SHIFT_003");
            }
        }

        @Test
        @DisplayName("AC-11: 越境で404にした更新はDBを一切変えない")
        void 越境はDB不変() throws Exception {
            Object[] before = requestRow(requestAId);
            setAuth(adminTeamBId);
            mockMvc.perform(patchRequest(requestAId)).andExpect(status().isNotFound());
            em.flush();
            em.clear();
            assertThat(requestRow(requestAId)).containsExactly(before);
        }

        @Test
        @DisplayName("提出者本人・当該チームADMINは200、user_rolesのみのADMIN（在籍なし）は不在と同一の404（CMP-261229-1304 で改訂）、チームロールを持たないSYSTEM_ADMINは404（CMP-261125-2114）")
        void 許可主体は200() throws Exception {
            for (Long actor : List.of(memberTeamAId, adminTeamAId)) {
                setAuth(actor);
                mockMvc.perform(patchRequest(requestAId)).andExpect(status().isOk());
            }
            setAuth(userRolesOnlyAdminAId);
            assertSameAsMissing(patchRequest(requestAId), patchRequest(MISSING_ID), 404, "SHIFT_003");
            setAuth(systemAdminId);
            expectError(patchRequest(requestAId), 404, "SHIFT_003");
        }

        @Test
        @DisplayName("AC-9: 0・負数・Long.MAXは404 SHIFT_003、非数値は400")
        void ID境界() throws Exception {
            setAuth(outsiderId);
            for (Long id : List.of(0L, -1L, Long.MAX_VALUE)) {
                expectError(patchRequest(id), 404, "SHIFT_003");
            }
            mockMvc.perform(patch("/api/v1/shifts/requests/abc")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isBadRequest());
        }

        private RequestBuilder patchRequest(Long id) throws Exception {
            return patch("/api/v1/shifts/requests/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(updateBody()));
        }

        private Map<String, Object> updateBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("preference", "AVAILABLE");
            body.put("note", "更新後");
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. DELETE /shifts/requests/{requestId}（希望削除）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. DELETE /shifts/requests/{requestId}（希望削除）")
    class DeleteRequest extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-2（CMP-261229-1304 で改訂）: 同じチームでも提出者でない一般メンバー・SUPPORTERは、実在IDと不在IDで応答が一致（404 SHIFT_003）")
        void 同チーム権限不足は不在と同一応答() throws Exception {
            for (Long actor : List.of(member2TeamAId, supporterTeamAId)) {
                setAuth(actor);
                assertSameAsMissing(delete("/api/v1/shifts/requests/{id}", requestAId),
                        delete("/api/v1/shifts/requests/{id}", MISSING_ID), 404, "SHIFT_003");
            }
            assertThat(requestRepository.findById(requestAId)).isPresent();
        }

        @Test
        @DisplayName("AC-1: 別チームADMIN・部外者は、実在IDと不在IDで応答が一致（404 SHIFT_003）")
        void 越境は不在と同一応答() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(delete("/api/v1/shifts/requests/{id}", requestAId),
                        delete("/api/v1/shifts/requests/{id}", MISSING_ID), 404, "SHIFT_003");
            }
        }

        @Test
        @DisplayName("AC-11: 越境で404にした削除は行を消さない")
        void 越境はDB不変() throws Exception {
            long before = countRequests();
            setAuth(adminTeamBId);
            mockMvc.perform(delete("/api/v1/shifts/requests/{id}", requestAId)).andExpect(status().isNotFound());
            em.flush();
            em.clear();
            assertThat(countRequests()).isEqualTo(before);
            assertThat(requestRepository.findById(requestAId)).isPresent();
        }

        @Test
        @DisplayName("AC-5: 親が論理削除済みなら本人・SYSTEM_ADMINでも不在と同一の404（行は残る）")
        void 親削除済みは404() throws Exception {
            for (Long actor : List.of(memberTeamAId, systemAdminId)) {
                setAuth(actor);
                assertSameAsMissing(delete("/api/v1/shifts/requests/{id}", orphanRequestId),
                        delete("/api/v1/shifts/requests/{id}", MISSING_ID), 404, "SHIFT_003");
            }
            assertThat(requestRepository.findById(orphanRequestId)).isPresent();
        }

        @Test
        @DisplayName("提出者本人は204（正常系）")
        void 提出者本人は204() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/requests/{id}", requestAId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("当該チームのADMINは204（正常系）")
        void 当該チームのADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/requests/{id}", requestAId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("AC-3（CMP-261125-2114・CMP-261229-1304 で改訂）: user_rolesのみのDEPUTY_ADMIN（MANAGE_SHIFTS 無し）は他人の希望を削除できず、不在と同一の404")
        void userRolesOnlyDEPUTYは不在と同一の404() throws Exception {
            setAuth(userRolesOnlyDeputyAId);
            assertSameAsMissing(delete("/api/v1/shifts/requests/{id}", requestAId),
                    delete("/api/v1/shifts/requests/{id}", MISSING_ID), 404, "SHIFT_003");
            assertThat(requestRepository.findById(requestAId)).isPresent();
        }

        @Test
        @DisplayName("AC-5（CMP-261125-2114 で改訂）: チームロールを持たないSYSTEM_ADMINは削除できず部外者と同じ404")
        void SYSTEM_ADMINは404() throws Exception {
            setAuth(systemAdminId);
            expectError(delete("/api/v1/shifts/requests/{id}", requestAId), 404, "SHIFT_003");
            assertThat(requestRepository.findById(requestAId)).isPresent();
        }

        @Test
        @DisplayName("AC-9: 0・負数・Long.MAXは404 SHIFT_003、非数値は400")
        void ID境界() throws Exception {
            setAuth(outsiderId);
            for (Long id : List.of(0L, -1L, Long.MAX_VALUE)) {
                expectError(delete("/api/v1/shifts/requests/{id}", id), 404, "SHIFT_003");
            }
            mockMvc.perform(delete("/api/v1/shifts/requests/abc")).andExpect(status().isBadRequest());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. GET /shifts/positions?teamId=（ポジション一覧・AC-6 変更なし）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. GET /shifts/positions?teamId=（一覧）")
    class ListPositions extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-6: 非メンバーには実在teamIdでも不在teamIdでも常に同一の403 COMMON_002")
        void 非メンバーは常に同一の403() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(
                        get("/api/v1/shifts/positions").param("teamId", teamAId.toString()),
                        get("/api/v1/shifts/positions").param("teamId", String.valueOf(MISSING_ID)),
                        403, "COMMON_002");
            }
        }

        @Test
        @DisplayName("正当メンバーは200（正常系）")
        void 正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/positions").param("teamId", teamAId.toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1));
        }

        @Test
        @DisplayName("AC-12: 0件・1件・複数件で発行SQL数が一定")
        void SQL回数が件数に依存しない() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/positions").param("teamId", teamAId.toString()));
            SqlCount c1 = countStatements(get("/api/v1/shifts/positions").param("teamId", teamAId.toString()), 1);

            savePosition(teamAId, "ホール", 2);
            savePosition(teamAId, "レジ", 3);
            em.flush();
            em.clear();
            SqlCount c3 = countStatements(get("/api/v1/shifts/positions").param("teamId", teamAId.toString()), 3);

            em.createNativeQuery("DELETE FROM shift_positions WHERE team_id = :t")
                    .setParameter("t", teamAId).executeUpdate();
            em.flush();
            em.clear();
            SqlCount c0 = countStatements(get("/api/v1/shifts/positions").param("teamId", teamAId.toString()), 0);

            assertThat(c1).as("1件").isEqualTo(c0);
            assertThat(c3).as("3件").isEqualTo(c0);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. POST /shifts/positions?teamId=（ポジション作成・AC-6 変更なし）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. POST /shifts/positions?teamId=（作成）")
    class CreatePosition extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            expectError(createPosition(teamAId), 403, "COMMON_002");
        }

        @Test
        @DisplayName("AC-6: 別チームADMINには実在teamIdでも不在teamIdでも同一の403 COMMON_002")
        void 別scopeADMINは常に同一の403() throws Exception {
            setAuth(adminTeamBId);
            assertSameAsMissing(createPosition(teamAId), createPosition(MISSING_ID), 403, "COMMON_002");
        }

        @Test
        @DisplayName("正当ADMINは201（正常系）")
        void 正当ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(createPosition(teamAId)).andExpect(status().isCreated());
        }

        private RequestBuilder createPosition(Long teamId) throws Exception {
            return post("/api/v1/shifts/positions").param("teamId", teamId.toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("name", "ホール", "displayOrder", 2)));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. PATCH /shifts/positions/{positionId}（更新・実体由来 scope）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. PATCH /shifts/positions/{positionId}（更新）")
    class UpdatePosition extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-2: 非ADMINメンバー・SUPPORTERは403 COMMON_002")
        void 同チーム権限不足は403() throws Exception {
            for (Long actor : List.of(memberTeamAId, supporterTeamAId)) {
                setAuth(actor);
                expectError(patchPosition(positionAId), 403, "COMMON_002");
            }
        }

        @Test
        @DisplayName("AC-1: 別チームADMIN・部外者は、実在IDと不在IDで応答が一致（404 SHIFT_004）")
        void 越境は不在と同一応答() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(patchPosition(positionAId), patchPosition(MISSING_ID), 404, "SHIFT_004");
            }
        }

        @Test
        @DisplayName("AC-11: 越境で404にした更新はDBを一切変えない（name・updated_at。version 列は持たない）")
        void 越境はDB不変() throws Exception {
            Object[] before = positionRow(positionAId);
            setAuth(adminTeamBId);
            mockMvc.perform(patchPosition(positionAId)).andExpect(status().isNotFound());
            em.flush();
            em.clear();
            assertThat(positionRow(positionAId)).containsExactly(before);
        }

        @Test
        @DisplayName("正当ADMINは200、user_rolesのみのADMIN（在籍なし）は403、チームロールを持たないSYSTEM_ADMINは404（CMP-261125-2114）")
        void 許可主体は200() throws Exception {
            for (Long actor : List.of(adminTeamAId)) {
                setAuth(actor);
                mockMvc.perform(patchPosition(positionAId)).andExpect(status().isOk());
            }
            setAuth(userRolesOnlyAdminAId);
            expectError(patchPosition(positionAId), 403, "COMMON_002");
            setAuth(systemAdminId);
            expectError(patchPosition(positionAId), 404, "SHIFT_004");
        }

        @Test
        @DisplayName("AC-9: 0・負数・Long.MAXは404 SHIFT_004、非数値は400")
        void ID境界() throws Exception {
            setAuth(outsiderId);
            for (Long id : List.of(0L, -1L, Long.MAX_VALUE)) {
                expectError(patchPosition(id), 404, "SHIFT_004");
            }
            mockMvc.perform(patch("/api/v1/shifts/positions/abc")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", "改名"))))
                    .andExpect(status().isBadRequest());
        }

        private RequestBuilder patchPosition(Long id) throws Exception {
            return patch("/api/v1/shifts/positions/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("name", "改名")));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 9. DELETE /shifts/positions/{positionId}（削除）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("9. DELETE /shifts/positions/{positionId}（削除）")
    class DeletePosition extends CommittedParentCleanup {

        @Test
        @DisplayName("AC-2: 非ADMINメンバー・SUPPORTERは403 COMMON_002")
        void 同チーム権限不足は403() throws Exception {
            for (Long actor : List.of(memberTeamAId, supporterTeamAId)) {
                setAuth(actor);
                expectError(delete("/api/v1/shifts/positions/{id}", positionAId), 403, "COMMON_002");
            }
        }

        @Test
        @DisplayName("AC-1: 別チームADMIN・部外者は、実在IDと不在IDで応答が一致（404 SHIFT_004）")
        void 越境は不在と同一応答() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                setAuth(actor);
                assertSameAsMissing(delete("/api/v1/shifts/positions/{id}", positionAId),
                        delete("/api/v1/shifts/positions/{id}", MISSING_ID), 404, "SHIFT_004");
            }
        }

        @Test
        @DisplayName("AC-11: 越境で404にした削除は行を消さない")
        void 越境はDB不変() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(delete("/api/v1/shifts/positions/{id}", positionAId)).andExpect(status().isNotFound());
            em.flush();
            em.clear();
            assertThat(positionRepository.findById(positionAId)).isPresent();
        }

        @Test
        @DisplayName("正当ADMINは204（正常系）")
        void 正当ADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/positions/{id}", positionAId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("AC-3/AC-5（CMP-261125-2114 で改訂）: user_rolesのみのDEPUTY_ADMIN（MANAGE_SHIFTS 無し）は所属者として403、"
                + "チームロールを持たないSYSTEM_ADMINは部外者と同じ404。いずれも行は残る")
        void userRolesOnlyとSYSTEM_ADMINは拒否() throws Exception {
            setAuth(userRolesOnlyDeputyAId);
            expectError(delete("/api/v1/shifts/positions/{id}", positionAId), 403, "COMMON_002");
            Long another = savePosition(teamAId, "別ポジション", 9);
            em.flush();
            em.clear();
            setAuth(systemAdminId);
            expectError(delete("/api/v1/shifts/positions/{id}", another), 404, "SHIFT_004");
            assertThat(positionRepository.findById(positionAId)).isPresent();
            assertThat(positionRepository.findById(another)).isPresent();
        }

        @Test
        @DisplayName("AC-9: 0・負数・Long.MAXは404 SHIFT_004、非数値は400")
        void ID境界() throws Exception {
            setAuth(outsiderId);
            for (Long id : List.of(0L, -1L, Long.MAX_VALUE)) {
                expectError(delete("/api/v1/shifts/positions/{id}", id), 404, "SHIFT_004");
            }
            mockMvc.perform(delete("/api/v1/shifts/positions/abc")).andExpect(status().isBadRequest());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 10. GET /shifts/my/requests（自分の希望一覧・構造的に自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("10. GET /shifts/my/requests（自分の希望一覧）")
    class ListMyRequests extends CommittedParentCleanup {

        @Test
        @DisplayName("提出者本人には自分の希望が返る（正常系・親削除済みも含む）")
        void 提出者本人には自分の希望が返る() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/my/requests"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(2));
        }

        @Test
        @DisplayName("★他人には他人の希望が返らない（リポジトリ引きが userId 複合のため構造的に自己スコープ）")
        void 他人には他人の希望が返らない() throws Exception {
            setAuth(member2TeamAId);
            mockMvc.perform(get("/api/v1/shifts/my/requests"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(0));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 実在リソースへの応答と不在 ID への応答が status・error.code・error.message まで一致することを検証する。
     * 一致だけでは両方壊れたとき偽 green になるため、期待する絶対値（status・code）も併せて固定する。
     */
    private void assertSameAsMissing(RequestBuilder real, RequestBuilder missing,
                                     int expectedStatus, String expectedCode) throws Exception {
        ErrorView realView = perform(real);
        ErrorView missingView = perform(missing);
        assertThat(realView).as("実在IDへの応答と不在IDへの応答が一致すること").isEqualTo(missingView);
        assertThat(realView.status()).isEqualTo(expectedStatus);
        assertThat(realView.code()).isEqualTo(expectedCode);
        assertThat(realView.message()).isNotBlank();
    }

    private void expectError(RequestBuilder request, int expectedStatus, String expectedCode) throws Exception {
        ErrorView view = perform(request);
        assertThat(view.status()).isEqualTo(expectedStatus);
        assertThat(view.code()).isEqualTo(expectedCode);
    }

    private ErrorView perform(RequestBuilder request) throws Exception {
        MvcResult result = mockMvc.perform(request).andReturn();
        String body = result.getResponse().getContentAsString();
        JsonNode error = body.isBlank() ? null : objectMapper.readTree(body).path("error");
        return new ErrorView(result.getResponse().getStatus(),
                error == null ? null : error.path("code").asText(null),
                error == null ? null : error.path("message").asText(null));
    }

    private record ErrorView(int status, String code, String message) {
    }

    /** 発行 SQL 総数（prepared）とクエリ実行数（queries）。 */
    private record SqlCount(long prepared, long queries) {
    }

    private SqlCount countStatements(RequestBuilder request, int expectedSize) throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();
        mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(expectedSize));
        long count = stats.getPrepareStatementCount();
        // 失敗時の切り分け用に内訳を残す（件数に比例して増えるのが SQL のどの種類かを見る）
        System.out.printf("[AC-12] size=%d prepared=%d entityLoad=%d queryExec=%d flush=%d update=%d fetch=%d%n",
                expectedSize, count, stats.getEntityLoadCount(), stats.getQueryExecutionCount(),
                stats.getFlushCount(), stats.getEntityUpdateCount(), stats.getEntityFetchCount());
        long queries = stats.getQueryExecutionCount();
        em.clear();
        return new SqlCount(count, queries);
    }

    private long countRequests() {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM shift_requests").getSingleResult()).longValue();
    }

    private Object[] requestRow(Long id) {
        return (Object[]) em.createNativeQuery(
                        "SELECT preference, note, updated_at FROM shift_requests WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }

    private Object[] positionRow(Long id) {
        return (Object[]) em.createNativeQuery(
                        "SELECT name, display_order, is_active, updated_at FROM shift_positions WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }

    private Long saveCollectingSchedule(Long teamId, String title) {
        return scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title(title)
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 3, 1))
                .endDate(LocalDate.of(2026, 3, 7))
                .status(ShiftScheduleStatus.COLLECTING)
                .requestDeadline(LocalDateTime.now().plusDays(30))
                .createdBy(adminTeamAId)
                .build()).getId();
    }

    private Long saveRequest(Long scheduleId, Long userId, LocalDate date) {
        return requestRepository.save(ShiftRequestEntity.builder()
                .scheduleId(scheduleId)
                .userId(userId)
                .slotDate(date)
                .preference(ShiftPreference.PREFERRED)
                .note("希望します")
                .build()).getId();
    }

    private Long savePosition(Long teamId, String name, int order) {
        return positionRepository.save(ShiftPositionEntity.builder()
                .teamId(teamId)
                .name(name)
                .displayOrder(order)
                .isActive(true)
                .build()).getId();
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
                                + "VALUES (:email, :emailLookup, 'WAVE6REQ', 'テスト', 'WAVE6REQ テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        String slug = "c1821-t-" + java.util.UUID.randomUUID().toString().substring(0, 22);
        Long id = committedLifecycleFixture().execute(status -> {
            em.createNativeQuery("""
                    INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at)
                    VALUES (:name, :visibility, 1, 0, 0, :slug, NOW(), NOW())
                    """).setParameter("name", name).setParameter("visibility", "PUBLIC").setParameter("slug", slug).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                    .setParameter("slug", slug).getSingleResult()).longValue();
        });
        committedLifecycleTeams.put(id, slug);
        return id;
    }    /** Springのトランザクション前後のコールバックをNestedに継承させる。 */
    abstract class CommittedParentCleanup {
        @BeforeTransaction
        void createCommittedParentsBeforeNestedTransaction() {
            ShiftRequestPositionScopeContractIT.this.createCommittedLifecycleParents();
        }

        @AfterTransaction
        void cleanupCommittedParentsAfterNestedRollback() {
            ShiftRequestPositionScopeContractIT.this.cleanCommittedLifecycleParents();
        }
    }

    /** PRIMARYの独立照会から見える親だけをcommitする。ユーザー・業務行は従来どおりテストTXでrollbackする。 */
    private TransactionTemplate committedLifecycleFixture() {
        TransactionTemplate template = new TransactionTemplate(lifecycleTransactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    @AfterTransaction
    void cleanCommittedLifecycleParents() {
        committedLifecycleFixture().executeWithoutResult(status -> {
            for (var entry : committedLifecycleTeams.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).getSingleResult()).longValue();
                assertThat(owned).as("この試験がcommitしたチームのIDとslugが一致する").isEqualTo(1L);
                em.createNativeQuery("DELETE FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
        });
        committedLifecycleTeams.clear();
    }

}
