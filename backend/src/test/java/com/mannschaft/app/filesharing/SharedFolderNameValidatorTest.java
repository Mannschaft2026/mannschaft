package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.filesharing.service.SharedFolderNameValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * {@link SharedFolderNameValidator} の単体テスト（CMP-261224-1829）。
 *
 * <p>scope_type ごとの Repository の選択と引数・重複時の 409・null 防御（照会しない）を確かめる。派生クエリの条件と
 * 論理削除の適用は実 DB の SharedFolderScopeContractIT（AC-9・AC-20）が担う。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SharedFolderNameValidator 単体テスト")
class SharedFolderNameValidatorTest {

    @Mock
    private SharedFolderRepository folderRepository;

    @InjectMocks
    private SharedFolderNameValidator validator;

    private static final Long TEAM_ID = 1L;
    private static final Long ORG_ID = 2L;
    private static final Long USER_ID = 3L;
    private static final Long REF_ID = 4L;
    private static final Long PARENT_ID = 50L;
    private static final String NAME = "合宿資料";

    private static SharedFolderEntity.SharedFolderEntityBuilder<?, ?> folder(FileScopeType type) {
        return SharedFolderEntity.builder().scopeType(type).name(NAME).createdBy(USER_ID);
    }

    @Nested
    @DisplayName("ルート直下は作成先スコープの exists を 1 本だけ呼ぶ")
    class Root {

        @Test
        @DisplayName("TEAM: scope_type と team_id で照会する")
        void team() {
            validator.requireUniqueAmongSiblings(folder(FileScopeType.TEAM).teamId(TEAM_ID).build());

            verify(folderRepository).existsByScopeTypeAndTeamIdAndParentIdIsNullAndName(FileScopeType.TEAM, TEAM_ID, NAME);
            verifyNoMoreInteractions(folderRepository);
        }

        @Test
        @DisplayName("ORGANIZATION: scope_type と organization_id（scope_ref_id IS NULL）で照会する")
        void organization() {
            validator.requireUniqueAmongSiblings(folder(FileScopeType.ORGANIZATION).organizationId(ORG_ID).build());

            verify(folderRepository).existsByScopeTypeAndOrganizationIdAndScopeRefIdIsNullAndParentIdIsNullAndName(
                    FileScopeType.ORGANIZATION, ORG_ID, NAME);
            verifyNoMoreInteractions(folderRepository);
        }

        @Test
        @DisplayName("PERSONAL: scope_type と user_id で照会する")
        void personal() {
            validator.requireUniqueAmongSiblings(folder(FileScopeType.PERSONAL).userId(USER_ID).build());

            verify(folderRepository).existsByScopeTypeAndUserIdAndParentIdIsNullAndName(
                    FileScopeType.PERSONAL, USER_ID, NAME);
            verifyNoMoreInteractions(folderRepository);
        }

        @ParameterizedTest
        @EnumSource(value = FileScopeType.class, names = {"TOURNAMENT", "TOURNAMENT_DIVISION"})
        @DisplayName("大会系: scope_type と organization_id・scope_ref_id で照会する")
        void tournament(FileScopeType type) {
            validator.requireUniqueAmongSiblings(folder(type).organizationId(ORG_ID).scopeRefId(REF_ID).build());

            verify(folderRepository).existsByScopeTypeAndOrganizationIdAndScopeRefIdAndParentIdIsNullAndName(
                    type, ORG_ID, REF_ID, NAME);
            verifyNoMoreInteractions(folderRepository);
        }

        @Test
        @DisplayName("同名があれば 409 FILE_SHARING_013")
        void duplicate() {
            given(folderRepository.existsByScopeTypeAndTeamIdAndParentIdIsNullAndName(FileScopeType.TEAM, TEAM_ID, NAME))
                    .willReturn(true);

            assertThatThrownBy(() -> validator.requireUniqueAmongSiblings(
                    folder(FileScopeType.TEAM).teamId(TEAM_ID).build()))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> {
                        assertThat(((BusinessException) ex).getErrorCode())
                                .isEqualTo(FileSharingErrorCode.FOLDER_NAME_DUPLICATE);
                        assertThat(FileSharingErrorCode.FOLDER_NAME_DUPLICATE.getCode()).isEqualTo("FILE_SHARING_013");
                    });
        }

