package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
        assertThat(e.path("totalSpaces").asLong()).isZero();
        assertThat(e.path("vacantSpaces").asLong()).isZero();
        assertThat(e.path("occupiedSpaces").asLong()).isZero();
        assertThat(e.path("maintenanceSpaces").asLong()).isZero();
        assertThat(e.path("pendingApplications").asLong()).isZero();
        assertThat(e.path("activeListings").asLong()).isZero();
        assertThat(e.path("activeSubleases").asLong()).isZero();
    }

    // ═════════════ ヘルパー ═════════════

    private MvcResult call(Long userId, Long scopeId) throws Exception {
        return mockMvc.perform(get(statsUrl(scopeId)).with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())))).andReturn();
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
        boolean team = "TEAM".equals(scopeType());
        String groupName = "駐車場管理-" + shortUuid();
        em.createNativeQuery(
                        "INSERT INTO permission_groups (team_id, organization_id, target_role, name, created_by, "
                                + "deleted_at, created_at, updated_at) "
                                + "VALUES (:teamId, :orgId, 'DEPUTY_ADMIN', :name, NULL, NULL, NOW(), NOW())")
                .setParameter("teamId", team ? scopeId : null)
                .setParameter("orgId", team ? null : scopeId)
                .setParameter("name", groupName)
                .executeUpdate();
        long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", groupName).getSingleResult()).longValue();
        em.createNativeQuery(
                        "INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                                + "SELECT :groupId, p.id, NOW() FROM permissions p WHERE p.name = :perm")
                .setParameter("groupId", groupId)
                .setParameter("perm", MANAGE_PARKING)
                .executeUpdate();
        em.createNativeQuery(
                        "INSERT INTO user_permission_groups (user_id, group_id, assigned_by, created_at) "
                                + "VALUES (:userId, :groupId, NULL, NOW())")
                .setParameter("userId", userId)
                .setParameter("groupId", groupId)
                .executeUpdate();
    }

    protected Long insertUser(String localPart) {
        String email = localPart + "-" + shortUuid() + "@example.com";
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, 'PKStat', 'テスト', 'PK統計テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email)
                .getSingleResult()).longValue();
    }

    protected Long insertParkingSpace(Long scopeId, String spaceNumber) {
        em.createNativeQuery(
                        "INSERT INTO parking_spaces (scope_type, scope_id, space_number, space_type, "
                                + "status, application_status, created_by, created_at, updated_at) "
                                + "VALUES (:st, :sid, :num, 'INDOOR', 'VACANT', 'ACCEPTING', :createdBy, NOW(), NOW())")
                .setParameter("createdBy", adminAId != null ? adminAId : adminBId)
                .setParameter("st", scopeType())
                .setParameter("sid", scopeId)
                .setParameter("num", spaceNumber)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM parking_spaces WHERE scope_type = :st AND scope_id = :sid AND space_number = :num")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeId)
                .setParameter("num", spaceNumber)
                .getSingleResult()).longValue();
    }

    protected Long insertVehicle(Long ownerUserId) {
        em.createNativeQuery(
                        "INSERT INTO registered_vehicles (user_id, vehicle_type, plate_number, plate_number_hash, "
                                + "created_at, updated_at) "
                                + "VALUES (:uid, 'CAR', :plate, SHA2(UUID(), 256), NOW(), NOW())")
                .setParameter("uid", ownerUserId)
                .setParameter("plate", ("ENC-PLATE-" + shortUuid()).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM registered_vehicles WHERE user_id = :uid")
                .setParameter("uid", ownerUserId).getSingleResult()).longValue();
    }

    /**
     * 申請行を native INSERT する。vehicle_id は申請者本人の実車両を作って紐づける
     * （source_type / priority は @Builder.Default のみで DB デフォルトを持たないため明示）。
     */
    protected Long insertApplication(Long spaceId, Long userId, String status) {
        Long vehicleId = insertVehicle(userId);
        em.createNativeQuery(
                        "INSERT INTO parking_applications (space_id, user_id, vehicle_id, source_type, priority, "
                                + "status, created_at) "
                                + "VALUES (:spaceId, :userId, :vehicleId, 'VACANCY', 0, :status, NOW())")
                .setParameter("spaceId", spaceId)
                .setParameter("userId", userId)
                .setParameter("vehicleId", vehicleId)
                .setParameter("status", status)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM parking_applications").getSingleResult()).longValue();
    }

}
