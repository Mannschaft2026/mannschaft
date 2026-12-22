package com.mannschaft.app.parking;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261209-0947 試練: 来場者予約の自己承認の制限（2026-12-09 マスター裁定）の API 契約（TEAM / ORGANIZATION 共通部）。
 *
 * <p>正本: {@code docs/features/F09.3_parking.md} §4 来場者予約の承認。</p>
 *
 * <p>裁定: 承認権限（ADMIN、または MANAGE_PARKING を委譲された DEPUTY_ADMIN）を持つ予約者本人が自分の予約を承認するとき、
 * 同じスコープに本人以外の承認権限者が 1 人以上いれば 403（{@code PARKING_036}）。本人以外にいなければ従来どおり承認できる。
 * 権限者の数え方はそのスコープ自身のロール・権限グループのみ（他スコープ・親子スコープ・SYSTEM_ADMIN は数えない）。
 * 退会（論理削除）・脱退済みの利用者、論理削除された権限グループの付与も数えない。却下は対象外。</p>
 *
 * <p>判定順: 承認権限なし 403（{@code COMMON_002}）→ スコープ内の予約の存在 404（{@code PARKING_006}）→
 * 自己承認かつ他の権限者あり 403（{@code PARKING_036}）→ 状態遷移 409（{@code PARKING_023}）。</p>
 *
 * <p>各テストはスコープ C（本クラスで新設）に、主役の承認権限者・MEMBER・権限なし DEPUTY_ADMIN を置き、
 * 「他の承認権限者」の有無をテストごとに作り分ける。</p>
 */
@Transactional
abstract class AbstractParkingVisitorSelfApprovalContractIT extends AbstractParkingVisitorReservationContractFixtureIT {

    /** 主役（予約者本人かつ承認者）の承認権限の種類。 */
    enum Requester {
        ADMIN, DEPUTY_WITH_PERM
    }

    /** スコープ C に置くと「他の承認権限者」として数えられる者。 */
    enum CountedHolder {
        OTHER_ADMIN, OTHER_DEPUTY_WITH_PERM
    }

    /** スコープ C に置いても「他の承認権限者」として数えない者。 */
    enum NotCountedHolder {
        /** スコープ C の MEMBER。 */
        MEMBER,
        /** スコープ C の MANAGE_PARKING を持たない DEPUTY_ADMIN。 */
        DEPUTY_NO_PERM,
        /** 同種の別スコープ（B）の ADMIN。 */
        OTHER_SCOPE_ADMIN,
        /** 同種の別スコープ（B）の MANAGE_PARKING ありの DEPUTY_ADMIN。 */
        OTHER_SCOPE_DEPUTY_WITH_PERM,
        /** スコープ C の DEPUTY_ADMIN だが、MANAGE_PARKING は別スコープ（B）の権限グループで付与されている。 */
        DEPUTY_WITH_PERM_GROUP_OF_OTHER_SCOPE,
        /** 親子関係にあるスコープ（チームなら所属先の組織、組織なら配下のチーム）の ADMIN。 */
        RELATED_SCOPE_ADMIN,
        /** SYSTEM_ADMIN。 */
        SYSTEM_ADMIN,
        /** 退会（users.deleted_at）済みの ADMIN。 */
        DELETED_ADMIN,
        /** スコープ C を脱退（memberships.left_at）済みの ADMIN。 */
        LEFT_ADMIN,
        /** 退会（users.deleted_at）済みの MANAGE_PARKING ありの DEPUTY_ADMIN。 */
        DELETED_DEPUTY_WITH_PERM,
        /** スコープ C を脱退（memberships.left_at）済みの MANAGE_PARKING ありの DEPUTY_ADMIN。 */
        LEFT_DEPUTY_WITH_PERM,
        /** MANAGE_PARKING を付与した権限グループが論理削除済みの DEPUTY_ADMIN。 */
        DEPUTY_WITH_DELETED_PERM_GROUP
    }

