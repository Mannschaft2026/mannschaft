package com.mannschaft.app.recruitment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPenaltyEvidence;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowRecordEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverRecordEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.Limit;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** #3503 AC-10。固定 UTC 時計と実 JWT・MySQL で、旧手動解除・新免除の24時間境界を検証する。 */
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, addFilters = true)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("欠席免除の処分解除24時間境界")
class RecruitmentNoShowWaiverRateBoundaryIT extends AbstractMySqlIntegrationTest {

    private static final Instant CUTOFF = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusNanos(654_321_000);
    private static final String RECRUITMENT_FLAG = "FEATURE_RECRUITMENT_ENABLED";
    private static final RecruitmentScopeType TEAM = RecruitmentScopeType.TEAM;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private AuthTokenService authTokenService;
    @Autowired private RoleClaimResolver roleClaimResolver;
    @Autowired private StatusClaimResolver statusClaimResolver;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RecruitmentListingRepository listings;
    @Autowired private RecruitmentNoShowRecordRepository noShows;
    @Autowired private RecruitmentPenaltySettingRepository settings;
    @Autowired private RecruitmentUserPenaltyRepository penalties;
    @Autowired private RecruitmentNoShowWaiverService waiverService;
    @Autowired private RecruitmentNoShowWaiverRepository waivers;
    @Autowired private RecruitmentNoShowWaiverRecordRepository links;
    @Autowired private FeatureFlagRepository featureFlags;
    @Autowired private FeatureFlagService featureFlagService;
    @Autowired private CacheManager cacheManager;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;
    @PersistenceContext private EntityManager entityManager;

    private Fixture fixture;
    private Object waiverEligibility;
    private Clock originalEligibilityClock;

    @BeforeEach
    void useFixedWaiverClock() {
        // 共有コンテキストのまま、試算と確定が使う時計だけをこの試験の間に差し替える。
        Object waiverServiceTarget = AopTestUtils.getUltimateTargetObject(waiverService);
        waiverEligibility = Objects.requireNonNull(ReflectionTestUtils.getField(waiverServiceTarget, "eligibility"));
        originalEligibilityClock = (Clock) Objects.requireNonNull(
                ReflectionTestUtils.getField(waiverEligibility, "utcClock"));
        ReflectionTestUtils.setField(waiverEligibility, "utcClock", Clock.fixed(CUTOFF, ZoneOffset.UTC));
    }

