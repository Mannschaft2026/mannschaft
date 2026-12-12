package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.equipment.EquipmentStatus;
import com.mannschaft.app.equipment.entity.EquipmentAssignmentEntity;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.repository.EquipmentAssignmentRepository;
import com.mannschaft.app.equipment.repository.EquipmentItemRepository;
import com.mannschaft.app.facility.BookingStatus;
import com.mannschaft.app.facility.FacilityType;
import com.mannschaft.app.facility.entity.FacilityBookingEntity;
import com.mannschaft.app.facility.entity.FacilityBookingPaymentEntity;
import com.mannschaft.app.facility.entity.FacilityUsageRuleEntity;
import com.mannschaft.app.facility.entity.SharedFacilityEntity;
import com.mannschaft.app.facility.repository.FacilityBookingPaymentRepository;
import com.mannschaft.app.facility.repository.FacilityBookingRepository;
import com.mannschaft.app.facility.repository.FacilityUsageRuleRepository;
import com.mannschaft.app.facility.repository.SharedFacilityRepository;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT.Response;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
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
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W2: 運営・備品（equipment / facility）の親チーム上限 Matrix IT（F00 §20.9）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 権限なし（SUPPORTER・GUEST・部外者・他チーム・他組織）は部外者と同一応答であること。表は
 * {@code scope_content_matrix/equipment_facility.yaml}（R-equipment-1〜6・R-facility-1〜13 の全読み取り経路）。
 * 加えて、表では見えない二つの経路を個別に固定する: 予約者本人・ロール残存者の高速パスにも上限を重ねること、
 * 一覧の SQL 本数が件数に比例しないこと。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W2 equipment / facility の親チーム上限 Matrix IT")
class EquipmentFacilityScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private EquipmentItemRepository itemRepository;
    @Autowired private EquipmentAssignmentRepository assignmentRepository;
    @Autowired private SharedFacilityRepository facilityRepository;
    @Autowired private FacilityBookingRepository bookingRepository;
    @Autowired private FacilityBookingPaymentRepository paymentRepository;
    @Autowired private FacilityUsageRuleRepository usageRuleRepository;
    @Autowired private PlatformTransactionManager tm;

    private static final LocalDate BOOKING_DATE = LocalDate.now().plusDays(3);

    private Long itemId;
    private Long facilityId;
    private Long bookingId;
    /** 予約者がサポーター（是正前データ）の予約。予約者本人の高速パスにも上限を重ねることの確認用。 */
    private Long supporterBookingId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "equipment_facility.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@item" -> String.valueOf(itemId);
            case "@facility" -> String.valueOf(facilityId);
            case "@booking" -> String.valueOf(bookingId);
            case "@date" -> BOOKING_DATE.toString();
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        Long member = fx.user(Actor.MEMBER);
        itemId = itemRepository.save(newItem(fx.teamId, "上限試練の備品")).getId();
        // 他チームの備品（チーム越境で混ざらないことの対照）
        itemRepository.save(newItem(fx.otherTeamId, "上限試練の他チーム備品"));
        // 返却遅延（期限が昨日で未返却）の貸出。遅延一覧・履歴に出る
        assignmentRepository.save(EquipmentAssignmentEntity.builder()
                .equipmentItemId(itemId).assignedToUserId(member).assignedByUserId(admin).quantity(1)
                .assignedAt(LocalDateTime.now().minusDays(3)).expectedReturnAt(LocalDate.now().minusDays(1)).build());

        facilityId = facilityRepository.save(SharedFacilityEntity.builder()
                .scopeType("TEAM").scopeId(fx.teamId).name("上限試練の施設")
                .facilityType(FacilityType.MEETING_ROOM).capacity(10).createdBy(admin).build()).getId();
        usageRuleRepository.save(FacilityUsageRuleEntity.builder().facilityId(facilityId).build());
        bookingId = saveBookingWithPayment(member, BOOKING_DATE, 10);
        supporterBookingId = saveBookingWithPayment(fx.user(Actor.SUPPORTER), BOOKING_DATE.plusDays(1), 14);
    }

    private EquipmentItemEntity newItem(Long teamId, String name) {
        return EquipmentItemEntity.builder().teamId(teamId).name(name).category("上限試練")
                .quantity(3).assignedQuantity(1).status(EquipmentStatus.AVAILABLE).isConsumable(false)
                .qrCode("C59-QR-" + teamId + "-" + System.nanoTime()).build();
    }

    private Long saveBookingWithPayment(Long bookedBy, LocalDate date, int hour) {
        Long id = bookingRepository.save(FacilityBookingEntity.builder()
                .facilityId(facilityId).bookedBy(bookedBy).bookingDate(date)
                .timeFrom(LocalTime.of(hour, 0)).timeTo(LocalTime.of(hour + 2, 0)).slotCount(4)
                .status(BookingStatus.PENDING_APPROVAL)
                .usageFee(BigDecimal.valueOf(2000)).equipmentFee(BigDecimal.ZERO)
                .totalFee(BigDecimal.valueOf(2000)).build()).getId();
        paymentRepository.save(FacilityBookingPaymentEntity.builder()
                .bookingId(id).payerUserId(bookedBy).amount(BigDecimal.valueOf(2000)).build());
        return id;
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
            em.createNativeQuery("DELETE FROM equipment_assignments WHERE equipment_item_id IN "
                    + "(SELECT id FROM equipment_items WHERE team_id IN (:ids))").setParameter("ids", teams).executeUpdate();
            em.createNativeQuery("DELETE FROM equipment_items WHERE team_id IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            em.createNativeQuery("DELETE FROM facility_booking_payments WHERE booking_id IN "
                    + "(SELECT b.id FROM facility_bookings b JOIN shared_facilities f ON f.id = b.facility_id "
                    + "WHERE f.scope_type = 'TEAM' AND f.scope_id = :id)").setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM facility_bookings WHERE facility_id IN "
                    + "(SELECT id FROM shared_facilities WHERE scope_type = 'TEAM' AND scope_id = :id)")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM facility_usage_rules WHERE facility_id IN "
                    + "(SELECT id FROM shared_facilities WHERE scope_type = 'TEAM' AND scope_id = :id)")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM facility_settings WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM shared_facilities WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    private ScopeContentMatrixTable.Route route(String path) {
        return new ScopeContentMatrixTable.Route("adhoc", "GET", path, Map.of(), Map.of());
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは本戦役前どおり() {
        new TransactionTemplate(tm).executeWithoutResult(t ->
                ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        List<DynamicTest> tests = new java.util.ArrayList<>();
        for (ScopeContentMatrixTable.Route route : table.routes()) {
            // R-facility-4（支払い情報）は予約者本人または管理者だけが対象（所有者限定）。MEMBER 本人の予約を別人の
            // サポーターが引くと公開チームでも従来どおり拒否なので、一律の成功検証から外す。
            if ("R-facility-4".equals(route.id())
                    || !"ALLOW".equals(route.expectationOf(ScopeContentMatrixTable.Viewer.MEMBER))) {
                continue;
            }
            tests.add(DynamicTest.dynamicTest("公開チーム " + route.id() + " SUPPORTER は本戦役前どおり 2xx", () -> {
                Response actual = perform(route, Actor.SUPPORTER);
                assertThat(actual.status()).as("%s 公開チームのサポーター: %s", route.id(), actual).isBetween(200, 299);
            }));
        }
        return tests.stream();
    }

    @Test
    @DisplayName("支払い情報: 予約者本人でも上限を越える者（サポーター）は部外者と同一応答。公開チームなら本人に返る")
    void 支払い情報は予約者本人の高速パスにも上限を重ねる() throws Exception {
        ScopeContentMatrixTable.Route payment = route(
                "/api/v1/teams/{teamId}/facilities/bookings/" + supporterBookingId + "/payment");
        Response outsider = perform(payment, Actor.OUTSIDER);
        Response supporter = perform(payment, Actor.SUPPORTER);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(supporter, outsider))
                .as("非公開チームでは予約者本人（サポーター）にも返さない: supporter=%s outsider=%s", supporter, outsider).isTrue();
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(perform(payment, Actor.SUPPORTER).status())
                .as("公開チームでは予約者本人に本戦役前どおり返る").isBetween(200, 299);
    }

    @Test
    @DisplayName("統計: 在籍を失い user_roles に ADMIN だけ残った者は部外者と同一応答。公開チームなら本戦役前どおり通る")
    void 統計はロール残存の管理者にも上限を重ねる() throws Exception {
        // 在籍（memberships）の無い組織管理者に、チームの ADMIN ロールだけを残す（在籍なし・ロール残存）
        new TransactionTemplate(tm).executeWithoutResult(t -> MembershipTestHelper.insertUserRole(
                em, fixture.user(Actor.PARENT_ORG_ADMIN), "ADMIN", fixture.teamId, null));
        ScopeContentMatrixTable.Route stats = route("/api/v1/teams/{teamId}/facilities/stats");
        Response outsider = perform(stats, Actor.OUTSIDER);
        Response residual = perform(stats, Actor.PARENT_ORG_ADMIN);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(residual, outsider))
                .as("非公開チームではロール残存の管理者にも返さない: residual=%s outsider=%s", residual, outsider).isTrue();
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(perform(stats, Actor.PARENT_ORG_ADMIN).status())
                .as("公開チームでは本戦役前どおり（ロールだけで通る）").isBetween(200, 299);
    }

    @Test
    @DisplayName("貸出履歴・遅延一覧: 権限あり（MEMBER 以上）には貸出が見え、サポーター・部外者には本文を返さない")
    void 貸出記録は上限を越える閲覧者に返さない() throws Exception {
        String history = "/api/v1/teams/{teamId}/equipment/" + itemId + "/history";
        String overdue = "/api/v1/teams/{teamId}/equipment/overdue";
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            assertThat(perform(route(history), actor).body()).as("権限あり %s に履歴が見える", actor)
                    .contains(String.valueOf(fixture.user(Actor.MEMBER)));
            assertThat(perform(route(overdue), actor).body()).as("権限あり %s に遅延一覧が見える", actor)
                    .contains(String.valueOf(fixture.user(Actor.MEMBER)));
        }
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER,
                Actor.OTHER_ORG_MEMBER)) {
            assertThat(perform(route(history), actor).body()).as("権限なし %s に履歴を返さない", actor)
                    .doesNotContain(String.valueOf(fixture.user(Actor.MEMBER)));
            assertThat(perform(route(overdue), actor).body()).as("権限なし %s に遅延一覧を返さない", actor)
                    .doesNotContain(String.valueOf(fixture.user(Actor.MEMBER)));
        }
    }

    @Test
    @DisplayName("一覧の SQL 本数は件数に比例しない（備品一覧・予約一覧。門の判定は件数に依らず一定）")
    void 一覧のSQL本数は件数に比例しない() throws Exception {
        ScopeContentMatrixTable.Route equipmentList = route("/api/v1/teams/{teamId}/equipment");
        ScopeContentMatrixTable.Route bookingList = route("/api/v1/teams/{teamId}/facilities/bookings");
        perform(equipmentList, Actor.MEMBER); // 初回の遅延初期化を除外
        perform(bookingList, Actor.MEMBER);
        int equipmentBefore = countSql(equipmentList);
        int bookingBefore = countSql(bookingList);
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (int i = 0; i < 4; i++) {
                itemRepository.save(newItem(fixture.teamId, "上限試練の追加備品" + i));
                saveBookingWithPayment(fixture.user(Actor.MEMBER), BOOKING_DATE.plusDays(2 + i), 8 + i);
            }
        });
        assertThat(countSql(equipmentList)).as("備品一覧の SQL 本数は件数が 1→5 件でも同じ").isEqualTo(equipmentBefore);
        assertThat(countSql(bookingList)).as("予約一覧の SQL 本数は件数が 2→6 件でも同じ").isEqualTo(bookingBefore);
    }

    private int countSql(ScopeContentMatrixTable.Route route) throws Exception {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            Response response = perform(route, Actor.MEMBER);
            assertThat(response.status()).as("%s は 200", route.path()).isEqualTo(200);
            return capture.totalCount();
        }
    }
}
