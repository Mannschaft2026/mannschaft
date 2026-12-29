package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.timezone.TeamTimezoneResolver;
import com.mannschaft.app.reservation.ReservationDayOfWeek;
import com.mannschaft.app.reservation.entity.ReservationBusinessHourEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import com.mannschaft.app.reservation.repository.ReservationBusinessHourRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotTemplateRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CMP-261216-1048 PR-3: 枠の生成の 2 つの入口（{@code generateInternal}・{@code generateSingleDay}）が、5 つの業務の操作の
 * すべてで担当者の判定（{@link ReservationGenerationStaffGuard}）を通し、判定の結果だけを枠の担当者に書くこと。
 *
 * <ul>
 *   <li>検知の対象は、その実行で枠を作り得るテンプレだけ（対象期間・曜日・営業日。臨時営業は営業時間を見ない）。</li>
 *   <li>枠の担当者はテンプレの値をそのまま書かず、判定の Map の値を書く（Map に無いテンプレは担当なし）。</li>
 *   <li>判定（担当資格の一括照会）が例外なら生成全体が失敗し、担当なしの枠を 1 つも作らない（AC3-13）。</li>
 *   <li>判定と確保はチャンクより前に行う（チャンクが失敗しても確保は戻らない。AC3-11）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261216-1048 PR-3 生成の入口での担当者の判定")
class ReservationSlotGenerationStaffTest {

    private static final Long TEAM_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long BAD_STAFF = 55L;
    private static final Long GOOD_STAFF = 77L;
    private static final UUID MON_ID = UUID.randomUUID();
    private static final UUID TUE_ID = UUID.randomUUID();
    /** 2026-07-05（日曜）。tomorrow = 2026-07-06（月曜）。 */
    private static final Clock FIXED_CLOCK =
            Clock.fixed(LocalDate.of(2026, 7, 5).atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneId.of("UTC"));

    private static final PlatformTransactionManager NO_OP_TXM = new PlatformTransactionManager() {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    };

    @Mock private ReservationSlotTemplateRepository templateRepository;
    @Mock private ReservationSlotRepository slotRepository;
    @Mock private ReservationBusinessHourRepository businessHourRepository;
    @Mock private TeamTimezoneResolver teamTimezoneResolver;
    @Mock private ReservationGenerationStaffGuard staffGuard;

    @Mock
    private com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService scopeLifecycleLockService;

    private ReservationSlotGenerationService service;

