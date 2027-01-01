package com.mannschaft.app.reservation;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.ScopeLifecycleRaceProbe;
import com.mannschaft.app.reservation.controller.ReservationBusinessHourController;
import com.mannschaft.app.reservation.service.ReservationSlotGenerationService;
import com.mannschaft.app.team.service.TeamService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.TestTransaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import java.util.Locale;
import java.time.LocalDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.reservation.entity.EmergencyClosureConfirmationEntity;
import com.mannschaft.app.reservation.entity.EmergencyClosureEntity;
import com.mannschaft.app.reservation.entity.ReservationBlockedTimeEntity;
import com.mannschaft.app.reservation.entity.ReservationEntity;
import com.mannschaft.app.reservation.entity.ReservationLineEntity;
import com.mannschaft.app.reservation.entity.ReservationMenuEntity;
import com.mannschaft.app.reservation.entity.ReservationMenuLineEntity;
import com.mannschaft.app.reservation.entity.ReservationNotificationRecipientEntity;
import com.mannschaft.app.reservation.entity.ReservationRecurringBlockedTimeEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import com.mannschaft.app.reservation.entity.ReservationTeamSettingEntity;
import com.mannschaft.app.reservation.repository.EmergencyClosureConfirmationRepository;
import com.mannschaft.app.reservation.repository.EmergencyClosureRepository;
import com.mannschaft.app.reservation.repository.ReservationBlockedTimeRepository;
import com.mannschaft.app.reservation.repository.ReservationLineRepository;
import com.mannschaft.app.reservation.repository.ReservationMenuRepository;
import com.mannschaft.app.reservation.repository.ReservationNotificationRecipientRepository;
import com.mannschaft.app.reservation.repository.ReservationRecurringBlockedTimeRepository;
import com.mannschaft.app.reservation.repository.ReservationRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotTemplateRepository;
import com.mannschaft.app.reservation.repository.ReservationTeamSettingRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261225-0240 試練: 予約管理を ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN だけに絞る（実 HTTP・実 MySQL）。
 *
 * <p>マスター裁定 2026-12-25（陣立て書 CMP-261225-0240）: 予約管理ができる副管理者は、予約の管理権限
 * {@code MANAGE_RESERVATIONS} を持つ人だけ。権限を持つ副管理者は ADMIN とまったく同じ操作ができる（Q2）。
 * 在籍を失ってロールだけ残った ADMIN は管理者として扱わない（Q3）。型は parking の
 * {@code AbstractParkingVisitorReservationOperationContractIT}。範囲外機能のため {@code FEATURE_EXTENDED_SCOPE_ENABLED} を開ける。</p>
 *
 * <ul>
 *   <li>AC-1: 管理 API 49 本は ADMIN と権限ありの在籍中 DEPUTY_ADMIN なら 2xx で、DB に反映される。</li>
 *   <li>AC-2: 権限のない DEPUTY・MEMBER・他チームの ADMIN・所属していない SYSTEM_ADMIN・権限はあるが脱退した DEPUTY・
 *       他チームの権限グループで権限を持つ DEPUTY（と、ロールだけ残った ADMIN。Q3）には 403 COMMON_002 で、DB は変わらない。</li>
 *   <li>AC-3: 権限のない人には、存在する ID と存在しない ID でステータスも本文も同じ。</li>
 *   <li>AC-4: 権限のある人が存在しない ID・他チームの ID を指定したら各ドメインの 404（両者は同じ応答）。</li>
 *   <li>AC-5: 他人の予約詳細は権限のない DEPUTY に 403 RESERVATION_021。他人のグループの GET とキャンセルは 404 RESERVATION_040。</li>
 *   <li>AC-6: 無効メニュー・管理者レンズの新規予約数は canManage が真の人にだけ見せる。</li>
 *   <li>AC-8: 本人・会員の操作は、どのロールでも結果が変わらない。</li>
 *   <li>AC-9: 権限のない DEPUTY が呼び方の項目だけを PATCH すると 200、それ以外の項目を 1 つでも含めると 403 COMMON_002。</li>
 * </ul>
 */
@Isolated
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-0240 予約管理の MANAGE_RESERVATIONS 認可契約（試練）")
class ReservationManagePermissionContractIT extends AbstractMySqlIntegrationTest {

    @Autowired private PlatformTransactionManager lifecycleTransactionManager;
    @Autowired private TeamService lifecycleTeamService;
    @Autowired private ReservationBusinessHourController lifecycleBusinessHourController;
    @Autowired private ReservationSlotGenerationService lifecycleSlotGenerationService;

    private enum MenuMutation {
        CREATE("insert into reservation_menus", 201, "変更後:0:1"),
        UPDATE("update reservation_menus", 200, "変更後:0:0"),
        DELETE("update reservation_menus", 200, "変更前:1:1");

        private final String dml;
        private final int status;
        private final String persistedMenu;

        MenuMutation(String dml, int status, String persistedMenu) {
            this.dml = dml;
            this.status = status;
            this.persistedMenu = persistedMenu;
        }
    }

