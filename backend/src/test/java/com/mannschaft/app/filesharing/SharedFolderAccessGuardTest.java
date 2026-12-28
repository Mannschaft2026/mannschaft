package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.service.FolderScopeAccessGuard;
import com.mannschaft.app.filesharing.service.SharedFolderAccessGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link SharedFolderAccessGuard} の単体テスト。
 *
 * <p>ファイル共有ドメインの認可判定を一元的に検証する。判定材料は取得済みエンティティが保持する
 * スコープのみであり、リクエスト申告値は用いない。検証する層は次の 3 段である。</p>
 * <ol>
 *   <li>基本認可（PERSONAL 所有者 / TEAM・ORGANIZATION メンバーシップ / 大会系はガード委譲）</li>
 *   <li>B: 最低可視ロール（ファイル値優先 → フォルダ継承。Z-C1: SYSTEM_ADMIN も貫通しない）</li>
 *   <li>C: ダウンロード禁止フラグ（フォルダ OR ファイルの単調な AND 評価）</li>
 * </ol>
 * <p>加えて、削除・公開リンク管理の強い権限（管理者限定）、親フォルダの接ぎ木封鎖
 * （{@code requireParentWithinScope}）を検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SharedFolderAccessGuard 単体テスト")
class SharedFolderAccessGuardTest {

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @Mock
    private FolderScopeAccessGuard folderScopeAccessGuard;

    @InjectMocks
    private SharedFolderAccessGuard guard;

    private static final Long USER_ID = 10L;
    private static final Long OTHER_USER_ID = 99L;
    private static final Long FOLDER_ID = 100L;
    private static final Long FILE_ID = 300L;
    private static final Long TEAM_ID = 5L;
    private static final Long ORG_ID = 7L;
    private static final Long TOURNAMENT_REF_ID = 42L;

