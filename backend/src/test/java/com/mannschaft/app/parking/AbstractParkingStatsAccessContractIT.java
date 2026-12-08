package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.parking.entity.ParkingApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import com.mannschaft.app.parking.repository.ParkingApplicationRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.RegisteredVehicleRepository;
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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-2330 試練: 駐車場統計 GET /parking/stats の認可契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} の stats EP（認可は ADMIN / DEPUTY_ADMIN（MANAGE_PARKING））。
 * 統計は pendingApplications 等で他人の申請件数を含むため、MEMBER に見せてはならない。
 * 実 Security フィルタ鎖・実 Controller・実 AccessControlService・実 MySQL を通す
 * （{@link AbstractParkingApplicationVisibilityContractIT} と同じ試練規約）。</p>
 *
 * <p>AC1: ADMIN と MANAGE_PARKING 持ち DEPUTY_ADMIN は 200。
 * AC2: 権限なし DEPUTY_ADMIN・MEMBER・SUPPORTER・非所属者・非所属 SYSTEM_ADMIN・別スコープだけで権限を持つ者は 403。
 * AC3: 許可時の集計は対象スコープだけ・該当なしは 0。</p>
 */
@Transactional
abstract class AbstractParkingStatsAccessContractIT extends AbstractMySqlIntegrationTest {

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
    protected ParkingApplicationRepository parkingApplicationRepository;

    @PersistenceContext
    protected EntityManager em;

    protected Long scopeAId;
    protected Long scopeBId;
    /** 区画も申請も無いスコープ（AC3: 該当なしは 0）。 */
    protected Long scopeEmptyId;

    protected Long adminAId;
    protected Long adminBId;
    protected Long adminEmptyId;
    protected Long memberAId;
    protected Long supporterAId;
    protected Long deputyNoPermId;
    protected Long deputyWithPermId;
    /** スコープ B でだけ MANAGE_PARKING を持つ DEPUTY_ADMIN（A には所属しない）。 */
    protected Long deputyBOnlyId;
    /** A・B の両方で DEPUTY_ADMIN だが、MANAGE_PARKING は B でだけ持つ（権限の越境検証用）。 */
    protected Long deputyBothId;
    protected Long outsiderId;
    protected Long systemAdminId;

    protected Long spaceA1Id;
    protected Long spaceA2Id;
    protected Long spaceB1Id;

    protected abstract String scopeType();

    protected abstract Long insertScope(String name);

    protected abstract String urlSegment();

    protected abstract String emailPrefix();

    protected final String statsUrl(Long scopeId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking/stats";
    }

    @BeforeEach
    void setUpStatsFixture() {
        seedManageParkingPermission();

        scopeAId = insertScope("PKSTAT-" + scopeType() + "-A-" + shortUuid());
        scopeBId = insertScope("PKSTAT-" + scopeType() + "-B-" + shortUuid());
        scopeEmptyId = insertScope("PKSTAT-" + scopeType() + "-E-" + shortUuid());

        adminAId = insertUser(emailPrefix() + "-admin-a");
        adminBId = insertUser(emailPrefix() + "-admin-b");
        adminEmptyId = insertUser(emailPrefix() + "-admin-e");
        memberAId = insertUser(emailPrefix() + "-member-a");
        supporterAId = insertUser(emailPrefix() + "-supporter-a");
        deputyNoPermId = insertUser(emailPrefix() + "-deputy-noperm");
        deputyWithPermId = insertUser(emailPrefix() + "-deputy-perm");
        deputyBOnlyId = insertUser(emailPrefix() + "-deputy-b");
        deputyBothId = insertUser(emailPrefix() + "-deputy-both");
        outsiderId = insertUser(emailPrefix() + "-outsider");
        systemAdminId = insertUser(emailPrefix() + "-sysadmin");

        makeAdmin(adminAId, scopeAId);
        makeAdmin(adminBId, scopeBId);
        makeAdmin(adminEmptyId, scopeEmptyId);
        makeMember(memberAId, scopeAId);
        MembershipTestHelper.insertMembership(em, supporterAId, membershipScopeType(), scopeAId, RoleKind.SUPPORTER);
        makeDeputy(deputyNoPermId, scopeAId);
        makeDeputy(deputyWithPermId, scopeAId);
        grantManageParkingToDeputy(deputyWithPermId, scopeAId);
        makeDeputy(deputyBOnlyId, scopeBId);
        grantManageParkingToDeputy(deputyBOnlyId, scopeBId);
        makeDeputy(deputyBothId, scopeAId);
        makeDeputy(deputyBothId, scopeBId);
        grantManageParkingToDeputy(deputyBothId, scopeBId);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);