    @ParameterizedTest
    @EnumSource(MenuMutation.class)
    @DisplayName("CMP-261004-1821 予約メニューの認可後に親削除がcommitしたら403でメニューと提供可否行は不変")
    void scopeLifecycle_メニューの削除先行を拒否する(MenuMutation mutation) throws Exception {
        BlockLifecycleFixture fixture = committedBlockFixture();
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            Long lineId = seedMenuLine(fixture);
            UUID menuId = seedLifecycleMenu(fixture, mutation, lineId);
            List<String> before = lifecycleMenuSnapshot(fixture);
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith(mutation.dml)
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(lifecycleTransactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status ->
                            lifecycleTeamService.deleteTeam(fixture.team(), fixture.actor()));
                }
            })) {
                result = changeLifecycleMenu(fixture, mutation, menuId, "変更後", lineId);
            }
            assertThat(deleted).as("既存管理認可を通過した書込SQL直前に親削除をcommitした").isTrue();
            assertForbidden(result, "削除済みチームへの予約メニュー操作");
            assertThat(lifecycleMenuSnapshot(fixture)).isEqualTo(before);
            assertLifecycleParentDeleted(fixture);
        } finally {
            cleanBlockFixture(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(MenuMutation.class)
    @DisplayName("CMP-261004-1821 予約メニュー保存先行では実削除接続が共通行をcommitまで待つ")
    void scopeLifecycle_メニューの保存先行では親削除を待たせる(MenuMutation mutation) throws Exception {
        BlockLifecycleFixture fixture = committedBlockFixture();
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long lineId = seedMenuLine(fixture);
            UUID menuId = seedLifecycleMenu(fixture, mutation, lineId);
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor,
                    lifecycleTransactionManager, em,
                    sql -> sql.stripLeading().startsWith(mutation.dml),
                    () -> changeLifecycleMenu(fixture, mutation, menuId, "変更後", lineId),
                    () -> lifecycleTeamService.deleteTeam(fixture.team(), fixture.actor()));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(mutation.status);
            assertThat(lifecycleMenuSnapshot(fixture)).containsExactly(mutation.persistedMenu);
            assertLifecycleParentDeleted(fixture);
        } finally {
            cleanBlockFixture(fixture);
        }
    }

    private Long seedMenuLine(BlockLifecycleFixture fixture) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> lineRepository.saveAndFlush(
                ReservationLineEntity.builder().teamId(fixture.team()).name("競合試験ライン").build()).getId());
    }

    private UUID seedLifecycleMenu(BlockLifecycleFixture fixture, MenuMutation mutation, Long lineId) {
        if (mutation == MenuMutation.CREATE) {
            return null;
        }
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> {
            ReservationMenuEntity menu = menuRepository.saveAndFlush(ReservationMenuEntity.builder()
                    .teamId(fixture.team()).name("変更前").durationMinutes(60).displayOrder(1)
                    .createdBy(fixture.actor()).build());
            em.persist(ReservationMenuLineEntity.builder().menuId(menu.getId()).lineId(lineId).build());
            return menu.getId();
        });
    }

    private MvcResult changeLifecycleMenu(BlockLifecycleFixture fixture, MenuMutation mutation, UUID menuId,
                                          String name, Long lineId) {
        String path = "/api/v1/teams/" + fixture.team() + "/reservation-menus";
        MockHttpServletRequestBuilder request = switch (mutation) {
            case CREATE -> json(post(path), "{\"name\":\"" + name
                    + "\",\"durationMinutes\":60,\"lineIds\":[" + lineId + "]}");
            case UPDATE -> json(patch(path + "/" + menuId), "{\"name\":\"" + name + "\",\"lineIds\":[]}");
            case DELETE -> delete(path + "/" + menuId);
        };
        try {
            return mockMvc.perform(request.with(authentication(new UsernamePasswordAuthenticationToken(
                            fixture.actor().toString(), null, List.of())))).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPの予約メニュー操作に失敗", failure);
        }
    }

    private List<String> lifecycleMenuSnapshot(BlockLifecycleFixture fixture) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> {
            List<?> rows = em.createNativeQuery("""
                    SELECT CONCAT(m.name, ':', IF(m.deleted_at IS NULL, 0, 1), ':',
                                  (SELECT COUNT(*) FROM reservation_menu_lines l WHERE l.menu_id = m.id))
                    FROM reservation_menus m WHERE m.team_id=:id
                    """).setParameter("id", fixture.team()).getResultList();
            return rows.stream().map(String.class::cast).toList();
        });
    }

    private enum BlockMutation {
        CREATE("insert into reservation_blocked_times", 201),
        UPDATE("update reservation_blocked_times", 200),
        DELETE("delete from reservation_blocked_times", 204);

        private final String dml;
        private final int status;

        BlockMutation(String dml, int status) {
            this.dml = dml;
            this.status = status;
        }
    }

    @ParameterizedTest
    @EnumSource(BlockMutation.class)
    @DisplayName("CMP-261004-1821 ブロック時間の認可後に親削除がcommitしたら403でDB不変")
    void scopeLifecycle_ブロック時間の削除先行を拒否する(BlockMutation mutation) throws Exception {
        BlockLifecycleFixture fixture = committedBlockFixture();
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            Long blockId = seedLifecycleBlock(fixture, mutation);
            String before = lifecycleBlockSnapshot(fixture);
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith(mutation.dml)
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(lifecycleTransactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> lifecycleTeamService.deleteTeam(fixture.team(), fixture.actor()));
                }
            })) {
                result = changeLifecycleBlock(fixture, mutation, blockId, "変更");
            }
            assertThat(deleted).as("管理認可を通過した実保存SQL前に親削除をcommitした").isTrue();
            assertForbidden(result, "削除済みチームへのブロック時間操作");
            assertThat(lifecycleBlockSnapshot(fixture)).isEqualTo(before);
            assertLifecycleParentDeleted(fixture);
        } finally {
            cleanBlockFixture(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(BlockMutation.class)
    @DisplayName("CMP-261004-1821 ブロック時間保存先行では実削除接続が共通行をcommitまで待つ")
    void scopeLifecycle_ブロック時間の保存先行では親削除を待たせる(BlockMutation mutation) throws Exception {
        BlockLifecycleFixture fixture = committedBlockFixture();
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long blockId = seedLifecycleBlock(fixture, mutation);
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor,
                    lifecycleTransactionManager, em,
                    sql -> sql.stripLeading().startsWith(mutation.dml),
                    () -> changeLifecycleBlock(fixture, mutation, blockId, "変更"),
                    () -> lifecycleTeamService.deleteTeam(fixture.team(), fixture.actor()));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(mutation.status);
            assertThat(lifecycleBlockReasons(fixture))
                    .isEqualTo(mutation == BlockMutation.DELETE ? List.of() : List.of("変更"));
            assertLifecycleParentDeleted(fixture);
        } finally {
            cleanBlockFixture(fixture);
        }
    }

    @org.junit.jupiter.api.Test
    @DisplayName("営業時間の認可後に親削除が先行した場合は保存を403で拒否する")
    void scopeLifecycleHours_親削除先行では営業時間を保存しない() throws Exception {
        BlockLifecycleFixture fixture = committedBlockFixture();
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("insert into reservation_business_hours")
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    deleteHoursParentInIndependentTx(fixture);
                }
            })) {
                result = saveLifecycleHours(fixture);
            }
            assertThat(deleted).isTrue();
            assertLifecycleParentDeleted(fixture);
            assertForbidden(result, "親削除後の営業時間一括保存");
            assertThat(lifecycleHoursCount(fixture)).isZero();
        } finally {
            cleanBlockFixture(fixture);
        }
    }

    @org.junit.jupiter.api.Test
    @DisplayName("営業時間保存先行時は実削除接続が営業時間のコミットを共通行で待つ")
    void scopeLifecycleHours_営業時間の保存先行では親削除を待たせる() throws Exception {
        BlockLifecycleFixture fixture = committedBlockFixture();
        try (var executor = Executors.newFixedThreadPool(2)) {
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor,
                    lifecycleTransactionManager, em,
                    sql -> sql.stripLeading().startsWith("insert into reservation_business_hours"),
                    () -> saveLifecycleHours(fixture), () -> lifecycleTeamService.deleteTeam(fixture.team(), fixture.actor()));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
            assertThat(lifecycleHoursCount(fixture)).isEqualTo(1L);
            assertLifecycleParentDeleted(fixture);
        } finally {
            cleanBlockFixture(fixture);
        }
    }

    @ParameterizedTest(name = "生成の事前確認後に削除={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("営業時間のコミット後・枠生成の前に親削除が入ると枠を作らず生成結果に失敗を返す")
    void scopeLifecycleHours_営業時間確定後の親削除では枠を生成しない(boolean afterPreflight) throws Exception {
        BlockLifecycleFixture fixture = committedBlockFixture();
        try {
            new TransactionTemplate(lifecycleTransactionManager).executeWithoutResult(status -> {
                Long lineId = lineRepository.save(ReservationLineEntity.builder()
                        .teamId(fixture.team()).name("競合試験ライン").build()).getId();
                templateRepository.save(ReservationSlotTemplateEntity.builder().teamId(fixture.team()).lineId(lineId)
                        .dayOfWeek(ReservationDayOfWeek.MON).startTime(LocalTime.of(10, 0)).endTime(LocalTime.of(11, 0))
                        .title("営業時間競合試験").build());
            });
            MvcResult result;
            Runnable deleteParent = () -> {
                assertThat(lifecycleHoursCount(fixture)).as("先行する営業時間保存はすでにcommitしている").isEqualTo(1L);
                deleteHoursParentInIndependentTx(fixture);
            };
            try (var interception = afterPreflight
                    ? ScopeLifecycleRaceProbe.afterCall(lifecycleSlotGenerationService,
                            "scopeLifecycleLockService", "readGeneration", args -> fixture.team().equals(args[1]), deleteParent)
                    : ScopeLifecycleRaceProbe.afterCall(lifecycleBusinessHourController,
                            "businessHourService", "updateBusinessHours", args -> fixture.team().equals(args[0]), deleteParent)) {
                result = saveLifecycleHours(fixture);
                assertThat(interception.invoked()).as("営業時間保存が戻ってから親削除を確定した").isTrue();
            }
            assertLifecycleParentDeleted(fixture);
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
            assertThat(lifecycleHoursCount(fixture)).isEqualTo(1L);
            assertThat(json(result).path("data").path("generation").path("failed").asBoolean()).as(body(result)).isTrue();
            Long generated = new TransactionTemplate(lifecycleTransactionManager).execute(status -> ((Number)
                    em.createNativeQuery("SELECT COUNT(*) FROM reservation_slots WHERE team_id=:id")
                            .setParameter("id", fixture.team()).getSingleResult()).longValue());
            assertThat(generated).isZero();
        } finally {
            cleanBlockFixture(fixture);
        }
    }

    private MvcResult saveLifecycleHours(BlockLifecycleFixture fixture) {
        try {
            return mockMvc.perform(json(put("/api/v1/teams/" + fixture.team() + "/reservation-settings/business-hours"),
                            """
                            {"hours":[{"dayOfWeek":"MON","isOpen":true,"openTime":"09:00","closeTime":"18:00"}]}
                            """)
                    .with(authentication(new UsernamePasswordAuthenticationToken(
                            fixture.actor().toString(), null, List.of())))).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPで営業時間を保存する試験に失敗", failure);
        }
    }

    private long lifecycleHoursCount(BlockLifecycleFixture fixture) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> ((Number)
                em.createNativeQuery("SELECT COUNT(*) FROM reservation_business_hours WHERE team_id=:id")
                        .setParameter("id", fixture.team()).getSingleResult()).longValue());
    }

    private void deleteHoursParentInIndependentTx(BlockLifecycleFixture fixture) {
        TransactionTemplate deletion = new TransactionTemplate(lifecycleTransactionManager);
        deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        deletion.executeWithoutResult(status -> lifecycleTeamService.deleteTeam(fixture.team(), fixture.actor()));
    }

    /** 元の未commit fixtureはrollbackし、この2接続の試練が使う親・管理者・在籍だけcommitする。 */
    private BlockLifecycleFixture committedBlockFixture() {
        TestTransaction.flagForRollback();
        TestTransaction.end();
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> {
            String key = "c1821-block-" + UUID.randomUUID().toString().substring(0, 8);
            Long id = insertTeam(key);
            String slug = (String) em.createNativeQuery("SELECT slug FROM teams WHERE id=:id")
                    .setParameter("id", id).getSingleResult();
            Long actor = insertUser(key);
            MembershipTestHelper.insertMembership(em, actor, ScopeType.TEAM, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor, "ADMIN", id, null);
            // HTTPの既存feature gateを実際に通す。共有フラグはIsolated内で旧状態を保存して戻す。
            BlockFlagSnapshot previous = featureFlags.findByFlagKey("FEATURE_EXTENDED_SCOPE_ENABLED")
                    .map(flag -> new BlockFlagSnapshot(flag.getId(), true, flag.getIsEnabled(),
                            flag.getUpdatedBy(), flag.getUpdatedAt())).orElse(null);
            FeatureFlagTestSupport.enable(featureFlags, caches, "FEATURE_EXTENDED_SCOPE_ENABLED");
            BlockFlagSnapshot flag = previous != null ? previous : new BlockFlagSnapshot(
                    featureFlags.findByFlagKey("FEATURE_EXTENDED_SCOPE_ENABLED").orElseThrow().getId(), false, null, null, null);
            return new BlockLifecycleFixture(id, slug, actor, LocalDate.now().plusDays(47), flag);
        });
    }

    private Long seedLifecycleBlock(BlockLifecycleFixture fixture, BlockMutation mutation) throws Exception {
        if (mutation == BlockMutation.CREATE) {
            return null;
        }
        MvcResult result = changeLifecycleBlock(fixture, BlockMutation.CREATE, null, "変更前");
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
        return objectMapper.readTree(body(result)).path("data").path("id").longValue();
    }

    private MvcResult changeLifecycleBlock(BlockLifecycleFixture fixture, BlockMutation mutation, Long blockId,
                                           String reason) {
        String path = "/api/v1/teams/" + fixture.team() + "/reservation-settings/blocked-times";
        String payload = "{\"blockedDate\":\"" + fixture.day() + "\",\"reason\":\"" + reason + "\"}";
        MockHttpServletRequestBuilder request = switch (mutation) {
            case CREATE -> json(post(path), payload);
            case UPDATE -> json(patch(path + "/" + blockId), payload);
            case DELETE -> delete(path + "/" + blockId);
        };
        try {
            return mockMvc.perform(request.with(authentication(new UsernamePasswordAuthenticationToken(
                            fixture.actor().toString(), null, List.of())))).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPのブロック時間操作に失敗", failure);
        }
    }

    private String lifecycleBlockSnapshot(BlockLifecycleFixture fixture) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> java.util.Arrays.deepToString(
                em.createNativeQuery("SELECT * FROM reservation_blocked_times WHERE team_id=:id ORDER BY id")
                        .setParameter("id", fixture.team()).getResultList().toArray()));
    }

    private List<String> lifecycleBlockReasons(BlockLifecycleFixture fixture) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> {
            List<?> rows = em.createNativeQuery("SELECT reason FROM reservation_blocked_times WHERE team_id=:id ORDER BY id")
                    .setParameter("id", fixture.team()).getResultList();
            return rows.stream().map(String.class::cast).toList();
        });
    }

    private void assertLifecycleParentDeleted(BlockLifecycleFixture fixture) {
        Long deleted = new TransactionTemplate(lifecycleTransactionManager).execute(status -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM teams WHERE id=:id AND slug=:slug AND deleted_at IS NOT NULL")
                .setParameter("id", fixture.team()).setParameter("slug", fixture.slug()).getSingleResult()).longValue());
        assertThat(deleted).isEqualTo(1);
    }

    private void cleanBlockFixture(BlockLifecycleFixture fixture) {
        try {
            new TransactionTemplate(lifecycleTransactionManager).executeWithoutResult(status -> {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM teams WHERE id=:id AND slug=:slug")
                        .setParameter("id", fixture.team()).setParameter("slug", fixture.slug()).getSingleResult()).longValue();
                assertThat(owned).as("自作チームのIDとslugを確認").isEqualTo(1);
                em.createNativeQuery("DELETE FROM reservation_slots WHERE team_id=:id")
                        .setParameter("id", fixture.team()).executeUpdate();
                em.createNativeQuery("DELETE FROM reservation_slot_templates WHERE team_id=:id")
                        .setParameter("id", fixture.team()).executeUpdate();
                em.createNativeQuery("""
                        DELETE l FROM reservation_menu_lines l
                        INNER JOIN reservation_menus m ON m.id = l.menu_id
                        WHERE m.team_id=:id
                        """).setParameter("id", fixture.team()).executeUpdate();
                em.createNativeQuery("DELETE FROM reservation_menus WHERE team_id=:id")
                        .setParameter("id", fixture.team()).executeUpdate();
                em.createNativeQuery("DELETE FROM reservation_lines WHERE team_id=:id")
                        .setParameter("id", fixture.team()).executeUpdate();
                em.createNativeQuery("DELETE FROM reservation_business_hours WHERE team_id=:id")
                        .setParameter("id", fixture.team()).executeUpdate();
                em.createNativeQuery("DELETE FROM reservation_blocked_times WHERE team_id=:id AND created_by=:actor")
                        .setParameter("id", fixture.team()).setParameter("actor", fixture.actor()).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id=:actor AND team_id=:id")
                        .setParameter("actor", fixture.actor()).setParameter("id", fixture.team()).executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id=:actor AND scope_type='TEAM' AND scope_id=:id")
                        .setParameter("actor", fixture.actor()).setParameter("id", fixture.team()).executeUpdate();
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", fixture.team());
                em.createNativeQuery("DELETE FROM teams WHERE id=:id AND slug=:slug")
                        .setParameter("id", fixture.team()).setParameter("slug", fixture.slug()).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id=:actor").setParameter("actor", fixture.actor()).executeUpdate();
            });
        } finally {
            try {
                new TransactionTemplate(lifecycleTransactionManager).executeWithoutResult(status -> {
                    BlockFlagSnapshot flag = fixture.flag();
                    if (flag.existed()) {
                        em.createNativeQuery("UPDATE feature_flags SET is_enabled=:enabled, updated_by=:actor, updated_at=:at "
                                        + "WHERE id=:id AND flag_key='FEATURE_EXTENDED_SCOPE_ENABLED'")
                                .setParameter("enabled", flag.enabled()).setParameter("actor", flag.updatedBy())
                                .setParameter("at", flag.updatedAt()).setParameter("id", flag.id()).executeUpdate();
                    } else {
                        em.createNativeQuery("DELETE FROM feature_flags WHERE id=:id AND flag_key='FEATURE_EXTENDED_SCOPE_ENABLED'")
                                .setParameter("id", flag.id()).executeUpdate();
                    }
                });
            } finally {
                FeatureFlagTestSupport.clearFlagCaches(caches);
            }
        }
    }

    private record BlockLifecycleFixture(Long team, String slug, Long actor, LocalDate day, BlockFlagSnapshot flag) {
    }

    private record BlockFlagSnapshot(Long id, boolean existed, Boolean enabled, Long updatedBy, LocalDateTime updatedAt) {
    }

    private static final String MANAGE_RESERVATIONS = "MANAGE_RESERVATIONS";
    private static final long MISSING_ID = 987_654_321L;
    private static final UUID MISSING_UUID = UUID.fromString("00000000-0000-7000-8000-00000000abcd");

    /** 操作者の役割。 */
    enum Actor {
        ADMIN(true),
        DEPUTY_WITH_PERMISSION(true),
        DEPUTY_WITHOUT_PERMISSION(false),
        MEMBER(false),
        OTHER_TEAM_ADMIN(false),
        SYSTEM_ADMIN(false),
        LEFT_DEPUTY_WITH_PERMISSION(false),
        DEPUTY_WITH_OTHER_TEAM_PERMISSION(false),
        ROLE_ONLY_ADMIN(false);

        final boolean canManage;

        Actor(boolean canManage) {
            this.canManage = canManage;
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private FeatureFlagRepository featureFlags;
    @Autowired private CacheManager caches;
    @Autowired private ReservationLineRepository lineRepository;
    @Autowired private ReservationSlotRepository slotRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private ReservationMenuRepository menuRepository;
    @Autowired private ReservationSlotTemplateRepository templateRepository;
    @Autowired private ReservationBlockedTimeRepository blockedTimeRepository;
    @Autowired private ReservationRecurringBlockedTimeRepository recurringRepository;
    @Autowired private ReservationNotificationRecipientRepository recipientRepository;
    @Autowired private EmergencyClosureRepository closureRepository;
    @Autowired private EmergencyClosureConfirmationRepository confirmationRepository;
    @Autowired private ReservationTeamSettingRepository teamSettingRepository;

    @PersistenceContext private EntityManager em;

    private Long team;
    private Long otherTeam;
    private String teamSlug;
    private final Map<Actor, Long> actors = new EnumMap<>(Actor.class);
    /** 予約の本人（チームの一般メンバー）。 */
    private Long owner;

    private LocalDate futureDate;
    private Long line;
    private Long otherLine;
    /** 予約も枠もないライン（削除の対象。予約のあるラインの削除は 409 RESERVATION_045 になるため）。 */
    private Long deletableLine;
    /** 予約の入った枠（PENDING / CONFIRMED の予約が 1 件ずつ）。 */
    private Long bookedSlot;
    /** 予約のない枠（更新・削除・休止・変更先）。 */
    private Long freeSlot;
    private Long rescheduleTargetSlot;
    private Long closedSlot;
    private Long otherSlot;
    private Long pendingReservation;
    private Long confirmedReservation;
    private Long otherReservation;
    private UUID menu;
    private UUID inactiveMenu;
    private UUID otherMenu;
    private UUID template;
    private UUID otherTemplate;
    private Long blockedTime;
    private Long otherBlockedTime;
    private String committedTeamName;
    private UUID rule;
    private UUID otherRule;
    private UUID recipient;
    private UUID otherRecipient;
    private Long closure;
    private Long otherClosure;
    private UUID pendingGroup;
    private UUID confirmedGroup;
    private UUID otherGroup;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        committedTeamName = "RSVMANAGE A " + suffix;
        // 所有ドメインのPRIMARY照会は独立TXで生存を読む。親だけ先に確定し、認可用の子fixtureは従来通りrollbackする。
        TransactionTemplate parentTx = new TransactionTemplate(lifecycleTransactionManager);
        parentTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        team = parentTx.execute(status -> insertTeam(committedTeamName));
        FeatureFlagTestSupport.enable(featureFlags, caches, "FEATURE_EXTENDED_SCOPE_ENABLED");
        otherTeam = insertTeam("RSVMANAGE B " + suffix);
        teamSlug = (String) em.createNativeQuery("SELECT slug FROM teams WHERE id = :id")
                .setParameter("id", team).getSingleResult();

        for (Actor actor : Actor.values()) {
            actors.put(actor, createActor(actor, suffix));
        }
        owner = insertUser("rsvmanage-owner-" + suffix);
        MembershipTestHelper.insertMembership(em, owner, ScopeType.TEAM, team, RoleKind.MEMBER);
        Long otherAdmin = actors.get(Actor.OTHER_TEAM_ADMIN);

        futureDate = LocalDate.now().plusDays(30).with(TemporalAdjusters.next(DayOfWeek.WEDNESDAY));
        line = lineRepository.save(ReservationLineEntity.builder().teamId(team).name("一般").build()).getId();
        otherLine = lineRepository.save(ReservationLineEntity.builder().teamId(otherTeam).name("一般").build()).getId();
        deletableLine = lineRepository.save(ReservationLineEntity.builder().teamId(team).name("予備").build()).getId();
        bookedSlot = slot(team, line, futureDate, 10, 3);
        freeSlot = slot(team, line, futureDate, 13, 1);
        rescheduleTargetSlot = slot(team, line, futureDate, 15, 1);
        closedSlot = slot(team, line, futureDate, 16, 1);
        em.createNativeQuery("UPDATE reservation_slots SET slot_status = 'CLOSED', closed_reason = '点検' WHERE id = :id")
                .setParameter("id", closedSlot).executeUpdate();
        otherSlot = slot(otherTeam, otherLine, futureDate, 10, 3);

        pendingReservation = reservation(team, bookedSlot, line, owner, ReservationStatus.PENDING, null, true);
        confirmedReservation = reservation(team, bookedSlot, line, owner, ReservationStatus.CONFIRMED, null, true);
        otherReservation = reservation(otherTeam, otherSlot, otherLine, otherAdmin, ReservationStatus.PENDING, null, true);
        em.createNativeQuery("UPDATE reservation_slots SET booked_count = 2 WHERE id = :id")
                .setParameter("id", bookedSlot).executeUpdate();

        menu = menuRepository.save(ReservationMenuEntity.builder().teamId(team).name("カット")
                .durationMinutes(60).build()).getId();
        inactiveMenu = menuRepository.save(ReservationMenuEntity.builder().teamId(team).name("休止中メニュー")
                .durationMinutes(60).displayOrder(2).isActive(false).build()).getId();
        otherMenu = menuRepository.save(ReservationMenuEntity.builder().teamId(otherTeam).name("カット")
                .durationMinutes(60).build()).getId();

        template = templateRepository.save(ReservationSlotTemplateEntity.builder().teamId(team).lineId(line)
                .dayOfWeek(ReservationDayOfWeek.WED).startTime(LocalTime.of(18, 0)).endTime(LocalTime.of(19, 0))
                .title("テンプレ").build()).getId();
        otherTemplate = templateRepository.save(ReservationSlotTemplateEntity.builder().teamId(otherTeam)
                .lineId(otherLine).dayOfWeek(ReservationDayOfWeek.WED).startTime(LocalTime.of(18, 0))
                .endTime(LocalTime.of(19, 0)).title("テンプレ").build()).getId();

        blockedTime = blockedTimeRepository.save(ReservationBlockedTimeEntity.builder().teamId(team)
                .blockedDate(futureDate.plusDays(1)).reason("研修").resourceType(ReservationBlockedResourceType.TEAM)
                .build()).getId();
        otherBlockedTime = blockedTimeRepository.save(ReservationBlockedTimeEntity.builder().teamId(otherTeam)
                .blockedDate(futureDate.plusDays(1)).reason("研修").resourceType(ReservationBlockedResourceType.TEAM)
                .build()).getId();

        rule = recurringRepository.save(ReservationRecurringBlockedTimeEntity.builder().teamId(team)
                .dayOfWeek(ReservationDayOfWeek.SUN).startTime(LocalTime.of(12, 0)).endTime(LocalTime.of(13, 0))
                .reason("昼休み").build()).getId();
        otherRule = recurringRepository.save(ReservationRecurringBlockedTimeEntity.builder().teamId(otherTeam)
                .dayOfWeek(ReservationDayOfWeek.SUN).startTime(LocalTime.of(12, 0)).endTime(LocalTime.of(13, 0))
                .reason("昼休み").build()).getId();

        recipient = recipientRepository.save(ReservationNotificationRecipientEntity.builder().teamId(team)
                .email("rsvmanage-to-" + suffix + "@example.com").label("受付").build()).getId();
        otherRecipient = recipientRepository.save(ReservationNotificationRecipientEntity.builder().teamId(otherTeam)
                .email("rsvmanage-to-b-" + suffix + "@example.com").label("受付").build()).getId();

        closure = closureRepository.save(EmergencyClosureEntity.builder().teamId(team)
                .startDate(futureDate).endDate(futureDate).reason("設備点検").subject("休業").messageBody("休業します")
                .createdBy(actors.get(Actor.ADMIN)).build()).getId();
        otherClosure = closureRepository.save(EmergencyClosureEntity.builder().teamId(otherTeam)
                .startDate(futureDate).endDate(futureDate).reason("設備点検").subject("休業").messageBody("休業します")
                .createdBy(otherAdmin).build()).getId();

        pendingGroup = group(team, line, owner, ReservationStatus.PENDING, futureDate.plusDays(7));
        confirmedGroup = group(team, line, owner, ReservationStatus.CONFIRMED, futureDate.plusDays(14));
        otherGroup = group(otherTeam, otherLine, otherAdmin, ReservationStatus.PENDING, futureDate.plusDays(7));

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 管理 API 49 本
    // ═════════════════════════════════════════════════════════════════════

    /** 管理 API。{@code tables} は書き込み先（空は読み取りの EP）。 */
    enum Ep {
        TEMPLATE_LIST(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservation-slot-templates"));
            }
        },
        TEMPLATE_CREATE(201, "reservation_slot_templates") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-slot-templates")),
                        "{\"dayOfWeek\":\"THU\",\"startTime\":\"09:00\",\"endTime\":\"10:00\",\"title\":\"新規\"}");
            }
        },
        TEMPLATE_UPDATE(200, true, "reservation_slot_templates") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservation-slot-templates/" + target.uuid(t.template, t.otherTemplate))),
                        "{\"title\":\"更新後\"}");
            }
        },
        TEMPLATE_DELETE(200, true, "reservation_slot_templates") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return delete(t.base("reservation-slot-templates/" + target.uuid(t.template, t.otherTemplate)));
            }
        },
        TEMPLATE_GENERATE(200, "reservation_slots") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-slot-templates/generate")), "{\"weeks\":1}");
            }

            @Override
            boolean writesInSeparateTx() {
                return true;
            }
        },
        TEMPLATE_GENERATE_SINGLE_DAY(200, "reservation_slots") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-slot-templates/generate-single-day")),
                        "{\"date\":\"" + t.futureDate.plusDays(21) + "\"}");
            }

            @Override
            boolean writesInSeparateTx() {
                return true;
            }
        },
        BUSINESS_HOURS_UPDATE(200, "reservation_business_hours") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(put(t.base("reservation-settings/business-hours")),
                        "{\"hours\":[{\"dayOfWeek\":\"MON\",\"isOpen\":true,\"openTime\":\"09:00\","
                                + "\"closeTime\":\"18:00\"}]}");
            }
        },
        BLOCKED_TIME_CREATE(201, "reservation_blocked_times") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-settings/blocked-times")),
                        "{\"blockedDate\":\"" + t.futureDate.plusDays(2) + "\",\"reason\":\"棚卸し\"}");
            }
        },
        BLOCKED_TIME_UPDATE(200, true, "reservation_blocked_times") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservation-settings/blocked-times/"
                                + target.id(t.blockedTime, t.otherBlockedTime))),
                        "{\"blockedDate\":\"" + t.futureDate.plusDays(3) + "\",\"reason\":\"更新後\"}");
            }
        },
        BLOCKED_TIME_IMPACT(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservation-settings/blocked-times/impact")).param("date", t.futureDate.toString());
            }
        },
        BLOCKED_TIME_DELETE(204, true, "reservation_blocked_times") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return delete(t.base("reservation-settings/blocked-times/"
                        + target.id(t.blockedTime, t.otherBlockedTime)));
            }
        },
        GROUP_CONFIRM(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return post(t.base("reservation-groups/" + target.uuid(t.pendingGroup, t.otherGroup) + "/confirm"));
            }
        },
        GROUP_COMPLETE(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return post(t.base("reservation-groups/" + target.uuid(t.confirmedGroup, t.otherGroup) + "/complete"));
            }
        },
        GROUP_NO_SHOW(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return post(t.base("reservation-groups/" + target.uuid(t.confirmedGroup, t.otherGroup) + "/no-show"));
            }
        },
        MENU_CREATE(201, "reservation_menus") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-menus")), "{\"name\":\"カラー\",\"durationMinutes\":90}");
            }
        },
        MENU_UPDATE(200, true, "reservation_menus") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservation-menus/" + target.uuid(t.menu, t.otherMenu))),
                        "{\"name\":\"カット更新後\"}");
            }
        },
        MENU_DELETE(200, true, "reservation_menus") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return delete(t.base("reservation-menus/" + target.uuid(t.menu, t.otherMenu)));
            }
        },
        RECIPIENT_LIST(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservation-notification-recipients"));
            }
        },
        RECIPIENT_ADD(201, "reservation_notification_recipients") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-notification-recipients")),
                        "{\"email\":\"rsvmanage-new@example.com\",\"label\":\"新規\"}");
            }
        },
        RECIPIENT_UPDATE(200, true, "reservation_notification_recipients") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservation-notification-recipients/"
                        + target.uuid(t.recipient, t.otherRecipient))), "{\"label\":\"更新後\"}");
            }
        },
        RECIPIENT_DELETE(204, true, "reservation_notification_recipients") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return delete(t.base("reservation-notification-recipients/"
                        + target.uuid(t.recipient, t.otherRecipient)));
            }
        },
        RULE_LIST(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservation-recurring-blocked-times"));
            }
        },
        RULE_CREATE(201, "reservation_recurring_blocked_times") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-recurring-blocked-times")),
                        "{\"dayOfWeek\":\"SAT\",\"startTime\":\"12:00\",\"endTime\":\"13:00\",\"reason\":\"昼休み\"}");
            }
        },
        RULE_UPDATE(200, true, "reservation_recurring_blocked_times") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservation-recurring-blocked-times/" + target.uuid(t.rule, t.otherRule))),
                        "{\"reason\":\"更新後\"}");
            }
        },
        RULE_DELETE(204, true, "reservation_recurring_blocked_times") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return delete(t.base("reservation-recurring-blocked-times/" + target.uuid(t.rule, t.otherRule)));
            }
        },
        RULE_IMPACT(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservation-recurring-blocked-times/impact")).param("dayOfWeek", "WED")
                        .param("startTime", "10:00").param("endTime", "11:00");
            }
        },
        WAITLIST_COUNT(200, true) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservation-slots/" + target.id(t.bookedSlot, t.otherSlot) + "/waitlist/count"));
            }
        },
        CLOSURE_PREVIEW(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("emergency-closures/preview")).param("startDate", t.futureDate.toString())
                        .param("endDate", t.futureDate.toString());
            }
        },
        CLOSURE_SEND(201, "emergency_closures") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("emergency-closures")),
                        "{\"startDate\":\"" + t.futureDate.plusDays(40) + "\",\"endDate\":\"" + t.futureDate.plusDays(40)
                                + "\",\"reason\":\"設備点検\",\"subject\":\"臨時休業\",\"messageBody\":\"本文\","
                                + "\"cancelReservations\":false}");
            }
        },
        CLOSURE_LIST(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("emergency-closures"));
            }
        },
        CLOSURE_CONFIRMATIONS(200, true) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("emergency-closures/" + target.id(t.closure, t.otherClosure) + "/confirmations"));
            }
        },
        RESERVATION_LIST(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservations"));
            }
        },
        RESERVATION_CONFIRM(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return post(t.base("reservations/" + target.id(t.pendingReservation, t.otherReservation) + "/confirm"));
            }
        },
        RESERVATION_CANCEL(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservations/" + target.id(t.pendingReservation, t.otherReservation)
                        + "/cancel")), "{\"reason\":\"店都合\"}");
            }
        },
        RESERVATION_COMPLETE(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return post(t.base("reservations/" + target.id(t.confirmedReservation, t.otherReservation)
                        + "/complete"));
            }
        },
        RESERVATION_NO_SHOW(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return post(t.base("reservations/" + target.id(t.confirmedReservation, t.otherReservation)
                        + "/no-show"));
            }
        },
        RESERVATION_RESCHEDULE(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservations/" + target.id(t.pendingReservation, t.otherReservation)
                        + "/reschedule")), "{\"newSlotId\":" + t.rescheduleTargetSlot + "}");
            }
        },
        RESERVATION_ADMIN_NOTE(200, true, "reservations") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservations/" + target.id(t.pendingReservation, t.otherReservation)
                        + "/admin-note")), "{\"note\":\"常連\"}");
            }
        },
        RESERVATION_STATS(200) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservations/stats"));
            }
        },
        REMINDER_LIST(200, true) {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return get(t.base("reservations/" + target.id(t.pendingReservation, t.otherReservation)
                        + "/reminders"));
            }
        },
        REMINDER_CREATE(201, true, "reservation_reminders") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservations/" + target.id(t.pendingReservation, t.otherReservation)
                        + "/reminders")), "{\"remindAt\":\"" + t.futureDate.minusDays(1).atTime(9, 0) + "\"}");
            }
        },
        LINE_CREATE(201, "reservation_lines") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-lines")), "{\"name\":\"指名\",\"displayOrder\":2}");
            }
        },
        LINE_UPDATE(200, true, "reservation_lines") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservation-lines/" + target.id(t.line, t.otherLine))),
                        "{\"name\":\"一般更新後\"}");
            }
        },
        LINE_DELETE(204, true, "reservation_lines") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return delete(t.base("reservation-lines/" + target.id(t.deletableLine, t.otherLine)));
            }
        },
        SLOT_CREATE(201, "reservation_slots") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-slots")),
                        "{\"slotDate\":\"" + t.futureDate.plusDays(1) + "\",\"startTime\":\"09:00\","
                                + "\"endTime\":\"10:00\",\"title\":\"新規枠\"}");
            }
        },
        SLOT_UPDATE(200, true, "reservation_slots") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(patch(t.base("reservation-slots/" + target.id(t.freeSlot, t.otherSlot))),
                        "{\"title\":\"更新後の枠\"}");
            }
        },
        SLOT_DELETE(204, true, "reservation_slots") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return delete(t.base("reservation-slots/" + target.id(t.freeSlot, t.otherSlot)));
            }
        },
        SLOT_CLOSE(200, true, "reservation_slots") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return t.json(post(t.base("reservation-slots/" + target.id(t.freeSlot, t.otherSlot) + "/close")),
                        "{\"reason\":\"点検\"}");
            }
        },
        SLOT_REOPEN(200, true, "reservation_slots") {
            MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target) {
                return post(t.base("reservation-slots/" + target.id(t.closedSlot, t.otherSlot) + "/reopen"));
            }
        };

        final int okStatus;
        /** パスに対象の ID を持つか（AC-3・AC-4 の対象）。 */
        final boolean hasTargetId;
        final List<String> tables;

        Ep(int okStatus, String... tables) {
            this(okStatus, false, tables);
        }

        Ep(int okStatus, boolean hasTargetId, String... tables) {
            this.okStatus = okStatus;
            this.hasTargetId = hasTargetId;
            this.tables = List.of(tables);
        }

        abstract MockHttpServletRequestBuilder request(ReservationManagePermissionContractIT t, Target target);

        /**
         * 書き込みが試験のトランザクションの外（日付チャンクの REQUIRES_NEW）で確定するか。真なら、試験の tx からは
         * 反映が見えない（REPEATABLE READ のスナップショット）ので、許可の側は応答の生成結果（generatedCount）で確かめる。
         * 拒否の側は 403 がメソッド本体より前なので、何も書かれない。
         */
        boolean writesInSeparateTx() {
            return false;
        }
    }

    /** パスに入れる対象 ID の選び方。 */
    enum Target {
        OWN, MISSING, OTHER_TEAM;

        Long id(Long own, Long otherTeamId) {
            return switch (this) {
                case OWN -> own;
                case MISSING -> MISSING_ID;
                case OTHER_TEAM -> otherTeamId;
            };
        }

        UUID uuid(UUID own, UUID otherTeamId) {
            return switch (this) {
                case OWN -> own;
                case MISSING -> MISSING_UUID;
                case OTHER_TEAM -> otherTeamId;
            };
        }
    }

    static Stream<Arguments> allowedCells() {
        return cells(true);
    }

    static Stream<Arguments> deniedCells() {
        return cells(false);
    }

    private static Stream<Arguments> cells(boolean allowed) {
        List<Arguments> cells = new ArrayList<>();
        for (Actor actor : Actor.values()) {
            if (actor.canManage != allowed) {
                continue;
            }
            for (Ep ep : Ep.values()) {
                cells.add(Arguments.of(ep, actor));
            }
        }
        return cells.stream();
    }

    static Stream<Arguments> targetedForAllowed() {
        List<Arguments> cells = new ArrayList<>();
        for (Ep ep : Ep.values()) {
            if (ep.hasTargetId) {
                cells.add(Arguments.of(ep, Actor.ADMIN));
                cells.add(Arguments.of(ep, Actor.DEPUTY_WITH_PERMISSION));
            }
        }
        return cells.stream();
    }

    static Stream<Arguments> targetedForDenied() {
        List<Arguments> cells = new ArrayList<>();
        for (Ep ep : Ep.values()) {
            if (ep.hasTargetId) {
                for (Actor actor : Actor.values()) {
                    if (!actor.canManage) {
                        cells.add(Arguments.of(ep, actor));
                    }
                }
            }
        }
        return cells.stream();
    }

    @Test
    @DisplayName("管理 API は 49 本で、宣言の番人の一覧と同じ数")
    void endpointCount() {
        assertThat(Ep.values()).hasSize(49);
    }

    @ParameterizedTest(name = "{1} × {0}")
    @MethodSource("allowedCells")
    @DisplayName("AC-1: ADMIN と権限ありの在籍中 DEPUTY_ADMIN は 2xx で、書き込みは DB に反映される")
    void allowed(Ep ep, Actor actor) throws Exception {
        String before = fingerprint(ep);

        MvcResult r = perform(actor, ep.request(this, Target.OWN));

        assertThat(r.getResponse().getStatus()).as("%s × %s の応答: %s", actor, ep, body(r)).isEqualTo(ep.okStatus);
        if (ep.writesInSeparateTx()) {
            assertThat(json(r).path("data").path("generatedCount").isNumber())
                    .as("%s × %s: 生成が実行された: %s", actor, ep, body(r)).isTrue();
        } else if (!ep.tables.isEmpty()) {
            assertThat(fingerprint(ep)).as("%s × %s: DB に反映される", actor, ep).isNotEqualTo(before);
        }
    }

    @ParameterizedTest(name = "{1} × {0}")
    @MethodSource("deniedCells")
    @DisplayName("AC-2: 権限のない人は 403 COMMON_002 で、DB は変わらない")
    void denied(Ep ep, Actor actor) throws Exception {
        String before = fingerprint(ep);

        MvcResult r = perform(actor, ep.request(this, Target.OWN));

        assertForbidden(r, actor + " × " + ep);
        assertThat(fingerprint(ep)).as("%s × %s: DB は変わらない", actor, ep).isEqualTo(before);
    }

    @ParameterizedTest(name = "{1} × {0}")
    @MethodSource("targetedForDenied")
    @DisplayName("AC-3: 権限のない人には、存在する ID・存在しない ID・他チームの ID で同じ応答（403 COMMON_002）")
    void deniedResponseDoesNotRevealExistence(Ep ep, Actor actor) throws Exception {
        MvcResult existing = perform(actor, ep.request(this, Target.OWN));
        MvcResult missing = perform(actor, ep.request(this, Target.MISSING));
        MvcResult crossTeam = perform(actor, ep.request(this, Target.OTHER_TEAM));

        assertForbidden(missing, actor + " × " + ep + "（存在しない ID）");
        assertThat(missing.getResponse().getStatus()).isEqualTo(existing.getResponse().getStatus())
                .isEqualTo(crossTeam.getResponse().getStatus());
        assertThat(errorOf(missing)).isEqualTo(errorOf(existing)).isEqualTo(errorOf(crossTeam));
    }

    @ParameterizedTest(name = "{1} × {0}")
    @MethodSource("targetedForAllowed")
    @DisplayName("AC-4: 権限のある人が存在しない ID・他チームの ID を指定したら各ドメインの 404（両者は同じ応答・DB 不変）")
    void allowedButMissingIs404(Ep ep, Actor actor) throws Exception {
        String before = fingerprint(ep);
        String otherBefore = otherTeamFingerprint(ep);

        MvcResult missing = perform(actor, ep.request(this, Target.MISSING));
        MvcResult crossTeam = perform(actor, ep.request(this, Target.OTHER_TEAM));

        assertThat(missing.getResponse().getStatus()).as("%s × %s 存在しない ID: %s", actor, ep, body(missing))
                .isEqualTo(404);
        assertThat(crossTeam.getResponse().getStatus()).as("%s × %s 他チームの ID: %s", actor, ep, body(crossTeam))
                .isEqualTo(404);
        assertThat(errorOf(missing).path("code").asText()).isNotBlank().isNotEqualTo("COMMON_002");
        assertThat(errorOf(crossTeam).path("code").asText()).isEqualTo(errorOf(missing).path("code").asText());
        assertThat(fingerprint(ep)).isEqualTo(before);
        assertThat(otherTeamFingerprint(ep)).as("他チームの行は変わらない").isEqualTo(otherBefore);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9: PATCH /reservation-settings（Q1）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-9: PATCH /reservation-settings の呼び方の腕（Q1）")
    class SettingsPatch {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION", "DEPUTY_WITHOUT_PERMISSION"})
        @DisplayName("呼び方の項目だけなら ADMIN・権限あり／なしの DEPUTY とも 200 で、呼び方が変わる")
        void resourceNameOnlyIsAllowedForDeputies(Actor actor) throws Exception {
            MvcResult r = perform(actor, json(patch(base("reservation-settings")),
                    "{\"resourceNameType\":\"CUSTOM\",\"resourceNameCustom\":\"施術台\"}"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            assertThat(settingsRow()).contains("CUSTOM").contains("施術台");
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"MEMBER", "OTHER_TEAM_ADMIN", "SYSTEM_ADMIN", "ROLE_ONLY_ADMIN",
                "LEFT_DEPUTY_WITH_PERMISSION"})
        @DisplayName("呼び方の項目だけでも、副管理者でない人は従来どおり 403")
        void resourceNameOnlyIsDeniedForNonAdmins(Actor actor) throws Exception {
            String before = settingsRow();
            MvcResult r = perform(actor, json(patch(base("reservation-settings")),
                    "{\"resourceNameType\":\"SEAT\"}"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(403);
            assertThat(settingsRow()).isEqualTo(before);
        }

        static Stream<Arguments> nonNameFields() {
            return Stream.of(
                    Arguments.of("allowPublicReservation", "{\"allowPublicReservation\":true}"),
                    Arguments.of("approvalMode", "{\"approvalMode\":\"MANUAL\"}"),
                    Arguments.of("cancelDeadlineHours", "{\"cancelDeadlineHours\":12}"),
                    Arguments.of("remindBeforeHours", "{\"remindBeforeHours\":\"24,1\"}"),
                    Arguments.of("pendingExpireHours", "{\"pendingExpireHours\":24}"),
                    Arguments.of("clearPendingExpireHours", "{\"clearPendingExpireHours\":true}"),
                    Arguments.of("呼び方 + approvalMode",
                            "{\"resourceNameType\":\"SEAT\",\"approvalMode\":\"MANUAL\"}"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("nonNameFields")
        @DisplayName("呼び方以外の項目を 1 つでも含めると、権限のない DEPUTY は 403 COMMON_002 で何も変わらない")
        void nonNameFieldIsDeniedForDeputyWithoutPermission(String label, String body) throws Exception {
            String before = settingsRow();
            MvcResult r = perform(Actor.DEPUTY_WITHOUT_PERMISSION, json(patch(base("reservation-settings")), body));

            assertForbidden(r, label);
            assertThat(settingsRow()).as("呼び方も含めて何も変わらない").isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("nonNameFields")
        @DisplayName("呼び方以外の項目も、権限ありの DEPUTY は 200 で反映される（Q2: ADMIN と同じ）")
        void nonNameFieldIsAllowedForDeputyWithPermission(String label, String body) throws Exception {
            String before = settingsRow();
            MvcResult r = perform(Actor.DEPUTY_WITH_PERMISSION, json(patch(base("reservation-settings")), body));

            assertThat(r.getResponse().getStatus()).as(label + ": " + body(r)).isEqualTo(200);
            assertThat(settingsRow()).isNotEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"LEFT_DEPUTY_WITH_PERMISSION", "ROLE_ONLY_ADMIN",
                "DEPUTY_WITH_OTHER_TEAM_PERMISSION"})
        @DisplayName("呼び方以外の項目は、脱退した DEPUTY・ロールだけ残った ADMIN・他チームの権限の DEPUTY にも 403")
        void nonNameFieldIsDeniedForInactiveHolders(Actor actor) throws Exception {
            String before = settingsRow();
            MvcResult r = perform(actor, json(patch(base("reservation-settings")), "{\"approvalMode\":\"MANUAL\"}"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(403);
            assertThat(settingsRow()).isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5: 予約詳細・グループの秘匿の決まり
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-5: 他人の予約詳細とグループ")
    class DetailAndGroup {

        @Test
        @DisplayName("他人の予約詳細: 権限のない DEPUTY・MEMBER は 403 RESERVATION_021、権限ありの DEPUTY・ADMIN は 200")
        void detail() throws Exception {
            String url = base("reservations/" + pendingReservation);
            for (Actor actor : List.of(Actor.DEPUTY_WITHOUT_PERMISSION, Actor.MEMBER)) {
                MvcResult r = perform(actor, get(url));
                assertThat(r.getResponse().getStatus()).as(actor + ": " + body(r)).isEqualTo(403);
                assertThat(errorOf(r).path("code").asText()).as(actor.name()).isEqualTo("RESERVATION_021");
            }
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_WITH_PERMISSION)) {
                MvcResult r = perform(actor, get(url));
                assertThat(r.getResponse().getStatus()).as(actor + ": " + body(r)).isEqualTo(200);
            }
            assertThat(performAs(owner, get(url)).getResponse().getStatus()).as("本人").isEqualTo(200);
        }

        @Test
        @DisplayName("他人のグループの GET: 権限のない DEPUTY は 404 RESERVATION_040、権限ありの DEPUTY・ADMIN・本人は 200")
        void groupGet() throws Exception {
            String url = base("reservation-groups/" + pendingGroup);
            MvcResult denied = perform(Actor.DEPUTY_WITHOUT_PERMISSION, get(url));
            assertThat(denied.getResponse().getStatus()).as(body(denied)).isEqualTo(404);
            assertThat(errorOf(denied).path("code").asText()).isEqualTo("RESERVATION_040");
            MvcResult missing = perform(Actor.DEPUTY_WITHOUT_PERMISSION, get(base("reservation-groups/" + MISSING_UUID)));
            assertThat(errorOf(missing)).as("存在しないグループと同じ応答").isEqualTo(errorOf(denied));
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_WITH_PERMISSION)) {
                MvcResult r = perform(actor, get(url));
                assertThat(r.getResponse().getStatus()).as(actor + ": " + body(r)).isEqualTo(200);
            }
            assertThat(performAs(owner, get(url)).getResponse().getStatus()).as("本人").isEqualTo(200);
        }

        @Test
        @DisplayName("他人のグループのキャンセル: 権限のない DEPUTY は 404 RESERVATION_040 で行は変わらない")
        void groupCancelDenied() throws Exception {
            String before = groupStatuses(pendingGroup);
            MvcResult r = perform(Actor.DEPUTY_WITHOUT_PERMISSION,
                    json(post(base("reservation-groups/" + pendingGroup + "/cancel")), "{}"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(404);
            assertThat(errorOf(r).path("code").asText()).isEqualTo("RESERVATION_040");
            assertThat(groupStatuses(pendingGroup)).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION"})
        @DisplayName("他人のグループのキャンセル: ADMIN・権限ありの DEPUTY は 200 で、管理者のキャンセルになる")
        void groupCancelAllowed(Actor actor) throws Exception {
            MvcResult r = perform(actor, json(post(base("reservation-groups/" + pendingGroup + "/cancel")), "{}"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            assertThat(json(r).path("data").path("cancelledBy").asText()).isEqualTo("ADMIN");
            assertThat(groupStatuses(pendingGroup)).isEqualTo("CANCELLED,CANCELLED");
        }

        @Test
        @DisplayName("本人のグループのキャンセルは従来どおり本人のキャンセル（USER）")
        void ownerCancelsOwnGroup() throws Exception {
            MvcResult r = performAs(owner, json(post(base("reservation-groups/" + pendingGroup + "/cancel")), "{}"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            assertThat(json(r).path("data").path("cancelledBy").asText()).isEqualTo("USER");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6: 管理者にだけ見せるもの
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-6: 無効メニュー・管理者レンズの新規予約数")
    class ManagerOnlyViews {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION", "DEPUTY_WITHOUT_PERMISSION",
                "MEMBER", "LEFT_DEPUTY_WITH_PERMISSION", "DEPUTY_WITH_OTHER_TEAM_PERMISSION"})
        @DisplayName("メニュー一覧の無効メニューは canManage が真の人にだけ見える（有効メニューは誰にでも見える）")
        void inactiveMenus(Actor actor) throws Exception {
            makePublic();
            MvcResult r = perform(actor, get(base("reservation-menus")));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            Set<String> ids = idsOf(json(r).path("data"));
            assertThat(ids).contains(menu.toString());
            if (actor.canManage) {
                assertThat(ids).contains(inactiveMenu.toString());
            } else {
                assertThat(ids).doesNotContain(inactiveMenu.toString());
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION", "DEPUTY_WITHOUT_PERMISSION"})
        @DisplayName("管理者レンズの新規予約数は canManage が偽の人には null（Q4）")
        void adminLensNewReservations(Actor actor) throws Exception {
            MvcResult r = perform(actor, get("/api/v1/dashboard/team/" + teamSlug + "/admin-business-alert"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            JsonNode data = json(r).path("data");
            if (actor.canManage) {
                assertThat(data.path("new_reservations").isNumber()).as(body(r)).isTrue();
            } else {
                assertThat(data.has("new_reservations") && !data.path("new_reservations").isNull())
                        .as("新規予約数を見せない: " + body(r)).isFalse();
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION", "DEPUTY_WITHOUT_PERMISSION"})
        @DisplayName("管理者レンズの予約サマリ（承認待ち・本日の件数）は canManage が偽の人には出さない（Q4 と同じ扱い）")
        void adminLensReservationSummary(Actor actor) throws Exception {
            MvcResult r = perform(actor, get("/api/v1/dashboard/team/" + teamSlug + "/admin-reservation-summary"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            JsonNode data = json(r).path("data");
            for (String key : List.of("pending_count", "today_count")) {
                if (actor.canManage) {
                    assertThat(data.path(key).isNumber()).as(key + ": " + body(r)).isTrue();
                } else {
                    assertThat(data.has(key) && !data.path(key).isNull())
                            .as(key + " を見せない: " + body(r)).isFalse();
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION", "DEPUTY_WITHOUT_PERMISSION",
                "ROLE_ONLY_ADMIN"})
        @DisplayName("業務アラートの予約の件数（承認待ち）は canManage が真の人のチームだけ数える（ロールだけ残った ADMIN・権限のない DEPUTY は 0）")
        void businessAlertReservationCounts(Actor actor) throws Exception {
            enableReservationModule();
            MvcResult r = perform(actor, get("/api/v1/admin/business-alerts/summary"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            JsonNode teamAlert = null;
            for (JsonNode t : json(r).path("data").path("data").path("teams")) {
                if (t.path("teamId").asLong() == team) {
                    teamAlert = t;
                }
            }
            if (!actor.canManage && teamAlert == null) {
                return; // チームの行ごと出ない（上限の外）なら、予約の件数も出ていない
            }
            assertThat(teamAlert).as("チームの行がある: " + body(r)).isNotNull();
            int pendingApproval = teamAlert.path("alerts").path("pendingApproval").asInt();
            if (actor.canManage) {
                assertThat(pendingApproval).as(body(r)).isPositive();
            } else {
                assertThat(pendingApproval).as("予約の件数を数えない: " + body(r)).isZero();
                assertThat(teamAlert.path("alerts").path("newReservations").asInt()).as(body(r)).isZero();
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION", "DEPUTY_WITHOUT_PERMISSION",
                "ROLE_ONLY_ADMIN"})
        @DisplayName("チームの承認待ち集約の予約の欄（RESERVATION）は canManage が偽の人には欄ごと出さない（シフトの欄と同じ扱い）")
        void adminActionRequiredReservationSection(Actor actor) throws Exception {
            MvcResult r = perform(actor, get("/api/v1/dashboard/team/" + teamSlug + "/admin-action-required"));

            assertThat(r.getResponse().getStatus()).as(body(r)).isEqualTo(200);
            List<String> domains = new java.util.ArrayList<>();
            json(r).path("data").path("domains").forEach(d -> domains.add(d.path("domain").asText()));
            if (actor.canManage) {
                assertThat(domains).as(body(r)).contains("RESERVATION");
            } else {
                assertThat(domains).as("予約の欄を見せない: " + body(r)).doesNotContain("RESERVATION");
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: 本人・会員の操作は変わらない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-8: 本人・会員の操作は、どのロールでも結果が変わらない")
    class MemberOperations {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_WITH_PERMISSION", "DEPUTY_WITHOUT_PERMISSION",
                "MEMBER"})
        @DisplayName("予約の作成・本人の詳細・本人のキャンセル・有効メニューの閲覧・緊急休業の確認")
        void ownOperations(Actor actor) throws Exception {
            Long me = actors.get(actor);

            MvcResult created = perform(actor, json(post(base("reservations")),
                    "{\"reservationSlotId\":" + freeSlot + ",\"lineId\":" + line + "}"));
            assertThat(created.getResponse().getStatus()).as("作成: " + body(created)).isEqualTo(201);
            long reservationId = json(created).path("data").path("id").asLong();

            MvcResult detail = perform(actor, get(base("reservations/" + reservationId)));
            assertThat(detail.getResponse().getStatus()).as("本人の詳細: " + body(detail)).isEqualTo(200);

            MvcResult cancelled = perform(actor, json(post("/api/v1/reservations/" + reservationId + "/cancel"),
                    "{\"reason\":\"予定変更\"}"));
            assertThat(cancelled.getResponse().getStatus()).as("本人のキャンセル: " + body(cancelled)).isEqualTo(200);
            assertThat(json(cancelled).path("data").path("status").path("status").asText()).isEqualTo("CANCELLED");

            confirmationRepository.save(EmergencyClosureConfirmationEntity.builder().emergencyClosureId(closure)
                    .userId(me).reservationId(pendingReservation).appointmentAt(futureDate.atTime(10, 0)).build());
            em.flush();
            MvcResult confirmed = perform(actor, post(base("emergency-closures/" + closure + "/confirm")));
            assertThat(confirmed.getResponse().getStatus()).as("緊急休業の確認: " + body(confirmed)).isEqualTo(200);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 操作者・フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private Long createActor(Actor actor, String suffix) {
        Long id = insertUser("rsvmanage-" + actor.name().toLowerCase().replace('_', '-') + "-" + suffix);
        switch (actor) {
            case ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", team, null);
            }
            case DEPUTY_WITH_PERMISSION -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", team, null);
                MembershipTestHelper.grantTeamDeputyPermission(em, id, team, MANAGE_RESERVATIONS);
            }
            case DEPUTY_WITHOUT_PERMISSION -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", team, null);
            }
            case MEMBER -> MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, RoleKind.MEMBER);
            case OTHER_TEAM_ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", otherTeam, null);
            }
            case SYSTEM_ADMIN -> MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            case LEFT_DEPUTY_WITH_PERMISSION -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", team, null);
                MembershipTestHelper.grantTeamDeputyPermission(em, id, team, MANAGE_RESERVATIONS);
                em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                                + "WHERE user_id = :uid AND scope_type = 'TEAM' AND scope_id = :sid")
                        .setParameter("uid", id).setParameter("sid", team).executeUpdate();
            }
            case DEPUTY_WITH_OTHER_TEAM_PERMISSION -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", team, null);
                MembershipTestHelper.assignPermissionGroup(em, id, otherTeam, null, "DEPUTY_ADMIN",
                        MANAGE_RESERVATIONS);
            }
            case ROLE_ONLY_ADMIN -> MembershipTestHelper.insertUserRole(em, id, "ADMIN", team, null);
            default -> throw new IllegalStateException(actor.name());
        }
        return id;
    }

    private Long slot(Long teamId, Long lineId, LocalDate date, int hour, int capacity) {
        return slotRepository.save(ReservationSlotEntity.builder().teamId(teamId).lineId(lineId).title("枠")
                .slotDate(date).startTime(LocalTime.of(hour, 0)).endTime(LocalTime.of(hour + 1, 0))
                .capacity(capacity).build()).getId();
    }

    private Long reservation(Long teamId, Long slotId, Long lineId, Long userId, ReservationStatus status,
                             UUID groupId, boolean primary) {
        return reservationRepository.save(ReservationEntity.builder().teamId(teamId).userId(userId)
                .reservationSlotId(slotId).lineId(lineId).status(status).groupId(groupId).isGroupPrimary(primary)
                .build()).getId();
    }

    /** 連続 2 枠のグループ予約（代表行 1 行 + 従属行 1 行）。 */
    private UUID group(Long teamId, Long lineId, Long userId, ReservationStatus status, LocalDate date) {
        UUID groupId = UUID.randomUUID();
        Long first = slot(teamId, lineId, date, 10, 1);
        Long second = slot(teamId, lineId, date, 11, 1);
        em.createNativeQuery("UPDATE reservation_slots SET booked_count = 1, slot_status = 'FULL' WHERE id IN (:a, :b)")
                .setParameter("a", first).setParameter("b", second).executeUpdate();
        reservation(teamId, first, lineId, userId, status, groupId, true);
        reservation(teamId, second, lineId, userId, status, groupId, false);
        return groupId;
    }

    /** 予約モジュールをチームで有効にする（業務アラートは予約モジュールが有効なチームだけ予約を数える）。 */
    private void enableReservationModule() {
        long exists = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM module_definitions WHERE slug = 'reservation'")
                .getSingleResult()).longValue();
        if (exists == 0) {
            em.createNativeQuery("INSERT INTO module_definitions (name, slug, module_type, module_number, "
                            + "requires_paid_plan, trial_days, is_active, created_at, updated_at) "
                            + "VALUES ('reservation', 'reservation', 'OPTIONAL', 999, 0, 14, 1, NOW(), NOW())")
                    .executeUpdate();
        }
        em.createNativeQuery("INSERT INTO team_enabled_modules (team_id, module_id, is_enabled, is_grandfathered, "
                        + "trial_used, created_at, updated_at) "
                        + "SELECT :tid, md.id, 1, 0, 0, NOW(), NOW() FROM module_definitions md "
                        + "WHERE md.slug = 'reservation'")
                .setParameter("tid", team).executeUpdate();
        em.flush();
    }

    private void makePublic() {
        teamSettingRepository.findByTeamId(team).ifPresentOrElse(
                s -> em.createNativeQuery("UPDATE reservation_team_settings SET allow_public_reservation = 1 "
                        + "WHERE team_id = :t").setParameter("t", team).executeUpdate(),
                () -> teamSettingRepository.save(ReservationTeamSettingEntity.builder().teamId(team)
                        .allowPublicReservation(true).build()));
        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // DB の指紋（書き込み先の行の全列から作る。拒否で不変・成功で変化）
    // ═════════════════════════════════════════════════════════════════════

    private String fingerprint(Ep ep) {
        return fingerprintFor(ep, team);
    }

    private String otherTeamFingerprint(Ep ep) {
        return fingerprintFor(ep, otherTeam);
    }

    private String fingerprintFor(Ep ep, Long teamId) {
        em.flush();
        em.clear();
        return ep.tables.stream().map(table -> table + "=" + tableFingerprint(table, teamId))
                .collect(Collectors.joining(";"));
    }

    @SuppressWarnings("unchecked")
    private String tableFingerprint(String table, Long teamId) {
        List<String> columns = em.createNativeQuery("SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = :t ORDER BY ordinal_position")
                .setParameter("t", table).getResultList().stream().map(Object::toString).toList();
        assertThat(columns).as("テーブル %s の列", table).isNotEmpty();
        String concat = columns.stream().map(c -> "COALESCE(CAST(`" + c + "` AS CHAR), '∅')")
                .collect(Collectors.joining(", '|', "));
        String where = columns.contains("team_id")
                ? " WHERE team_id = " + teamId
                : " WHERE reservation_id IN (SELECT id FROM reservations WHERE team_id = " + teamId + ")";
        Object row = em.createNativeQuery("SELECT CONCAT(COUNT(*), ':', COALESCE(SUM(CRC32(CONCAT(" + concat
                + "))), 0)) FROM `" + table + "`" + where).getSingleResult();
        return String.valueOf(row);
    }

    private String settingsRow() {
        em.flush();
        em.clear();
        String settings = String.valueOf(em.createNativeQuery("SELECT CAST(COALESCE(MAX(CONCAT_WS('|', "
                        + "CAST(allow_public_reservation AS UNSIGNED), COALESCE(resource_name_type, '∅'), "
                        + "COALESCE(resource_name_custom, '∅'))), '∅') AS CHAR) "
                        + "FROM reservation_team_settings WHERE team_id = :t")
                .setParameter("t", team).getSingleResult());
        String policy = String.valueOf(em.createNativeQuery("SELECT CAST(COALESCE(MAX(CONCAT_WS('|', "
                        + "COALESCE(approval_mode, '∅'), COALESCE(cancel_deadline_hours, '∅'), "
                        + "COALESCE(remind_before_hours, '∅'), COALESCE(pending_expire_hours, '∅'))), '∅') AS CHAR) "
                        + "FROM reservation_policies WHERE team_id = :t")
                .setParameter("t", team).getSingleResult());
        return settings + "#" + policy;
    }

    @SuppressWarnings("unchecked")
    private String groupStatuses(UUID groupId) {
        em.flush();
        em.clear();
        return ((List<Object>) em.createNativeQuery("SELECT status FROM reservations WHERE team_id = :t AND "
                        + "group_id = UUID_TO_BIN(:g) ORDER BY is_group_primary DESC, id")
                .setParameter("t", team).setParameter("g", groupId.toString()).getResultList())
                .stream().map(Object::toString).collect(Collectors.joining(","));
    }

    // ═════════════════════════════════════════════════════════════════════
    // HTTP
    // ═════════════════════════════════════════════════════════════════════

    String base(String path) {
        return "/api/v1/teams/" + team + "/" + path;
    }

    MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, String body) {
        return builder.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder builder) throws Exception {
        return performAs(actors.get(actor), builder);
    }

    private MvcResult performAs(Long userId, MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult r = mockMvc.perform(builder.with(authentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())))).andReturn();
        em.flush();
        return r;
    }

    private void assertForbidden(MvcResult r, String label) throws Exception {
        assertThat(r.getResponse().getStatus()).as("%s の応答: %s", label, body(r)).isEqualTo(403);
        assertThat(errorOf(r).path("code").asText()).as(label).isEqualTo("COMMON_002");
    }

    private static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode json(MvcResult r) throws Exception {
        String content = body(r);
        return content.isEmpty() ? objectMapper.nullNode() : objectMapper.readTree(content);
    }

    private JsonNode errorOf(MvcResult r) throws Exception {
        return json(r).path("error");
    }

    private static Set<String> idsOf(JsonNode array) {
        Set<String> ids = new java.util.HashSet<>();
        array.forEach(n -> ids.add(n.path("id").asText()));
        return ids;
    }

    private Long insertUser(String key) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'RSVMANAGE', 'テスト', 'RSVMANAGE テスト', 'ACTIVE', "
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

    @AfterEach
    void removeCommittedTeam() {
        if (team == null || committedTeamName == null) {
            return;
        }
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        new TransactionTemplate(lifecycleTransactionManager).executeWithoutResult(status -> {
            var owned = em.createNativeQuery("SELECT id FROM teams WHERE id=:id AND name=:name")
                    .setParameter("id", team).setParameter("name", committedTeamName).getResultList();
            assertThat(owned).as("試験で確定したチームだけを片付ける").hasSize(1);
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", team);
            em.createNativeQuery("DELETE FROM teams WHERE id=:id AND name=:name")
                    .setParameter("id", team).setParameter("name", committedTeamName).executeUpdate();
        });
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('r-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

}
