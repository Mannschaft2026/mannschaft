package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import com.mannschaft.app.parking.repository.ParkingAssignmentRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.ParkingSubleaseRepository;
import com.mannschaft.app.parking.repository.RegisteredVehicleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261124-2329 試練: 駐車場サブリース申込の車両所有検証の API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} サブリース申込 EP。マスター裁定: 他人・不存在・削除済みの
 * vehicleId は 404（PARKING_002）に統一。代理入力はこの戦役の範囲外（別戦役で設計する）。</p>
 *
 * <p>基底 {@link AbstractMySqlIntegrationTest} の MOCK 設定（addFilters=true）をそのまま使い、実 Security フィルタ鎖・
 * 実 Controller・実 AccessControlService・実 MySQL を通す。JUnit の {@code @EnabledIf} は継承されないため派生で再宣言する。</p>
 */
@Transactional
abstract class AbstractParkingSubleaseVehicleOwnershipContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @PersistenceContext
    protected EntityManager em;

    // 初期データは ParkingSubleaseTestFixture のエンティティを Repository で保存して作る（手書きの INSERT を使わない）
    @Autowired
    protected UserRepository userRepository;

    @Autowired
    protected OrganizationRepository organizationRepository;

    @Autowired
    protected RegisteredVehicleRepository registeredVehicleRepository;

    @Autowired
    protected ParkingSpaceRepository parkingSpaceRepository;

    @Autowired
    protected ParkingAssignmentRepository parkingAssignmentRepository;

    @Autowired
    protected ParkingSubleaseRepository parkingSubleaseRepository;

    protected Long scopeAId;
    protected Long scopeBId;
    protected Long adminAId;
    protected Long adminBId;
    protected Long memberAId;
    protected Long memberA2Id;
    protected Long outsiderId;
    protected Long spaceA1Id;
    protected Long spaceB1Id;

    protected abstract String scopeType();

    protected abstract Long insertScope(String name);

    protected abstract String urlSegment();

    protected abstract String emailPrefix();

    protected final ScopeType membershipScopeType() {
        return ScopeType.valueOf(scopeType());
    }

    protected final String parkingBase(Long scopeId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking";
    }

    @BeforeEach
    void setUpSubleaseFixture() {
        RoleSeedSupport.ensureCanonical(em, "ADMIN");

        scopeAId = insertScope("PKSL-" + scopeType() + "-A-" + shortUuid());
        scopeBId = insertScope("PKSL-" + scopeType() + "-B-" + shortUuid());

        adminAId = insertUser(emailPrefix() + "-admin-a");
        adminBId = insertUser(emailPrefix() + "-admin-b");
        memberAId = insertUser(emailPrefix() + "-member-a");
        memberA2Id = insertUser(emailPrefix() + "-member-a2");
        outsiderId = insertUser(emailPrefix() + "-outsider");

        makeAdmin(adminAId, scopeAId);
        makeAdmin(adminBId, scopeBId);
        makeMember(memberAId, scopeAId);
        makeMember(memberA2Id, scopeAId);

        spaceA1Id = insertParkingSpace(scopeAId, "SL-A-01");
        spaceB1Id = insertParkingSpace(scopeBId, "SL-B-01");

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC1: 他人・不存在・削除済みの車両は 404（PARKING_002）で区別不能
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1: 他人・存在しない・削除済みの vehicleId は status・code・message が完全一致の 404（PARKING_002）・申込は残らない")
    void AC1_他人不存在削除済みの車両は404で区別不能() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long othersVehicle = insertVehicle(memberA2Id);
        Long deletedVehicle = insertVehicle(memberAId);
        long missingVehicle = deletedVehicle + 900_000L;
        RegisteredVehicleEntity deletedEntity = registeredVehicleRepository.findById(deletedVehicle).orElseThrow();
        deletedEntity.softDelete();
        registeredVehicleRepository.saveAndFlush(deletedEntity);

        MvcResult others = applySublease(memberAId, subleaseId, othersVehicle);
        MvcResult missing = applySublease(memberAId, subleaseId, missingVehicle);
        MvcResult deleted = applySublease(memberAId, subleaseId, deletedVehicle);

        for (MvcResult r : List.of(others, missing, deleted)) {
            assertThat(r.getResponse().getStatus()).isEqualTo(404);
            assertThat(errorCode(r)).isEqualTo("PARKING_002");
        }
        JsonNode e1 = objectMapper.readTree(others.getResponse().getContentAsString()).path("error");
        JsonNode e2 = objectMapper.readTree(missing.getResponse().getContentAsString()).path("error");
        JsonNode e3 = objectMapper.readTree(deleted.getResponse().getContentAsString()).path("error");
        assertThat(e1.path("message").asText()).isNotBlank().isEqualTo(e2.path("message").asText())
                .isEqualTo(e3.path("message").asText());
        assertThat(e1).as("エラー本文全体が一致（存在オラクル封じ）").isEqualTo(e2).isEqualTo(e3);
        assertThat(countSubleaseApplications()).as("404 のとき申込行は作られない").isZero();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC2: 本人の車両なら 201・申込者は本人
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2: 本人の車両なら 201・申込者は本人")
    void AC2_本人の車両なら201() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long ownVehicle = insertVehicle(memberAId);
        em.flush();

        MvcResult r = applySublease(memberAId, subleaseId, ownVehicle);

        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(201);
        JsonNode data = objectMapper.readTree(r.getResponse().getContentAsString()).path("data");
        assertThat(data.path("userId").asLong()).isEqualTo(memberAId);
        assertThat(data.path("vehicleId").asLong()).isEqualTo(ownVehicle);
        assertThat(countSubleaseApplicationsOf(memberAId)).isEqualTo(1L);
    }

    // ═════════════════════════════════════════════════════════════════
    // AC4: 入力検証・別スコープ・非所属
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC4: vehicleId 欠落は 400・申込は作られない")
    void AC4_vehicleId欠落は400() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        em.flush();

        MvcResult r = mockMvc.perform(as(memberAId, post(parkingBase(scopeAId) + "/subleases/" + subleaseId + "/apply")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))).andReturn();

        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(400);
        assertThat(countSubleaseApplications()).isZero();
    }

    @Test
    @DisplayName("AC4: 別スコープの募集 ID は存在しない募集 ID と同じ 404（本人の車両でも）・申込は作られない")
    void AC4_別スコープの募集は不存在と同じ404() throws Exception {
        Long inB = insertOpenSublease(spaceB1Id, adminBId);
        Long ownVehicle = insertVehicle(memberAId);
        em.flush();

        MvcResult cross = applySublease(memberAId, inB, ownVehicle);
        MvcResult missing = applySublease(memberAId, inB + 900_000L, ownVehicle);

        assertThat(cross.getResponse().getStatus()).isEqualTo(404);
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
        assertThat(objectMapper.readTree(cross.getResponse().getContentAsString()).path("error"))
                .isEqualTo(objectMapper.readTree(missing.getResponse().getContentAsString()).path("error"));
        assertThat(countSubleaseApplications()).isZero();
    }

    @Test
    @DisplayName("AC4: 非所属（他スコープの ADMIN・無関係ユーザー）は 403・申込は作られない")
    void AC4_非所属は403() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long outsiderVehicle = insertVehicle(outsiderId);
        Long adminBVehicle = insertVehicle(adminBId);
        em.flush();

        assertThat(applySublease(outsiderId, subleaseId, outsiderVehicle).getResponse().getStatus()).isEqualTo(403);
        assertThat(applySublease(adminBId, subleaseId, adminBVehicle).getResponse().getStatus()).isEqualTo(403);
        assertThat(countSubleaseApplications()).isZero();
    }

    @Test
    @DisplayName("AC4: 非所属が他人・存在しない・削除済みの車両を指定しても所属確認が先で 403（404 にならない）・申込は作られない")
    void AC4_非所属は所有条件を満たさない車両でも403() throws Exception {
        Long subleaseId = insertOpenSublease(spaceA1Id, memberA2Id);
        Long othersVehicle = insertVehicle(memberAId);
        Long deletedOwnVehicle = insertVehicle(outsiderId);
        long missingVehicle = deletedOwnVehicle + 900_000L;
        RegisteredVehicleEntity deleted = registeredVehicleRepository.findById(deletedOwnVehicle).orElseThrow();
        deleted.softDelete();
        registeredVehicleRepository.saveAndFlush(deleted);

        for (Long user : List.of(outsiderId, adminBId)) {
            for (Long vehicle : List.of(othersVehicle, missingVehicle, deletedOwnVehicle)) {
                MvcResult r = applySublease(user, subleaseId, vehicle);
                assertThat(r.getResponse().getStatus())
                        .as("user=%s vehicle=%s 応答: %s", user, vehicle, r.getResponse().getContentAsString())
                        .isEqualTo(403);
                assertThat(errorCode(r)).isNotEqualTo("PARKING_002");
            }
        }
        assertThat(countSubleaseApplications()).isZero();
    }

    // ═════════════════════════════════════════════════════════════════
    // HTTP ヘルパー
    // ═════════════════════════════════════════════════════════════════

    protected MockHttpServletRequestBuilder as(Long userId, MockHttpServletRequestBuilder builder) {
        return builder.with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())));
    }

    private MvcResult applySublease(Long userId, Long subleaseId, Long vehicleId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vehicleId", vehicleId);
        return mockMvc.perform(as(userId, post(parkingBase(scopeAId) + "/subleases/" + subleaseId + "/apply")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)))).andReturn();
    }

    protected String errorCode(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString()).path("error").path("code").asText();
    }

    // ═════════════════════════════════════════════════════════════════
    // DB fixture ヘルパー
    // ═════════════════════════════════════════════════════════════════

    protected static String shortUuid() {
        return ParkingSubleaseTestFixture.shortUuid();
    }

    protected void makeAdmin(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
        boolean team = "TEAM".equals(scopeType());
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", team ? scopeId : null, team ? null : scopeId);
    }

    protected void makeMember(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
    }

    protected Long insertUser(String localPart) {
        return userRepository.saveAndFlush(ParkingSubleaseTestFixture.user(localPart)).getId();
    }

    protected Long insertParkingSpace(Long scopeId, String spaceNumber) {
        Long createdBy = adminAId != null ? adminAId : adminBId;
        return parkingSpaceRepository.saveAndFlush(
                ParkingSubleaseTestFixture.space(scopeType(), scopeId, spaceNumber, createdBy)).getId();
    }

    protected Long insertVehicle(Long ownerUserId) {
        return registeredVehicleRepository.saveAndFlush(ParkingSubleaseTestFixture.vehicle(ownerUserId)).getId();
    }

    /** 区画の割当と、その割当による OPEN のサブリース募集を作る。 */
    protected Long insertOpenSublease(Long spaceId, Long offeredBy) {
        Long assignmentId = parkingAssignmentRepository.saveAndFlush(
                ParkingSubleaseTestFixture.assignment(spaceId, offeredBy, adminAId)).getId();
        return parkingSubleaseRepository.saveAndFlush(
                ParkingSubleaseTestFixture.openSublease(spaceId, assignmentId, offeredBy)).getId();
    }

    protected Long insertOrganization(String name) {
        return organizationRepository.saveAndFlush(ParkingSubleaseTestFixture.organization(name)).getId();
    }

    protected long countSubleaseApplications() {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM parking_sublease_applications")
                .getSingleResult()).longValue();
    }

    protected long countSubleaseApplicationsOf(Long userId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM parking_sublease_applications WHERE user_id = :uid")
                .setParameter("uid", userId).getSingleResult()).longValue();
    }
}
