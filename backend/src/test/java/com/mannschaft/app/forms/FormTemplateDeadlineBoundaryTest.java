package com.mannschaft.app.forms;

import com.mannschaft.app.forms.entity.FormTemplateEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 契約 B5: 締切の「ちょうど」の判定。HTTP 経由では現在時刻を固定できないため、判定する
 * エンティティで固定する（締切の直前・経過後の HTTP の検査は {@link FormSubmissionSubmitRuleContractIT}）。
 */
@DisplayName("フォームテンプレートの締切の境界（B5）")
class FormTemplateDeadlineBoundaryTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 26, 12, 0);

    @Test
    @DisplayName("B5（回帰ガード）: 締切ちょうどは過ぎていない。1ナノ秒でも後なら過ぎている。締切なしは過ぎない")
    void B5_締切ちょうどは可() {
        try (MockedStatic<LocalDateTime> clock =
                     Mockito.mockStatic(LocalDateTime.class, Answers.CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(NOW);

            assertThat(passed(NOW)).isFalse();
            assertThat(passed(NOW.minusNanos(1))).isTrue();
            assertThat(passed(null)).isFalse();
        }
    }

    private boolean passed(LocalDateTime deadline) {
        return FormTemplateEntity.builder().scopeType("teams").scopeId(1L).name("締切").deadline(deadline)
                .build().isDeadlinePassed();
    }
}
