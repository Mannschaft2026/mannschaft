package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.dto.CreateLinkRequest;
import com.mannschaft.app.filesharing.dto.LinkResponse;
import com.mannschaft.app.filesharing.entity.SharedFileLinkEntity;
import com.mannschaft.app.filesharing.repository.SharedFileLinkRepository;
import com.mannschaft.app.filesharing.service.FolderScopeAccessGuard;
import com.mannschaft.app.filesharing.service.SharedFileLinkService;
import com.mannschaft.app.filesharing.service.SharedFileService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link SharedFileLinkService} の追加単体テスト。listLinks, createLink, deleteLink をカバーする。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SharedFileLinkService 追加単体テスト")
class SharedFileLinkServiceAdditionalTest {

    private static final com.mannschaft.app.common.token.SecretTokenVault HASHER =
            new com.mannschaft.app.common.token.SecretTokenVault();

    @Mock
    private SharedFileLinkRepository linkRepository;

    @Mock
    private SharedFileService fileService;

    @Mock
    private FileSharingMapper fileSharingMapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private FolderScopeAccessGuard folderScopeAccessGuard;

    // PR-D: createLink/listLinks/deleteLink の発行認可（ADMIN/DEPUTY 限定）と C: download_disabled 貫通防御を担う新依存。
    @Mock
    private com.mannschaft.app.filesharing.service.SharedFolderQueryService folderQueryService;

    // トークンの発行・ハッシュは実物の金庫を使う（CMP-260826-1457 W2）。
    @org.mockito.Spy
    private com.mannschaft.app.common.token.SecretTokenVault vault =
            new com.mannschaft.app.common.token.SecretTokenVault();

    /** CMP-261124-0159: 親チーム上限の判定（既定では上限に掛からない）。 */
    @Mock
    private MembersOnlyTeamQuery membersOnlyTeamQuery;

    /** CMP-261222-1959: リンク削除はリンクのファイル・フォルダを解決して管理認可を当てる。 */
    @Mock
    private com.mannschaft.app.filesharing.repository.SharedFileRepository fileRepository;

    @Mock
    private com.mannschaft.app.filesharing.repository.SharedFolderRepository folderRepository;

    @Mock
    private com.mannschaft.app.filesharing.service.SharedFolderAccessGuard folderAccessGuard;

    @InjectMocks
    private SharedFileLinkService service;

    private static final Long FILE_ID = 100L;
    private static final Long LINK_ID = 200L;
    private static final Long USER_ID = 10L;

    private LinkResponse mockLinkResponse(boolean hasPassword) {
        // LinkResponse(id, fileId, token, expiresAt, hasPassword, accessCount, lastAccessedAt, createdBy, createdAt, active, downloadAllowed)
        return new LinkResponse(LINK_ID, FILE_ID, null, hasPassword, 0, null, USER_ID, null, true, false);
    }

    // ========================================
    // listLinks
    // ========================================

    @Nested
    @DisplayName("listLinks")
    class ListLinks {

        @Test
        @DisplayName("正常系: ファイルの共有リンク一覧が返却される")
        void リンク一覧_正常() {
            SharedFileLinkEntity entity = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("tok123")).accessCount(0).createdBy(USER_ID).build();
            given(linkRepository.findByFileIdOrderByCreatedAtDesc(FILE_ID))
                    .willReturn(List.of(entity));
            given(fileSharingMapper.toLinkResponseList(any()))
                    .willReturn(List.of(mockLinkResponse(false)));

            List<LinkResponse> result = service.listLinks(FILE_ID);

