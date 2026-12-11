package com.mannschaft.app.parking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261209-0439 試練: 来場者予約の承認・却下・チェックイン・完了の権限の API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} §2 権限表。来場者予約の承認・却下（およびチェックイン・完了）を
 * 操作できるのは ADMIN と {@code MANAGE_PARKING} を持つ DEPUTY_ADMIN だけ（申請の承認・却下、
 * 来場者予約の全件閲覧と同じ判定）。</p>
 *
 * <ul>
 *   <li>ADMIN・MANAGE_PARKING ありの DEPUTY_ADMIN は 4 操作とも 200 で、状態が進む。</li>
 *   <li>MANAGE_PARKING なしの DEPUTY_ADMIN・MEMBER・SUPPORTER は、承認・却下が 403（{@code COMMON_002}）。
 *       チェックイン・完了は予約者本人なら許可されうるため（CMP-261209-0440）、他人の予約は存在秘匿の 404
 *       （{@code PARKING_006}）。いずれも状態は変わらない。</li>
 *   <li>権限のない利用者には、対象 ID の有無を問わず同じ応答を返す（存在オラクルを作らない）。</li>
 *   <li>他テナントの ADMIN（非所属）は 403、自スコープ URL で他スコープの予約を引くと 404（{@code PARKING_006}）。</li>
 * </ul>
 *
 * <p>権限保有者による自己承認の可否（マスター裁定待ち）は本契約の対象外。予約者本人によるチェックイン・完了は
 * {@link AbstractParkingVisitorSelfCheckInContractIT} が扱う。本契約の対象予約は常に操作者以外（スコープ A の別メンバー）が
 * 予約したものとする。</p>
 */
@Transactional
abstract class AbstractParkingVisitorReservationOperationContractIT extends AbstractParkingVisitorReservationContractFixtureIT {

    /** 操作・その前提状態・成功後の状態。 */
    enum Op {
        APPROVE("approve", "PENDING_APPROVAL", "CONFIRMED"),
        REJECT("reject", "PENDING_APPROVAL", "REJECTED"),
        CHECK_IN("check-in", "CONFIRMED", "CHECKED_IN"),
        COMPLETE("complete", "CHECKED_IN", "COMPLETED");

        final String path;
        final String from;
        final String to;

        Op(String path, String from, String to) {
            this.path = path;
            this.from = from;
            this.to = to;
        }
    }

    private String opUrl(Long scopeId, Long reservationId, Op op) {
        return base(scopeId) + "/" + reservationId + "/" + op.path;
    }

    /** 操作者以外（スコープ A の別メンバー）が予約した、op の前提状態の予約を作る。 */
    private Long othersReservation(Op op) {
        Long id = insertReservation(visitorSpaceA1Id, memberA2Id, day1, 9, op.from);
        em.flush();
        return id;
    }

    private MvcResult perform(Long userId, String url) throws Exception {
        return mockMvc.perform(as(userId, patch(url))).andReturn();
    }

    private String statusInDb(Long reservationId) {
        em.flush();
        em.clear();
        return (String) em.createNativeQuery("SELECT status FROM parking_visitor_reservations WHERE id = :id")
                .setParameter("id", reservationId)
                .getSingleResult();
    }

    private void assertAllowed(Long actorId, Op op) throws Exception {
        Long id = othersReservation(op);

        MvcResult r = perform(actorId, opUrl(scopeAId, id, op));

        assertThat(r.getResponse().getStatus()).as("%s の応答: %s", op,
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("status").asText()).isEqualTo(op.to);
        assertThat(statusInDb(id)).isEqualTo(op.to);
    }

    /** 承認・却下は 403（COMMON_002）、チェックイン・完了は他人の予約として 404（PARKING_006。CMP-261209-0440）。 */
    private void assertDenied(Long actorId, Op op) throws Exception {
        if (op == Op.APPROVE || op == Op.REJECT) {
            assertForbidden(actorId, op);
            return;
        }
        Long id = othersReservation(op);

        MvcResult r = perform(actorId, opUrl(scopeAId, id, op));

        assertThat(r.getResponse().getStatus()).as("%s の応答: %s", op,
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(404);
        assertThat(errorOf(r).path("code").asText()).isEqualTo("PARKING_006");
        assertThat(statusInDb(id)).as("拒否された操作で状態が変わってはならない").isEqualTo(op.from);
    }

    private void assertForbidden(Long actorId, Op op) throws Exception {
        Long id = othersReservation(op);

        MvcResult r = perform(actorId, opUrl(scopeAId, id, op));

        assertThat(r.getResponse().getStatus()).as("%s の応答: %s", op,
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(errorOf(r).path("code").asText()).isEqualTo("COMMON_002");
        assertThat(statusInDb(id)).as("拒否された操作で状態が変わってはならない").isEqualTo(op.from);
    }

    // ═════════════════════════════════════════════════════════════════
    // 許可
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("ADMIN は操作でき、状態が進む")
    void ADMINは操作できる(Op op) throws Exception {
        assertAllowed(adminAId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("MANAGE_PARKING ありの DEPUTY_ADMIN は操作でき、状態が進む")
    void 権限ありDEPUTYは操作できる(Op op) throws Exception {
        assertAllowed(deputyWithPermId, op);
    }

    // ═════════════════════════════════════════════════════════════════
    // 拒否
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("MANAGE_PARKING なしの DEPUTY_ADMIN は承認・却下 403（COMMON_002）、他人の予約のチェックイン・完了 404（PARKING_006）・状態は変わらない")
    void 権限なしDEPUTYは拒否(Op op) throws Exception {
        assertDenied(deputyNoPermId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("MEMBER は承認・却下 403（COMMON_002）、他人の予約のチェックイン・完了 404（PARKING_006）・状態は変わらない")
    void MEMBERは拒否(Op op) throws Exception {
        assertDenied(memberAId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("SUPPORTER は承認・却下 403（COMMON_002）、他人の予約のチェックイン・完了 404（PARKING_006）・状態は変わらない")
    void SUPPORTERは拒否(Op op) throws Exception {
        assertDenied(supporterAId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("他テナントの ADMIN（非所属）は 403（COMMON_002）・状態は変わらない")
    void 他テナントADMINは403(Op op) throws Exception {
        assertForbidden(adminBId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("権限なし DEPUTY_ADMIN には、存在しない ID でも他人の予約と同じ応答を返す（承認・却下 403／チェックイン・完了 404。存在オラクルなし）")
    void 権限なしDEPUTYは不在IDでも同じ応答(Op op) throws Exception {
        Long id = othersReservation(op);
        long missing = id + 900_000L;

        MvcResult existing = perform(deputyNoPermId, opUrl(scopeAId, id, op));
        MvcResult absent = perform(deputyNoPermId, opUrl(scopeAId, missing, op));

        boolean manageOnly = op == Op.APPROVE || op == Op.REJECT;
        assertThat(absent.getResponse().getStatus()).isEqualTo(manageOnly ? 403 : 404);
        assertThat(errorOf(absent)).isEqualTo(errorOf(existing));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("自スコープ URL で他スコープの予約を引くと 404（PARKING_006）・状態は変わらない")
    void 他スコープの予約は404(Op op) throws Exception {
        Long inB = insertReservation(visitorSpaceB1Id, adminBId, day1, 9, op.from);
        em.flush();

        MvcResult r = perform(adminAId, opUrl(scopeAId, inB, op));

        assertThat(r.getResponse().getStatus()).isEqualTo(404);
        assertThat(errorOf(r).path("code").asText()).isEqualTo("PARKING_006");
        assertThat(statusInDb(inB)).isEqualTo(op.from);
    }
}
