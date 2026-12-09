package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.parking.entity.ParkingAssignmentEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseEntity;
import com.mannschaft.app.parking.entity.ParkingSubleasePaymentEntity;
import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import com.mannschaft.app.parking.repository.ParkingAssignmentRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.ParkingSubleaseApplicationRepository;
import com.mannschaft.app.parking.repository.ParkingSubleasePaymentRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261202-0040 試練: サブリース決済履歴 {@code GET /parking/subleases/{id}/payments} の認可契約
 * （TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} の payments EP（認可は「サブリースの提供者 or 借り手 or ADMIN」）。
 * 決済明細（金額・手数料・受取額・支払者／受取者）は当事者の金銭情報であり、所属と区画だけで返してはならない。
 * 実 Security フィルタ鎖・実 Controller・実 AccessControlService・実 MySQL を通す。</p>
 *
 * <ul>
 *   <li>AC1: 提供者・借り手・ADMIN は 200。明細と件数は対象サブリースの分だけ。</li>
 *   <li>AC2: 第三者 MEMBER・SUPPORTER・選ばれなかった申込者・DEPUTY_ADMIN（MANAGE_PARKING の有無を問わない。
 *       設計書は ADMIN だけを挙げ、DEPUTY_ADMIN（MANAGE_PARKING）を併記する他 EP と書き分けている）は
 *       403 {@code COMMON_002}。本文に明細も件数（meta）も含めない。</li>
 *   <li>AC3: 他テナント（非所属者・他スコープの ADMIN・非所属 SYSTEM_ADMIN）は入口で 403 {@code COMMON_002}。</li>
 *   <li>AC4: 不在 ID と他スコープのサブリース ID は、ADMIN にも提供者にも同一の 404 {@code PARKING_025}。</li>
 * </ul>
 */
@Transactional
abstract class AbstractParkingSubleasePaymentsAccessContractIT extends AbstractMySqlIntegrationTest {

    protected static final String MANAGE_PARKING = "MANAGE_PARKING";

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected UserRepository userRepository;

    @Autowired
    protected ParkingSpaceRepository parkingSpaceRepository;

    @Autowired
    protected RegisteredVehicleRepository registeredVehicleRepository;

    @Autowired
    protected ParkingAssignmentRepository parkingAssignmentRepository;

    @Autowired
    protected ParkingSubleaseRepository parkingSubleaseRepository;

    @Autowired
    protected ParkingSubleaseApplicationRepository parkingSubleaseApplicationRepository;

    @Autowired
    protected ParkingSubleasePaymentRepository parkingSubleasePaymentRepository;

    @PersistenceContext
    protected EntityManager em;

    protected Long scopeAId;
    protected Long scopeBId;

    protected Long adminAId;
    protected Long adminBId;
    protected Long providerId;
    protected Long borrowerId;
    /** 申し込んだが選ばれなかった（REJECTED）申込者。 */
    protected Long rejectedApplicantId;
    protected Long thirdMemberId;
    protected Long supporterAId;
    protected Long deputyNoPermId;
    protected Long deputyWithPermId;
    protected Long outsiderId;
    protected Long systemAdminId;
    /** スコープ B の提供者（A のサブリースの当事者ではない）。 */
    protected Long providerBId;

    /** A のサブリース（MATCHED・STRIPE・決済 2 件）。 */
    protected Long subleaseAId;
    /** A の別サブリース（提供者は第三者 MEMBER・決済 3 件。A の件数に混ざってはならない）。 */
    protected Long subleaseA2Id;
    /** B のサブリース（決済 1 件）。 */
    protected Long subleaseBId;

    protected abstract String scopeType();

    protected abstract Long insertScope(String name);

    protected abstract String urlSegment();

    protected abstract String emailPrefix();

    protected final String paymentsUrl(Long scopeId, Long subleaseId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking/subleases/" + subleaseId + "/payments";
    }

