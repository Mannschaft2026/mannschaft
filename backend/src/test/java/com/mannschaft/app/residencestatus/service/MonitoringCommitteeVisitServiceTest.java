package com.mannschaft.app.residencestatus.service;

import com.mannschaft.app.committee.service.CommitteeService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.residencestatus.ResidenceStatusErrorCode;
import com.mannschaft.app.residencestatus.dto.MonitoringCommitteeVisitDto;
import com.mannschaft.app.residencestatus.entity.MonitoringCommitteeVisit;
import com.mannschaft.app.residencestatus.repository.MonitoringCommitteeVisitRepository;
import com.mannschaft.app.resident.dto.ResidentDwellingRef;
import com.mannschaft.app.resident.service.ResidentRegistryService;
import com.mannschaft.app.succession.dto.MonitoringConsentState;
import com.mannschaft.app.succession.service.SuccessionCovenantService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link MonitoringCommitteeVisitService} のユニットテスト（F09.16 S3-C）。
 *
 * <p>外部依存（Repository / 書き込み部品 / 他ドメインの Service）はすべて Mockito スタブ化する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MonitoringCommitteeVisitService")
class MonitoringCommitteeVisitServiceTest {

    @Mock
    private MonitoringCommitteeVisitRepository visitRepo;
    @Mock
    private MonitoringCommitteeVisitWriter visitWriter;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private ResidentRegistryService residentRegistryService;
    @Mock
    private CommitteeService committeeService;
    @Mock
    private SuccessionCovenantService successionCovenantService;

    @InjectMocks
    private MonitoringCommitteeVisitService service;

    static final Long ORG_ID = 100L;
    static final Long ADMIN_USER = 1001L;
    static final Long MEMBER_USER = 1002L;
    static final Long COMMITTEE_ID = 10L;
    static final Long REGISTRY_ID = 200L;
    static final Long DWELLING_ID = 300L;
    static final Long SUBJECT_USER = 9001L;
    static final Long VISITOR_USER = 9002L;

    // ─── ヘルパー ──────────────────────────────────────────────────────

    /**
     * テスト用 MonitoringCommitteeVisit を生成する。
     */
    private MonitoringCommitteeVisit buildVisit(UUID id, LocalDateTime createdAt) {
        MonitoringCommitteeVisit v = MonitoringCommitteeVisit.builder()
                .organizationId(ORG_ID)
                .committeeId(COMMITTEE_ID)
                .residentRegistryId(REGISTRY_ID)
                .dwellingUnitId(DWELLING_ID)
                .subjectUserId(SUBJECT_USER)
                .visitorUserId(VISITOR_USER)
                .visitedAt(LocalDateTime.now().minusHours(1))
                .contactResult("MET")
                .considerationMemoEncrypted("メモ")
                .nextVisitRecommendedAt(LocalDate.now().plusDays(30))
                .consentCovenantId(null)
                .build();
        setField(v, "id", id);
        setField(v, "createdAt", createdAt);
        return v;
    }

