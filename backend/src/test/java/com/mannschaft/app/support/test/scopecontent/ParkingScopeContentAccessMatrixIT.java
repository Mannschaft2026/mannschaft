package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.parking.SpaceType;
import com.mannschaft.app.parking.entity.ParkingAssignmentEntity;
import com.mannschaft.app.parking.entity.ParkingListingEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseEntity;
import com.mannschaft.app.parking.entity.ParkingVisitorReservationEntity;
import com.mannschaft.app.parking.repository.ParkingAssignmentRepository;
import com.mannschaft.app.parking.repository.ParkingListingRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.parking.repository.ParkingSubleaseRepository;
import com.mannschaft.app.parking.repository.ParkingVisitorReservationRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalTime;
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
    @Autowired private ParkingSpaceRepository spaceRepository;
    @Autowired private ParkingAssignmentRepository assignmentRepository;
    @Autowired private ParkingListingRepository listingRepository;
    @Autowired private ParkingSubleaseRepository subleaseRepository;
    @Autowired private ParkingVisitorReservationRepository reservationRepository;

    private Long spaceId;
    private Long listingId;
    private Long subleaseId;
    private Long reservationId;
    private Long memberReservationId;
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
            case "@memberReservation" -> String.valueOf(memberReservationId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long member = fx.user(ScopeContentFixture.Actor.MEMBER);
        Long admin = fx.user(ScopeContentFixture.Actor.ADMIN);
        // 必須列・既定値（@Builder.Default）を満たすため、ネイティブ SQL ではなくエンティティ経由で保存する
        spaceId = space(fx.teamId, "C59-1", admin);
        Long assignmentId = assignment(spaceId, member, admin);
        listingId = listing(spaceId, assignmentId, member);
        subleaseId = sublease(spaceId, assignmentId, admin, "上限試練のサブリース");
        // 来場者予約の詳細は、全件閲覧権（ADMIN / MANAGE_PARKING の DEPUTY_ADMIN）の無い利用者には他人の予約が不在と同じ 404
        // （CMP-261202-0039）。表の予約は ADMIN の予約にし、MEMBER 本人の予約は別テストで許可側を検証する
        reservationId = reservation(spaceId, admin);
        memberReservationId = reservation(spaceId, member);
        // 別チームのデータ（URL のチームとは別スコープ）
        otherTeamSpaceId = space(fx.otherTeamId, "C59-X1", admin);
        Long otherAssignment = assignment(otherTeamSpaceId, member, admin);
        otherListingId = listing(otherTeamSpaceId, otherAssignment, member);
        otherSubleaseId = sublease(otherTeamSpaceId, otherAssignment, admin, "別チームのサブリース");
        otherReservationId = reservation(otherTeamSpaceId, member);
    }

    private Long space(Long team, String number, Long admin) {
        return spaceRepository.saveAndFlush(ParkingSpaceEntity.builder().scopeType("TEAM").scopeId(team)
                .spaceNumber(number).spaceType(SpaceType.INDOOR).createdBy(admin).build()).getId();
    }

    private Long assignment(Long space, Long user, Long admin) {
        return assignmentRepository.saveAndFlush(ParkingAssignmentEntity.builder().spaceId(space).userId(user)
                .assignedBy(admin).build()).getId();
    }

    private Long listing(Long space, Long assignment, Long listedBy) {
        return listingRepository.saveAndFlush(ParkingListingEntity.builder().spaceId(space).assignmentId(assignment)
                .listedBy(listedBy).build()).getId();
    }

    private Long sublease(Long space, Long assignment, Long offeredBy, String title) {
        return subleaseRepository.saveAndFlush(ParkingSubleaseEntity.builder().spaceId(space).assignmentId(assignment)
                .offeredBy(offeredBy).title(title).pricePerMonth(BigDecimal.valueOf(10000))
                .availableFrom(LocalDate.of(2031, 1, 1)).build()).getId();
    }

    private Long reservation(Long space, Long reservedBy) {
        return reservationRepository.saveAndFlush(ParkingVisitorReservationEntity.builder().spaceId(space)
                .reservedBy(reservedBy).reservedDate(LocalDate.of(2031, 5, 6)).timeFrom(LocalTime.of(10, 0))
                .timeTo(LocalTime.of(12, 0)).build()).getId();
    }

    @Test
    @DisplayName("来場者予約の詳細: 本人の予約は全件閲覧権の無い MEMBER にも見え、他人の予約は不在と同じ 404（CMP-261202-0039）")
    void 来場者予約は本人のものだけ全件閲覧権なしで見える() throws Exception {
        String path = "/api/v1/teams/{teamId}/parking/visitor-reservations/{r}";
        assertThat(perform(new ScopeContentMatrixTable.Route("own", "GET", path, java.util.Map.of("r", String.valueOf(memberReservationId)),
                java.util.Map.of()), ScopeContentFixture.Actor.MEMBER).status()).isBetween(200, 299);
        assertOtherScopeIdIsConcealed(path, "r", String.valueOf(reservationId), ScopeContentFixture.Actor.MEMBER);
        assertThat(perform(new ScopeContentMatrixTable.Route("other", "GET", path, java.util.Map.of("r", String.valueOf(reservationId)),
                java.util.Map.of()), ScopeContentFixture.Actor.MEMBER).status()).isEqualTo(404);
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
