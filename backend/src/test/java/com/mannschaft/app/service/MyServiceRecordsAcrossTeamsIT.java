package com.mannschaft.app.service;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.entity.ServiceRecordSettingsEntity;
import com.mannschaft.app.service.repository.ServiceRecordRepository;
import com.mannschaft.app.service.repository.ServiceRecordSettingsRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamScopeFixture;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * F07.1 自分のサービス履歴（{@code GET /api/v1/service-records/me}）の全チーム横断（CMP-261224-1451。実 Security・実 MySQL）。
 *
 * <p>teamId を省くと、今在籍しているチームのうち共有が有効なチームの、本人の確定済みの記録だけを新しい順に返す。
 * SYSTEM_ADMIN は特別扱いしない。teamId を指定したときの従来の動作も固定する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.1 自分のサービス履歴（全チーム横断）")
class MyServiceRecordsAcrossTeamsIT extends AbstractMySqlIntegrationTest {

    private static final String ME = "/api/v1/service-records/me";
    private static final LocalDate BASE = LocalDate.of(2026, 4, 10);

    @Autowired private MockMvc mockMvc;
    @Autowired private ServiceRecordRepository recordRepository;
    @Autowired private ServiceRecordSettingsRepository settingsRepository;
    @Autowired private TeamService teamService;
    @Autowired private MembershipScopeQueryService membershipScopeQueryService;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;

    @BeforeEach
    void setUp() {
        fx = new TeamScopeFixture(em, null);
        fx.join(fx.member, fx.teamB, RoleKind.MEMBER);
        em.flush();
    }

    @Test
    @DisplayName("teamId 省略: 在籍する複数チームの本人の確定済みの記録を、チーム名付きで施術日の新しい順に 1 列で返す")
    void acrossTeams_newestFirstWithTeamName() throws Exception {
        share(fx.teamA, true);
        share(fx.teamB, true);
        Long oldA = persist(fx.teamA, fx.member, BASE);
        Long newB = persist(fx.teamB, fx.member, BASE.plusDays(2));
        Long midA = persist(fx.teamA, fx.member, BASE.plusDays(1));
        persist(fx.teamA, fx.member, BASE.plusDays(3), ServiceRecordStatus.DRAFT);
        persist(fx.teamA, fx.otherMember, BASE.plusDays(3));

        String body = body(fx.member, get(ME));
        assertThat(ids(body)).containsExactly(newB, midA, oldA);
        assertThat(total(body)).as("total も絞り込み後").isEqualTo(3);
        assertThat(JsonPath.<List<String>>read(body, "$.data[*].teamName"))
                .containsExactly(teamName(fx.teamB), teamName(fx.teamA), teamName(fx.teamA));
        assertThat(JsonPath.<List<String>>read(body, "$.data[*].memberName")).containsOnly("山田 太郎");
    }

    @Test
    @DisplayName("teamId 省略: 共有が無効なチーム・設定行が無いチームの記録は出さない")
    void acrossTeams_onlySharedTeams() throws Exception {
        Long mine = persist(fx.teamA, fx.member, BASE);
        persist(fx.teamB, fx.member, BASE);
        assertThat(ids(body(fx.member, get(ME)))).as("どちらも設定行なし").isEmpty();
        share(fx.teamA, true);
        assertThat(ids(body(fx.member, get(ME)))).as("B は設定行なし").containsExactly(mine);
        share(fx.teamB, false);
        assertThat(ids(body(fx.member, get(ME)))).as("B は無効").containsExactly(mine);
    }