            assertThat(result).hasSize(1);
        }
    }

    // ========================================
    // createLink - without password
    // ========================================

    @Nested
    @DisplayName("createLink")
    class CreateLink {

        @Test
        @DisplayName("正常系: パスワードなしリンクが作成される")
        void リンク作成_パスワードなし_正常() {
            CreateLinkRequest request = new CreateLinkRequest(
                    LocalDateTime.now().plusDays(7), null, false);
            SharedFileLinkEntity saved = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("gen-token")).accessCount(0).createdBy(USER_ID).build();
            given(linkRepository.save(any())).willReturn(saved);
            given(fileSharingMapper.toLinkResponse(saved)).willReturn(mockLinkResponse(false));

            com.mannschaft.app.filesharing.dto.LinkIssuedResponse issued = service.createLink(FILE_ID, USER_ID, request);

            assertThat(issued.token()).isNotBlank();
            assertThat(issued.link().isHasPassword()).isFalse();
        }

        @Test
        @DisplayName("正常系: パスワードありリンクが作成される")
        void リンク作成_パスワードあり_正常() {
            CreateLinkRequest request = new CreateLinkRequest(
                    LocalDateTime.now().plusDays(7), "secret", false);
            given(passwordEncoder.encode("secret")).willReturn("$2a$hashed");
            SharedFileLinkEntity saved = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("gen-token")).passwordHash("$2a$hashed")
                    .accessCount(0).createdBy(USER_ID).build();
            given(linkRepository.save(any())).willReturn(saved);
            given(fileSharingMapper.toLinkResponse(saved)).willReturn(mockLinkResponse(true));

            com.mannschaft.app.filesharing.dto.LinkIssuedResponse issued = service.createLink(FILE_ID, USER_ID, request);

            assertThat(issued.link().isHasPassword()).isTrue();
            verify(passwordEncoder).encode("secret");
        }

        @Test
        @DisplayName("正常系: 空白パスワードはハッシュ化されない")
        void リンク作成_空白パスワード_ハッシュなし() {
            // PR-D: expiresAt は必須（null は LINK_EXPIRY_INVALID）になったため有効な期限を指定する。
            CreateLinkRequest request = new CreateLinkRequest(LocalDateTime.now().plusDays(7), "   ", false);
            SharedFileLinkEntity saved = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("gen-token")).accessCount(0).createdBy(USER_ID).build();
            given(linkRepository.save(any())).willReturn(saved);
            given(fileSharingMapper.toLinkResponse(saved)).willReturn(mockLinkResponse(false));

            com.mannschaft.app.filesharing.dto.LinkIssuedResponse issued = service.createLink(FILE_ID, USER_ID, request);

            assertThat(issued.link().isHasPassword()).isFalse();
        }
    }

    // ========================================
    // deleteLink
    // ========================================

    @Nested
    @DisplayName("deleteLink")
    class DeleteLink {

        private void deleteInRequest() {
            try (var ignored = com.mannschaft.app.filesharing.service.SharedFileLinkParentGuard.bind(FILE_ID, LINK_ID)) {
                service.deleteLink(LINK_ID);
            }
        }

        @Test
        @DisplayName("正常系: リンクが削除される")
        void リンク削除_正常() {
            SharedFileLinkEntity entity = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("tok123")).accessCount(0).createdBy(USER_ID).build();
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.of(entity));
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(teamFile()));
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(teamFolder()));

            deleteInRequest();

            verify(linkRepository).delete(entity);
        }

        @Test
        @DisplayName("CMP-261222-1959: リンクのファイルが無い（論理削除済み）ときは不在リンクと同一の LINK_NOT_FOUND で、リンク行を消さない")
        void リンク削除_ファイル不在_LINK_NOT_FOUND() {
            SharedFileLinkEntity entity = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("tok123")).accessCount(0).createdBy(USER_ID).build();
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.of(entity));
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.empty());

            assertThatThrownBy(this::deleteInRequest)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
            verify(linkRepository, org.mockito.Mockito.never()).delete(any());
        }

        @Test
        @DisplayName("CMP-261222-1959: リンクのファイルのフォルダが無いときも LINK_NOT_FOUND で、リンク行を消さない")
        void リンク削除_フォルダ不在_LINK_NOT_FOUND() {
            SharedFileLinkEntity entity = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("tok123")).accessCount(0).createdBy(USER_ID).build();
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.of(entity));
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(teamFile()));
            given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.empty());

            assertThatThrownBy(this::deleteInRequest)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
            verify(linkRepository, org.mockito.Mockito.never()).delete(any());
        }

        private static final Long FOLDER_ID = 300L;

        private com.mannschaft.app.filesharing.entity.SharedFileEntity teamFile() {
            return com.mannschaft.app.filesharing.entity.SharedFileEntity.builder()
                    .id(FILE_ID).folderId(FOLDER_ID).name("doc.pdf").fileKey("k").fileSize(10L)
                    .contentType("application/pdf").createdBy(USER_ID).currentVersion(1).build();
        }

        private com.mannschaft.app.filesharing.entity.SharedFolderEntity teamFolder() {
            return com.mannschaft.app.filesharing.entity.SharedFolderEntity.builder()
                    .id(FOLDER_ID).scopeType(FileScopeType.TEAM).teamId(5L).name("チーム").createdBy(USER_ID).build();
        }

        @Test
        @DisplayName("異常系: リンク不在でLINK_NOT_FOUND例外")
        void リンク削除_不在_例外() {
            given(linkRepository.findById(LINK_ID)).willReturn(Optional.empty());

            assertThatThrownBy(this::deleteInRequest)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.LINK_NOT_FOUND));
        }
    }

    // ========================================
    // accessLink - password provided correctly
    // ========================================

    @Nested
    @DisplayName("accessLink - パスワード正常")
    class AccessLinkPasswordCorrect {

        @Test
        @DisplayName("正常系: パスワード正しくアクセスできる")
        void パスワード正しい_アクセス成功() {
            SharedFileLinkEntity link = SharedFileLinkEntity.builder()
                    .fileId(FILE_ID).tokenHash(HASHER.hash("pw-token")).passwordHash("$2a$hashed")
                    .accessCount(0).createdBy(USER_ID).build();
            com.mannschaft.app.filesharing.dto.FileResponse fileResponse =
                    new com.mannschaft.app.filesharing.dto.FileResponse(
                            FILE_ID, 1L, "secure.pdf", "key", 2048L, "application/pdf",
                            null, USER_ID, 1, null, null, null, null);
            given(linkRepository.findByTokenHash(HASHER.hash("pw-token"))).willReturn(Optional.of(link));
            given(passwordEncoder.matches("correct", "$2a$hashed")).willReturn(true);
            given(fileService.getFileForSharedLink(FILE_ID)).willReturn(fileResponse);

            com.mannschaft.app.filesharing.dto.PublicFileLinkResponse result =
                    service.accessLinkPublic("pw-token",
                            new com.mannschaft.app.filesharing.dto.AccessLinkRequest("correct"));

            assertThat(result.getName()).isEqualTo("secure.pdf");
        }
    }
}