    protected Long scopeCId;
    protected Long spaceCId;
    protected Long memberCId;
    protected Long deputyNoPermCId;

    // ─── 派生クラスが与える親子スコープの fixture ─────────────────────

    /**
     * スコープ C と親子関係にあるスコープ（チームなら所属先の組織、組織なら配下のチーム）を作り、
     * その ADMIN を置いて利用者 ID を返す。
     */
    protected abstract Long insertRelatedScopeAdmin(Long scopeId);

    @BeforeEach
    void setUpSelfApprovalFixture() {
        RoleSeedSupport.ensureCanonical(em, "SYSTEM_ADMIN");
        scopeCId = insertScope("PKSA-" + scopeType() + "-C-" + shortUuid());
        memberCId = insertUser(emailPrefix() + "-member-c");
        deputyNoPermCId = insertUser(emailPrefix() + "-deputy-noperm-c");
        makeMember(memberCId, scopeCId);
        makeDeputy(deputyNoPermCId, scopeCId);
        Long creator = insertUser(emailPrefix() + "-space-creator-c");
        spaceCId = insertVisitorSpace(scopeCId, "SA-C1", creator);
        em.flush();
        em.clear();
    }

    // ─── fixture ヘルパー ──────────────────────────────────────────────

    /** スコープ C に主役の承認権限者を置く。 */
    private Long requester(Requester kind) {
        Long id = insertUser(emailPrefix() + "-req-" + kind.name().toLowerCase());
        if (kind == Requester.ADMIN) {
            makeAdmin(id, scopeCId);
        } else {
            makeDeputy(id, scopeCId);
            grantManageParkingToDeputy(id, scopeCId);
        }
        return id;
    }

    private Long countedHolder(CountedHolder kind) {
        Long id = insertUser(emailPrefix() + "-other-" + kind.name().toLowerCase());
        if (kind == CountedHolder.OTHER_ADMIN) {
            makeAdmin(id, scopeCId);
        } else {
            makeDeputy(id, scopeCId);
            grantManageParkingToDeputy(id, scopeCId);
        }
        return id;
    }

    private void notCountedHolder(NotCountedHolder kind) {
        Long id = insertUser(emailPrefix() + "-nc-" + kind.name().toLowerCase().replace('_', '-'));
        switch (kind) {
            case MEMBER -> makeMember(id, scopeCId);
            case DEPUTY_NO_PERM -> makeDeputy(id, scopeCId);
            case OTHER_SCOPE_ADMIN -> makeAdmin(id, scopeBId);
            case OTHER_SCOPE_DEPUTY_WITH_PERM -> {
                makeDeputy(id, scopeBId);
                grantManageParkingToDeputy(id, scopeBId);
            }
            case DEPUTY_WITH_PERM_GROUP_OF_OTHER_SCOPE -> {
                makeDeputy(id, scopeCId);
                grantManageParkingToDeputy(id, scopeBId);
            }
            case RELATED_SCOPE_ADMIN -> insertRelatedScopeAdmin(scopeCId);
            case SYSTEM_ADMIN -> MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            case DELETED_ADMIN -> {
                makeAdmin(id, scopeCId);
                softDeleteUser(id);
            }
            case LEFT_ADMIN -> {
                makeAdmin(id, scopeCId);
                leaveScope(id, scopeCId);
            }
            case DELETED_DEPUTY_WITH_PERM -> {
                makeDeputy(id, scopeCId);
                grantManageParkingToDeputy(id, scopeCId);
                softDeleteUser(id);
            }
            case LEFT_DEPUTY_WITH_PERM -> {
                makeDeputy(id, scopeCId);
                grantManageParkingToDeputy(id, scopeCId);
                leaveScope(id, scopeCId);
            }
            case DEPUTY_WITH_DELETED_PERM_GROUP -> {
                makeDeputy(id, scopeCId);
                grantManageParkingToDeputy(id, scopeCId);
                em.createNativeQuery("UPDATE permission_groups pg "
                                + "JOIN user_permission_groups upg ON upg.group_id = pg.id "
                                + "SET pg.deleted_at = NOW() WHERE upg.user_id = :uid")
                        .setParameter("uid", id)
                        .executeUpdate();
            }
            default -> throw new IllegalStateException("未対応: " + kind);
        }
    }

