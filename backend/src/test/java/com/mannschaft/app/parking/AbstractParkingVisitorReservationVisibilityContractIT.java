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
abstract class AbstractParkingVisitorReservationVisibilityContractIT extends AbstractMySqlIntegrationTest {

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

        makeAdmin(adminAId, scopeAId);
        makeAdmin(adminBId, scopeBId);
        makeMember(memberAId, scopeAId);
        makeMember(memberA2Id, scopeAId);
        makeDeputy(deputyNoPermId, scopeAId);
        makeDeputy(deputyWithPermId, scopeAId);
        grantManageParkingToDeputy(deputyWithPermId, scopeAId);

        visitorSpaceA1Id = insertVisitorSpace(scopeAId, "VR-A1", adminAId);
        visitorSpaceA2Id = insertVisitorSpace(scopeAId, "VR-A2", adminAId);
        visitorSpaceB1Id = insertVisitorSpace(scopeBId, "VR-B1", adminBId);

        day1 = LocalDate.of(2030, 4, 10);
        day2 = LocalDate.of(2030, 4, 11);

        em.flush();
        em.clear();
    }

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

    private static List<Long> concat(List<Long> a, List<Long> b) {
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

    private ScopeType membershipScopeType() {
        return ScopeType.valueOf(scopeType());
    }

    private void makeAdmin(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
        insertScopedUserRole(userId, "ADMIN", scopeId);
    }

    private void makeDeputy(Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, membershipScopeType(), scopeId, RoleKind.MEMBER);
        insertScopedUserRole(userId, "DEPUTY_ADMIN", scopeId);
    }

    private void makeMember(Long userId, Long scopeId) {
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
    private void grantManageParkingToDeputy(Long userId, Long scopeId) {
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

    private Long insertUser(String localPart) {
        String email = localPart + "-" + shortUuid() + "@example.com";
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, 'PKVR', 'テスト', 'PK来場者閲覧範囲テスト', 'ACTIVE', "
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

    private Long insertVisitorSpace(Long scopeId, String spaceNumber, Long createdBy) {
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
        em.createNativeQuery(
                        "INSERT INTO parking_visitor_reservations (space_id, reserved_by, visitor_name, "
                                + "reserved_date, time_from, time_to, status, created_at, updated_at) "
                                + "VALUES (:spaceId, :reservedBy, 'pending', :date, :from, :to, 'CONFIRMED', NOW(), NOW())")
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
