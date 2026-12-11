package com.mannschaft.app.parking;

import com.mannschaft.app.parking.entity.ParkingAssignmentEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseEntity;
import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import com.mannschaft.app.parking.repository.ParkingAssignmentRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.ParkingSubleaseApplicationRepository;
import com.mannschaft.app.parking.repository.ParkingSubleaseRepository;
import com.mannschaft.app.parking.repository.RegisteredVehicleRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261209-0503 試練: サブリースの更新・削除・承認・終了の権限の API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} §2 権限表（サブリース成立の承認は ADMIN / DEPUTY_ADMIN（{@code MANAGE_PARKING}））。
 * 4 操作とも、入口で {@code ParkingApplicationAccessPolicy#canManage}（ADMIN または MANAGE_PARKING を持つ DEPUTY_ADMIN）を判定する。</p>
 *
 * <ul>
 *   <li>ADMIN・MANAGE_PARKING ありの DEPUTY_ADMIN は 4 操作とも成功する。</li>
 *   <li>MANAGE_PARKING なしの DEPUTY_ADMIN・MEMBER（提供者本人を含む）・他テナントの ADMIN は 403（{@code COMMON_002}）。
 *       サブリースは変わらない。</li>
 *   <li>権限のない DEPUTY_ADMIN には、対象 ID の有無を問わず同じ 403 を返す（存在オラクルを作らない）。</li>
 *   <li>自スコープ URL で他スコープのサブリースを引くと 404（{@code PARKING_025}）。</li>
 * </ul>
 *
 * <p>提供者本人による終了（設計書の「提供者本人 or ADMIN」）は現行実装に無く、本契約では従来どおり 403 とする（要裁定）。</p>
 */
@Transactional
abstract class AbstractParkingSubleaseManageContractIT extends AbstractParkingVisitorReservationContractFixtureIT {

    @Autowired
    private ParkingSpaceRepository parkingSpaceRepository;

    @Autowired
    private RegisteredVehicleRepository registeredVehicleRepository;

    @Autowired
    private ParkingAssignmentRepository parkingAssignmentRepository;

    @Autowired
    private ParkingSubleaseRepository parkingSubleaseRepository;

    @Autowired
    private ParkingSubleaseApplicationRepository parkingSubleaseApplicationRepository;

    /** 操作・成功時の HTTP ステータス。 */
    enum Op {
        UPDATE(200),
        DELETE(204),
        APPROVE(200),
        TERMINATE(200);

        final int okStatus;

        Op(int okStatus) {
            this.okStatus = okStatus;
        }
    }

    /** 提供者 memberA の OPEN サブリース（申込 1 件: memberA2・PENDING）。 */
    private record Fixture(Long subleaseId, Long applicationId) {
    }

    private String subleaseUrl(Long scopeId, Long subleaseId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking/subleases/" + subleaseId;
    }

    private Fixture openSubleaseIn(Long scopeId, Long offeredBy, Long applicantId) {
        Long spaceId = parkingSpaceRepository.saveAndFlush(ParkingSpaceEntity.builder()
                .scopeType(scopeType()).scopeId(scopeId).spaceNumber("SLM-" + shortUuid())
                .spaceType(SpaceType.INDOOR).status(SpaceStatus.OCCUPIED)
                .applicationStatus(ApplicationStatus.NOT_ACCEPTING)
                .createdBy(offeredBy).build()).getId();
        Long assignmentId = parkingAssignmentRepository.saveAndFlush(ParkingAssignmentEntity.builder()
                .spaceId(spaceId).vehicleId(vehicleOf(offeredBy)).userId(offeredBy)
                .assignedBy(offeredBy).build()).getId();
        Long subleaseId = parkingSubleaseRepository.saveAndFlush(ParkingSubleaseEntity.builder()
                .spaceId(spaceId).assignmentId(assignmentId).offeredBy(offeredBy)
                .title("PKSLM-" + shortUuid()).pricePerMonth(new BigDecimal("10000"))
                .paymentMethod(PaymentMethod.DIRECT).availableFrom(LocalDate.of(2030, 5, 1))
                .build()).getId();
        Long applicationId = parkingSubleaseApplicationRepository.saveAndFlush(ParkingSubleaseApplicationEntity.builder()
                .subleaseId(subleaseId).userId(applicantId).vehicleId(vehicleOf(applicantId))
                .status(SubleaseApplicationStatus.PENDING).build()).getId();
        em.flush();
        return new Fixture(subleaseId, applicationId);
    }

    private Long vehicleOf(Long ownerUserId) {
        return registeredVehicleRepository.saveAndFlush(RegisteredVehicleEntity.builder()
                .userId(ownerUserId).vehicleType(VehicleType.CAR)
                .plateNumber(("ENC-PLATE-" + shortUuid()).getBytes(StandardCharsets.UTF_8))
                .plateNumberHash(UUID.randomUUID().toString().replace("-", "")
                        + UUID.randomUUID().toString().replace("-", ""))
                .build()).getId();
    }

    private MvcResult perform(Long actorId, Long scopeId, Long subleaseId, Long applicationId, Op op) throws Exception {
        String url = subleaseUrl(scopeId, subleaseId);
        MockHttpServletRequestBuilder req = switch (op) {
            case UPDATE -> put(url).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of(
                            "title", "更新後タイトル",
                            "pricePerMonth", 12000,
                            "availableFrom", "2030-06-01")));
            case DELETE -> delete(url);
            case APPROVE -> patch(url + "/approve").contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("applicationId", applicationId)));
            case TERMINATE -> patch(url + "/terminate");
        };
        return mockMvc.perform(as(actorId, req)).andReturn();
    }

    /** サブリースの状態（status・title・削除有無）を DB から読む。 */
    private String snapshot(Long subleaseId) {
        em.flush();
        em.clear();
        Object[] row = (Object[]) em.createNativeQuery(
                        "SELECT status, title, deleted_at IS NULL FROM parking_subleases WHERE id = :id")
                .setParameter("id", subleaseId)
                .getSingleResult();
        return row[0] + "|" + row[1] + "|" + row[2];
    }

    private void assertAllowed(Long actorId, Op op) throws Exception {
        Fixture f = openSubleaseIn(scopeAId, memberAId, memberA2Id);
        String before = snapshot(f.subleaseId());

        MvcResult r = perform(actorId, scopeAId, f.subleaseId(), f.applicationId(), op);

        assertThat(r.getResponse().getStatus()).as("%s の応答: %s", op,
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(op.okStatus);
        assertThat(snapshot(f.subleaseId())).as("成功した %s でサブリースが変わること", op).isNotEqualTo(before);
    }

    private void assertForbidden(Long actorId, Op op) throws Exception {
        Fixture f = openSubleaseIn(scopeAId, memberAId, memberA2Id);
        String before = snapshot(f.subleaseId());

        MvcResult r = perform(actorId, scopeAId, f.subleaseId(), f.applicationId(), op);

        assertThat(r.getResponse().getStatus()).as("%s の応答: %s", op,
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(errorOf(r).path("code").asText()).isEqualTo("COMMON_002");
        assertThat(snapshot(f.subleaseId())).as("拒否された %s でサブリースが変わってはならない", op).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════
    // 許可
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("ADMIN は操作できる")
    void ADMINは操作できる(Op op) throws Exception {
        assertAllowed(adminAId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("MANAGE_PARKING ありの DEPUTY_ADMIN は操作できる")
    void 権限ありDEPUTYは操作できる(Op op) throws Exception {
        assertAllowed(deputyWithPermId, op);
    }

    // ═════════════════════════════════════════════════════════════════
    // 拒否
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("MANAGE_PARKING なしの DEPUTY_ADMIN は 403（COMMON_002）・サブリースは変わらない")
    void 権限なしDEPUTYは403(Op op) throws Exception {
        assertForbidden(deputyNoPermId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("MEMBER（提供者本人）は 403（COMMON_002）・サブリースは変わらない")
    void 提供者MEMBERは403(Op op) throws Exception {
        assertForbidden(memberAId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("MEMBER（第三者）は 403（COMMON_002）・サブリースは変わらない")
    void 第三者MEMBERは403(Op op) throws Exception {
        assertForbidden(memberA2Id, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("他テナントの ADMIN（非所属）は 403（COMMON_002）・サブリースは変わらない")
    void 他テナントADMINは403(Op op) throws Exception {
        assertForbidden(adminBId, op);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("権限なし DEPUTY_ADMIN には、存在しない ID でも同じ 403 を返す（存在オラクルなし）")
    void 権限なしDEPUTYは不在IDでも同じ403(Op op) throws Exception {
        Fixture f = openSubleaseIn(scopeAId, memberAId, memberA2Id);
        long missing = f.subleaseId() + 900_000L;

        MvcResult existing = perform(deputyNoPermId, scopeAId, f.subleaseId(), f.applicationId(), op);
        MvcResult absent = perform(deputyNoPermId, scopeAId, missing, f.applicationId(), op);

        assertThat(absent.getResponse().getStatus()).as("%s の応答: %s", op,
                absent.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(errorOf(absent)).isEqualTo(errorOf(existing));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("自スコープ URL で他スコープのサブリースを引くと 404（PARKING_025）・サブリースは変わらない")
    void 他スコープのサブリースは404(Op op) throws Exception {
        Fixture inB = openSubleaseIn(scopeBId, adminBId, adminBId);
        String before = snapshot(inB.subleaseId());

        MvcResult r = perform(adminAId, scopeAId, inB.subleaseId(), inB.applicationId(), op);

        assertThat(r.getResponse().getStatus()).isEqualTo(404);
        assertThat(errorOf(r).path("code").asText()).isEqualTo("PARKING_025");
        assertThat(snapshot(inB.subleaseId())).isEqualTo(before);
    }
}