    /** リフレクションで private フィールドに値を設定するヘルパー */
    private static void setField(Object target, String fieldName, Object value) {
        try {
            Class<?> clazz = target.getClass();
            while (clazz != null) {
                try {
                    Field field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    field.set(target, value);
                    return;
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }
            throw new RuntimeException("フィールド " + fieldName + " が見つかりません");
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    // ─── createVisit ────────────────────────────────────────────────────

    @Nested
    @DisplayName("createVisit")
    class CreateVisit {

        static final LocalDateTime VISITED_AT = LocalDateTime.of(2026, 12, 20, 10, 30, 0, 123_456_789);

        private MonitoringCommitteeVisitDto create() {
            return service.createVisit(ORG_ID, COMMITTEE_ID, REGISTRY_ID, VISITED_AT,
                    "MET", "メモ", LocalDate.of(2027, 1, 20), ADMIN_USER);
        }

        private void givenResident(Long userId) {
            when(residentRegistryService.findDwellingRefInOrganization(REGISTRY_ID, ORG_ID))
                    .thenReturn(Optional.of(new ResidentDwellingRef(DWELLING_ID, userId)));
        }

        private void givenCommittee(boolean exists) {
            when(committeeService.existsInOrganization(COMMITTEE_ID, ORG_ID)).thenReturn(exists);
        }

        private void givenConsent(UUID activeId, boolean revoked) {
            when(successionCovenantService.getMonitoringConsentState(REGISTRY_ID))
                    .thenReturn(new MonitoringConsentState(activeId, revoked));
        }

        private void assertRejected(ResidenceStatusErrorCode expected) {
            assertThatThrownBy(this::create)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(expected);
            verify(visitWriter, never()).insertIfAbsent(any());
        }

        @Test
        @DisplayName("対象者・住戸は台帳、訪問者は操作者、同意は有効な誓約から決める")
        void serverDecidesReferences() {
            UUID consentId = UUID.randomUUID();
            givenResident(SUBJECT_USER);
            givenCommittee(true);
            givenConsent(consentId, false);
            when(visitWriter.insertIfAbsent(any())).thenAnswer(inv -> inv.getArgument(0));

            MonitoringCommitteeVisitDto dto = create();

            assertThat(dto.getOrganizationId()).isEqualTo(ORG_ID);
            assertThat(dto.getCommitteeId()).isEqualTo(COMMITTEE_ID);
            assertThat(dto.getResidentRegistryId()).isEqualTo(REGISTRY_ID);
            assertThat(dto.getSubjectUserId()).isEqualTo(SUBJECT_USER);
            assertThat(dto.getDwellingUnitId()).isEqualTo(DWELLING_ID);
            assertThat(dto.getVisitorUserId()).isEqualTo(ADMIN_USER);
            assertThat(dto.getConsentCovenantId()).isEqualTo(consentId);
            assertThat(dto.getContactResult()).isEqualTo("MET");
            assertThat(dto.getConsiderationMemo()).isEqualTo("メモ");
            assertThat(dto.getNextVisitRecommendedAt()).isEqualTo(LocalDate.of(2027, 1, 20));
            assertThat(dto.getVisitedAt()).as("列の精度（マイクロ秒）に合わせる")
                    .isEqualTo(LocalDateTime.of(2026, 12, 20, 10, 30, 0, 123_456_000));
        }

        @Test
        @DisplayName("アカウントの無い居住者は対象者 null、同意の記録なしは同意 null で登録できる")
        void residentWithoutAccountAndConsent() {
            givenResident(null);
            givenCommittee(true);
            givenConsent(null, false);
            when(visitWriter.insertIfAbsent(any())).thenAnswer(inv -> inv.getArgument(0));

            MonitoringCommitteeVisitDto dto = create();

            assertThat(dto.getSubjectUserId()).isNull();
            assertThat(dto.getConsentCovenantId()).isNull();
        }

        @Test
        @DisplayName("権限が無ければ最初に拒否し、居住者・委員会・同意を読まない")
        void nonAdminForbidden() {
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessControlService).checkAdminOrAbove(ADMIN_USER, ORG_ID, "ORGANIZATION");

            assertThatThrownBy(this::create)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
            verifyNoInteractions(residentRegistryService, committeeService, successionCovenantService, visitWriter);
        }

        @Test
        @DisplayName("組織に居ない居住者は MONITORING_VISIT_RESIDENT_NOT_FOUND")
        void residentNotFound() {
            when(residentRegistryService.findDwellingRefInOrganization(REGISTRY_ID, ORG_ID))
                    .thenReturn(Optional.empty());
            assertRejected(ResidenceStatusErrorCode.MONITORING_VISIT_RESIDENT_NOT_FOUND);
        }

        @Test
        @DisplayName("組織に無い委員会は COMMITTEE_NOT_FOUND")
        void committeeNotFound() {
            givenResident(SUBJECT_USER);
            givenCommittee(false);
            assertRejected(ResidenceStatusErrorCode.COMMITTEE_NOT_FOUND);
        }

        @Test
        @DisplayName("同意が撤回済みなら MONITORING_CONSENT_REVOKED")
        void consentRevoked() {
            givenResident(SUBJECT_USER);
            givenCommittee(true);
            givenConsent(null, true);
            assertRejected(ResidenceStatusErrorCode.MONITORING_CONSENT_REVOKED);
        }

        @Test
        @DisplayName("デッドロックの犠牲になったら新しい Entity でやり直し、重複なら重複エラーに収束する")
        void retriesAfterDeadlock() {
            givenResident(SUBJECT_USER);
            givenCommittee(true);
            givenConsent(null, false);
            when(visitWriter.insertIfAbsent(any()))
                    .thenThrow(new CannotAcquireLockException("deadlock"))
                    .thenThrow(new BusinessException(ResidenceStatusErrorCode.MONITORING_VISIT_DUPLICATED));

            assertThatThrownBy(this::create)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ResidenceStatusErrorCode.MONITORING_VISIT_DUPLICATED);
            ArgumentCaptor<MonitoringCommitteeVisit> visits = ArgumentCaptor.forClass(MonitoringCommitteeVisit.class);
            verify(visitWriter, times(2)).insertIfAbsent(visits.capture());
            assertThat(visits.getAllValues().get(0)).isNotSameAs(visits.getAllValues().get(1));
        }

        @Test
        @DisplayName("やり直しは5回までで、最後の例外を隠さない")
        void givesUpAfterMaxAttempts() {
            givenResident(SUBJECT_USER);
            givenCommittee(true);
            givenConsent(null, false);
            when(visitWriter.insertIfAbsent(any())).thenThrow(new CannotAcquireLockException("deadlock"));

            assertThatThrownBy(this::create).isInstanceOf(CannotAcquireLockException.class);
            verify(visitWriter, times(5)).insertIfAbsent(any());
        }
    }

    // ─── updateVisit ────────────────────────────────────────────────────

    @Nested
    @DisplayName("updateVisit")
    class UpdateVisit {

        @Test
        @DisplayName("存在しない visitId は MONITORING_VISIT_NOT_FOUND")
        void notFound() {
            // given
            UUID visitId = UUID.randomUUID();
            when(visitRepo.findByIdAndOrganizationIdAndDeletedAtIsNull(visitId, ORG_ID))
                    .thenReturn(Optional.empty());

            // when/then
            assertThatThrownBy(() -> service.updateVisit(
                    ORG_ID, visitId, ADMIN_USER, "MET", null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ResidenceStatusErrorCode.MONITORING_VISIT_NOT_FOUND);
        }

        @Test
        @DisplayName("作成から 24h 超過は MONITORING_VISIT_UPDATE_EXPIRED")
        void updateExpired() {
            // given
            UUID visitId = UUID.randomUUID();
            MonitoringCommitteeVisit visit = buildVisit(visitId, LocalDateTime.now().minusHours(25));
            when(visitRepo.findByIdAndOrganizationIdAndDeletedAtIsNull(visitId, ORG_ID))
                    .thenReturn(Optional.of(visit));

            // when/then
            assertThatThrownBy(() -> service.updateVisit(
                    ORG_ID, visitId, VISITOR_USER, "NO_RESPONSE", null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ResidenceStatusErrorCode.MONITORING_VISIT_UPDATE_EXPIRED);
        }

        @Test
        @DisplayName("24h 以内かつ訪問者本人なら更新成功")
        void updateByVisitorSuccess() {
            // given
            UUID visitId = UUID.randomUUID();
            MonitoringCommitteeVisit visit = buildVisit(visitId, LocalDateTime.now().minusHours(1));
            when(visitRepo.findByIdAndOrganizationIdAndDeletedAtIsNull(visitId, ORG_ID))
                    .thenReturn(Optional.of(visit));
            when(accessControlService.isAdminOrAbove(VISITOR_USER, ORG_ID, "ORGANIZATION")).thenReturn(false);
            when(visitRepo.save(any())).thenReturn(visit);

            // when
            MonitoringCommitteeVisitDto dto = service.updateVisit(
                    ORG_ID, visitId, VISITOR_USER, "NO_RESPONSE", "更新メモ", null);

            // then
            assertThat(dto).isNotNull();
            verify(visitRepo).save(visit);
        }

        @Test
        @DisplayName("24h 以内かつ ADMIN なら更新成功")
        void updateByAdminSuccess() {
            // given
            UUID visitId = UUID.randomUUID();
            MonitoringCommitteeVisit visit = buildVisit(visitId, LocalDateTime.now().minusHours(1));
            when(visitRepo.findByIdAndOrganizationIdAndDeletedAtIsNull(visitId, ORG_ID))
                    .thenReturn(Optional.of(visit));
            when(accessControlService.isAdminOrAbove(ADMIN_USER, ORG_ID, "ORGANIZATION")).thenReturn(true);
            when(visitRepo.save(any())).thenReturn(visit);

            // when
            MonitoringCommitteeVisitDto dto = service.updateVisit(
                    ORG_ID, visitId, ADMIN_USER, "MET", null, LocalDate.now().plusDays(14));

            // then
            assertThat(dto).isNotNull();
            verify(visitRepo).save(visit);
        }

        @Test
        @DisplayName("24h 以内だが訪問者でも ADMIN でもない場合は SNAPSHOT_ACCESS_FORBIDDEN")
        void updateByOtherForbidden() {
            // given
            UUID visitId = UUID.randomUUID();
            Long otherUser = 9999L;
            MonitoringCommitteeVisit visit = buildVisit(visitId, LocalDateTime.now().minusHours(1));
            when(visitRepo.findByIdAndOrganizationIdAndDeletedAtIsNull(visitId, ORG_ID))
                    .thenReturn(Optional.of(visit));
            when(accessControlService.isAdminOrAbove(otherUser, ORG_ID, "ORGANIZATION")).thenReturn(false);

            // when/then
            assertThatThrownBy(() -> service.updateVisit(
                    ORG_ID, visitId, otherUser, "MET", null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ResidenceStatusErrorCode.SNAPSHOT_ACCESS_FORBIDDEN);
        }
    }

    // ─── getVisitsByCommittee ──────────────────────────────────────────

    @Nested
    @DisplayName("getVisitsByCommittee")
    class GetVisitsByCommittee {

        @Test
        @DisplayName("ADMIN は委員会の訪問記録一覧を取得できる")
        void adminCanGetByCommittee() {
            // given
            MonitoringCommitteeVisit v1 = buildVisit(UUID.randomUUID(), LocalDateTime.now());
            MonitoringCommitteeVisit v2 = buildVisit(UUID.randomUUID(), LocalDateTime.now().minusDays(1));
            when(accessControlService.isAdminOrAbove(ADMIN_USER, ORG_ID, "ORGANIZATION")).thenReturn(true);
            when(visitRepo.findByCommitteeIdAndDeletedAtIsNullOrderByVisitedAtDesc(COMMITTEE_ID))
                    .thenReturn(List.of(v1, v2));

            // when
            List<MonitoringCommitteeVisitDto> list = service.getVisitsByCommittee(ORG_ID, COMMITTEE_ID, ADMIN_USER);

            // then
            assertThat(list).hasSize(2);
        }

        @Test
        @DisplayName("非 ADMIN は SNAPSHOT_ACCESS_FORBIDDEN")
        void nonAdminForbidden() {
            // given
            when(accessControlService.isAdminOrAbove(MEMBER_USER, ORG_ID, "ORGANIZATION")).thenReturn(false);

            // when/then
            assertThatThrownBy(() -> service.getVisitsByCommittee(ORG_ID, COMMITTEE_ID, MEMBER_USER))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ResidenceStatusErrorCode.SNAPSHOT_ACCESS_FORBIDDEN);
        }
    }

    // ─── getVisitsByWatcher ──────────────────────────────────────────

    @Nested
    @DisplayName("getVisitsByWatcher (S4-A)")
    class GetVisitsByWatcher {

        @Test
        @DisplayName("ADMIN はどの WATCHER の訪問履歴も取得できる")
        void adminCanGetByWatcher() {
            // given
            MonitoringCommitteeVisit v1 = buildVisit(UUID.randomUUID(), LocalDateTime.now());
            MonitoringCommitteeVisit v2 = buildVisit(UUID.randomUUID(), LocalDateTime.now().minusDays(3));
            when(accessControlService.isAdminOrAbove(ADMIN_USER, ORG_ID, "ORGANIZATION")).thenReturn(true);
            when(visitRepo.findByVisitorUserIdAndOrganizationIdAndDeletedAtIsNullOrderByVisitedAtDesc(
                    VISITOR_USER, ORG_ID))
                    .thenReturn(List.of(v1, v2));

            // when
            List<MonitoringCommitteeVisitDto> list = service.getVisitsByWatcher(ORG_ID, VISITOR_USER, ADMIN_USER);

            // then
            assertThat(list).hasSize(2);
            assertThat(list.get(0).getVisitorUserId()).isEqualTo(VISITOR_USER);
        }

        @Test
        @DisplayName("本人（isSelf）は自分の訪問履歴を取得できる")
        void selfCanGetOwnVisits() {
            // given: VISITOR_USER が自分自身の訪問履歴を取得する
            MonitoringCommitteeVisit v = buildVisit(UUID.randomUUID(), LocalDateTime.now());
            when(accessControlService.isAdminOrAbove(VISITOR_USER, ORG_ID, "ORGANIZATION")).thenReturn(false);
            when(visitRepo.findByVisitorUserIdAndOrganizationIdAndDeletedAtIsNullOrderByVisitedAtDesc(
                    VISITOR_USER, ORG_ID))
                    .thenReturn(List.of(v));

            // when: requestUserId == visitorUserId (本人)
            List<MonitoringCommitteeVisitDto> list = service.getVisitsByWatcher(ORG_ID, VISITOR_USER, VISITOR_USER);

            // then
            assertThat(list).hasSize(1);
        }

        @Test
        @DisplayName("第三者（ADMIN でも本人でもない）は SNAPSHOT_ACCESS_FORBIDDEN")
        void thirdPartyForbidden() {
            // given: MEMBER_USER は ADMIN でも VISITOR_USER 本人でもない
            Long thirdPartyUser = 9999L;
            when(accessControlService.isAdminOrAbove(thirdPartyUser, ORG_ID, "ORGANIZATION")).thenReturn(false);

            // when/then
            assertThatThrownBy(() -> service.getVisitsByWatcher(ORG_ID, VISITOR_USER, thirdPartyUser))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ResidenceStatusErrorCode.SNAPSHOT_ACCESS_FORBIDDEN);
        }

        @Test
        @DisplayName("ADMIN かつ本人の場合も成功する")
        void adminAndSelfBothSucceed() {
            // given: VISITOR_USER が ADMIN でもあり、かつ本人の場合
            MonitoringCommitteeVisit v = buildVisit(UUID.randomUUID(), LocalDateTime.now());
            when(accessControlService.isAdminOrAbove(VISITOR_USER, ORG_ID, "ORGANIZATION")).thenReturn(true);
            when(visitRepo.findByVisitorUserIdAndOrganizationIdAndDeletedAtIsNullOrderByVisitedAtDesc(
                    VISITOR_USER, ORG_ID))
                    .thenReturn(List.of(v));

            // when
            List<MonitoringCommitteeVisitDto> list = service.getVisitsByWatcher(ORG_ID, VISITOR_USER, VISITOR_USER);

            // then
            assertThat(list).hasSize(1);
        }
    }

    // ─── getVisitsByResident ──────────────────────────────────────────

    @Nested
    @DisplayName("getVisitsByResident")
    class GetVisitsByResident {

        @Test
        @DisplayName("ADMIN は居住者の訪問記録一覧を取得できる")
        void adminCanGetByResident() {
            // given
            MonitoringCommitteeVisit v = buildVisit(UUID.randomUUID(), LocalDateTime.now());
            when(accessControlService.isAdminOrAbove(ADMIN_USER, ORG_ID, "ORGANIZATION")).thenReturn(true);
            when(visitRepo.findByResidentRegistryIdAndDeletedAtIsNullOrderByVisitedAtDesc(REGISTRY_ID))
                    .thenReturn(List.of(v));

            // when
            List<MonitoringCommitteeVisitDto> list = service.getVisitsByResident(ORG_ID, REGISTRY_ID, ADMIN_USER);

            // then
            assertThat(list).hasSize(1);
            assertThat(list.get(0).getResidentRegistryId()).isEqualTo(REGISTRY_ID);
        }

        @Test
        @DisplayName("非 ADMIN は SNAPSHOT_ACCESS_FORBIDDEN")
        void nonAdminForbidden() {
            // given
            when(accessControlService.isAdminOrAbove(MEMBER_USER, ORG_ID, "ORGANIZATION")).thenReturn(false);

            // when/then
            assertThatThrownBy(() -> service.getVisitsByResident(ORG_ID, REGISTRY_ID, MEMBER_USER))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ResidenceStatusErrorCode.SNAPSHOT_ACCESS_FORBIDDEN);
        }

        @Test
        @DisplayName("他組織の訪問記録はフィルタリングされる")
        void filtersByOrganization() {
            // given
            Long otherOrgId = 999L;
            MonitoringCommitteeVisit sameOrg = buildVisit(UUID.randomUUID(), LocalDateTime.now());
            MonitoringCommitteeVisit otherOrg = buildVisit(UUID.randomUUID(), LocalDateTime.now());
            setField(otherOrg, "organizationId", otherOrgId);

            when(accessControlService.isAdminOrAbove(ADMIN_USER, ORG_ID, "ORGANIZATION")).thenReturn(true);
            when(visitRepo.findByResidentRegistryIdAndDeletedAtIsNullOrderByVisitedAtDesc(REGISTRY_ID))
                    .thenReturn(List.of(sameOrg, otherOrg));

            // when
            List<MonitoringCommitteeVisitDto> list = service.getVisitsByResident(ORG_ID, REGISTRY_ID, ADMIN_USER);

            // then: 他組織はフィルタリングされる
            assertThat(list).hasSize(1);
            assertThat(list.get(0).getOrganizationId()).isEqualTo(ORG_ID);
        }
    }
}
