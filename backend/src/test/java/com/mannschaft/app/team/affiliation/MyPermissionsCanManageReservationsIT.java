package com.mannschaft.app.team.affiliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.reservation.service.ReservationManageAccessGate;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261225-0240 — {@code GET /{teams|organizations}/{slug}/me/permissions} の {@code canManageReservations} が
 * 予約管理の門 {@link ReservationManageAccessGate#canManage(Long, Long)} と同じ値になることを実判定で固定する。
 *
 * <p>FE の予約管理の出し分けはこの値で行う。門は「ADMIN か MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN」かつ
 * 「在籍中の会員種別」なので、公開チームで在籍を失ってロールだけ残った ADMIN（親チーム上限で部外者扱いにならない）も
 * false になる（FE だけ true で BE が 403 になる食い違いを防ぐ）。予約はチームの機能なので、組織の応答は常に false。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-0240 me/permissions の canManageReservations（予約管理の門と一致）")
class MyPermissionsCanManageReservationsIT extends TeamAffiliationItSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ReservationManageAccessGate reservationManageAccessGate;

    private TeamFx team;
    private OrgFx org;

    @BeforeEach
    void setUp() {
        team = newTeam();
        org = newOrg();
    }

    private JsonNode me(String base, String slug, long actor) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/" + base + "/{slug}/me/permissions", slug)
                .with(user(String.valueOf(actor)))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private void assertFlag(String base, String slug, long actor, boolean expected, String label) throws Exception {
        JsonNode flag = me(base, slug, actor).path("canManageReservations");
        assertThat(flag.isBoolean()).as("%s: canManageReservations が応答に含まれる", label).isTrue();
        assertThat(flag.asBoolean()).as(label).isEqualTo(expected);
    }

    @Test
    @DisplayName("チーム: ADMIN と権限のある DEPUTY は true、権限のない DEPUTY・ロールだけ残った ADMIN・MEMBER・非所属は false で、門と一致する")
    void チームの区分() throws Exception {
        long admin = newUser();
        long deputyWithPermission = newUser();
        long deputyWithoutPermission = newUser();
        long roleOnlyAdmin = newUser();
        long member = newUser();
        long outsider = newUser();
        makeTeamAdmin(admin, team.id());
        makeTeamDeputy(deputyWithPermission, team.id());
        MembershipTestHelper.grantTeamDeputyPermission(em, deputyWithPermission, team.id(),
                ReservationManageAccessGate.MANAGE_RESERVATIONS);
        makeTeamDeputy(deputyWithoutPermission, team.id());
        // 在籍（memberships）を失ってロール（user_roles）だけが残った ADMIN。公開チームなので親チーム上限には掛からない。
        MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", team.id(), null);
        makeTeamMember(member, team.id());
        em.flush();
        em.clear();

        assertFlag("teams", team.slug(), admin, true, "ADMIN");
        assertFlag("teams", team.slug(), deputyWithPermission, true, "MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN");
        assertFlag("teams", team.slug(), deputyWithoutPermission, false, "MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN");
        assertFlag("teams", team.slug(), roleOnlyAdmin, false, "ロールだけ残った ADMIN（在籍なし）");
        assertFlag("teams", team.slug(), member, false, "MEMBER");
        assertFlag("teams", team.slug(), outsider, false, "非所属");

        for (long actor : new long[] {admin, deputyWithPermission, deputyWithoutPermission, roleOnlyAdmin, member,
                outsider}) {
            assertThat(me("teams", team.slug(), actor).path("canManageReservations").asBoolean())
                    .as("actor=%d: 門の canManage と一致", actor)
                    .isEqualTo(reservationManageAccessGate.canManage(actor, team.id()));
        }
    }

    @Test
    @DisplayName("組織: 予約はチームの機能なので、組織 ADMIN でも canManageReservations は false")
    void 組織は常にfalse() throws Exception {
        long admin = newUser();
        makeOrgAdmin(admin, org.id());
        em.flush();
        em.clear();

        assertFlag("organizations", org.slug(), admin, false, "組織 ADMIN");
    }
}
