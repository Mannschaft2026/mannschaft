package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.recruitment.PenaltyApplyScope;
import com.mannschaft.app.recruitment.PenaltyLiftReason;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.event.RecruitmentPenaltyLiftedNotificationEvent;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.HashSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link RecruitmentPenaltyRecomputeBatch} の単体テスト。
 * F03.11 Phase5b ペナルティ再計算バッチの主要パスを検証する。
 *
 * <p>本テストは、閾値を下回って解除された行が絞り込みから外れて母集合が
 * 縮んでいく状況でも、キーセットページングにより全アクティブペナルティが
 * 取りこぼしなく再判定されることを守る番人である。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RecruitmentPenaltyRecomputeBatch 単体テスト")
class RecruitmentPenaltyRecomputeBatchTest {

    @Mock
    private RecruitmentUserPenaltyRepository penaltyRepository;

    @Mock
    private RecruitmentPenaltySettingRepository settingRepository;

    @Mock
    private RecruitmentNoShowRecordRepository noShowRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private RecruitmentPenaltyRecomputeBatch batch;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        var worker = new RecruitmentPenaltyRecomputeService(
                penaltyRepository, settingRepository, noShowRepository, eventPublisher, clock);
        batch = new RecruitmentPenaltyRecomputeBatch(penaltyRepository, worker);
    }

    private void runBatch() {
        // 単体テストは永続化層だけを差し替えて実処理を呼ぶ。トランザクションは MySQL 統合テストで確認する。
        try (var transactionGuard = mockStatic(RecruitmentPenaltyTransactions.class)) {
            batch.recomputePenalties();
        }
    }

    private void stubCurrentPenalty(RecruitmentUserPenaltyEntity penalty) {
        given(penaltyRepository.lockUserForPenalty(penalty.getUserId())).willReturn(penalty.getUserId());
        given(penaltyRepository.lockUnliftedPenalty(penalty.getId())).willReturn(Optional.of(penalty.getId()));
        given(penaltyRepository.findById(penalty.getId())).willReturn(Optional.of(penalty));
    }

    @Nested
    @DisplayName("recomputePenalties - バッチメインループ")
    class RecomputePenalties {

        @Test
        @DisplayName("アクティブペナルティが0件 → 何もしない")
        void recomputePenalties_noActivePenalties_doesNothing() {
            // given
            given(penaltyRepository.findActivePenaltiesAfterId(any(), anyLong(), any(Pageable.class)))
                    .willReturn(Collections.emptyList());

            // when
            runBatch();

            // then
            verify(penaltyRepository, never()).liftUnliftedPenalty(any(), any(), any());
        }

        /**
         * 取りこぼし検出テスト（キーセット化の中核 AC）。
         *
         * <p>チャンクサイズ(500)を超える件数を用意し、「一部の行だけが解除されて
         * 絞り込みから外れる」状況をインメモリ Fake ({@link FakePenaltyStore}) で再現する。</p>
         *
         * <p>解除条件: 設定が無効化されている（{@code enabled=false}）→ 即解除。
         * 偶数IDのペナルティは無効化された設定に紐付けており、1回の走査で
         * {@code liftedAt} がセットされて絞り込みから外れる。旧実装（OFFSET を
         * 「取得件数ぶん進める」方式）だと、この脱落によって後続ページの一部が
         * 永久に読み飛ばされる。</p>
         */
        @Test
        @DisplayName("一部の行が解除されて絞り込みから外れても全件が再判定される（キーセット方式）")
        void recomputePenalties_shrinkingFilter_processesAllPenaltiesWithoutLoss() {
            // given: 偶数IDは無効化された設定に紐付け（即解除対象）、
            // 奇数IDは有効な設定だが閾値以上のNO_SHOWが残っており解除されない。
            int totalCount = 600;

            RecruitmentPenaltySettingEntity disabledSetting = buildSetting(1L, false);
            RecruitmentPenaltySettingEntity enabledSetting = buildSetting(2L, true);

            List<RecruitmentUserPenaltyEntity> allPenalties = new ArrayList<>();
            for (long id = 1; id <= totalCount; id++) {
                boolean useDisabledSetting = (id % 2 == 0);
                Long settingId = useDisabledSetting ? disabledSetting.getId() : enabledSetting.getId();
                var penalty = buildPenalty(id, settingId);
                allPenalties.add(penalty);
                stubCurrentPenalty(penalty);
            }

            given(settingRepository.findById(disabledSetting.getId())).willReturn(Optional.of(disabledSetting));
            given(settingRepository.findById(enabledSetting.getId())).willReturn(Optional.of(enabledSetting));
            // 奇数ID側（有効設定）は閾値を下回らない前提（解除されない）
            given(noShowRepository.countConfirmedNoShowsForPenalty(any(), anyInt(), anyBoolean(), anyString(), anyLong(), anyLong())).willReturn(99L);

            FakePenaltyStore store = new FakePenaltyStore(allPenalties);
            given(penaltyRepository.findActivePenaltiesAfterId(any(), any(Long.class), any(Pageable.class)))
                    .willAnswer(invocation -> {
                        long cursor = invocation.getArgument(1);
                        Pageable pageable = invocation.getArgument(2);
                        return store.findByCursor(cursor, pageable.getPageSize());
                    });
            given(penaltyRepository.liftUnliftedPenalty(any(), any(), eq(PenaltyLiftReason.DISPUTE_REVOKED)))
                    .willAnswer(invocation -> store.lift(invocation.getArgument(0)));

            // when
            runBatch();

            // then: 全件が再判定のため走査されている（取りこぼしゼロ）
            assertThat(store.scannedIds())
                    .as("全アクティブペナルティが取りこぼしなく再判定されること")
                    .containsExactlyInAnyOrderElementsOf(
                            allPenalties.stream().map(RecruitmentUserPenaltyEntity::getId).collect(Collectors.toList()));
            assertThat(store.scannedIds()).hasSize(totalCount);

            // 偶数ID(無効設定紐付け)は全て解除されている
            assertThat(store.liftedIds).hasSize(totalCount / 2).allSatisfy(id -> assertThat(id % 2).isZero());

            ArgumentCaptor<RecruitmentPenaltyLiftedNotificationEvent> events =
                    ArgumentCaptor.forClass(RecruitmentPenaltyLiftedNotificationEvent.class);
            verify(eventPublisher, times(totalCount / 2)).publishEvent(events.capture());
            assertThat(events.getAllValues()).allSatisfy(event ->
                    assertThat(event.liftReason()).isEqualTo(PenaltyLiftReason.DISPUTE_REVOKED));
        }

        @Test
        @DisplayName("解除対象がないと通知を発行しない")
        void recomputePenalties_withoutRevocation_doesNotPublish() {
            RecruitmentPenaltySettingEntity enabledSetting = buildSetting(1L, true);
            RecruitmentUserPenaltyEntity penalty = buildPenalty(10L, enabledSetting.getId());
            stubCurrentPenalty(penalty);
            given(penaltyRepository.findActivePenaltiesAfterId(any(), anyLong(), any(Pageable.class)))
                    .willReturn(List.of(penalty));
            given(settingRepository.findById(enabledSetting.getId())).willReturn(Optional.of(enabledSetting));
            given(noShowRepository.countConfirmedNoShowsForPenalty(anyLong(), anyInt(), anyBoolean(), anyString(), anyLong(), anyLong())).willReturn(3L);

            runBatch();

            verify(penaltyRepository, never()).liftUnliftedPenalty(any(), any(), any());
            verify(eventPublisher, never()).publishEvent(any());
            assertThat(penalty.getLiftedAt()).isNull();
        }

        @Test
        @DisplayName("NO_SHOW 件数が閾値を下回ると本人への解除通知を発行する")
        void recomputePenalties_belowThreshold_publishesToOwner() {
            RecruitmentPenaltySettingEntity enabledSetting = buildSetting(1L, true);
            RecruitmentUserPenaltyEntity penalty = buildPenalty(10L, enabledSetting.getId());
            stubCurrentPenalty(penalty);
            given(penaltyRepository.findActivePenaltiesAfterId(any(), anyLong(), any(Pageable.class)))
                    .willReturn(List.of(penalty));
            given(settingRepository.findById(enabledSetting.getId())).willReturn(Optional.of(enabledSetting));
            given(noShowRepository.countConfirmedNoShowsForPenalty(anyLong(), anyInt(), anyBoolean(), anyString(), anyLong(), anyLong())).willReturn(2L);
            given(penaltyRepository.liftUnliftedPenalty(eq(10L), any(), eq(PenaltyLiftReason.DISPUTE_REVOKED)))
                    .willReturn(1);

            runBatch();

            assertThat(penalty.getLiftedAt()).isNull();
            ArgumentCaptor<RecruitmentPenaltyLiftedNotificationEvent> events =
                    ArgumentCaptor.forClass(RecruitmentPenaltyLiftedNotificationEvent.class);
            verify(eventPublisher).publishEvent(events.capture());
            assertThat(events.getValue().recipientUserId()).isEqualTo(penalty.getUserId());
            assertThat(events.getValue().liftReason()).isEqualTo(PenaltyLiftReason.DISPUTE_REVOKED);
        }
    }

    // ==========================================================
    // ヘルパー
    // ==========================================================

    private RecruitmentPenaltySettingEntity buildSetting(Long id, boolean enabled) {
        RecruitmentPenaltySettingEntity setting = RecruitmentPenaltySettingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM)
                .scopeId(1L)
                .build();
        setting.update(enabled, 3, 180, 30, PenaltyApplyScope.THIS_SCOPE_ONLY, false, 14);
        setField(setting, "id", id);
        return setting;
    }

    private RecruitmentUserPenaltyEntity buildPenalty(Long id, Long settingId) {
        LocalDateTime now = LocalDateTime.of(2026, 1, 1, 9, 0);
        RecruitmentUserPenaltyEntity penalty = RecruitmentUserPenaltyEntity.builder()
                .userId(id)
                .scopeType(RecruitmentScopeType.TEAM)
                .scopeId(1L)
                .triggeredBySettingId(settingId)
                .triggeredNoShowCount(3)
                .startedAt(now)
                .expiresAt(now.plusDays(30))
                .build();
        setField(penalty, "id", id);
        return penalty;
    }

    private void setField(Object entity, String name, Object value) {
        Class<?> clazz = entity.getClass();
        while (clazz != null) {
            try {
                Field f = clazz.getDeclaredField(name);
                f.setAccessible(true);
                f.set(entity, value);
                return;
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            } catch (IllegalAccessException e) {
                // テストフィクスチャ構築の失敗は原因を保持したまま送出する（握り潰さない）
                throw new IllegalStateException("failed to set field: " + name, e);
            }
        }
        throw new IllegalStateException("field not found: " + name);
    }

    /**
     * DB のキーセットフィルタ（{@code id > cursor AND liftedAt IS NULL AND expiresAt > now}）と
     * 同じ意味論をインメモリで再現する Fake ストア。
     */
    private static class FakePenaltyStore {
        private final List<RecruitmentUserPenaltyEntity> penalties;
        private final List<Long> scannedIds = new ArrayList<>();
        private final Set<Long> liftedIds = new HashSet<>();

        FakePenaltyStore(List<RecruitmentUserPenaltyEntity> penalties) {
            this.penalties = penalties;
        }

        List<RecruitmentUserPenaltyEntity> findByCursor(long cursor, int pageSize) {
            return penalties.stream()
                    .filter(p -> p.getId() > cursor)
                    .filter(p -> !liftedIds.contains(p.getId()))
                    .sorted((a, b) -> Long.compare(a.getId(), b.getId()))
                    .limit(pageSize)
                    .peek(p -> scannedIds.add(p.getId()))
                    .collect(Collectors.toList());
        }

        List<Long> scannedIds() {
            return scannedIds;
        }

        int lift(Long id) {
            return liftedIds.add(id) ? 1 : 0;
        }
    }
}