    private void softDeleteUser(Long userId) {
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", userId)
                .executeUpdate();
    }

    private void leaveScope(Long userId, Long scopeId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() "
                        + "WHERE user_id = :uid AND scope_type = :st AND scope_id = :sid")
                .setParameter("uid", userId)
                .setParameter("st", scopeType())
                .setParameter("sid", scopeId)
                .executeUpdate();
    }

    /** 親子スコープの ADMIN を置く共通部（派生クラスが使う）。 */
    protected Long insertAdminOf(ScopeType type, Long scopeId) {
        Long id = insertUser(emailPrefix() + "-related-admin");
        MembershipTestHelper.insertMembership(em, id, type, scopeId, RoleKind.MEMBER);
        boolean team = type == ScopeType.TEAM;
        MembershipTestHelper.insertUserRole(em, id, "ADMIN", team ? scopeId : null, team ? null : scopeId);
        return id;
    }

    /** チームを組織の配下に置く（team_org_memberships・ACTIVE）。 */
    protected void linkTeamToOrganization(Long teamId, Long organizationId) {
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                                + "VALUES (:teamId, :orgId, 'ACTIVE', NOW(), NOW())")
                .setParameter("teamId", teamId)
                .setParameter("orgId", organizationId)
                .executeUpdate();
    }

    private Long pendingReservationOf(Long reservedBy) {
        return reservationOf(reservedBy, "PENDING_APPROVAL");
    }

    private Long reservationOf(Long reservedBy, String status) {
        Long id = insertReservation(spaceCId, reservedBy, day1, 9, status);
        em.flush();
        em.clear();
        return id;
    }

    private MvcResult approve(Long userId, Long scopeId, Long reservationId) throws Exception {
        return mockMvc.perform(as(userId, patch(base(scopeId) + "/" + reservationId + "/approve"))).andReturn();
    }

    private MvcResult reject(Long userId, Long scopeId, Long reservationId) throws Exception {
        return mockMvc.perform(as(userId, patch(base(scopeId) + "/" + reservationId + "/reject"))).andReturn();
    }

    private static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String statusInDb(Long reservationId) {
        em.flush();
        em.clear();
        return (String) em.createNativeQuery("SELECT status FROM parking_visitor_reservations WHERE id = :id")
                .setParameter("id", reservationId)
                .getSingleResult();
    }

    private Long approvedByInDb(Long reservationId) {
        Object v = em.createNativeQuery("SELECT approved_by FROM parking_visitor_reservations WHERE id = :id")
                .setParameter("id", reservationId)
                .getSingleResult();
        return v == null ? null : ((Number) v).longValue();
    }

    private void assertApproved(MvcResult r, Long reservationId, Long approver) throws Exception {
        assertThat(r.getResponse().getStatus()).as("応答: %s", body(r)).isEqualTo(200);
        assertThat(objectMapper.readTree(body(r)).path("data").path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(statusInDb(reservationId)).isEqualTo("CONFIRMED");
        assertThat(approvedByInDb(reservationId)).isEqualTo(approver);
    }

    private void assertError(MvcResult r, int status, String code) throws Exception {
        assertThat(r.getResponse().getStatus()).as("応答: %s", body(r)).isEqualTo(status);
        assertThat(errorOf(r).path("code").asText()).as("応答: %s", body(r)).isEqualTo(code);
    }

    private void assertSelfApprovalForbidden(MvcResult r, Long reservationId, String statusBefore) throws Exception {
        assertError(r, 403, "PARKING_036");
        assertThat(statusInDb(reservationId)).isEqualTo(statusBefore);
        assertThat(approvedByInDb(reservationId)).isNull();
    }

    // ═════════════════════════════════════════════════════════════════
    // (a)(b) 他の承認権限者がいれば自己承認は 403
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "本人={0}")
    @EnumSource(Requester.class)
    @DisplayName("(a) 本人以外に ADMIN がいれば、自分の予約の承認は 403（PARKING_036）・状態は変わらない")
    void 他にADMINがいれば自己承認は403(Requester kind) throws Exception {
        Long me = requester(kind);
        countedHolder(CountedHolder.OTHER_ADMIN);
        Long id = pendingReservationOf(me);

        assertSelfApprovalForbidden(approve(me, scopeCId, id), id, "PENDING_APPROVAL");
    }

    @ParameterizedTest(name = "本人={0}")
    @EnumSource(Requester.class)
    @DisplayName("(b) 本人以外に MANAGE_PARKING ありの DEPUTY_ADMIN だけがいても、自分の予約の承認は 403（PARKING_036）")
    void 他に権限ありDEPUTYだけがいても自己承認は403(Requester kind) throws Exception {
        Long me = requester(kind);
        countedHolder(CountedHolder.OTHER_DEPUTY_WITH_PERM);
        Long id = pendingReservationOf(me);

        assertSelfApprovalForbidden(approve(me, scopeCId, id), id, "PENDING_APPROVAL");
    }

    @Test
    @DisplayName("(a) 既存 fixture のスコープ A（ADMIN と権限あり DEPUTY_ADMIN）では、双方とも自分の予約を承認できない")
    void スコープAでは双方とも自己承認できない() throws Exception {
        Long byAdmin = insertReservation(visitorSpaceA1Id, adminAId, day1, 9, "PENDING_APPROVAL");
        Long byDeputy = insertReservation(visitorSpaceA2Id, deputyWithPermId, day1, 10, "PENDING_APPROVAL");
        em.flush();

        assertSelfApprovalForbidden(approve(adminAId, scopeAId, byAdmin), byAdmin, "PENDING_APPROVAL");
        assertSelfApprovalForbidden(approve(deputyWithPermId, scopeAId, byDeputy), byDeputy, "PENDING_APPROVAL");
    }

    // ═════════════════════════════════════════════════════════════════
    // (c) 本人が唯一の承認権限者なら自己承認できる
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "本人={0}")
    @EnumSource(Requester.class)
    @DisplayName("(c) 本人が唯一の承認権限者なら、自分の予約を承認できる（200・CONFIRMED・approvedBy=本人）")
    void 唯一の権限者は自己承認できる(Requester kind) throws Exception {
        Long me = requester(kind);
        Long id = pendingReservationOf(me);

        assertApproved(approve(me, scopeCId, id), id, me);
    }

    // ═════════════════════════════════════════════════════════════════
    // (d) 別の権限者による承認は 200
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "承認者={0}")
    @EnumSource(CountedHolder.class)
    @DisplayName("(d) 権限者の予約を別の承認権限者が承認すると 200")
    void 別の権限者による承認は200(CountedHolder approverKind) throws Exception {
        Long me = requester(Requester.ADMIN);
        Long approver = countedHolder(approverKind);
        Long id = pendingReservationOf(me);

        assertApproved(approve(approver, scopeCId, id), id, approver);
    }

    @Test
    @DisplayName("(d) スコープ A で ADMIN と権限あり DEPUTY_ADMIN は互いの予約を承認できる")
    void スコープAで互いの予約は承認できる() throws Exception {
        Long byAdmin = insertReservation(visitorSpaceA1Id, adminAId, day1, 9, "PENDING_APPROVAL");
        Long byDeputy = insertReservation(visitorSpaceA2Id, deputyWithPermId, day1, 10, "PENDING_APPROVAL");
        em.flush();

        assertApproved(approve(deputyWithPermId, scopeAId, byAdmin), byAdmin, deputyWithPermId);
        assertApproved(approve(adminAId, scopeAId, byDeputy), byDeputy, adminAId);
    }

    @Test
    @DisplayName("(d) 一般メンバーの予約は従来どおり承認権限者が承認できる")
    void メンバーの予約は承認できる() throws Exception {
        Long me = requester(Requester.ADMIN);
        countedHolder(CountedHolder.OTHER_ADMIN);
        Long id = pendingReservationOf(memberCId);

        assertApproved(approve(me, scopeCId, id), id, me);
    }

    // ═════════════════════════════════════════════════════════════════
    // (e) 承認権限の無い利用者は従来どおり
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("(e) 権限なし DEPUTY_ADMIN は他に権限者がいなくても自分の予約を承認できない（従来どおり 403 COMMON_002）")
    void 権限なしDEPUTYは唯一でも403COMMON002() throws Exception {
        Long id = pendingReservationOf(deputyNoPermCId);

        assertError(approve(deputyNoPermCId, scopeCId, id), 403, "COMMON_002");
        assertThat(statusInDb(id)).isEqualTo("PENDING_APPROVAL");
    }

    @Test
    @DisplayName("(e) 権限なし DEPUTY_ADMIN・MEMBER は他に権限者がいても従来どおり 403 COMMON_002")
    void 権限なしは他に権限者がいても403COMMON002() throws Exception {
        requester(Requester.ADMIN);
        Long byDeputy = pendingReservationOf(deputyNoPermCId);
        Long byMember = insertReservation(spaceCId, memberCId, day2, 9, "PENDING_APPROVAL");
        em.flush();

        assertError(approve(deputyNoPermCId, scopeCId, byDeputy), 403, "COMMON_002");
        assertError(approve(memberCId, scopeCId, byMember), 403, "COMMON_002");
    }

    // ═════════════════════════════════════════════════════════════════
    // (f)(g) 数えない者
    // ═════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(NotCountedHolder.class)
    @DisplayName("(f)(g) 他スコープ・親子スコープ・SYSTEM_ADMIN・退会/脱退済み・権限の無い者は数えず、唯一の権限者は自己承認できる")
    void 数えない者がいても自己承認できる(NotCountedHolder kind) throws Exception {
        Long me = requester(Requester.ADMIN);
        notCountedHolder(kind);
        Long id = pendingReservationOf(me);

        assertApproved(approve(me, scopeCId, id), id, me);
    }

    // ═════════════════════════════════════════════════════════════════
    // 判定順・対象外の操作
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("判定順: 他スコープの予約 ID は自己承認の判定より先に 404（PARKING_006）")
    void 他スコープの予約は404が先() throws Exception {
        Long inB = insertReservation(visitorSpaceB1Id, adminAId, day1, 9, "PENDING_APPROVAL");
        em.flush();

        assertError(approve(adminAId, scopeAId, inB), 404, "PARKING_006");
        assertThat(statusInDb(inB)).isEqualTo("PENDING_APPROVAL");
    }

    @Test
    @DisplayName("判定順: 他に権限者がいる自己承認は、状態不正（CONFIRMED）でも 409 より先に 403（PARKING_036）")
    void 自己承認の403は409より先() throws Exception {
        Long me = requester(Requester.ADMIN);
        countedHolder(CountedHolder.OTHER_ADMIN);
        Long id = reservationOf(me, "CONFIRMED");

        assertError(approve(me, scopeCId, id), 403, "PARKING_036");
        assertThat(statusInDb(id)).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("判定順: 唯一の権限者が状態不正の自分の予約を承認すると従来どおり 409（PARKING_023）")
    void 唯一の権限者の状態不正は409() throws Exception {
        Long me = requester(Requester.ADMIN);
        Long id = reservationOf(me, "CONFIRMED");

        assertError(approve(me, scopeCId, id), 409, "PARKING_023");
    }

    @Test
    @DisplayName("対象外: 他に権限者がいても、自分の予約の却下は従来どおり 200（REJECTED）")
    void 自分の予約の却下は対象外() throws Exception {
        Long me = requester(Requester.ADMIN);
        countedHolder(CountedHolder.OTHER_ADMIN);
        Long id = pendingReservationOf(me);

        MvcResult r = reject(me, scopeCId, id);

        assertThat(r.getResponse().getStatus()).as("応答: %s", body(r)).isEqualTo(200);
        assertThat(statusInDb(id)).isEqualTo("REJECTED");
    }

    // ═════════════════════════════════════════════════════════════════
    // 作成時の自己承認（2026-12-11 御裁可）
    // ═════════════════════════════════════════════════════════════════

    /** スコープ C の parking_settings を作り、来場者予約の承認要否を設定する。 */
    private void setRequiresApproval(boolean requiresApproval) {
        em.createNativeQuery(
                        "INSERT INTO parking_settings (scope_type, scope_id, max_spaces_per_user, "
                                + "max_visitor_reservations_per_day, visitor_reservation_max_days_ahead, "
                                + "visitor_reservation_requires_approval, visitor_self_check_in_allowed, "
                                + "created_at, updated_at) VALUES (:st, :sid, 1, 2, 30, :req, 1, NOW(), NOW())")
                .setParameter("st", scopeType())
                .setParameter("sid", scopeCId)
                .setParameter("req", requiresApproval)
                .executeUpdate();
        em.flush();
        em.clear();
    }

    /** 自動承認の指定（設計書の auto_approve。キャメル・スネークの両表記）を付けて来場者予約を作る。 */
    private MvcResult createWithAutoApprove(Long userId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("spaceId", spaceCId);
        body.put("visitorName", "作成時自己承認の来場者");
        body.put("reservedDate", LocalDate.now().plusDays(3).toString());
        body.put("timeFrom", "10:00");
        body.put("timeTo", "10:30");
        body.put("autoApprove", true);
        body.put("auto_approve", true);
        return mockMvc.perform(as(userId, post(base(scopeCId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body))))
                .andReturn();
    }

    private void assertCreatedWithStatus(MvcResult r, Long reservedBy, String expectedStatus) throws Exception {
        assertThat(r.getResponse().getStatus()).as("応答: %s", body(r)).isEqualTo(201);
        var data = objectMapper.readTree(body(r)).path("data");
        assertThat(data.path("status").asText()).as("応答: %s", body(r)).isEqualTo(expectedStatus);
        assertThat(data.path("reservedBy").asLong()).isEqualTo(reservedBy);
        assertThat(statusInDb(data.path("id").asLong())).isEqualTo(expectedStatus);
    }

    @ParameterizedTest(name = "本人={0}")
    @EnumSource(Requester.class)
    @DisplayName("作成時: 他に承認権限者がいる権限者本人が自動承認を指定しても、承認待ち（PENDING_APPROVAL）で作られる")
    void 作成時の自動承認指定でも他に権限者がいれば承認待ち(Requester kind) throws Exception {
        setRequiresApproval(true);
        Long me = requester(kind);
        countedHolder(CountedHolder.OTHER_ADMIN);

        assertCreatedWithStatus(createWithAutoApprove(me), me, "PENDING_APPROVAL");
    }

    @Test
    @DisplayName("作成時: 承認不要の設定（requires_approval=false）なら、他に権限者がいても従来どおり確定（CONFIRMED）で作られる")
    void 承認不要の設定なら作成時に確定() throws Exception {
        setRequiresApproval(false);
        Long me = requester(Requester.ADMIN);
        countedHolder(CountedHolder.OTHER_ADMIN);

        assertCreatedWithStatus(createWithAutoApprove(me), me, "CONFIRMED");
    }
}
