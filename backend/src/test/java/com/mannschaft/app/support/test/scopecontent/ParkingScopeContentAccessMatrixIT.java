package com.mannschaft.app.support.test.scopecontent;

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
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W1: 駐車場（F09.3）の読み取り経路の親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/parking.yaml}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は
 * 従来の許可どおり 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。
 * 統計（ADMIN / MANAGE_PARKING 限定）・決済履歴（提供者・借り手・ADMIN 限定）の既存の追加認可は変えない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W1 parking の親チーム上限 Matrix IT（AC-0159-25）")
class ParkingScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager tm;

    private Long spaceId;
    private Long listingId;
    private Long subleaseId;
    private Long reservationId;
    private Long otherTeamSpaceId;
    private Long otherListingId;
    private Long otherSubleaseId;
    private Long otherReservationId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "parking.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@space" -> String.valueOf(spaceId);
            case "@listing" -> String.valueOf(listingId);
            case "@sublease" -> String.valueOf(subleaseId);
            case "@reservation" -> String.valueOf(reservationId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long member = fx.user(ScopeContentFixture.Actor.MEMBER);
        Long admin = fx.user(ScopeContentFixture.Actor.ADMIN);
        em.createNativeQuery("INSERT INTO parking_spaces (scope_type, scope_id, space_number, space_type, status, created_by) "
                + "VALUES ('TEAM', :team, 'C59-1', 'INDOOR', 'VACANT', :admin)")
                .setParameter("team", fx.teamId).setParameter("admin", admin).executeUpdate();
        spaceId = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_assignments (space_id, user_id, assigned_by) VALUES (:space, :member, :admin)")
                .setParameter("space", spaceId).setParameter("member", member).setParameter("admin", admin).executeUpdate();
        Long assignmentId = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_listings (space_id, assignment_id, listed_by) VALUES (:space, :assignment, :member)")
                .setParameter("space", spaceId).setParameter("assignment", assignmentId).setParameter("member", member)
                .executeUpdate();
        listingId = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_subleases (space_id, assignment_id, offered_by, title, price_per_month, available_from) "
                + "VALUES (:space, :assignment, :admin, '上限試練のサブリース', 10000, '2031-01-01')")
                .setParameter("space", spaceId).setParameter("assignment", assignmentId).setParameter("admin", admin)
                .executeUpdate();
        subleaseId = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_visitor_reservations (space_id, reserved_by, reserved_date, time_from, time_to) "
                + "VALUES (:space, :member, '2031-05-06', '10:00:00', '12:00:00')")
                .setParameter("space", spaceId).setParameter("member", member).executeUpdate();
        reservationId = lastInsertId();
        // 別チームのデータ（URL のチームとは別スコープ）
        em.createNativeQuery("INSERT INTO parking_spaces (scope_type, scope_id, space_number, space_type, status, created_by) "
                + "VALUES ('TEAM', :team, 'C59-X1', 'INDOOR', 'VACANT', :admin)")
                .setParameter("team", fx.otherTeamId).setParameter("admin", admin).executeUpdate();
        otherTeamSpaceId = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_assignments (space_id, user_id, assigned_by) VALUES (:space, :member, :admin)")
                .setParameter("space", otherTeamSpaceId).setParameter("member", member).setParameter("admin", admin)
                .executeUpdate();
        Long otherAssignment = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_listings (space_id, assignment_id, listed_by) VALUES (:space, :a, :member)")
                .setParameter("space", otherTeamSpaceId).setParameter("a", otherAssignment).setParameter("member", member)
                .executeUpdate();
        otherListingId = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_subleases (space_id, assignment_id, offered_by, title, price_per_month, available_from) "
                + "VALUES (:space, :a, :admin, '別チームのサブリース', 10000, '2031-01-01')")
                .setParameter("space", otherTeamSpaceId).setParameter("a", otherAssignment).setParameter("admin", admin)
                .executeUpdate();
        otherSubleaseId = lastInsertId();
        em.createNativeQuery("INSERT INTO parking_visitor_reservations (space_id, reserved_by, reserved_date, time_from, time_to) "
                + "VALUES (:space, :member, '2031-05-06', '10:00:00', '12:00:00')")
                .setParameter("space", otherTeamSpaceId).setParameter("member", member).executeUpdate();
        otherReservationId = lastInsertId();
    }

    @Test
    @DisplayName("IDOR: 自チームの URL で別チームの区画・譲渡・サブリース・来場者予約 ID を引くと不在と同一の応答")
    void 別チームのIDは不在と同一応答() throws Exception {
        String base = "/api/v1/teams/{teamId}/parking/";
        for (ScopeContentFixture.Actor actor : new ScopeContentFixture.Actor[]{ScopeContentFixture.Actor.ADMIN,
                ScopeContentFixture.Actor.MEMBER}) {
            assertOtherScopeIdIsConcealed(base + "spaces/{x}", "x", String.valueOf(otherTeamSpaceId), actor);
            assertOtherScopeIdIsConcealed(base + "spaces/{x}/history", "x", String.valueOf(otherTeamSpaceId), actor);
            assertOtherScopeIdIsConcealed(base + "listings/{x}", "x", String.valueOf(otherListingId), actor);
            assertOtherScopeIdIsConcealed(base + "subleases/{x}", "x", String.valueOf(otherSubleaseId), actor);
            assertOtherScopeIdIsConcealed(base + "visitor-reservations/{x}", "x", String.valueOf(otherReservationId), actor);
        }
    }

    private Long lastInsertId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }

    @Test
    @DisplayName("駐車場の全読み取り経路（経路台帳 R-parking-1〜18）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        Set<String> ids = new java.util.LinkedHashSet<>();
        for (int i = 1; i <= 18; i++) {
            ids.add("R-parking-" + i);
        }
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(ids);
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-25）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            String spaces = "(SELECT id FROM parking_spaces WHERE scope_type = 'TEAM' AND scope_id IN (:team, :other))";
            for (String table : new String[]{"parking_visitor_reservations", "parking_subleases", "parking_listings",
                    "parking_assignments"}) {
                em.createNativeQuery("DELETE FROM " + table + " WHERE space_id IN " + spaces)
                        .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM parking_spaces WHERE scope_type = 'TEAM' AND scope_id IN (:team, :other)")
                    .setParameter("team", fixture.teamId).setParameter("other", fixture.otherTeamId).executeUpdate();
        });
    }
}