    @Test
    @DisplayName("teamId 省略: 脱退したチームの記録は出さない（管理者のロールだけが残っていても同じ）")
    void acrossTeams_leftTeamIsExcluded() throws Exception {
        share(fx.teamA, true);
        share(fx.teamB, true);
        persist(fx.teamA, fx.member, BASE);
        Long stillB = persist(fx.teamB, fx.member, BASE);
        fx.leave(fx.member, fx.teamA);
        assertThat(ids(body(fx.member, get(ME)))).containsExactly(stillB);

        Long admins = persist(fx.teamA, fx.admin, BASE);
        assertThat(ids(body(fx.admin, get(ME)))).containsExactly(admins);
        fx.leave(fx.admin, fx.teamA);
        assertThat(ids(body(fx.admin, get(ME)))).isEmpty();
    }

    @Test
    @DisplayName("teamId 省略: 削除したチームの記録は出さない（削除しても在籍の行は残る）")
    void acrossTeams_deletedTeamIsExcluded() throws Exception {
        share(fx.teamA, true);
        share(fx.teamB, true);
        persist(fx.teamA, fx.member, BASE);
        Long aliveB = persist(fx.teamB, fx.member, BASE);
        teamService.deleteTeam(fx.teamA, fx.admin);
        em.flush();
        em.clear();
        assertThat(membershipScopeQueryService.findCurrentMembershipTeamIds(fx.member)).contains(fx.teamA);

        String body = body(fx.member, get(ME));
        assertThat(ids(body)).containsExactly(aliveB);
        assertThat(total(body)).isEqualTo(1);
    }

    @Test
    @DisplayName("teamId 省略: サポーターは公開側のチームの自分の記録を見られ、非公開チームになると見られない（在籍する SYSTEM_ADMIN のサポーターも同じ）")
    void acrossTeams_supporterAndContentCap() throws Exception {
        share(fx.teamA, true);
        Long systemAdminSupporter = fx.insertUser("運営", "六郎");
        MembershipTestHelper.insertUserRole(em, systemAdminSupporter, "SYSTEM_ADMIN", null, null);
        fx.join(systemAdminSupporter, fx.teamA, RoleKind.SUPPORTER);
        Long supporters = persist(fx.teamA, fx.supporter, BASE);
        Long systemAdmins = persist(fx.teamA, systemAdminSupporter, BASE);
        Long members = persist(fx.teamA, fx.member, BASE);
        assertThat(ids(body(fx.supporter, get(ME)))).containsExactly(supporters);
        assertThat(ids(body(systemAdminSupporter, get(ME)))).containsExactly(systemAdmins);

        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", fx.teamA).executeUpdate();
        em.clear();
        assertThat(ids(body(fx.supporter, get(ME)))).isEmpty();
        assertThat(ids(body(systemAdminSupporter, get(ME)))).as("SYSTEM_ADMIN を免除しない").isEmpty();
        assertThat(ids(body(fx.member, get(ME)))).as("正式メンバーは見られる").containsExactly(members);
    }

    @Test
    @DisplayName("teamId 省略: SYSTEM_ADMIN も一般と同じ。在籍チームの自分の記録だけが見え、在籍しないチームの記録は出ない")
    void acrossTeams_systemAdminIsNotSpecial() throws Exception {
        share(fx.teamA, true);
        Long mine = persist(fx.teamA, fx.systemAdminMember, BASE);
        persist(fx.teamA, fx.member, BASE);
        persist(fx.teamA, fx.systemAdmin, BASE);
        assertThat(ids(body(fx.systemAdminMember, get(ME)))).containsExactly(mine);
        assertThat(ids(body(fx.systemAdmin, get(ME)))).isEmpty();
    }

