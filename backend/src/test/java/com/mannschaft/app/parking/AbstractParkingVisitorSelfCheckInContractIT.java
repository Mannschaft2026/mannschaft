package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261209-0440 試練: 来場者予約のチェックイン・完了を予約者本人にも許可し、スコープごとの設定で
 * 受付・管理者だけに絞れることの API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} §2 権限表・§4 check-in / complete・parking_settings。</p>
 *
 * <ol>
 *   <li>ADMIN・MANAGE_PARKING ありの DEPUTY_ADMIN は設定 ON/OFF を問わず他人の予約もチェックイン・完了できる。</li>
 *   <li>予約者本人（MEMBER・権限なし DEPUTY_ADMIN）は設定 ON（未作成の既定を含む）で CONFIRMED→CHECKED_IN→COMPLETED
 *       と進められ、OFF なら 403（{@code PARKING_037}）。</li>
 *   <li>他人（MEMBER・権限なし DEPUTY_ADMIN）は設定を問わず 404（{@code PARKING_006}）。存在しない ID も 404。</li>
 *   <li>非所属（他テナントの ADMIN）は 403（{@code COMMON_002}）。他スコープの予約 ID は 404（{@code PARKING_006}）。</li>
 *   <li>状態不正は本人・管理者とも 409（{@code PARKING_023}）。</li>
 *   <li>設定 GET は {@code visitorSelfCheckInAllowed} を返し、未作成なら true。</li>
 *   <li>設定 PUT で切り替えられ、項目を省いた PUT は現在値を保つ。</li>
 * </ol>
 */
@Transactional
abstract class AbstractParkingVisitorSelfCheckInContractIT extends AbstractParkingVisitorReservationContractFixtureIT {

    /** チェックイン・完了と、その前提状態・成功後の状態。 */
    enum SelfOp {
        CHECK_IN("check-in", "CONFIRMED", "CHECKED_IN", "PENDING_APPROVAL"),
        COMPLETE("complete", "CHECKED_IN", "COMPLETED", "CONFIRMED");

        final String path;
        final String from;
        final String to;
        /** 前提を満たさない状態（409 になるべき状態）。 */
        final String invalidFrom;

        SelfOp(String path, String from, String to, String invalidFrom) {
            this.path = path;
            this.from = from;
            this.to = to;
            this.invalidFrom = invalidFrom;
        }
    }

    /** 予約者本人・他人の役（MEMBER / 権限なし DEPUTY_ADMIN）。 */
    enum Actor {
        MEMBER, DEPUTY_NO_PERM
    }

    // ─── ヘルパー ───────────────────────────────────────────────────

    private Long idOf(Actor actor) {
        return actor == Actor.MEMBER ? memberAId : deputyNoPermId;
    }

    /** actor とは別の、スコープ A の利用者（「他人」）。 */
    private Long otherOf(Actor actor) {
        return actor == Actor.MEMBER ? memberA2Id : memberAId;
    }

    private String opUrl(Long scopeId, Long reservationId, SelfOp op) {
        return base(scopeId) + "/" + reservationId + "/" + op.path;
    }

    private String settingsUrl(Long scopeId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking/settings";
    }

    private MvcResult patchAs(Long userId, String url) throws Exception {
        return mockMvc.perform(as(userId, patch(url))).andReturn();
    }

    private MvcResult putSettings(Long userId, Long scopeId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(as(userId, put(settingsUrl(scopeId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body))))
                .andReturn();
    }

    private static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private Long reservation(Long reservedBy, String status) {
        Long id = insertReservation(visitorSpaceA1Id, reservedBy, day1, 9, status);
        em.flush();
        return id;
    }

