package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import com.mannschaft.app.timetable.TimetableStatus;
import com.mannschaft.app.timetable.TimetableVisibility;
import com.mannschaft.app.timetable.entity.TimetableEntity;
import com.mannschaft.app.timetable.entity.TimetableTermEntity;
import com.mannschaft.app.timetable.repository.TimetableRepository;
import com.mannschaft.app.timetable.repository.TimetableTermRepository;
import org.junit.jupiter.api.AfterEach;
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
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W8: V-0159-W8-1: 時間割（学期一覧・時間割一覧・現在有効・詳細・週間表示）の閲覧上限 Matrix（AC-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/timetable.yaml}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は
 * 本戦役前どおり 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。
 * 詳細・週間表示は本人（チーム内）の時間割を seed して、許可側が「データ不在の 404」にならないようにする。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-W8-1: 時間割の閲覧上限 Matrix（AC-25 への寄与）")
class TimetableScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private TimetableTermRepository termRepository;
    @Autowired private TimetableRepository timetableRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long timetableId;
    private Long otherTeamTimetableId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "timetable.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@timetable".equals(value)) {
            return String.valueOf(timetableId);
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        timetableId = seedTimetable(fx.teamId, fx.user(Actor.ADMIN), "上限試練の時間割");
        otherTeamTimetableId = seedTimetable(fx.otherTeamId, fx.user(Actor.OTHER_TEAM_MEMBER), "上限試練の他チーム時間割");
    }

    private Long seedTimetable(Long teamId, Long createdBy, String name) {
        LocalDate today = LocalDate.now();
        Long termId = termRepository.save(TimetableTermEntity.builder()
                .teamId(teamId).academicYear(today.getYear()).name("上限試練の学期")
                .startDate(today.minusMonths(3)).endDate(today.plusMonths(3)).sortOrder(1).build()).getId();
        return timetableRepository.save(TimetableEntity.builder()
                .teamId(teamId).termId(termId).name(name).status(TimetableStatus.ACTIVE)
                .visibility(TimetableVisibility.MEMBERS_ONLY).effectiveFrom(today.minusDays(1))
                .createdBy(createdBy).build()).getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (Long teamId : new Long[]{fixture.teamId, fixture.otherTeamId}) {
                em.createNativeQuery("DELETE FROM timetables WHERE team_id = :id").setParameter("id", teamId)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM timetable_terms WHERE team_id = :id").setParameter("id", teamId)
                        .executeUpdate();
            }
        });
    }

    @Test
    @DisplayName("V-0159-W8-1: 時間割の全読み取り経路（経路台帳 R-timetable-1〜5）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-timetable-1", "R-timetable-2", "R-timetable-3",
                        "R-timetable-4", "R-timetable-5"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-25 回帰）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("在籍を失い user_roles に ADMIN だけ残った人は、非公開チームの時間割を読めず部外者と同一応答（公開チームでは従来どおり）")
    void 在籍なしロール残存は上限を越える() throws Exception {
        // フィクスチャの利用者 ID は基準値＋区分の序数（0〜9）。10 以降は空いている。
        Long staleAdmin = fixture.user(Actor.ADMIN) + 15L;
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, staleAdmin);
            MembershipTestHelper.insertUserRole(em, staleAdmin, "ADMIN", fixture.teamId, null);
            em.flush();
        });
        try {
            Route detail = new Route("stale-admin", "GET", "/api/v1/teams/{teamId}/timetables/" + timetableId,
                    Map.of(), Map.of());
            Response outsider = perform(detail, Actor.OUTSIDER);
            Response stale = ScopeContentAdHocRequests.get(mvc, objectMapper,
                    "/api/v1/teams/" + fixture.teamId + "/timetables/" + timetableId, staleAdmin);
            assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
            assertThat(sameAsOutsider(stale, outsider)).as("在籍なし・ロール残存は部外者と同一: %s / %s", stale, outsider)
                    .isTrue();
            Response list = ScopeContentAdHocRequests.get(mvc, objectMapper,
                    "/api/v1/teams/" + fixture.teamId + "/timetables", staleAdmin);
            assertThat(sameAsOutsider(list, perform(new Route("o", "GET", "/api/v1/teams/{teamId}/timetables",
                    Map.of(), Map.of()), Actor.OUTSIDER))).as("一覧も部外者と同一: %s", list).isTrue();
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", staleAdmin)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", staleAdmin).executeUpdate();
            });
        }
    }

    @Test
    @DisplayName("別チームの時間割 ID を自チームの URL で引いても、不在 ID と同一の応答（IDOR 防止）")
    void 他チームの時間割IDは不在と同一応答() throws Exception {
        Route foreign = new Route("idor", "GET", "/api/v1/teams/{teamId}/timetables/" + otherTeamTimetableId,
                Map.of(), Map.of());
        Route absent = new Route("idor-absent", "GET", "/api/v1/teams/{teamId}/timetables/987654321", Map.of(),
                Map.of());
        for (Actor actor : new Actor[]{Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER}) {
            Response a = perform(foreign, actor);
            Response b = perform(absent, actor);
            assertThat(a.status()).as("%s は 404", actor).isEqualTo(404);
            assertThat(sameAsOutsider(a, b)).as("%s: 他チームの ID は不在と同一応答 %s / %s", actor, a, b).isTrue();
        }
    }
}
