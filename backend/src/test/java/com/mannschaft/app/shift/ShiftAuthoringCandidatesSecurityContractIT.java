package com.mannschaft.app.shift;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;



/** 候補専用APIの管理権限を実JWT・実フィルタ・実DBで検証する。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftAuthoringCandidatesSecurityContractIT extends AbstractMySqlIntegrationTest {
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper mapper;
    @Autowired
    private UserRepository users;
    @Autowired
    private TeamRepository teams;
    @Autowired
    private ShiftScheduleRepository schedules;
    @Autowired
    private AuthTokenService tokens;
    @Autowired
    private FeatureFlagRepository flags;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private com.mannschaft.app.shift.repository.ShiftRequestRepository requests;
    @Autowired
    private com.mannschaft.app.shift.repository.MemberAvailabilityDefaultRepository defaults;
    @Autowired
    private com.mannschaft.app.team.repository.TeamShiftSettingsRepository shiftSettings;
    @PersistenceContext
    private EntityManager em;
    private final Map<String, Long> actors = new LinkedHashMap<>();
    private Long teamId;
    private Long otherTeamId;
    private Long scheduleId;
    private static final LocalDate DATE = LocalDate.of(2026, 3, 2);

    @BeforeEach
    void 準備する() {
        teamId = team("候補の対象").getId();
        otherTeamId = team("候補の他チーム").getId();
        FeatureFlagTestSupport.enable(flags, cacheManager, "FEATURE_SHIFT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED");
        var settings = com.mannschaft.app.team.entity.TeamShiftSettingsEntity.createDefault(teamId);
        settings.updateDeputyViewToggles(true, true);
        shiftSettings.saveAndFlush(settings);
        for (String actor : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "DEPUTY_ADMIN_WITH_PERMISSION", "ROLES_ONLY_ADMIN",
                "MEMBER", "SUPPORTER", "OTHER_TEAM_ADMIN", "OUTSIDER")) {
            Long userId = users.save(UserEntity.builder()
                    .email("shift-parent-" + UUID.randomUUID() + "@example.com")
                    .lastName("親存在").firstName(actor).displayName(actor)
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                    .locale("ja").timezone("Asia/Tokyo").build()).getId();
            actors.put(actor, userId);
            if (!List.of("SYSTEM_ADMIN", "ROLES_ONLY_ADMIN", "OUTSIDER").contains(actor)) {
                Long memberTeamId = actor.equals("OTHER_TEAM_ADMIN") ? otherTeamId : teamId;
                MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, memberTeamId,
                        actor.equals("SUPPORTER") ? RoleKind.SUPPORTER : RoleKind.MEMBER);
            }
            switch (actor) {
                case "SYSTEM_ADMIN" -> MembershipTestHelper.insertUserRole(em, userId, actor, null, null);
                case "ADMIN", "DEPUTY_ADMIN" ->
                        MembershipTestHelper.insertUserRole(em, userId, actor, teamId, null);
                case "DEPUTY_ADMIN_WITH_PERMISSION" -> {
                    MembershipTestHelper.insertUserRole(em, userId, "DEPUTY_ADMIN", teamId, null);
                    MembershipTestHelper.grantTeamDeputyPermission(em, userId, teamId, "MANAGE_SHIFTS");
                }
                case "ROLES_ONLY_ADMIN" -> MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
                case "OTHER_TEAM_ADMIN" -> MembershipTestHelper.insertUserRole(em, userId, "ADMIN", otherTeamId, null);
                default -> { }
            }
        }
        em.flush();
        em.clear();
        scheduleId = schedules.saveAndFlush(ShiftScheduleEntity.builder().teamId(teamId)
                .title("候補表示").periodType(ShiftPeriodType.WEEKLY).status(ShiftScheduleStatus.COLLECTING)
                .startDate(DATE).endDate(DATE.plusDays(30)).createdBy(actors.get("ADMIN")).build()).getId();
    }
    @AfterEach
    void キャッシュを戻す() { FeatureFlagTestSupport.clearFlagCaches(cacheManager); }

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "DEPUTY_ADMIN_WITH_PERMISSION"})
    void 在籍する管理者だけが候補を読める(String actor) throws Exception {
        org.springframework.test.web.servlet.MvcResult result = mockMvc.perform(request(actor, scheduleId)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains("displayName");
    }
    @ParameterizedTest
    @ValueSource(strings = {"MEMBER", "DEPUTY_ADMIN", "SUPPORTER", "ROLES_ONLY_ADMIN"})
    void 管理権限のない所属者は拒否される(String actor) throws Exception {
        assertThat(mockMvc.perform(request(actor, scheduleId)).andReturn().getResponse().getStatus()).isEqualTo(403);
    }
    @ParameterizedTest
    @ValueSource(strings = {"SYSTEM_ADMIN", "OTHER_TEAM_ADMIN", "OUTSIDER"})
    void 部外者は不在と同じ応答になる(String actor) throws Exception {
        var existing = mockMvc.perform(request(actor, scheduleId)).andReturn().getResponse();
        var absent = mockMvc.perform(request(actor, 999999999L)).andReturn().getResponse();
        assertThat(existing.getStatus()).isEqualTo(404);
        assertThat(absent.getStatus()).isEqualTo(404);
        assertThat(existing.getContentAsString()).doesNotContain("Exception", "shift_requests", "SELECT ");
    }
    @Test
    void 未認証は401() throws Exception {
        assertThat(mockMvc.perform(get("/api/v1/shifts/schedules/{id}/authoring-candidates", scheduleId)
                .param("date", DATE.toString())).andReturn().getResponse().getStatus()).isEqualTo(401);
    }
    @Test
    void 離籍者と他チームの希望を混ぜず候補自身の表示名を返す() throws Exception {
        requests.save(com.mannschaft.app.shift.entity.ShiftRequestEntity.builder().scheduleId(scheduleId)
                .userId(actors.get("OTHER_TEAM_ADMIN")).slotDate(DATE).preference(ShiftPreference.PREFERRED).build());
        requests.save(com.mannschaft.app.shift.entity.ShiftRequestEntity.builder().scheduleId(scheduleId)
                .userId(actors.get("ROLES_ONLY_ADMIN")).slotDate(DATE).preference(ShiftPreference.PREFERRED).build());
        defaults.save(com.mannschaft.app.shift.entity.MemberAvailabilityDefaultEntity.builder()
                .userId(actors.get("MEMBER")).teamId(otherTeamId).dayOfWeek(1)
                .startTime(java.time.LocalTime.NOON).endTime(java.time.LocalTime.of(13, 0))
                .preference(ShiftPreference.PREFERRED).build());
        em.flush(); em.clear();
        var json = mapper.readTree(
                mockMvc.perform(request("ADMIN", scheduleId)).andReturn().getResponse().getContentAsString());
        assertThat(json.path("data").path("candidates")).hasSize(4);
        for (var candidate : json.path("data").path("candidates")) {
            assertThat(candidate.path("displayName").asText()).isIn("ADMIN", "DEPUTY_ADMIN", "DEPUTY_ADMIN_WITH_PERMISSION", "MEMBER");
            assertThat(candidate.path("dayPreference").isNull()).isTrue();
            assertThat(candidate.path("defaultAvailability").isNull()).isTrue();
        }
    }

    @Test
    void 開始日と終了日は選択でき日曜は曜日ゼロを読む() throws Exception {
        defaults.save(com.mannschaft.app.shift.entity.MemberAvailabilityDefaultEntity.builder()
                .userId(actors.get("MEMBER")).teamId(teamId).dayOfWeek(0)
                .startTime(java.time.LocalTime.of(20, 0)).endTime(java.time.LocalTime.of(23, 59))
                .preference(ShiftPreference.ABSOLUTE_REST).build());
        em.flush(); em.clear();
        for (LocalDate date : List.of(DATE, DATE.plusDays(30))) {
            assertThat(mockMvc.perform(request("ADMIN", scheduleId, date))
                    .andReturn().getResponse().getStatus()).isEqualTo(200);
        }
        var json = mapper.readTree(mockMvc.perform(request("ADMIN", scheduleId, DATE.plusDays(6))).andReturn().getResponse().getContentAsString());
        boolean found = false;
        for (var candidate : json.path("data").path("candidates")) {
            if (candidate.path("userId").longValue() == actors.get("MEMBER")) {
                assertThat(candidate.path("defaultAvailability").path("preference").asText()).isEqualTo("ABSOLUTE_REST");
                found = true;
            }
        }
        assertThat(found).isTrue();
    }

    @Test
    void 百人千枠でも照会は定数本である() throws Exception {
        for (int i = 0; i < 1000; i++) {
            em.persist(com.mannschaft.app.shift.entity.ShiftSlotEntity.builder().scheduleId(scheduleId)
                    .slotDate(DATE.plusDays(i % 31)).startTime(java.time.LocalTime.NOON)
                    .endTime(java.time.LocalTime.of(13, 0)).requiredCount(1).build());
        }
        int existing = (int) actors.keySet().stream().filter(a -> !List.of("SYSTEM_ADMIN", "ROLES_ONLY_ADMIN",
                "OUTSIDER", "OTHER_TEAM_ADMIN", "SUPPORTER").contains(a)).count();
        for (int i = existing; i < 100; i++) {
            Long id = users.save(UserEntity.builder().email("candidate-count-" + UUID.randomUUID() + "@example.com")
                    .lastName("候補").firstName("人数").displayName("人数" + i).status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
            MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            if (i == 9) {
                em.flush(); em.clear();
                firstCount = countQueries();
            }
        }
        em.flush(); em.clear();
        long hundred = countQueries();
        assertThat(firstCount).isPositive().isLessThanOrEqualTo(20);
        assertThat(hundred).isEqualTo(firstCount);
    }
    private long firstCount;
    private long countQueries() throws Exception {
        var stats = em.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
        assertThat(mockMvc.perform(request("ADMIN", scheduleId)).andReturn().getResponse().getStatus()).isEqualTo(200);
        em.clear();
        boolean prior = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true); stats.clear();
            assertThat(mockMvc.perform(request("ADMIN", scheduleId)).andReturn().getResponse().getStatus()).isEqualTo(200);
            return stats.getPrepareStatementCount();
        } finally { stats.setStatisticsEnabled(prior); }
    }
    private MockHttpServletRequestBuilder request(String actor, Long id) {
        return request(actor, id, DATE);
    }
    private MockHttpServletRequestBuilder request(String actor, Long id, LocalDate date) {
        return get("/api/v1/shifts/schedules/{id}/authoring-candidates", id).param("date", date.toString())
                .header("Authorization", "Bearer " + tokens.issueAccessToken(actors.get(actor),
                        actor.equals("SYSTEM_ADMIN") ? List.of("MEMBER", "SYSTEM_ADMIN") : List.of("MEMBER")));
    }
    private TeamEntity team(String name) {
        return teams.save(TeamEntity.builder().slug("candidate-" + UUID.randomUUID().toString().substring(0, 20))
                .name(name).visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build());
    }
}