    // オフセットは「前回解除時刻」を24時間前から何マイクロ秒動かすか。正なら経過時間は24時間未満。
    @ParameterizedTest(name = "{0} の履歴時刻を24時間前から {1}µs 動かすと HTTP {2}")
    @CsvSource({
            "ADMIN_MANUAL,  1, 429",
            "ADMIN_MANUAL,  0, 200",
            "ADMIN_MANUAL, -1, 200",
            "NO_SHOW_WAIVER,  1, 429",
            "NO_SHOW_WAIVER,  0, 200",
            "NO_SHOW_WAIVER, -1, 200"
    })
    void checksElapsedDayAtMicrosecondPrecision(PenaltyLiftReason history, long priorOffset, int expectedStatus)
            throws Exception {
        Clock eligibilityClock = (Clock) ReflectionTestUtils.getField(waiverEligibility, "utcClock");
        assertThat(eligibilityClock.instant()).isEqualTo(CUTOFF);
        Instant prior = CUTOFF.minus(24, ChronoUnit.HOURS).plus(priorOffset, ChronoUnit.MICROS);
        fixture = transactions().execute(transaction -> createFixture(history, prior));
        evictRecruitmentFlag();
        assertThat(featureFlagService.isEnabled(RECRUITMENT_FLAG)).isTrue();
        assertThat(noShows.countConfirmedNoShowsForPenalty(
                fixture.targetId(), 180, false, TEAM.name(), fixture.teamId(), epochMicros(CUTOFF))).isEqualTo(1L);

        long baseline = waiverCount();
        assertThat(baseline).isEqualTo(history == PenaltyLiftReason.NO_SHOW_WAIVER ? 1L : 0L);
        assertThat(currentLinkCount()).isZero();
        var penaltyBefore = jdbc.queryForMap(
                "SELECT * FROM recruitment_user_penalties WHERE id = ?", fixture.penaltyId());
        assertThat(penaltyBefore.get("lifted_at")).isNull();

        Long actorId = fixture.actorId();
        String auth = "Bearer " + authTokenService.issueAccessToken(actorId, roleClaimResolver.resolveRoles(actorId),
                statusClaimResolver.isPendingParentalConsent(actorId));
        long recordId = fixture.current().recordId();
        String path = "/api/v1/scopes/TEAM/" + fixture.teamId() + "/no-shows/" + recordId + "/waivers";
        String preview = mockMvc.perform(post(path + "/preview").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("selectedNoShowIds", List.of(recordId)))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value("LIFTED"))
                .andReturn().getResponse().getContentAsString();
        String fingerprint = json.readTree(preview).path("data").path("previewFingerprint").asText();
        var result = mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("selectedNoShowIds", List.of(recordId),
                                "previewFingerprint", fingerprint, "reason", "試".repeat(150)))))
                .andExpect(status().is(expectedStatus));

        if (expectedStatus == 429) {
            result.andExpect(jsonPath("$.error.code").value(RecruitmentErrorCode.WAIVER_LIFT_RATE_LIMIT.getCode()));
            assertThat(waiverCount()).isEqualTo(baseline);
            assertThat(currentLinkCount()).isZero();
            assertThat(jdbc.queryForMap("SELECT * FROM recruitment_user_penalties WHERE id = ?", fixture.penaltyId()))
                    .usingRecursiveComparison().isEqualTo(penaltyBefore);
            return;
        }

        String response = result.andExpect(jsonPath("$.data.outcome").value("LIFTED"))
                .andExpect(jsonPath("$.data.selectedCount").value(1)).andReturn().getResponse().getContentAsString();
        String operationId = json.readTree(response).path("data").path("operationId").asText();
        assertThat(waiverCount()).isEqualTo(baseline + 1);
        assertThat(currentLinkCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_no_show_waiver_records
                WHERE waiver_id = UUID_TO_BIN(?) AND no_show_record_id = ?
                """, Long.class, operationId, recordId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', created_at)
                FROM recruitment_no_show_waivers WHERE id = UUID_TO_BIN(?) AND actual_lift = TRUE
                """, Long.class, operationId)).isEqualTo(epochMicros(CUTOFF));
        assertThat(jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', lifted_at)
                FROM recruitment_user_penalties
                WHERE id = ? AND lifted_by = ? AND lift_reason = 'NO_SHOW_WAIVER'
                """, Long.class, fixture.penaltyId(), actorId)).isEqualTo(epochMicros(CUTOFF));
    }

    private Fixture createFixture(PenaltyLiftReason history, Instant prior) {
        String slug = "c09-rate-" + UUID.randomUUID().toString().substring(0, 18);
        TeamEntity team = TeamEntity.builder().slug(slug).name(slug).template("sports")
                .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build();
        entityManager.persist(team);
        Long teamId = team.getId();
        Long actorId = insertUser();
        Long targetId = insertUser();
        MembershipTestHelper.insertMembership(entityManager, actorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(entityManager, actorId, "ADMIN", teamId, null);

        Fact current = createFact(teamId, actorId, targetId, CUTOFF.minus(25, ChronoUnit.HOURS));
        var setting = RecruitmentPenaltySettingEntity.builder().scopeType(TEAM).scopeId(teamId).build();
        setting.update(true, 1, 180, 30, PenaltyApplyScope.THIS_SCOPE_ONLY, false, 30);
        Long settingId = settings.save(setting).getId();
        LocalDateTime wall = LocalDateTime.ofInstant(CUTOFF, UserZoneLocalDateTimeParser.SERVER_ZONE);
        Long penaltyId = penalties.save(RecruitmentUserPenaltyEntity.builder()
                .userId(targetId).scopeType(TEAM).scopeId(teamId).triggeredBySettingId(settingId)
                .triggeredNoShowCount(1).startedAt(wall.minusMinutes(30)).expiresAt(wall.plusDays(1)).build()).getId();

        Long priorPenaltyId = insertPreviousPenalty(teamId, actorId, targetId, settingId, history, prior);
        Fact past = null;
        if (history == PenaltyLiftReason.NO_SHOW_WAIVER) {
            past = createFact(teamId, actorId, targetId, prior.minus(25, ChronoUnit.HOURS));
            var evidence = new RecruitmentNoShowWaiverPenaltyEvidence(priorPenaltyId, settingId,
                    TEAM, teamId, TEAM, teamId, 1, 180, 1, 0, true, true);
            var previous = waivers.saveAndFlush(RecruitmentNoShowWaiverEntity.builder()
                    .scopeType(TEAM).scopeId(teamId).scopeClosureGeneration(0)
                    .actorUserId(actorId).targetUserId(targetId).createdAt(prior)
                    .reason("過去の免除理由".repeat(30)).selectedCount(1).outcome(RecruitmentNoShowWaiverOutcome.LIFTED)
                    .actualLift(true).qualifyingRelease(true).priorQualifyingCount(0).repeatAlertRequested(false)
                    .penaltyEvidence(List.of(evidence)).build());
            links.saveAndFlush(new RecruitmentNoShowWaiverRecordEntity(previous.getId(), past.recordId()));
            assertThat(waivers.findLatestActualLift(actorId, targetId, Limit.of(1))).containsExactly(prior);
            assertThat(penalties.findLatestLegacyManualLiftMicros(targetId, actorId)).isNull();
        } else {
            assertThat(penalties.findLatestLegacyManualLiftMicros(targetId, actorId)).isEqualTo(epochMicros(prior));
            assertThat(waivers.findLatestActualLift(actorId, targetId, Limit.of(1))).isEmpty();
        }
        return new Fixture(teamId, actorId, targetId, settingId, penaltyId, current, past, enableRecruitmentFlag());
    }

    private Long insertPreviousPenalty(Long teamId, Long actorId, Long targetId, Long settingId,
                                      PenaltyLiftReason history, Instant prior) {
        LocalDateTime startUtc = LocalDateTime.ofInstant(prior.minus(1, ChronoUnit.HOURS), ZoneOffset.UTC);
        LocalDateTime endUtc = LocalDateTime.ofInstant(prior.plus(1, ChronoUnit.DAYS), ZoneOffset.UTC);
        assertThat(jdbc.update("""
                INSERT INTO recruitment_user_penalties
                    (user_id, scope_type, scope_id, penalty_type, triggered_by_setting_id,
                     triggered_no_show_count, started_at, expires_at, lifted_at, lifted_by, lift_reason, created_at)
                VALUES (?, 'TEAM', ?, 'NO_SHOW', ?, 1, ?, ?,
                        TIMESTAMPADD(MICROSECOND, ?, '1970-01-01 00:00:00'), ?, ?, ?)
                """, targetId, teamId, settingId, startUtc, endUtc, epochMicros(prior),
                actorId, history.name(), startUtc)).isEqualTo(1);
        Long priorPenaltyId = jdbc.queryForObject("""
                SELECT id FROM recruitment_user_penalties WHERE user_id = ? AND lifted_by = ? AND lift_reason = ?
                """, Long.class, targetId, actorId, history.name());
        assertThat(jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', lifted_at)
                FROM recruitment_user_penalties WHERE id = ?
                """, Long.class, priorPenaltyId)).isEqualTo(epochMicros(prior));
        return priorPenaltyId;
    }

    private Fact createFact(Long teamId, Long actorId, Long targetId, Instant recordedAt) {
        LocalDateTime start = LocalDateTime.ofInstant(recordedAt, UserZoneLocalDateTimeParser.SERVER_ZONE).minusHours(4);
        Long listingId = listings.save(RecruitmentListingEntity.builder()
                .scopeType(TEAM).scopeId(teamId).categoryId(1L).title("欠席免除の時刻境界")
                .participationType(RecruitmentParticipationType.INDIVIDUAL).startAt(start).endAt(start.plusHours(2))
                .applicationDeadline(start.minusDays(1)).autoCancelAt(start.minusDays(2)).capacity(10).minCapacity(1)
                .status(RecruitmentListingStatus.OPEN).createdBy(actorId).build()).getId();
        var participant = RecruitmentParticipantEntity.builder().listingId(listingId)
                .participantType(RecruitmentParticipantType.USER).userId(targetId).appliedBy(targetId)
                .appliedAt(start.minusDays(3)).build();
        participant.markNoShow();
        entityManager.persist(participant);
        var record = RecruitmentNoShowRecordEntity.builder().participantId(participant.getId())
                .listingId(listingId).userId(targetId).reason(NoShowReason.ADMIN_MARKED).recordedBy(actorId).build();
        record.confirm();
        Long recordId = noShows.saveAndFlush(record).getId();
        assertThat(jdbc.update("""
                UPDATE recruitment_no_show_records
                SET recorded_at = TIMESTAMPADD(MICROSECOND, ?, '1970-01-01 00:00:00') WHERE id = ?
                """, epochMicros(recordedAt), recordId)).isEqualTo(1);
        return new Fact(listingId, participant.getId(), recordId);
    }

    private Long insertUser() {
        String email = "c09-rate-" + UUID.randomUUID() + "@example.test";
        var emailColumns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(jdbc, email);
        jdbc.update("""
                INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                    is_searchable, handle_searchable, contact_approval_required, online_visibility,
                    dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted,
                    follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at)
                VALUES (?, ?, 'C09', 'Rate', 'C09 Rate', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE',
                    1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, emailColumns.ciphertext(), emailColumns.lookup());
        return jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
    }

    private FlagChange enableRecruitmentFlag() {
        var existing = featureFlags.findByFlagKey(RECRUITMENT_FLAG).orElse(null);
        if (existing == null) {
            var flag = FeatureFlagEntity.builder().flagKey(RECRUITMENT_FLAG).description("欠席免除の時刻境界").build();
            flag.updateFlag(true, null);
            return new FlagChange(featureFlags.save(flag).getId(), true);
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
        } else {
            assertThat(jdbc.update("""
                    UPDATE feature_flags SET is_enabled = FALSE, updated_at = updated_at
                    WHERE id = ? AND flag_key = ? AND is_enabled = TRUE
                    """, change.id(), RECRUITMENT_FLAG)).isEqualTo(1);
        }
    }

    @AfterEach
    void removeOwnedRows() {
        if (originalEligibilityClock != null) {
            ReflectionTestUtils.setField(waiverEligibility, "utcClock", originalEligibilityClock);
        }
        if (fixture == null) {
            return;
        }
        try {
            await().atMost(Duration.ofSeconds(20)).until(() -> eventPool.getActiveCount() == 0
                    && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
            transactions().executeWithoutResult(transaction -> {
                jdbc.update("""
                        DELETE FROM notifications WHERE user_id = ? AND source_type = 'RECRUITMENT_WAIVER_RESULT'
                        AND source_id = ?
                        """, fixture.targetId(), fixture.current().recordId());
                jdbc.update("""
                        DELETE FROM audit_logs WHERE event_type = 'RECRUITMENT_NO_SHOW_WAIVED'
                        AND user_id = ? AND target_user_id = ? AND team_id = ?
                        """, fixture.actorId(), fixture.targetId(), fixture.teamId());
                jdbc.update("""
                        DELETE l FROM recruitment_no_show_waiver_records l
                        JOIN recruitment_no_show_waivers w ON w.id = l.waiver_id WHERE w.target_user_id = ?
                        """, fixture.targetId());
                jdbc.update("DELETE FROM recruitment_no_show_waivers WHERE target_user_id = ?", fixture.targetId());
                jdbc.update("DELETE FROM recruitment_user_penalties WHERE user_id = ?", fixture.targetId());
                jdbc.update("DELETE FROM recruitment_penalty_settings WHERE id = ?", fixture.settingId());
                removeFact(fixture.current());
                if (fixture.past() != null) {
                    removeFact(fixture.past());
                }
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?", fixture.actorId(), fixture.teamId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?",
                        fixture.actorId(), fixture.teamId());
                jdbc.update("DELETE FROM teams WHERE id = ?", fixture.teamId());
                jdbc.update("DELETE FROM users WHERE id IN (?, ?)", fixture.actorId(), fixture.targetId());
            });
        } finally {
            try {
                transactions().executeWithoutResult(transaction -> restoreRecruitmentFlag(fixture.flagChange()));
            } finally {
                evictRecruitmentFlag();
            }
        }
    }

    private void removeFact(Fact fact) {
        jdbc.update("DELETE FROM recruitment_no_show_records WHERE id = ?", fact.recordId());
        jdbc.update("DELETE FROM recruitment_participants WHERE id = ?", fact.participantId());
        jdbc.update("DELETE FROM recruitment_listings WHERE id = ?", fact.listingId());
    }

    private void evictRecruitmentFlag() {
        var cache = cacheManager.getCache("featureFlags");
        if (cache != null) {
            cache.evict(RECRUITMENT_FLAG);
        }
    }

    private long waiverCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM recruitment_no_show_waivers WHERE target_user_id = ?",
                Long.class, fixture.targetId());
    }

    private long currentLinkCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM recruitment_no_show_waiver_records WHERE no_show_record_id = ?",
                Long.class, fixture.current().recordId());
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(transactionManager);
    }

    private static long epochMicros(Instant time) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, time);
    }

    private record Fact(Long listingId, Long participantId, Long recordId) {
    }

    private record FlagChange(Long id, boolean inserted) {
    }

    private record Fixture(Long teamId, Long actorId, Long targetId, Long settingId, Long penaltyId, Fact current,
                           Fact past, FlagChange flagChange) {
    }
}
