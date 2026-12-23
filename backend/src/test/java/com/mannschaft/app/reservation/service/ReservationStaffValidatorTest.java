package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.reservation.ReservationErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261216-1048 PR-2 AC2-4: 予約の担当スタッフの検証は、カルテ・施術記録と同じ担当者の判定
 * （{@link ScopeContentAccessGate#isActiveTeamStaff}）を使い、在籍だけの判定（isMemberForWrite）を使わない。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReservationStaffValidator 単体テスト（CMP-261216-1048）")
class ReservationStaffValidatorTest {

    private static final Long TEAM_ID = 1L;
    private static final Long STAFF_ID = 777L;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private ReservationStaffValidator validator;

    @Test
    @DisplayName("担当者になれない人は 057 で、在籍だけの判定は呼ばない")
    void ineligible_isRejectedWith057() {
        given(scopeContentAccessGate.isActiveTeamStaff(STAFF_ID, TEAM_ID)).willReturn(false);

        assertThatThrownBy(() -> validator.requireAssignable(TEAM_ID, STAFF_ID))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        org.assertj.core.api.Assertions.assertThat(e.getErrorCode())
                                .isEqualTo(ReservationErrorCode.STAFF_NOT_ASSIGNABLE));
        verify(scopeContentAccessGate, never()).isMemberForWrite(any(), any(), anyString());
    }

    @Test
    @DisplayName("担当者になれる人は通る")
    void eligible_passes() {
        given(scopeContentAccessGate.isActiveTeamStaff(STAFF_ID, TEAM_ID)).willReturn(true);

        assertThatCode(() -> validator.requireAssignable(TEAM_ID, STAFF_ID)).doesNotThrowAnyException();
        verify(scopeContentAccessGate, never()).isMemberForWrite(any(), any(), anyString());
    }

    @Test
    @DisplayName("null は担当なし・据え置きとして検証しない（照会もしない）")
    void null_isNotChecked() {
        assertThatCode(() -> validator.requireAssignable(TEAM_ID, null)).doesNotThrowAnyException();
        verifyNoInteractions(scopeContentAccessGate);
    }
}