        @Test
        @DisplayName("照会の例外は握りつぶさずそのまま伝える")
        void lookupFailurePropagates() {
            QueryTimeoutException failure = new QueryTimeoutException("timeout");
            given(folderRepository.existsByScopeTypeAndUserIdAndParentIdIsNullAndName(
                    FileScopeType.PERSONAL, USER_ID, NAME)).willThrow(failure);

            assertThatThrownBy(() -> validator.requireUniqueAmongSiblings(
                    folder(FileScopeType.PERSONAL).userId(USER_ID).build()))
                    .isSameAs(failure);
        }
    }

    @Nested
    @DisplayName("配下は同じ親の中で判定する（不変）")
    class Child {

        @Test
        @DisplayName("parentId があれば existsByParentIdAndName だけを呼ぶ")
        void child() {
            assertThatCode(() -> validator.requireUniqueAmongSiblings(
                    folder(FileScopeType.TEAM).teamId(TEAM_ID).parentId(PARENT_ID).build()))
                    .doesNotThrowAnyException();

            verify(folderRepository).existsByParentIdAndName(PARENT_ID, NAME);
            verifyNoMoreInteractions(folderRepository);
        }

        @Test
        @DisplayName("同じ親に同名があれば 409")
        void childDuplicate() {
            given(folderRepository.existsByParentIdAndName(PARENT_ID, NAME)).willReturn(true);

            assertThatThrownBy(() -> validator.requireUniqueAmongSiblings(
                    folder(FileScopeType.ORGANIZATION).organizationId(ORG_ID).parentId(PARENT_ID).build()))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NAME_DUPLICATE));
        }
    }

    @Nested
    @DisplayName("null 防御: scopeType や必須スコープ ID が欠けたら照会しない（null→IS NULL で横断させない）")
    class NullGuard {

        @Test
        @DisplayName("scopeType が null")
        void scopeTypeNull() {
            assertIllegal(SharedFolderEntity.builder().name(NAME).teamId(TEAM_ID).build());
        }

        @Test
        @DisplayName("TEAM で team_id が null")
        void teamIdNull() {
            assertIllegal(folder(FileScopeType.TEAM).organizationId(ORG_ID).userId(USER_ID).build());
        }

        @Test
        @DisplayName("ORGANIZATION で organization_id が null")
        void orgIdNull() {
            assertIllegal(folder(FileScopeType.ORGANIZATION).teamId(TEAM_ID).build());
        }

        @Test
        @DisplayName("PERSONAL で user_id が null")
        void userIdNull() {
            assertIllegal(folder(FileScopeType.PERSONAL).teamId(TEAM_ID).build());
        }

        @ParameterizedTest
        @EnumSource(value = FileScopeType.class, names = {"TOURNAMENT", "TOURNAMENT_DIVISION"})
        @DisplayName("大会系で主催組織 ID だけ欠ける")
        void tournamentOrgNull(FileScopeType type) {
            assertIllegal(folder(type).scopeRefId(REF_ID).build());
        }

        @ParameterizedTest
        @EnumSource(value = FileScopeType.class, names = {"TOURNAMENT", "TOURNAMENT_DIVISION"})
        @DisplayName("大会系で scope_ref_id だけ欠ける")
        void tournamentRefNull(FileScopeType type) {
            assertIllegal(folder(type).organizationId(ORG_ID).build());
        }

        private void assertIllegal(SharedFolderEntity unsaved) {
            assertThatThrownBy(() -> validator.requireUniqueAmongSiblings(unsaved))
                    .isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(folderRepository);
        }
    }
}
