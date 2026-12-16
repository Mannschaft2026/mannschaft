package com.mannschaft.app.school;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.school.entity.AttendanceRequirementEvaluationEntity;
import com.mannschaft.app.school.entity.AttendanceRequirementEvaluationEntity.EvaluationStatus;
import com.mannschaft.app.school.entity.AttendanceRequirementRuleEntity;
import com.mannschaft.app.school.entity.ClassHomeroomEntity;
import com.mannschaft.app.school.entity.RequirementCategory;
import com.mannschaft.app.school.entity.StudentAttendanceSummaryEntity;
import com.mannschaft.app.school.repository.AttendanceRequirementEvaluationRepository;
import com.mannschaft.app.school.repository.AttendanceRequirementRuleRepository;
import com.mannschaft.app.school.repository.ClassHomeroomRepository;
import com.mannschaft.app.school.repository.StudentAttendanceSummaryRepository;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT;
import com.mannschaft.app.support.test.scopecontent.RoleOnlyAdminSupport;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * CMP-261124-0159 PR-W3: 学校出欠（school）の親チーム上限 Matrix IT（AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/school.yaml}。非公開チームで、閲覧権（V）・日次登録権（R）の経路は ADMIN / DEPUTY_ADMIN が
 * 本戦役前どおり 2xx（MEMBER は既存の追加認可どおり 403）、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答。
 * 担任名簿・ロールだけで通る経路（在籍を失った元管理者・サポーター在籍の担任）にも上限を AND することを個別テストで確かめる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W3 school の親チーム上限 Matrix IT")
class SchoolScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final short ACADEMIC_YEAR = 2025;

    @Autowired private AttendanceRequirementRuleRepository ruleRepository;
    @Autowired private StudentAttendanceSummaryRepository summaryRepository;
    @Autowired private AttendanceRequirementEvaluationRepository evaluationRepository;
    @Autowired private ClassHomeroomRepository homeroomRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long ruleId;
    private Long summaryId;
    private Long evaluationId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "school.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@evaluation" -> String.valueOf(evaluationId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long student = fx.user(Actor.MEMBER);
        ruleId = ruleRepository.save(AttendanceRequirementRuleEntity.builder()
                .teamId(fx.teamId).academicYear(ACADEMIC_YEAR)
                .category(RequirementCategory.GRADE_PROMOTION).name("上限試練の規程")
                .minAttendanceRate(new BigDecimal("80.00"))
                .effectiveFrom(LocalDate.now().minusDays(1)).build()).getId();
        summaryId = summaryRepository.save(StudentAttendanceSummaryEntity.builder()
                .teamId(fx.teamId).studentUserId(student).termId(null).academicYear(ACADEMIC_YEAR)
                .periodFrom(LocalDate.of(2025, 4, 1)).periodTo(LocalDate.of(2025, 4, 30))
                .totalSchoolDays((short) 100).presentDays((short) 90).absentDays((short) 10)
                .attendanceRate(new BigDecimal("90.00")).build()).getId();
        evaluationId = evaluationRepository.save(AttendanceRequirementEvaluationEntity.builder()
                .requirementRuleId(ruleId).studentUserId(student).summaryId(summaryId)
                .status(EvaluationStatus.VIOLATION).currentAttendanceRate(new BigDecimal("75.00"))
                .remainingAllowedAbsences(0).evaluatedAt(LocalDateTime.now().minusDays(1)).build()).getId();
    }

    @org.junit.jupiter.api.AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM class_homerooms WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            evaluationRepository.deleteById(evaluationId);
            summaryRepository.deleteById(summaryId);
            ruleRepository.deleteById(ruleId);
        });
    }

    @Test
    @DisplayName("school の全読み取り経路（経路台帳 R-school-1〜16）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(
                Set.of("R-school-1", "R-school-2", "R-school-3", "R-school-4", "R-school-5", "R-school-6",
                        "R-school-7", "R-school-8", "R-school-9", "R-school-10", "R-school-11", "R-school-12",
                        "R-school-13", "R-school-14", "R-school-15", "R-school-16"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("権限判定 API（R-school-3）: 非公開チームでは ADMIN / DEPUTY_ADMIN だけ閲覧・登録が true。在籍を失った元管理者は全項目 false、公開チームなら従来どおり true")
    void 権限判定は上限を越える者に全項目falseを返す() throws Exception {
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            String path = "/api/v1/teams/" + fixture.teamId + "/attendance/permissions";
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN)) {
                assertThat(permissions(path, fixture.user(actor))).as("%s は閲覧・登録できる", actor)
                        .containsExactly(true, true, true);
            }
            for (Actor actor : List.of(Actor.MEMBER, Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER,
                    Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
                assertThat(permissions(path, fixture.user(actor))).as("%s は全項目 false", actor)
                        .containsExactly(false, false, false);
            }
            assertThat(permissions(path, roleOnly)).as("在籍なしの元管理者は非公開チームで全項目 false")
                    .containsExactly(false, false, false);
            setTeamVisibility("SUPPORTERS_AND_ABOVE");
            assertThat(permissions(path, roleOnly)).as("公開チームでは従来どおり（ロールだけで true）")
                    .containsExactly(true, true, true);
        } finally {
            setTeamVisibility("MEMBERS_AND_ABOVE");
            new TransactionTemplate(tm).executeWithoutResult(t -> RoleOnlyAdminSupport.delete(em, roleOnly));
        }
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者は、閲覧権（日次出欠）・日次登録権（朝点呼候補）・規程一覧・担任一覧でも部外者と同一応答")
    void 在籍なしの元管理者は学校出欠を読めない() throws Exception {
        Long roleOnly = new TransactionTemplate(tm).execute(t -> RoleOnlyAdminSupport.create(em, fixture.teamId));
        try {
            String base = "/api/v1/teams/" + fixture.teamId;
            for (String suffix : List.of("/attendance/daily?date=2026-04-10",
                    "/attendance/daily/start-candidates?date=2026-04-10", "/homerooms?academicYear=2025",
                    "/attendance/requirements/evaluations/" + evaluationId + "/disclosure-history")) {
                Response admin = RoleOnlyAdminSupport.getAs(mvc, objectMapper, base + suffix, fixture.user(Actor.ADMIN));
                Response actual = RoleOnlyAdminSupport.getAs(mvc, objectMapper, base + suffix, roleOnly);
                Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, base + suffix,
                        fixture.user(Actor.OUTSIDER));
                assertThat(admin.status()).as("%s 現役の ADMIN は本戦役前どおり読める: %s", suffix, admin).isBetween(200, 299);
                assertThat(isRejection(outsider)).as(suffix).isTrue();
                assertThat(sameAsOutsider(actual, outsider)).as("%s 在籍なしの元管理者は部外者と同一応答: actual=%s outsider=%s",
                        suffix, actual, outsider).isTrue();
            }
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> RoleOnlyAdminSupport.delete(em, roleOnly));
        }
    }

    @Test
    @DisplayName("担任名簿に載るサポーター在籍者（是正前データ）は、非公開チームでは部外者と同一応答、公開チームでは従来どおり読める。正式メンバーの担任は読める")
    void 担任名簿の高速パスにも上限をかける() throws Exception {
        LocalDate today = LocalDate.now();
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.persist(ClassHomeroomEntity.builder().teamId(fixture.teamId)
                    .homeroomTeacherUserId(fixture.user(Actor.SUPPORTER)).academicYear(today.getYear())
                    .effectiveFrom(today.minusDays(1)).createdBy(fixture.user(Actor.ADMIN)).build());
            em.flush();
        });
        String path = "/api/v1/teams/" + fixture.teamId + "/attendance/daily?date=" + today;
        Response outsider = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
        assertThat(isRejection(outsider)).isTrue();
        Response supporter = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.SUPPORTER));
        assertThat(sameAsOutsider(supporter, outsider)).as("非公開チームではサポーター在籍の担任も部外者と同一応答: %s", supporter)
                .isTrue();
        try {
            setTeamVisibility("SUPPORTERS_AND_ABOVE");
            Response publicTeam = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, fixture.user(Actor.SUPPORTER));
            assertThat(publicTeam.status()).as("公開チームでは従来どおり読める: %s", publicTeam).isBetween(200, 299);
        } finally {
            setTeamVisibility("MEMBERS_AND_ABOVE");
        }
    }

    /** {@code [canView, canRecordDaily, canRecordPeriod]}。 */
    private List<Boolean> permissions(String path, Long userId) throws Exception {
        Response r = RoleOnlyAdminSupport.getAs(mvc, objectMapper, path, userId);
        assertThat(r.status()).as("権限判定 API は常に 200: %s", r).isEqualTo(200);
        JsonNode data = objectMapper.readTree(r.body()).path("data");
        return List.of(data.path("canView").asBoolean(), data.path("canRecordDaily").asBoolean(),
                data.path("canRecordPeriod").asBoolean());
    }
}
