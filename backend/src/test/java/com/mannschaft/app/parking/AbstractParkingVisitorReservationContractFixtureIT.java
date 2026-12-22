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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 来場者予約の API 契約 IT の共通基盤（TEAM / ORGANIZATION 共通の fixture・HTTP / DB ヘルパー）。
 *
 * <p>CMP-261202-0039（閲覧範囲）と CMP-261209-0439（承認・却下・チェックイン・完了の権限）、CMP-261209-0503
 * （取消・サブリースの管理操作・駐車場設定の更新の権限）の契約 IT が共有する。
 * 本クラス自体はテストを持たない。スコープ A に ADMIN・MANAGE_PARKING あり／なしの DEPUTY_ADMIN・MEMBER 2 名・
 * SUPPORTER を、スコープ B（他テナント）に ADMIN を置き、各スコープに来場者用区画を作る。</p>
 *
 * <p>基底 {@link AbstractMySqlIntegrationTest} の MOCK 設定をそのまま継承し、実 Security フィルタ鎖・実 Controller・
 * 実 AccessControlService・実 MySQL を通す。認証は principal=userId の Authentication を差す（申請の閲覧範囲 IT と同型）。
 * JUnit の {@code @EnabledIf} は継承されないため派生クラスで再宣言すること。</p>
 */