    @BeforeEach
    void setUpSubleasePaymentsFixture() {
        seedManageParkingPermission();

        scopeAId = insertScope("PKSLP-" + scopeType() + "-A-" + shortUuid());
        scopeBId = insertScope("PKSLP-" + scopeType() + "-B-" + shortUuid());

        adminAId = insertUser(emailPrefix() + "-admin-a");
        adminBId = insertUser(emailPrefix() + "-admin-b");
        providerId = insertUser(emailPrefix() + "-provider");
        borrowerId = insertUser(emailPrefix() + "-borrower");
        rejectedApplicantId = insertUser(emailPrefix() + "-rejected");
        thirdMemberId = insertUser(emailPrefix() + "-third");
        supporterAId = insertUser(emailPrefix() + "-supporter");
        deputyNoPermId = insertUser(emailPrefix() + "-deputy-noperm");
        deputyWithPermId = insertUser(emailPrefix() + "-deputy-perm");
        outsiderId = insertUser(emailPrefix() + "-outsider");
        systemAdminId = insertUser(emailPrefix() + "-sysadmin");
        providerBId = insertUser(emailPrefix() + "-provider-b");

        makeAdmin(adminAId, scopeAId);
        makeAdmin(adminBId, scopeBId);
        makeMember(providerId, scopeAId);
        makeMember(borrowerId, scopeAId);
        makeMember(rejectedApplicantId, scopeAId);
        makeMember(thirdMemberId, scopeAId);
        MembershipTestHelper.insertMembership(em, supporterAId, membershipScopeType(), scopeAId, RoleKind.SUPPORTER);
        makeDeputy(deputyNoPermId, scopeAId);
        makeDeputy(deputyWithPermId, scopeAId);
        grantManageParkingToDeputy(deputyWithPermId, scopeAId);
        makeMember(providerBId, scopeBId);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);

        Long spaceA1 = insertParkingSpace(scopeAId, "SLA-01");
        Long spaceA2 = insertParkingSpace(scopeAId, "SLA-02");
        Long spaceB1 = insertParkingSpace(scopeBId, "SLB-01");

        // A: 提供者 → 借り手で成立（決済 2 件）。選ばれなかった申込者は REJECTED。
        subleaseAId = insertSublease(spaceA1, providerId);
        Long borrowerAppId = insertApplication(subleaseAId, borrowerId, SubleaseApplicationStatus.APPROVED);
        insertApplication(subleaseAId, rejectedApplicantId, SubleaseApplicationStatus.REJECTED);
        matchSublease(subleaseAId, borrowerAppId);
        insertPayment(subleaseAId, borrowerId, providerId, "2026-05");
        insertPayment(subleaseAId, borrowerId, providerId, "2026-06");

        // A の別サブリース（第三者 MEMBER が提供者）: 決済 3 件
        subleaseA2Id = insertSublease(spaceA2, thirdMemberId);
        insertPayment(subleaseA2Id, supporterAId, thirdMemberId, "2026-05");
        insertPayment(subleaseA2Id, supporterAId, thirdMemberId, "2026-06");
        insertPayment(subleaseA2Id, supporterAId, thirdMemberId, "2026-07");

        // B のサブリース: 決済 1 件
        subleaseBId = insertSublease(spaceB1, providerBId);
        insertPayment(subleaseBId, adminBId, providerBId, "2026-05");

