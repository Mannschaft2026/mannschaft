package com.mannschaft.app.recruitment;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.recruitment.dto.CreateRecruitmentSubcategoryRequest;
import com.mannschaft.app.recruitment.entity.RecruitmentCategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentSubcategoryEntity;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltySettingService;
import com.mannschaft.app.recruitment.service.RecruitmentSubcategoryService;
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

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("募集の管理設定とチーム・組織の論理削除の競合（実 MySQL）")
class RecruitmentSettingsScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {

    private static final int ORIGINAL_THRESHOLD = 1;
    private static final int UPDATED_THRESHOLD = 4;
    private static final String SUBCATEGORY_NAME = "募集設定の競合試験";

    @PersistenceContext private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RecruitmentPenaltySettingService penaltySettings;
    @Autowired private RecruitmentSubcategoryService subcategories;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;

    private Fixture fixture;

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cases")
    @DisplayName("認可後に親の削除が先行すると設定を保存しない")
    void 削除先行では設定を保存しない(RecruitmentScopeType type, Write write) {
        fixture = prepare(type, write);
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
                            ex -> assertThat(ex.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        }
        assertThat(deletionRan).as("認可後・設定保存前に別取引で削除が確定した").isTrue();
        assertParentDeleted();
        assertPersistence(write, false);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cases")
    @DisplayName("設定保存が先行すると削除は親の共通ロックで待つ")
    void 保存先行では設定の確定を削除が待つ(RecruitmentScopeType type, Write write) throws Exception {
        fixture = prepare(type, write);
        try (var executor = Executors.newFixedThreadPool(2)) {
            ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> write.isDml(sql.stripLeading()), () -> runWrite(write), this::deleteParent);
        }
        assertParentDeleted();
        assertPersistence(write, true);
    }

    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of(RecruitmentScopeType.TEAM, Write.CREATE_PENALTY_SETTING),
                Arguments.of(RecruitmentScopeType.TEAM, Write.UPDATE_PENALTY_SETTING),
                Arguments.of(RecruitmentScopeType.ORGANIZATION, Write.CREATE_PENALTY_SETTING),
                Arguments.of(RecruitmentScopeType.ORGANIZATION, Write.UPDATE_PENALTY_SETTING),
                Arguments.of(RecruitmentScopeType.TEAM, Write.CREATE_SUBCATEGORY),
                Arguments.of(RecruitmentScopeType.TEAM, Write.ARCHIVE_SUBCATEGORY));
    }

    private Object runWrite(Write write) {
        return switch (write) {
            case CREATE_PENALTY_SETTING, UPDATE_PENALTY_SETTING -> penaltySettings.upsertSetting(
                    fixture.type(), fixture.scopeId(), fixture.actorId(),
                    true, UPDATED_THRESHOLD, 90, 30, PenaltyApplyScope.THIS_SCOPE_ONLY, false, 7);
            case CREATE_SUBCATEGORY -> subcategories.create(fixture.type(), fixture.scopeId(), fixture.actorId(),
                    new CreateRecruitmentSubcategoryRequest(fixture.categoryId(), SUBCATEGORY_NAME, 1));
            case ARCHIVE_SUBCATEGORY -> {
                subcategories.archive(fixture.subcategoryId(), fixture.type(), fixture.scopeId(), fixture.actorId());
                yield null;
            }
        };
    }

    private Fixture prepare(RecruitmentScopeType type, Write write) {
        return new TransactionTemplate(transactionManager).execute(tx -> {
            boolean team = type == RecruitmentScopeType.TEAM;
            String slug = "recruit-life-" + UUID.randomUUID().toString().substring(0, 16);
            Long scope = team ? TeamOrgFixtureHelper.insertTeam(em, "募集設定競合試験", slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, "募集設定競合試験", slug);
            UserEntity actor = UserEntity.builder().email(slug + "@example.com")
                    .lastName("募集設定").firstName("競合試験").displayName("募集設定競合試験")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
            em.persist(actor);
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            MembershipTestHelper.insertMembership(em, actor.getId(), ScopeType.valueOf(type.name()), scope, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor.getId(), "ADMIN", team ? scope : null, team ? null : scope);

            return switch (write) {
                case CREATE_PENALTY_SETTING -> new Fixture(type, scope, actor.getId(), slug, null, null);
                case UPDATE_PENALTY_SETTING -> {
                    var setting = RecruitmentPenaltySettingEntity.builder().scopeType(type).scopeId(scope).build();
                    setting.update(false, ORIGINAL_THRESHOLD, 90, 30, PenaltyApplyScope.THIS_SCOPE_ONLY, false, 7);
                    em.persist(setting);
                    yield new Fixture(type, scope, actor.getId(), slug, null, null);
                }
                case CREATE_SUBCATEGORY, ARCHIVE_SUBCATEGORY -> {
                    RecruitmentCategoryEntity category = RecruitmentCategoryEntity.builder().code(slug)
                            .nameI18nKey(slug).defaultParticipationType(RecruitmentParticipationType.INDIVIDUAL)
                            .displayOrder(1).isActive(true).build();
                    em.persist(category);
                    Long subcategoryId = null;
                    if (write == Write.ARCHIVE_SUBCATEGORY) {
                        RecruitmentSubcategoryEntity subcategory = RecruitmentSubcategoryEntity.builder()
                                .scopeType(type).scopeId(scope).createdBy(actor.getId())
                                .categoryId(category.getId()).name(SUBCATEGORY_NAME).displayOrder(1).build();
                        em.persist(subcategory);
                        subcategoryId = subcategory.getId();
                    }
                    yield new Fixture(type, scope, actor.getId(), slug, category.getId(), subcategoryId);
                }
            };
        });
    }

    private void deleteParent() {
        if (fixture.type() == RecruitmentScopeType.TEAM) {
            teams.deleteTeam(fixture.scopeId(), fixture.actorId());
        } else {
            organizations.deleteOrganization(fixture.scopeId(), fixture.actorId());
        }
    }

    private void assertParentDeleted() {
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ?", Boolean.class, fixture.scopeId(), fixture.slug())).isTrue();
    }

    private void assertPersistence(Write write, boolean saved) {
        switch (write) {
            case CREATE_PENALTY_SETTING, UPDATE_PENALTY_SETTING -> {
                List<Integer> thresholds = jdbc.queryForList("""
                        SELECT threshold_count FROM recruitment_penalty_settings WHERE scope_type = ? AND scope_id = ?
                        """, Integer.class, fixture.type().name(), fixture.scopeId());
                if (saved) {
                    assertThat(thresholds).containsExactly(UPDATED_THRESHOLD);
                } else if (write == Write.UPDATE_PENALTY_SETTING) {
                    assertThat(thresholds).containsExactly(ORIGINAL_THRESHOLD);
                } else {
                    assertThat(thresholds).isEmpty();
                }
            }
            case CREATE_SUBCATEGORY -> assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM recruitment_subcategories
                    WHERE scope_type = ? AND scope_id = ? AND category_id = ? AND name = ? AND deleted_at IS NULL
                    """, Integer.class, fixture.type().name(), fixture.scopeId(), fixture.categoryId(), SUBCATEGORY_NAME))
                    .isEqualTo(saved ? 1 : 0);
            case ARCHIVE_SUBCATEGORY -> assertThat(jdbc.queryForObject("""
                    SELECT deleted_at IS NOT NULL FROM recruitment_subcategories WHERE id = ?
                    """, Boolean.class, fixture.subcategoryId())).isEqualTo(saved);
        }
    }

    @AfterEach
    void 試験で作った行を片付ける() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            jdbc.update("DELETE FROM recruitment_penalty_settings WHERE scope_type = ? AND scope_id = ?",
                    fixture.type().name(), fixture.scopeId());
            if (fixture.categoryId() != null) {
                jdbc.update("DELETE FROM recruitment_subcategories WHERE scope_type = ? AND scope_id = ? AND category_id = ?",
                        fixture.type().name(), fixture.scopeId(), fixture.categoryId());
                jdbc.update("DELETE FROM recruitment_categories WHERE id = ? AND code = ?",
                        fixture.categoryId(), fixture.slug());
            }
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
        CREATE_PENALTY_SETTING("insert into recruitment_penalty_settings"),
        UPDATE_PENALTY_SETTING("update recruitment_penalty_settings"),
        CREATE_SUBCATEGORY("insert into recruitment_subcategories"),
        ARCHIVE_SUBCATEGORY("update recruitment_subcategories");

        private final String sqlPrefix;

        Write(String sqlPrefix) {
            this.sqlPrefix = sqlPrefix;
        }

        boolean isDml(String sql) {
            return sql.startsWith(sqlPrefix);
        }
    }

    private record Fixture(RecruitmentScopeType type, Long scopeId, Long actorId, String slug,
                           Long categoryId, Long subcategoryId) {
        String parentTable() {
            return type == RecruitmentScopeType.TEAM ? "teams" : "organizations";
        }

        String scopeColumn() {
            return type == RecruitmentScopeType.TEAM ? "team_id" : "organization_id";
        }
    }
}