@Transactional
abstract class AbstractParkingVisitorReservationContractFixtureIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_PARKING = "MANAGE_PARKING";

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @PersistenceContext
    protected EntityManager em;

    protected Long scopeAId;
    protected Long scopeBId;

    protected Long adminAId;
    protected Long adminBId;
    /** スコープ A の一般メンバー（主役）。 */
    protected Long memberAId;
    /** スコープ A の別の一般メンバー（「他人」役）。 */
    protected Long memberA2Id;
    protected Long deputyNoPermId;
    protected Long deputyWithPermId;
    /** スコープ A の SUPPORTER。 */
    protected Long supporterAId;

    protected Long visitorSpaceA1Id;
    protected Long visitorSpaceA2Id;
    protected Long visitorSpaceB1Id;

    protected LocalDate day1;
    protected LocalDate day2;

    // ─── 派生クラスが与えるスコープ固有部 ───────────────────────────────

    /** {@code "TEAM"} または {@code "ORGANIZATION"}。 */
    protected abstract String scopeType();

    protected abstract Long insertScope(String name);

    /** URL のスコープ区分（{@code teams} / {@code organizations}）。 */
    protected abstract String urlSegment();

    protected abstract String emailPrefix();

    protected final String base(Long scopeId) {
        return "/api/v1/" + urlSegment() + "/" + scopeId + "/parking/visitor-reservations";
    }

    // ─── fixture ─────────────────────────────────────────────────────

    @BeforeEach
    void setUpVisitorVisibilityFixture() {
        seedManageParkingPermission();

        scopeAId = insertScope("PKVR-" + scopeType() + "-A-" + shortUuid());
        scopeBId = insertScope("PKVR-" + scopeType() + "-B-" + shortUuid());

        adminAId = insertUser(emailPrefix() + "-admin-a");
        adminBId = insertUser(emailPrefix() + "-admin-b");
        memberAId = insertUser(emailPrefix() + "-member-a");
        memberA2Id = insertUser(emailPrefix() + "-member-a2");
        deputyNoPermId = insertUser(emailPrefix() + "-deputy-noperm");
        deputyWithPermId = insertUser(emailPrefix() + "-deputy-perm");
        supporterAId = insertUser(emailPrefix() + "-supporter-a");

        makeAdmin(adminAId, scopeAId);
        makeAdmin(adminBId, scopeBId);
        makeMember(memberAId, scopeAId);
        makeMember(memberA2Id, scopeAId);
        makeDeputy(deputyNoPermId, scopeAId);
        makeDeputy(deputyWithPermId, scopeAId);
        grantManageParkingToDeputy(deputyWithPermId, scopeAId);
        MembershipTestHelper.insertMembership(em, supporterAId, membershipScopeType(), scopeAId, RoleKind.SUPPORTER);

        visitorSpaceA1Id = insertVisitorSpace(scopeAId, "VR-A1", adminAId);
        visitorSpaceA2Id = insertVisitorSpace(scopeAId, "VR-A2", adminAId);
        visitorSpaceB1Id = insertVisitorSpace(scopeBId, "VR-B1", adminBId);

        day1 = LocalDate.of(2030, 4, 10);
        day2 = LocalDate.of(2030, 4, 11);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════
    // HTTP ヘルパー
    // ═════════════════════════════════════════════════════════════════

    protected MockHttpServletRequestBuilder as(Long userId, MockHttpServletRequestBuilder builder) {
        return builder.with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())));
    }

    protected JsonNode getJson(Long userId, String url) throws Exception {
        MvcResult r = mockMvc.perform(as(userId, get(url))).andReturn();
        assertThat(r.getResponse().getStatus()).as("GET %s の応答: %s", url,
                r.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    protected JsonNode errorOf(MvcResult r) throws Exception {
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("error");
    }

    protected static List<Long> idsOf(JsonNode body) {
        return longsOf(body, "id");
    }

    protected static List<Long> reservedByOf(JsonNode body) {
        return longsOf(body, "reservedBy");
    }

    private static List<Long> longsOf(JsonNode body, String field) {
        assertThat(body.path("data").isArray()).as("data は配列であること: %s", body).isTrue();
        List<Long> out = new ArrayList<>();
        body.path("data").forEach(n -> out.add(n.path(field).asLong()));
        return out;
    }

    protected static List<Long> concat(List<Long> a, List<Long> b) {
        List<Long> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    // ═════════════════════════════════════════════════════════════════
    // DB fixture ヘルパー
    // ═════════════════════════════════════════════════════════════════

    protected static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    protected ScopeType membershipScopeType() {
        return ScopeType.valueOf(scopeType());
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

    /** {@code MANAGE_PARKING} を権限カタログへ登録し ADMIN へ is_default=1 で自動付与する（本番 migration の写し）。 */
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
    protected void grantManageParkingToDeputy(Long userId, Long scopeId) {
        boolean team = "TEAM".equals(scopeType());
        String groupName = "駐車場管理VR-" + shortUuid();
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
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'PKVR', 'テスト', 'PK来場者閲覧範囲テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email).ciphertext())
                .setParameter("emailLookup", com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email).lookup())
                .executeUpdate();
        return com.mannschaft.app.support.test.MembershipTestHelper.findUserIdByEmail(em, email);
    }

    protected Long insertVisitorSpace(Long scopeId, String spaceNumber, Long createdBy) {
        em.createNativeQuery(
                        "INSERT INTO parking_spaces (scope_type, scope_id, space_number, space_type, "
                                + "status, application_status, created_by, created_at, updated_at) "
                                + "VALUES (:st, :sid, :num, 'VISITOR', 'VACANT', 'NOT_ACCEPTING', :createdBy, NOW(), NOW())")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeId)
                .setParameter("num", spaceNumber)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM parking_spaces WHERE scope_type = :st AND scope_id = :sid AND space_number = :num")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeId)
                .setParameter("num", spaceNumber)
                .getSingleResult()).longValue();
    }

    /** 来場者予約（CONFIRMED・30分枠）を native INSERT し id を返す。来場者名に予約 ID を含め、漏れの検出に使う。 */
    protected Long insertReservation(Long spaceId, Long reservedBy, LocalDate date, int hour) {
        return insertReservation(spaceId, reservedBy, date, hour, "CONFIRMED");
    }

    /** 状態を指定して来場者予約（30分枠）を native INSERT し id を返す。 */
    protected Long insertReservation(Long spaceId, Long reservedBy, LocalDate date, int hour, String status) {
        em.createNativeQuery(
                        "INSERT INTO parking_visitor_reservations (space_id, reserved_by, visitor_name, "
                                + "reserved_date, time_from, time_to, status, created_at, updated_at) "
                                + "VALUES (:spaceId, :reservedBy, 'pending', :date, :from, :to, :status, NOW(), NOW())")
                .setParameter("status", status)
                .setParameter("spaceId", spaceId)
                .setParameter("reservedBy", reservedBy)
                .setParameter("date", date)
                .setParameter("from", String.format("%02d:00:00", hour))
                .setParameter("to", String.format("%02d:30:00", hour))
                .executeUpdate();
        long id = ((Number) em.createNativeQuery("SELECT MAX(id) FROM parking_visitor_reservations")
                .getSingleResult()).longValue();
        em.createNativeQuery("UPDATE parking_visitor_reservations SET visitor_name = :name WHERE id = :id")
                .setParameter("name", "試練来場者-" + id)
                .setParameter("id", id)
                .executeUpdate();
        return id;
    }
}