        em.flush();
        em.clear();
    }

    // ═════════════ AC1: 当事者・ADMIN は 200 ═════════════

    @Test
    @DisplayName("AC1: 提供者は 200（自分のサブリースの決済 2 件だけ・件数も 2）")
    void AC1_提供者は200() throws Exception {
        assertOwnPayments(providerId);
    }

    @Test
    @DisplayName("AC1: 借り手は 200（成立した申込の申込者）")
    void AC1_借り手は200() throws Exception {
        assertOwnPayments(borrowerId);
    }

    @Test
    @DisplayName("AC1: ADMIN は 200")
    void AC1_ADMINは200() throws Exception {
        assertOwnPayments(adminAId);
    }

    // ═════════════ AC2: 所属する第三者は 403（明細も件数も返さない） ═════════════

    @Test
    @DisplayName("AC2: 第三者 MEMBER は 403（別サブリースの提供者であっても）")
    void AC2_第三者MEMBERは403() throws Exception {
        assertForbiddenWithoutLeak(thirdMemberId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC2: SUPPORTER は 403")
    void AC2_SUPPORTERは403() throws Exception {
        assertForbiddenWithoutLeak(supporterAId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC2: 選ばれなかった申込者は 403（借り手ではない）")
    void AC2_選ばれなかった申込者は403() throws Exception {
        assertForbiddenWithoutLeak(rejectedApplicantId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC2: MANAGE_PARKING の無い DEPUTY_ADMIN は 403")
    void AC2_権限なしDEPUTYは403() throws Exception {
        assertForbiddenWithoutLeak(deputyNoPermId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC2: MANAGE_PARKING を持つ DEPUTY_ADMIN も 403（設計書の許可主体は提供者・借り手・ADMIN のみ）")
    void AC2_権限ありDEPUTYも403() throws Exception {
        assertForbiddenWithoutLeak(deputyWithPermId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC2: 借り手でも、成立していない別サブリースの決済は 403（当事者性はサブリース単位）")
    void AC2_当事者性はサブリース単位() throws Exception {
        assertForbiddenWithoutLeak(borrowerId, scopeAId, subleaseA2Id);
        assertForbiddenWithoutLeak(providerId, scopeAId, subleaseA2Id);
    }

    // ═════════════ AC3: 他テナントは入口で 403 ═════════════

    @Test
    @DisplayName("AC3: 非所属者は 403")
    void AC3_非所属者は403() throws Exception {
        assertForbiddenWithoutLeak(outsiderId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC3: 他スコープの ADMIN は 403")
    void AC3_他スコープADMINは403() throws Exception {
        assertForbiddenWithoutLeak(adminBId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC3: 非所属 SYSTEM_ADMIN は 403")
    void AC3_非所属SYSTEM_ADMINは403() throws Exception {
        assertForbiddenWithoutLeak(systemAdminId, scopeAId, subleaseAId);
    }

    @Test
    @DisplayName("AC3: 他スコープの提供者は、自分のスコープの URL で A のサブリースを指しても不在と同じ 404")
    void AC3_他スコープURLでAのIDは不在と同じ404() throws Exception {
        JsonNode cross = assertNotFound(adminBId, scopeBId, subleaseAId);
        JsonNode absent = assertNotFound(adminBId, scopeBId, absentSubleaseId());
        assertThat(cross.path("error")).isEqualTo(absent.path("error"));
        // B 自身のサブリースは B の ADMIN に見える（B 側の基準線）
        MvcResult r = call(adminBId, paymentsUrl(scopeBId, subleaseBId));
        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(200);
    }

    // ═════════════ AC4: 不在 ID と他スコープ ID は同一の 404 ═════════════

    @Test
    @DisplayName("AC4: ADMIN・提供者・第三者 MEMBER のいずれでも、不在 ID と他スコープの ID は同一の 404 PARKING_025")
    void AC4_不在IDと他スコープIDは同一の404() throws Exception {
        for (Long userId : List.of(adminAId, providerId, thirdMemberId)) {
            JsonNode absent = assertNotFound(userId, scopeAId, absentSubleaseId());
            JsonNode cross = assertNotFound(userId, scopeAId, subleaseBId);
            assertThat(cross.path("error")).as("userId=%s", userId).isEqualTo(absent.path("error"));
            assertThat(absent.path("error").path("code").asText()).isEqualTo("PARKING_025");
        }
    }

    // ═════════════ ヘルパー ═════════════

    private void assertOwnPayments(Long userId) throws Exception {
        MvcResult r = call(userId, paymentsUrl(scopeAId, subleaseAId));
        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(r.getResponse().getContentAsString());
        JsonNode data = body.path("data");
        assertThat(data.isArray()).isTrue();
        assertThat(data).hasSize(2);
        List<String> months = new ArrayList<>();
        for (JsonNode p : data) {
            assertThat(p.path("subleaseId").asLong()).isEqualTo(subleaseAId);
            months.add(p.path("billingMonth").asText());
        }
        assertThat(months).containsExactlyInAnyOrder("2026-05", "2026-06");
        assertThat(body.path("meta").path("total").asLong()).as("件数は対象サブリースの分だけ").isEqualTo(2L);
        assertThat(body.path("meta").path("totalPages").asInt()).isEqualTo(1);
    }

    private void assertForbiddenWithoutLeak(Long userId, Long scopeId, Long subleaseId) throws Exception {
        MvcResult r = call(userId, paymentsUrl(scopeId, subleaseId));
        String raw = r.getResponse().getContentAsString();
        assertThat(r.getResponse().getStatus()).as("応答: %s", raw).isEqualTo(403);
        JsonNode body = objectMapper.readTree(raw);
        assertThat(body.path("error").path("code").asText()).isEqualTo("COMMON_002");
        assertThat(body.has("data")).as("明細を返さない: %s", raw).isFalse();
        assertThat(body.has("meta")).as("件数・ページ総数を返さない: %s", raw).isFalse();
        assertThat(raw).doesNotContain("billingMonth").doesNotContain("netAmount");
    }

    private JsonNode assertNotFound(Long userId, Long scopeId, Long subleaseId) throws Exception {
        MvcResult r = call(userId, paymentsUrl(scopeId, subleaseId));
        String raw = r.getResponse().getContentAsString();
        assertThat(r.getResponse().getStatus()).as("応答: %s", raw).isEqualTo(404);
        JsonNode body = objectMapper.readTree(raw);
        assertThat(body.has("meta")).as("件数を返さない: %s", raw).isFalse();
        return body;
    }

    private MvcResult call(Long userId, String url) throws Exception {
        return mockMvc.perform(get(url).with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())))).andReturn();
    }

    private Long absentSubleaseId() {
        Long max = ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) FROM parking_subleases")
                .getSingleResult()).longValue();
        return max + 100_000L;
    }

    protected final ScopeType membershipScopeType() {
        return ScopeType.valueOf(scopeType());
    }

    protected static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    protected void makeAdmin(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
        insertScopedUserRole(userId, "ADMIN", scopeId);
    }

    protected void makeDeputy(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
        insertScopedUserRole(userId, "DEPUTY_ADMIN", scopeId);
    }

    protected void makeMember(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
    }

    private void insertScopedUserRole(Long userId, String roleName, Long scopeId) {
        boolean team = "TEAM".equals(scopeType());
        MembershipTestHelper.insertUserRole(em, userId, roleName, team ? scopeId : null, team ? null : scopeId);
    }

    /** MANAGE_PARKING を権限カタログへ登録し ADMIN へ is_default=1 で自動付与する（本番 V268 の写し）。 */
    private void seedManageParkingPermission() {
        for (String role : List.of("ADMIN", "DEPUTY_ADMIN")) {
            RoleSeedSupport.ensureCanonical(em, role);
        }
        em.createNativeQuery(
                        "INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                                + "SELECT :name, '駐車場管理', 'TEAM', NOW(), NOW() FROM DUAL "
                                + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :name)")
                .setParameter("name", MANAGE_PARKING)
                .executeUpdate();
        em.createNativeQuery(
                        "INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                                + "SELECT r.id, p.id, 1, NOW() FROM roles r CROSS JOIN permissions p "
                                + "WHERE r.name = 'ADMIN' AND p.name = :name "
                                + "AND NOT EXISTS (SELECT 1 FROM role_permissions rp "
                                + "WHERE rp.role_id = r.id AND rp.permission_id = p.id)")
                .setParameter("name", MANAGE_PARKING)
                .executeUpdate();
    }

    private void grantManageParkingToDeputy(Long userId, Long scopeId) {
        if ("TEAM".equals(scopeType())) {
            MembershipTestHelper.grantTeamDeputyPermission(em, userId, scopeId, MANAGE_PARKING);
        } else {
            MembershipTestHelper.grantOrganizationDeputyPermission(em, userId, scopeId, MANAGE_PARKING);
        }
    }

    protected Long insertUser(String localPart) {
        return userRepository.saveAndFlush(UserEntity.builder()
                .email(localPart + "-" + shortUuid() + "@example.com")
                .lastName("PKSlp").firstName("テスト").displayName("PKサブリース決済テスト")
                .isSearchable(false).status(UserEntity.UserStatus.ACTIVE)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private Long insertParkingSpace(Long scopeId, String spaceNumber) {
        return parkingSpaceRepository.saveAndFlush(ParkingSpaceEntity.builder()
                .scopeType(scopeType()).scopeId(scopeId).spaceNumber(spaceNumber)
                .spaceType(SpaceType.INDOOR).status(SpaceStatus.OCCUPIED)
                .applicationStatus(ApplicationStatus.ACCEPTING)
                .createdBy(adminAId).build()).getId();
    }

    private Long insertVehicle(Long ownerUserId) {
        return registeredVehicleRepository.saveAndFlush(RegisteredVehicleEntity.builder()
                .userId(ownerUserId).vehicleType(VehicleType.CAR)
                .plateNumber(("ENC-PLATE-" + shortUuid()).getBytes(StandardCharsets.UTF_8))
                .plateNumberHash(UUID.randomUUID().toString().replace("-", "")
                        + UUID.randomUUID().toString().replace("-", ""))
                .build()).getId();
    }

    private Long insertSublease(Long spaceId, Long offeredBy) {
        Long assignmentId = parkingAssignmentRepository.saveAndFlush(ParkingAssignmentEntity.builder()
                .spaceId(spaceId).vehicleId(insertVehicle(offeredBy)).userId(offeredBy)
                .assignedBy(adminAId).build()).getId();
        return parkingSubleaseRepository.saveAndFlush(ParkingSubleaseEntity.builder()
                .spaceId(spaceId).assignmentId(assignmentId).offeredBy(offeredBy)
                .title("PKSLP-" + shortUuid()).pricePerMonth(new BigDecimal("10000"))
                .paymentMethod(PaymentMethod.STRIPE).availableFrom(LocalDate.now())
                .build()).getId();
    }

    private Long insertApplication(Long subleaseId, Long userId, SubleaseApplicationStatus status) {
        return parkingSubleaseApplicationRepository.saveAndFlush(ParkingSubleaseApplicationEntity.builder()
                .subleaseId(subleaseId).userId(userId).vehicleId(insertVehicle(userId))
                .status(status).build()).getId();
    }

    private void matchSublease(Long subleaseId, Long applicationId) {
        ParkingSubleaseEntity sublease = parkingSubleaseRepository.findById(subleaseId).orElseThrow();
        sublease.match(applicationId);
        parkingSubleaseRepository.saveAndFlush(sublease);
    }

    private void insertPayment(Long subleaseId, Long payerUserId, Long payeeUserId, String billingMonth) {
        parkingSubleasePaymentRepository.saveAndFlush(ParkingSubleasePaymentEntity.builder()
                .subleaseId(subleaseId).payerUserId(payerUserId).payeeUserId(payeeUserId)
                .amount(new BigDecimal("10000")).stripeFee(new BigDecimal("400"))
                .platformFee(new BigDecimal("500")).platformFeeRate(new BigDecimal("0.0500"))
                .netAmount(new BigDecimal("9100")).billingMonth(billingMonth)
                .status(SubleasePaymentStatus.SUCCEEDED).build());
    }
}
