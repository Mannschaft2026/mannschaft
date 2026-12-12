package com.mannschaft.app.parking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261209-0503 試練: 駐車場設定の更新（PUT settings）の権限の API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md}「PUT /parking/settings」（ADMIN / MANAGE_PARKING 権限のみ）。
 * 入口で {@code ParkingApplicationAccessPolicy#canManage} を判定する。</p>
 *
 * <ul>
 *   <li>ADMIN・MANAGE_PARKING ありの DEPUTY_ADMIN は 200 で、設定が保存される。</li>
 *   <li>MANAGE_PARKING なしの DEPUTY_ADMIN・MEMBER・他テナントの ADMIN は 403（{@code COMMON_002}）で、設定は保存されない。</li>
 * </ul>
 */
@Transactional
abstract class AbstractParkingSettingsUpdateContractIT extends AbstractParkingVisitorReservationContractFixtureIT {

    private String settingsUrl(Long scopeId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking/settings";
    }

    private MvcResult update(Long actorId) throws Exception {
        return mockMvc.perform(as(actorId, put(settingsUrl(scopeAId)).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of(
                        "maxSpacesPerUser", 3,
                        "maxVisitorReservationsPerDay", 4,
                        "visitorReservationMaxDaysAhead", 20,
                        "visitorReservationRequiresApproval", false,
                        "visitorSelfCheckInAllowed", false))))).andReturn();
    }

    /** スコープ A の保存済み設定の max_spaces_per_user（未作成は null）。 */
    private Integer savedMaxSpacesPerUser() {
        em.flush();
        em.clear();
        List<?> rows = em.createNativeQuery("SELECT max_spaces_per_user FROM parking_settings "
                        + "WHERE scope_type = :st AND scope_id = :sid")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeAId)
                .getResultList();
        return rows.isEmpty() ? null : ((Number) rows.get(0)).intValue();
    }

    private void assertAllowed(Long actorId) throws Exception {
        MvcResult r = update(actorId);

        assertThat(r.getResponse().getStatus()).as("応答: %s",
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        assertThat(savedMaxSpacesPerUser()).isEqualTo(3);
    }

    private void assertForbidden(Long actorId) throws Exception {
        MvcResult r = update(actorId);

        assertThat(r.getResponse().getStatus()).as("応答: %s",
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(errorOf(r).path("code").asText()).isEqualTo("COMMON_002");
        assertThat(savedMaxSpacesPerUser()).as("拒否された更新で設定が保存されてはならない").isNull();
    }

    @Test
    @DisplayName("ADMIN は設定を更新できる")
    void ADMINは更新できる() throws Exception {
        assertAllowed(adminAId);
    }

    @Test
    @DisplayName("MANAGE_PARKING ありの DEPUTY_ADMIN は設定を更新できる")
    void 権限ありDEPUTYは更新できる() throws Exception {
        assertAllowed(deputyWithPermId);
    }

    @Test
    @DisplayName("MANAGE_PARKING なしの DEPUTY_ADMIN は 403（COMMON_002）・設定は保存されない")
    void 権限なしDEPUTYは403() throws Exception {
        assertForbidden(deputyNoPermId);
    }

    @Test
    @DisplayName("MEMBER は 403（COMMON_002）・設定は保存されない")
    void MEMBERは403() throws Exception {
        assertForbidden(memberAId);
    }

    @Test
    @DisplayName("SUPPORTER は 403（COMMON_002）・設定は保存されない")
    void SUPPORTERは403() throws Exception {
        assertForbidden(supporterAId);
    }

    @Test
    @DisplayName("他テナントの ADMIN（非所属）は 403（COMMON_002）・設定は保存されない")
    void 他テナントADMINは403() throws Exception {
        assertForbidden(adminBId);
    }
}