        spaceA1Id = insertParkingSpace(scopeAId, "SA-01");
        spaceA2Id = insertParkingSpace(scopeAId, "SA-02");
        spaceB1Id = insertParkingSpace(scopeBId, "SB-01");

        // A: PENDING 2 件 + APPROVED 1 件 / B: PENDING 3 件（A の集計に混ざってはならない）
        insertApplication(spaceA1Id, memberAId, "PENDING");
        insertApplication(spaceA2Id, supporterAId, "PENDING");
        insertApplication(spaceA2Id, memberAId, "APPROVED");
        insertApplication(spaceB1Id, adminBId, "PENDING");
        insertApplication(spaceB1Id, deputyBOnlyId, "PENDING");
        insertApplication(spaceB1Id, adminBId, "PENDING");

        em.flush();
        em.clear();
    }

    // ═════════════ AC1: 許可 ═════════════

    @Test
    @DisplayName("AC1: ADMIN は 200")
    void AC1_ADMINは200() throws Exception {
        assertThat(status(adminAId, scopeAId)).isEqualTo(200);
    }

    @Test
    @DisplayName("AC1: MANAGE_PARKING を持つ DEPUTY_ADMIN は 200")
    void AC1_権限ありDEPUTYは200() throws Exception {
        assertThat(status(deputyWithPermId, scopeAId)).isEqualTo(200);
    }

    // ═════════════ AC2: 拒否 ═════════════

    @Test
    @DisplayName("AC2: MANAGE_PARKING の無い DEPUTY_ADMIN は 403（COMMON_002）")
    void AC2_権限なしDEPUTYは403() throws Exception {
        assertForbidden(deputyNoPermId, scopeAId);
    }

    @Test
    @DisplayName("AC2: MEMBER は 403（他人の申請件数を見せない）")
    void AC2_MEMBERは403() throws Exception {
        assertForbidden(memberAId, scopeAId);
    }

    @Test
    @DisplayName("AC2: SUPPORTER は 403")
    void AC2_SUPPORTERは403() throws Exception {
        assertForbidden(supporterAId, scopeAId);
    }

    @Test
    @DisplayName("AC2: 非所属者は 403")
    void AC2_非所属者は403() throws Exception {
        assertForbidden(outsiderId, scopeAId);
    }

    @Test
    @DisplayName("AC2: 非所属 SYSTEM_ADMIN は 403")
    void AC2_非所属SYSTEM_ADMINは403() throws Exception {
        assertForbidden(systemAdminId, scopeAId);
    }

    @Test
    @DisplayName("AC2: 別スコープの ADMIN は 403")
    void AC2_別スコープADMINは403() throws Exception {
        assertForbidden(adminBId, scopeAId);
    }

    @Test
    @DisplayName("AC2: 別スコープでだけ MANAGE_PARKING を持つ DEPUTY_ADMIN は 403")
    void AC2_別スコープだけ権限ありDEPUTYは403() throws Exception {
        assertForbidden(deputyBOnlyId, scopeAId);
    }

    @Test
    @DisplayName("AC2: A・B 両方の DEPUTY_ADMIN で MANAGE_PARKING が B だけなら、A は 403・B は 200（権限が越境しない）")
    void AC2_両スコープDEPUTYで権限はBだけならAは403_Bは200() throws Exception {
        assertForbidden(deputyBothId, scopeAId);
        assertThat(status(deputyBothId, scopeBId)).isEqualTo(200);
    }

    // ═════════════ AC3: 集計の範囲 ═════════════

    @Test
    @DisplayName("AC3: 集計は対象スコープだけ（他スコープの区画・申請を数えない）")
    void AC3_集計は対象スコープのみ() throws Exception {
        JsonNode a = getOk(adminAId, scopeAId);
        assertThat(a.path("totalSpaces").asLong()).isEqualTo(2L);
        assertThat(a.path("pendingApplications").asLong()).as("A の PENDING は 2 件（B の 3 件を数えない）").isEqualTo(2L);

        JsonNode b = getOk(adminBId, scopeBId);
        assertThat(b.path("totalSpaces").asLong()).isEqualTo(1L);
        assertThat(b.path("pendingApplications").asLong()).isEqualTo(3L);
    }

    @Test
    @DisplayName("AC3: 該当なしのスコープは 0")
    void AC3_該当なしは0() throws Exception {
        JsonNode e = getOk(adminEmptyId, scopeEmptyId);
        for (String field : List.of("totalSpaces", "vacantSpaces", "occupiedSpaces", "maintenanceSpaces",
                "pendingApplications", "activeListings", "activeSubleases")) {
            assertCount(e, field, 0L);
        }
    }

    @Test
    @DisplayName("AC3: 同じ数値 ID のチームと組織は、種別ごとの件数だけを返す（scopeType で絞る）")
    void AC3_同じIDの別種別スコープを数えない() throws Exception {
        boolean team = "TEAM".equals(scopeType());
        String otherType = team ? "ORGANIZATION" : "TEAM";
        String otherSegment = team ? "organizations" : "teams";
        // 自種別・他種別の両方に、同じ数値 ID のスコープを明示 ID で作る
        Long sameId = insertSameIdScopePair();
        Long ownAdminId = insertUser(emailPrefix() + "-admin-same");
        makeAdmin(ownAdminId, sameId);
        // 自種別側: 区画 2 件・PENDING 2 件
        Long s1 = insertParkingSpace(sameId, "SS-01");
        Long s2 = insertParkingSpace(sameId, "SS-02");
        insertApplication(s1, ownAdminId, "PENDING");
        insertApplication(s2, ownAdminId, "PENDING");
        Long otherAdminId = insertUser(emailPrefix() + "-admin-other");
        MembershipTestHelper.insertMembership(em, otherAdminId, ScopeType.valueOf(otherType), sameId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherAdminId, "ADMIN", team ? null : sameId, team ? sameId : null);
        // 他種別側: 区画 3 件・PENDING 5 件（自種別の 区画 2 件・PENDING 2 件と異なる件数）
        Long o1 = insertParkingSpace(otherType, sameId, "OT-01");
        Long o2 = insertParkingSpace(otherType, sameId, "OT-02");
        Long o3 = insertParkingSpace(otherType, sameId, "OT-03");
        for (Long spaceId : List.of(o1, o1, o2, o3, o3)) {
            insertApplication(spaceId, otherAdminId, "PENDING");
        }
        em.flush();
        em.clear();

        JsonNode own = getOk(ownAdminId, sameId);
        assertCount(own, "totalSpaces", 2L);
        assertCount(own, "pendingApplications", 2L);

        MvcResult r = mockMvc.perform(get("/api/v1/" + otherSegment + "/" + sameId + "/parking/stats")
                .with(authentication(new UsernamePasswordAuthenticationToken(otherAdminId.toString(), null, List.of()))))
                .andReturn();
        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode other = objectMapper.readTree(r.getResponse().getContentAsString()).path("data");
        assertCount(other, "totalSpaces", 3L);
        assertCount(other, "pendingApplications", 5L);
    }

    @Test
    @DisplayName("AC2: 同じ数値 ID のチームと組織で、片方の ADMIN は他方の MEMBER として 403（両方向）")
    void AC2_同じIDの別種別スコープへ権限が越境しない() throws Exception {
        boolean team = "TEAM".equals(scopeType());
        String otherType = team ? "ORGANIZATION" : "TEAM";
        String otherSegment = team ? "organizations" : "teams";
        Long sameId = insertSameIdScopePair();

        // 自種別で ADMIN・他種別で一般メンバー → 他種別の統計は 403
        Long ownAdminOtherMember = insertUser(emailPrefix() + "-own-admin-other-member");
        makeAdmin(ownAdminOtherMember, sameId);
        MembershipTestHelper.insertMembership(em, ownAdminOtherMember, ScopeType.valueOf(otherType), sameId, RoleKind.MEMBER);

        // 他種別で ADMIN・自種別で一般メンバー → 自種別の統計は 403
        Long otherAdminOwnMember = insertUser(emailPrefix() + "-other-admin-own-member");
        makeMember(otherAdminOwnMember, sameId);
        MembershipTestHelper.insertMembership(em, otherAdminOwnMember, ScopeType.valueOf(otherType), sameId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherAdminOwnMember, "ADMIN", team ? null : sameId, team ? sameId : null);
        em.flush();
        em.clear();

        assertThat(status(ownAdminOtherMember, sameId)).as("自種別の ADMIN は自種別で 200").isEqualTo(200);
        assertForbiddenAt(ownAdminOtherMember, "/api/v1/" + otherSegment + "/" + sameId + "/parking/stats");
        assertForbidden(otherAdminOwnMember, sameId);
        assertThat(statusAt(otherAdminOwnMember, "/api/v1/" + otherSegment + "/" + sameId + "/parking/stats"))
                .as("他種別の ADMIN は他種別で 200").isEqualTo(200);
    }

    // ═════════════ ヘルパー ═════════════

    /** 項目が JSON の整数として存在し、値が期待どおりであること（欠落・null を 0 と見なさない）。 */
    private static void assertCount(JsonNode data, String field, long expected) {
        assertThat(data.isObject()).as("data がオブジェクトで返ること").isTrue();
        JsonNode v = data.get(field);
        assertThat(v).as("統計項目 %s が存在すること", field).isNotNull();
        assertThat(v.isIntegralNumber()).as("統計項目 %s が整数であること: %s", field, v).isTrue();
        assertThat(v.asLong()).as(field).isEqualTo(expected);
    }

    private MvcResult call(Long userId, Long scopeId) throws Exception {
        return mockMvc.perform(get(statsUrl(scopeId)).with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())))).andReturn();
    }

    private int statusAt(Long userId, String url) throws Exception {
        return mockMvc.perform(get(url).with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()))))
                .andReturn().getResponse().getStatus();
    }

    private void assertForbiddenAt(Long userId, String url) throws Exception {
        MvcResult r = mockMvc.perform(get(url).with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())))).andReturn();
        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString()).path("error").path("code").asText())
                .isEqualTo("COMMON_002");
    }

    private int status(Long userId, Long scopeId) throws Exception {
        return call(userId, scopeId).getResponse().getStatus();
    }

    private void assertForbidden(Long userId, Long scopeId) throws Exception {
        MvcResult r = call(userId, scopeId);
        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString()).path("error").path("code").asText())
                .isEqualTo("COMMON_002");
    }

    private JsonNode getOk(Long userId, Long scopeId) throws Exception {
        MvcResult r = call(userId, scopeId);
        assertThat(r.getResponse().getStatus()).as("応答: %s", r.getResponse().getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(r.getResponse().getContentAsString()).path("data");
    }

    /**
     * 自種別・他種別（チームと組織）の両方に、同じ数値 ID のスコープを明示 ID で作り、その ID を返す（ID 衝突の検証用）。
     *
     * <p>ID は両表の最大値 + 1 を使う。自種別の採番値をそのまま他種別へ流用すると、同じ JVM の MySQL で
     * 先に走ったクラスがコミットして残した行（例: 組織だけ多く作る IT）と主キーが衝突する（CI で
     * {@code Duplicate entry 'N' for key 'organizations.PRIMARY'}）。テストは同一 JVM 内で逐次実行のため、
     * 同じトランザクション内で取った最大値 + 1 は両表で空いている。</p>
     */
    private Long insertSameIdScopePair() {
        Number max = (Number) em.createNativeQuery(
                        "SELECT GREATEST((SELECT COALESCE(MAX(id), 0) FROM teams), "
                                + "(SELECT COALESCE(MAX(id), 0) FROM organizations))")
                .getSingleResult();
        Long id = max.longValue() + 1;
        insertScopeWithId(true, id);
        insertScopeWithId(false, id);
        return id;
    }

    /** チーム（asTeam=true）または組織のスコープを、指定の数値 ID で作る。 */
    private void insertScopeWithId(boolean asTeam, Long id) {
        String slug = "x-" + shortUuid();
        if (asTeam) {
            em.createNativeQuery("INSERT INTO teams (id, name, visibility, supporter_enabled, version, member_count, "
                            + "slug, created_at, updated_at) "
                            + "VALUES (:id, :name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                    .setParameter("id", id).setParameter("name", "PKSTAT-X-" + slug).setParameter("slug", slug)
                    .executeUpdate();
        } else {
            em.createNativeQuery("INSERT INTO organizations (id, name, org_type, visibility, hierarchy_visibility, "
                            + "supporter_enabled, version, slug, created_at, updated_at) "
                            + "VALUES (:id, :name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                    .setParameter("id", id).setParameter("name", "PKSTAT-X-" + slug).setParameter("slug", slug)
                    .executeUpdate();
        }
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

    /**
     * {@code MANAGE_PARKING} を権限カタログへ登録し ADMIN へ is_default=1 で自動付与する
     * （出陣で追加される本番マイグレーションの写し。V183 MANAGE_RECRUITMENTS と同型）。
     * 試験環境は ddl-auto=create / flyway 無効のため permissions は空表で作られる。
     */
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

    /** 権限グループ（target_role=DEPUTY_ADMIN）経由で MANAGE_PARKING を個別付与する（F03.11 §13「手動付与」）。 */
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
                .lastName("PKStat").firstName("テスト").displayName("PK統計テスト")
                .isSearchable(false).status(UserEntity.UserStatus.ACTIVE)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    protected Long insertParkingSpace(Long scopeId, String spaceNumber) {
        return insertParkingSpace(scopeType(), scopeId, spaceNumber);
    }

    protected Long insertParkingSpace(String spaceScopeType, Long scopeId, String spaceNumber) {
        return parkingSpaceRepository.saveAndFlush(ParkingSpaceEntity.builder()
                .scopeType(spaceScopeType).scopeId(scopeId).spaceNumber(spaceNumber)
                .spaceType(SpaceType.INDOOR).status(SpaceStatus.VACANT)
                .applicationStatus(ApplicationStatus.ACCEPTING)
                .createdBy(adminAId != null ? adminAId : adminBId).build()).getId();
    }

    protected Long insertVehicle(Long ownerUserId) {
        return registeredVehicleRepository.saveAndFlush(RegisteredVehicleEntity.builder()
                .userId(ownerUserId).vehicleType(VehicleType.CAR)
                .plateNumber(("ENC-PLATE-" + shortUuid()).getBytes(StandardCharsets.UTF_8))
                .plateNumberHash(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""))
                .build()).getId();
    }

    /** 申請を保存する。vehicle_id は申請者本人の実車両を作って紐づける。 */
    protected Long insertApplication(Long spaceId, Long userId, String status) {
        Long vehicleId = insertVehicle(userId);
        return parkingApplicationRepository.saveAndFlush(ParkingApplicationEntity.builder()
                .spaceId(spaceId).userId(userId).vehicleId(vehicleId)
                .status(ParkingApplicationStatus.valueOf(status)).build()).getId();
    }

}
