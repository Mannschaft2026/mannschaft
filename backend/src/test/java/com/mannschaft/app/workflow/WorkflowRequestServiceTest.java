package com.mannschaft.app.workflow;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.workflow.dto.CreateWorkflowRequestRequest;
import com.mannschaft.app.workflow.dto.UpdateWorkflowRequestRequest;
import com.mannschaft.app.workflow.dto.WorkflowRequestResponse;
import com.mannschaft.app.workflow.entity.WorkflowRequestApproverEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestStepEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateStepEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestApproverRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestAttachmentRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestStepRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateStepRepository;
import com.mannschaft.app.workflow.service.WorkflowRequestService;
import com.mannschaft.app.workflow.service.WorkflowTemplateService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link WorkflowRequestService} の単体テスト。
 * 申請のCRUD・提出・取り下げ・ステータス管理を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("WorkflowRequestService 単体テスト")
class WorkflowRequestServiceTest {

    @Mock
    private WorkflowRequestRepository requestRepository;

    @Mock
    private WorkflowRequestStepRepository requestStepRepository;

    @Mock
    private WorkflowRequestApproverRepository approverRepository;

    @Mock
    private WorkflowRequestAttachmentRepository attachmentRepository;

    @Mock
    private StorageAclService storageAclService;

    @Mock
    private WorkflowTemplateStepRepository templateStepRepository;

    @Mock
    private WorkflowTemplateService templateService;

    @Mock
    private WorkflowMapper workflowMapper;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private WorkflowRequestService workflowRequestService;

    private static final Long REQUEST_ID = 200L;
    private static final Long TEMPLATE_ID = 100L;
    private static final Long SCOPE_ID = 1L;
    private static final Long USER_ID = 10L;
    private static final String SCOPE_TYPE = "TEAM";

    private WorkflowTemplateEntity createActiveTemplate() {
        return WorkflowTemplateEntity.builder()
                .scopeType(SCOPE_TYPE).scopeId(SCOPE_ID).name("承認フロー")
                .createdBy(1L).build();
    }

    private WorkflowRequestEntity createDraftRequest() {
        return WorkflowRequestEntity.builder()
                .templateId(TEMPLATE_ID).scopeType(SCOPE_TYPE).scopeId(SCOPE_ID)
                .title("休暇申請").requestedBy(USER_ID).build();
    }

    @Nested
    @DisplayName("createRequest")
    class CreateRequest {

        @Test
        @DisplayName("申請作成_正常_レスポンス返却")
        void 申請作成_正常_レスポンス返却() {
            // Given
            CreateWorkflowRequestRequest request = new CreateWorkflowRequestRequest(TEMPLATE_ID, "休暇申請", null, null, null);

            WorkflowTemplateEntity template = createActiveTemplate();
            WorkflowRequestEntity savedEntity = createDraftRequest();
            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "DRAFT", USER_ID, null, null,
                    null, null, null, null, null, null, List.of());

            given(templateService.getTemplateEntity(TEMPLATE_ID)).willReturn(template);
            given(requestRepository.save(any(WorkflowRequestEntity.class))).willReturn(savedEntity);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            WorkflowRequestResponse result = workflowRequestService.createRequest(
                    SCOPE_TYPE, SCOPE_ID, USER_ID, request);

            // Then
            assertThat(result.getTitle()).isEqualTo("休暇申請");
        }

