package com.mannschaft.app.shift;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-260910-1812: シフトスケジュールの遷移表を固定する。
 *
 * <p>2026-12-04 マスター判断: 前進（1段ずつ）とアーカイブ（PUBLISHED から）を許し、
 * 後戻りは PUBLISHED → ADJUSTING（公開取消）と ADJUSTING → COLLECTING（希望収集への差し戻し）の2つだけ。
 * PUBLISHED → COLLECTING などの大きな後戻り、その他の後戻り、飛び越し、同一状態への再遷移、
 * ARCHIVED からは PUBLISHED（アーカイブ解除。CMP-261203-1211 PR-2・専用の unarchive() だけ）以外へは不可。</p>
 *
 * <p>API 経由の拒否（409 SHIFT_012・副作用なし）は {@code ShiftScheduleTransitionContractIT} が実DBで固定する。</p>
 */
@DisplayName("CMP-260910-1812 シフトスケジュールの遷移表")
class ShiftScheduleStatusTransitionTableTest {

    @ParameterizedTest(name = "{0} → {1}: 許可={2}")
    @CsvSource({
            "DRAFT,DRAFT,false", "DRAFT,COLLECTING,true", "DRAFT,ADJUSTING,false",
            "DRAFT,PUBLISHED,false", "DRAFT,ARCHIVED,false",
            "COLLECTING,DRAFT,false", "COLLECTING,COLLECTING,false", "COLLECTING,ADJUSTING,true",
            "COLLECTING,PUBLISHED,false", "COLLECTING,ARCHIVED,false",
            "ADJUSTING,DRAFT,false", "ADJUSTING,COLLECTING,true", "ADJUSTING,ADJUSTING,false",
            "ADJUSTING,PUBLISHED,true", "ADJUSTING,ARCHIVED,false",
            "PUBLISHED,DRAFT,false", "PUBLISHED,COLLECTING,false", "PUBLISHED,ADJUSTING,true",
            "PUBLISHED,PUBLISHED,false", "PUBLISHED,ARCHIVED,true",
            "ARCHIVED,DRAFT,false", "ARCHIVED,COLLECTING,false", "ARCHIVED,ADJUSTING,false",
            "ARCHIVED,PUBLISHED,true", "ARCHIVED,ARCHIVED,false"
    })
    @DisplayName("遷移表: 全25組の許否")
    void 全25組の許否を固定する(ShiftScheduleStatus from, ShiftScheduleStatus to, boolean allowed) {
        assertThat(from.canTransitionTo(to)).isEqualTo(allowed);
        assertThat(from.allowedTransitions().contains(to)).isEqualTo(allowed);
    }

    @ParameterizedTest
    @EnumSource(ShiftScheduleStatus.class)
    @DisplayName("遷移先 null は常に不可")
    void null遷移先は不可(ShiftScheduleStatus from) {
        assertThat(from.canTransitionTo(null)).isFalse();
    }

    @Test
    @DisplayName("許可は7組だけ（表の外に許可が紛れ込まない）")
    void 許可は7組だけ() {
        Set<String> allowed = Arrays.stream(ShiftScheduleStatus.values())
                .flatMap(from -> from.allowedTransitions().stream().map(to -> from + "->" + to))
                .collect(Collectors.toSet());
        assertThat(allowed).containsExactlyInAnyOrder(
                "DRAFT->COLLECTING", "COLLECTING->ADJUSTING",
                "ADJUSTING->PUBLISHED", "ADJUSTING->COLLECTING",
                "PUBLISHED->ADJUSTING", "PUBLISHED->ARCHIVED",
                "ARCHIVED->PUBLISHED");
    }

    @Test
    @DisplayName("allowedTransitions は呼び出し側から書き換えられない")
    void 遷移先集合は変更不可() {
        assertThatThrownBy(() -> ShiftScheduleStatus.DRAFT.allowedTransitions().add(ShiftScheduleStatus.ARCHIVED))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(ShiftScheduleStatus.DRAFT.canTransitionTo(ShiftScheduleStatus.ARCHIVED)).isFalse();
    }