    @Test
    @DisplayName("並び: 同じ施術日は id の新しい順で、ページをまたいでも重複・欠落しない")
    void order_isStableAcrossPages() throws Exception {
        share(fx.teamA, true);
        share(fx.teamB, true);
        List<Long> created = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            created.add(persist(i % 2 == 0 ? fx.teamA : fx.teamB, fx.member, BASE));
        }
        List<Long> paged = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            String body = body(fx.member, get(ME).param("page", String.valueOf(page)).param("size", "10"));
            assertThat(total(body)).isEqualTo(25);
            paged.addAll(ids(body));
        }
        assertThat(paged).containsExactlyElementsOf(created.reversed());
        assertThat(ids(body(fx.member, get(ME)))).as("既定は 20 件").hasSize(20);
    }

    @Test
    @DisplayName("teamName: チームの照会は、記録とチームの数が増えても増えない")
    void teamName_noNPlusOne() throws Exception {
        share(fx.teamA, true);
        share(fx.teamB, true);
        persist(fx.teamA, fx.member, BASE);
        int one = teamSelects();
        assertThat(one).as("チーム名を引いている").isPositive();
        persist(fx.teamA, fx.member, BASE);
        persist(fx.teamB, fx.member, BASE);
        assertThat(teamSelects()).isEqualTo(one);
    }

    @Test
    @DisplayName("teamId 指定: 従来どおり、共有が有効ならそのチームの本人の確定済みだけ（脱退後も同じ）・無効なら 0 件。teamName も入る")
    void withTeamId_unchanged() throws Exception {
        share(fx.teamA, true);
        share(fx.teamB, true);
        Long mine = persist(fx.teamA, fx.member, BASE);
        persist(fx.teamA, fx.member, BASE, ServiceRecordStatus.DRAFT);
        persist(fx.teamA, fx.otherMember, BASE);
        persist(fx.teamB, fx.member, BASE);
        String body = body(fx.member, forTeam(fx.teamA));
        assertThat(ids(body)).containsExactly(mine);
        assertThat(JsonPath.<String>read(body, "$.data[0].teamName")).isEqualTo(teamName(fx.teamA));

        fx.leave(fx.member, fx.teamA);
        assertThat(ids(body(fx.member, forTeam(fx.teamA)))).as("脱退後の扱いは別課題").containsExactly(mine);
        assertThat(ids(body(fx.teamBAdmin, forTeam(fx.teamA)))).as("他人の記録は出ない").isEmpty();
        share(fx.teamA, false);
        assertThat(ids(body(fx.member, forTeam(fx.teamA)))).isEmpty();
    }

    private static MockHttpServletRequestBuilder forTeam(Long teamId) {
        return get(ME).param("teamId", teamId.toString());
    }

    private int teamSelects() throws Exception {
        em.flush();
        em.clear();
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            body(fx.member, get(ME));
            return (int) capture.capturedSqls().stream()
                    .filter(sql -> sql.toLowerCase().contains("from teams ")).count();
        }
    }

    private void share(Long teamId, boolean enabled) {
        ServiceRecordSettingsEntity settings = settingsRepository.findByTeamId(teamId)
                .orElseGet(() -> ServiceRecordSettingsEntity.builder().teamId(teamId).build());
        settings.update(enabled, false);
        settingsRepository.saveAndFlush(settings);
        em.clear();
    }

    private Long persist(Long teamId, Long memberUserId, LocalDate date) {
        return persist(teamId, memberUserId, date, ServiceRecordStatus.CONFIRMED);
    }

    private Long persist(Long teamId, Long memberUserId, LocalDate date, ServiceRecordStatus status) {
        Long id = recordRepository.saveAndFlush(ServiceRecordEntity.builder().teamId(teamId).memberUserId(memberUserId)
                .serviceDate(date).title("施術").status(status).build()).getId();
        em.clear();
        return id;
    }

    private String teamName(Long teamId) {
        return (String) em.createNativeQuery("SELECT name FROM teams WHERE id = :id")
                .setParameter("id", teamId).getSingleResult();
    }

    private String body(Long actor, MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mockMvc.perform(request.with(user(actor.toString()))).andReturn();
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(text).isEqualTo(200);
        return text;
    }

    private static List<Long> ids(String body) {
        return JsonPath.<List<Number>>read(body, "$.data[*].id").stream().map(Number::longValue).toList();
    }

    private static int total(String body) {
        return JsonPath.<Number>read(body, "$.meta.total").intValue();
    }
}