    /** ファイル ID 経路のテストは、既定ではスコープ内容の閲覧が許可される状態から始める（拒否は個別テストで上書き）。 */
    @org.junit.jupiter.api.BeforeEach
    void allowScopeContentByDefault() {
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.canAccessScopeContent(USER_ID, ORG_ID, "ORGANIZATION"))
                .thenReturn(true);
    }

    private SharedFolderEntity personalFolder(Long ownerId) {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.PERSONAL).userId(ownerId)
                .name("個人フォルダ").createdBy(ownerId).build();
    }

    private SharedFolderEntity teamFolder() {
        return teamFolder(null);
    }

    private SharedFolderEntity teamFolder(FileVisibilityRole minRole) {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.TEAM).teamId(TEAM_ID)
                .minVisibleRole(minRole)
                .name("チームフォルダ").createdBy(USER_ID).build();
    }

    private SharedFolderEntity orgFolder() {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.ORGANIZATION).organizationId(ORG_ID)
                .name("組織フォルダ").createdBy(USER_ID).build();
    }

    private SharedFolderEntity tournamentFolder() {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.TOURNAMENT).organizationId(ORG_ID)
                .scopeRefId(TOURNAMENT_REF_ID).name("大会フォルダ").createdBy(USER_ID).build();
    }

    private SharedFolderEntity dlDisabledTeamFolder() {
        return SharedFolderEntity.builder()
                .id(FOLDER_ID).scopeType(FileScopeType.TEAM).teamId(TEAM_ID)
                .downloadDisabled(true).name("f").createdBy(USER_ID).build();
    }

    private SharedFileEntity fileIn(SharedFolderEntity folder, FileVisibilityRole fileMinRole, boolean dlDisabled) {
        return SharedFileEntity.builder()
                .id(FILE_ID).folderId(folder.getId()).name("doc.pdf").fileKey("k").fileSize(10L)
                .contentType("application/pdf").createdBy(USER_ID).currentVersion(1)
                .minVisibleRole(fileMinRole).downloadDisabled(dlDisabled).build();
    }

    /**
     * 基本認可（{@code authorizeView} / {@code authorizeBaseView}）。
     * ファイル単位 DL URL 発行から再利用される入口でもあり、スコープ別ポリシーが等しく適用される。
     */
    @Nested
    @DisplayName("authorizeView — スコープ別の基本認可（DL 認可の再利用入口）")
    class AuthorizeFolderViewById {

        @Test
        @DisplayName("PERSONAL 本人は通過する（例外なし）")
        void PERSONAL本人_通過() {
            guard.authorizeView(personalFolder(USER_ID), USER_ID);
            // 例外が出なければ OK（個人スコープでは外部サービス呼び出しなし）
            verify(scopeContentAccessGate, never()).canAccessScopeContent(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("PERSONAL 他人は 404（FOLDER_NOT_FOUND・存在隠蔽）")
        void PERSONAL他人_404() {
            SharedFolderEntity folder = personalFolder(OTHER_USER_ID);

            assertThatThrownBy(() -> guard.authorizeView(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("TEAM メンバーは中身の閲覧判定（canAccessScopeContent）を通して通過する")
        void TEAMメンバー_通過() {
            guard.authorizeView(teamFolder(), USER_ID);

            verify(scopeContentAccessGate).canAccessScopeContent(USER_ID, TEAM_ID, "TEAM");
        }

        @Test
        @DisplayName("TEAM 非メンバーは不在フォルダと同一の 404（FOLDER_NOT_FOUND。CMP-261222-1959）")
        void TEAM非メンバー_404() {
            SharedFolderEntity folder = teamFolder();
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeView(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("ORGANIZATION 非メンバーも不在フォルダと同一の 404（FOLDER_NOT_FOUND。CMP-261222-1959）")
        void ORGANIZATION非メンバー_404() {
            SharedFolderEntity folder = orgFolder();
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeBaseView(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("ORGANIZATION は organizationId/\"ORGANIZATION\" でメンバーシップを検証する")
        void ORGANIZATION_メンバーシップ検証() {
            guard.authorizeView(orgFolder(), USER_ID);

            verify(scopeContentAccessGate).canAccessScopeContent(USER_ID, ORG_ID, "ORGANIZATION");
        }

        @Test
        @DisplayName("TOURNAMENT は FolderScopeAccessGuard へ委譲する")
        void TOURNAMENT_guard委譲() {
            guard.authorizeView(tournamentFolder(), USER_ID);

            verify(folderScopeAccessGuard).checkFolderViewByFolderId(FOLDER_ID, USER_ID);
        }

        @Test
        @DisplayName("authorizeBaseView は最低可視ロールを評価しない（基本認可のみ）")
        void authorizeBaseView_minRole評価なし() {
            guard.authorizeBaseView(teamFolder(FileVisibilityRole.ADMINS_AND_ABOVE), USER_ID);

            verify(scopeContentAccessGate).canAccessScopeContent(USER_ID, TEAM_ID, "TEAM");
            verify(accessControlService, never()).hasRoleOrAbove(anyLong(), anyLong(), any(), any());
        }
    }

    /**
     * 削除・公開リンク管理（{@code authorizeDelete}）の認可。
     *
     * <p>閲覧より強い権限を要求する。PERSONAL は本人のみ（他人は 404・存在秘匿）、
     * TEAM / ORGANIZATION は管理者（ADMIN / DEPUTY_ADMIN）限定で、中身を見られる一般 MEMBER は 403、見られない者は
     * 不在フォルダと同一の 404（CMP-261222-1959）、
     * 大会系は編集認可へ委譲する。</p>
     */
    @Nested
    @DisplayName("authorizeDelete — 削除・公開リンク管理の強い認可")
    class DeleteFolder {

        @Test
        @DisplayName("AC-FD-3: 他人の個人フォルダは 404")
        void ACFD3_他人個人_404() {
            SharedFolderEntity folder = personalFolder(OTHER_USER_ID);

            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("AC-FD-4: 非所属チームフォルダは不在フォルダと同一の 404（CMP-261222-1959。管理者でなく中身も見られない）")
        void ACFD4_非所属チーム_404() {
            SharedFolderEntity folder = teamFolder();
            // CMP-261224-2206: 管理者判定は親チーム上限つきの区分 (b)（isScopeAdminOrAboveWithoutExemption）。
            // CMP-261222-1959: 管理者でなく、中身も見られない（区分 (b)）者は不在フォルダと同一の FOLDER_NOT_FOUND
            // （ファイル ID・リンク ID 起点の応答は service パッケージの SharedFolderManageConcealmentTest）
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("AC-FD-4c: 非所属の組織フォルダも不在フォルダと同一の 404（CMP-261222-1959）")
        void ACFD4c_非所属組織_404() {
            SharedFolderEntity folder = orgFolder();
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION"))
                    .willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION"))
                    .willReturn(false);

            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID))
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("AC-FD-4b: 所属していても一般 MEMBER は TEAM フォルダを削除できず 403（管理者限定）")
        void ACFD4b_一般MEMBER_403() {
            // 一般メンバーは中身を見られる（区分 (b)）が管理者判定が偽 → 同一スコープの権限不足として 403 COMMON_002。
            SharedFolderEntity folder = teamFolder();
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
            given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertThatThrownBy(() -> guard.authorizeDelete(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("AC-FD-8: TEAM の ADMIN は管理者判定を通過して削除可（checkMembership は使わない）")
        void ACFD8_ADMIN_削除可() {
            // ADMIN は管理者判定（区分 (b)・親チーム上限つき。CMP-261224-2206）が真 → 認可が通る。
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            assertThatCode(() -> guard.authorizeDelete(teamFolder(), USER_ID)).doesNotThrowAnyException();

            // 削除権限の関門は管理者判定（メンバーシップ判定では弱すぎる）。
            verify(scopeContentAccessGate).isScopeAdminOrAboveWithoutExemption(USER_ID, TEAM_ID, "TEAM");
            verify(scopeContentAccessGate, never()).checkScopeContentAccess(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("AC-FD-8: ORGANIZATION の DEPUTY_ADMIN(副長) も管理者判定を通過して削除可")
        void ACFD8_DEPUTY_ADMIN_削除可() {
            // 管理者判定は isAdminOrAbove（内部 ADMIN_ROLES={ADMIN,DEPUTY_ADMIN}）に委ねるので副長も許可する。
            given(scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION"))
                    .willReturn(true);
            assertThatCode(() -> guard.authorizeDelete(orgFolder(), USER_ID)).doesNotThrowAnyException();

            verify(scopeContentAccessGate).isScopeAdminOrAboveWithoutExemption(USER_ID, ORG_ID, "ORGANIZATION");
            verify(scopeContentAccessGate, never()).checkScopeContentAccess(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("大会スコープは FolderScopeAccessGuard の編集認可へ委譲する")
        void 大会スコープ_編集認可へ委譲() {
            guard.authorizeDelete(tournamentFolder(), USER_ID);

            verify(folderScopeAccessGuard).checkFolderPostByFolderId(FOLDER_ID, USER_ID);
        }
    }

    // ============================================================
    // B: 最低可視ロール（表示制御）
    // ============================================================

    @Nested
    @DisplayName("B: 最低可視ロール — フォルダ経路（authorizeView）")
    class MinVisibleRoleFolder {

        @Test
        @DisplayName("AC-B1: min=ADMINS_AND_ABOVE のチームフォルダを非管理者 MEMBER が閲覧→403(COMMON_002)")
        void ACB1_ADMINS_MEMBER_403() {
            // メンバーシップは通過（checkMembership は void・doNothing）だが ADMIN 未満で min role が弾く。
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.ADMINS_AND_ABOVE);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeView(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("AC-B2: 同フォルダを ADMIN/DEPUTY_ADMIN(hasRoleOrAbove ADMIN=true) が閲覧→通過")
        void ACB2_ADMINS_ADMIN_200() {
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.ADMINS_AND_ABOVE);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(true);

            assertThatCode(() -> guard.authorizeView(folder, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("AC-B3: MEMBERS_AND_ABOVE を SUPPORTER(hasRoleOrAbove MEMBER=false) が閲覧→403")
        void ACB3_MEMBERS_SUPPORTER_403() {
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.MEMBERS_AND_ABOVE);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeView(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("AC-B3: MEMBERS_AND_ABOVE を MEMBER(hasRoleOrAbove MEMBER=true) が閲覧→通過")
        void ACB3_MEMBERS_MEMBER_200() {
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.MEMBERS_AND_ABOVE);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);

            assertThatCode(() -> guard.authorizeView(folder, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("AC-B6: min=NULL（既存データ）は所属者全員可視（hasRoleOrAbove を呼ばず非回帰）")
        void ACB6_NULL_非回帰() {
            guard.authorizeView(teamFolder(null), USER_ID);

            verify(scopeContentAccessGate).canAccessScopeContent(USER_ID, TEAM_ID, "TEAM");
            verify(accessControlService, never()).hasRoleOrAbove(anyLong(), anyLong(), any(), any());
            verify(accessControlService, never()).isSystemAdmin(anyLong());
        }

        @Test
        @DisplayName("Z-C1: SYSTEM_ADMIN も min role を貫通しない（ロールの無い閲覧者と同じ COMMON_002）")
        void SYSTEM_ADMIN_貫通しない() {
            // 戦役 Z-C1 で運営アカウントの素通しを除去した。旧テストは isSystemAdmin=true で通過を期待していたが、
            // 新方針では運営アカウントも hasRoleOrAbove の判定を受ける（所属が無いので false → 403）。
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.ADMINS_AND_ABOVE);

            assertThatThrownBy(() -> guard.authorizeView(folder, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(accessControlService, never()).isSystemAdmin(anyLong());
        }
    }

    @Nested
    @DisplayName("B: 最低可視ロール — ファイル経路（authorizeFileView・ファイル値優先→フォルダ継承）")
    class MinVisibleRoleFile {

        @Test
        @DisplayName("越境（TEAM 所属なし・親チーム上限超過を含む）はファイル不在と同一の FILE_NOT_FOUND（FILE_SHARING_002）")
        void 越境はファイル不在と同一() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, null, false);
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeFileView(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
            // DL 認可も同じ入口を通るため同一応答
            assertThatThrownBy(() -> guard.authorizeDownload(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
        }

        @Test
        @DisplayName("越境（ORGANIZATION 所属なし）もファイル不在と同一の FILE_NOT_FOUND")
        void 組織越境はファイル不在と同一() {
            SharedFolderEntity folder = orgFolder();
            SharedFileEntity file = fileIn(folder, null, false);
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeFileView(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
        }

        @Test
        @DisplayName("他人の PERSONAL フォルダのファイルはファイル不在と同一の FILE_NOT_FOUND（FOLDER_NOT_FOUND にしない）")
        void 他人のPERSONALはファイル不在と同一() {
            SharedFolderEntity folder = personalFolder(OTHER_USER_ID);
            SharedFileEntity file = fileIn(folder, null, false);

            assertThatThrownBy(() -> guard.authorizeFileView(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
        }

        @Test
        @DisplayName("AC-B4: フォルダ=MEMBERS_AND_ABOVE・ファイル=NULL→フォルダ継承で MEMBER 可視")
        void ACB4_ファイルNULL_フォルダ継承() {
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.MEMBERS_AND_ABOVE);
            SharedFileEntity file = fileIn(folder, null, false);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);

            assertThatCode(() -> guard.authorizeFileView(folder, file, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("AC-B5: ファイル=ADMINS_AND_ABOVE・フォルダ=NULL→ファイル優先で ADMIN のみ（非管理者は403）")
        void ACB5_ファイル優先_非管理者403() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, FileVisibilityRole.ADMINS_AND_ABOVE, false);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeFileView(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("AC-B5: ファイル=ADMINS_AND_ABOVE・フォルダ=NULL→ADMIN は可視")
        void ACB5_ファイル優先_ADMIN可視() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, FileVisibilityRole.ADMINS_AND_ABOVE, false);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(true);

            assertThatCode(() -> guard.authorizeFileView(folder, file, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("AC-B8: min role は authorizeDownload(DL URL 発行)にも効く（フォルダ ADMINS を非管理者→403）")
        void ACB8_DL認可にも効く() {
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.ADMINS_AND_ABOVE);
            SharedFileEntity file = fileIn(folder, null, false);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(false);

            assertThatThrownBy(() -> guard.authorizeDownload(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }
    }

    /**
     * 実効最低可視ロールの解決規約（ファイル値優先 → フォルダ継承 → 両方 NULL は判定スキップ）。
     */
    @Nested
    @DisplayName("effectiveMinRole — ファイル値優先・フォルダ継承")
    class EffectiveMinRole {

        @Test
        @DisplayName("ファイル値があればファイル値を採る（フォルダ値より優先）")
        void ファイル値優先() {
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.SUPPORTERS_AND_ABOVE);
            SharedFileEntity file = fileIn(folder, FileVisibilityRole.ADMINS_AND_ABOVE, false);

            assertThat(guard.effectiveMinRole(file, folder)).isEqualTo(FileVisibilityRole.ADMINS_AND_ABOVE);
        }

        @Test
        @DisplayName("ファイル値が NULL ならフォルダ値を継承する")
        void フォルダ継承() {
            SharedFolderEntity folder = teamFolder(FileVisibilityRole.MEMBERS_AND_ABOVE);
            SharedFileEntity file = fileIn(folder, null, false);

            assertThat(guard.effectiveMinRole(file, folder)).isEqualTo(FileVisibilityRole.MEMBERS_AND_ABOVE);
        }

        @Test
        @DisplayName("両方 NULL なら NULL（所属者全員可視＝判定スキップ）")
        void 両方NULL() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, null, false);

            assertThat(guard.effectiveMinRole(file, folder)).isNull();
        }
    }

    // ============================================================
    // C: ダウンロード禁止フラグ（authorizeDownload / requireDownloadEnabled）
    // ============================================================

    @Nested
    @DisplayName("C: ダウンロード禁止フラグ — authorizeDownload / 閲覧は通す")
    class DownloadDisabled {

        @Test
        @DisplayName("AC-C1: file.downloadDisabled=true→authorizeDownload が DOWNLOAD_DISABLED(403)")
        void ACC1_ファイル禁止_403() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, null, true);

            assertThatThrownBy(() -> guard.authorizeDownload(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.DOWNLOAD_DISABLED));
        }

        @Test
        @DisplayName("AC-C2: DL 禁止でも閲覧（authorizeFileView）は通る")
        void ACC2_禁止でも閲覧可() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, null, true);

            assertThatCode(() -> guard.authorizeFileView(folder, file, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("AC-C3: フォルダ=true・ファイル未設定→配下 DL は 403（継承）")
        void ACC3_フォルダ禁止_継承403() {
            SharedFolderEntity folder = dlDisabledTeamFolder();
            SharedFileEntity file = fileIn(folder, null, false);

            assertThatThrownBy(() -> guard.authorizeDownload(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.DOWNLOAD_DISABLED));
        }

        @Test
        @DisplayName("AC-C4: フォルダ=true・ファイル=false→それでも403（禁止は単調・ファイルで解除不可）")
        void ACC4_単調_ファイルfalseでも403() {
            SharedFolderEntity folder = dlDisabledTeamFolder();
            SharedFileEntity file = fileIn(folder, null, false); // ファイル側 false

            assertThatThrownBy(() -> guard.authorizeDownload(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.DOWNLOAD_DISABLED));
        }

        @Test
        @DisplayName("AC-C5: 既定 false→従来どおり DL 可（非回帰）")
        void ACC5_既定false_DL可() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, null, false);

            assertThatCode(() -> guard.authorizeDownload(folder, file, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("AC-C6（Z-C1 で反転）: SYSTEM_ADMIN も DL 禁止を貫通しない（DOWNLOAD_DISABLED）")
        void ACC6_SYSTEM_ADMIN_貫通しない() {
            // 戦役 Z-C1: 運営アカウントの素通しを除去した。旧テストは DL 可を期待していた。
            SharedFolderEntity folder = dlDisabledTeamFolder();
            SharedFileEntity file = fileIn(folder, null, true);

            assertThatThrownBy(() -> guard.authorizeDownload(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.DOWNLOAD_DISABLED));
            verify(accessControlService, never()).isSystemAdmin(anyLong());
        }
    }

    /**
     * 公開リンク経路の貫通防御。トークンは capability でありスコープ認可は通さないが、
     * ダウンロード禁止フラグは公開リンクでも必ず評価され、AND 評価が保たれる。
     */
    @Nested
    @DisplayName("C: requireDownloadEnabled — 公開リンク経路でも禁止が貫通する")
    class RequireDownloadEnabled {

        @Test
        @DisplayName("フォルダ側 true → DOWNLOAD_DISABLED（公開リンクでも DL 不可）")
        void フォルダ側true_403() {
            SharedFolderEntity folder = dlDisabledTeamFolder();
            SharedFileEntity file = fileIn(folder, null, false);

            assertThatThrownBy(() -> guard.requireDownloadEnabled(folder, file))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.DOWNLOAD_DISABLED));
        }

        @Test
        @DisplayName("ファイル側 true → DOWNLOAD_DISABLED（公開リンクでも DL 不可）")
        void ファイル側true_403() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, null, true);

            assertThatThrownBy(() -> guard.requireDownloadEnabled(folder, file))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.DOWNLOAD_DISABLED));
        }

        @Test
        @DisplayName("両方 false → 通過（スコープ認可は評価しない）")
        void 両方false_通過() {
            SharedFolderEntity folder = teamFolder(null);
            SharedFileEntity file = fileIn(folder, null, false);

            assertThatCode(() -> guard.requireDownloadEnabled(folder, file)).doesNotThrowAnyException();
            verify(scopeContentAccessGate, never()).checkScopeContentAccess(anyLong(), anyLong(), any());
        }
    }

    // ============================================================
    // B: 一覧経路の許可レベル解決（resolveVisibleFileLevels）
    //    フォルダより厳しいファイル個別 min role のメタ露出をクエリ段階で絞るための土台。
    // ============================================================

    @Nested
    @DisplayName("B: resolveVisibleFileLevels — 一覧の許可レベル集合解決")
    class ResolveVisibleFileLevels {

        @Test
        @DisplayName("AC-2相当: TEAM で ADMIN 相当（全レベル満たす）→ 3 レベル全部を返す")
        void ADMIN_全レベル() {
            SharedFolderEntity folder = teamFolder(null);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "SUPPORTER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(true);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).containsExactlyInAnyOrder(
                    FileVisibilityRole.SUPPORTERS_AND_ABOVE,
                    FileVisibilityRole.MEMBERS_AND_ABOVE,
                    FileVisibilityRole.ADMINS_AND_ABOVE);
        }

        @Test
        @DisplayName("AC-1相当: TEAM で MEMBER 相当（ADMIN 未満）→ ADMINS_AND_ABOVE を含まない")
        void MEMBER_ADMINS除外() {
            SharedFolderEntity folder = teamFolder(null);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "SUPPORTER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(false);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).containsExactlyInAnyOrder(
                    FileVisibilityRole.SUPPORTERS_AND_ABOVE, FileVisibilityRole.MEMBERS_AND_ABOVE);
            assertThat(result).doesNotContain(FileVisibilityRole.ADMINS_AND_ABOVE);
        }

        @Test
        @DisplayName("AC-3相当: TEAM で SUPPORTER 相当（MEMBER 未満）→ SUPPORTERS_AND_ABOVE のみ")
        void SUPPORTER_MEMBERS除外() {
            SharedFolderEntity folder = teamFolder(null);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "SUPPORTER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(false);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(false);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).containsExactly(FileVisibilityRole.SUPPORTERS_AND_ABOVE);
        }

        @Test
        @DisplayName("どのレベルも満たさない→空集合（NULL ファイルのみ可視の合図）")
        void 満たさない_空集合() {
            SharedFolderEntity folder = teamFolder(null);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "SUPPORTER")).willReturn(false);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(false);
            given(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "ADMIN")).willReturn(false);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).isNotNull().isEmpty();
        }

        @Test
        @DisplayName("AC-5相当（Z-C1 で反転）: SYSTEM_ADMIN も全許可にならない（ロールの無い閲覧者と同じ空集合）")
        void SYSTEM_ADMIN_空集合() {
            // 戦役 Z-C1: 旧テストは null（全許可・hasRoleOrAbove を呼ばない）を期待していた。
            // 運営アカウントも hasRoleOrAbove で判定され、所属が無いので空集合（min_visible_role IS NULL のみ可視）。
            SharedFolderEntity folder = teamFolder(null);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).isNotNull().isEmpty();
            verify(accessControlService, never()).isSystemAdmin(anyLong());
        }

        @Test
        @DisplayName("PERSONAL は全許可（null＝所有者のみ・authorizeView で担保・role 判定しない）")
        void PERSONAL_null() {
            SharedFolderEntity folder = personalFolder(USER_ID);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).isNull();
            verify(accessControlService, never()).hasRoleOrAbove(anyLong(), anyLong(), any(), any());
        }

        @Test
        @DisplayName("ORGANIZATION は organizationId/\"ORGANIZATION\" で判定する")
        void ORG_スコープ解決() {
            SharedFolderEntity folder = orgFolder();
            given(accessControlService.hasRoleOrAbove(USER_ID, ORG_ID, "ORGANIZATION", "SUPPORTER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, ORG_ID, "ORGANIZATION", "MEMBER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, ORG_ID, "ORGANIZATION", "ADMIN")).willReturn(false);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).containsExactlyInAnyOrder(
                    FileVisibilityRole.SUPPORTERS_AND_ABOVE, FileVisibilityRole.MEMBERS_AND_ABOVE);
            verify(accessControlService).hasRoleOrAbove(USER_ID, ORG_ID, "ORGANIZATION", "ADMIN");
        }

        @Test
        @DisplayName("TOURNAMENT は主催組織 organizationId/\"ORGANIZATION\" ロールで判定する")
        void TOURNAMENT_主催組織で判定() {
            SharedFolderEntity folder = tournamentFolder();
            given(accessControlService.hasRoleOrAbove(USER_ID, ORG_ID, "ORGANIZATION", "SUPPORTER")).willReturn(true);
            given(accessControlService.hasRoleOrAbove(USER_ID, ORG_ID, "ORGANIZATION", "MEMBER")).willReturn(false);
            given(accessControlService.hasRoleOrAbove(USER_ID, ORG_ID, "ORGANIZATION", "ADMIN")).willReturn(false);

            Set<FileVisibilityRole> result = guard.resolveVisibleFileLevels(folder, USER_ID);

            assertThat(result).containsExactly(FileVisibilityRole.SUPPORTERS_AND_ABOVE);
        }
    }

    /**
     * 親フォルダの接ぎ木封鎖。他スコープの folderId を親に指定する経路を 404 で塞ぎ、
     * 他スコープにおける folderId の存在有無も漏らさない。
     */
    @Nested
    @DisplayName("requireParentWithinScope — 親フォルダの接ぎ木封鎖")
    class RequireParentWithinScope {

        @Test
        @DisplayName("スコープ種別が違う親は 404（FOLDER_NOT_FOUND）")
        void スコープ種別違い_404() {
            SharedFolderEntity parent = orgFolder();

            assertThatThrownBy(() -> guard.requireParentWithinScope(parent, FileScopeType.TEAM, TEAM_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("同種でもスコープ ID が違う親は 404（FOLDER_NOT_FOUND）")
        void スコープID違い_404() {
            SharedFolderEntity parent = teamFolder();

            assertThatThrownBy(() -> guard.requireParentWithinScope(parent, FileScopeType.TEAM, 999L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("スコープ種別・スコープ ID が一致する親は通過する")
        void 一致_通過() {
            SharedFolderEntity parent = teamFolder();

            assertThatCode(() -> guard.requireParentWithinScope(parent, FileScopeType.TEAM, TEAM_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("ORGANIZATION は organizationId で一致判定する")
        void ORGANIZATION_organizationIdで一致() {
            SharedFolderEntity parent = orgFolder();

            assertThatCode(() -> guard.requireParentWithinScope(parent, FileScopeType.ORGANIZATION, ORG_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("PERSONAL は他人所有の親を 404 で弾く（expectedScopeId=操作者 userId）")
        void PERSONAL_他人所有の親_404() {
            SharedFolderEntity parent = personalFolder(OTHER_USER_ID);

            assertThatThrownBy(() -> guard.requireParentWithinScope(parent, FileScopeType.PERSONAL, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("PERSONAL は本人所有の親なら通過する")
        void PERSONAL_本人所有の親_通過() {
            SharedFolderEntity parent = personalFolder(USER_ID);

            assertThatCode(() -> guard.requireParentWithinScope(parent, FileScopeType.PERSONAL, USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("大会系は scopeRefId で一致判定する")
        void 大会系_scopeRefIdで一致() {
            SharedFolderEntity parent = tournamentFolder();

            assertThatCode(() ->
                    guard.requireParentWithinScope(parent, FileScopeType.TOURNAMENT, TOURNAMENT_REF_ID))
                    .doesNotThrowAnyException();
        }

        // ── CMP-261226-2317 AC-16: 大会系の否定（green 固定） ──

        @Test
        @DisplayName("CMP-261226-2317 AC-16: 大会系で scopeRefId（大会 ID）が違う親は 404（FOLDER_NOT_FOUND）")
        void 大会系_scopeRefId違い_404() {
            SharedFolderEntity parent = tournamentFolder();

            assertThatThrownBy(() ->
                    guard.requireParentWithinScope(parent, FileScopeType.TOURNAMENT, TOURNAMENT_REF_ID + 1))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("CMP-261226-2317 AC-16: TOURNAMENT の親を TOURNAMENT_DIVISION の作成先（数値は同じ）に置くと 404")
        void 大会の親をディビジョンに_数値一致でも404() {
            SharedFolderEntity parent = tournamentFolder();

            assertThatThrownBy(() ->
                    guard.requireParentWithinScope(parent, FileScopeType.TOURNAMENT_DIVISION, TOURNAMENT_REF_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }

        @Test
        @DisplayName("CMP-261226-2317 AC-16: TOURNAMENT_DIVISION の親を TOURNAMENT の作成先（数値は同じ）に置くと 404")
        void ディビジョンの親を大会に_数値一致でも404() {
            SharedFolderEntity parent = SharedFolderEntity.builder()
                    .id(FOLDER_ID).scopeType(FileScopeType.TOURNAMENT_DIVISION).organizationId(ORG_ID)
                    .scopeRefId(TOURNAMENT_REF_ID).name("規約").createdBy(USER_ID).build();

            assertThatThrownBy(() ->
                    guard.requireParentWithinScope(parent, FileScopeType.TOURNAMENT, TOURNAMENT_REF_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FOLDER_NOT_FOUND));
        }
    }

    // ============================================================
    // CMP-261116-0726: 大会系のファイル ID 経路は FILE_SHARING_002 に寄せる
    // ============================================================

    @Nested
    @DisplayName("大会スコープのファイル ID 経路（存在オラクル是正）")
    class TournamentFileRoute {

        @Test
        @DisplayName("authorizeFileView: 大会フォルダはファイル ID 経路（checkFolderViewByFileId）で判定し、フォルダ ID 経路は使わない")
        void ファイル閲覧はファイルID経路() {
            SharedFolderEntity folder = tournamentFolder();
            SharedFileEntity file = fileIn(folder, null, false);

            guard.authorizeFileView(folder, file, USER_ID);

            verify(folderScopeAccessGuard).checkFolderViewByFileId(FILE_ID, USER_ID);
            verify(folderScopeAccessGuard, never()).checkFolderViewByFolderId(anyLong(), any());
        }

        @Test
        @DisplayName("authorizeFileView: ファイル ID 経路の不在応答（FILE_NOT_FOUND）がそのまま伝播する")
        void ファイル閲覧の不在応答が伝播() {
            SharedFolderEntity folder = tournamentFolder();
            SharedFileEntity file = fileIn(folder, null, false);
            willThrow(new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND))
                    .given(folderScopeAccessGuard).checkFolderViewByFileId(FILE_ID, USER_ID);

            assertThatThrownBy(() -> guard.authorizeFileView(folder, file, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(FileSharingErrorCode.FILE_NOT_FOUND));
        }

        @Test
        @DisplayName("authorizeDownload: 大会フォルダもファイル ID 経路で閲覧認可を通す")
        void ダウンロードもファイルID経路() {
            SharedFolderEntity folder = tournamentFolder();
            SharedFileEntity file = fileIn(folder, null, false);

            guard.authorizeDownload(folder, file, USER_ID);

            verify(folderScopeAccessGuard).checkFolderViewByFileId(FILE_ID, USER_ID);
        }

        @Test
        @DisplayName("authorizeTournamentFilePost: ファイル ID 経路の投稿認可（checkFolderPostByFileId）へ委譲し、フォルダ ID 経路は使わない")
        void 大会ファイル投稿認可はファイルID経路() {
            guard.authorizeTournamentFilePost(FILE_ID, USER_ID);

            verify(folderScopeAccessGuard).checkFolderPostByFileId(FILE_ID, USER_ID);
            verify(folderScopeAccessGuard, never()).checkFolderPostByFolderId(anyLong(), any());
        }
    }
}
