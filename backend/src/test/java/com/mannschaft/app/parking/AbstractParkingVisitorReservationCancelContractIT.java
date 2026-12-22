package com.mannschaft.app.parking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

/**
 * CMP-261209-0503 試練: 来場者予約の取消（DELETE）の権限とキャンセルポリシーの API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} §2 権限表と「DELETE visitor-reservations/{id}」のキャンセルポリシー。
 * ポリシー表の「ADMIN」は、承認・却下と同じく ADMIN または {@code MANAGE_PARKING} を持つ DEPUTY_ADMIN（以下「管理者」）。</p>
 *
 * <ul>
 *   <li>他人の予約の取消は管理者だけ。権限なし DEPUTY_ADMIN・MEMBER には存在しない ID と同じ 404（{@code PARKING_006}。
 *       チェックイン・完了と同じ存在秘匿。ユーザー決定 2026-12-11）、他テナントの ADMIN（非所属）は入口で 403（{@code COMMON_002}）。</li>
 *   <li>{@code PENDING_APPROVAL}: 予約者本人 or 管理者。</li>
 *   <li>{@code CONFIRMED}: 予約開始の 24 時間前より前は本人 or 管理者、24 時間以内は管理者のみ
 *       （本人は 403 {@code PARKING_038}）。</li>
 *   <li>{@code CHECKED_IN}: 管理者のみ（本人は 403 {@code PARKING_038}）。</li>
 *   <li>{@code COMPLETED} / {@code NO_SHOW} / {@code REJECTED}（と取消済みの {@code CANCELLED}）: 誰でも 409（{@code PARKING_023}）。</li>
 *   <li>拒否された取消では状態が変わらない。自スコープ URL で他スコープの予約を引くと 404（{@code PARKING_006}）。</li>
 * </ul>
 *
 * <p>24 時間の判定は実時計（{@code wallClock}）基準のため、IT では境界の内外に 1 時間以上の余裕を取る
 * （ちょうど 24 時間の境界は {@code ParkingVisitorReservationServiceTest} が固定時計で示す）。</p>
 */
@Transactional
abstract class AbstractParkingVisitorReservationCancelContractIT extends AbstractParkingVisitorReservationContractFixtureIT {

    @Autowired
    @Qualifier("wallClock")
    private Clock wallClock;

    /** 予約開始が今から 2 日以上先（24 時間前より前）。 */
    private LocalDateTime farStart() {
        return LocalDateTime.now(wallClock).plusDays(2).truncatedTo(ChronoUnit.HOURS);
    }

    /** 予約開始が今から 11〜12 時間後（24 時間以内）。 */
    private LocalDateTime nearStart() {
        return LocalDateTime.now(wallClock).plusHours(12).truncatedTo(ChronoUnit.HOURS);
    }

    /** 開始日時と状態を指定して 30 分枠の予約を作る。 */
    private Long reservation(Long reservedBy, LocalDateTime start, String status) {
        Long id = insertReservation(visitorSpaceA1Id, reservedBy, start.toLocalDate(), start.getHour(), status);
        em.flush();
        return id;
    }

    private MvcResult cancel(Long actorId, Long scopeId, Long reservationId) throws Exception {
        return mockMvc.perform(as(actorId, delete(base(scopeId) + "/" + reservationId))).andReturn();
    }

    private String statusInDb(Long reservationId) {
        em.flush();
        em.clear();
        return (String) em.createNativeQuery("SELECT status FROM parking_visitor_reservations WHERE id = :id")
                .setParameter("id", reservationId)
                .getSingleResult();
    }

