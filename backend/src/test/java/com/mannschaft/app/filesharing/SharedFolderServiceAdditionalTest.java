package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.dto.CreateFolderRequest;
import com.mannschaft.app.filesharing.dto.FolderResponse;
import com.mannschaft.app.filesharing.dto.UpdateFolderRequest;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.filesharing.service.SharedFolderCreationScope;
import com.mannschaft.app.filesharing.service.SharedFolderCreationWriter;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.filesharing.service.FolderScopeAccessGuard;
import com.mannschaft.app.filesharing.service.SharedFolderAccessGuard;
import com.mannschaft.app.filesharing.service.SharedFolderNameValidator;
import com.mannschaft.app.filesharing.service.SharedFolderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link SharedFolderService} の追加単体テスト。未テストメソッドをカバーする。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SharedFolderService 追加単体テスト")
class SharedFolderServiceAdditionalTest {

    @Mock
    private SharedFolderRepository folderRepository;

    @Mock
    private FileSharingMapper fileSharingMapper;

    @Mock
    private FolderScopeAccessGuard folderScopeAccessGuard;

    /** 認可根治 Wave7: SharedFolderService に per-scope 認可が入ったため注入対象に追加。 */
    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 親フォルダの接ぎ木封鎖を担う認可ガード。
     * 判定そのものの網羅検証は {@link SharedFolderAccessGuardTest} が担い、
     * 本テストはサービスがこのガードへ確実に委譲し、その拒否を伝播することを検証する。
     */
    @Mock
    private SharedFolderAccessGuard folderAccessGuard;

    /** CMP-261224-1829: 作成時の名前の重複判定。判定の中身は SharedFolderNameValidatorTest が担う。 */
    @Mock
    private SharedFolderNameValidator folderNameValidator;

    @Mock private ScopeLifecycleLockService locks;
    @Mock private TeamWaiverScopeLifecycleQuery teams;
    @Mock private OrganizationWaiverScopeLifecycleQuery organizations;

    private SharedFolderService service;

    @BeforeEach
    void setUpCreation() {
        var creationScope = new SharedFolderCreationScope(locks, teams, organizations);
        var creationWriter = new SharedFolderCreationWriter(locks, folderRepository, folderAccessGuard, folderNameValidator);
        service = new SharedFolderService(folderRepository, fileSharingMapper, folderScopeAccessGuard, scopeContentAccessGate,
                folderAccessGuard, folderNameValidator, creationScope, creationWriter);
        org.mockito.Mockito.lenient().when(teams.readCommittedState(TEAM_ID))
                .thenReturn(java.util.Optional.of(new ScopeClosureState(false, 0L)));
        org.mockito.Mockito.lenient().when(organizations.readCommittedState(ORG_ID))
                .thenReturn(java.util.Optional.of(new ScopeClosureState(false, 0L)));
    }

    private static final Long FOLDER_ID = 100L;
    private static final Long TEAM_ID = 1L;
    private static final Long ORG_ID = 2L;
    private static final Long USER_ID = 10L;

    private SharedFolderEntity createFolder(FileScopeType scopeType) {
        return SharedFolderEntity.builder()
                .scopeType(scopeType)
                .teamId(scopeType == FileScopeType.TEAM ? TEAM_ID : null)
                .organizationId(scopeType == FileScopeType.ORGANIZATION ? ORG_ID : null)
                .userId(scopeType == FileScopeType.PERSONAL ? USER_ID : null)
                .name("テストフォルダ")
                .createdBy(USER_ID)
                .build();
    }

    private FolderResponse mockFolderResponse(String scopeType) {
        return new FolderResponse(FOLDER_ID, scopeType, TEAM_ID, null, null,
                null, "テストフォルダ", null, USER_ID, null, null, null, null);
    }

    // ========================================
    // listTeamRootFolders
    // ========================================

    @Nested
    @DisplayName("listTeamRootFolders")
    class ListTeamRootFolders {

        @Test
        @DisplayName("正常系: チームルートフォルダ一覧が返却される")
        void チームルートフォルダ一覧_正常() {
            SharedFolderEntity entity = createFolder(FileScopeType.TEAM);
            given(folderRepository.findByTeamIdAndParentIdIsNullOrderByNameAsc(TEAM_ID))
                    .willReturn(List.of(entity));
            given(fileSharingMapper.toFolderResponseList(any()))
                    .willReturn(List.of(mockFolderResponse("TEAM")));

            List<FolderResponse> result = service.listTeamRootFolders(TEAM_ID, USER_ID);

            assertThat(result).hasSize(1);
        }
    }

