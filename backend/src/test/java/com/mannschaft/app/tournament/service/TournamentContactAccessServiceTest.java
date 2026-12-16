package com.mannschaft.app.tournament.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.tournament.ContactSpaceKind;
import com.mannschaft.app.tournament.ContactSpaceScopeType;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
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
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link TournamentContactAccessService} の単体テスト（F08.7.1 連絡機能 §4 認可）。
 *
 * <p>write（{@code checkPost}）・公開トグル（{@code checkVisibilityManage}）の各分岐と、
 * read（{@code checkView}）が {@link TournamentContactSpaceAccessGate} へ委譲されることを検証する。
 * 閲覧判定そのものの分岐は {@code TournamentContactSpaceAccessGateTest} が担う（CMP-261116-0726）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TournamentContactAccessService 単体テスト")
class TournamentContactAccessServiceTest {

    @Mock
    private TournamentRepository tournamentRepository;
    @Mock
    private TournamentDivisionRepository divisionRepository;
    @Mock
    private TournamentParticipantRepository participantRepository;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private TournamentContactSpaceAccessGate accessGate;

    @InjectMocks
    private TournamentContactAccessService service;

    private static final Long TOURNAMENT_ID = 100L;
    private static final Long DIVISION_ID = 200L;
    private static final Long ORG_ID = 5L;
    private static final Long USER_ID = 10L;

    private TournamentEntity tournament() {
        return TournamentEntity.builder()
                .organizationId(ORG_ID)
                .name("テスト大会")
                .createdBy(1L)
                .build();
    }

    // ====================================================================
    // checkView（閲覧・要件② → TournamentContactSpaceAccessGate へ委譲）
    // ====================================================================

    @Nested
    @DisplayName("checkView（ゲートへの委譲・CMP-261116-0726）")
    class CheckView {

        @Test
        @DisplayName("閲覧判定は不在コード TOUR_029 を指定してゲートの requireView に委譲する")
        void delegatesToGateWithNotFoundCode() {
            service.checkView(ContactSpaceScopeType.TOURNAMENT_DIVISION, DIVISION_ID, ContactSpaceKind.CHAT, USER_ID);

            verify(accessGate).requireView(ContactSpaceScopeType.TOURNAMENT_DIVISION, DIVISION_ID,
                    ContactSpaceKind.CHAT, USER_ID, TournamentErrorCode.CONTACT_SPACE_NOT_FOUND);
            verifyNoInteractions(tournamentRepository, divisionRepository, participantRepository,
                    accessControlService);
        }

        @Test
        @DisplayName("閲覧権なしはゲートの不在応答（404 TOUR_029）がそのまま伝播し、旧 TOUR_030 は出ない")
        void deniedPropagatesNotFound() {
            willThrow(new BusinessException(TournamentErrorCode.CONTACT_SPACE_NOT_FOUND))
                    .given(accessGate).requireView(ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID,
                            ContactSpaceKind.BULLETIN, null, TournamentErrorCode.CONTACT_SPACE_NOT_FOUND);

            assertThatThrownBy(() -> service.checkView(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, ContactSpaceKind.BULLETIN, null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TournamentErrorCode.CONTACT_SPACE_NOT_FOUND));
        }
    }

    // ====================================================================
    // checkPost（投稿・要件③）
    // ====================================================================

    @Nested
    @DisplayName("checkPost（TOURNAMENT スコープ）")
    class CheckPostTournament {

