package com.mannschaft.app.tournament.service;

import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.tournament.TournamentMapper;
import com.mannschaft.app.tournament.dto.TeamTournamentHistoryResponse;
import com.mannschaft.app.tournament.dto.TeamTournamentStatsResponse;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.entity.TournamentParticipantEntity;
import com.mannschaft.app.tournament.entity.TournamentStandingEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.tournament.repository.TournamentStandingRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261126-2330 — チーム通算成績（getTeamStats）の参加大会数が、参加大会カード（getTeamHistory）と
 * 食い違う不具合の番人。順位表が未作成の参加（参加登録のみ・試合前）も大会数に数えること、
 * 両メソッドの対象解決が一括取得（N+1 なし）で共通であることを固定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("StandingsQueryService — チーム通算成績と参加大会カードのパリティ（CMP-261126-2330）")
class StandingsQueryServiceTeamStatsParityTest {

    private static final Long TEAM_ID = 50L;
    private static final Long VIEWER = 9L;

    @Mock private TournamentStandingRepository standingRepository;
    @Mock private TournamentParticipantRepository participantRepository;
    @Mock private TournamentDivisionRepository divisionRepository;
    @Mock private TournamentRepository tournamentRepository;
    @Mock private TournamentFixtureRepository matchRepository;
    @Mock private TournamentMapper mapper;
    @Mock private ContentVisibilityChecker contentVisibilityChecker;

    @InjectMocks
    private StandingsQueryService service;

    private MockedStatic<SecurityUtils> security;

    @BeforeEach
    void setUp() {
        security = mockStatic(SecurityUtils.class);
        security.when(SecurityUtils::getCurrentUserIdOrNull).thenReturn(VIEWER);
    }

    @AfterEach
    void tearDown() {
        security.close();
    }

    private TournamentParticipantEntity participant(Long id, Long divisionId) {
        TournamentParticipantEntity p = mock(TournamentParticipantEntity.class);
        lenient().when(p.getId()).thenReturn(id);
        lenient().when(p.getDivisionId()).thenReturn(divisionId);
        return p;
    }

    private TournamentDivisionEntity division(Long id, Long tournamentId) {
        TournamentDivisionEntity d = mock(TournamentDivisionEntity.class);
        lenient().when(d.getId()).thenReturn(id);
        lenient().when(d.getTournamentId()).thenReturn(tournamentId);
        lenient().when(d.getName()).thenReturn("Div " + id);
        return d;
    }

    private TournamentEntity tournament(Long id) {
        TournamentEntity t = mock(TournamentEntity.class);
        lenient().when(t.getId()).thenReturn(id);
        lenient().when(t.getName()).thenReturn("T " + id);
        lenient().when(t.getSeason()).thenReturn("2026");
        lenient().when(t.getOrganizationId()).thenReturn(1L);
        return t;
    }

    private TournamentStandingEntity standing(Long participantId, int rank, int played, int wins) {
        TournamentStandingEntity s = mock(TournamentStandingEntity.class);
        lenient().when(s.getParticipantId()).thenReturn(participantId);
        lenient().when(s.getRank()).thenReturn(rank);
        lenient().when(s.getPlayed()).thenReturn(played);
        lenient().when(s.getWins()).thenReturn(wins);
        lenient().when(s.getDraws()).thenReturn(0);
        lenient().when(s.getLosses()).thenReturn(played - wins);
        lenient().when(s.getPoints()).thenReturn(wins * 3);
        lenient().when(s.getScoreFor()).thenReturn(wins * 2);
        lenient().when(s.getScoreAgainst()).thenReturn(1);
        return s;
    }

    private void wire(List<TournamentParticipantEntity> participants,
                      List<TournamentDivisionEntity> divisions,
                      List<TournamentEntity> tournaments,
                      List<TournamentStandingEntity> standings,
                      Set<Long> visibleTournamentIds) {
        when(participantRepository.findAllByTeamId(TEAM_ID)).thenReturn(participants);
        when(divisionRepository.findAllById(any())).thenReturn(divisions);
        when(tournamentRepository.findAllById(any())).thenReturn(tournaments);
        when(standingRepository.findByParticipantIdIn(any())).thenReturn(standings);
        when(contentVisibilityChecker.filterAccessible(eq(ReferenceType.TOURNAMENT), any(), eq(VIEWER)))
                .thenAnswer(inv -> {
                    Collection<Long> ids = inv.getArgument(1);
                    return ids.stream().filter(visibleTournamentIds::contains).collect(Collectors.toSet());
                });
    }

    @Test
    @DisplayName("AC-1: 順位表の無い参加 2 大会でも大会数は 2、試合数 0、bestRank は null")
    void ac1_noStandings_stillCountsTournaments() {
        wire(List.of(participant(11L, 1L), participant(12L, 2L)),
                List.of(division(1L, 100L), division(2L, 200L)),
                List.of(tournament(100L), tournament(200L)),
                List.of(),
                Set.of(100L, 200L));

        TeamTournamentStatsResponse r = service.getTeamStats(TEAM_ID);

        assertThat(r.getTotalTournaments()).isEqualTo(2);
        assertThat(r.getTotalPlayed()).isEqualTo(0);
        assertThat(r.getBestRank()).isNull();
    }