    /** スコープ A の parking_settings を作り、本人のチェックイン・完了の可否を設定する。 */
    private void setSelfCheckInAllowed(boolean allowed) {
        em.createNativeQuery(
                        "INSERT INTO parking_settings (scope_type, scope_id, max_spaces_per_user, "
                                + "max_visitor_reservations_per_day, visitor_reservation_max_days_ahead, "
                                + "visitor_reservation_requires_approval, visitor_self_check_in_allowed, "
                                + "created_at, updated_at) VALUES (:st, :sid, 1, 2, 30, 1, :allowed, NOW(), NOW()) "
                                + "ON DUPLICATE KEY UPDATE visitor_self_check_in_allowed = :allowed")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeAId)
                .setParameter("allowed", allowed)
                .executeUpdate();
        em.flush();
        em.clear();
    }

    private String statusInDb(Long reservationId) {
        em.flush();
        em.clear();
        return (String) em.createNativeQuery("SELECT status FROM parking_visitor_reservations WHERE id = :id")
                .setParameter("id", reservationId)
                .getSingleResult();
    }

    private void assertOk(MvcResult r, Long reservationId, String expectedStatus) throws Exception {
        assertThat(r.getResponse().getStatus()).as("応答: %s", body(r)).isEqualTo(200);
        assertThat(objectMapper.readTree(body(r)).path("data").path("status").asText()).isEqualTo(expectedStatus);
        assertThat(statusInDb(reservationId)).isEqualTo(expectedStatus);
    }

    private void assertError(MvcResult r, int status, String code) throws Exception {
        assertThat(r.getResponse().getStatus()).as("応答: %s", body(r)).isEqualTo(status);
        assertThat(errorOf(r).path("code").asText()).as("応答: %s", body(r)).isEqualTo(code);
    }

    // ═════════════════════════════════════════════════════════════════
    // 1. ADMIN・MANAGE_PARKING ありの DEPUTY_ADMIN は設定を問わず操作できる
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0} / 設定={1}")
    @CsvSource({
            "CHECK_IN, true", "CHECK_IN, false", "COMPLETE, true", "COMPLETE, false"})
    @DisplayName("AC1: ADMIN は設定 ON/OFF を問わず他人の予約をチェックイン・完了できる")
    void ADMINは設定を問わず操作できる(SelfOp op, boolean allowed) throws Exception {
        setSelfCheckInAllowed(allowed);
        Long id = reservation(memberA2Id, op.from);

        assertOk(patchAs(adminAId, opUrl(scopeAId, id, op)), id, op.to);
    }

    @ParameterizedTest(name = "{0} / 設定={1}")
    @CsvSource({
            "CHECK_IN, true", "CHECK_IN, false", "COMPLETE, true", "COMPLETE, false"})
    @DisplayName("AC1: MANAGE_PARKING ありの DEPUTY_ADMIN は設定 ON/OFF を問わず他人の予約をチェックイン・完了できる")
    void 権限ありDEPUTYは設定を問わず操作できる(SelfOp op, boolean allowed) throws Exception {
        setSelfCheckInAllowed(allowed);
        Long id = reservation(memberA2Id, op.from);

        assertOk(patchAs(deputyWithPermId, opUrl(scopeAId, id, op)), id, op.to);
    }

    // ═════════════════════════════════════════════════════════════════
    // 2. 予約者本人
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC2: 設定 ON なら予約者本人は CONFIRMED→CHECKED_IN→COMPLETED と進められる")
    void 本人は設定ONで操作できる(Actor actor) throws Exception {
        setSelfCheckInAllowed(true);
        Long me = idOf(actor);
        Long id = reservation(me, "CONFIRMED");

        assertOk(patchAs(me, opUrl(scopeAId, id, SelfOp.CHECK_IN)), id, "CHECKED_IN");
        assertOk(patchAs(me, opUrl(scopeAId, id, SelfOp.COMPLETE)), id, "COMPLETED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC2/AC6: 設定が未作成なら既定 ON として予約者本人は操作できる")
    void 本人は設定未作成でも操作できる(Actor actor) throws Exception {
        Long me = idOf(actor);
        Long id = reservation(me, "CONFIRMED");

        assertOk(patchAs(me, opUrl(scopeAId, id, SelfOp.CHECK_IN)), id, "CHECKED_IN");
        assertOk(patchAs(me, opUrl(scopeAId, id, SelfOp.COMPLETE)), id, "COMPLETED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC2: 設定 OFF なら予約者本人のチェックインは 403（PARKING_037）・状態は変わらない")
    void 本人は設定OFFでチェックイン403(Actor actor) throws Exception {
        setSelfCheckInAllowed(false);
        Long me = idOf(actor);
        Long id = reservation(me, "CONFIRMED");

        assertError(patchAs(me, opUrl(scopeAId, id, SelfOp.CHECK_IN)), 403, "PARKING_037");
        assertThat(statusInDb(id)).isEqualTo("CONFIRMED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC2: 設定 OFF なら予約者本人の完了は 403（PARKING_037）・状態は変わらない")
    void 本人は設定OFFで完了403(Actor actor) throws Exception {
        setSelfCheckInAllowed(false);
        Long me = idOf(actor);
        Long id = reservation(me, "CHECKED_IN");

        assertError(patchAs(me, opUrl(scopeAId, id, SelfOp.COMPLETE)), 403, "PARKING_037");
        assertThat(statusInDb(id)).isEqualTo("CHECKED_IN");
    }

    // ═════════════════════════════════════════════════════════════════
    // 3. 他人の予約・存在しない ID
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0} / 設定={1}")
    @CsvSource({
            "MEMBER, true", "MEMBER, false", "DEPUTY_NO_PERM, true", "DEPUTY_NO_PERM, false"})
    @DisplayName("AC3: 他人の予約は設定 ON/OFF を問わず 404（PARKING_006）・状態は変わらない")
    void 他人の予約は404(Actor actor, boolean allowed) throws Exception {
        setSelfCheckInAllowed(allowed);
        for (SelfOp op : SelfOp.values()) {
            Long id = reservation(otherOf(actor), op.from);

            assertError(patchAs(idOf(actor), opUrl(scopeAId, id, op)), 404, "PARKING_006");
            assertThat(statusInDb(id)).isEqualTo(op.from);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC3: 存在しない ID は 404（PARKING_006）で、他人の予約と同じ応答になる")
    void 存在しないIDは404(Actor actor) throws Exception {
        for (SelfOp op : SelfOp.values()) {
            Long others = reservation(otherOf(actor), op.from);
            long missing = others + 900_000L;

            MvcResult absent = patchAs(idOf(actor), opUrl(scopeAId, missing, op));
            MvcResult existing = patchAs(idOf(actor), opUrl(scopeAId, others, op));

            assertError(absent, 404, "PARKING_006");
            assertThat(errorOf(absent)).isEqualTo(errorOf(existing));
        }
    }

    // ═════════════════════════════════════════════════════════════════
    // 4. 非所属・他スコープ
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(SelfOp.class)
    @DisplayName("AC4: 非所属（他テナントの ADMIN）は 403（COMMON_002）・状態は変わらない")
    void 非所属は403(SelfOp op) throws Exception {
        Long id = reservation(memberAId, op.from);

        assertError(patchAs(adminBId, opUrl(scopeAId, id, op)), 403, "COMMON_002");
        assertThat(statusInDb(id)).isEqualTo(op.from);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SelfOp.class)
    @DisplayName("AC4: 自スコープ URL で他スコープの予約を引くと、本人・管理者とも 404（PARKING_006）")
    void 他スコープの予約は404(SelfOp op) throws Exception {
        Long inB = insertReservation(visitorSpaceB1Id, adminBId, day1, 9, op.from);
        em.flush();

        assertError(patchAs(memberAId, opUrl(scopeAId, inB, op)), 404, "PARKING_006");
        assertError(patchAs(adminAId, opUrl(scopeAId, inB, op)), 404, "PARKING_006");
        assertThat(statusInDb(inB)).isEqualTo(op.from);
    }

    // ═════════════════════════════════════════════════════════════════
    // 5. 状態不正
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(SelfOp.class)
    @DisplayName("AC5: 状態不正は本人・管理者とも 409（PARKING_023）")
    void 状態不正は409(SelfOp op) throws Exception {
        setSelfCheckInAllowed(true);
        Long mine = reservation(memberAId, op.invalidFrom);
        Long others = insertReservation(visitorSpaceA2Id, memberA2Id, day1, 10, op.invalidFrom);
        em.flush();

        assertError(patchAs(memberAId, opUrl(scopeAId, mine, op)), 409, "PARKING_023");
        assertError(patchAs(adminAId, opUrl(scopeAId, others, op)), 409, "PARKING_023");
        assertThat(statusInDb(mine)).isEqualTo(op.invalidFrom);
        assertThat(statusInDb(others)).isEqualTo(op.invalidFrom);
    }

    // ═════════════════════════════════════════════════════════════════
    // 6・7. 設定 API
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC6: 設定が未作成なら GET は visitorSelfCheckInAllowed=true を返す")
    void 設定未作成のGETはtrue() throws Exception {
        JsonNode body = getJson(memberAId, settingsUrl(scopeAId));

        assertThat(body.path("data").has("visitorSelfCheckInAllowed")).as("応答: %s", body).isTrue();
        assertThat(body.path("data").path("visitorSelfCheckInAllowed").asBoolean()).isTrue();
    }

    @ParameterizedTest(name = "設定={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC6: 設定 GET は保存された visitorSelfCheckInAllowed を返す")
    void 設定GETは保存値を返す(boolean allowed) throws Exception {
        setSelfCheckInAllowed(allowed);

        JsonNode body = getJson(memberAId, settingsUrl(scopeAId));

        assertThat(body.path("data").path("visitorSelfCheckInAllowed").isBoolean()).as("応答: %s", body).isTrue();
        assertThat(body.path("data").path("visitorSelfCheckInAllowed").asBoolean()).isEqualTo(allowed);
    }

    private static Map<String, Object> baseSettingsBody() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("maxSpacesPerUser", 1);
        m.put("maxVisitorReservationsPerDay", 2);
        m.put("visitorReservationMaxDaysAhead", 30);
        m.put("visitorReservationRequiresApproval", true);
        return m;
    }

    @Test
    @DisplayName("AC7: ADMIN は設定 PUT で visitorSelfCheckInAllowed を OFF→ON と切り替えられ、本人の操作に反映される")
    void ADMINは設定PUTで切り替えられる() throws Exception {
        Map<String, Object> off = baseSettingsBody();
        off.put("visitorSelfCheckInAllowed", false);
        MvcResult r1 = putSettings(adminAId, scopeAId, off);
        assertThat(r1.getResponse().getStatus()).as("応答: %s", body(r1)).isEqualTo(200);
        assertThat(objectMapper.readTree(body(r1)).path("data").path("visitorSelfCheckInAllowed").asBoolean()).isFalse();
        assertThat(getJson(memberAId, settingsUrl(scopeAId)).path("data").path("visitorSelfCheckInAllowed").asBoolean())
                .isFalse();

        Long id = reservation(memberAId, "CONFIRMED");
        assertError(patchAs(memberAId, opUrl(scopeAId, id, SelfOp.CHECK_IN)), 403, "PARKING_037");

        Map<String, Object> on = baseSettingsBody();
        on.put("visitorSelfCheckInAllowed", true);
        MvcResult r2 = putSettings(adminAId, scopeAId, on);
        assertThat(r2.getResponse().getStatus()).as("応答: %s", body(r2)).isEqualTo(200);
        assertThat(objectMapper.readTree(body(r2)).path("data").path("visitorSelfCheckInAllowed").asBoolean()).isTrue();

        assertOk(patchAs(memberAId, opUrl(scopeAId, id, SelfOp.CHECK_IN)), id, "CHECKED_IN");
    }

    @ParameterizedTest(name = "現在値={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC7: visitorSelfCheckInAllowed を省いた設定 PUT は現在値を保つ")
    void 項目を省いたPUTは現在値を保つ(boolean current) throws Exception {
        setSelfCheckInAllowed(current);
        Map<String, Object> body = baseSettingsBody();
        body.put("maxVisitorReservationsPerDay", 3);

        MvcResult r = putSettings(adminAId, scopeAId, body);

        assertThat(r.getResponse().getStatus()).as("応答: %s", body(r)).isEqualTo(200);
        JsonNode data = objectMapper.readTree(body(r)).path("data");
        assertThat(data.path("maxVisitorReservationsPerDay").asInt()).isEqualTo(3);
        assertThat(data.path("visitorSelfCheckInAllowed").isBoolean()).as("応答: %s", data).isTrue();
        assertThat(data.path("visitorSelfCheckInAllowed").asBoolean()).isEqualTo(current);
        em.clear();
        Object inDb = em.createNativeQuery(
                        "SELECT visitor_self_check_in_allowed FROM parking_settings WHERE scope_type = :st AND scope_id = :sid")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeAId)
                .getSingleResult();
        assertThat(toBoolean(inDb)).isEqualTo(current);
    }

    private static boolean toBoolean(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        return ((Number) v).intValue() != 0;
    }
}
