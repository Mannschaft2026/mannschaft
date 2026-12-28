package com.mannschaft.app.workflow;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestApproverRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import com.mannschaft.app.workflow.service.WorkflowRequestAccessGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * {@link WorkflowRequestAccessGuard} の単体テスト。申請を見られる条件の組合せを固定する（実 DB の契約は
 * {@code WorkflowApprovalFlowContractIT} の「申請の可視性」）。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("WorkflowRequestAccessGuard 単体テスト")
class WorkflowRequestAccessGuardTest {

    private static final Long REQUEST_ID = 200L;
    private static final Long SCOPE_ID = 1L;
    private static final Long REQUESTER = 10L;
    private static final Long OTHER = 11L;

    @Mock
    private WorkflowRequestRepository requestRepository;

    @Mock
    private WorkflowRequestApproverRepository approverRepository;

    @Mock
    private ScopeContentAccessGate gate;

    @InjectMocks
    private WorkflowRequestAccessGuard accessGuard;

    @BeforeEach
    void setUp() {
        given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(request(REQUESTER)));
    }

    /** actor: 申請者本人か / reader: スコープの中身を見られる在籍者か / beyondCap: 親チーム上限を越えるか。 */
    @ParameterizedTest(name = "申請者={0} 在籍={1} 上限超={2} 管理者={3} 承認者={4} → 見える={5}")
    @CsvSource({
            "true,  true,  false, false, false, true",   // 申請者本人
            "true,  false, false, false, false, true",   // 在籍を失った申請者本人（公開側のチーム）
            "true,  false, true,  false, false, false",  // 在籍を失った申請者本人（非公開チーム）
            "false, true,  false, true,  false, true",   // 管理者
            "false, false, false, true,  false, true",   // 在籍行の無い管理者（公開側のチーム・組織）
            "false, false, true,  true,  false, false",  // 在籍なしでロールだけ残った元管理者（非公開チーム）
            "false, true,  false, false, true,  true",   // 承認者
            "false, false, false, false, true,  false",  // 在籍を失った承認者
            "false, true,  false, false, false, false",  // 無関係の在籍者
            "false, false, false, false, false, false",  // 部外者
    })
    void 見られる条件(boolean requester, boolean reader, boolean beyondCap, boolean admin, boolean approver,
                 boolean visible) {
        Long actor = requester ? REQUESTER : OTHER;
        given(gate.canAccessScopeContent(actor, SCOPE_ID, "TEAM")).willReturn(reader);
        given(gate.isBeyondTeamContentCap(actor, SCOPE_ID, "TEAM")).willReturn(beyondCap);
        given(gate.isScopeAdminOrAbove(actor, SCOPE_ID, "TEAM")).willReturn(admin);
        given(approverRepository.existsApproverOfRequest(REQUEST_ID, actor)).willReturn(approver);

        if (visible) {
            assertThat(accessGuard.findVisibleOrThrow(REQUEST_ID, actor).getId()).isEqualTo(REQUEST_ID);
        } else {
            assertNotFound(REQUEST_ID, actor);
        }
    }

    @Test
    @DisplayName("申請者の居ないシステム起票の申請は、利用者が不明なときも無関係の在籍者にも見せない")
    void システム起票の申請() {
        given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(request(null)));
        given(gate.canAccessScopeContent(OTHER, SCOPE_ID, "TEAM")).willReturn(true);

        assertNotFound(REQUEST_ID, null);
        assertNotFound(REQUEST_ID, OTHER);
    }

    @Test
    @DisplayName("存在しない申請は、見られない申請と同じ 404")
    void 存在しない申請() {
        assertNotFound(999L, REQUESTER);
    }

    private void assertNotFound(Long requestId, Long actor) {
        assertThatThrownBy(() -> accessGuard.findVisibleOrThrow(requestId, actor))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(WorkflowErrorCode.REQUEST_NOT_FOUND));
    }

    private static WorkflowRequestEntity request(Long requestedBy) {
        WorkflowRequestEntity request = WorkflowRequestEntity.builder()
                .templateId(1L).scopeType("teams").scopeId(SCOPE_ID).title("申請").requestedBy(requestedBy).build();
        ReflectionTestUtils.setField(request, "id", REQUEST_ID);
        return request;
    }
}