        @Test
        @DisplayName("参加チームの代表（ADMIN/DEPUTY_ADMIN）_投稿可")
        void teamAdmin_ok() {
            given(participantRepository.existsTeamAdminOfAnyParticipantTeam(TOURNAMENT_ID, USER_ID))
                    .willReturn(true);

            assertThatCode(() -> service.checkPost(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("主催組織ADMIN_投稿可")
        void orgAdmin_ok() {
            given(participantRepository.existsTeamAdminOfAnyParticipantTeam(TOURNAMENT_ID, USER_ID))
                    .willReturn(false);
            given(tournamentRepository.findById(TOURNAMENT_ID)).willReturn(Optional.of(tournament()));
            given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);

            assertThatCode(() -> service.checkPost(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("一般メンバー（代表でない）_403（権限昇格防止）")
        void plainMember_403() {
            given(participantRepository.existsTeamAdminOfAnyParticipantTeam(TOURNAMENT_ID, USER_ID))
                    .willReturn(false);
            given(tournamentRepository.findById(TOURNAMENT_ID)).willReturn(Optional.of(tournament()));
            given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);

            assertThatThrownBy(() -> service.checkPost(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TournamentErrorCode.CONTACT_SPACE_POST_FORBIDDEN));
        }

        @Test
        @DisplayName("Z-C1: SYSTEM_ADMIN は投稿不可_403 TOUR_031（運営アカウントの素通しは除去）")
        void systemAdmin_403() {
            // 戦役 Z-C1: 旧テスト（SYSTEM_ADMIN_投稿可）は isSystemAdmin=true で投稿可としていた。
            // 運営アカウントは参加チームの代表でも主催組織 ADMIN でもないので 403 になる。
            given(participantRepository.existsTeamAdminOfAnyParticipantTeam(TOURNAMENT_ID, USER_ID))
                    .willReturn(false);
            given(tournamentRepository.findById(TOURNAMENT_ID)).willReturn(Optional.of(tournament()));
            given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);

            assertThatThrownBy(() -> service.checkPost(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TournamentErrorCode.CONTACT_SPACE_POST_FORBIDDEN));
            org.mockito.Mockito.verify(accessControlService, org.mockito.Mockito.never())
                    .isSystemAdmin(org.mockito.ArgumentMatchers.anyLong());
        }
    }

    @Nested
    @DisplayName("checkPost（TOURNAMENT_DIVISION スコープ）")
    class CheckPostDivision {

        @Test
        @DisplayName("ディビジョン参加チームの代表_投稿可")
        void divisionTeamAdmin_ok() {
            given(participantRepository.existsTeamAdminOfDivisionParticipantTeam(DIVISION_ID, USER_ID))
                    .willReturn(true);

            assertThatCode(() -> service.checkPost(
                    ContactSpaceScopeType.TOURNAMENT_DIVISION, DIVISION_ID, USER_ID))
                    .doesNotThrowAnyException();
        }
    }

    // ====================================================================
    // checkVisibilityManage（公開トグル・§5: 主催組織 ADMIN 限定。Z-C1 で SYSTEM_ADMIN の素通しを除去）
    // ====================================================================

    @Nested
    @DisplayName("checkVisibilityManage（公開トグル認可）")
    class CheckVisibilityManage {

        @Test
        @DisplayName("主催組織ADMIN_許可")
        void orgAdmin_ok() {
            given(tournamentRepository.findById(TOURNAMENT_ID)).willReturn(Optional.of(tournament()));
            given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);

            assertThatCode(() -> service.checkVisibilityManage(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("チーム代表でも公開設定は不可_403")
        void teamAdmin_403() {
            given(tournamentRepository.findById(TOURNAMENT_ID)).willReturn(Optional.of(tournament()));
            given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);

            assertThatThrownBy(() -> service.checkVisibilityManage(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TournamentErrorCode.CONTACT_SPACE_VISIBILITY_FORBIDDEN));
        }

        @Test
        @DisplayName("Z-C1: SYSTEM_ADMIN は公開設定を変更できない_403 TOUR_032（組織解決を経て主催組織 ADMIN だけ許可）")
        void systemAdmin_403() {
            // 戦役 Z-C1: 旧テスト（SYSTEM_ADMIN_許可）は組織解決を経ず即許可としていた。運営によるテナントの
            // 公開設定の書換は廃止（マスター決定 2026-11-26）。組織解決（findById）を経て isAdmin=false → 403。
            given(tournamentRepository.findById(TOURNAMENT_ID)).willReturn(Optional.of(tournament()));
            given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);

            assertThatThrownBy(() -> service.checkVisibilityManage(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TournamentErrorCode.CONTACT_SPACE_VISIBILITY_FORBIDDEN));
            org.mockito.Mockito.verify(accessControlService, org.mockito.Mockito.never())
                    .isSystemAdmin(org.mockito.ArgumentMatchers.anyLong());
        }

        @Test
        @DisplayName("大会が存在しない_404（IDOR）")
        void tournamentMissing_404() {
            given(tournamentRepository.findById(TOURNAMENT_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.checkVisibilityManage(
                    ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TournamentErrorCode.CONTACT_SPACE_NOT_FOUND));
        }
    }
}