    // ========================================
    // listOrgRootFolders
    // ========================================

    @Nested
    @DisplayName("listOrgRootFolders")
    class ListOrgRootFolders {

        @Test
        @DisplayName("正常系: 組織ルートフォルダ一覧が返却される")
        void 組織ルートフォルダ一覧_正常() {
            SharedFolderEntity entity = createFolder(FileScopeType.ORGANIZATION);
            given(folderRepository.findByOrganizationIdAndParentIdIsNullOrderByNameAsc(ORG_ID))
                    .willReturn(List.of(entity));
            given(fileSharingMapper.toFolderResponseList(any()))
                    .willReturn(List.of(mockFolderResponse("ORGANIZATION")));

            List<FolderResponse> result = service.listOrgRootFolders(ORG_ID, USER_ID);

            assertThat(result).hasSize(1);
        }
    }

    // ========================================
    // listPersonalRootFolders
    // ========================================

    @Nested
    @DisplayName("listPersonalRootFolders")
    class ListPersonalRootFolders {

        @Test
        @DisplayName("正常系: 個人ルートフォルダ一覧が返却される")
        void 個人ルートフォルダ一覧_正常() {
            SharedFolderEntity entity = createFolder(FileScopeType.PERSONAL);
            given(folderRepository.findByUserIdAndScopeTypeAndParentIdIsNullOrderByNameAsc(
                    USER_ID, FileScopeType.PERSONAL))
                    .willReturn(List.of(entity));
            given(fileSharingMapper.toFolderResponseList(any()))
                    .willReturn(List.of(mockFolderResponse("PERSONAL")));

            List<FolderResponse> result = service.listPersonalRootFolders(USER_ID);

            assertThat(result).hasSize(1);
        }
    }

    // ========================================
    // listChildFolders
    // ========================================

    @Nested
    @DisplayName("listChildFolders")
    class ListChildFolders {

        @Test
        @DisplayName("正常系: 子フォルダ一覧が返却される")
        void 子フォルダ一覧_正常() {
            SharedFolderEntity entity = createFolder(FileScopeType.TEAM);
            // 認可根治 Wave7: 親フォルダ実体のスコープで閲覧認可を当てるため findById が必要。
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(entity));
            // CMP-261222-1959: チーム指定の入口は中身の閲覧判定（真偽版）で通し、偽なら不在と同一の 404
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(folderRepository.findByParentIdOrderByNameAsc(FOLDER_ID))
                    .willReturn(List.of(entity));
            given(fileSharingMapper.toFolderResponseList(any()))
                    .willReturn(List.of(mockFolderResponse("TEAM")));

            List<FolderResponse> result = service.listChildFolders(FOLDER_ID, USER_ID);

            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("認可 Wave7: 他人の個人フォルダ配下は FOLDER_NOT_FOUND（404・存在秘匿）")
        void 他人の個人フォルダ配下は404() {
            SharedFolderEntity personal = createFolder(FileScopeType.PERSONAL);
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(personal));

            assertThatThrownBy(() -> service.listChildFolders(FOLDER_ID, 999L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }
    }

    // ========================================
    // getFolder
    // ========================================

    @Nested
    @DisplayName("getFolder")
    class GetFolder {

        @Test
        @DisplayName("正常系: フォルダ詳細が返却される")
        void フォルダ詳細_正常() {
            SharedFolderEntity entity = createFolder(FileScopeType.TEAM);
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(entity));
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(fileSharingMapper.toFolderResponse(entity))
                    .willReturn(mockFolderResponse("TEAM"));

            FolderResponse result = service.getFolder(FOLDER_ID, USER_ID);

            assertThat(result.getName()).isEqualTo("テストフォルダ");
        }

        @Test
        @DisplayName("CMP-261222-1959: 中身を見られない者は不在フォルダと同一の FOLDER_NOT_FOUND（403 にしない）")
        void フォルダ詳細_見られない者_404() {
            SharedFolderEntity entity = createFolder(FileScopeType.TEAM);
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(entity));
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

