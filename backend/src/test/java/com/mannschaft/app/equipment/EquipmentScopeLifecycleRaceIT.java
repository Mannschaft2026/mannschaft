package com.mannschaft.app.equipment;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.equipment.dto.AssignEquipmentRequest;
import com.mannschaft.app.equipment.dto.CreateEquipmentItemRequest;
import com.mannschaft.app.equipment.dto.UpdateEquipmentItemRequest;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.service.EquipmentAssignmentService;
import com.mannschaft.app.equipment.service.EquipmentItemService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("備品保存とチーム・組織の論理削除の競合（実 MySQL）")
class EquipmentScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {

    private static final String ORIGINAL_NAME = "競合試験の備品";
    private static final String UPDATED_NAME = "更新後の競合試験備品";

    @PersistenceContext private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EquipmentItemService items;
    @Autowired private EquipmentAssignmentService assignments;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;

    private Fixture fixture;

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cases")
    @DisplayName("削除先行では保存しない")
    void 削除先行では保存しない(EquipmentScopeType type, Write write) {
        fixture = prepare(type);
        AtomicBoolean deletionRan = new AtomicBoolean();
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String normalized = sql.stripLeading().toLowerCase(Locale.ROOT);
            if ((normalized.startsWith("insert into scope_lifecycle_locks") || write.isDml(normalized))
                    && deletionRan.compareAndSet(false, true)) {
                TransactionTemplate deletion = new TransactionTemplate(transactionManager);
                deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                deletion.executeWithoutResult(tx -> deleteParent());
            }
        })) {
            assertThatThrownBy(() -> runWrite(write))
                    .isInstanceOfSatisfying(BusinessException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo(EquipmentErrorCode.ITEM_NOT_FOUND));
        }
        assertThat(deletionRan).isTrue();
        assertThat(ownsDeletedScope()).isTrue();
        assertPersistence(write, false);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cases")
    @DisplayName("保存先行では削除が共通行を待ち保存後に確定する")
    void 保存先行では削除が共通行を待つ(EquipmentScopeType type, Write write) throws Exception {
        fixture = prepare(type);
        try (var executor = Executors.newFixedThreadPool(2)) {
            ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> write.isDml(sql.stripLeading()), () -> runWrite(write), this::deleteParent);
        }
        assertThat(ownsDeletedScope()).isTrue();
        assertPersistence(write, true);
    }

    static Stream<Arguments> cases() {
        return Arrays.stream(EquipmentScopeType.values()).flatMap(
                type -> Arrays.stream(Write.values()).map(write -> Arguments.of(type, write)));
    }

    private Object runWrite(Write write) {
        boolean team = fixture.type() == EquipmentScopeType.TEAM;
        Long scope = fixture.scopeId();
        Long actor = fixture.actorId();
        Long item = fixture.itemId();
        return switch (write) {
            case CREATE -> {
                var request = new CreateEquipmentItemRequest(
                        UPDATED_NAME, null, null, 1, null, null, null, false);
                yield team ? items.createForTeam(scope, actor, request)
                        : items.createForOrganization(scope, actor, request);
            }
            case UPDATE -> {
                var request = new UpdateEquipmentItemRequest(
                        UPDATED_NAME, null, null, 2, null, null, null, false, null);
                yield team ? items.updateForTeam(scope, item, actor, request)
                        : items.updateForOrganization(scope, item, actor, request);
            }
            case ASSIGN -> {
                var request = new AssignEquipmentRequest(actor, 1, null, null);
                yield team ? assignments.assignForTeam(scope, item, actor, request)
                        : assignments.assignForOrganization(scope, item, actor, request);
            }
        };
    }

    private Fixture prepare(EquipmentScopeType type) {
        return new TransactionTemplate(transactionManager).execute(tx -> {
            boolean team = type == EquipmentScopeType.TEAM;
            String suffix = UUID.randomUUID().toString().substring(0, 16);
            String slug = "eq-race-" + suffix;
            Long scope = team ? TeamOrgFixtureHelper.insertTeam(em, "備品競合試験", slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, "備品競合試験", slug);
            UserEntity actor = UserEntity.builder().email(slug + "@example.com")
                    .lastName("備品").firstName("競合試験").displayName("備品競合試験")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
            em.persist(actor);
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            MembershipTestHelper.insertMembership(em, actor.getId(), ScopeType.valueOf(type.name()), scope, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor.getId(), "ADMIN", team ? scope : null, team ? null : scope);
            EquipmentItemEntity item = EquipmentItemEntity.builder()
                    .teamId(team ? scope : null).organizationId(team ? null : scope)
                    .qrCode(slug).name(ORIGINAL_NAME).quantity(2).build();
            em.persist(item);
            return new Fixture(type, scope, actor.getId(), item.getId(), slug);
        });
    }

    private void deleteParent() {
        if (fixture.type() == EquipmentScopeType.TEAM) {
            teams.deleteTeam(fixture.scopeId(), fixture.actorId());
        } else {
            organizations.deleteOrganization(fixture.scopeId(), fixture.actorId());
        }
    }

    private boolean ownsDeletedScope() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ?", Boolean.class, fixture.scopeId(), fixture.slug()));
    }

    private void assertPersistence(Write write, boolean saved) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM equipment_items WHERE " + fixture.scopeColumn() + " = ?",
                Integer.class, fixture.scopeId())).isEqualTo(write == Write.CREATE && saved ? 2 : 1);
        assertThat(jdbc.queryForObject("SELECT name FROM equipment_items WHERE id = ?", String.class, fixture.itemId()))
                .isEqualTo(write == Write.UPDATE && saved ? UPDATED_NAME : ORIGINAL_NAME);
        int expectedAssignments = write == Write.ASSIGN && saved ? 1 : 0;
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM equipment_assignments WHERE equipment_item_id = ?",
                Integer.class, fixture.itemId())).isEqualTo(expectedAssignments);
        assertThat(jdbc.queryForObject("SELECT assigned_quantity FROM equipment_items WHERE id = ?",
                Integer.class, fixture.itemId())).isEqualTo(expectedAssignments);
    }

    @AfterEach
    void 試験で作った行を片付ける() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            jdbc.update("DELETE FROM equipment_assignments WHERE equipment_item_id = ?", fixture.itemId());
            jdbc.update("DELETE FROM equipment_items WHERE " + fixture.scopeColumn() + " = ?", fixture.scopeId());
            jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.scopeColumn() + " = ?",
                    fixture.actorId(), fixture.scopeId());
            jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                    fixture.actorId(), fixture.type().name(), fixture.scopeId());
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.type().name(), fixture.scopeId());
            jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                    fixture.scopeId(), fixture.slug());
            jdbc.update("DELETE FROM users WHERE id = ?", fixture.actorId());
        });
    }

    private enum Write {
        CREATE("insert into equipment_items"), UPDATE("update equipment_items"), ASSIGN("insert into equipment_assignments");

        private final String sqlPrefix;

        Write(String sqlPrefix) {
            this.sqlPrefix = sqlPrefix;
        }

        boolean isDml(String sql) {
            return sql.startsWith(sqlPrefix);
        }
    }

    private record Fixture(EquipmentScopeType type, Long scopeId, Long actorId, Long itemId, String slug) {
        String parentTable() {
            return type == EquipmentScopeType.TEAM ? "teams" : "organizations";
        }

        String scopeColumn() {
            return type == EquipmentScopeType.TEAM ? "team_id" : "organization_id";
        }
    }
}
