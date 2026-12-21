package com.mannschaft.app.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.batch.BatchEndpointRegistry;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.gdpr.service.AccountPurgeService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowRecordEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowConfirmBatch;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverCommand;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverDetailQueryService;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverPersonalDataQueryService;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReferenceQuery;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverService;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltyLiftBatch;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltyRecomputeService;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltyService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** #3503 AC-18: 削除済み募集だけが残るときの欠席免除の入口を、実JWT・認可・MySQLで検証する。 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("欠席免除のスコープ契約")
class RecruitmentNoShowWaiverScopeContractIT extends AbstractMySqlIntegrationTest {

    private static final String RECRUITMENT_FLAG = "FEATURE_RECRUITMENT_ENABLED";
    private static final String WAIVER_PERMISSION = "MANAGE_RECRUITMENT_PENALTIES";
    private static final String EXISTING_PERMISSION = "MANAGE_CONTENT";
    private static final String RACE_WAIVER_REASON = "免除の事実を確認しました。".repeat(15);
    private static final Duration LOCK_WAIT = Duration.ofSeconds(15);
    private static final Duration WORKER_LIMIT = Duration.ofSeconds(30);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthTokenService authTokenService;

    @Autowired
    private RoleClaimResolver roleClaimResolver;

    @Autowired
    private StatusClaimResolver statusClaimResolver;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private RecruitmentListingRepository listingRepository;

    @Autowired
    private RecruitmentNoShowRecordRepository noShowRepository;

    @Autowired
    private RecruitmentPenaltySettingRepository settingRepository;

    @Autowired
    private RecruitmentUserPenaltyRepository penaltyRepository;

    @Autowired
    private FeatureFlagRepository featureFlagRepository;

    @Autowired
    private FeatureFlagService featureFlagService;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private ObjectMapper json;

    private Fixture fixture;
    private Delegation delegation;
    private Long legacyPenaltyId;
    private Long successorAdminId;
    private Long retiredAccountId;
    private Long followUpPenaltyId;

    @Autowired
    private UserService userService;

    @Autowired
    private AccountPurgeService accountPurgeService;

    @Autowired
    @Qualifier("purge-pool")
    private Executor purgeExecutor;
    private Long organizationId;
    private Long ownedExistingPermissionId;
    private final List<Long> createdPermissionGroups = new ArrayList<>();
    private Long localPenaltyId;
    private Long localSettingId;
    private final List<ExtraFact> extraFacts = new ArrayList<>();

    @Autowired
    private BatchEndpointRegistry batchRegistry;

    @Autowired
    private RecruitmentNoShowWaiverService waiverService;

    @Autowired
    private RecruitmentNoShowConfirmBatch noShowConfirmBatch;

    @Autowired
    private RecruitmentPenaltyService penaltyService;

    @Autowired
    private RecruitmentPenaltyLiftBatch penaltyLiftBatch;

    @Autowired
    private RecruitmentPenaltyRecomputeService penaltyRecomputeService;

    @Autowired
    @Qualifier("event-pool")
    private ThreadPoolTaskExecutor eventExecutor;

    @Autowired
    private Clock utcClock;

    private final List<Long> repeatAlertFixtureUsers = new ArrayList<>();
    private final List<Long> newlyAppliedPenaltyIds = new ArrayList<>();
    private boolean extendedFixture;
    private Object waiverEligibility;
    private RecruitmentPenaltyService penaltyServiceTarget;
    private WaiverTestClock waiverTestClock;

    @Autowired
    private RecruitmentNoShowWaiverRepository waiverRepository;

    @Autowired
    private RecruitmentNoShowWaiverDetailQueryService detailQueries;

    @Autowired
    private RecruitmentNoShowWaiverReferenceQuery references;

    @Autowired
    private RecruitmentNoShowWaiverPersonalDataQueryService personalData;

    @Test
    @DisplayName("AC-18: 削除済み自チーム募集の欠席を他チーム発動の全体ペナルティから扱える")
    void archivedOwnListingsRemainReachable() throws Exception {
        fixture = transactions().execute(status -> createFixture());
        evictRecruitmentFlag();
        assertThat(featureFlagService.isEnabled(RECRUITMENT_FLAG)).isTrue();
        String authorization = "Bearer " + authTokenService.issueAccessToken(fixture.adminId(),
                roleClaimResolver.resolveRoles(fixture.adminId()),
                statusClaimResolver.isPendingParentalConsent(fixture.adminId()));

        mockMvc.perform(post("/api/v1/recruitment-listings/{id}/archive", fixture.listingId())
                        .header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isNoContent());

        assertThat(listingRepository.findArchivedScopeById(fixture.listingId())).isPresent();
        RecruitmentNoShowRecordEntity archivedRecord = noShowRepository.findById(fixture.recordId()).orElseThrow();
        assertThat(archivedRecord.isConfirmed()).isTrue();
        assertThat(archivedRecord.isDisputed()).isFalse();
        assertThat(archivedRecord.getDisputeResolution()).isNull();
        RecruitmentUserPenaltyEntity penalty = penaltyRepository.findById(fixture.penaltyId()).orElseThrow();
        assertThat(penalty.isActive()).isTrue();
        assertThat(penalty.getScopeType()).isEqualTo(RecruitmentScopeType.GLOBAL);
        assertThat(penalty.getTriggeredBySettingId()).isEqualTo(fixture.settingId());
        assertThat(settingRepository.findById(fixture.settingId()).orElseThrow().getScopeId())
                .isEqualTo(fixture.otherTeamId());
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM recruitment_user_penalties WHERE user_id = ?", Long.class, fixture.targetId()))
                .isEqualTo(1L);

        mockMvc.perform(get("/api/v1/scopes/TEAM/{scopeId}/no-shows", fixture.teamId()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/scopes/TEAM/{scopeId}/no-shows", fixture.teamId())
                        .header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.total").value(0));

        mockMvc.perform(get("/api/v1/scopes/TEAM/{scopeId}/no-show-waiver-anchors", fixture.teamId())
                        .header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.total").value(1))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].anchorRecordId").value(fixture.recordId()));

        String waiver = waiverPath(fixture.teamId(), fixture.recordId());
        mockMvc.perform(get(waiver + "/candidates").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].noShowRecordId").value(fixture.recordId()));
        String fingerprint = preview(fixture.teamId(), fixture.recordId(), authorization);
        mockMvc.perform(post(waiver).header(HttpHeaders.AUTHORIZATION, authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(fingerprint, "x".repeat(150))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome").value("LIFTED"))
                .andExpect(jsonPath("$.data.selectedCount").value(1));
        assertThat(waiverCount()).isEqualTo(1L);
        assertThat(listingRepository.findArchivedScopeById(fixture.listingId())).isPresent();
        var factAfter = noShowRepository.findById(fixture.recordId()).orElseThrow();
        assertThat(factAfter.isConfirmed()).isTrue();
        assertThat(factAfter.getDisputeResolution()).isNull();
        assertThat(penaltyRepository.findById(fixture.penaltyId()).orElseThrow().getLiftReason())
                .isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
    }

    @Test
    @DisplayName("AC-01/04/05/06: 自スコープで選んだ記録は欠席の事実を変えずに一度だけ免除を確定できる")
    void commitsOnlyTheSelectedFactAndRejectsStaleReplay() throws Exception {
        startFixture();
        String auth = authorization(fixture.adminId());
        String base = waiverPath(fixture.teamId(), fixture.recordId());
        mockMvc.perform(get(base + "/candidates").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].noShowRecordId").value(fixture.recordId()));
        String preview = preview(fixture.teamId(), fixture.recordId(), auth);
        mockMvc.perform(post(base).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(preview, "a".repeat(149))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post(base).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(preview, "a".repeat(4097))))
                .andExpect(status().isBadRequest());
        assertNoWaiver();

        String reason = "a".repeat(148) + "\n" + Character.toString(0x1F680);
        var result = mockMvc.perform(post(base).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(preview, " \t" + reason + "\n ")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome").value("LIFTED"))
                .andExpect(jsonPath("$.data.selectedCount").value(1))
                .andReturn();
        var data = json.readTree(result.getResponse().getContentAsString()).get("data");
        assertThat(data.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("operationId", "selectedCount", "outcome");
        UUID operationId = UUID.fromString(data.get("operationId").asText());
        assertThat(operationId.version()).isEqualTo(7);

        var updated = penaltyRepository.findById(fixture.penaltyId()).orElseThrow();
        assertThat(updated.getLiftReason()).isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
        assertThat(updated.getLiftedBy()).isEqualTo(fixture.adminId());
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waivers
                WHERE id = UNHEX(REPLACE(?, '-', '')) AND target_user_id = ? AND scope_type = 'TEAM'
                    AND scope_id = ? AND actor_user_id = ? AND actual_lift = TRUE
                    AND qualifying_release = FALSE AND repeat_alert_requested = FALSE
                """, Long.class, operationId.toString(), fixture.targetId(), fixture.teamId(), fixture.adminId()))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT reason FROM recruitment_no_show_waivers WHERE id = UNHEX(REPLACE(?, '-', ''))
                """, String.class, operationId.toString())).isEqualTo(reason);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records l
                WHERE l.waiver_id = UNHEX(REPLACE(?, '-', '')) AND l.no_show_record_id = ?
                """, Long.class, operationId.toString(), fixture.recordId())).isEqualTo(1L);
        var system = detailQueries.findForSystem(operationId, true).orElseThrow();
        assertThat(system.penalties()).singleElement().satisfies(evidence -> {
            assertThat(evidence.penaltyId()).isEqualTo(fixture.penaltyId());
            assertThat(evidence.triggerScopeType()).isEqualTo(RecruitmentScopeType.TEAM);
            assertThat(evidence.triggerScopeId()).isEqualTo(fixture.otherTeamId());
            assertThat(evidence.windowDays()).isEqualTo(180);
            assertThat(evidence.countBefore()).isEqualTo(1L);
            assertThat(evidence.countAfter()).isZero();
        });
        var masked = detailQueries.findForTarget(operationId, fixture.targetId(), false).orElseThrow();
        assertThat(masked.reason()).isNull();
        assertThat(masked.reasonErased()).isTrue();
        assertThat(masked.selectedNoShows()).singleElement()
                .satisfies(record -> assertThat(record.noShowRecordId()).isEqualTo(fixture.recordId()));
        assertThat(detailQueries.findForTarget(operationId, fixture.adminId(), true)).isEmpty();
        assertThat(references.findTargetResultReferences(fixture.targetId(), List.of(fixture.recordId())))
                .containsKey(fixture.recordId());
        assertThat(references.findTargetResultReferences(fixture.adminId(), List.of(fixture.recordId()))).isEmpty();
        assertThat(personalData.collectPersonalData(fixture.targetId())).singleElement().satisfies(exported ->
                assertThat(exported).containsOnlyKeys("operationId", "createdAt", "scopeType", "scopeId",
                        "selectedCount", "outcome", "selectedNoShows"));
        assertThat(personalData.collectPersonalData(fixture.adminId())).isEmpty();

        var original = noShowRepository.findById(fixture.recordId()).orElseThrow();
        assertThat(original.isConfirmed()).isTrue();
        assertThat(original.isDisputed()).isFalse();
        assertThat(original.getDisputeResolution()).isNull();
        assertThat(noShowRepository.countConfirmedNoShowsForPenalty(fixture.targetId(), 180, true,
                "TEAM", fixture.otherTeamId(), ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now()))).isZero();

        mockMvc.perform(post(base).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(preview, reason)))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/scopes/TEAM/{scopeId}/penalties/{penaltyId}/lift",
                        fixture.teamId(), fixture.penaltyId()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        assertThat(waiverCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("AC-02/04: 対象外の記録や不正な選択を含む要求は全体を拒否する")
    void rejectsInvalidSelectionsWithoutChangingThePenalty() throws Exception {
        startFixture();
        String auth = authorization(fixture.adminId());
        String base = waiverPath(fixture.teamId(), fixture.recordId());
        for (String ids : List.of("[]", "null", "[0]", "[null]",
                "[" + fixture.recordId() + "," + fixture.recordId() + "]",
                "[" + fixture.recordId() + ", " + Long.MAX_VALUE + "]",
                "[\"" + fixture.recordId() + "\"]", "[" + fixture.recordId() + ".25]")) {
            mockMvc.perform(post(base + "/preview").header(HttpHeaders.AUTHORIZATION, auth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"selectedNoShowIds\":" + ids + "}"))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(get(waiverPath(fixture.teamId(), Long.MAX_VALUE) + "/candidates")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(waiverPath(fixture.otherTeamId(), fixture.recordId()) + "/candidates")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE recruitment_no_show_records SET confirmed = FALSE WHERE id = ?", fixture.recordId());
        mockMvc.perform(get(base + "/candidates").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        assertNoWaiver();
    }

    @Test
    @DisplayName("AC-03: 明示したスコープで、権限を持つ補佐・スコープ管理者・SYSTEMだけが免除できる")
    void requiresAnActualDeputyRoleForPermissionGroupAccess() throws Exception {
        startFixture();
        delegation = transactions().execute(status -> createDelegation(ScopeType.TEAM, fixture.teamId()));
        String anchors = "/api/v1/scopes/TEAM/" + fixture.teamId() + "/no-show-waiver-anchors";
        for (Long granted : List.of(fixture.adminId(), delegation.grantedDeputy(), delegation.system())) {
            mockMvc.perform(get(anchors).header(HttpHeaders.AUTHORIZATION, authorization(granted)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.meta.total").value(1));
        }
        for (Long denied : List.of(delegation.ungrantedDeputy(), delegation.grantedMember(), delegation.outsider())) {
            String auth = authorization(denied);
            mockMvc.perform(get(anchors).header(HttpHeaders.AUTHORIZATION, auth))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(waiverPath(fixture.teamId(), fixture.recordId()))
                            .header(HttpHeaders.AUTHORIZATION, auth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(confirmBody("0".repeat(64), "x".repeat(150))))
                    .andExpect(status().isForbidden());
        }
        String other = waiverPath(fixture.otherTeamId(), fixture.recordId()) + "/candidates";
        String absent = waiverPath(fixture.otherTeamId(), Long.MAX_VALUE) + "/candidates";
        String system = authorization(delegation.system());
        mockMvc.perform(get(other).header(HttpHeaders.AUTHORIZATION, system))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(absent).header(HttpHeaders.AUTHORIZATION, system))
                .andExpect(status().isNotFound());
        assertNoWaiver();
    }

    @Test
    @DisplayName("AC-03/04: 組織から委任された権限は明示した組織に限って有効")
    void delegatesOrganizationWaiverWithoutSharingDataAcrossTheTeam() throws Exception {
        startFixture();
        String slug = "c09-waiver-" + UUID.randomUUID().toString().substring(0, 14);
        organizationId = transactions().execute(status -> {
            var organization = OrganizationEntity.builder().name(slug).slug(slug)
                    .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PUBLIC)
                    .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build();
            entityManager.persist(organization);
            MembershipTestHelper.insertMembership(entityManager, fixture.adminId(),
                    ScopeType.ORGANIZATION, organization.getId(), RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(entityManager, fixture.adminId(), "ADMIN", null, organization.getId());
            return organization.getId();
        });
        var organizationFact = addFact(RecruitmentScopeType.ORGANIZATION, organizationId, true, 26);
        delegation = transactions().execute(status -> createDelegation(ScopeType.ORGANIZATION, organizationId));
        delegateOrganizationWaiverThroughApi(slug, delegation);

        String route = "/api/v1/scopes/ORGANIZATION/" + organizationId;
        for (Long granted : List.of(fixture.adminId(), delegation.grantedDeputy(), delegation.system())) {
            mockMvc.perform(get(route + "/no-show-waiver-anchors").header(HttpHeaders.AUTHORIZATION, authorization(granted)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].anchorRecordId").value(organizationFact.recordId()));
        }
        for (Long denied : List.of(delegation.ungrantedDeputy(), delegation.grantedMember(), delegation.outsider())) {
            mockMvc.perform(get(route + "/no-show-waiver-anchors").header(HttpHeaders.AUTHORIZATION, authorization(denied)))
                    .andExpect(status().isForbidden());
        }
        String actor = authorization(delegation.grantedDeputy());
        mockMvc.perform(get(route + "/no-shows/" + fixture.recordId() + "/waivers/candidates")
                        .header(HttpHeaders.AUTHORIZATION, actor))
                .andExpect(status().isNotFound());
        String path = route + "/no-shows/" + organizationFact.recordId() + "/waivers";
        var response = mockMvc.perform(post(path + "/preview").header(HttpHeaders.AUTHORIZATION, actor)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                                Map.of("selectedNoShowIds", List.of(organizationFact.recordId())))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value("LIFTED")).andReturn();
        String fingerprint = json.readTree(response.getResponse().getContentAsString())
                .get("data").get("previewFingerprint").asText();
        String body = json.writeValueAsString(Map.of("selectedNoShowIds", List.of(organizationFact.recordId()),
                "reason", "x".repeat(150), "previewFingerprint", fingerprint));
        mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, actor)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value("LIFTED"));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waivers
                WHERE target_user_id = ? AND actor_user_id = ? AND scope_type = 'ORGANIZATION' AND scope_id = ?
                """, Long.class, fixture.targetId(), delegation.grantedDeputy(), organizationId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, fixture.recordId())).isZero();
    }

