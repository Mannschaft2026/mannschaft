package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.FileSharingMapper;
import com.mannschaft.app.filesharing.dto.CreateFileRequest;
import com.mannschaft.app.filesharing.dto.CreateVersionRequest;
import com.mannschaft.app.filesharing.dto.SharedFilePresignRequest;
import com.mannschaft.app.filesharing.dto.UpdateFileRequest;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * CMP-261222-1336: 共有ファイルの書き込み認可 {@link SharedFolderAccessGuard#authorizeFileWrite} と、
 * 書き込みの各入口（アップロード URL 発行・作成・名前変更／移動・削除・版の追加）がそれを通ることの単体テスト。
 *
 * <p>以前はロールが MEMBER のときだけ MANAGE_FILES を確かめ、ロールの無い者・SUPPORTER・GUEST を素通しさせ、
 * PERSONAL は無条件に通していた。判定は package-private のため service パッケージに置く。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261222-1336 共有ファイルの書き込み認可")
class SharedFileWritePermissionTest {

    private static final Long USER_ID = 10L;
    private static final Long OWNER_ID = 20L;
    private static final Long TEAM_ID = 5L;
    private static final Long ORG_ID = 7L;
    private static final Long FILE_ID = 100L;

    private static SharedFolderEntity team(Long id) {
        return SharedFolderEntity.builder().id(id).scopeType(FileScopeType.TEAM).teamId(TEAM_ID).name("f").build();
    }

    private static SharedFolderEntity organization() {
        return SharedFolderEntity.builder().id(2L).scopeType(FileScopeType.ORGANIZATION).organizationId(ORG_ID)
                .name("f").build();
    }

    private static SharedFolderEntity personal() {
        return SharedFolderEntity.builder().id(3L).scopeType(FileScopeType.PERSONAL).userId(OWNER_ID).name("f").build();
    }

    private static FileSharingErrorCode codeOf(Throwable e) {
        return (FileSharingErrorCode) ((BusinessException) e).getErrorCode();
    }

    // ── 判定そのもの ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("SharedFolderAccessGuard#authorizeFileWrite")
    class Decision {

        @Mock private AccessControlService accessControlService;
        @Mock private ScopeContentAccessGate scopeContentAccessGate;
        @Mock private FolderScopeAccessGuard folderScopeAccessGuard;

        @InjectMocks
        private SharedFolderAccessGuard guard;

        @Test
        @DisplayName("ADMIN・DEPUTY_ADMIN は在籍判定・権限判定をせずに許可（user_roles のみの管理者を越境と誤判定しない）")
        void adminIsAllowed() {
            // CMP-261224-2206: 管理者判定は親チーム上限つきの区分 (b)（isScopeAdminOrAboveWithoutExemption）
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertThatCode(() -> guard.authorizeFileWrite(team(1L), USER_ID, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .doesNotThrowAnyException();
            // 管理者判定のほかに在籍判定・権限判定をしない
            verify(scopeContentAccessGate).isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM");
            verifyNoMoreInteractions(scopeContentAccessGate);
            verifyNoInteractions(accessControlService);
        }

        @Test
        @DisplayName("中身を見られない者（非所属者・他チーム・チームロールの無い SYSTEM_ADMIN・在籍の無いゲスト）は渡された秘匿コード。ロールは見ない")
        void outsiderIsConcealed() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeFileWrite(team(1L), USER_ID, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            assertThatThrownBy(() -> guard.authorizeFileWrite(team(1L), USER_ID, FileSharingErrorCode.FILE_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            verify(accessControlService, never()).resolveEffectiveRoleName(anyLong(), anyLong(), anyString());
            verify(accessControlService, never()).hasPermission(anyLong(), anyLong(), anyString(), anyString());
        }

        @Test
        @DisplayName("組織でもロールの無い利用者（旧実装で素通りした型）は秘匿コードで拒否される")
        void organizationOutsiderIsConcealed() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION"))
                    .willReturn(false);

            assertThatThrownBy(() -> guard.authorizeFileWrite(organization(), USER_ID, FileSharingErrorCode.FILE_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
        }

        @Test
        @DisplayName("見られるサポーターは FILE_SHARING_015（旧実装は MEMBER 以外を素通しさせていた）")
        void supporterIsForbidden() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.resolveEffectiveRoleName(USER_ID, TEAM_ID, "TEAM")).willReturn("SUPPORTER");

            assertThatThrownBy(() -> guard.authorizeFileWrite(team(1L), USER_ID, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.INSUFFICIENT_PERMISSION));
        }

        @Test
        @DisplayName("MANAGE_FILES の無い MEMBER は FILE_SHARING_015、ある MEMBER は許可")
        void memberDependsOnManageFiles() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.resolveEffectiveRoleName(USER_ID, TEAM_ID, "TEAM")).willReturn("MEMBER");
            given(accessControlService.hasPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_FILES")).willReturn(false, true);

            assertThatThrownBy(() -> guard.authorizeFileWrite(team(1L), USER_ID, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.INSUFFICIENT_PERMISSION));
            assertThatCode(() -> guard.authorizeFileWrite(team(1L), USER_ID, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("操作者が null なら秘匿コード（何も照会しない）")
        void nullActorIsConcealed() {
            assertThatThrownBy(() -> guard.authorizeFileWrite(team(1L), null, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verifyNoInteractions(accessControlService, scopeContentAccessGate);
        }

        @Test
        @DisplayName("PERSONAL は所有者本人だけ許可し、他人・null は秘匿コード（旧実装は無条件に通していた）")
        void personalOwnerOnly() {
            assertThatCode(() -> guard.authorizeFileWrite(personal(), OWNER_ID, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .doesNotThrowAnyException();
            assertThatThrownBy(() -> guard.authorizeFileWrite(personal(), USER_ID, FileSharingErrorCode.FILE_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            assertThatThrownBy(() -> guard.authorizeFileWrite(personal(), null, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verifyNoInteractions(accessControlService, scopeContentAccessGate);
        }

        @Test
        @DisplayName("大会スコープは呼び出し側の FolderScopeAccessGuard に任せ、ここでは何もしない")
        void tournamentIsDelegated() {
            SharedFolderEntity folder = SharedFolderEntity.builder().id(4L).scopeType(FileScopeType.TOURNAMENT)
                    .scopeRefId(99L).organizationId(ORG_ID).name("f").build();

            assertThatCode(() -> guard.authorizeFileWrite(folder, USER_ID, FileSharingErrorCode.FOLDER_NOT_FOUND))
                    .doesNotThrowAnyException();
            verifyNoInteractions(accessControlService, scopeContentAccessGate);
        }
    }

    // ── 既存ファイル起点の判定（CMP-261226-1810） ─────────────────────────

    @Nested
    @DisplayName("SharedFolderAccessGuard#authorizeExistingFileWrite")
    class ExistingFileDecision {

        @Mock private AccessControlService accessControlService;
        @Mock private ScopeContentAccessGate scopeContentAccessGate;
        @Mock private FolderScopeAccessGuard folderScopeAccessGuard;

        @InjectMocks
        private SharedFolderAccessGuard guard;

        private SharedFolderEntity folder(FileVisibilityRole minRole) {
            return SharedFolderEntity.builder().id(1L).scopeType(FileScopeType.TEAM).teamId(TEAM_ID).name("f")
                    .minVisibleRole(minRole).build();
        }

        private SharedFileEntity file(FileVisibilityRole minRole) {
            return SharedFileEntity.builder().folderId(1L).name("a.pdf").minVisibleRole(minRole).build();
        }

        private void memberWithManageFiles() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(accessControlService.resolveEffectiveRoleName(USER_ID, TEAM_ID, "TEAM")).willReturn("MEMBER");
            given(accessControlService.hasPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_FILES")).willReturn(true);
        }

        @Test
        @DisplayName("ADMIN・DEPUTY_ADMIN は最低可視ロールの段を見ずに許可（DEPUTY_ADMIN は ADMINS_AND_ABOVE に届かないため）")
        void adminIgnoresMinRole() {
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertThatCode(() -> guard.authorizeExistingFileWrite(folder(null),
                    file(FileVisibilityRole.ADMINS_AND_ABOVE), USER_ID)).doesNotThrowAnyException();
            verifyNoInteractions(accessControlService);
        }

        @Test
        @DisplayName("MANAGE_FILES を持つ MEMBER: ファイルの値を満たさなければ COMMON_002。ファイルに値が無ければフォルダの値を継ぐ")
        void memberMustSatisfyEffectiveMinRole() {
            memberWithManageFiles();
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(false);

            for (SharedFileEntity file : new SharedFileEntity[]{file(FileVisibilityRole.ADMINS_AND_ABOVE), file(null)}) {
                assertThatThrownBy(() -> guard.authorizeExistingFileWrite(
                        folder(FileVisibilityRole.ADMINS_AND_ABOVE), file, USER_ID))
                        .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                                .isEqualTo(CommonErrorCode.COMMON_002));
            }
        }

        @Test
        @DisplayName("MANAGE_FILES を持つ MEMBER: 満たせば許可（ファイルの値がフォルダより優先）。どちらにも値が無ければ段を照会しない")
        void memberIsAllowedWhenVisible() {
            memberWithManageFiles();
            assertThatCode(() -> guard.authorizeExistingFileWrite(folder(null), file(null), USER_ID))
                    .doesNotThrowAnyException();
            verify(accessControlService, never()).hasRoleOrAbove(anyLong(), anyLong(), anyString(), anyString());

            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);
            assertThatCode(() -> guard.authorizeExistingFileWrite(folder(FileVisibilityRole.ADMINS_AND_ABOVE),
                    file(FileVisibilityRole.MEMBERS_AND_ABOVE), USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("PERSONAL の所有者は最低可視ロールを見ない。他人は FILE_NOT_FOUND")
        void personalIgnoresMinRole() {
            SharedFileEntity file = file(FileVisibilityRole.ADMINS_AND_ABOVE);
            assertThatCode(() -> guard.authorizeExistingFileWrite(personal(), file, OWNER_ID)).doesNotThrowAnyException();
            assertThatThrownBy(() -> guard.authorizeExistingFileWrite(personal(), file, USER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            verifyNoInteractions(accessControlService, scopeContentAccessGate);
        }

        @Test
        @DisplayName("大会スコープは呼び出し側に任せ、最低可視ロールも見ない")
        void tournamentIsDelegated() {
            SharedFolderEntity folder = SharedFolderEntity.builder().id(4L).scopeType(FileScopeType.TOURNAMENT)
                    .scopeRefId(99L).organizationId(ORG_ID).name("f").build();
            assertThatCode(() -> guard.authorizeExistingFileWrite(folder, file(FileVisibilityRole.ADMINS_AND_ABOVE),
                    USER_ID)).doesNotThrowAnyException();
            verifyNoInteractions(accessControlService, scopeContentAccessGate);
        }
    }

    // ── 各入口が判定を通ること ────────────────────────────────────────────

    @Nested
    @DisplayName("SharedFileService の書き込みの入口")
    class FileServiceEntries {

        @Mock private SharedFileRepository fileRepository;
        @Mock private SharedFileVersionRepository versionRepository;
        @Mock private FileSharingMapper fileSharingMapper;
        @Mock private SharedFolderService folderService;
        @Mock private SharedFileQuotaService quotaService;
        @Mock private R2StorageService r2StorageService;
        @Mock private SharedFolderQueryService folderQueryService;
        @Mock private FolderScopeAccessGuard folderScopeAccessGuard;
        @Mock private StorageAclService storageAclService;
        @Mock private StorageAccessService storageAccessService;
        @Mock private SharedFolderAccessGuard folderAccessGuard;
        /** CMP-261217-0206: 作成・削除はフォルダ行を共有ロックで取り直してから判定する。 */
        @Mock private SharedFolderRepository folderRepository;
        /** CMP-261217-0206: 削除はファイル行を排他ロックで取り直す前に、読んだ Entity を外す。 */
        @Mock private EntityManager entityManager;

        @InjectMocks
        private SharedFileService service;

        private void deny(SharedFolderEntity folder, FileSharingErrorCode concealCode) {
            willThrow(new BusinessException(concealCode))
                    .given(folderAccessGuard).authorizeFileWrite(folder, USER_ID, concealCode);
        }

        /** 既存ファイル起点の入口（CMP-261226-1810）の拒否。 */
        private void denyExisting(SharedFolderEntity folder, SharedFileEntity file) {
            willThrow(new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND))
                    .given(folderAccessGuard).authorizeExistingFileWrite(folder, file, USER_ID);
        }

        @Test
        @DisplayName("アップロード URL の発行: フォルダ ID 起点なので FOLDER_NOT_FOUND を秘匿コードに渡し、拒否なら URL も pending も作らない")
        void presignUpload() {
            SharedFolderEntity folder = team(1L);
            given(folderService.findFolderOrThrow(1L)).willReturn(folder);
            deny(folder, FileSharingErrorCode.FOLDER_NOT_FOUND);

            assertThatThrownBy(() -> service.presignUpload(1L, USER_ID,
                    new SharedFilePresignRequest(1L, "a.pdf", "application/pdf", 10L)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verifyNoInteractions(r2StorageService, storageAclService, quotaService);
        }

        @Test
        @DisplayName("作成: FOLDER_NOT_FOUND を秘匿コードに渡し、拒否ならファイルも版も使用量も作らない")
        void createFile() {
            SharedFolderEntity folder = team(1L);
            given(folderRepository.findByIdForShare(1L)).willReturn(Optional.of(folder));
            deny(folder, FileSharingErrorCode.FOLDER_NOT_FOUND);

            assertThatThrownBy(() -> service.createFile(USER_ID,
                    new CreateFileRequest(1L, "a.pdf", "files/a.pdf", 10L, "application/pdf", null, null, null)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            verify(fileRepository, never()).save(any());
            verifyNoInteractions(versionRepository, storageAclService, quotaService);
        }

        @Test
        @DisplayName("名前変更: 移動元（ファイル ID 起点）に FILE_NOT_FOUND を渡し、拒否なら名前を変えない")
        void renameChecksSource() {
            SharedFileEntity file = SharedFileEntity.builder().folderId(1L).name("before.pdf").build();
            SharedFolderEntity folder = team(1L);
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(file));
            given(folderService.findFolderOrThrow(1L)).willReturn(folder);
            denyExisting(folder, file);

            try (MockedStatic<SecurityUtils> security = Mockito.mockStatic(SecurityUtils.class)) {
                security.when(SecurityUtils::getCurrentUserIdOrNull).thenReturn(USER_ID);
                assertThatThrownBy(() -> service.updateFile(FILE_ID,
                        new UpdateFileRequest("after.pdf", null, null, null, null)))
                        .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            }
            assertThat(file.getName()).isEqualTo("before.pdf");
            verify(fileRepository, never()).save(any());
        }

        @Test
        @DisplayName("移動: 移動元が通っても、移動先（フォルダ ID 起点）に FOLDER_NOT_FOUND を渡し、拒否なら folder_id を変えない")
        void moveChecksTarget() {
            SharedFileEntity file = SharedFileEntity.builder().folderId(1L).name("a.pdf").build();
            SharedFolderEntity source = team(1L);
            SharedFolderEntity target = team(2L);
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(file));
            given(folderService.findFolderOrThrow(1L)).willReturn(source);
            given(folderService.findFolderOrThrow(2L)).willReturn(target);
            willDoNothing().given(folderAccessGuard).authorizeExistingFileWrite(source, file, USER_ID);
            deny(target, FileSharingErrorCode.FOLDER_NOT_FOUND);

            try (MockedStatic<SecurityUtils> security = Mockito.mockStatic(SecurityUtils.class)) {
                security.when(SecurityUtils::getCurrentUserIdOrNull).thenReturn(USER_ID);
                assertThatThrownBy(() -> service.updateFile(FILE_ID, new UpdateFileRequest(null, null, 2L, null, null)))
                        .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
            }
            verify(folderAccessGuard).authorizeExistingFileWrite(source, file, USER_ID);
            assertThat(file.getFolderId()).isEqualTo(1L);
            verify(fileRepository, never()).save(any());
        }

        @Test
        @DisplayName("削除: FILE_NOT_FOUND を渡し、拒否なら論理削除も ACL の解放も使用量の減算もしない")
        void deleteFile() {
            SharedFileEntity file = SharedFileEntity.builder().folderId(1L).fileSize(10L).build();
            SharedFolderEntity folder = team(1L);
            given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(file));
            given(folderRepository.findByIdForShare(1L)).willReturn(Optional.of(folder));
            given(fileRepository.findByIdForUpdate(FILE_ID)).willReturn(Optional.of(file));
            denyExisting(folder, file);

            assertThatThrownBy(() -> service.deleteFile(FILE_ID, USER_ID))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            assertThat(file.getDeletedAt()).isNull();
            verify(fileRepository, never()).save(any());
            verifyNoInteractions(versionRepository, storageAclService, quotaService);
        }
    }

    @Nested
    @DisplayName("SharedFileVersionService の版の追加")
    class VersionEntry {

        @Mock private SharedFileVersionRepository versionRepository;
        @Mock private SharedFileService fileService;
        @Mock private FileSharingMapper fileSharingMapper;
        @Mock private SharedFileQuotaService quotaService;
        @Mock private StorageAclService storageAclService;
        @Mock private SharedFolderAccessGuard folderAccessGuard;
        @Mock private FolderScopeAccessGuard folderScopeAccessGuard;
        /** CMP-261217-0206: 版の追加はフォルダ行 FOR SHARE → ファイル行 FOR UPDATE で取り直してから判定する。 */
        @Mock private SharedFolderRepository folderRepository;
        @Mock private SharedFileRepository fileRepository;
        @Mock private EntityManager entityManager;

        @InjectMocks
        private SharedFileVersionService versionService;

        @Test
        @DisplayName("ファイルの作成・削除と同じ判定に FILE_NOT_FOUND を渡し、拒否なら版もクォータも触らない")
        void delegatesToTheSingleWriteCheck() {
            SharedFileEntity file = SharedFileEntity.builder().folderId(1L).currentVersion(1).build();
            SharedFolderEntity folder = team(1L);
            given(fileService.findFileOrThrow(FILE_ID)).willReturn(file);
            given(folderRepository.findByIdForShare(1L)).willReturn(Optional.of(folder));
            given(fileRepository.findByIdForUpdate(FILE_ID)).willReturn(Optional.of(file));
            willThrow(new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND))
                    .given(folderAccessGuard).authorizeExistingFileWrite(folder, file, USER_ID);

            assertThatThrownBy(() -> versionService.createVersion(FILE_ID, USER_ID,
                    new CreateVersionRequest("files/x.pdf", 10L, "application/pdf", null)))
                    .satisfies(e -> assertThat(codeOf(e)).isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            assertThat(file.getCurrentVersion()).isEqualTo(1);
            verify(versionRepository, never()).save(any());
            verifyNoInteractions(quotaService, storageAclService);
        }
    }
}
