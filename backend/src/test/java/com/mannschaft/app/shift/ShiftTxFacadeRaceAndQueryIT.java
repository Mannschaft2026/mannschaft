package com.mannschaft.app.shift;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.shift.entity.ShiftAssignmentRunEntity;
import com.mannschaft.app.shift.repository.ShiftAssignmentRunRepository;
import org.awaitility.Awaitility;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.stubbing.Answer;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftChangeRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftChangeRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.shift.dto.CreateChangeRequestRequest;
import com.mannschaft.app.shift.dto.CreateSwapRequestRequest;
import com.mannschaft.app.shift.service.ShiftAutoAssignFacade;
import com.mannschaft.app.shift.service.ShiftChangeRequestFacade;
import com.mannschaft.app.shift.service.ShiftManageAccessGate;
import com.mannschaft.app.shift.service.ShiftRequestFacade;
import com.mannschaft.app.shift.service.ShiftScheduleFacade;
import com.mannschaft.app.shift.service.ShiftSwapFacade;
import com.mannschaft.app.shift.service.ShiftSwapService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.shift.dto.CreateShiftScheduleRequest;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 認可をトランザクションの外へ出した型（CMP-260923-0954 W2 / plan4）の<b>競合・ロック順・クエリ回数</b>の契約テスト。
 *
 * <p>既存の {@code *ScopeContractIT} は {@code @Transactional}（テスト全体が 1 tx）で、Facade と tx 本体が
 * 同じ tx に畳まれる。本クラスは<b>意図的に {@code @Transactional} を付けず</b>、データをコミットして
 * 実際に「認可（tx の外）→ tx」の 2 段を踏ませる。終了時に自分で作った行を消す。</p>
 *
 * <ul>
 *   <li>K1（AC-17）: 認可の<b>後</b>・tx の<b>前</b>に親スケジュールを論理削除し（Gate / AccessControlService の spy で
 *       決定的に挿入）、<b>本人以外のすべての経路</b>（swap の作成・承諾・承認・管理者取消、change の作成・一覧・審査・
 *       管理者詳細、auto-assign の実行・確定・破棄・一覧・詳細・目視確認）が解決時と同じコード・message の 404 になり、
 *       DB（全列＝version・更新時刻まで）が不変であること。本人の経路は是正前から親に依存しないので対象外。</li>
 *   <li>K6（AC-19）: 別 tx が親スケジュール行を {@code FOR UPDATE} で握っていても、部外者は run・確定・破棄のどれも
 *       待たずに 404。許可された管理者は認可の後に {@code FOR UPDATE} へ進む（要求スレッドが {@code findByIdForUpdate} の中で塞がれている状態が
 *       現れるまで条件待ちして確認する。固定 sleep は使わない）。</li>
 *   <li>K7（CMP-260903-0701 Codex P2）: 未公開の秘匿判定が SUPPORTER（NON_VIEWER）と判定した直後に MEMBER への昇格が
 *       commit されても、交代申請の承諾・作成、変更依頼の作成は所属の再判定で通らず、判定時点の拒否（作成は 403 COMMON_002、
 *       承諾は CMP-261224-1608 Q3 是により不在と同一の 404 SHIFT_005）で止まり DB は不変であること。</li>
 *   <li>AC-18: 許可経路で、認可のクエリ（Gate）・scope 解決・tx 本体を分けて数え、合計が一致し、
 *       自ドメインの読み直しがちょうど 1 巡（scope と同数）増えていること。</li>
 *   <li>AC-18b（CMP-260905-1630）: 未公開の秘匿を足した参照系 4 GET と変更依頼の一覧・作成の SQL 本数を固定し、
 *       閲覧扱いの EP では秘匿で本数が増えない（canView を 2 回評価しない）こと。</li>
 *   <li>AC-18c（CMP-260905-1630）: 変更依頼の取下げ（本人以外）は公開側で在籍を読み直さず、追加の認可読取は未公開経路だけ。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("shift 認可ファサード型（W2）の競合・ロック順・クエリ回数")
class ShiftTxFacadeRaceAndQueryIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftAssignmentRunRepository runRepository;
    @Autowired
    private ShiftSwapRequestRepository swapRepository;
    @Autowired
    private ShiftChangeRequestRepository changeRequestRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private ShiftSwapFacade swapFacade;
    @Autowired
    private ShiftSwapService swapService;
    @Autowired
    private ShiftRequestFacade requestFacade;
    @Autowired
    private ShiftAutoAssignFacade autoAssignFacade;
    @Autowired
    private ShiftScheduleFacade scheduleFacade;
    @Autowired
    private com.mannschaft.app.shift.service.ShiftPositionFacade lifecyclePositionFacade;
    @Autowired
    private com.mannschaft.app.shift.service.ShiftSlotFacade lifecycleSlotFacade;
    @Autowired
    private com.mannschaft.app.shift.service.MemberWorkConstraintFacade lifecycleConstraintFacade;
    @Autowired
    private TeamService teamService;
    @Autowired
    private ShiftChangeRequestFacade changeRequestFacade;

    /** 認可の「後」に割り込むための spy（実処理は呼んだ上で、直後にフックを走らせる）。 */
    @MockitoSpyBean
    private ScopeConcealingAccessGate gate;
    /** シフト管理の判定（CMP-261125-2114）。管理操作・閲覧の認可の「後」に割り込むための spy。 */
    @MockitoSpyBean
    private ShiftManageAccessGate manageGate;
    /** Gate を通らない認可（詳細・目視確認・変更依頼の管理者詳細）の「後」に割り込むための spy。 */
    @MockitoSpyBean
    private AccessControlService accessControlService;

    @PersistenceContext
    private EntityManager em;

    private TransactionTemplate tx;
    private ExecutorService executor;

    private String suffix;
    private Long teamId;
    private Long adminId;
    private Long memberId;
    private Long member2Id;
    private Long outsiderId;
    /** K7 だけが作る SUPPORTER（他のテストでは null）。 */
    private Long supporterId;
    private Long scheduleId;
    private Long slotId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        executor = Executors.newCachedThreadPool();
        suffix = Long.toHexString(System.nanoTime());
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_AUTO_ASSIGN_ENABLED");

        tx.executeWithoutResult(status -> {
            teamId = insertTeam("W2FACADE-" + suffix);
            adminId = insertUser("w2f-admin-" + suffix + "@example.com");
            memberId = insertUser("w2f-member-" + suffix + "@example.com");
            member2Id = insertUser("w2f-member2-" + suffix + "@example.com");
            outsiderId = insertUser("w2f-outsider-" + suffix + "@example.com");
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, member2Id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                    .teamId(teamId)
                    .title("W2FACADE " + suffix)
                    .periodType(ShiftPeriodType.WEEKLY)
                    .startDate(LocalDate.of(2026, 3, 1))
                    .endDate(LocalDate.of(2026, 3, 7))
                    .status(ShiftScheduleStatus.DRAFT)
                    .createdBy(adminId)
                    .build()).getId();
            slotId = slotRepository.save(ShiftSlotEntity.builder()
                    .scheduleId(scheduleId)
                    .slotDate(LocalDate.of(2026, 3, 2))
                    .startTime(LocalTime.of(9, 0))
                    .endTime(LocalTime.of(18, 0))
                    .requiredCount(1)
                    .build()).getId();
        });
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        SecurityContextHolder.clearContext();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        tx.executeWithoutResult(status -> {
            em.createNativeQuery("DELETE FROM member_work_constraints WHERE team_id = :team")
                    .setParameter("team", teamId).executeUpdate();
            deleteWhere("shift_assignments", "run_id IN (SELECT id FROM shift_assignment_runs WHERE schedule_id = :sid)");
            deleteWhere("shift_assignment_runs", "schedule_id = :sid");
            deleteWhere("shift_swap_requests", "slot_id IN (SELECT id FROM shift_slots WHERE schedule_id = :sid)");
            deleteWhere("shift_change_requests", "schedule_id = :sid");
            deleteWhere("shift_slots", "schedule_id = :sid");
            deleteWhere("shift_schedules", "id = :sid");
            em.createNativeQuery("DELETE FROM shift_schedules WHERE team_id = :tid")
                    .setParameter("tid", teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM shift_positions WHERE team_id = :tid")
                    .setParameter("tid", teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM user_roles WHERE team_id = :tid").setParameter("tid", teamId)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = :tid")
                    .setParameter("tid", teamId).executeUpdate();
            var userIds = java.util.stream.Stream.of(adminId, memberId, member2Id, outsiderId, supporterId).filter(java.util.Objects::nonNull).toList();
            if (!userIds.isEmpty()) em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)")
                    .setParameter("ids", userIds).executeUpdate();
            em.createNativeQuery("DELETE FROM teams WHERE id = :tid").setParameter("tid", teamId).executeUpdate();
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", teamId);
        });
    }

    private void deleteWhere(String table, String where) {
        em.createNativeQuery("DELETE FROM " + table + " WHERE " + where).setParameter("sid", scheduleId)
                .executeUpdate();
    }

    @Test
    @DisplayName("CMP-261004-1821: シフト本体TX入口でチーム削除が確定したら403・シフト行不変")
    void scopeLifecycle_削除先行はシフトを作成しない() {
        Long before = countTeamSchedules();
        var deleted = new java.util.concurrent.atomic.AtomicBoolean();
        setAuth(adminId);
        // 旧製品の最初のINSERT、修正後の共通ロック取得SQLの直前は、いずれもFacadeの生存照会後・本体の保存前。
        // StatementInspectorは実SQLを書き換えない。新しいSpring spy/contextを増やさず、この境界だけで割り込む。
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String normalized = sql.toLowerCase(java.util.Locale.ROOT);
            if ((normalized.startsWith("insert into shift_schedules")
                    || normalized.startsWith("insert into scope_lifecycle_locks")) && deleted.compareAndSet(false, true)) {
                TransactionTemplate deletion = new TransactionTemplate(transactionManager);
                deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                deletion.executeWithoutResult(status -> teamService.deleteTeam(teamId, adminId));
            }
        })) {
            assertThatThrownBy(() -> scheduleFacade.createSchedule(teamId, lifecycleCreateRequest(), adminId))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        }
        assertThat(deleted).isTrue();
        assertThat(countTeamSchedules()).isEqualTo(before);
        assertThat(lifecycleTeamDeleted()).isTrue();
    }

    @Test
    @DisplayName("CMP-261004-1821: シフト作成が先ならチーム削除は業務TXのcommitまで共通ロックで待つ")
    void scopeLifecycle_シフト作成先行はチーム削除を待たせる() throws Exception {
        var created = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(
                executor, transactionManager, em,
                sql -> sql.startsWith("insert into shift_schedules"),
                () -> {
                    setAuth(adminId);
                    try {
                        return scheduleFacade.createSchedule(teamId, lifecycleCreateRequest(), adminId);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                },
                () -> teamService.deleteTeam(teamId, adminId));
        // REDでも保持を必ず解き、作成された自分の行だけを後始末する。
        assertThat(created.getId()).isNotNull();
        assertThat(lifecycleTeamDeleted()).isTrue();
        Long savedRows = tx.execute(status -> ((Number) em.createNativeQuery(
                "SELECT COUNT(*) FROM shift_schedules WHERE id = :id AND team_id = :team")
                .setParameter("id", created.getId()).setParameter("team", teamId).getSingleResult()).longValue());
        assertThat(savedRows).isEqualTo(1L);
    }

    private CreateShiftScheduleRequest lifecycleCreateRequest() {
        return new CreateShiftScheduleRequest("CMP-261004-1821 " + suffix, "WEEKLY",
                LocalDate.of(2027, 1, 4), LocalDate.of(2027, 1, 10), null, null);
    }

    private Long countTeamSchedules() {
        return tx.execute(status -> ((Number) em.createNativeQuery(
                "SELECT COUNT(*) FROM shift_schedules WHERE team_id = :id")
                .setParameter("id", teamId).getSingleResult()).longValue());
    }

    private boolean lifecycleTeamDeleted() {
        return Boolean.TRUE.equals(tx.execute(status -> ((Number) em.createNativeQuery(
                "SELECT COUNT(*) FROM teams WHERE id = :id AND deleted_at IS NOT NULL")
                .setParameter("id", teamId).getSingleResult()).longValue() == 1));
    }

    /** 先行4保存に続く、共通スコープロックの横展開対象。実Facade・実認可・実SQLだけを使う。 */
    private enum LifecycleFollowupSave {
        POSITION_CREATE("insert into shift_positions", CommonErrorCode.COMMON_002),
        SCHEDULE_UPDATE("update shift_schedules", ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);

        private final String dml;
        private final com.mannschaft.app.common.ErrorCode rejection;

        LifecycleFollowupSave(String dml, com.mannschaft.app.common.ErrorCode rejection) {
            this.dml = dml;
            this.rejection = rejection;
        }
    }

    @ParameterizedTest
    @EnumSource(LifecycleFollowupSave.class)
    @DisplayName("CMP-261004-1821追撃: 生存照会後の削除先行は保存を拒否し業務行を変えない")
    void scopeLifecycleFollowup_削除先行は保存しない(LifecycleFollowupSave save) {
        String before = lifecycleFollowupSnapshot();
        var deleted = new java.util.concurrent.atomic.AtomicBoolean();
        setAuth(adminId);
        Throwable failure;
        // 前製品では最初の業務DML、修正後では生存照会後の共通ロック取得直前へ割り込む。
        // 共通ロックを取る前なので、削除は別接続で確定できる。SQL自体は変更しない。
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String normalized = sql.toLowerCase(java.util.Locale.ROOT);
            if ((normalized.contains(save.dml) || normalized.contains("insert into scope_lifecycle_locks"))
                    && deleted.compareAndSet(false, true)) {
                TransactionTemplate deletion = new TransactionTemplate(transactionManager);
                deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                deletion.executeWithoutResult(status -> teamService.deleteTeam(teamId, adminId));
            }
        })) {
            failure = org.assertj.core.api.Assertions.catchThrowable(() -> lifecycleFollowupSave(save));
        }
        // REDでも、同期点が実際に走り、チームの削除がcommitしたことを先に確認する。
        assertThat(deleted).as("保存直前に実削除を確定した").isTrue();
        assertThat(lifecycleTeamDeleted()).isTrue();
        assertThat(failure).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(save.rejection));
        assertThat(lifecycleFollowupSnapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(LifecycleFollowupSave.class)
    @DisplayName("CMP-261004-1821追撃: 保存先行は業務commitまでチーム削除を共通行で待たせる")
    void scopeLifecycleFollowup_保存先行は削除を待たせる(LifecycleFollowupSave save) throws Exception {
        ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                sql -> sql.contains(save.dml),
                () -> {
                    setAuth(adminId);
                    try {
                        return lifecycleFollowupSave(save);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                },
                () -> teamService.deleteTeam(teamId, adminId));
        assertThat(lifecycleTeamDeleted()).isTrue();
        if (save == LifecycleFollowupSave.POSITION_CREATE) {
            Long count = tx.execute(status -> ((Number) em.createNativeQuery(
                    "SELECT COUNT(*) FROM shift_positions WHERE team_id = :team AND name = :name")
                    .setParameter("team", teamId).setParameter("name", lifecycleFollowupTitle())
                    .getSingleResult()).longValue());
            assertThat(count).isEqualTo(1L);
        } else {
            Object title = tx.execute(status -> em.createNativeQuery("SELECT title FROM shift_schedules WHERE id = :id")
                    .setParameter("id", scheduleId).getSingleResult());
            assertThat(title).isEqualTo(lifecycleFollowupTitle());
        }
    }

    private Object lifecycleFollowupSave(LifecycleFollowupSave save) {
        return switch (save) {
            case POSITION_CREATE -> lifecyclePositionFacade.createPosition(teamId,
                    new com.mannschaft.app.shift.dto.CreatePositionRequest(lifecycleFollowupTitle(), 0), adminId);
            case SCHEDULE_UPDATE -> scheduleFacade.updateSchedule(scheduleId,
                    new com.mannschaft.app.shift.dto.UpdateShiftScheduleRequest(
                            lifecycleFollowupTitle(), null, null, null, null, null), adminId);
        };
    }

    private String lifecycleFollowupTitle() {
        return "CMP1821-followup-" + suffix;
    }

    private String lifecycleFollowupSnapshot() {
        return tx.execute(status -> {
            List<?> schedules = em.createNativeQuery("SELECT * FROM shift_schedules WHERE team_id = :id ORDER BY id")
                    .setParameter("id", teamId).getResultList();
            List<?> positions = em.createNativeQuery("SELECT * FROM shift_positions WHERE team_id = :id ORDER BY id")
                    .setParameter("id", teamId).getResultList();
            return Stream.concat(schedules.stream(), positions.stream())
                    .map(row -> Arrays.deepToString((Object[]) row)).collect(Collectors.joining("\n"));
        });
    }

    /** 先行4保存に続く、共通スコープロックの横展開対象。実Facade・実認可・実SQLだけを使う。 */
    private enum LifecycleNextSave {
        SLOT_UPDATE("update shift_slots", ShiftErrorCode.SHIFT_SLOT_NOT_FOUND),
        CONSTRAINT_UPSERT("insert into member_work_constraints", ShiftErrorCode.WORK_CONSTRAINT_FORBIDDEN);

        private final String dml;
        private final com.mannschaft.app.common.ErrorCode rejection;

        LifecycleNextSave(String dml, com.mannschaft.app.common.ErrorCode rejection) {
            this.dml = dml;
            this.rejection = rejection;
        }
    }

    @ParameterizedTest
    @EnumSource(LifecycleNextSave.class)
    @DisplayName("CMP-261004-1821追撃: 生存照会後の削除先行は保存を拒否し業務行を変えない")
    void scopeLifecycleNext_削除先行は保存しない(LifecycleNextSave save) {
        String before = lifecycleNextSnapshot();
        var deleted = new java.util.concurrent.atomic.AtomicBoolean();
        setAuth(adminId);
        Throwable failure;
        // 前製品では最初の業務DML、修正後では生存照会後の共通ロック取得直前へ割り込む。
        // 共通ロックを取る前なので、削除は別接続で確定できる。SQL自体は変更しない。
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String normalized = sql.toLowerCase(java.util.Locale.ROOT);
            if ((normalized.contains(save.dml) || normalized.contains("insert into scope_lifecycle_locks"))
                    && deleted.compareAndSet(false, true)) {
                TransactionTemplate deletion = new TransactionTemplate(transactionManager);
                deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                deletion.executeWithoutResult(status -> teamService.deleteTeam(teamId, adminId));
            }
        })) {
            failure = org.assertj.core.api.Assertions.catchThrowable(() -> lifecycleNextSave(save));
        }
        // REDでも、同期点が実際に走り、チームの削除がcommitしたことを先に確認する。
        assertThat(deleted).as("保存直前に実削除を確定した").isTrue();
        assertThat(lifecycleTeamDeleted()).isTrue();
        assertThat(failure).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(save.rejection));
        assertThat(lifecycleNextSnapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(LifecycleNextSave.class)
    @DisplayName("CMP-261004-1821追撃: 保存先行は業務commitまでチーム削除を共通行で待たせる")
    void scopeLifecycleNext_保存先行は削除を待たせる(LifecycleNextSave save) throws Exception {
        ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                sql -> sql.contains(save.dml),
                () -> {
                    setAuth(adminId);
                    try {
                        return lifecycleNextSave(save);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                },
                () -> teamService.deleteTeam(teamId, adminId));
        assertThat(lifecycleTeamDeleted()).isTrue();
        if (save == LifecycleNextSave.SLOT_UPDATE) {
            Object note = tx.execute(status -> em.createNativeQuery("SELECT note FROM shift_slots WHERE id = :id")
                    .setParameter("id", slotId).getSingleResult());
            assertThat(note).isEqualTo(lifecycleNextTitle());
        } else {
            Long count = tx.execute(status -> ((Number) em.createNativeQuery("""
                    SELECT COUNT(*) FROM member_work_constraints
                    WHERE team_id = :team AND user_id = :user AND max_monthly_days = 20 AND note = :note
                    """).setParameter("team", teamId).setParameter("user", memberId)
                    .setParameter("note", lifecycleNextTitle()).getSingleResult()).longValue());
            assertThat(count).isEqualTo(1L);
        }
    }

    private Object lifecycleNextSave(LifecycleNextSave save) {
        return switch (save) {
            case SLOT_UPDATE -> lifecycleSlotFacade.updateSlot(slotId,
                    new com.mannschaft.app.shift.dto.UpdateShiftSlotRequest(
                            null, null, null, null, null, null, lifecycleNextTitle()), adminId);
            case CONSTRAINT_UPSERT -> lifecycleConstraintFacade.upsertConstraint(teamId, memberId,
                    new com.mannschaft.app.shift.dto.MemberWorkConstraintRequest(
                            null, 20, null, null, null, lifecycleNextTitle()), adminId);
        };
    }

    private String lifecycleNextTitle() {
        return "CMP1821-slot-constraint-" + suffix;
    }

    private String lifecycleNextSnapshot() {
        return tx.execute(status -> {
            List<?> schedules = em.createNativeQuery("SELECT * FROM shift_slots WHERE schedule_id = :id ORDER BY id")
                    .setParameter("id", scheduleId).getResultList();
            List<?> positions = em.createNativeQuery("SELECT * FROM member_work_constraints WHERE team_id = :id ORDER BY id")
                    .setParameter("id", teamId).getResultList();
            return Stream.concat(schedules.stream(), positions.stream())
                    .map(row -> Arrays.deepToString((Object[]) row)).collect(Collectors.joining("\n"));
        });
    }

    // ═════════════════════════════════════════════════════════════════════
    // K1 / AC-17: 認可の後・tx の前に親を論理削除 → 解決時と同じコードの 404・DB 不変
    // ═════════════════════════════════════════════════════════════════════

    /** 親を消すタイミング（= どの認可呼び出しの「直後」か）。 */
    private enum Hook {
        GATE_MEMBER, GATE_ADMIN, GATE_OWNER_OR_ADMIN, GATE_PERMITTED,
        /** Gate を使わず AccessControlService を直接呼ぶ経路（詳細・目視確認・変更依頼の管理者詳細）。 */
        ACL_ADMIN_CHECK
    }

    private record Req(Long userId, MockHttpServletRequestBuilder request) { }

    /**
     * 1 経路 = 1 ケース。{@code expected} は各 Facade の認可表と同じコード。
     * swap/run入力では親削除も子の不在コードへ畳む（CMP-260903-0657）。
     *
     * <p><b>対象外（本人の経路）:</b> swap の本人取消・change の取下げ・本人の change 詳細は、是正前から
     * 親（枠・スケジュール）の存在に依存しない仕様（認可表の「本人以外」注記）なので、親が消えても 404 にならない。
     * ここには含めず、本人以外の経路だけを固定する。</p>
     */
    private record ParentDeletedCase(
            String name, Hook hook, ShiftErrorCode expected, Function<ShiftTxFacadeRaceAndQueryIT, Req> req) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<ParentDeletedCase> parentDeletedCases() {
        return Stream.of(
                // --- swap ---
                // CMP-260903-0701: setUp の fixture は DRAFT。DRAFT のままだと一般メンバーの作成・承諾は認可フック
                // （requireMemberOrConceal）より前に秘匿ゲートが不在と同じ 404 で止めるため、フックが走らず
                // 「認可の後・tx の前に親が消えた」競合を検証できない。変更依頼と同じく公開側の COLLECTING へ上げて叩く
                // （秘匿そのものは ShiftSwapUnpublishedConcealmentContractIT が固定する）。
                new ParentDeletedCase("swap 作成（枠→スケジュール）", Hook.GATE_MEMBER,
                        ShiftErrorCode.SHIFT_SLOT_NOT_FOUND,
                        t -> {
                            t.updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
                            return new Req(t.memberId, t.postJson("/api/v1/shifts/swap-requests",
                                    Map.of("slotId", t.slotId, "openCall", true, "reason", "競合テスト")));
                        }),
                new ParentDeletedCase("swap 承諾", Hook.GATE_MEMBER, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND,
                        t -> {
                            t.updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
                            return new Req(t.member2Id, post("/api/v1/shifts/swap-requests/{id}/accept", t.newSwap()));
                        }),
                new ParentDeletedCase("swap 承認（resolve）", Hook.GATE_ADMIN, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND,
                        t -> new Req(t.adminId, t.postJson("/api/v1/shifts/swap-requests/" + t.newSwap() + "/resolve",
                                Map.of("action", "APPROVE", "adminNote", "承認")))),
                // CMP-260903-0701: 申請者以外の取消は、秘匿ゲートの評価結果（ViewAccess）を受け取る管理の判定点
                // （requireManageOrConceal）を通る。未公開（DRAFT）の ADMIN では秘匿ゲートが判定を終えるのでその直後に削除する。
                new ParentDeletedCase("swap 管理者による取消（申請者以外）", Hook.GATE_ADMIN,
                        ShiftErrorCode.SWAP_REQUEST_NOT_FOUND,
                        t -> new Req(t.adminId, delete("/api/v1/shifts/swap-requests/{id}", t.newSwap()))),
                // --- change request ---
                // CMP-260905-1630: setUp の fixture は DRAFT。DRAFT のままだと一般メンバーの作成は認可フック
                // （requireMemberOrConceal）より前に秘匿ゲートが不在と同じ 404 SHIFT_001 で止めるため、フックが走らず
                // 「認可の後・tx の前に親が消えた」競合を検証できない（フック実行の確認で失敗する）。
                // また DRAFT は変更依頼の受付外（409）になった。競合の検証という本来の目的を保つため、作成を受け付ける
                // COLLECTING へ上げてから叩く（秘匿そのものは ShiftUnpublishedReadConcealmentContractIT が固定する）。
                new ParentDeletedCase("change 作成", Hook.GATE_MEMBER, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND,
                        t -> {
                            t.updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
                            return new Req(t.memberId, t.postJson("/api/v1/shifts/change-requests",
                                    Map.of("scheduleId", t.scheduleId, "requestType", "INDIVIDUAL_SWAP",
                                            "reason", "競合テスト")));
                        }),
                // 一覧も同様。DRAFT のままだと秘匿ヘルパー内の 404 で「たまたま」通ってしまうので公開側で検証する。
                new ParentDeletedCase("change 一覧", Hook.GATE_PERMITTED, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND,
                        t -> {
                            t.updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
                            return new Req(t.memberId, get("/api/v1/shifts/change-requests")
                                    .param("scheduleId", String.valueOf(t.scheduleId)));
                        }),
                new ParentDeletedCase("change 審査", Hook.GATE_ADMIN, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND,
                        t -> new Req(t.adminId, patch("/api/v1/shifts/change-requests/{id}/review", t.newChangeRequest())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(t.toJson(Map.of("decision", "ACCEPTED", "reviewComment", "承認",
                                        "version", 0))))),
                new ParentDeletedCase("change 管理者による詳細（依頼者以外）", Hook.ACL_ADMIN_CHECK,
                        ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND,
                        t -> new Req(t.adminId, get("/api/v1/shifts/change-requests/{id}", t.newChangeRequest()))),
                // --- auto-assign ---
                new ParentDeletedCase("auto-assign 実行", Hook.GATE_ADMIN, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND,
                        t -> new Req(t.adminId, t.postJson("/api/v1/shifts/schedules/" + t.scheduleId + "/auto-assign",
                                Map.of("strategy", "GREEDY_V1")))),
                new ParentDeletedCase("auto-assign 確定", Hook.ACL_ADMIN_CHECK, ShiftErrorCode.ASSIGNMENT_RUN_NOT_FOUND,
                        t -> {
                            Long runId = t.newRun(ShiftAssignmentRunStatus.CONFIRMED);
                            return new Req(t.adminId, t.postJson(
                                    "/api/v1/shifts/schedules/" + t.scheduleId + "/auto-assign/confirm",
                                    Map.of("runId", runId, "assignmentIds", List.of(1L), "scheduleVersion", 0)));
                        }),
                new ParentDeletedCase("auto-assign 破棄", Hook.ACL_ADMIN_CHECK, ShiftErrorCode.ASSIGNMENT_RUN_NOT_FOUND,
                        t -> new Req(t.adminId, delete("/api/v1/shifts/schedules/{id}/auto-assign", t.scheduleId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(String.valueOf(t.newRun(ShiftAssignmentRunStatus.SUCCEEDED))))),
                new ParentDeletedCase("auto-assign 履歴一覧", Hook.GATE_ADMIN, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND,
                        t -> new Req(t.adminId, get("/api/v1/shifts/schedules/{id}/assignment-runs", t.scheduleId))),
                new ParentDeletedCase("auto-assign 実行ログ詳細", Hook.ACL_ADMIN_CHECK,
                        ShiftErrorCode.ASSIGNMENT_RUN_NOT_FOUND,
                        t -> new Req(t.adminId, get("/api/v1/shifts/assignment-runs/{id}",
                                t.newRun(ShiftAssignmentRunStatus.SUCCEEDED)))),
                new ParentDeletedCase("auto-assign 目視確認", Hook.ACL_ADMIN_CHECK,
                        ShiftErrorCode.ASSIGNMENT_RUN_NOT_FOUND,
                        t -> new Req(t.adminId, post("/api/v1/shifts/assignment-runs/{id}/confirm-visual-review",
                                t.newRun(ShiftAssignmentRunStatus.SUCCEEDED))))
        );
    }

    @ParameterizedTest(name = "K1: {0} — 認可後に親が消えたら 404・DB 不変")
    @MethodSource("parentDeletedCases")
    @DisplayName("K1: 本人以外の全経路で、認可後・tx 前の親の論理削除は解決時と同じコードの 404 になり DB は変わらない")
    void 認可後に親が消えたら404でDB不変(ParentDeletedCase testCase) throws Exception {
        Req req = testCase.req().apply(this);
        String before = snapshot();
        installHookAfterAuthorization(testCase.hook());

        setAuth(req.userId());
        MvcResult result = mockMvc.perform(req.request()).andReturn();

        // フックが実際に走った（親が消えた）ことの確認。走っていなければ 404 の根拠が崩れるので先に見る。
        assertThat(scheduleIsSoftDeleted()).as("フックが走り親スケジュールが論理削除されていること").isTrue();
        assertMutatedOnlyAfterDecision();
        assertNotFound(result, testCase.expected());
        assertThat(snapshot()).as("拒否後も swap / change / run / 割当 / 枠の行は version・更新時刻まで不変").isEqualTo(before);
    }

    /**
     * フックの記録（CMP-260905-1630）。認可の判定点が呼ばれた順に名前を積み、判定を終えて削除したときは直後に
     * {@link #MUTATED} を積む。秘匿ゲートが判定せず素通りした（公開済みで UNCHECKED を返した）呼び出しは
     * {@code 名前(未判定)} として積み、削除しない。
     */
    private final List<String> hookTrail = Collections.synchronizedList(new ArrayList<>());
    private static final String MUTATED = "削除";
    private static final String UNDECIDED = "(未判定)";

    /**
     * 認可の判定点の直後に削除するフック。{@code decided} が偽（判定していない）なら記録だけして削除しない。
     */
    private Answer<Object> afterDecision(String name, Predicate<Object> decided, Runnable mutate) {
        return inv -> {
            Object result = inv.callRealMethod();
            if (decided.test(result)) {
                hookTrail.add(name);
                mutate.run();
                hookTrail.add(MUTATED);
            } else {
                hookTrail.add(name + UNDECIDED);
            }
            return result;
        };
    }

    /** 削除が「判定を終えた認可の直後」にだけ起きたこと（未判定の素通りの直後ではないこと）を確認する。 */
    private void assertMutatedOnlyAfterDecision() {
        List<String> trail = List.copyOf(hookTrail);
        int first = trail.indexOf(MUTATED);
        assertThat(first).as("認可の判定の直後に削除フックが走ったこと（記録 %s）", trail).isPositive();
        for (int i = 0; i < trail.size(); i++) {
            if (MUTATED.equals(trail.get(i))) {
                assertThat(trail.get(i - 1)).as("削除の直前は判定を終えた認可であること（記録 %s）", trail)
                        .doesNotEndWith(UNDECIDED).isNotEqualTo(MUTATED);
            }
        }
    }

    /** 秘匿ゲートは未公開のときだけ権限を判定する（公開済みは UNCHECKED を返して後段に任せる）。 */
    private static boolean concealDecided(Object result) {
        return result != ShiftManageAccessGate.ViewAccess.UNCHECKED;
    }

    private void installHookAfterAuthorization(Hook hook) {
        Runnable mutate = this::softDeleteSchedule;
        switch (hook) {
            case GATE_MEMBER -> {
                // 作成（swap・change）は在籍の判定点（SUPPORTER 除外版）の直後。
                Mockito.doAnswer(afterDecision("requireMemberOrConceal(除外)", r -> true, mutate))
                        .when(manageGate).requireMemberOrConceal(any(), any(), any(), anyBoolean());
                // CMP-261224-1608: 交代の承諾（申請者以外）は、閲覧できない人を不在へ畳む在籍の判定点の直後
                // （公開側では prior 付き版がこの公開版へ委ねる）。
                Mockito.doAnswer(afterDecision("requireMemberOrConcealFromNonViewer", r -> true, mutate))
                        .when(manageGate).requireMemberOrConcealFromNonViewer(any(), any(), any());
            }
            case GATE_ADMIN -> {
            // CMP-260905-1630: 未公開では秘匿ゲート（concealHiddenFromNonViewer）が権限の判定を終え、後段（package-private の
            // prior 付き版）はその結果を使うだけなので、秘匿ゲートが判定したとき（UNCHECKED 以外）だけその直後に削除する。
            // 公開済みでは秘匿ゲートは判定せず UNCHECKED を返すので削除せず、実際の判定点の直後に削除する。
                // 管理の判定点: 公開済みでは prior 付き版が 3 引数版へ委ねるので、3 引数版の直後。
                Mockito.doAnswer(afterDecision("requireManageOrConceal", r -> true, mutate))
                        .when(manageGate).requireManageOrConceal(any(), any(), any());
                Mockito.doAnswer(afterDecision("concealHiddenFromNonViewer",
                                ShiftTxFacadeRaceAndQueryIT::concealDecided, mutate))
                        .when(manageGate).concealHiddenFromNonViewer(any(), any(), any());
                // CMP-261224-1608: 交代の承認/却下・取消（申請者以外）は秘匿ゲートを通らず、閲覧できない人を不在へ畳む
                // 管理の判定点（公開状態に依らず 1 回で判定を終える）だけを通るので、その直後。
                Mockito.doAnswer(afterDecision("requireManageOrConcealFromNonViewer", r -> true, mutate))
                        .when(manageGate).requireManageOrConcealFromNonViewer(any(), any(), any());
            }
            case GATE_OWNER_OR_ADMIN -> Mockito.doAnswer(afterDecision("requireOwnerOrManageOrConceal", r -> true, mutate))
                    .when(manageGate).requireOwnerOrManageOrConceal(any(), any(), any(), any());
            case GATE_PERMITTED -> Mockito.doAnswer(afterDecision("requireMemberOrConceal", r -> true, mutate))
                    .when(manageGate).requireMemberOrConceal(any(), any(), any());
            case ACL_ADMIN_CHECK -> {
                Answer<Object> afterRealInFacade = inv -> {
                    Object result = inv.callRealMethod();
                    // Facade 以外の呼び出し元（フィルタ・フラグ判定など）が先に呼んでも反応しないよう、
                    // Facade の直下で呼ばれたときだけ親を消す。
                    if (Arrays.stream(Thread.currentThread().getStackTrace())
                            .anyMatch(e -> e.getClassName().endsWith("Facade"))) {
                        hookTrail.add(inv.getMethod().getName());
                        softDeleteSchedule();
                        hookTrail.add(MUTATED);
                    }
                    return result;
                };
                // 閲覧判定（isAdminOrAbove）と管理判定（hasAdminOrPermissionInScope）のどちらを先に通る経路でも割り込む。
                Mockito.doAnswer(afterRealInFacade).when(accessControlService).isAdminOrAbove(any(), any(), any());
                Mockito.doAnswer(afterRealInFacade).when(accessControlService)
                        .hasAdminOrPermissionInScope(any(), any(), any(), any());
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // K6 / AC-19: FOR UPDATE は認可の後（run・confirm・revoke。部外者は取らない・許可者は認可の後に取る）
    // ═════════════════════════════════════════════════════════════════════

    private enum LockedOp {
        RUN("実行", ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, 201),
        CONFIRM("確定", ShiftErrorCode.ASSIGNMENT_RUN_NOT_FOUND, 200),
        REVOKE("破棄", ShiftErrorCode.ASSIGNMENT_RUN_NOT_FOUND, 204);

        final String label;
        final ShiftErrorCode outsiderCode;
        final int adminStatus;

        LockedOp(String label, ShiftErrorCode outsiderCode, int adminStatus) {
            this.label = label;
            this.outsiderCode = outsiderCode;
            this.adminStatus = adminStatus;
        }
    }

    private MockHttpServletRequestBuilder lockedOpRequest(LockedOp op) {
        return switch (op) {
            case RUN -> postJson("/api/v1/shifts/schedules/" + scheduleId + "/auto-assign",
                    Map.of("strategy", "GREEDY_V1"));
            case CONFIRM -> postJson("/api/v1/shifts/schedules/" + scheduleId + "/auto-assign/confirm",
                    Map.of("runId", newRun(ShiftAssignmentRunStatus.CONFIRMED),
                            "assignmentIds", List.of(1L), "scheduleVersion", 0));
            case REVOKE -> delete("/api/v1/shifts/schedules/{id}/auto-assign", scheduleId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(String.valueOf(newRun(ShiftAssignmentRunStatus.SUCCEEDED)));
        };
    }

    @ParameterizedTest(name = "K6: 自動割当の{0}")
    @EnumSource(LockedOp.class)
    @DisplayName("K6: 別 tx が親スケジュール行を FOR UPDATE していても、部外者は待たずに 404（ロックを取りに行かない）")
    void 部外者は親行ロックを待たずに404(LockedOp op) throws Exception {
        MockHttpServletRequestBuilder request = lockedOpRequest(op);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdScheduleLock(locked, release);
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            // assertTimeoutPreemptively は別スレッドで実行するため、認証はラムダの中で張る。
            // 部外者が FOR UPDATE を取りに行けば、ここで保持中の行ロックに塞がれて 8 秒以内に返らない。
            MvcResult result = assertTimeoutPreemptively(Duration.ofSeconds(8), () -> {
                setAuth(outsiderId);
                return mockMvc.perform(request).andReturn();
            });
            assertNotFound(result, op.outsiderCode);
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest(name = "K6: 自動割当の{0}")
    @EnumSource(LockedOp.class)
    @DisplayName("K6: 許可された管理者は認可の後に FOR UPDATE へ進む（FOR UPDATE の中で塞がれていることを確認し、解放後に完了する）")
    void 管理者は認可の後に親行ロックを取りに行く(LockedOp op) throws Exception {
        MockHttpServletRequestBuilder request = lockedOpRequest(op);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = holdScheduleLock(locked, release);
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            AtomicReference<Thread> requestThread = new AtomicReference<>();
            CompletableFuture<Integer> response = CompletableFuture.supplyAsync(() -> {
                requestThread.set(Thread.currentThread());
                try {
                    setAuth(adminId);
                    return mockMvc.perform(request).andReturn().getResponse().getStatus();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }, executor);
            // 固定の待機ではなく、「要求スレッドが findByIdForUpdate の中（= 行ロック待ち）にいる」まで条件待ちする。
            // 部外者の拒否経路はこのメソッドに入らないので、ここに到達した = 認可を通過した後に FOR UPDATE へ進んだ証拠。
            // （information_schema.innodb_trx は PROCESS 権限が要り、テスト用ユーザーでは読めないため使わない）
            Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(Duration.ofMillis(20))
                    .until(() -> response.isDone() || isInsideFindByIdForUpdate(requestThread.get()));
            assertThat(response.isDone()).as("ロック保持中に管理者の要求が完了してはならない").isFalse();
            assertThat(isInsideFindByIdForUpdate(requestThread.get())).isTrue();
            release.countDown();
            assertThat(response.get(30, TimeUnit.SECONDS)).isEqualTo(op.adminStatus);
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        }
    }

    /** スレッドが今 {@code findByIdForUpdate}（親行の FOR UPDATE）の呼び出しの中にいるか。 */
    private static boolean isInsideFindByIdForUpdate(Thread thread) {
        return thread != null && Arrays.stream(thread.getStackTrace())
                .anyMatch(e -> "findByIdForUpdate".equals(e.getMethodName()));
    }

    private CompletableFuture<Void> holdScheduleLock(CountDownLatch locked, CountDownLatch release) {
        return CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            scheduleRepository.findByIdForUpdate(scheduleId).orElseThrow();
            locked.countDown();
            try {
                release.await(40, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }), executor);
    }

    // ═════════════════════════════════════════════════════════════════════
    // K7（CMP-260903-0701 Codex P2）: 未公開の秘匿判定で NON_VIEWER（判定時点の SUPPORTER）になった後、
    // 所属を読み直すまでに SUPPORTER → MEMBER の昇格が commit されても、業務処理へ進まない
    // ═════════════════════════════════════════════════════════════════════

    /** 秘匿判定の直後に昇格させる経路。いずれも在籍の判定点（requireMemberOrConceal）で所属を読み直していた。 */
    private enum PromotedAfterConcealOp {
        SWAP_ACCEPT("交代申請の承諾"),
        SWAP_CREATE("交代申請の作成"),
        CHANGE_CREATE("変更依頼の作成");

        final String label;

        PromotedAfterConcealOp(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private MockHttpServletRequestBuilder promotedAfterConcealRequest(PromotedAfterConcealOp op) {
        return switch (op) {
            case SWAP_ACCEPT -> post("/api/v1/shifts/swap-requests/{id}/accept", newSwap());
            case SWAP_CREATE -> postJson("/api/v1/shifts/swap-requests",
                    Map.of("slotId", slotId, "openCall", true, "reason", "競合テスト"));
            case CHANGE_CREATE -> postJson("/api/v1/shifts/change-requests",
                    Map.of("scheduleId", scheduleId, "requestType", "INDIVIDUAL_SWAP", "reason", "競合テスト"));
        };
    }

    @ParameterizedTest(name = "K7: {0}")
    @EnumSource(PromotedAfterConcealOp.class)
    @DisplayName("K7: 未公開で秘匿判定が SUPPORTER（NON_VIEWER）と判定した直後に MEMBER へ昇格しても、判定時点の拒否（作成は 403・交代の承諾は不在と同じ 404）で止まり DB は変わらない")
    void 秘匿判定の後に昇格しても業務処理へ進まない(PromotedAfterConcealOp op) throws Exception {
        // setUp のシフト表は DRAFT（未公開）。SUPPORTER は秘匿ゲートで NON_VIEWER（後段の 403 に任せる）になる。
        tx.executeWithoutResult(s -> {
            supporterId = insertUser("w2f-supporter-" + suffix + "@example.com");
            MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        });
        MockHttpServletRequestBuilder request = promotedAfterConcealRequest(op);
        String before = snapshot();
        Mockito.doAnswer(afterDecision("concealHiddenFromNonViewer",
                        r -> r == ShiftManageAccessGate.ViewAccess.NON_VIEWER, this::promoteSupporterToMember))
                .when(manageGate).concealHiddenFromNonViewer(any(), any(), any());
        // CMP-261224-1608: 交代の承諾（申請者以外）は、閲覧できない人を不在へ畳む秘匿ゲートで判定する。
        Mockito.doAnswer(afterDecision("concealHiddenAsAbsentFromNonViewer",
                        r -> r == ShiftManageAccessGate.ViewAccess.NON_VIEWER, this::promoteSupporterToMember))
                .when(manageGate).concealHiddenAsAbsentFromNonViewer(any(), any());

        setAuth(supporterId);
        MvcResult result = mockMvc.perform(request).andReturn();

        // フックが実際に走った（判定の直後に昇格が commit された）ことを先に確かめる。走っていなければ拒否の根拠が崩れる。
        assertMutatedOnlyAfterDecision();
        assertThat(activeRoleKind(supporterId)).as("フックで MEMBER へ昇格していること").isEqualTo(RoleKind.MEMBER.name());
        String content = result.getResponse().getContentAsString();
        // CMP-261224-1608（マスター裁定 2026-12-29 Q3 是）: 交代の承諾は、閲覧できない SUPPORTER を不在の依頼と同じ
        // 404 SHIFT_005 で拒否する（承諾の成功条件は変えない）。作成・変更依頼の作成は従来どおり判定時点の 403。
        // どちらも、判定の後の昇格で再判定を通って業務処理へ進まないことは同じ。
        boolean concealedAsAbsent = op == PromotedAfterConcealOp.SWAP_ACCEPT;
        assertThat(result.getResponse().getStatus()).as(content).isEqualTo(concealedAsAbsent ? 404 : 403);
        assertThat((String) JsonPath.read(content, "$.error.code")).isEqualTo(concealedAsAbsent
                ? ShiftErrorCode.SWAP_REQUEST_NOT_FOUND.getCode() : CommonErrorCode.COMMON_002.getCode());
        assertThat(snapshot()).as("拒否後も swap / change / 枠の行は version・更新時刻まで不変").isEqualTo(before);
    }

    /**
     * 判定の直後に SUPPORTER → MEMBER の昇格を別 tx で commit する。本番の付け替え（{@code RoleService#changeRole} →
     * {@code MembershipService#endForRoleKindChange} ＋ join）と同じく、旧在籍を TRANSFER で終えて MEMBER の在籍を作る。
     */
    private void promoteSupporterToMember() {
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        requiresNew.executeWithoutResult(s -> {
            // 旧在籍の joined_at を過去へずらす: SUPPORTER の在籍は同じ秒に作られていることがあり、MEMBER の在籍と
            // 同じ (user, scope, joined_at) になると本番の一意索引 uq_memberships_history に反する（CMP-261226-2306）。
            em.createNativeQuery("UPDATE memberships SET joined_at = joined_at - INTERVAL 1 MINUTE, left_at = NOW(), "
                            + "leave_reason = 'TRANSFER' "
                            + "WHERE user_id = :uid AND scope_type = 'TEAM' AND scope_id = :tid AND left_at IS NULL")
                    .setParameter("uid", supporterId).setParameter("tid", teamId).executeUpdate();
            MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        });
    }

    // ═════════════════════════════════════════════════════════════════════
    // K8（CMP-261224-1608 Codex P1）: 公開済みの依頼の承諾で、在籍の無い人の在籍判定の途中に SUPPORTER の加入が
    // commit されても、判定時点の事実（在籍なし → 不在と同一の 404）で止まり、承諾（業務処理）へ進まない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("K8: 公開済みの依頼を在籍の無い人が承諾する途中で SUPPORTER として加入しても、在籍と SUPPORTER の判定は同じ読み取りで行い、不在と同じ 404 SHIFT_005 で止まり DB は変わらない")
    void 承諾の在籍判定の途中でSUPPORTERとして加入しても承諾できない() throws Exception {
        updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
        Long swapId = newSwap();
        String before = snapshot();
        // 判定点の最初の在籍の読み取り（是正前は SUPPORTER の判定、是正後は在籍の種別の一括読み取り）の直後に、
        // 在籍の無い outsider を SUPPORTER として加入させる（別 tx で commit）。1 回だけ。
        java.util.concurrent.atomic.AtomicBoolean joined = new java.util.concurrent.atomic.AtomicBoolean();
        Answer<Object> joinAfterFirstRead = inv -> {
            Object result = inv.callRealMethod();
            if (outsiderId.equals(inv.getArgument(0)) && joined.compareAndSet(false, true)) {
                hookTrail.add(inv.getMethod().getName());
                joinOutsiderAsSupporter();
                hookTrail.add(MUTATED);
            }
            return result;
        };
        Mockito.doAnswer(joinAfterFirstRead).when(accessControlService).isSupporter(any(), any(), any());
        Mockito.doAnswer(joinAfterFirstRead).when(accessControlService)
                .findActiveMembershipRoleKinds(any(), any(), any());

        setAuth(outsiderId);
        MvcResult result = mockMvc.perform(post("/api/v1/shifts/swap-requests/{id}/accept", swapId)).andReturn();

        assertMutatedOnlyAfterDecision();
        assertThat(activeRoleKind(outsiderId)).as("フックで SUPPORTER として加入していること")
                .isEqualTo(RoleKind.SUPPORTER.name());
        String content = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as(content).isEqualTo(404);
        assertThat((String) JsonPath.read(content, "$.error.code"))
                .isEqualTo(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND.getCode());
        assertThat(snapshot()).as("拒否後も swap / 枠の行は version・更新時刻まで不変").isEqualTo(before);
    }

    /** 在籍の無い outsider を SUPPORTER として加入させる（別 tx で commit）。 */
    private void joinOutsiderAsSupporter() {
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        requiresNew.executeWithoutResult(s ->
                MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER));
    }

    private String activeRoleKind(Long userId) {
        return tx.execute(s -> (String) em.createNativeQuery("SELECT role_kind FROM memberships "
                        + "WHERE user_id = :uid AND scope_type = 'TEAM' AND scope_id = :tid AND left_at IS NULL")
                .setParameter("uid", userId).setParameter("tid", teamId).getSingleResult());
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-18: クエリ回数（認可 / scope 解決 / tx 本体を分けて数える）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-18: 交代承諾（許可経路）— 認可のクエリ数は不変、scope 解決は 3 本、自ドメインの読み直しがちょうど 1 巡増える")
    void 交代承諾_許可経路のクエリ回数() {
        // CMP-260903-0701: 未公開（setUp の DRAFT）の枠の依頼は、閲覧権限の無い一般メンバーには不在と同じ 404 になる。
        // 本テストは公開側の許可経路の本数を見るので、公開側の COLLECTING に上げて測る（未公開は AC-18d）。
        updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
        Long swap1 = tx.execute(s -> swapRepository.save(buildSwap(memberId)).getId());
        Long swap2 = tx.execute(s -> swapRepository.save(buildSwap(memberId)).getId());
        Long swap3 = tx.execute(s -> swapRepository.save(buildSwap(memberId)).getId());
        // JIT・キャッシュの初回コストを測定から外す（同種の呼び出しを 1 回流しておく）
        manageGate.requireMemberOrConcealFromNonViewer(member2Id, teamId, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);

        long gateQueries = countStatements(() ->
                manageGate.requireMemberOrConcealFromNonViewer(member2Id, teamId, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
        long scopeQueries = countStatements(() -> swapService.resolveSwapScope(swap1));
        long bodyQueries = countStatements(() -> swapService.acceptSwapRequest(swap2, member2Id));
        long facadeQueries = countStatements(() -> swapFacade.acceptSwapRequest(swap3, member2Id));
        System.out.printf("[AC-18] gate=%d scope=%d body=%d facade=%d%n",
                gateQueries, scopeQueries, bodyQueries, facadeQueries);

        // 認可（Gate）のクエリは Gate 単体で測った本数がそのまま Facade 全体に含まれる（下の合計の等式）。
        // Facade が認可のクエリを増やしていないことは、この等式で固定する。CMP-261224-1608: 申請者以外の承諾の在籍の判定点は
        // requireMemberOrConcealFromNonViewer（在籍と SUPPORTER を同じ読み取りで判定。是正前の在籍 → SUPPORTER の 3 本より少ない）。
        // scope 解決: swap → slot → schedule の 3 本（是正前の解決経路と同じ）。
        assertThat(scopeQueries).as("scope 解決のクエリ数").isEqualTo(3L);
        // tx 本体: 読み直し（scope 解決と同じ 3 本）＋ UPDATE 1 本。是正前は読み直しが無かったので、増えたのは scope と同数の 1 巡。
        assertThat(bodyQueries).as("tx 本体のクエリ数").isEqualTo(scopeQueries + 1);
        // 合計 = scope 解決 + 認可 + tx 本体（Facade が余計なクエリを足していない）。
        assertThat(facadeQueries).as("Facade 全体").isEqualTo(scopeQueries + gateQueries + bodyQueries);
    }

    @Test
    @DisplayName("AC-18（CMP-261223-1753）: 指名された人の承諾（S1 の許可経路）も、全体募集の許可経路と同じ本数（scope 3 本・tx 本体は読み直し＋UPDATE）で、指名確認がクエリを足さない")
    void 交代承諾_指名された人の許可経路のクエリ回数() {
        updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
        Long swap1 = tx.execute(s -> swapRepository.save(buildSpecificSwap(memberId, member2Id)).getId());
        Long swap2 = tx.execute(s -> swapRepository.save(buildSpecificSwap(memberId, member2Id)).getId());
        Long swap3 = tx.execute(s -> swapRepository.save(buildSpecificSwap(memberId, member2Id)).getId());
        manageGate.requireMemberOrConcealFromNonViewer(member2Id, teamId, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);

        long gateQueries = countStatements(() ->
                manageGate.requireMemberOrConcealFromNonViewer(member2Id, teamId, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
        long scopeQueries = countStatements(() -> swapService.resolveSwapScope(swap1));
        long bodyQueries = countStatements(() -> swapService.acceptSwapRequest(swap2, member2Id));
        long facadeQueries = countStatements(() -> swapFacade.acceptSwapRequest(swap3, member2Id));
        System.out.printf("[AC-18 S1] gate=%d scope=%d body=%d facade=%d%n",
                gateQueries, scopeQueries, bodyQueries, facadeQueries);

        assertThat(scopeQueries).as("scope 解決のクエリ数").isEqualTo(3L);
        assertThat(bodyQueries).as("tx 本体のクエリ数").isEqualTo(scopeQueries + 1);
        assertThat(facadeQueries).as("Facade 全体").isEqualTo(scopeQueries + gateQueries + bodyQueries);
    }

    @Test
    @DisplayName("AC-18（CMP-261223-1753）: 指名外の一般メンバーの承諾（公開側）は、scope 解決＋在籍の判定＋閲覧権限の判定だけで 404。tx 本体（読み直し・UPDATE）へ入らず依頼は不変")
    void 交代承諾_指名外の一般メンバーの拒否経路のクエリ回数() {
        updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
        Long warmUp = tx.execute(s -> swapRepository.save(buildSpecificSwap(memberId, adminId)).getId());
        Long target = tx.execute(s -> swapRepository.save(buildSpecificSwap(memberId, adminId)).getId());
        acceptExpecting(warmUp, member2Id, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);

        long scopeQueries = countStatements(() -> swapService.resolveSwapScope(target));
        long gateQueries = countStatements(() ->
                manageGate.requireMemberOrConcealFromNonViewer(member2Id, teamId, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
        long viewQueries = countStatements(() -> manageGate.canView(member2Id, teamId));
        long facadeQueries = countStatements(() ->
                acceptExpecting(target, member2Id, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
        System.out.printf("[AC-18 指名外MEMBER] scope=%d gate=%d view=%d facade=%d%n",
                scopeQueries, gateQueries, viewQueries, facadeQueries);

        assertThat(facadeQueries).as("Facade 全体 = scope + 在籍 + 閲覧権限（tx 本体 0 本）")
                .isEqualTo(scopeQueries + gateQueries + viewQueries);
        assertUntouchedPending(target);
    }

    @Test
    @DisplayName("AC-18（CMP-261223-1753）: 未公開の依頼を指名外の ADMIN が承諾すると 403。秘匿ゲートで評価した閲覧権限を使い canView を 2 回評価しない（scope＋秘匿ゲート＋SUPPORTER 判定だけ）。tx 本体へ入らない")
    void 交代承諾_未公開で指名外の管理者の拒否経路のクエリ回数() {
        // setUp のシフト表は DRAFT（未公開）。
        Long warmUp = tx.execute(s -> swapRepository.save(buildSpecificSwap(memberId, member2Id)).getId());
        Long target = tx.execute(s -> swapRepository.save(buildSpecificSwap(memberId, member2Id)).getId());
        acceptExpecting(warmUp, adminId, CommonErrorCode.COMMON_002);

        ShiftSwapService.SwapScope scope = swapService.resolveSwapScope(target);
        long scopeQueries = countStatements(() -> swapService.resolveSwapScope(target));
        long concealQueries = countStatements(() -> manageGate.concealHiddenFromNonViewer(
                adminId, scope.schedule(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
        long supporterQueries = countStatements(() -> accessControlService.isSupporter(adminId, teamId, "TEAM"));
        long facadeQueries = countStatements(() -> acceptExpecting(target, adminId, CommonErrorCode.COMMON_002));
        System.out.printf("[AC-18 未公開指名外ADMIN] scope=%d conceal=%d supporter=%d facade=%d%n",
                scopeQueries, concealQueries, supporterQueries, facadeQueries);

        assertThat(facadeQueries).as("Facade 全体 = scope + 秘匿ゲート + SUPPORTER 判定（canView の再評価・tx 本体なし）")
                .isEqualTo(scopeQueries + concealQueries + supporterQueries);
        assertUntouchedPending(target);
    }

    private void acceptExpecting(Long swapId, Long userId, com.mannschaft.app.common.ErrorCode expected) {
        assertThatThrownBy(() -> swapFacade.acceptSwapRequest(swapId, userId))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(expected));
    }

    private void assertUntouchedPending(Long swapId) {
        tx.executeWithoutResult(s -> {
            ShiftSwapRequestEntity after = swapRepository.findById(swapId).orElseThrow();
            assertThat(after.getStatus()).isEqualTo(SwapRequestStatus.PENDING);
            assertThat(after.getAccepterId()).isNull();
            assertThat(after.getVersion()).isEqualTo(0L);
        });
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-18b（CMP-260905-1630）: 参照系の未公開秘匿のクエリ回数
    // ═════════════════════════════════════════════════════════════════════

    /** 秘匿を足した参照系 4 GET と変更依頼の一覧・作成。{@code run} は (操作者) → Facade 呼び出し。 */
    private enum ConcealedRead {
        REQUEST_LIST, REQUEST_SUMMARY, ASSIGNMENT_RUNS, STATUS_IMPACT, CHANGE_REQUEST_LIST, CHANGE_REQUEST_CREATE
    }

    private void callFacade(ConcealedRead ep, Long userId) {
        switch (ep) {
            case REQUEST_LIST -> requestFacade.listRequests(scheduleId, userId);
            case REQUEST_SUMMARY -> requestFacade.getRequestSummary(scheduleId, userId);
            case ASSIGNMENT_RUNS -> autoAssignFacade.getAssignmentRuns(scheduleId, userId);
            // ARCHIVE は PUBLISHED にだけ許すので、DRAFT・COLLECTING とも認可の後は同じ 409（本体のクエリ無し）で揃う。
            case STATUS_IMPACT -> scheduleFacade.getStatusImpact(scheduleId, "ARCHIVE", userId);
            case CHANGE_REQUEST_LIST -> changeRequestFacade.list(scheduleId, userId);
            case CHANGE_REQUEST_CREATE -> changeRequestFacade.create(new CreateChangeRequestRequest(
                    scheduleId, null, ChangeRequestType.INDIVIDUAL_SWAP, "クエリ回数"), userId);
        }
    }

    /** Facade 1 回分の SQL 本数。業務例外（403/404/409）で終わる経路も数える。 */
    private long countFacadeStatements(ConcealedRead ep, Long userId) {
        // 保存後の非同期通知など、別スレッドの SQL は Facade 自体の本数に含めない。
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            try {
                callFacade(ep, userId);
            } catch (BusinessException expected) {
                // 拒否・状態不一致の経路も本数を固定する対象（例外の種類は他の IT が固定する）
            }
            return capture.totalCount();
        }
    }

    /**
     * 期待本数（Facade を呼び出すスレッドで発行する SQL 数）。[ADMIN×未公開, ADMIN×公開, 一般メンバー×未公開]。
     *
     * <ul>
     *   <li>scope の解決は各 EP で 1 回（M2）。</li>
     *   <li>閲覧扱いの EP（希望一覧・サマリー・変更依頼一覧）: 秘匿ゲートが評価した閲覧権限（{@code ViewAccess}）を
     *       後段の {@code requireViewOrConceal} / {@code canView} へ渡すので canView を 2 回評価せず、ADMIN の本数は
     *       未公開と公開で同じ（秘匿で 1 本も増えない）。</li>
     *   <li>管理扱いの EP（自動割当履歴・影響件数）: 秘匿の基準は canManage ではなく canView（M3）なので、未公開では
     *       canView 固有の「在籍する管理者以上か」（{@code isActiveAdminOrAbove}）の 5 本が足される。canManage は
     *       秘匿ゲートの評価結果を後段の {@code requireManageOrConceal} へ渡して再評価しない。</li>
     *   <li>変更依頼の作成: 未公開は秘匿ゲートの閲覧判定のあと本体が 409（INSERT しない）、公開は秘匿ゲートを通らず
     *       INSERT するため本体の形が違う。秘匿ゲートの評価結果（ViewAccess）を在籍の判定へ渡すので、閲覧者の在籍を
     *       読み直さない（交代申請の作成と同じ。渡す前の実測は ADMIN×未公開 15 本、渡して 13 本。CMP-260903-0701 Codex P2）。</li>
     * </ul>
     */
    private static final Map<ConcealedRead, long[]> EXPECTED_STATEMENTS = Map.of(
            ConcealedRead.REQUEST_LIST, new long[]{13, 13, 6},
            ConcealedRead.REQUEST_SUMMARY, new long[]{16, 16, 6},
            ConcealedRead.ASSIGNMENT_RUNS, new long[]{13, 8, 6},
            ConcealedRead.STATUS_IMPACT, new long[]{11, 6, 6},
            ConcealedRead.CHANGE_REQUEST_LIST, new long[]{13, 13, 5},
            ConcealedRead.CHANGE_REQUEST_CREATE, new long[]{13, 7, 6});

    @ParameterizedTest(name = "AC-18b: {0}")
    @EnumSource(ConcealedRead.class)
    @DisplayName("AC-18b（CMP-260905-1630）: 未公開の秘匿を足した参照系・変更依頼の SQL 本数を固定し、閲覧扱いの EP は秘匿で本数が増えない（canView を 2 回評価しない）")
    void 参照系の未公開秘匿のクエリ回数(ConcealedRead ep) {
        // JIT・キャッシュの初回コストを測定から外す（同じ呼び出しを 1 回流しておく）
        countFacadeStatements(ep, adminId);
        countFacadeStatements(ep, memberId);

        long adminHidden = countFacadeStatements(ep, adminId);
        long memberHidden = countFacadeStatements(ep, memberId);
        updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
        countFacadeStatements(ep, adminId);
        long adminVisible = countFacadeStatements(ep, adminId);

        String breakdown = String.format("[AC-18b] %s adminHidden=%d adminVisible=%d memberHidden=%d",
                ep, adminHidden, adminVisible, memberHidden);
        long[] expected = EXPECTED_STATEMENTS.get(ep);
        assertThat(new long[]{adminHidden, adminVisible, memberHidden})
                .as("%s の SQL 本数 [ADMIN×未公開, ADMIN×公開, 一般メンバー×未公開]（実測 %s）", ep, breakdown)
                .containsExactly(expected);
        if (ep == ConcealedRead.REQUEST_LIST || ep == ConcealedRead.REQUEST_SUMMARY
                || ep == ConcealedRead.CHANGE_REQUEST_LIST) {
            assertThat(adminHidden).as("%s: 閲覧権限ありの経路は未公開の秘匿で SQL が増えない（実測 %s）", ep, breakdown)
                    .isEqualTo(adminVisible);
        }
    }

    @Test
    @DisplayName("AC-18c（CMP-260905-1630）: 変更依頼の取下げ（本人以外）は、公開側では在籍を読み直さず（追加の認可読取は未公開経路だけ）SHIFT_019、未公開では不在と同じ 404")
    void 変更依頼の取下げ_本人以外_追加の認可読取は未公開経路だけ() {
        Long visibleRequest = newChangeRequest();
        updateScheduleStatus(ShiftScheduleStatus.COLLECTING);
        // JIT・キャッシュの初回コストを測定から外す
        withdrawExpecting(visibleRequest, ShiftErrorCode.ACCESS_DENIED);

        Mockito.clearInvocations(manageGate);
        long visibleQueries = countCurrentThreadSql(() -> withdrawExpecting(visibleRequest, ShiftErrorCode.ACCESS_DENIED));
        Mockito.verify(manageGate, Mockito.never()).canAccessContent(any(), any());

        updateScheduleStatus(ShiftScheduleStatus.DRAFT);
        Mockito.clearInvocations(manageGate);
        long hiddenQueries = countCurrentThreadSql(() ->
                withdrawExpecting(visibleRequest, ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND));
        Mockito.verify(manageGate).canAccessContent(member2Id, teamId);
        String breakdown = String.format("[AC-18c] visible=%d hidden=%d", visibleQueries, hiddenQueries);
        // 公開側: 依頼の head・scope 解決・所属判定だけ（是正前は canAccessContent の在籍読み直しが足されていた）。
        assertThat(visibleQueries).as("公開側の SQL 本数（実測 %s）", breakdown).isEqualTo(4L);
        // 未公開: 上記＋在籍・閲覧権限の判定（秘匿ゲート）。
        assertThat(hiddenQueries).as("未公開の SQL 本数（実測 %s）", breakdown).isEqualTo(11L);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-18d（CMP-260903-0701）: 交代申請の作成の未公開秘匿のクエリ回数
    // ═════════════════════════════════════════════════════════════════════

    /** 交代申請の作成 1 回分の SQL（呼び出しスレッドで発行したもの）。業務例外で終わる経路も数える。 */
    private List<String> createSwapStatements(Long userId) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            try {
                swapFacade.createSwapRequest(createSwapRequestBody(), userId);
            } catch (BusinessException expected) {
                // 拒否・状態不一致の経路も本数を固定する対象（例外の種類は契約 IT が固定する）
            }
            return capture.capturedSqls();
        }
    }

    private CreateSwapRequestRequest createSwapRequestBody() {
        return new CreateSwapRequestRequest(slotId, "クエリ回数", true, null);
    }

    /** 枠の読み取り（ロックなし）の本数。scope の解決は Facade で 1 回、tx 本体で読み直し 1 回。 */
    private static long plainSlotReads(List<String> sqls) {
        return sqls.stream().map(sql -> sql.toLowerCase(java.util.Locale.ROOT))
                .filter(sql -> sql.contains("from shift_slots ") && !sql.contains(" for "))
                .count();
    }

    /** シフト表の読み取り（ロックなし）の本数。 */
    private static long plainScheduleReads(List<String> sqls) {
        return sqls.stream().map(sql -> sql.toLowerCase(java.util.Locale.ROOT))
                .filter(sql -> sql.contains("from shift_schedules ") && !sql.contains(" for "))
                .count();
    }

    @Test
    @DisplayName("AC-18d（CMP-260903-0701）: 交代申請の作成は scope の解決が 1 回のまま（2 回目の解決を足さない）、未公開×一般メンバーは tx 本体へ入らず、SQL 本数を固定する")
    void 交代申請の作成_未公開秘匿のクエリ回数() {
        // JIT・キャッシュの初回コストを測定から外す（同じ呼び出しを 1 回流しておく）
        createSwapStatements(adminId);
        createSwapStatements(memberId);

        List<String> adminHidden = createSwapStatements(adminId);
        List<String> memberHidden = createSwapStatements(memberId);
        publishSchedule();
        createSwapStatements(adminId);
        List<String> adminVisible = createSwapStatements(adminId);

        String breakdown = String.format("[AC-18d] adminHidden=%d adminVisible=%d memberHidden=%d",
                adminHidden.size(), adminVisible.size(), memberHidden.size());
        // 一般メンバー×未公開: scope の解決（枠・シフト表の 2 本）と秘匿ゲートの判定だけ。tx 本体（FOR UPDATE）へ入らない。
        assertThat(plainSlotReads(memberHidden)).as("一般メンバー×未公開の枠の読み取り（%s）", breakdown).isEqualTo(1L);
        assertThat(plainScheduleReads(memberHidden)).as("一般メンバー×未公開のシフト表の読み取り（%s）", breakdown)
                .isEqualTo(1L);
        assertThat(memberHidden).as("一般メンバー×未公開はロックを取らない（%s）", breakdown)
                .noneMatch(sql -> sql.toLowerCase(java.util.Locale.ROOT).contains(" for update"));
        // 閲覧者（ADMIN）: scope の解決 1 回（枠 1・シフト表 1）＋ tx 本体の読み直し（枠 1・シフト表は FOR UPDATE）。
        for (List<String> admin : List.of(adminHidden, adminVisible)) {
            assertThat(plainSlotReads(admin)).as("ADMIN の枠の読み取り（%s）", breakdown).isEqualTo(2L);
            assertThat(plainScheduleReads(admin)).as("ADMIN のシフト表の読み取り（%s）", breakdown).isEqualTo(1L);
        }
        assertThat(new long[]{adminHidden.size(), adminVisible.size(), memberHidden.size()})
                .as("交代申請の作成の SQL 本数 [ADMIN×未公開, ADMIN×公開, 一般メンバー×未公開]（実測 %s）", breakdown)
                .containsExactly(EXPECTED_SWAP_CREATE_STATEMENTS);
    }

    /**
     * 交代申請の作成の期待本数 [ADMIN×未公開, ADMIN×公開, 一般メンバー×未公開]。是正前の実測は [8, 8, 8]。
     * <ul>
     *   <li>ADMIN×公開: 秘匿ゲートは判定しない（UNCHECKED）ので是正前と同じ 8 本
     *       （scope の解決 2＋所属・SUPPORTER の判定 3＋tx 本体 3）。</li>
     *   <li>ADMIN×未公開: 上記＋秘匿ゲートの閲覧判定（canView と、その中の canManage）。秘匿ゲートの評価結果（ViewAccess）を
     *       所属判定へ渡し、閲覧者の在籍を読み直さない（渡す前の実測は 18 本、渡して 16 本）。</li>
     *   <li>一般メンバー×未公開: scope の解決 2＋秘匿ゲートの判定 5（変更依頼の作成の一般メンバー×未公開と同じ判定）。
     *       tx 本体へ入らない。</li>
     * </ul>
     */
    private static final long[] EXPECTED_SWAP_CREATE_STATEMENTS = {16, 8, 7};

    /** 呼び出しスレッドで発行した SQL 数（AC-18b と同じ数え方。別スレッドの非同期処理は含めない）。 */
    private long countCurrentThreadSql(Runnable action) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            action.run();
            return capture.totalCount();
        }
    }

    private void withdrawExpecting(Long changeRequestId, ShiftErrorCode expected) {
        assertThatThrownBy(() -> changeRequestFacade.withdraw(changeRequestId, member2Id))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(expected));
    }

    private long countStatements(Runnable action) {
        Statistics statistics = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        action.run();
        return statistics.getPrepareStatementCount();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertNotFound(MvcResult result, ShiftErrorCode expected) throws Exception {
        String content = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as(content).isEqualTo(404);
        assertThat((String) JsonPath.read(content, "$.error.code")).isEqualTo(expected.getCode());
        assertThat((String) JsonPath.read(content, "$.error.message")).isEqualTo(expected.getMessage());
    }

    /**
     * 親スケジュールを論理削除してコミットする。フックは Gate（{@code @Transactional(readOnly=true)}）の呼び出しの中で
     * 走るため、既存 tx に合流させず {@code REQUIRES_NEW} の別接続・別 tx で書く（合流すると readOnly の tx へ UPDATE
     * してしまい 500 になる）。
     */
    private void softDeleteSchedule() {
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        requiresNew.executeWithoutResult(s -> em.createNativeQuery(
                        "UPDATE shift_schedules SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", scheduleId).executeUpdate());
    }

    /** シフト表を公開済みにする（PUBLISHED は公開日時が必須。CHECK 制約 chk_shift_schedules_published_at）。 */
    private void publishSchedule() {
        tx.executeWithoutResult(s -> em.createNativeQuery(
                        "UPDATE shift_schedules SET status = 'PUBLISHED', published_at = NOW() WHERE id = :id")
                .setParameter("id", scheduleId).executeUpdate());
    }

    private void updateScheduleStatus(ShiftScheduleStatus status) {
        tx.executeWithoutResult(s -> em.createNativeQuery(
                        "UPDATE shift_schedules SET status = :status WHERE id = :id")
                .setParameter("status", status.name())
                .setParameter("id", scheduleId).executeUpdate());
    }

    private boolean scheduleIsSoftDeleted() {
        return tx.execute(s -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM shift_schedules WHERE id = :id AND deleted_at IS NOT NULL")
                .setParameter("id", scheduleId).getSingleResult()).longValue() == 1L);
    }

    /**
     * 親（スケジュール）の配下の行を、全列（version・更新時刻を含む）そのまま文字列にして連結する。
     * 論理削除したスケジュール行自身は含めない。拒否・不在で 1 列でも変われば差が出る。
     */
    private String snapshot() {
        return tx.execute(s -> Stream.of(
                        "SELECT * FROM shift_swap_requests WHERE slot_id IN "
                                + "(SELECT id FROM shift_slots WHERE schedule_id = :sid) ORDER BY id",
                        "SELECT * FROM shift_change_requests WHERE schedule_id = :sid ORDER BY id",
                        "SELECT * FROM shift_assignment_runs WHERE schedule_id = :sid ORDER BY id",
                        "SELECT * FROM shift_assignments WHERE run_id IN "
                                + "(SELECT id FROM shift_assignment_runs WHERE schedule_id = :sid) ORDER BY id",
                        "SELECT * FROM shift_slots WHERE schedule_id = :sid ORDER BY id")
                .map(sql -> {
                    @SuppressWarnings("unchecked")
                    List<Object> rows = em.createNativeQuery(sql).setParameter("sid", scheduleId).getResultList();
                    return rows.stream()
                            .map(r -> r instanceof Object[] cols ? Arrays.deepToString(cols) : String.valueOf(r))
                            .collect(Collectors.joining(",", "[", "]"));
                })
                .collect(Collectors.joining("\n")));
    }

    /** 申請者 memberId の PENDING な交代リクエストを 1 件コミットして ID を返す。 */
    private Long newSwap() {
        return tx.execute(s -> swapRepository.save(buildSwap(memberId)).getId());
    }

    /** 依頼者 memberId の変更依頼を 1 件コミットして ID を返す。 */
    private Long newChangeRequest() {
        return tx.execute(s -> changeRequestRepository.save(ShiftChangeRequestEntity.builder()
                .scheduleId(scheduleId)
                .requestType(ChangeRequestType.INDIVIDUAL_SWAP)
                .requestedBy(memberId)
                .reason("競合テスト")
                .build()).getId());
    }

    private Long newRun(ShiftAssignmentRunStatus status) {
        return tx.execute(s -> runRepository.save(ShiftAssignmentRunEntity.builder()
                .scheduleId(scheduleId)
                .strategy(AssignmentStrategyType.GREEDY_V1)
                .status(status)
                .triggeredBy(adminId)
                .slotsTotal(1)
                .slotsFilled(0)
                .build()).getId());
    }

    private MockHttpServletRequestBuilder postJson(String url, Object body) {
        return post(url).contentType(MediaType.APPLICATION_JSON).content(toJson(body));
    }

    private String toJson(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private ShiftSwapRequestEntity buildSwap(Long requesterId) {
        return ShiftSwapRequestEntity.builder()
                .slotId(slotId)
                .requesterId(requesterId)
                .status(SwapRequestStatus.PENDING)
                .reason("競合テスト用")
                .isOpenCall(true)
                .recipientMode("OPEN_CALL")
                .build();
    }

    /** {@code targetId} だけを指名した PENDING の交代依頼（CMP-261223-1753）。 */
    private ShiftSwapRequestEntity buildSpecificSwap(Long requesterId, Long targetId) {
        return ShiftSwapRequestEntity.builder()
                .slotId(slotId)
                .requesterId(requesterId)
                .status(SwapRequestStatus.PENDING)
                .reason("指名の試練")
                .isOpenCall(false)
                .recipientMode("SPECIFIC")
                .targetUserIds("[" + targetId + "]")
                .build();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'W2FACADE', 'テスト', 'W2FACADE テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
