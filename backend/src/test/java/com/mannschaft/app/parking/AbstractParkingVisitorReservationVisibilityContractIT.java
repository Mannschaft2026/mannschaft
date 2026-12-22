package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261202-0039 試練: 来場者予約の閲覧範囲（一覧・詳細）の API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md}「GET /visitor-reservations」（ADMIN は全件・MEMBER は自分の予約のみ）、
 * §2 権限表（DEPUTY_ADMIN は {@code MANAGE_PARKING} を持つ場合に限り管理者と同じ範囲。申請一覧と同じ判定）。</p>
 *
 * <ul>
 *   <li>全件を閲覧できるのは ADMIN と {@code MANAGE_PARKING} 保有 DEPUTY_ADMIN だけ。それ以外は本人の予約のみ。</li>
 *   <li>本人絞り込みはページングより前に DB で行い、{@code meta.total} / {@code totalPages} も本人分になる。</li>
 *   <li>他人の予約の詳細は、存在しない ID と同じ応答（status・error.code・message・fieldErrors が一致）。</li>
 *   <li>空き照会（availability）は別契約で、他人の予約も「埋まり」として反映する（現行どおり）。</li>
 *   <li>非所属（他テナントの ADMIN）は一覧・詳細とも 403。</li>
 * </ul>
 *
 * <p>基底 {@link AbstractMySqlIntegrationTest} の MOCK 設定をそのまま継承し、実 Security フィルタ鎖・実 Controller・
 * 実 AccessControlService・実 MySQL を通す。認証は principal=userId の Authentication を差す（申請の閲覧範囲 IT と同型）。
 * JUnit の {@code @EnabledIf} は継承されないため派生クラスで再宣言すること。</p>
 */
@Transactional
abstract class AbstractParkingVisitorReservationVisibilityContractIT extends AbstractParkingVisitorReservationContractFixtureIT {

