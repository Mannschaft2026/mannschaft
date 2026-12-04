package com.mannschaft.app.shift.entity;

import com.mannschaft.app.shift.ShiftPeriodType;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-260903-0659: {@code status = PUBLISHED ⇒ publishedAt != null} の不変条件をエンティティ側で固定する。
 *
 * <p>DB 側の CHECK 制約（{@code chk_shift_schedules_published_at}）は
 * {@code FlywayExistingDataShiftSchedulePublishedAtCheckMigrationTest} が固定する。本テストは
 * 「公開経路は {@link ShiftScheduleEntity#publish(Long)} に一元化され、それ以外で PUBLISHED に
 * された行は永続化の手前（{@code @PrePersist}/{@code @PreUpdate}）で止まる」ことを固定する。</p>
 */
@DisplayName("ShiftScheduleEntity 公開日時の整合（CMP-260903-0659）")
class ShiftScheduleEntityPublicationConsistencyTest {

    private static ShiftScheduleEntity.ShiftScheduleEntityBuilder<?, ?> base() {
        return ShiftScheduleEntity.builder()
                .teamId(1L).title("整合").periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 1, 1)).endDate(LocalDate.of(2026, 1, 7));
    }

    @Test
    @DisplayName("AC-1 publish() は status と publishedAt / publishedBy を同時に設定する")
    void publishは公開日時を必ず設定する() {
        ShiftScheduleEntity entity = base().status(ShiftScheduleStatus.ADJUSTING).build();

        entity.publish(42L);

        assertThat(entity.getStatus()).isEqualTo(ShiftScheduleStatus.PUBLISHED);
        assertThat(entity.getPublishedAt()).isNotNull();
        assertThat(entity.getPublishedBy()).isEqualTo(42L);
        assertThatCode(entity::assertPublicationConsistency).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("AC-2 PUBLISHED かつ publishedAt なしは永続化前検査で IllegalStateException")
    void PUBLISHEDで公開日時なしは拒否される() {
        ShiftScheduleEntity entity = base().status(ShiftScheduleStatus.PUBLISHED).build();

        assertThatThrownBy(entity::assertPublicationConsistency)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("publishedAt");
    }

    @ParameterizedTest
    @EnumSource(value = ShiftScheduleStatus.class, names = "PUBLISHED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("AC-3 PUBLISHED 以外は publishedAt の有無を問わない（片方向の不変条件）")
    void PUBLISHED以外は公開日時の有無を問わない(ShiftScheduleStatus status) {
        assertThatCode(() -> base().status(status).build().assertPublicationConsistency())
                .doesNotThrowAnyException();
        assertThatCode(() -> base().status(status).publishedAt(LocalDateTime.of(2026, 1, 1, 9, 0))
                .build().assertPublicationConsistency())
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("AC-3 archive() は公開日時を保持する（ARCHIVED の可視性判定が参照するため）")
    void archiveは公開日時を保持する() {
        ShiftScheduleEntity entity = base().status(ShiftScheduleStatus.ADJUSTING).build();
        entity.publish(42L);
        LocalDateTime publishedAt = entity.getPublishedAt();

        entity.archive();

        assertThat(entity.getStatus()).isEqualTo(ShiftScheduleStatus.ARCHIVED);
        assertThat(entity.getPublishedAt()).isEqualTo(publishedAt);
    }

    @Test
    @DisplayName("AC-2 検査は INSERT と UPDATE の両方の直前に走る（@PrePersist / @PreUpdate）")
    void 検査はJPAの永続化コールバックに登録されている() throws Exception {
        Method method = ShiftScheduleEntity.class.getDeclaredMethod("assertPublicationConsistency");

        assertThat(method.isAnnotationPresent(PrePersist.class)).isTrue();
        assertThat(method.isAnnotationPresent(PreUpdate.class)).isTrue();
    }
}
