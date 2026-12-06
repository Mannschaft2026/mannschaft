package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.filesharing.service.SharedFileReadAuthorizer;
import com.mannschaft.app.filesharing.service.SharedFolderAccessGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link SharedFileReadAuthorizer} の単体テスト（CMP-261124-0159 PR-D1）。
 * ファイル不在と親フォルダ不在（論理削除）が同一の応答になること（存在の区別を作らない）を固定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SharedFileReadAuthorizer 単体テスト")
class SharedFileReadAuthorizerTest {

    @Mock
    private SharedFileRepository fileRepository;
    @Mock
    private SharedFolderRepository folderRepository;
    @Mock
    private SharedFolderAccessGuard folderAccessGuard;

    @InjectMocks
    private SharedFileReadAuthorizer authorizer;

    private static final Long FILE_ID = 100L;
    private static final Long FOLDER_ID = 1L;
    private static final Long USER_ID = 10L;

    @Test
    @DisplayName("ファイル不在は FILE_NOT_FOUND")
    void ファイル不在() {
        given(fileRepository.findById(FILE_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> authorizer.authorizeFileView(FILE_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND);
    }

    @Test
    @DisplayName("親フォルダが論理削除済みでもファイル不在と同一の FILE_NOT_FOUND（FOLDER_NOT_FOUND にしない）")
    void 親フォルダ不在はファイル不在と同一() {
        SharedFileEntity file = SharedFileEntity.builder().folderId(FOLDER_ID).name("a.pdf").fileKey("k")
                .fileSize(1L).contentType("application/pdf").createdBy(1L).build();
        given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(file));
        given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> authorizer.authorizeFileView(FILE_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND);
    }

    @Test
    @DisplayName("両方あれば閲覧認可（ファイル単位）に委譲する")
    void 委譲() {
        SharedFileEntity file = SharedFileEntity.builder().folderId(FOLDER_ID).name("a.pdf").fileKey("k")
                .fileSize(1L).contentType("application/pdf").createdBy(1L).build();
        SharedFolderEntity folder = SharedFolderEntity.builder().scopeType(FileScopeType.TEAM).teamId(5L)
                .name("f").createdBy(1L).build();
        given(fileRepository.findById(FILE_ID)).willReturn(Optional.of(file));
        given(folderRepository.findById(FOLDER_ID)).willReturn(Optional.of(folder));

        authorizer.authorizeFileView(FILE_ID, USER_ID);

        verify(folderAccessGuard).authorizeFileView(folder, file, USER_ID);
    }
}