    /**
     * エンティティの遷移メソッドも同じ表を通る（バッチ等の別経路が表を迂回できない）。
     */
    @Nested
    @DisplayName("エンティティの遷移メソッドは遷移表で検査する")
    class EntityGuard {

        @ParameterizedTest(name = "{0} から {1}")
        @CsvSource({
                "DRAFT,COLLECTING", "DRAFT,ADJUSTING", "DRAFT,PUBLISHED", "DRAFT,ARCHIVED",
                "COLLECTING,COLLECTING", "COLLECTING,ADJUSTING", "COLLECTING,PUBLISHED", "COLLECTING,ARCHIVED",
                "ADJUSTING,COLLECTING", "ADJUSTING,ADJUSTING", "ADJUSTING,PUBLISHED", "ADJUSTING,ARCHIVED",
                "PUBLISHED,COLLECTING", "PUBLISHED,ADJUSTING", "PUBLISHED,PUBLISHED", "PUBLISHED,ARCHIVED",
                "ARCHIVED,COLLECTING", "ARCHIVED,ADJUSTING", "ARCHIVED,PUBLISHED", "ARCHIVED,ARCHIVED"
        })
        @DisplayName("全20組（遷移メソッド4種 × 遷移元5種）")
        void 遷移メソッドは表に従う(ShiftScheduleStatus from, ShiftScheduleStatus to) {
            ShiftScheduleEntity entity = schedule(from);
            LocalDateTime publishedAtBefore = entity.getPublishedAt();
            Long publishedByBefore = entity.getPublishedBy();

            // ARCHIVED → PUBLISHED は表の上では許可だが、publish() では行えない（専用の unarchive() だけ。CMP-261203-1211 PR-2）
            boolean allowedByMethod = from.canTransitionTo(to)
                    && !(from == ShiftScheduleStatus.ARCHIVED && to == ShiftScheduleStatus.PUBLISHED);
            if (!allowedByMethod) {
                assertThatThrownBy(() -> invoke(entity, to))
                        .isInstanceOf(BusinessException.class)
                        .extracting(e -> ((BusinessException) e).getErrorCode())
                        .isEqualTo(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
                assertThat(entity.getStatus()).as("拒否時は状態を変えない").isEqualTo(from);
                assertThat(entity.getPublishedAt()).as("拒否時は公開日時を変えない").isEqualTo(publishedAtBefore);
                assertThat(entity.getPublishedBy()).as("拒否時は公開者を変えない").isEqualTo(publishedByBefore);
                return;
            }
            invoke(entity, to);
            assertThat(entity.getStatus()).isEqualTo(to);
        }

        @Test
        @DisplayName("公開取消（PUBLISHED → ADJUSTING）は公開日時・公開者を残す")
        void 公開取消は公開日時を残す() {
            ShiftScheduleEntity entity = schedule(ShiftScheduleStatus.PUBLISHED);
            LocalDateTime publishedAt = entity.getPublishedAt();

            entity.startAdjusting();

            assertThat(entity.getStatus()).isEqualTo(ShiftScheduleStatus.ADJUSTING);
            assertThat(entity.getPublishedAt()).isEqualTo(publishedAt);
            assertThat(entity.getPublishedBy()).isEqualTo(10L);
        }

        @Test
        @DisplayName("公開取消の後の再公開は公開日時・公開者を更新する")
        void 再公開は公開日時を更新する() {
            ShiftScheduleEntity entity = schedule(ShiftScheduleStatus.PUBLISHED);
            entity.startAdjusting();

            entity.publish(20L);

            assertThat(entity.getStatus()).isEqualTo(ShiftScheduleStatus.PUBLISHED);
            assertThat(entity.getPublishedAt()).isAfter(LocalDateTime.of(2026, 2, 20, 10, 0));
            assertThat(entity.getPublishedBy()).isEqualTo(20L);
        }

        @Test
        @DisplayName("希望収集への差し戻し（ADJUSTING → COLLECTING）は提出期限・リマインド送信済みの印・公開履歴を変えない")
        void 差し戻しは期限とリマインド印を変えない() {
            LocalDateTime deadline = LocalDateTime.of(2026, 2, 25, 23, 59);
            ShiftScheduleEntity entity = ShiftScheduleEntity.builder()
                    .teamId(1L).title("CMP1812").periodType(ShiftPeriodType.WEEKLY)
                    .startDate(LocalDate.of(2026, 3, 1)).endDate(LocalDate.of(2026, 3, 7))
                    .status(ShiftScheduleStatus.ADJUSTING).createdBy(10L)
                    .requestDeadline(deadline).isReminderSent(true).isReminderSent48h(true)
                    .build();

            entity.startCollecting();

            assertThat(entity.getStatus()).isEqualTo(ShiftScheduleStatus.COLLECTING);
            assertThat(entity.getRequestDeadline()).isEqualTo(deadline);
            assertThat(entity.getIsReminderSent()).isTrue();
            assertThat(entity.getIsReminderSent48h()).isTrue();
            assertThat(entity.getPublishedAt()).isNull();
        }

        @Test
        @DisplayName("アーカイブ解除（unarchive）: PUBLISHED に戻り generation が +1、公開日時・公開者は残す")
        void アーカイブ解除はPUBLISHEDに戻り世代が進む() {
            ShiftScheduleEntity entity = schedule(ShiftScheduleStatus.ARCHIVED);
            entity.setPublicationGeneration(3L);
            LocalDateTime publishedAt = entity.getPublishedAt();

            entity.unarchive();

            assertThat(entity.getStatus()).isEqualTo(ShiftScheduleStatus.PUBLISHED);
            assertThat(entity.getPublicationGeneration()).isEqualTo(4L);
            assertThat(entity.getPublishedAt()).isEqualTo(publishedAt);
            assertThat(entity.getPublishedBy()).isEqualTo(10L);
        }

        @ParameterizedTest
        @EnumSource(value = ShiftScheduleStatus.class, names = "ARCHIVED", mode = EnumSource.Mode.EXCLUDE)
        @DisplayName("アーカイブ解除は ARCHIVED 以外では SHIFT_012 で拒否し、状態・世代を変えない")
        void アーカイブ解除はARCHIVED以外で拒否する(ShiftScheduleStatus from) {
            ShiftScheduleEntity entity = schedule(from);

            assertThatThrownBy(entity::unarchive)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
            assertThat(entity.getStatus()).isEqualTo(from);
            assertThat(entity.getPublicationGeneration()).isZero();
        }

        @Test
        @DisplayName("一度も公開されていない（publishedAt が NULL）ARCHIVED は SHIFT_052 で拒否する")
        void 未公開のアーカイブは解除できない() {
            ShiftScheduleEntity entity = schedule(ShiftScheduleStatus.ARCHIVED).toBuilder().publishedAt(null).build();

            assertThatThrownBy(entity::unarchive)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ShiftErrorCode.NEVER_PUBLISHED_SCHEDULE_CANNOT_UNARCHIVE);
            assertThat(entity.getStatus()).isEqualTo(ShiftScheduleStatus.ARCHIVED);
        }

        private void invoke(ShiftScheduleEntity entity, ShiftScheduleStatus to) {
            switch (to) {
                case COLLECTING -> entity.startCollecting();
                case ADJUSTING -> entity.startAdjusting();
                case PUBLISHED -> entity.publish(20L);
                case ARCHIVED -> entity.archive();
                default -> throw new IllegalArgumentException("遷移メソッドの無い遷移先: " + to);
            }
        }

        private ShiftScheduleEntity schedule(ShiftScheduleStatus status) {
            boolean published = EnumSet.of(ShiftScheduleStatus.PUBLISHED, ShiftScheduleStatus.ARCHIVED)
                    .contains(status);
            return ShiftScheduleEntity.builder()
                    .teamId(1L).title("CMP1812").periodType(ShiftPeriodType.WEEKLY)
                    .startDate(LocalDate.of(2026, 3, 1)).endDate(LocalDate.of(2026, 3, 7))
                    .status(status).createdBy(10L)
                    .publishedAt(published ? LocalDateTime.of(2026, 2, 20, 10, 0) : null)
                    .publishedBy(published ? 10L : null)
                    .build();
        }
    }
}
