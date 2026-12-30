package com.mannschaft.app.tournament.service;

import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.tournament.TournamentMapper;
import com.mannschaft.app.tournament.dto.MatrixResponse;
import com.mannschaft.app.tournament.dto.StandingResponse;
import com.mannschaft.app.tournament.dto.TeamTournamentHistoryResponse;
import com.mannschaft.app.tournament.dto.TeamTournamentStatsResponse;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.entity.TournamentFixtureEntity;
import com.mannschaft.app.tournament.entity.TournamentParticipantEntity;
import com.mannschaft.app.tournament.entity.TournamentStandingEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.tournament.repository.TournamentStandingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 順位表・対戦マトリクス・チーム成績の参照サービス。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class StandingsQueryService {

    private final TournamentStandingRepository standingRepository;
    private final TournamentParticipantRepository participantRepository;
    private final TournamentDivisionRepository divisionRepository;
    private final TournamentRepository tournamentRepository;
    private final TournamentFixtureRepository matchRepository;
    private final TournamentMapper mapper;
    private final ContentVisibilityChecker contentVisibilityChecker;

    /**
     * 順位表を取得する。
     *
     * <p>CMP-261216-1827: 参加チームは部門単位で 1 回だけ引く（旧実装は順位の行ごとに findById しており、
     * 参加チーム数に比例して SQL が増えていた）。表示名の規則は従来どおり。</p>
     */
    public List<StandingResponse> getStandings(Long divisionId) {
        List<TournamentStandingEntity> standings = standingRepository.findByDivisionIdOrderByRankAsc(divisionId);
        if (standings.isEmpty()) {
            return List.of();
        }
        Map<Long, TournamentParticipantEntity> participants = new HashMap<>();
        for (TournamentParticipantEntity p : participantRepository.findByDivisionIdOrderBySeedAsc(divisionId)) {
            participants.put(p.getId(), p);
        }
        return standings.stream().map(s -> {
            TournamentParticipantEntity participant = participants.get(s.getParticipantId());
            Long teamId = participant != null ? participant.getTeamId() : null;
            String teamName = participant != null && participant.getDisplayName() != null
                    ? participant.getDisplayName() : "Team " + teamId;
            return mapper.toStandingResponse(s, teamId, teamName);
        }).toList();
    }

    /**
     * 対戦マトリクスを取得する。
     */
    public MatrixResponse getMatrix(Long divisionId) {
        List<TournamentParticipantEntity> participants =
                participantRepository.findByDivisionIdOrderBySeedAsc(divisionId);
        List<TournamentFixtureEntity> matches = matchRepository.findByDivisionId(divisionId);

        List<MatrixResponse.ParticipantSummary> summaries = participants.stream()
                .map(p -> new MatrixResponse.ParticipantSummary(
                        p.getId(), p.getTeamId(),
                        p.getDisplayName() != null ? p.getDisplayName() : "Team " + p.getTeamId()))
                .toList();

        Map<String, MatrixResponse.MatrixCell> cells = new HashMap<>();
        for (TournamentFixtureEntity match : matches) {
            if (match.getHomeParticipantId() != null && match.getAwayParticipantId() != null) {
                String key = match.getHomeParticipantId() + "_" + match.getAwayParticipantId();
                cells.put(key, new MatrixResponse.MatrixCell(
                        match.getId(), match.getHomeScore(), match.getAwayScore(),
                        match.getResult().name()));
            }
        }

        return new MatrixResponse(summaries, cells);
    }

    /**
     * チームの大会参加履歴を取得する。
     * <p>
     * 対象の解決は {@link #resolveVisibleParticipations(Long)} に集約しており、{@link #getTeamStats} と
     * 同じ集合（division・tournament が存在し、閲覧者が可視な参加）を返す。順位表が未作成の参加も
     * 0 埋めでエントリに含める。
     * <p>
     * F08.7 順位UI Wave0 検分フォロー（B-2b）: 閲覧者が閲覧できない大会の成績は除外する
     * （非公開大会の順位・成績がチーム履歴経由で漏れるのを防ぐ）。
     */
    public TeamTournamentHistoryResponse getTeamHistory(Long teamId) {
        List<TeamParticipation> participations = resolveVisibleParticipations(teamId);

        List<TeamTournamentHistoryResponse.TournamentHistoryEntry> entries = new ArrayList<>();
        for (TeamParticipation tp : participations) {
            var p = tp.participant();
            var division = tp.division();
            var tournament = tp.tournament();
            var standingOpt = tp.standing();

            Integer finalRank = standingOpt.map(TournamentStandingEntity::getRank).orElse(null);
            int played = standingOpt.map(TournamentStandingEntity::getPlayed).orElse(0);
            int wins   = standingOpt.map(TournamentStandingEntity::getWins).orElse(0);
            int draws  = standingOpt.map(TournamentStandingEntity::getDraws).orElse(0);
            int losses = standingOpt.map(TournamentStandingEntity::getLosses).orElse(0);
            int points = standingOpt.map(TournamentStandingEntity::getPoints).orElse(0);

            entries.add(TeamTournamentHistoryResponse.TournamentHistoryEntry.builder()
                    .organizationId(tournament.getOrganizationId())
                    .meta(new TeamTournamentHistoryResponse.TournamentHistoryEntry.TournamentHistoryEntryMeta(
                            tournament.getName(), tournament.getSeason(),
                            division.getName(), finalRank))
                    .identifiers(new TeamTournamentHistoryResponse.TournamentHistoryEntry.TournamentHistoryEntryIdentifiers(
                            tournament.getId(), division.getId(), p.getId()))
                    .record(new TeamTournamentHistoryResponse.TournamentHistoryEntry.TournamentHistoryEntryRecord(
                            played, wins, draws, losses, points))
                    .build());
        }
        return TeamTournamentHistoryResponse.builder()
                .teamId(teamId)
                .history(entries)
                .build();
    }

    /**
     * チームの通算成績を取得する。
     * <p>
     * 参加大会数は {@link #getTeamHistory} が返すエントリの distinct tournamentId 数と常に一致する
     * （対象解決を {@link #resolveVisibleParticipations(Long)} で共有）。順位表が未作成の参加（参加登録のみ・
     * 試合前）も大会数には数え、試合数・勝敗等は順位表のある参加分だけ加算する。最高順位は順位表の rank のみから求める。
     * <p>
     * F08.7 順位UI Wave0 検分フォロー（B-2b）: 閲覧者が閲覧できない大会は大会数・成績の双方から除外する。
     */
    public TeamTournamentStatsResponse getTeamStats(Long teamId) {
        List<TeamParticipation> participations = resolveVisibleParticipations(teamId);

        int totalMatches = 0;
        int wins = 0, draws = 0, losses = 0;
        int goalsFor = 0, goalsAgainst = 0;
        Integer bestRank = null; // 最高順位（数値が小さいほど上位）

        // 大会数はユニークな tournamentId で数える
        Set<Long> tournamentIds = new HashSet<>();

        for (TeamParticipation tp : participations) {
            tournamentIds.add(tp.tournament().getId());

            if (tp.standing().isEmpty()) continue;
            var s = tp.standing().get();
            totalMatches += s.getPlayed();
            wins         += s.getWins();
            draws        += s.getDraws();
            losses       += s.getLosses();
            goalsFor     += s.getScoreFor();
            goalsAgainst += s.getScoreAgainst();
            if (s.getRank() != null && (bestRank == null || s.getRank() < bestRank)) {
                bestRank = s.getRank();
            }
        }

        return new TeamTournamentStatsResponse(
                teamId, tournamentIds.size(), totalMatches,
                wins, draws, losses, goalsFor, goalsAgainst, bestRank);
    }

    /**
     * チームの参加のうち、division・tournament が存在し閲覧者が可視なものを、順位表（任意）と共に一括で解決する。
     * 履歴・通算成績の双方がこの結果だけを使うことで、両者のパリティを構造で保証する。
     * <p>
     * division / tournament / standing は一括取得し、可視性は
     * {@link ContentVisibilityChecker#filterAccessible} で一括判定する（ループ内 Repository 呼び出しなし。
     * 未対応型は filterAccessible 側が fail-closed で空を返す）。参加が 0 件なら追加のクエリは打たない。
     */
    private List<TeamParticipation> resolveVisibleParticipations(Long teamId) {
        List<TournamentParticipantEntity> participants = participantRepository.findAllByTeamId(teamId);
        if (participants.isEmpty()) {
            return List.of();
        }
        final Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();

        Set<Long> divisionIds = new HashSet<>();
        Set<Long> participantIds = new HashSet<>();
        for (TournamentParticipantEntity p : participants) {
            divisionIds.add(p.getDivisionId());
            participantIds.add(p.getId());
        }

        Map<Long, TournamentDivisionEntity> divisions = new HashMap<>();
        for (TournamentDivisionEntity d : divisionRepository.findAllById(divisionIds)) {
            divisions.put(d.getId(), d);
        }
        Set<Long> tournamentIdSet = new HashSet<>();
        for (TournamentDivisionEntity d : divisions.values()) {
            tournamentIdSet.add(d.getTournamentId());
        }
        if (tournamentIdSet.isEmpty()) {
            return List.of();
        }
        Map<Long, TournamentEntity> tournaments = new HashMap<>();
        for (TournamentEntity t : tournamentRepository.findAllById(tournamentIdSet)) {
            tournaments.put(t.getId(), t);
        }
        // 閲覧者が見られない大会の成績は除外（漏洩防止）。canView と同じ Resolver を一括で通す
        Set<Long> visibleTournamentIds = contentVisibilityChecker.filterAccessible(
                ReferenceType.TOURNAMENT, tournaments.keySet(), viewerUserId);

        Map<Long, TournamentStandingEntity> standings = new HashMap<>();
        for (TournamentStandingEntity s : standingRepository.findByParticipantIdIn(participantIds)) {
            standings.put(s.getParticipantId(), s);
        }

        List<TeamParticipation> result = new ArrayList<>();
        for (TournamentParticipantEntity p : participants) {
            TournamentDivisionEntity division = divisions.get(p.getDivisionId());
            if (division == null) continue;
            TournamentEntity tournament = tournaments.get(division.getTournamentId());
            if (tournament == null || !visibleTournamentIds.contains(tournament.getId())) continue;
            result.add(new TeamParticipation(p, division, tournament,
                    Optional.ofNullable(standings.get(p.getId()))));
        }
        return result;
    }

    /** 可視な参加 1 件分の解決結果（順位表は未作成なら empty）。 */
    private record TeamParticipation(
            TournamentParticipantEntity participant,
            TournamentDivisionEntity division,
            TournamentEntity tournament,
            Optional<TournamentStandingEntity> standing) {
    }
}
