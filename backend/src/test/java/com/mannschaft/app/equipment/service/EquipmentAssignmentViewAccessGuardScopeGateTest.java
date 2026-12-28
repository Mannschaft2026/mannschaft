package com.mannschaft.app.equipment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.repository.EquipmentAssignmentRepository;
import com.mannschaft.app.equipment.repository.EquipmentItemRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link EquipmentAssignmentViewAccessGuard} の閲覧資格が共通の門（非公開チームの閲覧上限）に従うことの単体テスト
 * （CMP-261124-0159 PR-W2）。資格の無い者（サポーター・ゲスト・部外者）には貸出記録の実在を漏らさず何もせず通す。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EquipmentAssignmentViewAccessGuard 閲覧上限 単体テスト")
class EquipmentAssignmentViewAccessGuardScopeGateTest {

    @Mock private EquipmentItemRepository itemRepository;
    @Mock private EquipmentAssignmentRepository assignmentRepository;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;

    @InjectMocks private EquipmentAssignmentViewAccessGuard guard;

    private static final Long TEAM_ID = 1L;
    private static final Long ITEM_ID = 10L;
    private static final Long USER_ID = 100L;

    private EquipmentItemEntity item() {
        EquipmentItemEntity entity = EquipmentItemEntity.builder().teamId(TEAM_ID).name("ボール").build();
        org.springframework.test.util.ReflectionTestUtils.setField(entity, "id", ITEM_ID);
        return entity;
    }

    @Test
    @DisplayName("門が拒否する者（上限を越えるサポーター等）には貸出記録を見ずに通す（実在を漏らさない）")
    void 門拒否は貸出記録を見ずに通す() {
        given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(item()));
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        guard.requireTeamItemAssignments(TEAM_ID, ITEM_ID, List.of(999L), USER_ID);

        verifyNoInteractions(assignmentRepository);
    }

    @Test
    @DisplayName("門が許す者には、見えない貸出記録を ASSIGNMENT_NOT_FOUND（不在と同一）にする")
    void 門許可は見えない記録を不在にする() {
        given(itemRepository.findByIdAndTeamId(ITEM_ID, TEAM_ID)).willReturn(Optional.of(item()));
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isActiveUser(USER_ID)).willReturn(true);
        given(accessControlService.isRegularMemberOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(assignmentRepository.countByEquipmentItemIdAndIdIn(ITEM_ID, Set.of(999L))).willReturn(0L);

        assertThatThrownBy(() -> guard.requireTeamItemAssignments(TEAM_ID, ITEM_ID, List.of(999L), USER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                        .isEqualTo("EQUIPMENT_002"));
    }
}