    @Test
    @DisplayName("AC-08: 同じ欠席記録を同時に確定しても免除は1件だけ保存される")
    void concurrentConfirmationsProduceOneLinkAndOneOutcome() throws Exception {
        startFixture();
        String auth = authorization(fixture.adminId());
        String preview = preview(fixture.teamId(), fixture.recordId(), auth);
        String body = confirmBody(preview, "x".repeat(150));
        String path = waiverPath(fixture.teamId(), fixture.recordId());
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Callable<Integer> request = () -> {
                start.await(10, TimeUnit.SECONDS);
                return mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                        .andReturn().getResponse().getStatus();
            };
            var first = executor.submit(request);
            var second = executor.submit(request);
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(waiverCount()).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, fixture.recordId())).isEqualTo(1L);
    }

    @Test
    @DisplayName("AC-10: 旧手動解除は格納時のUTCで判定し、新しい解除は拒否時にロールバックする")
    void readsLegacyManualRateFromUtcAndRollsBackBeforeRetry() throws Exception {
        startFixture();
        String auth = authorization(fixture.adminId());
        String base = waiverPath(fixture.teamId(), fixture.recordId());
        String preview = preview(fixture.teamId(), fixture.recordId(), auth);
        jdbc.update("""
                INSERT INTO recruitment_user_penalties
                  (user_id, scope_type, scope_id, penalty_type, triggered_by_setting_id,
                   triggered_no_show_count, started_at, expires_at, lifted_at, lifted_by, lift_reason, created_at)
                VALUES (?, 'TEAM', ?, 'NO_SHOW', ?, 3,
                   UTC_TIMESTAMP(6) - INTERVAL 3 DAY, UTC_TIMESTAMP(6) + INTERVAL 1 DAY,
                   UTC_TIMESTAMP(6) - INTERVAL 23 HOUR, ?, 'ADMIN_MANUAL', UTC_TIMESTAMP(6) - INTERVAL 3 DAY)
                """, fixture.targetId(), fixture.otherTeamId(), fixture.settingId(), fixture.adminId());
        legacyPenaltyId = jdbc.queryForObject("""
                SELECT id FROM recruitment_user_penalties
                WHERE user_id = ? AND lifted_by = ? AND lift_reason = 'ADMIN_MANUAL'
                """, Long.class, fixture.targetId(), fixture.adminId());
        Long rawUtcMicros = jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', lifted_at)
                FROM recruitment_user_penalties WHERE id = ?
                """, Long.class, legacyPenaltyId);
        assertThat(penaltyRepository.findLatestLegacyManualLiftMicros(fixture.targetId(), fixture.adminId()))
                .isEqualTo(rawUtcMicros);

        String body = confirmBody(preview, "x".repeat(4096));
        mockMvc.perform(post(base).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests());
        assertNoWaiver();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, fixture.recordId())).isZero();

        jdbc.update("""
                UPDATE recruitment_user_penalties SET lifted_at = UTC_TIMESTAMP(6) - INTERVAL 25 HOUR
                WHERE id = ?
                """, legacyPenaltyId);
        mockMvc.perform(post(base).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value("LIFTED"));
        assertThat(waiverCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("AC-05: 試算フィンガープリントの形式不正は400、形式が有効でも古くなった試算は409を返す")
    void distinguishesMalformedFromStaleFingerprints() throws Exception {
        startFixture();
        String auth = authorization(fixture.adminId());
        String path = waiverPath(fixture.teamId(), fixture.recordId());
        var payload = json.createObjectNode();
        payload.putArray("selectedNoShowIds").add(fixture.recordId());
        payload.put("reason", "x".repeat(150));
        var missing = payload.deepCopy();
        var explicitNull = payload.deepCopy().putNull("previewFingerprint");
        var malformed = payload.deepCopy().put("previewFingerprint", "invalid");
        var numericFingerprint = payload.deepCopy().put("previewFingerprint", new BigInteger("1".repeat(64)));
        var numericReason = payload.deepCopy().put("previewFingerprint", "0".repeat(64))
                .put("reason", new BigInteger("1".repeat(150)));
        for (var invalid : List.of(missing, explicitNull, malformed, numericFingerprint, numericReason)) {
            mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(invalid)))
                    .andExpect(status().isBadRequest());
        }
        payload.put("previewFingerprint", "0".repeat(64));
        mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(payload)))
                .andExpect(status().isConflict());
        assertNoWaiver();
    }

    @Test
    @DisplayName("AC-09/12: 外部RRへの書き込みは失敗し、外部RCのロールバックで処分変更・免除履歴・リンクが取り消される")
    void checksActualIsolationAndRollsBackCompleteWaiver() throws Exception {
        startFixture();
        String fingerprint = preview(fixture.teamId(), fixture.recordId(), authorization(fixture.adminId()));
        var command = new RecruitmentNoShowWaiverCommand(fixture.adminId(), RecruitmentScopeType.TEAM,
                fixture.teamId(), fixture.recordId(), List.of(fixture.recordId()), "x".repeat(150),
                fingerprint, "C09 Waiver");

        for (int level : List.of(TransactionDefinition.ISOLATION_DEFAULT, TransactionDefinition.ISOLATION_REPEATABLE_READ)) {
            var outside = transactions();
            outside.setIsolationLevel(level);
            assertThatThrownBy(() -> outside.execute(status -> waiverService.confirm(command)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("read-write READ_COMMITTED");
        }
        var readOnly = transactions();
        readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        readOnly.setReadOnly(true);
        assertThatThrownBy(() -> readOnly.execute(status -> waiverService.confirm(command)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read-write READ_COMMITTED");
        assertNoWaiver();

        var writable = transactions();
        writable.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        writable.executeWithoutResult(status -> {
            assertThat(waiverService.confirm(command).outcome()).isEqualTo(RecruitmentNoShowWaiverOutcome.LIFTED);
            assertThat(waiverCount()).isEqualTo(1L);
            status.setRollbackOnly();
        });
        assertNoWaiver();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, fixture.recordId())).isZero();
    }

    @Test
    @DisplayName("AC-12: 免除原本の実INSERT失敗で、先に実行した処分のCAS更新もロールバックする")
    void authoritativeInsertFailureRollsBackPenaltyAndDoesNotDeliver() throws Exception {
        startFixture();
        String fingerprint = preview(fixture.teamId(), fixture.recordId(), authorization(fixture.adminId()));
        var command = new RecruitmentNoShowWaiverCommand(fixture.adminId(), RecruitmentScopeType.TEAM,
                fixture.teamId(), fixture.recordId(), List.of(fixture.recordId()), "x".repeat(150),
                fingerprint, "C09 Waiver");
        String trigger = "c09_waiver_insert_failure_" + fixture.targetId();
        jdbc.execute("""
                CREATE TRIGGER %s BEFORE INSERT ON recruitment_no_show_waivers FOR EACH ROW
                BEGIN
                  IF NEW.target_user_id = %d AND NEW.scope_type = 'TEAM' AND NEW.scope_id = %d THEN
                    IF NOT EXISTS (
                        SELECT 1 FROM recruitment_user_penalties
                        WHERE id = %d AND lifted_by = %d AND lift_reason = 'NO_SHOW_WAIVER'
                    ) THEN
                      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'C09 expected the waiver CAS before the header';
                    END IF;
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'C09 fixture rejects authoritative waiver insert';
                  END IF;
                END
                """.formatted(trigger, fixture.targetId(), fixture.teamId(), fixture.penaltyId(), fixture.adminId()));
        try {
            assertThatThrownBy(() -> waiverService.confirm(command))
                    .hasRootCauseMessage("C09 fixture rejects authoritative waiver insert");
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
        }

        assertNoWaiver();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, fixture.recordId())).isZero();
        await().during(Duration.ofMillis(400)).atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM notifications WHERE source_id = ?
                          AND source_type IN ('RECRUITMENT_WAIVER_RESULT', 'RECRUITMENT_WAIVER_REPEAT_ALERT')
                        """, Long.class, fixture.recordId())).isZero());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-01/02/04/07: 集計対象の欠席事実だけがAの局所処分とGLOBAL処分の結果を変える")
    void calculatesLocalAndGlobalUsingTheStoredTrigger(boolean withLocalPenalty) throws Exception {
        startFixture();
        var second = addTeamFact(fixture.teamId(), true, 26);
        var third = addTeamFact(fixture.teamId(), true, 27);
        var foreign = addTeamFact(fixture.otherTeamId(), true, 28);
        var outsideWindow = addTeamFact(fixture.teamId(), true, 181 * 24);
        if (withLocalPenalty) {
            addOwnLocalPenalty();
        }
        String auth = authorization(fixture.adminId());
        String path = waiverPath(fixture.teamId(), fixture.recordId());
        var candidates = mockMvc.perform(get(path + "/candidates").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andReturn();
        var ids = new ArrayList<Long>();
        for (var row : json.readTree(candidates.getResponse().getContentAsString()).get("data")) {
            ids.add(row.get("noShowRecordId").asLong());
        }
        assertThat(ids).containsExactlyInAnyOrder(fixture.recordId(), second.recordId(), third.recordId());
        assertThat(ids).doesNotContain(foreign.recordId(), outsideWindow.recordId());
        for (Long invalid : List.of(foreign.recordId(), outsideWindow.recordId())) {
            mockMvc.perform(post(path + "/preview").header(HttpHeaders.AUTHORIZATION, auth)
                            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                                    Map.of("selectedNoShowIds", List.of(fixture.recordId(), invalid)))))
                    .andExpect(status().isBadRequest());
        }

        String outcome = withLocalPenalty ? "LIFTED_WITH_REMAINING_RESTRICTION" : "CONTINUES";
        String fingerprint = preview(fixture.teamId(), fixture.recordId(), auth, outcome);
        mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(fingerprint, "x".repeat(150))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome").value(outcome));
        assertThat(penaltyRepository.findById(fixture.penaltyId()).orElseThrow().getLiftedAt()).isNull();
        if (withLocalPenalty) {
            assertThat(penaltyRepository.findById(localPenaltyId).orElseThrow().getLiftReason())
                    .isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
        }
        assertThat(waiverCount()).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id IN (?, ?, ?, ?)
                """, Long.class, second.recordId(), third.recordId(), foreign.recordId(), outsideWindow.recordId()))
                .isZero();
        if (!withLocalPenalty) {
            String nextFingerprint = preview(fixture.teamId(), second.recordId(), auth);
            String nextBody = json.writeValueAsString(Map.of("selectedNoShowIds", List.of(second.recordId()),
                    "previewFingerprint", nextFingerprint, "reason", "x".repeat(150)));
            mockMvc.perform(post(waiverPath(fixture.teamId(), second.recordId())).header(HttpHeaders.AUTHORIZATION, auth)
                            .contentType(MediaType.APPLICATION_JSON).content(nextBody))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value("LIFTED"));
            assertThat(waiverCount()).isEqualTo(2L);
        }
    }

    @Test
    @DisplayName("AC-07/09: 欠席確定バッチは対象者のロック待機後に免除による除外を反映する")
    void manualBatchRegistryRecountsAfterWaitingForWaiverCommit() throws Exception {
        startFixture();
        jdbc.update("UPDATE recruitment_penalty_settings SET threshold_count = 2 WHERE id = ?", fixture.settingId());
        var pending = addTeamFact(fixture.otherTeamId(), false, 26);
        String auth = authorization(fixture.adminId());
        String fingerprint = preview(fixture.teamId(), fixture.recordId(), auth);
        var command = new RecruitmentNoShowWaiverCommand(fixture.adminId(), RecruitmentScopeType.TEAM,
                fixture.teamId(), fixture.recordId(), List.of(fixture.recordId()), "x".repeat(150),
                fingerprint, "C09 Waiver");
        var writable = transactions();
        writable.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var waiter = writable.execute(status -> {
                assertThat(waiverService.confirm(command).outcome()).isEqualTo(RecruitmentNoShowWaiverOutcome.LIFTED);
                var candidate = executor.submit(() -> batchRegistry.invoke("recruitment-no-show-confirm-hourly"));
                await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM information_schema.processlist
                        WHERE id <> CONNECTION_ID() AND UPPER(info) LIKE 'SELECT%FROM USERS%FOR UPDATE%'
                          AND info LIKE CONCAT('%id = ', ?, '%')
                        """, Long.class, fixture.targetId())).isGreaterThanOrEqualTo(1L));
                return candidate;
            });
            waiter.get(20, TimeUnit.SECONDS);
        }

        assertThat(noShowRepository.findById(pending.recordId()).orElseThrow().isConfirmed()).isTrue();
        var history = penaltyRepository.findByUserIdOrderByCreatedAtDesc(fixture.targetId());
        assertThat(history).singleElement().satisfies(penalty -> {
            assertThat(penalty.getId()).isEqualTo(fixture.penaltyId());
            assertThat(penalty.getLiftReason()).isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
        });
        assertThat(waiverCount()).isEqualTo(1L);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    @DisplayName("AC-11: 条件を満たす解除の3回目から反復通知を要求し、履歴取得件数に上限を設ける")
    void marksEveryQualifyingOperationFromTheThird(int pastOperations) throws Exception {
        startFixture();
        jdbc.update("UPDATE recruitment_penalty_settings SET threshold_count = 1 WHERE id = ?", fixture.settingId());
        var now = Instant.now();
        for (int i = 0; i < pastOperations; i++) {
            waiverRepository.saveAndFlush(RecruitmentNoShowWaiverEntity.builder()
                    .actorUserId(fixture.adminId()).targetUserId(fixture.targetId())
                    .scopeType(RecruitmentScopeType.TEAM).scopeId(fixture.teamId()).scopeClosureGeneration(0)
                    .createdAt(now.minus(2L + i, ChronoUnit.DAYS)).reason("x".repeat(150)).selectedCount(1)
                    .outcome(RecruitmentNoShowWaiverOutcome.LIFTED).actualLift(true).qualifyingRelease(true)
                    .priorQualifyingCount(0).repeatAlertRequested(false).penaltyEvidence(List.of()).build());
        }
        String auth = authorization(fixture.adminId());
        String fingerprint = preview(fixture.teamId(), fixture.recordId(), auth);
        var result = mockMvc.perform(post(waiverPath(fixture.teamId(), fixture.recordId()))
                        .header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(fingerprint, "x".repeat(150))))
                .andExpect(status().isOk()).andReturn();
        UUID operation = UUID.fromString(json.readTree(result.getResponse().getContentAsString())
                .get("data").get("operationId").asText());
        var system = detailQueries.findForSystem(operation, true).orElseThrow();
        assertThat(system.qualifyingRelease()).isTrue();
        assertThat(system.priorQualifyingCount()).isEqualTo(Math.min(3, pastOperations));
        assertThat(system.repeatAlertRequested()).isEqualTo(pastOperations >= 2);
        assertThat(references.findRequestedRepeatAlertReferences(List.of(fixture.recordId())).containsKey(fixture.recordId()))
                .isEqualTo(pastOperations >= 2);
    }

    @Test
    @DisplayName("AC-07/10/11: 適格な新しい欠席で再発動し、別スコープの制限と実反復配送を適用する")
    void reactivatesForNewFactsAndDeliversRepeatAlertsOnThirdAndFourthConfirmations() throws Exception {
        startExtendedFixture();
        addOwnLocalPenalty();
        transactions().executeWithoutResult(status -> {
            MembershipTestHelper.insertMembership(entityManager, fixture.adminId(), ScopeType.TEAM,
                    fixture.otherTeamId(), RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(entityManager, fixture.adminId(), "ADMIN",
                    fixture.otherTeamId(), null);
            for (int index = 0; index < 3; index++) {
                Long systemAdmin = insertUser();
                repeatAlertFixtureUsers.add(systemAdmin);
                MembershipTestHelper.insertUserRole(entityManager, systemAdmin, "SYSTEM_ADMIN", null, null);
            }
            jdbc.update("UPDATE users SET deleted_at = UTC_TIMESTAMP(6) WHERE id = ?", repeatAlertFixtureUsers.getLast());
            jdbc.update("UPDATE recruitment_penalty_settings SET threshold_count = 1 WHERE id IN (?, ?)",
                    fixture.settingId(), localSettingId);
        });
        List<Long> expectedSystemUsers = activeSystemAdminIds();
        assertThat(expectedSystemUsers).contains(repeatAlertFixtureUsers.get(0), repeatAlertFixtureUsers.get(1))
                .doesNotContain(repeatAlertFixtureUsers.getLast());

        Instant firstCutoff = Instant.now().truncatedTo(ChronoUnit.MICROS);
        setWaiverClock(firstCutoff);
        String auth = authorization(fixture.adminId());
        String firstPreview = preview(fixture.teamId(), fixture.recordId(), auth);
        UUID firstOperation = operationId(submitPreviewedWaiver(fixture.teamId(), fixture.recordId(), auth, firstPreview, 200));
        assertThat(waiverCount()).isEqualTo(1L);
        assertThat(waiverLinkCount(fixture.recordId())).isEqualTo(1L);
        assertThat(penaltyRepository.findAllById(List.of(fixture.penaltyId(), localPenaltyId)))
                .hasSize(2).allSatisfy(penalty -> {
                    assertThat(penalty.getLiftReason()).isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
                    assertThat(penalty.getLiftedBy()).isEqualTo(fixture.adminId());
                    assertThat(penalty.getLiftedAt()).isEqualTo(waiverWallTime(firstCutoff));
                });
        assertWaiverNotificationDelivery(fixture.recordId(), firstOperation, 0, List.of());

        // 免除済みの元の欠席だけでは、同じGLOBAL設定を再評価しても発動しない。
        assertThat(penaltyService.evaluateAndApplyPenalty(
                fixture.targetId(), RecruitmentScopeType.TEAM, fixture.otherTeamId())).isEmpty();
        assertThat(effectiveGlobalCount()).isZero();

        for (int prior = 1; prior <= 3; prior++) {
            Instant cutoff = firstCutoff.plus(prior, ChronoUnit.DAYS);
            setWaiverClock(cutoff.minus(1, ChronoUnit.MICROS));
            ExtraFact fact = addTeamFact(fixture.otherTeamId(), false, 26);
            Long reapplied = confirmNewFactAndReadPenalty(fact);
            String fingerprint = preview(fixture.otherTeamId(), fact.recordId(), auth);
            if (prior == 1) {
                Map<String, Object> beforeRateDenial = penaltyRow(reapplied);
                submitPreviewedWaiver(fixture.otherTeamId(), fact.recordId(), auth, fingerprint, 429);
                assertThat(penaltyRow(reapplied)).isEqualTo(beforeRateDenial);
                assertThat(waiverCount()).isEqualTo(1L);
                assertThat(waiverLinkCount(fact.recordId())).isZero();
                awaitCommittedEvents();
                assertThat(waiverNoticeCount(fact.recordId())).isZero();
            }
            setWaiverClock(cutoff);
            UUID operation = operationId(submitPreviewedWaiver(fixture.otherTeamId(), fact.recordId(), auth, fingerprint, 200));
            assertThat(waiverCount()).isEqualTo(prior + 1L);
            assertThat(waiverLinkCount(fact.recordId())).isEqualTo(1L);
            assertThat(penaltyRepository.findById(reapplied).orElseThrow().getLiftReason())
                    .isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
            assertWaiverNotificationDelivery(fact.recordId(), operation, prior, prior >= 2 ? expectedSystemUsers : List.of());
        }
        assertThat(effectiveGlobalCount()).isZero();
    }

    private Long confirmNewFactAndReadPenalty(ExtraFact fact) {
        // 既存の定時処理と同じ本体を、ShedLockの次回起動抑止だけ外して実RCで動かす。
        RecruitmentNoShowConfirmBatch batch = AopTestUtils.getUltimateTargetObject(noShowConfirmBatch);
        readCommittedTransaction().executeWithoutResult(status -> batch.confirmNoShows());
        assertThat(noShowRepository.findById(fact.recordId()).orElseThrow().isConfirmed()).isTrue();
        var unlifted = penaltyRepository.findByUserIdOrderByCreatedAtDesc(fixture.targetId()).stream()
                .filter(penalty -> penalty.getLiftedAt() == null).toList();
        unlifted.stream().map(RecruitmentUserPenaltyEntity::getId).forEach(newlyAppliedPenaltyIds::add);
        assertThat(unlifted).singleElement().satisfies(penalty -> {
            assertThat(penalty.getScopeType()).isEqualTo(RecruitmentScopeType.GLOBAL);
            assertThat(penalty.getTriggeredBySettingId()).isEqualTo(fixture.settingId());
            assertThat(penalty.getTriggeredNoShowCount()).isEqualTo(1);
        });
        assertThat(effectiveGlobalCount()).isEqualTo(1L);
        return unlifted.getFirst().getId();
    }

    private List<Long> activeSystemAdminIds() {
        return jdbc.queryForList("""
                SELECT DISTINCT ur.user_id FROM user_roles ur
                JOIN roles r ON r.id = ur.role_id JOIN users u ON u.id = ur.user_id
                WHERE r.name = 'SYSTEM_ADMIN' AND ur.team_id IS NULL AND ur.organization_id IS NULL
                  AND u.deleted_at IS NULL AND u.status = 'ACTIVE'
                """, Long.class);
    }

    private MvcResult submitPreviewedWaiver(Long scope, Long record, String auth, String fingerprint, int statusCode)
            throws Exception {
        return mockMvc.perform(post(waiverPath(scope, record)).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                                Map.of("selectedNoShowIds", List.of(record), "previewFingerprint", fingerprint,
                                        "reason", RACE_WAIVER_REASON))))
                .andExpect(status().is(statusCode)).andReturn();
    }

    private UUID operationId(MvcResult result) throws Exception {
        var data = json.readTree(result.getResponse().getContentAsString()).get("data");
        assertThat(data.get("outcome").asText()).isEqualTo("LIFTED");
        return UUID.fromString(data.get("operationId").asText());
    }

    private void assertWaiverNotificationDelivery(Long record, UUID operation, int prior, List<Long> systemUsers) {
        var audit = detailQueries.findForSystem(operation, true).orElseThrow();
        assertThat(audit.actualLift()).isTrue();
        assertThat(audit.qualifyingRelease()).isTrue();
        assertThat(audit.priorQualifyingCount()).isEqualTo(prior);
        assertThat(audit.repeatAlertRequested()).isEqualTo(!systemUsers.isEmpty());
        awaitCommittedEvents();
        assertTargetWaiverNotice(record, operation);
        assertThat(jdbc.queryForList("""
                SELECT user_id FROM notifications WHERE source_id = ?
                  AND source_type = 'RECRUITMENT_WAIVER_REPEAT_ALERT' AND action_url = ?
                """, Long.class, record, "/system-admin/waiver-audit/" + operation))
                .containsExactlyInAnyOrderElementsOf(systemUsers);
        assertThat(waiverNoticeCount(record)).isEqualTo(1L + systemUsers.size());
    }

    private void assertTargetWaiverNotice(Long record, UUID operation) {
        assertThat(jdbc.queryForList("""
                SELECT user_id FROM notifications WHERE source_id = ? AND source_type = 'RECRUITMENT_WAIVER_RESULT'
                  AND action_url = ?
                """, Long.class, record, "/notifications/recruitment-waivers/" + operation))
                .containsExactly(fixture.targetId());
    }

    @ParameterizedTest(name = "期限バッチ={0}, 欠席免除が先着={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("AC-08: 欠席免除と期限・日次再計算の両先着で処分の確定を一度に保つ")
    void keepsTheWinningReleaseAgainstWaiverAndBatch(boolean expiryBatch, boolean waiverFirst) throws Exception {
        startExtendedFixture();
        Instant expiry = expiryBatch ? prepareExpiredPenaltyAtTestClock() : null;
        var command = previewedWaiverCommand();
        Runnable batch = expiryBatch ? this::runExpiryBatchInCurrentTransaction
                : () -> penaltyRecomputeService.recompute(fixture.penaltyId(), fixture.targetId());
        AtomicReference<Future<Throwable>> loser = new AtomicReference<>();
        CompletableFuture<Long> waitingConnection = new CompletableFuture<>();
        ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
        try {
            WinningRelease winner = readCommittedTransaction().execute(status -> {
                UUID operationId = null;
                if (waiverFirst) {
                    var response = waiverService.confirm(command);
                    assertThat(response.outcome()).isEqualTo(RecruitmentNoShowWaiverOutcome.LIFTED);
                    operationId = response.operationId();
                }
                if (expiryBatch) {
                    // 実期限バッチの壁時計は変更せず、免除側の観測だけを期限後へ進める。
                    setWaiverClock(expiry.plusSeconds(1));
                }
                if (!waiverFirst) {
                    batch.run();
                }
                Map<String, Object> firstRelease = penaltyRow(fixture.penaltyId());
                loser.set(worker.submit(() -> catchThrowable(() ->
                        readCommittedTransaction().executeWithoutResult(other -> {
                            waitingConnection.complete(currentConnection());
                            if (waiverFirst) {
                                batch.run();
                            } else {
                                waiverService.confirm(command);
                            }
                        }))));
                String waitingSql = expiryBatch
                        ? (waiverFirst ? "update %recruitment_user_penalties%" : "%from recruitment_user_penalties%for update%")
                        : userLockSql();
                awaitWaitingStatement(waitingConnection, waitingSql);
                return new WinningRelease(firstRelease, operationId);
            });
            Throwable failure = Objects.requireNonNull(loser.get()).get(WORKER_LIMIT.toSeconds(), TimeUnit.SECONDS);
            var winningRow = Objects.requireNonNull(winner).penaltyRow();
            assertThat(penaltyRow(fixture.penaltyId())).isEqualTo(winningRow);
            assertThat(winningRow).containsEntry("lift_reason", waiverFirst ? "NO_SHOW_WAIVER"
                    : (expiryBatch ? "AUTO_EXPIRED" : "DISPUTE_REVOKED"));
            assertThat(winningRow.get("lifted_at")).isNotNull();
            awaitCommittedEvents();
            if (waiverFirst) {
                assertThat(failure).isNull();
                assertThat(((Number) winningRow.get("lifted_by")).longValue()).isEqualTo(fixture.adminId());
                assertThat(waiverCount()).isEqualTo(1L);
                assertThat(waiverLinkCount(fixture.recordId())).isEqualTo(1L);
                assertTargetWaiverNotice(fixture.recordId(), winner.waiverId());
                assertThat(waiverNoticeCount(fixture.recordId())).isEqualTo(1L);
                assertThat(previousLiftNoticeRecipients()).isEmpty();
            } else {
                assertThat(failure).isInstanceOfSatisfying(BusinessException.class, rejection ->
                        assertThat(rejection.getErrorCode()).isEqualTo(RecruitmentErrorCode.WAIVER_PREVIEW_STALE));
                assertThat(winningRow).containsEntry("lifted_by", null);
                assertThat(waiverCount()).isZero();
                assertThat(waiverLinkCount(fixture.recordId())).isZero();
                assertThat(waiverNoticeCount(fixture.recordId())).isZero();
                assertThat(previousLiftNoticeRecipients()).containsExactly(fixture.targetId());
            }
        } finally {
            joinAndStopWorkers(worker, loser.get());
        }
    }

    private Instant prepareExpiredPenaltyAtTestClock() {
        // 実壁時計に対して確実に期限切れだが、免除の先着は時刻指定で期限前に再現できる。
        Instant beforeExpiry = Instant.now().minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        Instant expiry = beforeExpiry.plus(1, ChronoUnit.DAYS);
        transactions().executeWithoutResult(status -> {
            LocalDateTime recordedUtc = LocalDateTime.ofInstant(beforeExpiry.minus(1, ChronoUnit.DAYS), ZoneOffset.UTC);
            jdbc.update("UPDATE recruitment_no_show_records SET recorded_at = ? WHERE id = ?",
                    recordedUtc, fixture.recordId());
            jdbc.update("UPDATE recruitment_user_penalties SET started_at = ?, expires_at = ? WHERE id = ?",
                    recordedUtc, LocalDateTime.ofInstant(expiry, ZoneOffset.UTC), fixture.penaltyId());
        });
        setWaiverClock(beforeExpiry);
        return expiry;
    }

    private void runExpiryBatchInCurrentTransaction() {
        RecruitmentPenaltyLiftBatch batch = AopTestUtils.getUltimateTargetObject(penaltyLiftBatch);
        batch.liftExpiredPenalties();
    }

    @ParameterizedTest(name = "欠席免除が先着={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-14: 物理削除と欠席免除を対象者の実ロックで両先着にする")
    void serializesWaiverAgainstPhysicalAccountPurge(boolean waiverFirst) throws Exception {
        startExtendedFixture();
        var command = previewedWaiverCommand();
        useWithdrawalRateLimitBoundary();
        retiredAccountId = fixture.targetId();
        userService.requestWithdrawal(retiredAccountId, new RequestWithdrawalRequest(null));
        assertThat(jdbc.update("""
                UPDATE users SET deleted_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 31 DAY)
                WHERE id = ? AND deleted_at IS NOT NULL
                """, retiredAccountId)).isEqualTo(1);
        Map<String, Object> before = penaltyRow(fixture.penaltyId());

        if (waiverFirst) {
            UUID operation = confirmWhilePurgeWaits(command);
            assertThat(waiverRepository.findById(operation).orElseThrow().getReason()).isEqualTo(RACE_WAIVER_REASON);
            assertRetainedWaiver(RACE_WAIVER_REASON);
            assertThat(effectiveGlobalCount()).isZero();
            assertThat(penaltyRepository.findById(fixture.penaltyId()).orElseThrow().getLiftReason())
                    .isEqualTo(PenaltyLiftReason.NO_SHOW_WAIVER);
        } else {
            Throwable failure = purgeWhileConfirmationWaits(command);
            assertThat(failure).isInstanceOfSatisfying(BusinessException.class, rejection ->
                    assertThat(rejection.getErrorCode()).isEqualTo(RecruitmentErrorCode.NO_SHOW_RECORD_NOT_FOUND));
            assertThat(penaltyRow(fixture.penaltyId())).isEqualTo(before);
            assertThat(waiverCount()).isZero();
            assertThat(waiverLinkCount(fixture.recordId())).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE id = ?", Long.class, retiredAccountId)).isZero();
        assertThat(noShowRepository.findById(fixture.recordId())).isPresent();
        awaitCommittedEvents();
        // 退会受付済みの対象者に本人通知を新規配送しない。
        assertThat(waiverNoticeCount(fixture.recordId())).isZero();
    }

    private UUID confirmWhilePurgeWaits(RecruitmentNoShowWaiverCommand command) throws Exception {
        AtomicReference<Future<?>> purge = new AtomicReference<>();
        ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
        try {
            return readCommittedTransaction().execute(status -> {
                var result = waiverService.confirm(command);
                assertThat(result.outcome()).isEqualTo(RecruitmentNoShowWaiverOutcome.LIFTED);
                purge.set(worker.submit(accountPurgeService::purgeExpiredAccounts));
                // purge開始マークは独立TXで同じusers行をロックする。
                awaitWaitingStatement(null, userLockSql());
                return result.operationId();
            });
        } finally {
            joinAndStopWorkers(worker, purge.get());
        }
    }

    private Throwable purgeWhileConfirmationWaits(RecruitmentNoShowWaiverCommand command) throws Exception {
        String gate = "c09_purge_" + fixture.targetId();
        jdbc.execute("""
                CREATE TRIGGER %s BEFORE DELETE ON users FOR EACH ROW
                BEGIN
                  IF OLD.id = %d THEN
                    IF COALESCE(GET_LOCK('%s', %d), 0) <> 1 THEN
                      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'C09 purge test synchronization timed out';
                    END IF;
                    DO RELEASE_LOCK('%s');
                  END IF;
                END
                """.formatted(gate, fixture.targetId(), gate, WORKER_LIMIT.toSeconds(), gate));
        try (Connection holder = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            acquireOrReleasePurgeGate(holder, gate, true);
            ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
            Future<?> purge = null;
            Future<Throwable> confirmation = null;
            try {
                purge = worker.submit(accountPurgeService::purgeExpiredAccounts);
                // 実物理DELETEに到達した接続はすでにusers行をロックしている。
                awaitPurgeGate(gate);
                CompletableFuture<Long> waitingConnection = new CompletableFuture<>();
                confirmation = worker.submit(() -> catchThrowable(() ->
                        readCommittedTransaction().executeWithoutResult(status -> {
                            waitingConnection.complete(currentConnection());
                            waiverService.confirm(command);
                        })));
                awaitWaitingStatement(waitingConnection, userLockSql());
            } finally {
                try {
                    acquireOrReleasePurgeGate(holder, gate, false);
                } finally {
                    joinAndStopWorkers(worker, purge, confirmation);
                }
            }
            return Objects.requireNonNull(confirmation).get(WORKER_LIMIT.toSeconds(), TimeUnit.SECONDS);
        } finally {
            jdbc.execute("DROP TRIGGER " + gate);
        }
    }

    private static void acquireOrReleasePurgeGate(Connection holder, String gate, boolean acquire) throws SQLException {
        try (var statement = holder.prepareStatement(acquire ? "SELECT GET_LOCK(?, 0)" : "SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, gate);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isEqualTo(1);
            }
        }
    }

    private static void awaitPurgeGate(String gate) throws SQLException {
        String url = MYSQL.getJdbcUrl();
        url += (url.contains("?") ? "&" : "?") + "useSSL=false&allowPublicKeyRetrieval=true";
        // 専用コンテナの観測接続から、この名前付きロックの待機を確認する。
        try (var observer = DriverManager.getConnection(url, "root", MYSQL.getPassword());
             var statement = observer.prepareStatement("""
                     SELECT COUNT(*) FROM performance_schema.metadata_locks
                     WHERE OBJECT_TYPE = 'USER LEVEL LOCK' AND OBJECT_NAME = ? AND LOCK_STATUS = 'PENDING'
                     """)) {
            statement.setString(1, gate);
            await().atMost(LOCK_WAIT).untilAsserted(() -> {
                try (var result = statement.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getLong(1)).as("物理削除が専用同期点で待機: %s", gate).isEqualTo(1L);
                }
            });
        }
    }

    private void startExtendedFixture() {
        startFixture();
        extendedFixture = true;
    }

    private RecruitmentNoShowWaiverCommand previewedWaiverCommand() throws Exception {
        String fingerprint = preview(fixture.teamId(), fixture.recordId(), authorization(fixture.adminId()));
        return new RecruitmentNoShowWaiverCommand(fixture.adminId(), RecruitmentScopeType.TEAM,
                fixture.teamId(), fixture.recordId(), List.of(fixture.recordId()), RACE_WAIVER_REASON,
                fingerprint, "C09 Waiver");
    }

    private TransactionTemplate readCommittedTransaction() {
        var transaction = transactions();
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction;
    }

    private Long currentConnection() {
        return jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
    }

    private String userLockSql() {
        return "%from users where id = " + fixture.targetId() + " for update%";
    }

    private void awaitWaitingStatement(CompletableFuture<Long> connection, String statement) {
        await().atMost(LOCK_WAIT).untilAsserted(() -> {
            Long session = connection == null ? null : connection.getNow(null);
            if (connection != null) {
                assertThat(session).isNotNull();
            }
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.processlist
                    WHERE id <> CONNECTION_ID() AND (? IS NULL OR id = ?) AND LOWER(info) LIKE ?
                    """, Long.class, session, session, statement))
                    .as("接続 %s の実SQLが待機: %s", session, statement).isEqualTo(1L);
        });
    }

    private static void joinAndStopWorkers(ExecutorService worker, Future<?>... futures) throws Exception {
        Exception firstFailure = null;
        try {
            for (Future<?> future : futures) {
                if (future == null) {
                    continue;
                }
                try {
                    future.get(WORKER_LIMIT.toSeconds(), TimeUnit.SECONDS);
                } catch (ExecutionException | TimeoutException e) {
                    if (firstFailure == null) {
                        firstFailure = e;
                    } else {
                        firstFailure.addSuppressed(e);
                    }
                }
            }
        } finally {
            worker.shutdownNow();
            assertThat(worker.awaitTermination(WORKER_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    private Map<String, Object> penaltyRow(Long penaltyId) {
        return jdbc.queryForMap("SELECT * FROM recruitment_user_penalties WHERE id = ?", penaltyId);
    }

    private long waiverLinkCount(Long record) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, record);
    }

    private long waiverNoticeCount(Long record) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM notifications WHERE source_id = ?
                  AND source_type IN ('RECRUITMENT_WAIVER_RESULT', 'RECRUITMENT_WAIVER_REPEAT_ALERT')
                """, Long.class, record);
    }

    private List<Long> previousLiftNoticeRecipients() {
        return jdbc.queryForList("""
                SELECT user_id FROM notifications WHERE source_id = ? AND source_type = 'RECRUITMENT_PENALTY'
                  AND notification_type = 'RECRUITMENT_PENALTY_LIFTED'
                """, Long.class, fixture.penaltyId());
    }

    private void awaitCommittedEvents() {
        await().atMost(WORKER_LIMIT).until(() ->
                eventExecutor.getActiveCount() == 0 && eventExecutor.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private void setWaiverClock(Instant cutoff) {
        if (waiverTestClock == null) {
            // 同じSpringコンテキストで商品サービスを動かし、時刻依存だけを境界試験の間に差し替える。
            Object waiverServiceTarget = AopTestUtils.getUltimateTargetObject(waiverService);
            waiverEligibility = Objects.requireNonNull(ReflectionTestUtils.getField(waiverServiceTarget, "eligibility"));
            penaltyServiceTarget = AopTestUtils.getUltimateTargetObject(penaltyService);
            waiverTestClock = new WaiverTestClock(cutoff);
            ReflectionTestUtils.setField(waiverEligibility, "utcClock", waiverTestClock);
            ReflectionTestUtils.setField(penaltyServiceTarget, "utcClock", waiverTestClock);
        } else {
            waiverTestClock.cutoff = cutoff;
        }
    }

    private static LocalDateTime waiverWallTime(Instant time) {
        return LocalDateTime.ofInstant(time, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }

    @ParameterizedTest(name = "免除の操作者を退会させる: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-14: 実際の退会・取消・物理削除の後も確定済みの免除事実を保持する")
    void accountLifecyclePreservesWaiverAndRejectsMissingTarget(boolean retireActor) throws Exception {
        startFixture();
        useWithdrawalRateLimitBoundary();
        if (retireActor) {
            successorAdminId = transactions().execute(status -> {
                Long user = insertUser();
                MembershipTestHelper.insertMembership(entityManager, user, ScopeType.TEAM, fixture.teamId(), RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(entityManager, user, "ADMIN", fixture.teamId(), null);
                return user;
            });
        }
        String auth = authorization(fixture.adminId());
        String reason = "preserve in the owning scope ".repeat(6).strip();
        String preview = preview(fixture.teamId(), fixture.recordId(), auth);
        mockMvc.perform(post(waiverPath(fixture.teamId(), fixture.recordId()))
                        .header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                        .content(confirmBody(preview, reason)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value("LIFTED"));
        assertRetainedWaiver(reason);
        assertThat(effectiveGlobalCount()).isZero();

        ExtraFact followUp = null;
        String followUpBody = null;
        if (!retireActor) {
            followUp = addTeamFact(fixture.teamId(), true, 28);
            var now = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
            followUpPenaltyId = penaltyRepository.save(RecruitmentUserPenaltyEntity.builder()
                    .userId(fixture.targetId()).scopeType(RecruitmentScopeType.GLOBAL)
                    .triggeredBySettingId(fixture.settingId()).triggeredNoShowCount(3)
                    .startedAt(now.minusDays(1)).expiresAt(now.plusDays(1)).build()).getId();
            followUpBody = json.writeValueAsString(Map.of("selectedNoShowIds", List.of(followUp.recordId()),
                    "previewFingerprint", preview(fixture.teamId(), followUp.recordId(), auth), "reason", reason));
        }

        Long account = retireActor ? fixture.adminId() : fixture.targetId();
        retiredAccountId = account;
        userService.requestWithdrawal(account, new RequestWithdrawalRequest(null));
        assertThat(accountHasWithdrawal(account)).isTrue();
        assertRetainedWaiver(reason);

        userService.cancelWithdrawal(account);
        assertThat(accountHasWithdrawal(account)).isFalse();
        assertRetainedWaiver(reason);

        userService.requestWithdrawal(account, new RequestWithdrawalRequest(null));
        assertThat(accountHasWithdrawal(account)).isTrue();
        // 所有する退会申請の経過日数だけを進め、物理削除は本物のバッチに任せる。
        assertThat(jdbc.update("""
                UPDATE users SET deleted_at = DATE_SUB(NOW(), INTERVAL 31 DAY)
                WHERE id = ? AND deleted_at IS NOT NULL
                """, account)).isEqualTo(1);
        accountPurgeService.purgeExpiredAccounts();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM users WHERE id = ?", Long.class, account)).isZero());

        assertRetainedWaiver(reason);
        assertThat(noShowRepository.findById(fixture.recordId())).isPresent();
        if (retireActor) {
            assertThat(effectiveGlobalCount()).isZero();
            mockMvc.perform(get("/api/v1/scopes/TEAM/{id}/no-show-waiver-anchors", fixture.teamId())
                            .header(HttpHeaders.AUTHORIZATION, auth))
                    .andExpect(status().is4xxClientError());
        } else {
            assertThat(noShowRepository.findById(followUp.recordId())).isPresent();
            assertThat(penaltyRepository.findById(followUpPenaltyId).orElseThrow().getLiftedAt()).isNull();
            mockMvc.perform(post(waiverPath(fixture.teamId(), followUp.recordId()))
                            .header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                            .content(followUpBody))
                    .andExpect(status().isNotFound());
            assertThat(penaltyRepository.findById(followUpPenaltyId).orElseThrow().getLiftedAt()).isNull();
            assertThat(waiverCount()).isEqualTo(1L);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                    """, Long.class, followUp.recordId())).isZero();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM notifications WHERE source_id = ? AND source_type = 'RECRUITMENT_WAIVER_RESULT'
                    """, Long.class, followUp.recordId())).isZero();
        }
    }

    private boolean accountHasWithdrawal(Long account) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT deleted_at IS NOT NULL FROM users WHERE id = ?", Boolean.class, account));
    }

    private void assertRetainedWaiver(String expectedReason) {
        assertThat(jdbc.queryForObject("""
                SELECT reason FROM recruitment_no_show_waivers
                WHERE target_user_id = ? AND actor_user_id = ? AND scope_type = 'TEAM' AND scope_id = ?
                """, String.class, fixture.targetId(), fixture.adminId(), fixture.teamId())).isEqualTo(expectedReason);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?
                """, Long.class, fixture.recordId())).isEqualTo(1L);
    }

    private long effectiveGlobalCount() {
        return noShowRepository.countConfirmedNoShowsForPenalty(fixture.targetId(), 180, true, "TEAM",
                fixture.otherTeamId(), ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now()));
    }

    @SuppressWarnings("unchecked")
    private void useWithdrawalRateLimitBoundary() {
        ValueOperations<String, String> operations = mock(ValueOperations.class);
        given(redisTemplate.opsForValue()).willReturn(operations);
    }

    private ExtraFact addTeamFact(Long teamId, boolean confirmed, int recordedHoursAgo) {
        return addFact(RecruitmentScopeType.TEAM, teamId, confirmed, recordedHoursAgo);
    }

    private ExtraFact addFact(RecruitmentScopeType type, Long scopeId, boolean confirmed, int recordedHoursAgo) {
        ExtraFact fact = transactions().execute(status -> {
            LocalDateTime start = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE).minusDays(3);
            Long listingId = listingRepository.save(RecruitmentListingEntity.builder()
                    .scopeType(type).scopeId(scopeId).categoryId(1L).title("C09 additional fact")
                    .participationType(RecruitmentParticipationType.INDIVIDUAL)
                    .startAt(start).endAt(start.plusHours(2)).applicationDeadline(start.minusDays(1))
                    .autoCancelAt(start.minusDays(2)).capacity(10).minCapacity(1)
                    .status(RecruitmentListingStatus.OPEN).createdBy(fixture.adminId()).build()).getId();
            var participant = RecruitmentParticipantEntity.builder()
                    .listingId(listingId).participantType(RecruitmentParticipantType.USER).userId(fixture.targetId())
                    .appliedBy(fixture.targetId()).appliedAt(start.minusDays(3)).build();
            participant.markNoShow();
            entityManager.persist(participant);
            var record = RecruitmentNoShowRecordEntity.builder()
                    .participantId(participant.getId()).listingId(listingId).userId(fixture.targetId())
                    .reason(NoShowReason.ADMIN_MARKED).recordedBy(fixture.adminId()).build();
            if (confirmed) {
                record.confirm();
            }
            Long recordId = noShowRepository.save(record).getId();
            jdbc.update("""
                    UPDATE recruitment_no_show_records
                        SET recorded_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL ? HOUR) WHERE id = ?
                    """, recordedHoursAgo, recordId);
            return new ExtraFact(listingId, participant.getId(), recordId);
        });
        extraFacts.add(fact);
        return fact;
    }

    private void addOwnLocalPenalty() {
        var setting = RecruitmentPenaltySettingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM).scopeId(fixture.teamId()).build();
        setting.update(true, 3, 180, 30, PenaltyApplyScope.THIS_SCOPE_ONLY, false, 30);
        localSettingId = settingRepository.save(setting).getId();
        var now = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
        localPenaltyId = penaltyRepository.save(RecruitmentUserPenaltyEntity.builder()
                .userId(fixture.targetId()).scopeType(RecruitmentScopeType.TEAM).scopeId(fixture.teamId())
                .triggeredBySettingId(localSettingId).triggeredNoShowCount(3)
                .startedAt(now.minusDays(1)).expiresAt(now.plusDays(1)).build()).getId();
    }

    private void startFixture() {
        fixture = transactions().execute(status -> createFixture());
        evictRecruitmentFlag();
        assertThat(featureFlagService.isEnabled(RECRUITMENT_FLAG)).isTrue();
    }

    private String authorization(Long actorId) {
        return "Bearer " + authTokenService.issueAccessToken(actorId, roleClaimResolver.resolveRoles(actorId),
                statusClaimResolver.isPendingParentalConsent(actorId));
    }

    private String preview(Long scopeId, Long anchorId, String auth) throws Exception {
        return preview(scopeId, anchorId, auth, "LIFTED");
    }

    private String preview(Long scopeId, Long anchorId, String auth, String outcome) throws Exception {
        var result = mockMvc.perform(post(waiverPath(scopeId, anchorId) + "/preview")
                        .header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("selectedNoShowIds", List.of(anchorId)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcome").value(outcome))
                .andExpect(jsonPath("$.data.selectedCount").value(1)).andReturn();
        var data = json.readTree(result.getResponse().getContentAsString()).get("data");
        assertThat(data.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("selectedCount", "outcome", "previewFingerprint");
        return data.get("previewFingerprint").asText();
    }

    private String confirmBody(String fingerprint, String reason) throws Exception {
        return json.writeValueAsString(Map.of("selectedNoShowIds", List.of(fixture.recordId()),
                "previewFingerprint", fingerprint, "reason", reason));
    }

    private static String waiverPath(Long scopeId, Long anchorId) {
        return "/api/v1/scopes/TEAM/" + scopeId + "/no-shows/" + anchorId + "/waivers";
    }

    private long waiverCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM recruitment_no_show_waivers WHERE target_user_id = ?",
                Long.class, fixture.targetId());
    }

    private void assertNoWaiver() {
        assertThat(waiverCount()).isZero();
        assertThat(penaltyRepository.findById(fixture.penaltyId()).orElseThrow().getLiftedAt()).isNull();
    }

    private void delegateOrganizationWaiverThroughApi(String slug, Delegation actors) throws Exception {
        String org = "/api/v1/organizations/" + slug;
        String admin = authorization(fixture.adminId());
        String deputy = authorization(actors.grantedDeputy());
        String ungranted = authorization(actors.ungrantedDeputy());
        String anchors = "/api/v1/scopes/ORGANIZATION/" + organizationId + "/no-show-waiver-anchors";
        mockMvc.perform(get(anchors).header(HttpHeaders.AUTHORIZATION, deputy))
                .andExpect(status().isForbidden());

        var catalogResponse = mockMvc.perform(get("/api/v1/permissions")
                        .param("scopeType", "ORGANIZATION").param("scopeId", organizationId.toString())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andReturn().getResponse();
        var catalog = json.readTree(catalogResponse.getContentAsByteArray()).path("data");
        long otherPermission = permissionId(catalog, EXISTING_PERMISSION);
        long waiverPermission = permissionId(catalog, WAIVER_PERMISSION);

        String team = "/api/v1/teams/" + jdbc.queryForObject(
                "SELECT slug FROM teams WHERE id = ?", String.class, fixture.teamId());
        long teamGroup = createDeputyGroup(team, admin, "separate team group", otherPermission);
        mockMvc.perform(assignGroups(team, admin, actors.grantedDeputy(), List.of(teamGroup)))
                .andExpect(status().isOk());

        long previousGroup = createDeputyGroup(org, admin, "existing org group", otherPermission);
        mockMvc.perform(assignGroups(org, admin, actors.grantedDeputy(), List.of(previousGroup)))
                .andExpect(status().isOk());
        var previousAssignments = assignmentIds(organizationMember(org, admin, actors.grantedDeputy()));
        assertThat(previousAssignments).containsExactly(previousGroup).doesNotContain(teamGroup);
        assertThat(organizationMember(org, authorization(actors.grantedMember()), actors.grantedDeputy())
                .has("permissionGroups")).isFalse();

        mockMvc.perform(createDeputyGroupRequest(org, ungranted, "forbidden grant", waiverPermission))
                .andExpect(status().isForbidden());
        long newGroup = createDeputyGroup(org, admin, "waiver group", waiverPermission);
        mockMvc.perform(assignGroups(org, ungranted, actors.ungrantedDeputy(), List.of(newGroup)))
                .andExpect(status().isForbidden());
        mockMvc.perform(assignGroups(org, admin, actors.grantedDeputy(), List.of(previousGroup, teamGroup)))
                .andExpect(status().isNotFound());
        assertThat(assignmentIds(organizationMember(org, admin, actors.grantedDeputy())))
                .containsExactly(previousGroup);

        var requestedGroups = new ArrayList<>(previousAssignments);
        requestedGroups.add(newGroup);
        mockMvc.perform(assignGroups(org, admin, actors.grantedDeputy(), requestedGroups))
                .andExpect(status().isOk());
        assertThat(assignmentIds(organizationMember(org, admin, actors.grantedDeputy())))
                .containsExactlyInAnyOrder(previousGroup, newGroup).doesNotContain(teamGroup);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_permission_groups WHERE user_id = ? AND group_id = ?",
                Long.class, actors.grantedDeputy(), teamGroup)).isOne();
    }

    private long permissionId(JsonNode catalog, String name) {
        for (JsonNode item : catalog) {
            if (name.equals(item.path("name").asText())) {
                long id = item.path("id").asLong();
                assertThat(id).isPositive();
                return id;
            }
        }
        throw new AssertionError("権限カタログに " + name + " がありません");
    }

    private long createDeputyGroup(String scope, String auth, String name, long permissionId) throws Exception {
        var response = mockMvc.perform(createDeputyGroupRequest(scope, auth, name, permissionId))
                .andExpect(status().isCreated()).andReturn().getResponse();
        long id = json.readTree(response.getContentAsByteArray()).path("data").path("id").asLong();
        assertThat(id).isPositive();
        createdPermissionGroups.add(id);
        return id;
    }

    private MockHttpServletRequestBuilder createDeputyGroupRequest(
            String scope, String auth, String name, long permissionId) throws Exception {
        return post(scope + "/permission-groups").header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                        Map.of("name", name, "targetRole", "DEPUTY_ADMIN", "permissionIds", List.of(permissionId))));
    }

    private MockHttpServletRequestBuilder assignGroups(String scope, String auth, long userId, List<Long> groupIds)
            throws Exception {
        return put(scope + "/members/" + userId + "/permission-groups").header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("groupIds", groupIds)));
    }

    private JsonNode organizationMember(String scope, String auth, long userId) throws Exception {
        var response = mockMvc.perform(get(scope + "/members").param("page", "0").param("size", "20")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andReturn().getResponse();
        for (JsonNode member : json.readTree(response.getContentAsByteArray()).path("data")) {
            if (member.path("userId").asLong() == userId) {
                return member;
            }
        }
        throw new AssertionError("組織メンバー一覧に割当対象がありません");
    }

    private List<Long> assignmentIds(JsonNode member) {
        JsonNode groups = member.path("permissionGroups");
        assertThat(groups.isArray()).isTrue();
        List<Long> ids = new ArrayList<>();
        groups.forEach(group -> ids.add(group.path("id").asLong()));
        return ids;
    }

    private Delegation createDelegation(ScopeType type, Long scopeId) {
        Long teamId = type == ScopeType.TEAM ? scopeId : null;
        Long orgId = type == ScopeType.ORGANIZATION ? scopeId : null;
        Long grantedDeputy = insertUser();
        Long ungrantedDeputy = insertUser();
        Long grantedMember = insertUser();
        Long outsider = insertUser();
        Long system = insertUser();
        for (Long member : List.of(grantedDeputy, ungrantedDeputy, grantedMember)) {
            MembershipTestHelper.insertMembership(entityManager, member, type, scopeId, RoleKind.MEMBER);
        }
        for (Long deputy : List.of(grantedDeputy, ungrantedDeputy)) {
            MembershipTestHelper.insertUserRole(entityManager, deputy, "DEPUTY_ADMIN", teamId, orgId);
        }
        MembershipTestHelper.insertUserRole(entityManager, system, "SYSTEM_ADMIN", null, null);
        if (type == ScopeType.ORGANIZATION) {
            MembershipTestHelper.insertMembership(entityManager, grantedDeputy,
                    ScopeType.TEAM, fixture.teamId(), RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(entityManager, grantedDeputy, "DEPUTY_ADMIN", fixture.teamId(), null);
            boolean inserted = jdbc.update("""
                    INSERT IGNORE INTO permissions (name, display_name, scope, created_at, updated_at)
                    VALUES (?, ?, 'TEAM', NOW(), NOW())
                    """, EXISTING_PERMISSION, EXISTING_PERMISSION) == 1;
            if (inserted) {
                ownedExistingPermissionId = jdbc.queryForObject("SELECT id FROM permissions WHERE name = ?",
                        Long.class, EXISTING_PERMISSION);
            }
        }
        String permission = WAIVER_PERMISSION;
        boolean createdPermission = jdbc.update("""
                INSERT IGNORE INTO permissions (name, display_name, scope, created_at, updated_at)
                VALUES (?, ?, 'TEAM', NOW(), NOW())
                """, permission, permission) == 1;
        Long permissionId = jdbc.queryForObject("SELECT id FROM permissions WHERE name = ?", Long.class, permission);
        String group = "c09-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO permission_groups (team_id, organization_id, target_role, name, created_at, updated_at)
                VALUES (?, ?, 'DEPUTY_ADMIN', ?, NOW(), NOW())
                """, teamId, orgId, group);
        Long groupId = jdbc.queryForObject("SELECT id FROM permission_groups WHERE name = ?", Long.class, group);
        jdbc.update("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) VALUES (?, ?, NOW())",
                groupId, permissionId);
        for (Long user : type == ScopeType.TEAM ? List.of(grantedDeputy, grantedMember) : List.of(grantedMember)) {
            jdbc.update("INSERT INTO user_permission_groups (user_id, group_id, created_at) VALUES (?, ?, NOW())",
                    user, groupId);
        }
        return new Delegation(grantedDeputy, ungrantedDeputy, grantedMember, outsider, system, groupId,
                createdPermission ? permissionId : null, type, scopeId);
    }

    private void cleanupDelegation() {
        if (delegation == null) {
            return;
        }
        deleteOwnedPermissionGroup(delegation.groupId());
        createdPermissionGroups.forEach(this::deleteOwnedPermissionGroup);
        if (delegation.type() == ScopeType.ORGANIZATION) {
            jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?",
                    delegation.grantedDeputy(), fixture.teamId());
            jdbc.update("""
                    DELETE FROM role_permission_cache_generations
                    WHERE (scope_type = 'TEAM' AND scope_id = ?) OR (scope_type = 'ORGANIZATION' AND scope_id = ?)
                    """, fixture.teamId(), delegation.scopeId());
        }
        if (ownedExistingPermissionId != null) {
            jdbc.update("DELETE FROM permissions WHERE id = ? AND name = ?",
                    ownedExistingPermissionId, EXISTING_PERMISSION);
        }
        for (Long user : List.of(delegation.grantedDeputy(), delegation.ungrantedDeputy(), delegation.grantedMember(),
                delegation.outsider(), delegation.system())) {
            jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                    user, delegation.type().name(), delegation.scopeId());
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", user);
            jdbc.update("DELETE FROM users WHERE id = ?", user);
        }
        if (delegation.createdPermissionId() != null) {
            jdbc.update("DELETE FROM permissions WHERE id = ? AND name = 'MANAGE_RECRUITMENT_PENALTIES'",
                    delegation.createdPermissionId());
        }
    }

    private void deleteOwnedPermissionGroup(Long groupId) {
        jdbc.update("DELETE FROM user_permission_groups WHERE group_id = ?", groupId);
        jdbc.update("DELETE FROM permission_group_permissions WHERE group_id = ?", groupId);
        jdbc.update("DELETE FROM permission_groups WHERE id = ?", groupId);
    }

    private void cleanupWaiverHistory(RecruitmentScopeType type, Long scopeId) {
        jdbc.update("""
                DELETE l FROM recruitment_no_show_waiver_records l
                JOIN recruitment_no_show_waivers w ON w.id = l.waiver_id
                WHERE w.target_user_id = ? AND w.scope_type = ? AND w.scope_id = ?
                """, fixture.targetId(), type.name(), scopeId);
        jdbc.update("""
                DELETE FROM recruitment_no_show_waivers
                WHERE target_user_id = ? AND scope_type = ? AND scope_id = ?
                """, fixture.targetId(), type.name(), scopeId);
    }

    private void removeExtendedFixtureRows() {
        cleanupWaiverHistory(RecruitmentScopeType.TEAM, fixture.otherTeamId());
        var recordIds = new ArrayList<>(extraFacts.stream().map(ExtraFact::recordId).toList());
        recordIds.add(fixture.recordId());
        for (Long recordId : recordIds) {
            jdbc.update("""
                    DELETE FROM notifications WHERE source_id = ?
                    AND source_type IN ('RECRUITMENT_WAIVER_RESULT', 'RECRUITMENT_WAIVER_REPEAT_ALERT')
                    """, recordId);
        }
        jdbc.update("""
                DELETE FROM notifications WHERE source_type = 'RECRUITMENT_PENALTY'
                  AND notification_type = 'RECRUITMENT_PENALTY_LIFTED' AND source_id = ?
                """, fixture.penaltyId());
        jdbc.update("""
                DELETE FROM audit_logs WHERE event_type = 'RECRUITMENT_NO_SHOW_WAIVED'
                  AND user_id = ? AND target_user_id = ?
                """, fixture.adminId(), fixture.targetId());
        for (Long penaltyId : newlyAppliedPenaltyIds) {
            var notificationIds = jdbc.queryForList("""
                    SELECT id FROM confirmable_notifications WHERE source_type = 'RECRUITMENT_PENALTY' AND source_id = ?
                    """, Long.class, penaltyId);
            for (Long notificationId : notificationIds) {
                jdbc.update("DELETE FROM notifications WHERE source_type = 'CONFIRMABLE_NOTIFICATION' AND source_id = ?",
                        notificationId);
                jdbc.update("DELETE FROM confirmable_notification_recipients WHERE confirmable_notification_id = ?",
                        notificationId);
                jdbc.update("DELETE FROM confirmable_notifications WHERE id = ?", notificationId);
            }
            jdbc.update("DELETE FROM recruitment_user_penalties WHERE id = ?", penaltyId);
        }
        jdbc.update("DELETE FROM confirmable_notification_settings WHERE scope_type = 'TEAM' AND scope_id = ?",
                fixture.otherTeamId());
        jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?",
                fixture.adminId(), fixture.otherTeamId());
        jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?",
                fixture.adminId(), fixture.otherTeamId());
        for (Long userId : repeatAlertFixtureUsers) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @AfterEach
    void removeOwnedRows() {
        if (waiverTestClock != null) {
            ReflectionTestUtils.setField(waiverEligibility, "utcClock", utcClock);
            ReflectionTestUtils.setField(penaltyServiceTarget, "utcClock", utcClock);
        }
        if (fixture == null) {
            return;
        }
        try {
            if (retiredAccountId != null) {
                var pool = (ThreadPoolTaskExecutor) purgeExecutor;
                await().atMost(Duration.ofSeconds(30)).until(() ->
                        pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty());
            }
            if (extendedFixture) {
                awaitCommittedEvents();
            }
            transactions().executeWithoutResult(status -> {
                if (extendedFixture) {
                    removeExtendedFixtureRows();
                }
                cleanupDelegation();
                if (followUpPenaltyId != null) {
                    jdbc.update("DELETE FROM recruitment_user_penalties WHERE id = ?", followUpPenaltyId);
                }
                if (successorAdminId != null) {
                    jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?",
                            successorAdminId, fixture.teamId());
                    jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?",
                            successorAdminId, fixture.teamId());
                    jdbc.update("DELETE FROM users WHERE id = ?", successorAdminId);
                }
                if (retiredAccountId != null) {
                    jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id = ?", retiredAccountId);
                }
                if (legacyPenaltyId != null) {
                    jdbc.update("DELETE FROM recruitment_user_penalties WHERE id = ? AND user_id = ?",
                            legacyPenaltyId, fixture.targetId());
                }
                cleanupWaiverHistory(RecruitmentScopeType.TEAM, fixture.teamId());
                if (organizationId != null) {
                    cleanupWaiverHistory(RecruitmentScopeType.ORGANIZATION, organizationId);
                }
                if (localPenaltyId != null) {
                    jdbc.update("DELETE FROM recruitment_user_penalties WHERE id = ?", localPenaltyId);
                }
                if (localSettingId != null) {
                    jdbc.update("DELETE FROM recruitment_penalty_settings WHERE id = ?", localSettingId);
                }
                for (var fact : extraFacts) {
                    jdbc.update("DELETE FROM recruitment_no_show_records WHERE id = ?", fact.recordId());
                    jdbc.update("DELETE FROM recruitment_participants WHERE id = ?", fact.participantId());
                    jdbc.update("DELETE FROM recruitment_listings WHERE id = ?", fact.listingId());
                }
                jdbc.update("DELETE FROM recruitment_user_penalties WHERE id = ?", fixture.penaltyId());
                jdbc.update("DELETE FROM recruitment_penalty_settings WHERE id = ?", fixture.settingId());
                jdbc.update("DELETE FROM recruitment_no_show_records WHERE id = ?", fixture.recordId());
                jdbc.update("DELETE FROM recruitment_participants WHERE id = ?", fixture.participantId());
                jdbc.update("DELETE FROM recruitment_listings WHERE id = ?", fixture.listingId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?", fixture.adminId(), fixture.teamId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?",
                        fixture.adminId(), fixture.teamId());
                jdbc.update("DELETE FROM teams WHERE id IN (?, ?)", fixture.teamId(), fixture.otherTeamId());
                if (organizationId != null) {
                    jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND organization_id = ?",
                            fixture.adminId(), organizationId);
                    jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'ORGANIZATION' AND scope_id = ?",
                            fixture.adminId(), organizationId);
                    jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
                }
                jdbc.update("DELETE FROM users WHERE id IN (?, ?)", fixture.adminId(), fixture.targetId());
            });
        } finally {
            try {
                transactions().executeWithoutResult(status -> restoreRecruitmentFlag(fixture.flagChange()));
            } finally {
                evictRecruitmentFlag();
            }
        }
    }

    private Fixture createFixture() {
        Long teamId = insertTeam();
        Long otherTeamId = insertTeam();
        Long adminId = insertUser();
        Long targetId = insertUser();
        MembershipTestHelper.insertMembership(entityManager, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(entityManager, adminId, "ADMIN", teamId, null);

        LocalDateTime now = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
        LocalDateTime start = now.minusDays(2);
        Long listingId = listingRepository.save(RecruitmentListingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM).scopeId(teamId).categoryId(1L)
                .title("C09 waiver fixture").participationType(RecruitmentParticipationType.INDIVIDUAL)
                .startAt(start).endAt(start.plusHours(2)).applicationDeadline(start.minusDays(1))
                .autoCancelAt(start.minusDays(2)).capacity(10).minCapacity(1)
                .status(RecruitmentListingStatus.OPEN).createdBy(adminId).build()).getId();
        RecruitmentParticipantEntity participant = RecruitmentParticipantEntity.builder()
                .listingId(listingId).participantType(RecruitmentParticipantType.USER).userId(targetId)
                .appliedBy(targetId).appliedAt(start.minusDays(3)).build();
        participant.markNoShow();
        entityManager.persist(participant);
        Long participantId = participant.getId();
        RecruitmentNoShowRecordEntity record = RecruitmentNoShowRecordEntity.builder()
                .participantId(participantId).listingId(listingId).userId(targetId)
                .reason(NoShowReason.ADMIN_MARKED).recordedBy(adminId).build();
        record.confirm();
        Long recordId = noShowRepository.save(record).getId();
        jdbc.update("""
                UPDATE recruitment_no_show_records
                SET recorded_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 25 HOUR) WHERE id = ?
                """, recordId);


        RecruitmentPenaltySettingEntity setting = RecruitmentPenaltySettingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM).scopeId(otherTeamId).build();
        setting.update(true, 3, 180, 30, PenaltyApplyScope.ALL_SCOPES, false, 30);
        Long settingId = settingRepository.save(setting).getId();
        Long penaltyId = penaltyRepository.save(RecruitmentUserPenaltyEntity.builder()
                .userId(targetId).scopeType(RecruitmentScopeType.GLOBAL).triggeredBySettingId(settingId)
                .triggeredNoShowCount(3).startedAt(now.minusDays(1)).expiresAt(now.plusDays(1)).build()).getId();
        FlagChange flagChange = enableRecruitmentFlag();
        return new Fixture(teamId, otherTeamId, adminId, targetId, listingId, participantId,
                recordId, settingId, penaltyId, flagChange);
    }

    private FlagChange enableRecruitmentFlag() {
        FeatureFlagEntity existing = featureFlagRepository.findByFlagKey(RECRUITMENT_FLAG).orElse(null);
        if (existing == null) {
            FeatureFlagEntity flag = FeatureFlagEntity.builder()
                    .flagKey(RECRUITMENT_FLAG).description("C09 waiver fixture").build();
            flag.updateFlag(true, null);
            return new FlagChange(featureFlagRepository.save(flag).getId(), true);
        }
        if (existing.getIsEnabled()) {
            return null;
        }
        assertThat(jdbc.update("""
                UPDATE feature_flags SET is_enabled = TRUE, updated_at = updated_at
                WHERE id = ? AND flag_key = ? AND is_enabled = FALSE
                """, existing.getId(), RECRUITMENT_FLAG)).isEqualTo(1);
        return new FlagChange(existing.getId(), false);
    }

    private void restoreRecruitmentFlag(FlagChange change) {
        if (change == null) {
            return;
        }
        if (change.inserted()) {
            assertThat(jdbc.update("DELETE FROM feature_flags WHERE id = ? AND flag_key = ?",
                    change.id(), RECRUITMENT_FLAG)).isEqualTo(1);
            return;
        }
        assertThat(jdbc.update("""
                UPDATE feature_flags SET is_enabled = FALSE, updated_at = updated_at
                WHERE id = ? AND flag_key = ? AND is_enabled = TRUE
                """, change.id(), RECRUITMENT_FLAG)).isEqualTo(1);
    }

    private void evictRecruitmentFlag() {
        Cache cache = cacheManager.getCache("featureFlags");
        if (cache != null) {
            cache.evict(RECRUITMENT_FLAG);
        }
    }

    private Long insertTeam() {
        String slug = "c09-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        TeamEntity team = TeamEntity.builder()
                .slug(slug).name(slug).template("sports")
                .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true)
                .build();
        entityManager.persist(team);
        return team.getId();
    }

    private Long insertUser() {
        String email = "c09-waiver-" + UUID.randomUUID() + "@example.test";
        var emailColumns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(jdbc, email);
        jdbc.update("""
                INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                    is_searchable, handle_searchable, contact_approval_required,
                    online_visibility, dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted,
                    follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at)
                VALUES (?, ?, 'C09', 'Waiver', 'C09 Waiver', 'ACTIVE',
                    1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0,
                    UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, emailColumns.ciphertext(), emailColumns.lookup());
        return jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(transactionManager);
    }

    private record Fixture(Long teamId, Long otherTeamId, Long adminId, Long targetId,
                           Long listingId, Long participantId, Long recordId, Long settingId, Long penaltyId,
                           FlagChange flagChange) {
    }

    private record ExtraFact(Long listingId, Long participantId, Long recordId) {
    }

    private record Delegation(Long grantedDeputy, Long ungrantedDeputy, Long grantedMember, Long outsider,
                              Long system, Long groupId, Long createdPermissionId, ScopeType type, Long scopeId) {
    }

    private record FlagChange(Long id, boolean inserted) {
    }

    private record WinningRelease(Map<String, Object> penaltyRow, UUID waiverId) {
    }

    /** 免除と欠席再集計に共通の境界時刻。 */
    private static final class WaiverTestClock extends Clock {
        private volatile Instant cutoff;

        private WaiverTestClock(Instant cutoff) {
            this.cutoff = cutoff;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(cutoff, zone);
        }

        @Override
        public Instant instant() {
            return cutoff;
        }
    }
}
