package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileLinkEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileLinkRepository;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261222-1959: 管理操作（フォルダ管理・公開リンク管理）で、中身を見られない者への応答を不在 ID と同一にする単体テスト。
 *
 * <p>{@link SharedFolderAccessGuard#authorizeDelete(SharedFolderEntity, Long, FileSharingErrorCode)} は Entity を引数に取るため
 * package-private（D-1 API 境界）で、その引数と応答はこの service パッケージで確かめる。実 DB・実フィルタでの契約は
 * {@code SharedFileIdConcealmentIT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261222-1959 管理操作の存在秘匿")
class SharedFolderManageConcealmentTest {

    private static final Long USER_ID = 10L;
    private static final Long OTHER_USER_ID = 99L;
    private static final Long TEAM_ID = 5L;
    private static final Long ORG_ID = 7L;
    private static final Long FOLDER_ID = 100L;
    private static final Long FILE_ID = 300L;
    private static final Long LINK_ID = 400L;

    private static SharedFolderEntity teamFolder() {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.TEAM).teamId(TEAM_ID).name("チーム").createdBy(USER_ID).build();
    }

    private static SharedFolderEntity orgFolder() {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.ORGANIZATION).organizationId(ORG_ID).name("組織")
                .createdBy(USER_ID).build();
    }

    private static SharedFolderEntity personalFolder(Long ownerId) {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.PERSONAL).userId(ownerId).name("個人").createdBy(ownerId).build();
    }

    private static SharedFileEntity fileIn(SharedFolderEntity folder) {
        return SharedFileEntity.builder()
                .id(FILE_ID).folderId(folder.getId()).name("doc.pdf").fileKey("k").fileSize(10L)
                .contentType("application/pdf").createdBy(USER_ID).currentVersion(1).build();
    }

    private static Object codeOf(Throwable t) {
        return ((BusinessException) t).getErrorCode();
    }

    @Nested
    @DisplayName("SharedFolderAccessGuard#authorizeDelete（concealCode 付き）")
    class GuardAuthorizeDelete {

        @Mock
        private AccessControlService accessControlService;

        @Mock
        private ScopeContentAccessGate scopeContentAccessGate;

        @Mock
        private FolderScopeAccessGuard folderScopeAccessGuard;

        @InjectMocks
        private SharedFolderAccessGuard guard;

        @Test
        @DisplayName("TEAM の部外者（管理者でなく中身も見られない）は呼び出し元が指定した不在コード（001／002／007）")
        void 部外者は指定の不在コード() {
            SharedFolderEntity folder = teamFolder();
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

            for (FileSharingErrorCode code : new FileSharingErrorCode[] {
                    FileSharingErrorCode.FOLDER_NOT_FOUND, FileSharingErrorCode.FILE_NOT_FOUND,
                    FileSharingErrorCode.LINK_NOT_FOUND}) {
                assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID, code))
                        .isInstanceOf(BusinessException.class)
                        .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(code));
            }
        }

        @Test
        @DisplayName("ORGANIZATION の部外者も指定の不在コード")
        void 組織の部外者は指定の不在コード() {
            SharedFolderEntity folder = orgFolder();
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION"))
                    .willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION"))
                    .willReturn(false);

            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID, FileSharingErrorCode.LINK_NOT_FOUND))
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
        }

        @Test
        @DisplayName("中身を見られるが管理者でない在籍者は、指定コードによらず 403 COMMON_002（マスター裁定 Q2）")
        void 在籍者の権限不足は403() {
            SharedFolderEntity folder = teamFolder();
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID, FileSharingErrorCode.LINK_NOT_FOUND))
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(CommonErrorCode.COMMON_002));
            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID, FileSharingErrorCode.FILE_NOT_FOUND))
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("管理者は在籍判定（中身の閲覧判定）を経ずに通る（許可経路の照会は増えない）")
        void 管理者は通る() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertThatCode(() -> guard.authorizeDelete(teamFolder(), USER_ID, FileSharingErrorCode.LINK_NOT_FOUND))
                    .doesNotThrowAnyException();
            verify(scopeContentAccessGate, never()).canAccessScopeContentWithoutExemption(any(), any(), any());
        }

        @Test
        @DisplayName("他人の個人フォルダ・ファイルは指定の不在コード（リンク管理は旧 001 から 002／007 へ）")
        void 他人の個人は指定の不在コード() {
            SharedFolderEntity folder = personalFolder(OTHER_USER_ID);

            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID, FileSharingErrorCode.FILE_NOT_FOUND))
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID, FileSharingErrorCode.LINK_NOT_FOUND))
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
            // 2 引数版（フォルダ ID 起点）は不在フォルダと同一
            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID))
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("未認証（userId=null）は部外者と同じ指定の不在コード")
        void 未認証は指定の不在コード() {
            assertThatThrownBy(() -> guard.authorizeDelete(teamFolder(), null, FileSharingErrorCode.LINK_NOT_FOUND))
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
        }
    }

    @Nested
    @DisplayName("SharedFolderQueryService#authorizeLinkManageByFileId（リンク一覧・作成）")
    class LinkManageByFileId {

        @Test
        @DisplayName("見られない者への応答をファイル不在と同一（FILE_NOT_FOUND）にして削除と同じ判定を当てる")
        void ファイル不在と同一の応答で判定() {
            SharedFolderRepository folderRepository = mock(SharedFolderRepository.class);
            SharedFileRepository fileRepository = mock(SharedFileRepository.class);
            SharedFolderAccessGuard guard = mock(SharedFolderAccessGuard.class);
            SharedFolderQueryService service = new SharedFolderQueryService(folderRepository, fileRepository,
                    null, null, guard, null, null, null, null, null, null);
            SharedFolderEntity folder = teamFolder();
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(fileIn(folder)));
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(folder));

            service.authorizeLinkManageByFileId(FILE_ID, USER_ID);

            verify(guard).authorizeDelete(folder, USER_ID, FileSharingErrorCode.FILE_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("SharedFileLinkService#deleteLink（リンク削除）")
    class DeleteLink {

        private void deleteInRequest() {
            try (var ignored = SharedFileLinkParentGuard.bind(FILE_ID, LINK_ID)) {
                service.deleteLink(LINK_ID);
            }
        }

        @Mock
        private SharedFileLinkRepository linkRepository;

        @Mock
        private SharedFileRepository fileRepository;

        @Mock
        private SharedFolderRepository folderRepository;

        @Mock
        private SharedFolderAccessGuard folderAccessGuard;

        @InjectMocks
        private SharedFileLinkService service;

        private SharedFileLinkEntity link() {
            return SharedFileLinkEntity.builder().fileId(FILE_ID).tokenHash("h").accessCount(0).createdBy(USER_ID).build();
        }

        @Test
        @DisplayName("見られない者への応答を不在リンクと同一（LINK_NOT_FOUND）にして削除と同じ判定を当てる")
        void 不在リンクと同一の応答で判定() {
            SharedFolderEntity folder = teamFolder();
            SharedFileLinkEntity link = link();
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.of(link));
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(fileIn(folder)));
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(folder));

            deleteInRequest();

            // 未認証の文脈（SecurityContext なし）では userId=null
            verify(folderAccessGuard).authorizeDelete(folder, null, FileSharingErrorCode.LINK_NOT_FOUND);
            verify(linkRepository).delete(link);
        }

        @Test
        @DisplayName("ガードが拒否したらリンク行を消さない")
        void 拒否ならリンクを消さない() {
            SharedFolderEntity folder = teamFolder();
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.of(link()));
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(fileIn(folder)));
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(folder));
            org.mockito.BDDMockito.willThrow(new BusinessException(FileSharingErrorCode.LINK_NOT_FOUND))
                    .given(folderAccessGuard).authorizeDelete(folder, null, FileSharingErrorCode.LINK_NOT_FOUND);

            assertThatThrownBy(this::deleteInRequest)
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
            verify(linkRepository, never()).delete(any());
        }

        @Test
        @DisplayName("リンクのファイルが論理削除済み（findById で引けない）なら LINK_NOT_FOUND で、判定もリンク削除もしない")
        void ファイル不在はLINK_NOT_FOUND() {
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.of(link()));
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.empty());

            assertThatThrownBy(this::deleteInRequest)
                    .satisfies(ex -> assertThat(codeOf(ex)).isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
            verify(folderAccessGuard, never()).authorizeDelete(any(), any(), any());
            verify(linkRepository, never()).delete(any());
        }

        @Test
        @DisplayName("大会スコープは従来どおりファイル ID 経路の投稿認可（範囲外・不変）")
        void 大会は従来どおり() {
            SharedFolderEntity folder = SharedFolderEntity.builder()
                    .id(FOLDER_ID).scopeType(FileScopeType.TOURNAMENT).organizationId(ORG_ID).scopeRefId(42L)
                    .name("大会").createdBy(USER_ID).build();
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.of(link()));
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(fileIn(folder)));
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(folder));

            deleteInRequest();

            verify(folderAccessGuard).authorizeTournamentFilePost(FILE_ID, null);
            verify(folderAccessGuard, never()).authorizeDelete(any(), any(), any());
        }
    }
}
