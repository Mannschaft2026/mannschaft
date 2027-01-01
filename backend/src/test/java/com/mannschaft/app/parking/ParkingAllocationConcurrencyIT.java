package com.mannschaft.app.parking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.parking.entity.ParkingApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingSettingsEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261124-2331 の承認・手動割当の並行実行とコミット境界を実 MySQL で検証する。
 * fixture はコミットし、試験専用の行だけを後で削除する。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ParkingAllocationConcurrencyIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private Fixture fixture;

    @BeforeEach
    void 用意する() {
        fixture = transactions().execute(status -> {
            TeamEntity team = TeamEntity.builder().name("駐車区画確定試験")
                    .slug("parking-race-" + UUID.randomUUID().toString().substring(0, 12))
                    .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false).build();
            em.persist(team);
            long admin = user(team.getId());
            long first = user(team.getId());
            long second = user(team.getId());
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team.getId(), null);
            long firstSpace = space(team.getId(), admin, "A-01");
            long secondSpace = space(team.getId(), admin, "A-02");
            return new Fixture(team.getId(), admin, first, second, firstSpace, secondSpace,
                    vehicle(first), vehicle(second));
        });
    }

    @AfterEach
    void 所有する試験データだけを片付ける() {
        if (fixture == null) {
            return;
        }
        Fixture f = fixture;
        transactions().executeWithoutResult(status -> {
            jdbc.update("DELETE FROM parking_assignments WHERE space_id IN (?, ?)", f.firstSpace(), f.secondSpace());
            jdbc.update("DELETE FROM parking_applications WHERE space_id IN (?, ?)", f.firstSpace(), f.secondSpace());
            jdbc.update("DELETE FROM parking_settings WHERE scope_type = 'TEAM' AND scope_id = ?", f.team());
            jdbc.update("DELETE FROM parking_spaces WHERE id IN (?, ?)", f.firstSpace(), f.secondSpace());
            jdbc.update("DELETE FROM registered_vehicles WHERE user_id IN (?, ?)", f.firstUser(), f.secondUser());
            jdbc.update("DELETE FROM notifications WHERE user_id IN (?, ?)", f.firstUser(), f.secondUser());
            jdbc.update("DELETE FROM memberships WHERE user_id IN (?, ?, ?)", f.admin(), f.firstUser(), f.secondUser());
            jdbc.update("DELETE FROM user_roles WHERE user_id IN (?, ?, ?)", f.admin(), f.firstUser(), f.secondUser());
            jdbc.update("DELETE FROM teams WHERE id = ?", f.team());
            jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)", f.admin(), f.firstUser(), f.secondUser());
        });
    }

    @Test
    void 同一区画の同時承認は一件だけ確定し当事者ごとに一度だけ通知する() throws Exception {
        Fixture f = fixture;
        jdbc.update("UPDATE users SET locale = 'en' WHERE id = ?", f.firstUser());
        long first = application(f.firstSpace(), f.firstUser(), f.firstVehicle());
        long second = application(f.firstSpace(), f.secondUser(), f.secondVehicle());

        MvcResult conflict = compete(first, () -> approve(second));

        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertWinner(f.firstSpace(), f.firstUser(), f.firstVehicle());
        assertThat(applicationStatus(first)).isEqualTo("APPROVED");
        assertThat(applicationStatus(second)).isEqualTo("REJECTED");
        awaitNotifications(first, second);
        assertThat(notificationTitle(f.firstUser(), first)).isEqualTo("Your parking application was approved");
        assertThat(notificationTitle(f.secondUser(), second)).isEqualTo("駐車区画の申請が却下されました");
    }

    @Test
    void 申請承認と手動割当が同じ区画で競合しても二重割当しない() throws Exception {
        Fixture f = fixture;
        long first = application(f.firstSpace(), f.firstUser(), f.firstVehicle());

        MvcResult conflict = compete(first, () -> manualAssign(f.firstSpace(), f.secondUser(), f.secondVehicle()));

        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertWinner(f.firstSpace(), f.firstUser(), f.firstVehicle());
        assertThat(applicationStatus(first)).isEqualTo("APPROVED");
        awaitNotifications(first, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 別区画の同時承認でも利用数上限と同一車両の制約を守る(boolean sameVehicle) throws Exception {
        Fixture f = fixture;
        // 同じ車両の競合では区画数を2件まで許可し、車両の制約単独で衝突するようにする。
        if (sameVehicle) {
            transactions().executeWithoutResult(status -> em.persist(ParkingSettingsEntity.builder()
                    .scopeType("TEAM").scopeId(f.team()).maxSpacesPerUser(2).build()));
        }
        long first = application(f.firstSpace(), f.firstUser(), f.firstVehicle());
        long secondVehicle = sameVehicle ? f.firstVehicle()
                : transactions().execute(status -> vehicle(f.firstUser()));
        long second = application(f.secondSpace(), f.firstUser(), secondVehicle);

        MvcResult conflict = compete(first, () -> approve(second));

        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertThat(json.readTree(conflict.getResponse().getContentAsString()).path("error").path("code").asText())
                .isEqualTo(sameVehicle ? "PARKING_040" : "PARKING_039");
        assertWinner(f.firstSpace(), f.firstUser(), f.firstVehicle());
        assertThat(activeUsers(f.secondSpace())).isEmpty();
        assertThat(spaceStatus(f.secondSpace())).isEqualTo("VACANT");
        assertThat(applicationStatus(first)).isEqualTo("APPROVED");
        assertThat(applicationStatus(second)).isEqualTo("PENDING");
        awaitNotifications(first, null);
    }

    @Test
    void 確定処理のフラッシュ後に中断すると割当と審査状態と通知が残らない() {
        Fixture f = fixture;
        long first = application(f.firstSpace(), f.firstUser(), f.firstVehicle());
        long second = application(f.firstSpace(), f.secondUser(), f.secondVehicle());

        transactions().executeWithoutResult(status -> {
            assertThat(approve(first).getResponse().getStatus()).isEqualTo(200);
            em.flush();
            assertWinner(f.firstSpace(), f.firstUser(), f.firstVehicle());
            assertThat(applicationStatus(second)).isEqualTo("REJECTED");
            assertThat(notifications()).isEmpty();
            status.setRollbackOnly();
        });

        assertThat(activeUsers(f.firstSpace())).isEmpty();
        assertThat(spaceStatus(f.firstSpace())).isEqualTo("VACANT");
        assertThat(applicationStatus(first)).isEqualTo("PENDING");
        assertThat(applicationStatus(second)).isEqualTo("PENDING");
        assertThat(notifications()).isEmpty();

        assertThat(approve(second).getResponse().getStatus()).isEqualTo(200);
        assertWinner(f.firstSpace(), f.secondUser(), f.secondVehicle());
        awaitNotifications(second, first);
    }

    private MvcResult compete(long firstApplication, Callable<MvcResult> contender) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var second = transactions().execute(status -> {
                assertThat(approve(firstApplication).getResponse().getStatus()).isEqualTo(200);
                em.flush();
                long owner = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                var future = executor.submit(contender);
                // 最初の確定を未コミットで保持し、次の要求がそのトランザクションを待つまで解放しない。
                await("駐車区画確定処理のロック待ち")
                        .atMost(Duration.ofSeconds(25))
                        .failFast("最初の確定がコミットされる前に競合する要求が完了した", future::isDone)
                        .until(() -> jdbc.queryForObject("""
                                SELECT COUNT(*)
                                FROM performance_schema.data_lock_waits waits
                                JOIN performance_schema.threads blocker
                                  ON blocker.THREAD_ID = waits.BLOCKING_THREAD_ID
                                WHERE blocker.PROCESSLIST_ID = ?
                                """, Long.class, owner) > 0);
                return future;
            });
            return second.get(25, TimeUnit.SECONDS);
        }
    }

    private MvcResult approve(long applicationId) {
        String path = base() + "/applications/" + applicationId + "/approve";
        return request(patch(path).servletPath(path));
    }

    private MvcResult manualAssign(long spaceId, long userId, long vehicleId) {
        String path = base() + "/spaces/" + spaceId + "/assign";
        return request(post(path).servletPath(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("userId", userId).put("vehicleId", vehicleId).toString()));
    }

    private MvcResult request(MockHttpServletRequestBuilder request) {
        var actor = new UsernamePasswordAuthenticationToken(String.valueOf(fixture.admin()), null, List.of());
        try {
            return mvc.perform(request.with(authentication(actor))).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("駐車区画の HTTP 要求に失敗した", failure);
        }
    }

    private String base() {
        return "/api/v1/teams/" + fixture.team() + "/parking";
    }

    private String notificationTitle(long userId, long applicationId) {
        return jdbc.queryForObject("SELECT title FROM notifications "
                        + "WHERE user_id = ? AND source_type = 'PARKING_APPLICATION' AND source_id = ?",
                String.class, userId, applicationId);
    }

    private void assertWinner(long spaceId, long userId, long vehicleId) {
        assertThat(activeUsers(spaceId)).containsExactly(userId);
        assertThat(jdbc.queryForObject(
                "SELECT vehicle_id FROM parking_assignments WHERE space_id = ? AND released_at IS NULL",
                Long.class, spaceId)).isEqualTo(vehicleId);
        assertThat(spaceStatus(spaceId)).isEqualTo("OCCUPIED");
    }

    private List<Long> activeUsers(long spaceId) {
        return jdbc.queryForList(
                "SELECT user_id FROM parking_assignments WHERE space_id = ? AND released_at IS NULL",
                Long.class, spaceId);
    }

    private String spaceStatus(long spaceId) {
        return jdbc.queryForObject("SELECT status FROM parking_spaces WHERE id = ?", String.class, spaceId);
    }

    private String applicationStatus(long applicationId) {
        return jdbc.queryForObject("SELECT status FROM parking_applications WHERE id = ?", String.class, applicationId);
    }

    private List<NotificationRow> notifications() {
        return jdbc.query("""
                SELECT user_id, notification_type, source_id
                FROM notifications
                WHERE user_id IN (?, ?) AND source_type = 'PARKING_APPLICATION'
                """, (rs, row) -> new NotificationRow(rs.getLong(1), rs.getString(2), rs.getLong(3)),
                fixture.firstUser(), fixture.secondUser());
    }

    private void awaitNotifications(long approved, Long rejected) {
        NotificationRow approval = expectedNotification("PARKING_APPLICATION_APPROVED", approved);
        List<NotificationRow> expected = rejected == null ? List.of(approval)
                : List.of(approval, expectedNotification("PARKING_APPLICATION_REJECTED", rejected));
        await("確定後の駐車区画審査通知").atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> assertThat(notifications()).containsExactlyInAnyOrderElementsOf(expected));
    }

    private NotificationRow expectedNotification(String type, long applicationId) {
        long userId = jdbc.queryForObject("SELECT user_id FROM parking_applications WHERE id = ?",
                Long.class, applicationId);
        return new NotificationRow(userId, type, applicationId);
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(transactionManager);
    }

    private long user(long teamId) {
        UserEntity entity = UserEntity.builder()
                .email("parking-race-" + UUID.randomUUID() + "@example.com")
                .lastName("駐車場").firstName("試験").displayName("駐車区画確定試験")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                .build();
        em.persist(entity);
        MembershipTestHelper.insertMembership(em, entity.getId(), ScopeType.TEAM, teamId, RoleKind.MEMBER);
        return entity.getId();
    }

    private long space(long teamId, long admin, String number) {
        ParkingSpaceEntity entity = ParkingSpaceEntity.builder()
                .scopeType("TEAM").scopeId(teamId).spaceNumber(number).spaceType(SpaceType.INDOOR)
                .applicationStatus(ApplicationStatus.ACCEPTING).allocationMethod(AllocationMethod.FIRST_COME)
                .createdBy(admin).build();
        em.persist(entity);
        return entity.getId();
    }

    private long vehicle(long userId) {
        String plate = UUID.randomUUID().toString();
        RegisteredVehicleEntity entity = RegisteredVehicleEntity.builder()
                .userId(userId).vehicleType(VehicleType.CAR).plateNumberHash(plate)
                .plateNumber(plate.getBytes(StandardCharsets.US_ASCII)).build();
        em.persist(entity);
        return entity.getId();
    }

    private long application(long spaceId, long userId, long vehicleId) {
        return transactions().execute(status -> {
            ParkingApplicationEntity entity = ParkingApplicationEntity.builder()
                    .spaceId(spaceId).userId(userId).vehicleId(vehicleId).build();
            em.persist(entity);
            return entity.getId();
        });
    }

    private record NotificationRow(long userId, String type, long applicationId) {
    }

    private record Fixture(long team, long admin, long firstUser, long secondUser,
                           long firstSpace, long secondSpace, long firstVehicle, long secondVehicle) {
    }
}