    @Test
    @DisplayName("AC-2: 順位表ありと無しが混在 — 大会数は両方、試合数・勝敗は順位表分のみ")
    void ac2_mixed_countsBothButOnlyStandingRecords() {
        wire(List.of(participant(11L, 1L), participant(12L, 2L)),
                List.of(division(1L, 100L), division(2L, 200L)),
                List.of(tournament(100L), tournament(200L)),
                List.of(standing(11L, 2, 10, 6)),
                Set.of(100L, 200L));

        TeamTournamentStatsResponse r = service.getTeamStats(TEAM_ID);

        assertThat(r.getTotalTournaments()).isEqualTo(2);
        assertThat(r.getTotalPlayed()).isEqualTo(10);
        assertThat(r.getTotalWins()).isEqualTo(6);
        assertThat(r.getTotalLosses()).isEqualTo(4);
        assertThat(r.getBestRank()).isEqualTo(2);
    }

    @Test
    @DisplayName("AC-3: 不可視大会は大会数・成績の両方から除外される")
    void ac3_hiddenTournament_excludedFromCountAndRecord() {
        wire(List.of(participant(11L, 1L), participant(12L, 2L)),
                List.of(division(1L, 100L), division(2L, 200L)),
                List.of(tournament(100L), tournament(200L)),
                List.of(standing(11L, 1, 10, 6), standing(12L, 1, 8, 8)),
                Set.of(100L));

        TeamTournamentStatsResponse r = service.getTeamStats(TEAM_ID);

        assertThat(r.getTotalTournaments()).isEqualTo(1);
        assertThat(r.getTotalPlayed()).isEqualTo(10);
    }

    @Test
    @DisplayName("AC-4: 同じ大会の 2 ディビジョンに参加しても大会数は 1")
    void ac4_sameTournamentTwoDivisions_countsOnce() {
        wire(List.of(participant(11L, 1L), participant(12L, 2L)),
                List.of(division(1L, 100L), division(2L, 100L)),
                List.of(tournament(100L)),
                List.of(),
                Set.of(100L));

        assertThat(service.getTeamStats(TEAM_ID).getTotalTournaments()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-5: 参加 0 件は全 0・bestRank null で、一括取得も可視性判定も呼ばない")
    void ac5_noParticipants_zeroAndNoBulkCalls() {
        when(participantRepository.findAllByTeamId(TEAM_ID)).thenReturn(List.of());

        TeamTournamentStatsResponse r = service.getTeamStats(TEAM_ID);

        assertThat(r.getTotalTournaments()).isEqualTo(0);
        assertThat(r.getTotalPlayed()).isEqualTo(0);
        assertThat(r.getBestRank()).isNull();
        verifyNoInteractions(divisionRepository, tournamentRepository, standingRepository,
                contentVisibilityChecker);
    }

    @Test
    @DisplayName("AC-6: 参加 3 件でも division/tournament/standing の取得と可視性判定は各 1 回（個別取得なし）")
    void ac6_bulkFetchOncePerKind() {
        wire(List.of(participant(11L, 1L), participant(12L, 2L), participant(13L, 3L)),
                List.of(division(1L, 100L), division(2L, 200L), division(3L, 300L)),
                List.of(tournament(100L), tournament(200L), tournament(300L)),
                List.of(standing(11L, 1, 1, 1)),
                Set.of(100L, 200L, 300L));

        service.getTeamStats(TEAM_ID);
        verifyBulkOnce();
    }

    @Test
    @DisplayName("AC-6: getTeamHistory も同様に一括取得（各 1 回）")
    void ac6_historyBulkFetchOncePerKind() {
        wire(List.of(participant(11L, 1L), participant(12L, 2L), participant(13L, 3L)),
                List.of(division(1L, 100L), division(2L, 200L), division(3L, 300L)),
                List.of(tournament(100L), tournament(200L), tournament(300L)),
                List.of(standing(11L, 1, 1, 1)),
                Set.of(100L, 200L, 300L));

        service.getTeamHistory(TEAM_ID);
        verifyBulkOnce();
    }

    private void verifyBulkOnce() {
        verify(divisionRepository, times(1)).findAllById(any());
        verify(tournamentRepository, times(1)).findAllById(any());
        verify(standingRepository, times(1)).findByParticipantIdIn(any());
        verify(contentVisibilityChecker, times(1))
                .filterAccessible(eq(ReferenceType.TOURNAMENT), any(), any());
        verify(divisionRepository, never()).findById(any());
        verify(tournamentRepository, never()).findById(any());
        verify(standingRepository, never()).findByDivisionIdAndParticipantId(any(), any());
        verify(contentVisibilityChecker, never()).canView(any(), any(), any());
    }

    @Test
    @DisplayName("AC-7: getTeamStats の大会数 == getTeamHistory の distinct tournamentId 数")
    void ac7_statsCountEqualsHistoryDistinctTournaments() {
        wire(List.of(participant(11L, 1L), participant(12L, 2L), participant(13L, 3L), participant(14L, 4L)),
                List.of(division(1L, 100L), division(2L, 100L), division(3L, 200L), division(4L, 300L)),
                List.of(tournament(100L), tournament(200L), tournament(300L)),
                List.of(standing(11L, 1, 5, 3)),
                Set.of(100L, 200L));

        TeamTournamentStatsResponse stats = service.getTeamStats(TEAM_ID);
        TeamTournamentHistoryResponse history = service.getTeamHistory(TEAM_ID);

        Set<Long> distinct = new HashSet<>();
        history.getHistory().forEach(e -> distinct.add(e.getIdentifiers().tournamentId()));
        assertThat(stats.getTotalTournaments()).isEqualTo(distinct.size()).isEqualTo(2);
    }
}