        @Test
        @DisplayName("申請作成_テンプレート無効_BusinessException")
        void 申請作成_テンプレート無効_BusinessException() {
            // Given
            CreateWorkflowRequestRequest request = new CreateWorkflowRequestRequest(TEMPLATE_ID, "休暇申請", null, null, null);

            WorkflowTemplateEntity template = createActiveTemplate();
            template.deactivate();

            given(templateService.getTemplateEntity(TEMPLATE_ID)).willReturn(template);

            // When & Then
            assertThatThrownBy(() -> workflowRequestService.createRequest(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.TEMPLATE_INACTIVE));
        }
    }

    @Nested
    @DisplayName("updateRequest")
    class UpdateRequest {

        @Test
        @DisplayName("申請更新_DRAFT状態_正常")
        void 申請更新_DRAFT状態_正常() {
            // Given
            UpdateWorkflowRequestRequest request = new UpdateWorkflowRequestRequest("更新タイトル", null, null);

            WorkflowRequestEntity entity = createDraftRequest();
            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "更新タイトル", "DRAFT", USER_ID, null, null,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(requestRepository.save(entity)).willReturn(entity);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            WorkflowRequestResponse result = workflowRequestService.updateRequest(
                    SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID, request);

            // Then
            assertThat(result).isNotNull();
        }

        @Test
        @DisplayName("申請更新_IN_PROGRESS状態_BusinessException")
        void 申請更新_IN_PROGRESS状態_BusinessException() {
            // Given
            UpdateWorkflowRequestRequest request = new UpdateWorkflowRequestRequest("更新", null, null);

            WorkflowRequestEntity entity = createDraftRequest();
            entity.submit();
            entity.startProgress();

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> workflowRequestService.updateRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.INVALID_STATUS_TRANSITION));
        }
    }

    @Nested
    @DisplayName("withdrawRequest")
    class WithdrawRequest {

        @Test
        @DisplayName("申請取り下げ_IN_PROGRESS状態_正常")
        void 申請取り下げ_IN_PROGRESS状態_正常() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            entity.submit();
            entity.startProgress();

            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "WITHDRAWN", USER_ID, null, null,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(requestRepository.save(entity)).willReturn(entity);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            workflowRequestService.withdrawRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID);

            // Then
            assertThat(entity.getStatus()).isEqualTo(WorkflowStatus.WITHDRAWN);
        }

        @Test
        @DisplayName("申請取り下げ_APPROVED状態_BusinessException")
        void 申請取り下げ_APPROVED状態_BusinessException() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            entity.submit();
            entity.startProgress();
            entity.approve();

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> workflowRequestService.withdrawRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.INVALID_STATUS_TRANSITION));
        }
    }

    @Nested
    @DisplayName("deleteRequest")
    class DeleteRequest {

        @Test
        @DisplayName("申請削除_正常_論理削除実行")
        void 申請削除_正常_論理削除実行() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));

            // When
            workflowRequestService.deleteRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID);

            // Then
            assertThat(entity.getDeletedAt()).isNotNull();
            verify(requestRepository).save(entity);
        }
    }

    @Nested
    @DisplayName("listRequests")
    class ListRequests {

        @Test
        @DisplayName("申請一覧取得_ステータスあり_フィルタされる")
        void 申請一覧取得_ステータスあり_フィルタされる() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            PageRequest pageable = PageRequest.of(0, 10);
            Page<WorkflowRequestEntity> page = new PageImpl<>(List.of(entity));
            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "DRAFT", USER_ID, null, null,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDesc(
                    SCOPE_TYPE, SCOPE_ID, WorkflowStatus.DRAFT, pageable)).willReturn(page);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            Page<WorkflowRequestResponse> result = workflowRequestService.listRequests(
                    SCOPE_TYPE, SCOPE_ID, USER_ID, "DRAFT", pageable);

            // Then
            assertThat(result.getTotalElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("申請一覧取得_ステータスなし_全件取得")
        void 申請一覧取得_ステータスなし_全件取得() {
            // Given
            PageRequest pageable = PageRequest.of(0, 10);
            Page<WorkflowRequestEntity> page = new PageImpl<>(List.of());
            given(requestRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(SCOPE_TYPE, SCOPE_ID, pageable))
                    .willReturn(page);

            // When
            Page<WorkflowRequestResponse> result = workflowRequestService.listRequests(
                    SCOPE_TYPE, SCOPE_ID, USER_ID, null, pageable);

            // Then
            assertThat(result.getTotalElements()).isEqualTo(0);
        }
    }

    @Nested
    @DisplayName("getRequest")
    class GetRequest {

        @Test
        @DisplayName("申請詳細取得_正常_レスポンス返却")
        void 申請詳細取得_正常_レスポンス返却() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "DRAFT", USER_ID, null, null,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            WorkflowRequestResponse result = workflowRequestService.getRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID);

            // Then
            assertThat(result.getTitle()).isEqualTo("休暇申請");
        }

        @Test
        @DisplayName("申請詳細取得_存在しない_BusinessException")
        void 申請詳細取得_存在しない_BusinessException() {
            // Given
            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> workflowRequestService.getRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.REQUEST_NOT_FOUND));
        }

        @Test
        @DisplayName("申請詳細取得_スコープのメンバー_上限内なら参照できる")
        void 申請詳細取得_スコープのメンバー_参照できる() {
            Long member = 11L;
            WorkflowRequestEntity entity = createDraftRequest();
            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(scopeContentAccessGate.canAccessScopeContent(member, SCOPE_ID, "TEAM")).willReturn(true);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(
                    new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID, SCOPE_TYPE, SCOPE_ID, "休暇申請", "DRAFT",
                            USER_ID, null, null, null, null, null, null, null, null, List.of()));

            assertThat(workflowRequestService.getRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, member).getTitle())
                    .isEqualTo("休暇申請");
        }

        @Test
        @DisplayName("申請詳細取得_申請者本人でも親チーム上限を越えるなら不在と同一の 404")
        void 申請詳細取得_申請者本人_上限を越える_404() {
            WorkflowRequestEntity entity = createDraftRequest();
            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, SCOPE_ID, "TEAM")).willReturn(true);

            assertThatThrownBy(() -> workflowRequestService.getRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.REQUEST_NOT_FOUND));
        }

        @Test
        @DisplayName("申請詳細取得_在籍なしでロールだけ残った ADMIN は上限を越えるなら 404（公開チームでは従来どおり参照できる）")
        void 申請詳細取得_在籍なしADMIN_上限を越える_404() {
            Long staleAdmin = 99L;
            WorkflowRequestEntity entity = createDraftRequest();
            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(scopeContentAccessGate.isScopeAdminOrAbove(staleAdmin, SCOPE_ID, "TEAM")).willReturn(true);
            given(scopeContentAccessGate.isBeyondTeamContentCap(staleAdmin, SCOPE_ID, "TEAM")).willReturn(true);

            assertThatThrownBy(() -> workflowRequestService.getRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, staleAdmin))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.REQUEST_NOT_FOUND));
        }

        @Test
        @DisplayName("申請詳細取得_公開チームの在籍なし ADMIN は従来どおり参照できる")
        void 申請詳細取得_公開チームの在籍なしADMIN_従来どおり() {
            Long staleAdmin = 99L;
            WorkflowRequestEntity entity = createDraftRequest();
            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(scopeContentAccessGate.isScopeAdminOrAbove(staleAdmin, SCOPE_ID, "TEAM")).willReturn(true);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(
                    new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID, SCOPE_TYPE, SCOPE_ID, "休暇申請", "DRAFT",
                            USER_ID, null, null, null, null, null, null, null, null, List.of()));

            assertThat(workflowRequestService.getRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, staleAdmin).getTitle())
                    .isEqualTo("休暇申請");
        }

        @Test
        @DisplayName("申請一覧・作成_門を通す（上限を越えると例外）")
        void 申請一覧と作成は門を通す() {
            org.mockito.Mockito.doThrow(new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, SCOPE_ID, "TEAM");

            assertThatThrownBy(() -> workflowRequestService.listRequests(SCOPE_TYPE, SCOPE_ID, USER_ID, null,
                    PageRequest.of(0, 20))).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> workflowRequestService.createRequestAsUser(SCOPE_TYPE, SCOPE_ID, USER_ID,
                    new CreateWorkflowRequestRequest(TEMPLATE_ID, "休暇申請", null, null, null)))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Nested
    @DisplayName("submitRequest")
    class SubmitRequest {

        @Test
        @DisplayName("申請提出_ステップなし_PENDINGになる")
        void 申請提出_ステップなし_PENDINGになる() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "PENDING", USER_ID, null, 1,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(templateStepRepository.findByTemplateIdOrderByStepOrderAsc(TEMPLATE_ID))
                    .willReturn(List.of());
            given(requestRepository.save(entity)).willReturn(entity);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            WorkflowRequestResponse result = workflowRequestService.submitRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID);

            // Then
            assertThat(result.getStatus()).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("申請提出_ステップあり_IN_PROGRESSになる")
        void 申請提出_ステップあり_IN_PROGRESSになる() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            WorkflowTemplateStepEntity templateStep = WorkflowTemplateStepEntity.builder()
                    .templateId(TEMPLATE_ID).stepOrder(1).name("部長承認")
                    .approvalType(ApprovalType.ALL).approverType(ApproverType.USER)
                    .approverUserIds("[10]").build();
            WorkflowRequestStepEntity savedStep = WorkflowRequestStepEntity.builder()
                    .requestId(REQUEST_ID).stepOrder(1).build();
            savedStep.startProgress();

            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "IN_PROGRESS", USER_ID, null, 1,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(templateStepRepository.findByTemplateIdOrderByStepOrderAsc(TEMPLATE_ID))
                    .willReturn(List.of(templateStep));
            given(requestStepRepository.save(any(WorkflowRequestStepEntity.class))).willReturn(savedStep);
            given(approverRepository.save(any(WorkflowRequestApproverEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(requestStepRepository.findByRequestIdAndStepOrder(any(), any()))
                    .willReturn(Optional.of(savedStep));
            given(requestRepository.save(entity)).willReturn(entity);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of(savedStep));
            given(approverRepository.findByRequestStepId(any())).willReturn(List.of());
            given(workflowMapper.toApproverResponseList(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            WorkflowRequestResponse result = workflowRequestService.submitRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID);

            // Then
            assertThat(result).isNotNull();
        }

        @Test
        @DisplayName("申請提出_PENDING状態_BusinessException")
        void 申請提出_PENDING状態_BusinessException() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            entity.submit();

            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> workflowRequestService.submitRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.INVALID_STATUS_TRANSITION));
        }
    }

    @Nested
    @DisplayName("getRequestEntity")
    class GetRequestEntity {

        @Test
        @DisplayName("申請エンティティ取得_正常_エンティティ返却")
        void 申請エンティティ取得_正常_エンティティ返却() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(entity));

            // When
            WorkflowRequestEntity result = workflowRequestService.getRequestEntity(REQUEST_ID);

            // Then
            assertThat(result.getTitle()).isEqualTo("休暇申請");
        }

        @Test
        @DisplayName("申請エンティティ取得_存在しない_BusinessException")
        void 申請エンティティ取得_存在しない_BusinessException() {
            // Given
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> workflowRequestService.getRequestEntity(REQUEST_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.REQUEST_NOT_FOUND));
        }
    }

    @Nested
    @DisplayName("listMyRequests (F05.6 Phase 11 第二陣 2-γ)")
    class ListMyRequests {

        @Test
        @DisplayName("自分の申請一覧_status未指定_全件取得")
        void 自分の申請一覧_status未指定_全件取得() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            Page<WorkflowRequestEntity> page = new PageImpl<>(List.of(entity));
            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "DRAFT", USER_ID, null, null,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findTeamScopeIdsByRequestedBy(USER_ID)).willReturn(List.of(SCOPE_ID));
            given(scopeContentAccessGate.findTeamIdsBeyondContentCap(USER_ID, List.of(SCOPE_ID))).willReturn(java.util.Set.of());
            given(requestRepository.findMineExcludingTeams(eq(USER_ID), eq(java.util.Set.of(-1L)), any(PageRequest.class)))
                    .willReturn(page);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            Page<WorkflowRequestResponse> result = workflowRequestService.listMyRequests(
                    USER_ID, null, PageRequest.of(0, 20));

            // Then
            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).getTitle()).isEqualTo("休暇申請");
            verify(requestRepository).findMineExcludingTeams(eq(USER_ID), eq(java.util.Set.of(-1L)), any(PageRequest.class));
        }

        @Test
        @DisplayName("自分の申請一覧_status指定_親チーム上限を越えるチームを除いて取得（一括判定）")
        void 自分の申請一覧_status指定_フィルタ取得() {
            // Given
            WorkflowRequestEntity entity = createDraftRequest();
            Page<WorkflowRequestEntity> page = new PageImpl<>(List.of(entity));
            WorkflowRequestResponse response = new WorkflowRequestResponse(REQUEST_ID, TEMPLATE_ID,
                    SCOPE_TYPE, SCOPE_ID, "休暇申請", "PENDING", USER_ID, null, null,
                    null, null, null, null, null, null, List.of());

            given(requestRepository.findTeamScopeIdsByRequestedBy(USER_ID)).willReturn(List.of(SCOPE_ID));
            given(scopeContentAccessGate.findTeamIdsBeyondContentCap(USER_ID, List.of(SCOPE_ID)))
                    .willReturn(java.util.Set.of(SCOPE_ID));
            given(requestRepository.findMineByStatusExcludingTeams(
                    eq(USER_ID), eq(WorkflowStatus.PENDING), eq(java.util.Set.of(SCOPE_ID)), any(PageRequest.class)))
                    .willReturn(page);
            given(requestStepRepository.findByRequestIdOrderByStepOrderAsc(any())).willReturn(List.of());
            given(workflowMapper.toRequestDetailResponse(any(), any())).willReturn(response);

            // When
            Page<WorkflowRequestResponse> result = workflowRequestService.listMyRequests(
                    USER_ID, "PENDING", PageRequest.of(0, 20));

            // Then
            assertThat(result.getContent()).hasSize(1);
            verify(requestRepository).findMineByStatusExcludingTeams(
                    eq(USER_ID), eq(WorkflowStatus.PENDING), eq(java.util.Set.of(SCOPE_ID)), any(PageRequest.class));
        }
    }

    @Nested
    @DisplayName("中身を返す書き込みの親チーム上限")
    class WriteCap {

        @Test
        @DisplayName("更新・提出・取り下げ_上限を越える利用者は状態変更の前に 403")
        void 上限を越えると状態変更の前に拒否() {
            WorkflowRequestEntity entity = createDraftRequest();
            given(requestRepository.findByIdAndScopeTypeAndScopeId(REQUEST_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, SCOPE_ID, "TEAM")).willReturn(true);

            assertThatThrownBy(() -> workflowRequestService.updateRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID, USER_ID,
                    new UpdateWorkflowRequestRequest("t", null, null))).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> workflowRequestService.submitRequestAsUser(SCOPE_TYPE, SCOPE_ID, REQUEST_ID,
                    USER_ID)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> workflowRequestService.withdrawRequest(SCOPE_TYPE, SCOPE_ID, REQUEST_ID,
                    USER_ID)).isInstanceOf(BusinessException.class);
            org.mockito.Mockito.verify(requestRepository, org.mockito.Mockito.never()).save(any());
        }
    }
}