    // ═════════════════════════════════════════════════════════════════
    // 一覧
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("一覧: MEMBER は本人の予約だけを得る（他人・ADMIN の予約を含まない）")
    void MEMBERの一覧は本人分のみ() throws Exception {
        Long own = insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        insertReservation(visitorSpaceA1Id, memberA2Id, day1, 10);
        insertReservation(visitorSpaceA2Id, memberA2Id, day2, 9);
        insertReservation(visitorSpaceA2Id, adminAId, day2, 11);
        em.flush();

        JsonNode body = getJson(memberAId, base(scopeAId));

        assertThat(reservedByOf(body)).as("MEMBER の一覧に他人の予約が含まれてはならない").containsOnly(memberAId);
        assertThat(idsOf(body)).containsExactly(own);
        assertThat(body.path("meta").path("total").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("一覧: MEMBER の meta.total / totalPages は本人分（ページングより前に DB で絞る）")
    void MEMBERのmetaは本人分() throws Exception {
        Long own1 = insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        Long own2 = insertReservation(visitorSpaceA2Id, memberAId, day2, 9);
        insertReservation(visitorSpaceA1Id, memberA2Id, day1, 10);
        insertReservation(visitorSpaceA1Id, memberA2Id, day1, 11);
        insertReservation(visitorSpaceA2Id, memberA2Id, day2, 10);
        insertReservation(visitorSpaceA2Id, adminAId, day2, 11);
        em.flush();

        JsonNode page0 = getJson(memberAId, base(scopeAId) + "?page=0&size=1");
        JsonNode page1 = getJson(memberAId, base(scopeAId) + "?page=1&size=1");

        assertThat(page0.path("meta").path("total").asLong()).as("meta.total に他人の予約数が漏れない").isEqualTo(2L);
        assertThat(page0.path("meta").path("totalPages").asInt()).as("totalPages に他人の予約数が漏れない").isEqualTo(2);
        assertThat(reservedByOf(page0)).containsOnly(memberAId);
        assertThat(reservedByOf(page1)).containsOnly(memberAId);
        assertThat(concat(idsOf(page0), idsOf(page1))).containsExactly(own1, own2);
    }

    @Test
    @DisplayName("一覧: date 指定時も MEMBER は本人分のみ・meta も本人分")
    void date指定時もMEMBERは本人分() throws Exception {
        Long own = insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        insertReservation(visitorSpaceA2Id, memberAId, day2, 9);
        insertReservation(visitorSpaceA1Id, memberA2Id, day1, 10);
        insertReservation(visitorSpaceA2Id, adminAId, day1, 11);
        em.flush();

        JsonNode body = getJson(memberAId, base(scopeAId) + "?date=" + day1 + "&page=0&size=1");

        assertThat(idsOf(body)).containsExactly(own);
        assertThat(body.path("meta").path("total").asLong()).isEqualTo(1L);
        assertThat(body.path("meta").path("totalPages").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("一覧: ADMIN は同スコープ全員分の予約を得る（他スコープの予約は含まない）")
    void ADMINは全件() throws Exception {
        Long a = insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        Long b = insertReservation(visitorSpaceA1Id, memberA2Id, day1, 10);
        Long c = insertReservation(visitorSpaceA2Id, adminAId, day2, 9);
        Long inB = insertReservation(visitorSpaceB1Id, adminBId, day1, 9);
        em.flush();

        JsonNode body = getJson(adminAId, base(scopeAId));

        assertThat(idsOf(body)).containsExactlyInAnyOrder(a, b, c).doesNotContain(inB);
        assertThat(body.path("meta").path("total").asLong()).isEqualTo(3L);
    }

    @Test
    @DisplayName("一覧: MANAGE_PARKING ありの DEPUTY_ADMIN は全件、なしの DEPUTY_ADMIN は本人分のみ")
    void DEPUTYの一覧はMANAGE_PARKINGで分かれる() throws Exception {
        Long a = insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        Long b = insertReservation(visitorSpaceA2Id, memberA2Id, day1, 10);
        Long ownNoPerm = insertReservation(visitorSpaceA1Id, deputyNoPermId, day2, 9);
        em.flush();

        JsonNode withPerm = getJson(deputyWithPermId, base(scopeAId));
        JsonNode noPerm = getJson(deputyNoPermId, base(scopeAId));

        assertThat(idsOf(withPerm)).containsExactlyInAnyOrder(a, b, ownNoPerm);
        assertThat(idsOf(noPerm)).containsExactly(ownNoPerm);
        assertThat(noPerm.path("meta").path("total").asLong()).isEqualTo(1L);
    }

    @Test
    @DisplayName("一覧: 他スコープの ADMIN（非所属）は 403")
    void 他テナントADMINの一覧は403() throws Exception {
        insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        em.flush();

        MvcResult r = mockMvc.perform(as(adminBId, get(base(scopeAId)))).andReturn();

        assertThat(r.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorOf(r).path("code").asText()).isEqualTo("COMMON_002");
    }

    // ═════════════════════════════════════════════════════════════════
    // 詳細
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("詳細: MEMBER は本人の予約を得られる")
    void MEMBERは本人の詳細を得る() throws Exception {
        Long own = insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        em.flush();

        JsonNode body = getJson(memberAId, base(scopeAId) + "/" + own);

        assertThat(body.path("data").path("id").asLong()).isEqualTo(own);
        assertThat(body.path("data").path("reservedBy").asLong()).isEqualTo(memberAId);
    }

    @Test
    @DisplayName("詳細: MEMBER が他人の予約を引くと、存在しない ID と同じ 404（status・code・message 一致）")
    void MEMBERの他人の詳細は不在と同一応答() throws Exception {
        Long others = insertReservation(visitorSpaceA1Id, memberA2Id, day1, 10);
        long missing = others + 900_000L;
        em.flush();

        MvcResult othersResult = mockMvc.perform(as(memberAId, get(base(scopeAId) + "/" + others))).andReturn();
        MvcResult missingResult = mockMvc.perform(as(memberAId, get(base(scopeAId) + "/" + missing))).andReturn();

        assertThat(missingResult.getResponse().getStatus()).as("不在は 404").isEqualTo(404);
        assertThat(othersResult.getResponse().getStatus()).as("他人の予約も不在と同じ status")
                .isEqualTo(missingResult.getResponse().getStatus());
        assertThat(errorOf(othersResult)).as("他人の予約も不在と同じ error 本文（code・message・fieldErrors）")
                .isEqualTo(errorOf(missingResult));
        assertThat(errorOf(othersResult).path("code").asText()).isEqualTo("PARKING_006");
        assertThat(othersResult.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .as("他人の予約の中身が応答に出ない").doesNotContain("試練来場者-" + others);
    }

    @Test
    @DisplayName("詳細: MANAGE_PARKING なしの DEPUTY_ADMIN が他人の予約を引くと不在と同じ 404")
    void 権限なしDEPUTYの他人の詳細は不在と同一応答() throws Exception {
        Long others = insertReservation(visitorSpaceA1Id, memberAId, day1, 10);
        long missing = others + 900_000L;
        em.flush();

        MvcResult othersResult = mockMvc.perform(as(deputyNoPermId, get(base(scopeAId) + "/" + others))).andReturn();
        MvcResult missingResult = mockMvc.perform(as(deputyNoPermId, get(base(scopeAId) + "/" + missing))).andReturn();

        assertThat(othersResult.getResponse().getStatus()).isEqualTo(404);
        assertThat(errorOf(othersResult)).isEqualTo(errorOf(missingResult));
    }

    @Test
    @DisplayName("詳細: ADMIN・MANAGE_PARKING ありの DEPUTY_ADMIN は他人の予約を得られる")
    void ADMINと権限ありDEPUTYは他人の詳細を得る() throws Exception {
        Long others = insertReservation(visitorSpaceA1Id, memberAId, day1, 10);
        em.flush();

        assertThat(getJson(adminAId, base(scopeAId) + "/" + others).path("data").path("id").asLong()).isEqualTo(others);
        assertThat(getJson(deputyWithPermId, base(scopeAId) + "/" + others).path("data").path("id").asLong())
                .isEqualTo(others);
    }

    @Test
    @DisplayName("詳細: 他スコープの ADMIN（非所属）は 403、他スコープの予約を自スコープ URL で引くと 404")
    void 他テナントの詳細() throws Exception {
        Long inA = insertReservation(visitorSpaceA1Id, memberAId, day1, 9);
        Long inB = insertReservation(visitorSpaceB1Id, adminBId, day1, 9);
        em.flush();

        MvcResult outsider = mockMvc.perform(as(adminBId, get(base(scopeAId) + "/" + inA))).andReturn();
        MvcResult crossScope = mockMvc.perform(as(adminAId, get(base(scopeAId) + "/" + inB))).andReturn();

        assertThat(outsider.getResponse().getStatus()).isEqualTo(403);
        assertThat(crossScope.getResponse().getStatus()).isEqualTo(404);
        assertThat(errorOf(crossScope).path("code").asText()).isEqualTo("PARKING_006");
    }

    // ═════════════════════════════════════════════════════════════════
    // 空き照会（別契約・現行どおり）
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("空き照会: MEMBER にも他人の予約が「埋まり」として反映される（予約者は出さない・現行どおり）")
    void 空き照会は現行どおり() throws Exception {
        insertReservation(visitorSpaceA1Id, memberA2Id, day1, 10);
        em.flush();

        JsonNode body = getJson(memberAId, base(scopeAId) + "/availability?date=" + day1);

        List<Boolean> a1 = new ArrayList<>();
        List<Boolean> a2 = new ArrayList<>();
        body.path("data").path("spaces").forEach(n -> {
            if (n.path("spaceId").asLong() == visitorSpaceA1Id) {
                a1.add(n.path("available").asBoolean());
            } else if (n.path("spaceId").asLong() == visitorSpaceA2Id) {
                a2.add(n.path("available").asBoolean());
            }
        });
        assertThat(a1).as("他人の予約がある区画は埋まり: %s", body).containsExactly(false);
        assertThat(a2).as("予約のない区画は空き: %s", body).containsExactly(true);
    }

}