    private void assertCancelled(Long actorId, Long reservationId) throws Exception {
        MvcResult r = cancel(actorId, scopeAId, reservationId);
        assertThat(r.getResponse().getStatus()).as("取消の応答: %s",
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(204);
        assertThat(statusInDb(reservationId)).isEqualTo("CANCELLED");
    }

    private void assertRejected(Long actorId, Long reservationId, int status, String code, String before)
            throws Exception {
        MvcResult r = cancel(actorId, scopeAId, reservationId);
        assertThat(r.getResponse().getStatus()).as("取消の応答: %s",
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(errorOf(r).path("code").asText()).isEqualTo(code);
        assertThat(statusInDb(reservationId)).as("拒否された取消で状態が変わってはならない").isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════
    // 他人の予約の取消（権限別）
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PENDING_APPROVAL", "CONFIRMED"})
    @DisplayName("ADMIN は他人の予約を取り消せる（204・CANCELLED）")
    void ADMINは他人の予約を取消できる(String status) throws Exception {
        assertCancelled(adminAId, reservation(memberA2Id, farStart(), status));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PENDING_APPROVAL", "CONFIRMED"})
    @DisplayName("MANAGE_PARKING ありの DEPUTY_ADMIN は他人の予約を取り消せる（204・CANCELLED）")
    void 権限ありDEPUTYは他人の予約を取消できる(String status) throws Exception {
        assertCancelled(deputyWithPermId, reservation(memberA2Id, farStart(), status));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PENDING_APPROVAL", "CONFIRMED"})
    @DisplayName("MANAGE_PARKING なしの DEPUTY_ADMIN は他人の予約を取り消せない（404 PARKING_006・状態は変わらない）")
    void 権限なしDEPUTYは他人の予約を取消できない(String status) throws Exception {
        assertRejected(deputyNoPermId, reservation(memberA2Id, farStart(), status), 404, "PARKING_006", status);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PENDING_APPROVAL", "CONFIRMED"})
    @DisplayName("MEMBER は他人の予約を取り消せない（404 PARKING_006・状態は変わらない）")
    void MEMBERは他人の予約を取消できない(String status) throws Exception {
        assertRejected(memberAId, reservation(memberA2Id, farStart(), status), 404, "PARKING_006", status);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PENDING_APPROVAL", "CONFIRMED"})
    @DisplayName("他テナントの ADMIN（非所属）は取り消せない（403 COMMON_002・状態は変わらない）")
    void 他テナントADMINは取消できない(String status) throws Exception {
        assertRejected(adminBId, reservation(memberA2Id, farStart(), status), 403, "COMMON_002", status);
    }

    @Test
    @DisplayName("自スコープ URL で他スコープの予約を引くと 404（PARKING_006）・状態は変わらない")
    void 他スコープの予約は404() throws Exception {
        LocalDateTime start = farStart();
        Long inB = insertReservation(visitorSpaceB1Id, adminBId, start.toLocalDate(), start.getHour(), "CONFIRMED");
        em.flush();

        assertRejected(adminAId, inB, 404, "PARKING_006", "CONFIRMED");
    }

    // ═════════════════════════════════════════════════════════════════
    // キャンセルポリシー（予約者本人）
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("PENDING_APPROVAL は予約者本人が取り消せる")
    void 承認待ちは本人が取消できる() throws Exception {
        assertCancelled(memberAId, reservation(memberAId, nearStart(), "PENDING_APPROVAL"));
    }

    @Test
    @DisplayName("CONFIRMED で予約開始の 24 時間前より前なら予約者本人が取り消せる")
    void 確定済み24時間前より前は本人が取消できる() throws Exception {
        assertCancelled(memberAId, reservation(memberAId, farStart(), "CONFIRMED"));
    }

    @Test
    @DisplayName("CONFIRMED で予約開始の 24 時間以内は予約者本人は取り消せない（403 PARKING_038・状態は変わらない）")
    void 確定済み24時間以内は本人が取消できない() throws Exception {
        assertRejected(memberAId, reservation(memberAId, nearStart(), "CONFIRMED"), 403, "PARKING_038", "CONFIRMED");
    }

    @Test
    @DisplayName("CONFIRMED で予約開始の 24 時間以内でも ADMIN は取り消せる")
    void 確定済み24時間以内でもADMINは取消できる() throws Exception {
        assertCancelled(adminAId, reservation(memberAId, nearStart(), "CONFIRMED"));
    }

    @Test
    @DisplayName("CONFIRMED で予約開始の 24 時間以内でも MANAGE_PARKING ありの DEPUTY_ADMIN は取り消せる")
    void 確定済み24時間以内でも権限ありDEPUTYは取消できる() throws Exception {
        assertCancelled(deputyWithPermId, reservation(memberAId, nearStart(), "CONFIRMED"));
    }

    @Test
    @DisplayName("CHECKED_IN は予約者本人は取り消せない（403 PARKING_038・状態は変わらない）")
    void チェックイン済みは本人が取消できない() throws Exception {
        assertRejected(memberAId, reservation(memberAId, farStart(), "CHECKED_IN"), 403, "PARKING_038", "CHECKED_IN");
    }

    @Test
    @DisplayName("CHECKED_IN は ADMIN が取り消せる（緊急対応）")
    void チェックイン済みはADMINが取消できる() throws Exception {
        assertCancelled(adminAId, reservation(memberAId, nearStart(), "CHECKED_IN"));
    }

    @Test
    @DisplayName("CHECKED_IN は MANAGE_PARKING ありの DEPUTY_ADMIN が取り消せる（緊急対応）")
    void チェックイン済みは権限ありDEPUTYが取消できる() throws Exception {
        assertCancelled(deputyWithPermId, reservation(memberAId, nearStart(), "CHECKED_IN"));
    }

    @Test
    @DisplayName("CHECKED_IN は MANAGE_PARKING なしの DEPUTY_ADMIN は他人の予約を取り消せない（404 PARKING_006）")
    void チェックイン済みは権限なしDEPUTYが取消できない() throws Exception {
        assertRejected(deputyNoPermId, reservation(memberAId, nearStart(), "CHECKED_IN"), 404, "PARKING_006",
                "CHECKED_IN");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"PENDING_APPROVAL", "CONFIRMED", "COMPLETED"})
    @DisplayName("管理権限のない利用者には、他人の予約と存在しない ID で同じ 404 を返す（存在オラクルなし）")
    void 管理権限なしは他人の予約と不在IDで同じ応答(String status) throws Exception {
        Long id = reservation(memberA2Id, farStart(), status);
        long missing = id + 900_000L;

        for (Long actor : java.util.List.of(memberAId, deputyNoPermId)) {
            MvcResult others = cancel(actor, scopeAId, id);
            MvcResult absent = cancel(actor, scopeAId, missing);
            assertThat(others.getResponse().getStatus()).isEqualTo(404);
            assertThat(absent.getResponse().getStatus()).isEqualTo(404);
            assertThat(errorOf(others)).isEqualTo(errorOf(absent));
        }
        assertThat(statusInDb(id)).isEqualTo(status);
    }

    // ═════════════════════════════════════════════════════════════════
    // 終わった予約は取り消せない（409）
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"COMPLETED", "NO_SHOW", "REJECTED", "CANCELLED"})
    @DisplayName("終わった予約は予約者本人でも取り消せない（409 PARKING_023・状態は変わらない）")
    void 終わった予約は本人も取消できない(String status) throws Exception {
        assertRejected(memberAId, reservation(memberAId, farStart(), status), 409, "PARKING_023", status);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"COMPLETED", "NO_SHOW", "REJECTED", "CANCELLED"})
    @DisplayName("終わった予約は ADMIN でも取り消せない（409 PARKING_023・状態は変わらない）")
    void 終わった予約はADMINも取消できない(String status) throws Exception {
        assertRejected(adminAId, reservation(memberAId, farStart(), status), 409, "PARKING_023", status);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"COMPLETED", "NO_SHOW", "REJECTED", "CANCELLED"})
    @DisplayName("終わった予約は MANAGE_PARKING ありの DEPUTY_ADMIN でも取り消せない（409 PARKING_023・状態は変わらない）")
    void 終わった予約は権限ありDEPUTYも取消できない(String status) throws Exception {
        assertRejected(deputyWithPermId, reservation(memberAId, farStart(), status), 409, "PARKING_023", status);
    }
}