            assertThatThrownBy(() -> service.getFolder(FOLDER_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verify(fileSharingMapper, never()).toFolderResponse(any());
        }

        @Test
        @DisplayName("異常系: フォルダ不在でFOLDER_NOT_FOUND例外")
        void フォルダ詳細_不在_例外() {
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.getFolder(FOLDER_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }
    }

    // ========================================
    // createOrgFolder
    // ========================================

    @Nested
    @DisplayName("createOrgFolder")
    class CreateOrgFolder {

        @Test
        @DisplayName("正常系: 組織フォルダが作成される")
        void 組織フォルダ作成_正常() {
            CreateFolderRequest request = new CreateFolderRequest("組織フォルダ", null, null, "ORGANIZATION", null, null, null);
            SharedFolderEntity savedEntity = createFolder(FileScopeType.ORGANIZATION);
            given(folderRepository.save(any())).willReturn(savedEntity);
            given(fileSharingMapper.toFolderResponse(savedEntity))
                    .willReturn(mockFolderResponse("ORGANIZATION"));

            FolderResponse result = service.createOrgFolder(ORG_ID, USER_ID, request);

            assertThat(result).isNotNull();
            // CMP-261224-1829: 認可 → 名前判定 → 保存。判定には組織スコープのエンティティを渡す
            ArgumentCaptor<SharedFolderEntity> judged = ArgumentCaptor.forClass(SharedFolderEntity.class);
            InOrder order = inOrder(scopeContentAccessGate, folderNameValidator, folderRepository);
            order.verify(scopeContentAccessGate).checkMembershipForWrite(USER_ID, ORG_ID, "ORGANIZATION");
            order.verify(folderNameValidator).requireUniqueAmongSiblings(judged.capture());
            order.verify(folderRepository).save(judged.getValue());
            assertThat(judged.getValue().getScopeType()).isEqualTo(FileScopeType.ORGANIZATION);
            assertThat(judged.getValue().getOrganizationId()).isEqualTo(ORG_ID);
            assertThat(judged.getValue().getScopeRefId()).isNull();
            assertThat(judged.getValue().getName()).isEqualTo("組織フォルダ");
            verify(folderRepository, never()).existsByParentIdAndName(any(), anyString());
        }

        @Test
        @DisplayName("名前が重複すると 409 を伝播し、保存しない（CMP-261224-1829）")
        void 組織フォルダ作成_重複() {
            CreateFolderRequest request = new CreateFolderRequest("組織フォルダ", null, null, "ORGANIZATION", null, null, null);
            willThrow(new BusinessException(FileSharingErrorCode.FOLDER_NAME_DUPLICATE))
                    .given(folderNameValidator).requireUniqueAmongSiblings(any(SharedFolderEntity.class));

            assertThatThrownBy(() -> service.createOrgFolder(ORG_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NAME_DUPLICATE));
            verify(folderRepository, never()).save(any());
        }
    }

    // ========================================
    // createPersonalFolder
    // ========================================

    @Nested
    @DisplayName("createPersonalFolder")
    class CreatePersonalFolder {

        @Test
        @DisplayName("正常系: 個人フォルダが作成される")
        void 個人フォルダ作成_正常() {
            CreateFolderRequest request = new CreateFolderRequest("個人フォルダ", null, null, "PERSONAL", null, null, null);
            SharedFolderEntity savedEntity = createFolder(FileScopeType.PERSONAL);
            given(folderRepository.save(any())).willReturn(savedEntity);
            given(fileSharingMapper.toFolderResponse(savedEntity))
                    .willReturn(mockFolderResponse("PERSONAL"));

            FolderResponse result = service.createPersonalFolder(USER_ID, request);

            assertThat(result).isNotNull();
            // CMP-261224-1829: 判定には本人の個人スコープのエンティティを渡し、同じものを保存する
            ArgumentCaptor<SharedFolderEntity> judged = ArgumentCaptor.forClass(SharedFolderEntity.class);
            InOrder order = inOrder(folderNameValidator, folderRepository);
            order.verify(folderNameValidator).requireUniqueAmongSiblings(judged.capture());
            order.verify(folderRepository).save(judged.getValue());
            assertThat(judged.getValue().getScopeType()).isEqualTo(FileScopeType.PERSONAL);
            assertThat(judged.getValue().getUserId()).isEqualTo(USER_ID);
            assertThat(judged.getValue().getTeamId()).isNull();
            assertThat(judged.getValue().getName()).isEqualTo("個人フォルダ");
            verify(folderRepository, never()).existsByParentIdAndName(any(), anyString());
        }

        @Test
        @DisplayName("親フォルダが自分の個人フォルダでなければ、名前判定も保存もしない（CMP-261224-1829）")
        void 個人フォルダ作成_親拒否_名前判定しない() {
            CreateFolderRequest request = new CreateFolderRequest("個人フォルダ", null, 77L, "PERSONAL", null, null, null);
            SharedFolderEntity foreignParent = createFolder(FileScopeType.TEAM);
            given(folderRepository.findById(77L)).willReturn(Optional.of(foreignParent));
            willThrow(new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .given(folderAccessGuard).requireParentWithinScope(foreignParent, FileScopeType.PERSONAL, USER_ID);

            assertThatThrownBy(() -> service.createPersonalFolder(USER_ID, request))
                    .isInstanceOf(BusinessException.class);
            verify(folderNameValidator, never()).requireUniqueAmongSiblings(any());
            verify(folderRepository, never()).save(any());
        }
    }

    // ========================================
    // createTournamentScopedFolder
    // ========================================

    @Nested
    @DisplayName("createTournamentScopedFolder")
    class CreateTournamentScopedFolder {

        @Test
        @DisplayName("正常系: 主催組織 ID と大会 ID を持つエンティティで名前判定し、同じものを保存する（CMP-261224-1829）")
        void 大会フォルダ作成_正常() {
            CreateFolderRequest request = new CreateFolderRequest("資料", null, null, null, null, null, null);
            SharedFolderEntity savedEntity = createFolder(FileScopeType.TOURNAMENT);
            given(folderRepository.save(any())).willReturn(savedEntity);
            given(fileSharingMapper.toFolderResponse(savedEntity)).willReturn(mockFolderResponse("TOURNAMENT"));

            service.createTournamentScopedFolder(FileScopeType.TOURNAMENT, ORG_ID, 300L, USER_ID, request);

            ArgumentCaptor<SharedFolderEntity> judged = ArgumentCaptor.forClass(SharedFolderEntity.class);
            InOrder order = inOrder(folderNameValidator, folderRepository);
            order.verify(folderNameValidator).requireUniqueAmongSiblings(judged.capture());
            order.verify(folderRepository).save(judged.getValue());
            assertThat(judged.getValue().getScopeType()).isEqualTo(FileScopeType.TOURNAMENT);
            assertThat(judged.getValue().getOrganizationId()).isEqualTo(ORG_ID);
            assertThat(judged.getValue().getScopeRefId()).isEqualTo(300L);
            assertThat(judged.getValue().getParentId()).isNull();
            assertThat(judged.getValue().getName()).isEqualTo("資料");
            verify(folderRepository, never()).existsByParentIdAndName(any(), anyString());
        }

        @Test
        @DisplayName("名前が重複すると 409 を伝播し、保存しない（CMP-261224-1829）")
        void 大会フォルダ作成_重複() {
            CreateFolderRequest request = new CreateFolderRequest("規約", null, null, null, null, null, null);
            willThrow(new BusinessException(FileSharingErrorCode.FOLDER_NAME_DUPLICATE))
                    .given(folderNameValidator).requireUniqueAmongSiblings(any(SharedFolderEntity.class));

            assertThatThrownBy(() -> service.createTournamentScopedFolder(
                    FileScopeType.TOURNAMENT_DIVISION, ORG_ID, 400L, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NAME_DUPLICATE));
            verify(folderRepository, never()).save(any());
        }

        // ── CMP-261226-2317 AC-15: 親は同じ大会（ディビジョン）のフォルダに限る（試練） ──

        @Test
        @DisplayName("CMP-261226-2317 AC-15: parentId ありは 親の取得 → ガード（作成先の種別・大会 ID）→ 名前判定 → 保存 の順（red）")
        void 大会フォルダ作成_親ありは親を確かめてから名前判定と保存() {
            CreateFolderRequest request = new CreateFolderRequest("子", null, 50L, null, null, null, null);
            SharedFolderEntity parent = SharedFolderEntity.builder().scopeType(FileScopeType.TOURNAMENT)
                    .organizationId(ORG_ID).scopeRefId(300L).name("大会要項").createdBy(USER_ID).build();
            SharedFolderEntity savedEntity = createFolder(FileScopeType.TOURNAMENT);
            given(folderRepository.findById(50L)).willReturn(Optional.of(parent));
            given(folderRepository.save(any())).willReturn(savedEntity);
            given(fileSharingMapper.toFolderResponse(savedEntity)).willReturn(mockFolderResponse("TOURNAMENT"));

            service.createTournamentScopedFolder(FileScopeType.TOURNAMENT, ORG_ID, 300L, USER_ID, request);

            InOrder order = inOrder(folderRepository, folderAccessGuard, folderNameValidator);
            order.verify(folderRepository).findById(50L);
            order.verify(folderAccessGuard).requireParentWithinScope(parent, FileScopeType.TOURNAMENT, 300L);
            order.verify(folderNameValidator).requireUniqueAmongSiblings(any(SharedFolderEntity.class));
            order.verify(folderRepository).save(any(SharedFolderEntity.class));
        }

        @Test
        @DisplayName("CMP-261226-2317 AC-15: ガードが 404 なら名前判定も保存もしない（red）")
        void 大会フォルダ作成_ガードの404で名前判定も保存もしない() {
            CreateFolderRequest request = new CreateFolderRequest("子", null, 50L, null, null, null, null);
            SharedFolderEntity foreignParent = SharedFolderEntity.builder().scopeType(FileScopeType.TEAM)
                    .teamId(999L).name("合宿資料").createdBy(USER_ID).build();
            given(folderRepository.findById(50L)).willReturn(Optional.of(foreignParent));
            willThrow(new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .given(folderAccessGuard)
                    .requireParentWithinScope(foreignParent, FileScopeType.TOURNAMENT_DIVISION, 400L);

            assertThatThrownBy(() -> service.createTournamentScopedFolder(
                    FileScopeType.TOURNAMENT_DIVISION, ORG_ID, 400L, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verify(folderNameValidator, never()).requireUniqueAmongSiblings(any());
            verify(folderRepository, never()).save(any());
        }

        @Test
        @DisplayName("CMP-261226-2317 AC-15: 親が不在（論理削除済みを含む）なら 404 で、ガード・名前判定・保存を呼ばない（red）")
        void 大会フォルダ作成_親不在は404でガードを呼ばない() {
            CreateFolderRequest request = new CreateFolderRequest("子", null, 50L, null, null, null, null);
            given(folderRepository.findById(50L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.createTournamentScopedFolder(
                    FileScopeType.TOURNAMENT, ORG_ID, 300L, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verify(folderAccessGuard, never()).requireParentWithinScope(any(), any(), any());
            verify(folderNameValidator, never()).requireUniqueAmongSiblings(any());
            verify(folderRepository, never()).save(any());
        }

        @Test
        @DisplayName("CMP-261226-2317 AC-15: parentId なし（ルート）は親の取得もガードも呼ばない（green 固定）")
        void 大会フォルダ作成_ルートは親を引かない() {
            CreateFolderRequest request = new CreateFolderRequest("資料", null, null, null, null, null, null);
            SharedFolderEntity savedEntity = createFolder(FileScopeType.TOURNAMENT);
            given(folderRepository.save(any())).willReturn(savedEntity);
            given(fileSharingMapper.toFolderResponse(savedEntity)).willReturn(mockFolderResponse("TOURNAMENT"));

            service.createTournamentScopedFolder(FileScopeType.TOURNAMENT, ORG_ID, 300L, USER_ID, request);

            verify(folderRepository, never()).findById(any());
            verify(folderAccessGuard, never()).requireParentWithinScope(any(), any(), any());
        }
    }

    // ========================================
    // updateFolder
    // ========================================

    @Nested
    @DisplayName("updateFolder")
    class UpdateFolder {

        @Test
        @DisplayName("正常系: フォルダ名・説明・親フォルダが更新される")
        void フォルダ更新_全フィールド_正常() {
            SharedFolderEntity entity = createFolder(FileScopeType.TEAM);
            // 認可根治 Wave7: 移動先の親が同一チームのフォルダであることを検証するため親も stub する。
            SharedFolderEntity parent = createFolder(FileScopeType.TEAM);
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(entity));
            given(folderRepository.findById(50L)).willReturn(Optional.of(parent));
            given(folderRepository.save(entity)).willReturn(entity);
            given(fileSharingMapper.toFolderResponse(entity))
                    .willReturn(mockFolderResponse("TEAM"));
            UpdateFolderRequest request = new UpdateFolderRequest("新名前", "新説明", 50L, null, null);

            FolderResponse result = service.updateFolder(FOLDER_ID, USER_ID, request);

            assertThat(result).isNotNull();
            assertThat(entity.getName()).isEqualTo("新名前");
            assertThat(entity.getDescription()).isEqualTo("新説明");
            assertThat(entity.getParentId()).isEqualTo(50L);
            // 移動先の親は、対象フォルダ実体のスコープ種別・スコープ ID でガードに照合される。
            verify(folderAccessGuard).requireParentWithinScope(parent, FileScopeType.TEAM, TEAM_ID);
        }

        @Test
        @DisplayName("認可 Wave7: 接ぎ木封鎖ガードの拒否は 404 として伝播し、フォルダは保存されない")
        void 接ぎ木拒否は404で保存されない() {
            SharedFolderEntity entity = createFolder(FileScopeType.TEAM);
            SharedFolderEntity foreignParent = SharedFolderEntity.builder()
                    .scopeType(FileScopeType.TEAM).teamId(999L).name("他チームのフォルダ").build();
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(entity));
            given(folderRepository.findById(50L)).willReturn(Optional.of(foreignParent));
            willThrow(new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .given(folderAccessGuard)
                    .requireParentWithinScope(foreignParent, FileScopeType.TEAM, TEAM_ID);
            UpdateFolderRequest request = new UpdateFolderRequest(null, null, 50L, null, null);

            assertThatThrownBy(() -> service.updateFolder(FOLDER_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verify(folderRepository, never()).save(any());
        }

        @Test
        @DisplayName("正常系: フィールドがnullの場合は更新されない")
        void フォルダ更新_全nullフィールド_変化なし() {
            SharedFolderEntity entity = createFolder(FileScopeType.TEAM);
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(entity));
            given(folderRepository.save(entity)).willReturn(entity);
            given(fileSharingMapper.toFolderResponse(entity))
                    .willReturn(mockFolderResponse("TEAM"));
            UpdateFolderRequest request = new UpdateFolderRequest(null, null, null, null, null);

            service.updateFolder(FOLDER_ID, USER_ID, request);

            assertThat(entity.getName()).isEqualTo("テストフォルダ");
        }
    }

    // ========================================
    // provisionDefaultFolder（F08.7.1 / 04 §4 冪等）
    // ========================================

    @Nested
    @DisplayName("provisionDefaultFolder")
    class ProvisionDefaultFolder {

        @Test
        @DisplayName("冪等: 既存フォルダがある場合は save せず再作成しない")
        void 既存ありは再作成しない() {
            SharedFolderEntity existing = SharedFolderEntity.builder()
                    .scopeType(FileScopeType.TOURNAMENT).scopeRefId(100L).name("大会要項").build();
            given(folderRepository.findByScopeTypeAndScopeRefIdAndParentIdIsNullAndName(
                    FileScopeType.TOURNAMENT, 100L, "大会要項"))
                    .willReturn(Optional.of(existing));

            service.provisionDefaultFolder(FileScopeType.TOURNAMENT, ORG_ID, 100L, USER_ID, "大会要項");

            verify(folderRepository, never()).save(any());
        }

        @Test
        @DisplayName("正常系: 既存なしなら新規にデフォルトフォルダを作成する")
        void 既存なしは新規作成() {
            given(folderRepository.findByScopeTypeAndScopeRefIdAndParentIdIsNullAndName(
                    FileScopeType.TOURNAMENT_DIVISION, 200L, "規約"))
                    .willReturn(Optional.empty());
            given(folderRepository.save(any())).willReturn(
                    SharedFolderEntity.builder().scopeType(FileScopeType.TOURNAMENT_DIVISION)
                            .scopeRefId(200L).name("規約").build());

            service.provisionDefaultFolder(FileScopeType.TOURNAMENT_DIVISION, ORG_ID, 200L, USER_ID, "規約");

            verify(folderRepository).save(any(SharedFolderEntity.class));
        }

        @Test
        @DisplayName("冪等: 同時実行で UNIQUE 競合（DataIntegrityViolation）が起きても再取得で成功する")
        void 競合時は再取得で吸収() {
            given(folderRepository.findByScopeTypeAndScopeRefIdAndParentIdIsNullAndName(
                    FileScopeType.TOURNAMENT, 100L, "大会要項"))
                    .willReturn(Optional.empty())
                    .willReturn(Optional.of(SharedFolderEntity.builder()
                            .scopeType(FileScopeType.TOURNAMENT).scopeRefId(100L).name("大会要項").build()));
            given(folderRepository.save(any()))
                    .willThrow(new org.springframework.dao.DataIntegrityViolationException("dup"));

            // 例外を投げず、再取得で吸収すること（巻き添えで大会作成全体を失敗させない）
            assertThatCode(() -> service.provisionDefaultFolder(
                    FileScopeType.TOURNAMENT, ORG_ID, 100L, USER_ID, "大会要項"))
                    .doesNotThrowAnyException();
        }
    }
}
