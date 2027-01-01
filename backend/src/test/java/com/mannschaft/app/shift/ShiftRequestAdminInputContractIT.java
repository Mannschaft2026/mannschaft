package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.dto.AssignmentRunResponse;
import com.mannschaft.app.shift.dto.AutoAssignRequest;
import com.mannschaft.app.shift.dto.ProposedAssignmentDto;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftAutoAssignService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * シフト管理者によるメンバーのシフト希望の直接入力・変更・削除の契約テスト（CMP-261204-2259・試練）。
 *
 * <h2>受け入れ条件（AC）と本クラスの対応</h2>
 * <pre>
 * AC-1 権限: ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN は可。新規入力は一般メンバー・SUPPORTER・MANAGE_SHIFTS 無しの副管理者は 403、
 *      他チームの ADMIN・部外者は 404（不在と同一）、未認証は 401。他人分の変更・削除は CMP-261229-1304 で、他人の希望を
 *      閲覧できない人（一般メンバー・SUPPORTER・閲覧切替 OFF の副管理者）も 404 SHIFT_003（不在と同一。網羅は
 *      ShiftRequestUpdateDeleteConcealmentContractIT） …… {@link Authorization}
 * AC-2 状態: COLLECTING・ADJUSTING は可（提出期限後も可）。DRAFT・PUBLISHED・ARCHIVED は 409 SHIFT_012 で DB 不変 …… {@link Status}
 * AC-3 印: 管理者入力の希望は inputSource=ADMIN・adminInputBy・adminInputAt を持ち、本人の一覧でも分かる。
 *      本人が更新し直すと印は外れる。管理者の削除は ADMIN_DELETED …… {@link Marker}
 * AC-4 監査ログ: 新規・変更・削除ごとに操作者・対象メンバー・チーム・変更前後を残す。拒否は残さない …… {@link Audit}
 * AC-6 自動割当: 管理者入力の希望を本人の希望と同じく扱う …… {@link AutoAssign}
 * AC-7 統計: サマリーは管理者入力の件数を内訳として返す …… {@link Marker#サマリーは管理者入力の件数を区別する}
 * AC-8 枠単位: 同じ日に枠が 2 つあれば枠ごとに入力でき、同じ枠への二重入力は 409 SHIFT_015 …… {@link Marker}
 * AC-9 対象: チームの現役メンバーでない対象（SUPPORTER・他チーム・不在）は 400 SHIFT_050 …… {@link Authorization}
 * （AC-5 本人への通知は commit が要るので {@code ShiftRequestAdminInputNotificationIT}）
 * </pre>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261204-2259 シフト希望の管理者入力の契約（試練）")
class ShiftRequestAdminInputContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 987_654_321L;
    private static final String ADMIN_INPUT = "/api/v1/shifts/requests/admin-input";
    private static final LocalDate DAY = LocalDate.of(2026, 3, 2);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ShiftScheduleRepository scheduleRepository;
    @Autowired private ShiftSlotRepository slotRepository;
    @Autowired private ShiftRequestRepository requestRepository;
    @Autowired private ShiftAutoAssignService autoAssignService;
    @PersistenceContext private EntityManager em;

    private Long teamAId;
    private Long adminAId;
    private Long deputyWithId;
    private Long deputyWithoutId;
    private Long memberAId;
    private Long member2AId;
    private Long supporterAId;
    private Long adminBId;
    private Long outsiderId;

    private Long scheduleId;   // COLLECTING（期限内）
    private Long slot1Id;      // DAY 9:00-12:00
    private Long slot2Id;      // DAY 13:00-17:00（同じ日の2枠目）
    private Long memberRequestId;  // memberA 本人の希望（slot1・PREFERRED）

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("ADMININPUT チームA");
        Long teamBId = insertTeam("ADMININPUT チームB");
        adminAId = insertUser("admin-input-admin-a@example.com");
        deputyWithId = insertUser("admin-input-deputy-with@example.com");
        deputyWithoutId = insertUser("admin-input-deputy-without@example.com");
        memberAId = insertUser("admin-input-member-a@example.com");
        member2AId = insertUser("admin-input-member2-a@example.com");
        supporterAId = insertUser("admin-input-supporter-a@example.com");
        adminBId = insertUser("admin-input-admin-b@example.com");
        outsiderId = insertUser("admin-input-outsider@example.com");

        for (Long uid : List.of(adminAId, deputyWithId, deputyWithoutId, memberAId, member2AId)) {
            MembershipTestHelper.insertMembership(em, uid, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, deputyWithId, "DEPUTY_ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, deputyWithoutId, "DEPUTY_ADMIN", teamAId, null);
        grantManageShiftsViaGroup(deputyWithId, teamAId);
        MembershipTestHelper.insertMembership(em, supporterAId, ScopeType.TEAM, teamAId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, adminBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);

        scheduleId = saveSchedule(ShiftScheduleStatus.COLLECTING, LocalDateTime.now().plusDays(30));
        slot1Id = saveSlot(scheduleId, 9, 12);
        slot2Id = saveSlot(scheduleId, 13, 17);
        memberRequestId = saveSelfRequest(scheduleId, memberAId, slot1Id, ShiftPreference.PREFERRED);
        em.flush();
        em.clear();
    }

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1 / AC-9 権限・対象
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1/AC-9 権限の行列と対象メンバー")
    class Authorization {

        @Test
        @DisplayName("新規入力: ADMIN と MANAGE_SHIFTS 付き DEPUTY_ADMIN は 201（対象は本人ではなく指定メンバー）")
        void 管理者は新規入力できる() throws Exception {
            setAuth(adminAId);
            JsonNode created = data(expectStatus(adminInput(member2AId, slot1Id, "AVAILABLE"), 201));
            assertThat(created.path("userId").asLong()).isEqualTo(member2AId);

            setAuth(deputyWithId);
            JsonNode byDeputy = data(expectStatus(adminInput(member2AId, slot2Id, "WEAK_REST"), 201));
            assertThat(byDeputy.path("adminInputBy").asLong()).isEqualTo(deputyWithId);
        }

        @Test
        @DisplayName("新規入力: 一般メンバー・SUPPORTER・MANAGE_SHIFTS 無しの副管理者は 403 COMMON_002 で DB 不変")
        void 権限なしは403() throws Exception {
            long before = countRequests();
            for (Long actor : List.of(member2AId, supporterAId, deputyWithoutId)) {
                setAuth(actor);
                expectError(adminInput(memberAId, slot2Id, "PREFERRED"), 403, "COMMON_002");
            }
            assertThat(countRequests()).isEqualTo(before);
        }

        @Test
        @DisplayName("新規入力: 他チームの ADMIN・部外者は、実在 scheduleId と不在 scheduleId で同じ 404 SHIFT_001")
        void 他チームは404() throws Exception {
            for (Long actor : List.of(adminBId, outsiderId)) {
                setAuth(actor);
                expectError(adminInput(memberAId, slot2Id, "PREFERRED"), 404, "SHIFT_001");
                expectError(adminInputTo(MISSING_ID, memberAId, null, DAY, "PREFERRED"), 404, "SHIFT_001");
            }
        }

        @Test
        @DisplayName("新規入力: 未認証は 401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            expectStatus(adminInput(memberAId, slot2Id, "PREFERRED"), 401);
        }

        @Test
        @DisplayName("他人分の変更・削除: ADMIN は可、一般メンバー・SUPPORTER・副管理者(権限無し・閲覧切替 OFF)は 404 SHIFT_003（CMP-261229-1304 で 403 から改訂）、他チームは 404 SHIFT_003")
        void 他人分の変更削除の行列() throws Exception {
            for (Long actor : List.of(member2AId, supporterAId, deputyWithoutId)) {
                setAuth(actor);
                expectError(patchRequest(memberRequestId, "AVAILABLE"), 404, "SHIFT_003");
                expectError(delete("/api/v1/shifts/requests/{id}", memberRequestId), 404, "SHIFT_003");
            }
            for (Long actor : List.of(adminBId, outsiderId)) {
                setAuth(actor);
                expectError(patchRequest(memberRequestId, "AVAILABLE"), 404, "SHIFT_003");
                expectError(delete("/api/v1/shifts/requests/{id}", memberRequestId), 404, "SHIFT_003");
            }
            setAuth(adminAId);
            expectStatus(patchRequest(memberRequestId, "AVAILABLE"), 200);
            expectStatus(delete("/api/v1/shifts/requests/{id}", memberRequestId), 204);
        }

        @Test
        @DisplayName("AC-9: 対象が SUPPORTER・他チームの者・存在しない ID なら 400 SHIFT_050 で DB 不変")
        void 対象がチームの現役メンバーでなければ400() throws Exception {
            long before = countRequests();
            setAuth(adminAId);
            for (Long target : List.of(supporterAId, adminBId, outsiderId, MISSING_ID)) {
                expectError(adminInput(target, slot2Id, "PREFERRED"), 400, "SHIFT_050");
            }
            assertThat(countRequests()).isEqualTo(before);
        }

        @Test
        @DisplayName("本文に契約外の項目があれば 400 で DB 不変")
        void 未知の項目は400() throws Exception {
            long before = countRequests();
            setAuth(adminAId);
            Map<String, Object> body = body(scheduleId, member2AId, slot2Id, DAY, "PREFERRED");
            body.put("inputSource", "SELF");
            expectStatus(post(ADMIN_INPUT).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body)), 400);
            assertThat(countRequests()).isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2 状態
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-2 シフト表の状態")
    class Status {

        @ParameterizedTest(name = "{0} では新規入力・変更・削除ができる（提出期限後でも）")
        @EnumSource(value = ShiftScheduleStatus.class, names = {"COLLECTING", "ADJUSTING"})
        void 受付中と調整中は可(ShiftScheduleStatus status) throws Exception {
            Long sid = saveSchedule(status, LocalDateTime.now().minusDays(1));
            Long slot = saveSlot(sid, 9, 12);
            Long existing = saveSelfRequest(sid, member2AId, slot, ShiftPreference.AVAILABLE);
            em.flush();
            em.clear();

            setAuth(adminAId);
            expectStatus(adminInputTo(sid, memberAId, slot, DAY, "PREFERRED"), 201);
            expectStatus(patchRequest(existing, "STRONG_REST"), 200);
            expectStatus(delete("/api/v1/shifts/requests/{id}", existing), 204);
        }

        @ParameterizedTest(name = "{0} では新規入力・変更・削除とも 409 SHIFT_012 で DB 不変")
        @EnumSource(value = ShiftScheduleStatus.class, names = {"DRAFT", "PUBLISHED", "ARCHIVED"})
        void それ以外は409(ShiftScheduleStatus status) throws Exception {
            Long sid = saveSchedule(status, LocalDateTime.now().plusDays(30));
            Long slot = saveSlot(sid, 9, 12);
            Long existing = saveSelfRequest(sid, member2AId, slot, ShiftPreference.AVAILABLE);
            em.flush();
            em.clear();
            Object[] before = requestRow(existing);
            long countBefore = countRequests();

            setAuth(adminAId);
            expectError(adminInputTo(sid, memberAId, slot, DAY, "PREFERRED"), 409, "SHIFT_012");
            expectError(patchRequest(existing, "STRONG_REST"), 409, "SHIFT_012");
            expectError(delete("/api/v1/shifts/requests/{id}", existing), 409, "SHIFT_012");

            em.flush();
            em.clear();
            assertThat(countRequests()).isEqualTo(countBefore);
            assertThat(requestRow(existing)).containsExactly(before);
        }

        @Test
        @DisplayName("提出期限後の COLLECTING: 本人の提出は 409 SHIFT_011 のままだが、管理者入力はできる")
        void 期限後も管理者は入力できる() throws Exception {
            Long sid = saveSchedule(ShiftScheduleStatus.COLLECTING, LocalDateTime.now().minusHours(1));
            Long slot = saveSlot(sid, 9, 12);
            em.flush();
            em.clear();

            setAuth(memberAId);
            expectError(post("/api/v1/shifts/requests").contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("scheduleId", sid, "slotId", slot,
                            "slotDate", DAY.toString(), "preference", "PREFERRED"))), 409, "SHIFT_011");

            setAuth(adminAId);
            expectStatus(adminInputTo(sid, memberAId, slot, DAY, "PREFERRED"), 201);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3 / AC-7 / AC-8 管理者入力の印・統計・枠単位
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-3/AC-7/AC-8 管理者入力の印・統計・枠単位")
    class Marker {

        @Test
        @DisplayName("AC-3: 新規入力・変更の応答と DB に管理者入力の印が付き、本人の一覧でも inputSource=ADMIN が見える")
        void 印が付き本人にも見える() throws Exception {
            setAuth(adminAId);
            JsonNode created = data(expectStatus(adminInput(memberAId, slot2Id, "ABSOLUTE_REST"), 201));
            assertThat(created.path("inputSource").asText()).isEqualTo("ADMIN");
            assertThat(created.path("adminInputBy").asLong()).isEqualTo(adminAId);
            assertThat(created.path("adminInputAt").isNull()).isFalse();

            JsonNode updated = data(expectStatus(patchRequest(memberRequestId, "WEAK_REST"), 200));
            assertThat(updated.path("inputSource").asText()).isEqualTo("ADMIN");
            assertThat(updated.path("preference").asText()).isEqualTo("WEAK_REST");

            em.flush();
            em.clear();
            assertThat(dbInputSource(memberRequestId)).isEqualTo("ADMIN");
            assertThat(dbAdminInputBy(memberRequestId)).isEqualTo(adminAId);

            setAuth(memberAId);
            JsonNode mine = data(expectStatus(get("/api/v1/shifts/my/requests"), 200));
            assertThat(mine).hasSize(2);
            for (JsonNode r : mine) {
                assertThat(r.path("inputSource").asText()).as("本人の一覧でも管理者入力と分かる").isEqualTo("ADMIN");
            }
        }

        @Test
        @DisplayName("AC-3: 本人が更新し直すと管理者入力の印は外れる（SELF・adminInputBy=null）")
        void 本人が更新すると印は外れる() throws Exception {
            setAuth(adminAId);
            expectStatus(patchRequest(memberRequestId, "WEAK_REST"), 200);
            setAuth(memberAId);
            JsonNode self = data(expectStatus(patchRequest(memberRequestId, "PREFERRED"), 200));
            assertThat(self.path("inputSource").asText()).isEqualTo("SELF");
            assertThat(self.path("adminInputBy").isNull()).isTrue();
            em.flush();
            em.clear();
            assertThat(dbInputSource(memberRequestId)).isEqualTo("SELF");
            assertThat(dbAdminInputBy(memberRequestId)).isNull();
        }

        @Test
        @DisplayName("AC-3: 管理者の削除は ADMIN_DELETED（本人の取り下げ WITHDRAWN と区別）で、操作者を残す")
        void 管理者の削除はADMIN_DELETED() throws Exception {
            setAuth(adminAId);
            expectStatus(delete("/api/v1/shifts/requests/{id}", memberRequestId), 204);
            em.flush();
            em.clear();
            Object[] row = (Object[]) em.createNativeQuery(
                            "SELECT delete_reason, input_source, admin_input_by FROM shift_requests WHERE id = :id")
                    .setParameter("id", memberRequestId).getSingleResult();
            assertThat(row[0]).isEqualTo("ADMIN_DELETED");
            assertThat(row[1]).isEqualTo("ADMIN");
            assertThat(((Number) row[2]).longValue()).isEqualTo(adminAId);
        }

        @Test
        @DisplayName("AC-8: 同じ日の2枠へ別々に入力でき、同じ枠への二重入力は 409 SHIFT_015")
        void 同じ日の2枠は枠ごと() throws Exception {
            setAuth(adminAId);
            JsonNode a = data(expectStatus(adminInput(member2AId, slot1Id, "PREFERRED"), 201));
            JsonNode b = data(expectStatus(adminInput(member2AId, slot2Id, "ABSOLUTE_REST"), 201));
            assertThat(a.path("slotId").asLong()).isEqualTo(slot1Id);
            assertThat(b.path("slotId").asLong()).isEqualTo(slot2Id);
            expectError(adminInput(member2AId, slot1Id, "AVAILABLE"), 409, "SHIFT_015");
            // 本人がすでに出している枠への新規入力も重複（変更は PATCH で行う）
            expectError(adminInput(memberAId, slot1Id, "AVAILABLE"), 409, "SHIFT_015");
        }

        @Test
        @DisplayName("AC-7: サマリーの 5 段階件数は管理者入力を含み、adminInputCount で内訳を区別できる")
        void サマリーは管理者入力の件数を区別する() throws Exception {
            setAuth(adminAId);
            expectStatus(adminInput(member2AId, slot1Id, "PREFERRED"), 201);
            JsonNode summary = data(expectStatus(
                    get("/api/v1/shifts/requests/summary").param("scheduleId", scheduleId.toString()), 200));
            assertThat(summary.path("preferredCount").asLong()).isEqualTo(2);
            assertThat(summary.path("adminInputCount").asLong()).isEqualTo(1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4 監査ログ
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-4 監査ログ")
    class Audit {

        @Test
        @DisplayName("新規・変更・削除で、操作者・対象メンバー・チーム・変更前後が残る")
        void 操作ごとに監査ログが残る() throws Exception {
            setAuth(adminAId);
            Long created = data(expectStatus(adminInput(member2AId, slot2Id, "AVAILABLE"), 201)).path("id").asLong();
            expectStatus(patchRequest(memberRequestId, "STRONG_REST"), 200);
            expectStatus(delete("/api/v1/shifts/requests/{id}", created), 204);
            em.flush();

            assertAudit("SHIFT_REQUEST_ADMIN_CREATED", member2AId, created, "\"after_preference\":\"AVAILABLE\"");
            assertAudit("SHIFT_REQUEST_ADMIN_UPDATED", memberAId, memberRequestId,
                    "\"before_preference\":\"PREFERRED\"", "\"after_preference\":\"STRONG_REST\"");
            assertAudit("SHIFT_REQUEST_ADMIN_DELETED", member2AId, created, "\"before_preference\":\"AVAILABLE\"");
        }

        @Test
        @DisplayName("本人の更新・拒否された操作では管理者入力の監査ログは残らない")
        void 本人の操作と拒否は残らない() throws Exception {
            setAuth(memberAId);
            expectStatus(patchRequest(memberRequestId, "AVAILABLE"), 200);
            setAuth(member2AId);
            // CMP-261229-1304: 他人の希望の変更は不在と同一の 404。管理者の新規入力の 403 は範囲外（CMP-261216-1416）で変えない。
            expectError(patchRequest(memberRequestId, "WEAK_REST"), 404, "SHIFT_003");
            expectError(adminInput(memberAId, slot2Id, "PREFERRED"), 403, "COMMON_002");
            em.flush();
            assertThat(countAudit()).isZero();
        }

        private void assertAudit(String type, Long target, Long requestId, String... metadataParts) {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery(
                            "SELECT user_id, target_user_id, team_id, CAST(metadata AS CHAR) FROM audit_logs "
                                    + "WHERE event_type = :t AND user_id = :uid")
                    .setParameter("t", type).setParameter("uid", adminAId).getResultList();
            assertThat(rows).as(type).hasSize(1);
            Object[] row = rows.get(0);
            assertThat(((Number) row[1]).longValue()).isEqualTo(target);
            assertThat(((Number) row[2]).longValue()).isEqualTo(teamAId);
            String metadata = String.valueOf(row[3]).replace(" ", "");
            assertThat(metadata).contains("\"request_id\":" + requestId);
            assertThat(metadata).contains("\"schedule_id\":" + scheduleId);
            for (String part : metadataParts) {
                assertThat(metadata).contains(part);
            }
        }

        private long countAudit() {
            return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM audit_logs WHERE event_type IN "
                            + "('SHIFT_REQUEST_ADMIN_CREATED','SHIFT_REQUEST_ADMIN_UPDATED','SHIFT_REQUEST_ADMIN_DELETED') "
                            + "AND team_id = :tid")
                    .setParameter("tid", teamAId).getSingleResult()).longValue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6 自動割当
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-6 自動割当での扱い")
    class AutoAssign {

        @Test
        @DisplayName("管理者入力の PREFERRED は割り当てられ、管理者入力の ABSOLUTE_REST は本人の希望と同じく除外される")
        void 管理者入力を本人の希望と同じく扱う() throws Exception {
            Long sid = saveSchedule(ShiftScheduleStatus.ADJUSTING, LocalDateTime.now().minusDays(1));
            Long slot = saveSlot(sid, 9, 12);
            em.flush();
            em.clear();

            setAuth(adminAId);
            // memberA の希望は本人の提出が無く、管理者入力だけ。member2A は管理者入力で絶対休み。
            expectStatus(adminInputTo(sid, memberAId, slot, DAY, "PREFERRED"), 201);
            expectStatus(adminInputTo(sid, member2AId, slot, DAY, "ABSOLUTE_REST"), 201);
            em.flush();
            em.clear();

            AssignmentRunResponse run = autoAssignService.runAutoAssign(sid,
                    new AutoAssignRequest(AssignmentStrategyType.GREEDY_V1, null), adminAId);

            assertThat(run.assignments()).extracting(ProposedAssignmentDto::userId)
                    .contains(memberAId)
                    .doesNotContain(member2AId);
        }
    }

    // ── 操作ヘルパー ──

    private RequestBuilder adminInput(Long target, Long slotId, String preference) throws Exception {
        return adminInputTo(scheduleId, target, slotId, DAY, preference);
    }

    private RequestBuilder adminInputTo(Long sid, Long target, Long slotId, LocalDate date, String preference)
            throws Exception {
        return post(ADMIN_INPUT).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body(sid, target, slotId, date, preference)));
    }

    private static Map<String, Object> body(Long sid, Long target, Long slotId, LocalDate date, String preference) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scheduleId", sid);
        body.put("userId", target);
        body.put("slotId", slotId);
        body.put("slotDate", date.toString());
        body.put("preference", preference);
        body.put("note", "管理者入力");
        return body;
    }

    private RequestBuilder patchRequest(Long id, String preference) throws Exception {
        return patch("/api/v1/shifts/requests/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("preference", preference, "note", "更新")));
    }

    private MvcResult expectStatus(RequestBuilder request, int status) throws Exception {
        MvcResult result = mockMvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(status);
        return result;
    }

    private void expectError(RequestBuilder request, int status, String code) throws Exception {
        MvcResult result = expectStatus(request, status);
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(root.path("error").path("code").asText()).isEqualTo(code);
    }

    private JsonNode data(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    // ── DB ヘルパー ──

    private long countRequests() {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM shift_requests WHERE deleted_at IS NULL")
                .getSingleResult()).longValue();
    }

    private Object[] requestRow(Long id) {
        return (Object[]) em.createNativeQuery("SELECT preference, note, input_source, admin_input_by, deleted_at, "
                        + "updated_at FROM shift_requests WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }

    private String dbInputSource(Long id) {
        return (String) em.createNativeQuery("SELECT input_source FROM shift_requests WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }

    private Long dbAdminInputBy(Long id) {
        Object v = em.createNativeQuery("SELECT admin_input_by FROM shift_requests WHERE id = :id")
                .setParameter("id", id).getSingleResult();
        return v == null ? null : ((Number) v).longValue();
    }

    private Long saveSchedule(ShiftScheduleStatus status, LocalDateTime deadline) {
        return scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamAId)
                .title("ADMININPUT " + status)
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 3, 1))
                .endDate(LocalDate.of(2026, 3, 7))
                .status(status)
                // 公開済み（PUBLISHED）と、公開を経た ARCHIVED は公開日時を持つ（chk_shift_schedules_published_at）。
                .publishedAt(status == ShiftScheduleStatus.PUBLISHED || status == ShiftScheduleStatus.ARCHIVED
                        ? LocalDateTime.of(2026, 2, 20, 10, 0) : null)
                .requestDeadline(deadline)
                .createdBy(adminAId)
                .build()).getId();
    }

    private Long saveSlot(Long sid, int startHour, int endHour) {
        return slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(sid)
                .slotDate(DAY)
                .startTime(LocalTime.of(startHour, 0))
                .endTime(LocalTime.of(endHour, 0))
                .requiredCount(1)
                .build()).getId();
    }

    private Long saveSelfRequest(Long sid, Long userId, Long slotId, ShiftPreference preference) {
        return requestRepository.save(ShiftRequestEntity.builder()
                .scheduleId(sid)
                .userId(userId)
                .slotId(slotId)
                .slotDate(DAY)
                .preference(preference)
                .note("本人の希望")
                .build()).getId();
    }

    /** DEPUTY_ADMIN に権限グループ経由で MANAGE_SHIFTS を付与する（テストのロールバックで消える）。 */
    private void grantManageShiftsViaGroup(Long userId, Long team) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT 'MANAGE_SHIFTS', 'MANAGE_SHIFTS', 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_SHIFTS')")
                .executeUpdate();
        String name = "admin-input-pg-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, "
                        + "created_at, updated_at) VALUES (:tid, NULL, 'DEPUTY_ADMIN', :name, NOW(), NOW())")
                .setParameter("tid", team).setParameter("name", name).executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                        + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = 'MANAGE_SHIFTS'")
                .setParameter("gid", groupId).executeUpdate();
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) "
                        + "VALUES (:uid, :gid, NOW())")
                .setParameter("uid", userId).setParameter("gid", groupId).executeUpdate();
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
                                + "VALUES (:email, :emailLookup, 'ADMININPUT', 'テスト', 'ADMININPUT テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