    @BeforeEach
    void setUp() {
        service = new ReservationSlotGenerationService(templateRepository, slotRepository, businessHourRepository,
                NO_OP_TXM, FIXED_CLOCK, teamTimezoneResolver, staffGuard, scopeLifecycleLockService);
        given(teamTimezoneResolver.resolveZone(TEAM_ID)).willReturn(ZoneId.of("UTC"));
        given(slotRepository.findGeneratedCellKeysByTeamIdAndSlotDateBetween(eq(TEAM_ID), any(), any()))
                .willReturn(List.of());
        given(slotRepository.insertGeneratedCellIgnoreDuplicate(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .willReturn(1);
    }

    @Test
    @DisplayName("手動 generate: 判定の Map の値を枠に書く（なれない人は null、なれる人はその人）")
    void manual_writesJudgedStaff() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        ReservationSlotTemplateEntity tue = template(TUE_ID, ReservationDayOfWeek.TUE, GOOD_STAFF);
        given(templateRepository.findByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(List.of(mon, tue));
        given(businessHourRepository.findByTeamIdOrderByIdAsc(TEAM_ID)).willReturn(List.of(open("MON"), open("TUE")));
        given(staffGuard.resolveStaffForGeneration(eq(TEAM_ID), anyCollection()))
                .willReturn(mapOf(MON_ID, null, TUE_ID, GOOD_STAFF));

        service.generateForTeam(TEAM_ID, 1, USER_ID);

        verify(slotRepository, times(2)).insertGeneratedCellIgnoreDuplicate(
                eq(TEAM_ID), any(), isNull(), eq(bytes(MON_ID)), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        verify(slotRepository, times(2)).insertGeneratedCellIgnoreDuplicate(
                eq(TEAM_ID), any(), eq(GOOD_STAFF), eq(bytes(TUE_ID)), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(slotRepository, never()).insertGeneratedCellIgnoreDuplicate(
                any(), any(), eq(BAD_STAFF), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("判定の Map に無いテンプレの枠は担当なし（テンプレの担当者をそのまま書かない）")
    void missingFromMap_writesNull() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        given(templateRepository.findByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(List.of(mon));
        given(businessHourRepository.findByTeamIdOrderByIdAsc(TEAM_ID)).willReturn(List.of(open("MON")));
        given(staffGuard.resolveStaffForGeneration(eq(TEAM_ID), anyCollection())).willReturn(Map.of());

        service.generateForTeam(TEAM_ID, 1, USER_ID);

        verify(slotRepository, times(2)).insertGeneratedCellIgnoreDuplicate(
                eq(TEAM_ID), any(), isNull(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("検知の対象は枠を作り得るテンプレだけ（定休日・対象期間にその曜日が無いテンプレは渡さない）")
    void targetsOnlyGeneratableTemplates() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        ReservationSlotTemplateEntity tue = template(TUE_ID, ReservationDayOfWeek.TUE, BAD_STAFF);
        given(templateRepository.findByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(List.of(mon, tue));
        // 火曜は営業時間が無い（定休日）
        given(businessHourRepository.findByTeamIdOrderByIdAsc(TEAM_ID)).willReturn(List.of(open("MON")));

        service.generateForTeam(TEAM_ID, 1, USER_ID);

        assertThat(capturedTargets()).extracting(ReservationSlotTemplateEntity::getId).containsExactly(MON_ID);
    }

    @Test
    @DisplayName("日次バッチ: テンプレごとの対象期間（from 〜 horizonTo）で判定の対象を決め、期間が空なら渡さない")
    void batch_targetsByRange() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        ReservationSlotTemplateEntity tue = template(TUE_ID, ReservationDayOfWeek.TUE, BAD_STAFF);
        given(templateRepository.findByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(List.of(mon, tue));
        given(businessHourRepository.findByTeamIdOrderByIdAsc(TEAM_ID)).willReturn(List.of(open("MON"), open("TUE")));
        LocalDate horizonTo = LocalDate.of(2026, 7, 6).plusDays(27);
        // 月曜テンプレは horizon 末尾まで生成済み（期間が空）、火曜テンプレは未生成
        given(slotRepository.findMaxGeneratedSlotDateByTemplateIdClamped(MON_ID, horizonTo)).willReturn(horizonTo);
        given(slotRepository.findMaxGeneratedSlotDateByTemplateIdClamped(TUE_ID, horizonTo)).willReturn(null);

        service.generateDiffForTeam(TEAM_ID);

        assertThat(capturedTargets()).extracting(ReservationSlotTemplateEntity::getId).containsExactly(TUE_ID);
    }

    @Test
    @DisplayName("保存時の同期生成・営業時間の保存（generateForTemplates）も判定を通す。テンプレが空なら判定しない")
    void templateSave_goesThroughGuard() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        given(businessHourRepository.findByTeamIdOrderByIdAsc(TEAM_ID)).willReturn(List.of(open("MON")));

        service.generateForTemplates(TEAM_ID, List.of(), USER_ID);
        verify(staffGuard, never()).resolveStaffForGeneration(any(), anyCollection());

        service.generateForTemplate(TEAM_ID, mon, USER_ID);
        assertThat(capturedTargets()).extracting(ReservationSlotTemplateEntity::getId).containsExactly(MON_ID);
        verify(slotRepository, never()).insertGeneratedCellIgnoreDuplicate(
                any(), any(), eq(BAD_STAFF), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("臨時営業: 営業時間を見ずに、その曜日のテンプレすべてを判定の対象にする")
    void singleDay_goesThroughGuard() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        given(templateRepository.findByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(List.of(mon));
        given(staffGuard.resolveStaffForGeneration(eq(TEAM_ID), anyCollection())).willReturn(mapOf(MON_ID, null));

        service.generateSingleDay(TEAM_ID, LocalDate.of(2026, 7, 13), null, USER_ID);

        assertThat(capturedTargets()).extracting(ReservationSlotTemplateEntity::getId).containsExactly(MON_ID);
        verify(slotRepository, times(2)).insertGeneratedCellIgnoreDuplicate(
                eq(TEAM_ID), any(), isNull(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("AC3-13 担当資格の一括照会が例外なら生成全体が失敗し、枠を 1 つも作らない")
    void judgementFailure_failsGeneration() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        given(templateRepository.findByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(List.of(mon));
        given(businessHourRepository.findByTeamIdOrderByIdAsc(TEAM_ID)).willReturn(List.of(open("MON")));
        given(staffGuard.resolveStaffForGeneration(eq(TEAM_ID), anyCollection()))
                .willThrow(new IllegalStateException("照会の失敗"));

        assertThatThrownBy(() -> service.generateForTeam(TEAM_ID, 1, USER_ID)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.generateSingleDay(TEAM_ID, LocalDate.of(2026, 7, 13), null, USER_ID))
                .isInstanceOf(IllegalStateException.class);
        verify(slotRepository, never()).insertGeneratedCellIgnoreDuplicate(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("AC3-11 判定（と確保）はチャンクより前。最初のチャンクで失敗しても判定は済んでいる")
    void judgementBeforeChunks() {
        ReservationSlotTemplateEntity mon = template(MON_ID, ReservationDayOfWeek.MON, BAD_STAFF);
        given(templateRepository.findByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(List.of(mon));
        given(businessHourRepository.findByTeamIdOrderByIdAsc(TEAM_ID)).willReturn(List.of(open("MON")));
        given(staffGuard.resolveStaffForGeneration(eq(TEAM_ID), anyCollection())).willReturn(mapOf(MON_ID, null));
        given(slotRepository.insertGeneratedCellIgnoreDuplicate(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .willThrow(new IllegalStateException("チャンクの失敗"));

        assertThatThrownBy(() -> service.generateForTeam(TEAM_ID, 1, USER_ID))
                .isInstanceOf(SlotGenerationPartialException.class);
        InOrder order = inOrder(staffGuard, slotRepository);
        order.verify(staffGuard).resolveStaffForGeneration(eq(TEAM_ID), anyCollection());
        order.verify(slotRepository).insertGeneratedCellIgnoreDuplicate(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private Collection<ReservationSlotTemplateEntity> capturedTargets() {
        ArgumentCaptor<Collection<ReservationSlotTemplateEntity>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(staffGuard).resolveStaffForGeneration(eq(TEAM_ID), captor.capture());
        return captor.getValue();
    }

    private static Map<UUID, Long> mapOf(Object... kv) {
        Map<UUID, Long> map = new java.util.HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((UUID) kv[i], (Long) kv[i + 1]);
        }
        return map;
    }

    private static ReservationSlotTemplateEntity template(UUID id, ReservationDayOfWeek dow, Long staff) {
        ReservationSlotTemplateEntity entity = ReservationSlotTemplateEntity.builder()
                .teamId(TEAM_ID)
                .dayOfWeek(dow)
                .startTime(LocalTime.of(10, 0))
                .endTime(LocalTime.of(11, 0))
                .capacity(1)
                .staffUserId(staff)
                .build();
        entity.setId(id);
        return entity;
    }

    private static ReservationBusinessHourEntity open(String dow) {
        return ReservationBusinessHourEntity.builder()
                .teamId(TEAM_ID)
                .dayOfWeek(dow)
                .isOpen(true)
                .openTime(LocalTime.of(9, 0))
                .closeTime(LocalTime.of(18, 0))
                .build();
    }

    private static byte[] bytes(UUID uuid) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(16);
        buffer.putLong(uuid.getMostSignificantBits());
        buffer.putLong(uuid.getLeastSignificantBits());
        return buffer.array();
    }
}
