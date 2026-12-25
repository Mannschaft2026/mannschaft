package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.reservation.entity.EmergencyClosureEntity;
import com.mannschaft.app.reservation.entity.ReservationEntity;
import com.mannschaft.app.reservation.entity.ReservationLineEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotEntity;
import com.mannschaft.app.reservation.repository.EmergencyClosureRepository;
import com.mannschaft.app.reservation.repository.ReservationLineRepository;
import com.mannschaft.app.reservation.repository.ReservationRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotRepository;
import com.mannschaft.app.reservation.service.ReservationTeamSettingService;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT.Response;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 PR-W2: 予約（営業時間・予約設定・ブロック時間・メニュー・ライン・グリッド・スロット・予約詳細・
 * 予約グループ・臨時休業・キャンセル待ち件数・週間テンプレート）の親チーム上限 Matrix IT（F00 §20.9）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 権限なし（SUPPORTER・GUEST・部外者・他チーム・他組織）は部外者と同一応答であること。予約と予約グループは
 * MEMBER の本人のものを用意し、管理者限定の経路（{@code @PreAuthorize isScopeAdmin}）は MEMBER が 403 のままであること。
 * 公開予約（{@code allow_public_reservation}）が非公開チームの上限を越えないこと、本人・管理者の高速パスにも上限が
 * AND されること（外された元予約者・在籍を失って ADMIN ロールだけ残った者）を個別に固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W2 reservation の親チーム上限 Matrix IT")
class ReservationScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private ReservationLineRepository lineRepository;
    @Autowired private ReservationSlotRepository slotRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private EmergencyClosureRepository closureRepository;
    @Autowired private ReservationTeamSettingService teamSettingService;
    @Autowired private PlatformTransactionManager tm;

    private Long lineId;
    private Long slotId;
    private Long reservationId;
    private UUID groupId;
    private Long closureId;
    private final java.util.List<Long> extraUserIds = new java.util.ArrayList<>();

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "reservation.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@slot" -> String.valueOf(slotId);
            case "@reservation" -> String.valueOf(reservationId);
            case "@group" -> groupId.toString();
            case "@closure" -> String.valueOf(closureId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        // CMP-261225-0240: 予約の管理経路は ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN だけに許す。本表が見るのは
        // 親チーム上限なので、表の DEPUTY_ADMIN（権限あり側）には MANAGE_RESERVATIONS を付ける（権限の有無の総当たりは
        // ReservationManagePermissionContractIT が担う）。
        MembershipTestHelper.grantTeamDeputyPermission(em, fx.user(Actor.DEPUTY_ADMIN), fx.teamId,
                "MANAGE_RESERVATIONS");
        lineId = lineRepository.save(ReservationLineEntity.builder()
                .teamId(fx.teamId).name("上限試練ライン").build()).getId();
        slotId = saveSlot(fx.teamId, admin);
        groupId = UUID.randomUUID();
        reservationId = saveReservation(fx.teamId, fx.user(Actor.MEMBER), groupId);
        closureId = closureRepository.save(EmergencyClosureEntity.builder()
                .teamId(fx.teamId).startDate(LocalDate.of(2026, 4, 10)).endDate(LocalDate.of(2026, 4, 11))
                .reason("上限試練").subject("上限試練の臨時休業").messageBody("上限試練の本文")
                .createdBy(admin).build()).getId();
    }

    private Long saveSlot(Long teamId, Long createdBy) {
        return slotRepository.save(ReservationSlotEntity.builder()
                .teamId(teamId).lineId(lineId).title("上限試練枠")
                .slotDate(LocalDate.of(2026, 4, 10)).endDate(LocalDate.of(2026, 4, 10)).startTime(LocalTime.of(10, 0)).endTime(LocalTime.of(10, 30))
                .capacity(5).createdBy(createdBy).build()).getId();
    }

    private Long saveReservation(Long teamId, Long ownerUserId, UUID group) {
        return reservationRepository.save(ReservationEntity.builder()
                .reservationSlotId(slotId).lineId(lineId).teamId(teamId).userId(ownerUserId)
                .groupId(group).isGroupPrimary(true).build()).getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM reservations WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM reservation_slots WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM reservation_lines WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM emergency_closures WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM reservation_team_settings WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE upg FROM user_permission_groups upg JOIN permission_groups pg "
                    + "ON pg.id = upg.group_id WHERE pg.team_id = :id").setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE pgp FROM permission_group_permissions pgp JOIN permission_groups pg "
                    + "ON pg.id = pgp.group_id WHERE pg.team_id = :id").setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM permission_groups WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            if (!extraUserIds.isEmpty()) {
                em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:ids)")
                        .setParameter("ids", extraUserIds).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)")
                        .setParameter("ids", extraUserIds).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)")
                        .setParameter("ids", extraUserIds).executeUpdate();
            }
        });
        extraUserIds.clear();
    }

    @Test
    @DisplayName("PR-W2: 予約の全読み取り経路（経路台帳 R-reservation-1〜23）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        Set<String> expected = new java.util.TreeSet<>();
        for (int i = 1; i <= 23; i++) {
            expected.add("R-reservation-" + i);
        }
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(expected);
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（所有者限定の R-reservation-5・15 は別検証）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        new TransactionTemplate(tm).executeWithoutResult(t ->
                ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        java.util.List<DynamicTest> tests = new java.util.ArrayList<>();
        for (ScopeContentMatrixTable.Route route : table.routes()) {
            // R-reservation-5（予約グループ詳細）・15（予約詳細）は MEMBER 本人の予約だけが対象（所有者限定）。
            // 別人のサポーターは公開チームでも従来どおり 404 なので、一律の成功検証から外して個別に検証する。
            if (OWNER_ONLY_ROUTES.contains(route.id())
                    || !"ALLOW".equals(route.expectationOf(ScopeContentMatrixTable.Viewer.MEMBER))) {
                continue;
            }
            tests.add(DynamicTest.dynamicTest("公開チーム " + route.id() + " SUPPORTER は本戦役前どおり 2xx", () -> {
                Response actual = perform(route, Actor.SUPPORTER);
                assertThat(actual.status()).as("%s 公開チームのサポーター: %s", route.id(), actual).isBetween(200, 299);
            }));
        }
        return tests.stream();
    }

    private static final Set<String> OWNER_ONLY_ROUTES = Set.of("R-reservation-5", "R-reservation-15");

    @Test
    @DisplayName("所有者限定の R-reservation-5・15: 別人のサポーターは公開チームでも本戦役前（origin/main）と同じ応答（グループ=404 RESERVATION_040、詳細=在籍者として 403 RESERVATION_021）")
    void 所有者限定の経路は別人のサポーターに公開チームでも従来どおり() throws Exception {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        ScopeContentMatrixTable.Route group = route("/api/v1/teams/{teamId}/reservation-groups/" + groupId);
        ScopeContentMatrixTable.Route detail = route("/api/v1/teams/{teamId}/reservations/" + reservationId);
        // 予約グループ: origin/main の assertOwnerOrAdmin は「本人でも管理者でもなければ在籍を問わず 404」（存在秘匿）
        Response groupSupporter = perform(group, Actor.SUPPORTER);
        assertThat(groupSupporter.status()).as("グループ 別人のサポーター: %s", groupSupporter).isEqualTo(404);
        assertThat(sameAsOutsider(groupSupporter, perform(group, Actor.OUTSIDER))).as("グループは部外者と同一").isTrue();
        // 予約詳細: denyDetailView は「在籍者は 403 RESERVATION_021、非在籍（SYSTEM_ADMIN を含む。CMP-261225-0240）は 404」
        Response detailSupporter = perform(detail, Actor.SUPPORTER);
        assertThat(detailSupporter.status()).as("詳細 別人のサポーター（在籍者）: %s", detailSupporter).isEqualTo(403);
        assertThat(detailSupporter.code()).isEqualTo("RESERVATION_021");
        assertThat(perform(detail, Actor.OUTSIDER).status()).as("詳細 部外者は 404").isEqualTo(404);
        for (ScopeContentMatrixTable.Route r : List.of(group, detail)) {
            assertThat(perform(r, Actor.MEMBER).status()).as("本人（MEMBER）は 200 %s", r.path()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("PR-W2: 公開予約ON でも非公開チームでは権限なし（SUPPORTER・GUEST・部外者・他チーム・他組織）に返さず、権限ありには返す")
    void 公開予約ONでも非公開チームの上限が勝つ() throws Exception {
        teamSettingService.updateAllowPublic(fixture.teamId, true);
        for (String path : List.of("/api/v1/teams/{teamId}/reservation-menus",
                "/api/v1/teams/{teamId}/reservation-settings", "/api/v1/teams/{teamId}/reservation-lines",
                "/api/v1/teams/{teamId}/reservation-slots/grid?date=2026-04-10")) {
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
                assertThat(perform(route(path), actor).status()).as("%s %s は本戦役前どおり 2xx", path, actor)
                        .isBetween(200, 299);
            }
            for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER,
                    Actor.OTHER_ORG_MEMBER)) {
                Response r = perform(route(path), actor);
                assertThat(r.status()).as("%s %s は 403", path, actor).isEqualTo(403);
                assertThat(r.code()).as("%s %s は RESERVATION_021", path, actor).isEqualTo("RESERVATION_021");
            }
        }
        // 公開側のチームへ戻すと、公開予約は本戦役前どおり（非会員・サポーターにも見える）
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
            assertThat(perform(route("/api/v1/teams/{teamId}/reservation-menus"), actor).status())
                    .as("公開チーム・公開予約ON の %s は本戦役前どおり 200", actor).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("PR-W2（本人資産・殿裁定 2026-12-08）: 元予約者（在籍サポーター）本人の予約詳細・予約グループは非公開チームでも 200、部外者は 404")
    void 上限を越える本人も本人資産として閲覧できる() throws Exception {
        UUID supporterGroup = UUID.randomUUID();
        Long supporterReservation = new TransactionTemplate(tm).execute(
                t -> saveReservation(fixture.teamId, fixture.user(Actor.SUPPORTER), supporterGroup));
        ScopeContentMatrixTable.Route detail = route("/api/v1/teams/{teamId}/reservations/" + supporterReservation);
        ScopeContentMatrixTable.Route group = route("/api/v1/teams/{teamId}/reservation-groups/" + supporterGroup);
        for (ScopeContentMatrixTable.Route r : List.of(detail, group)) {
            Response outsider = perform(r, Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
            assertThat(outsider.status()).as("部外者は 404: %s", outsider).isEqualTo(404);
            Response supporter = perform(r, Actor.SUPPORTER);
            assertThat(supporter.status()).as("元予約者(サポーター)本人は非公開チームでも 200: %s", supporter).isEqualTo(200);
        }
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(perform(detail, Actor.SUPPORTER).status()).as("公開チームでは本人として 200").isEqualTo(200);
        assertThat(perform(group, Actor.SUPPORTER).status()).as("公開チームでは本人として 200").isEqualTo(200);
    }

    @Test
    @DisplayName("PR-W2: 在籍を失い ADMIN ロールだけ残った者は、非公開チームの予約詳細・予約グループで部外者と同一の 404（公開チームでも部外者と同一。CMP-261225-0240 Q3）")
    void 在籍なしロール残存の管理者は上限で拒否() throws Exception {
        long ghostAdmin = 9_598_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000L);
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, ghostAdmin);
            MembershipTestHelper.insertUserRole(em, ghostAdmin, "ADMIN", fixture.teamId, null);
        });
        extraUserIds.add(ghostAdmin);
        for (String path : List.of("/api/v1/teams/{teamId}/reservations/" + reservationId,
                "/api/v1/teams/{teamId}/reservation-groups/" + groupId)) {
            ScopeContentMatrixTable.Route r = route(path);
            Response outsider = perform(r, Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
            Response ghost = performAs(r, ghostAdmin);
            assertThat(sameAsOutsider(ghost, outsider)).as("在籍なし ADMIN ロール残存は部外者と同一: %s vs %s", ghost, outsider)
                    .isTrue();
        }
        // CMP-261225-0240 Q3: 在籍のない人は公開チームでも予約の管理者として扱わない（上限とは別に、予約管理の門が在籍を要求する）
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        ScopeContentMatrixTable.Route detail = route("/api/v1/teams/{teamId}/reservations/" + reservationId);
        Response openGhost = performAs(detail, ghostAdmin);
        assertThat(sameAsOutsider(openGhost, perform(detail, Actor.OUTSIDER)))
                .as("公開チームでも在籍なし ADMIN ロール残存は部外者と同一: %s", openGhost).isTrue();
    }

    @Test
    @DisplayName("PR-W2: 在籍を失い ADMIN ロールだけ残った者は、管理者向けの読み取り経路（一覧・統計・臨時休業等）でも部外者と同一応答")
    void 在籍なしロール残存の管理者は管理者向け経路でも拒否() throws Exception {
        long ghostAdmin = 9_597_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000L);
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, ghostAdmin);
            MembershipTestHelper.insertUserRole(em, ghostAdmin, "ADMIN", fixture.teamId, null);
        });
        extraUserIds.add(ghostAdmin);
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        int checked = 0;
        for (ScopeContentMatrixTable.Route r : table.routes()) {
            if (!"STATUS:403".equals(r.expectationOf(ScopeContentMatrixTable.Viewer.MEMBER))) {
                continue;
            }
            Response outsider = perform(r, Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", r.id(), outsider).isTrue();
            Response ghost = performAs(r, ghostAdmin);
            assertThat(sameAsOutsider(ghost, outsider)).as("%s 在籍なし ADMIN ロール残存は部外者と同一: %s vs %s",
                    r.id(), ghost, outsider).isTrue();
            checked++;
        }
        assertThat(checked).as("管理者限定の経路が表に載っている").isGreaterThanOrEqualTo(12);
        // CMP-261225-0240 Q3: 公開チームでも、在籍のない人には管理者向けの経路を開かない（部外者と同じ拒否）
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        ScopeContentMatrixTable.Route list = route("/api/v1/teams/{teamId}/reservations");
        Response open = performAs(list, ghostAdmin);
        assertThat(sameAsOutsider(open, perform(list, Actor.OUTSIDER)))
                .as("公開チームでも在籍なし ADMIN ロール残存は部外者と同一: %s", open).isTrue();
    }

    @Test
    @DisplayName("PR-W2: 予約スロット一覧は上限を越える閲覧者に 1 件も返さず、権限あり（MEMBER 以上）には返す")
    void スロット一覧は上限を越える閲覧者に返さない() throws Exception {
        String path = "/api/v1/teams/{teamId}/reservation-slots?from=2026-04-01&to=2026-04-30";
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            assertThat(perform(route(path), actor).body()).as("権限あり %s にはスロットが見える", actor).contains("上限試練枠");
        }
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER,
                Actor.OTHER_ORG_MEMBER)) {
            assertThat(perform(route(path), actor).body()).as("権限なし %s にはスロットを返さない", actor)
                    .doesNotContain("上限試練枠");
        }
    }

    private ScopeContentMatrixTable.Route route(String path) {
        return new ScopeContentMatrixTable.Route("adhoc", "GET", path, java.util.Map.of(), java.util.Map.of());
    }

    /** 閲覧者区分に無い利用者（個別に作った利用者）として呼ぶ。 */
    private Response performAs(ScopeContentMatrixTable.Route route, long userId) throws Exception {
        String path = route.path().replace("{teamId}", String.valueOf(fixture.teamId));
        for (java.util.Map.Entry<String, String> p : route.params().entrySet()) {
            String value = p.getValue().startsWith("@") ? resolveParam(p.getKey(), p.getValue()) : p.getValue();
            path = path.replace("{" + p.getKey() + "}", value);
        }
        MvcResult result = mvc.perform(get(path).with(user(String.valueOf(userId)))).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            var error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }
}
