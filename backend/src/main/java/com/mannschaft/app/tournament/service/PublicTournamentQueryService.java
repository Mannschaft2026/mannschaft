package com.mannschaft.app.tournament.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.organization.service.OrganizationQueryService;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import com.mannschaft.app.team.service.TeamQueryService;
import com.mannschaft.app.tournament.dto.IndividualRankingResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicDivisionResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicFixtureResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicMatchdayResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicMatrixResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicParticipantResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicRankingResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicStandingResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicTeamRef;
import com.mannschaft.app.tournament.dto.publicview.PublicTournamentResponse;
import com.mannschaft.app.tournament.entity.TournamentFixtureEntity;
import com.mannschaft.app.tournament.entity.TournamentParticipantEntity;
import com.mannschaft.app.tournament.entity.TournamentStandingEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRepository;
import com.mannschaft.app.tournament.repository.TournamentMatchdayRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentStandingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 公開大会ページ・埋め込みウィジェットの読み取り口（CMP-261216-1827）。
 *
 * <p><b>公開・埋め込みの全 12 経路の入口</b>。どの経路も最初に {@link #verifyPublicAccess}（一覧は
 * {@link #requirePublicOrganization}）を通る。判定は 2 段:</p>
 * <ol>
 *   <li>組織: 公開組織ページ API と同じ条件（PUBLIC・ACTIVE・未アーカイブ・未削除。
 *       {@code OrganizationRepository#findPublicOrganizationBySlug} と同条件）。満たさなければ公開組織 API と同じ
 *       {@link PublicViewErrorCode#PUBLIC_001}（404）。</li>
 *   <li>大会: {@link TournamentService#verifyPublicAccess}（組織の束縛・visibility=PUBLIC かつ公開状態）。
 *       満たさなければ不在と同じ {@code TOUR_001}（404）。部門は {@link TournamentService#verifyDivisionInTournament}。</li>
 * </ol>
 *
 * <p><b>tx を持たない理由</b>: 組織（organization）・チーム（team）ドメインの Service を引くため。
 * 越境トランザクション（D-3）にしないよう、{@link ParticipantTeamNameEnricher} と同じく本クラスは非トランザクションで、
 * 各ドメインの読み取りはそれぞれの Service・Repository の短い読み取りに任せる。</p>
 *
 * <p><b>応答</b>: ログイン後画面と共有の DTO（{@code TournamentResponse}・{@code FixtureResponse} 等）は使わず、
 * 作成者 ID・version・スコア修正理由・user ID・チームの内部 ID を持たない公開専用 DTO
 * （{@code tournament.dto.publicview}）を返す。チームの表示名は {@link #resolveTeams} で一括解決し、
 * 解決できなければ null（{@code "Team {id}"} の代わり名を作らない）。</p>
 *
 * <p><b>SQL 数</b>: 参加チーム・試合は部門（ブラケットは大会）単位でまとめて引き、チーム名・公開 slug も ID 一括で
 * 解決する。行ごとの findById はしない（件数で SQL 数が変わらない）。</p>
 */
@Service
@RequiredArgsConstructor
public class PublicTournamentQueryService {

    private final TournamentService tournamentService;
    private final RankingsCalculationService rankingsCalculationService;
    private final OrganizationQueryService organizationQueryService;
    private final TeamOrgMembershipQueryService teamOrgMembershipQueryService;
    private final TeamQueryService teamQueryService;
    private final NameResolverService nameResolverService;
    private final TournamentDivisionRepository divisionRepository;
    private final TournamentParticipantRepository participantRepository;
    private final TournamentStandingRepository standingRepository;
    private final TournamentMatchdayRepository matchdayRepository;
    private final TournamentFixtureRepository fixtureRepository;

    // ===== 入口の判定 =====

    /**
     * 組織が公開組織ページと同じ条件で公開されていることを確かめる。満たさなければ {@code PUBLIC_001}（404）。
     */
    public void requirePublicOrganization(Long orgId) {
        if (!organizationQueryService.findPublicIds(Set.of(orgId)).contains(orgId)) {
            throw new BusinessException(PublicViewErrorCode.PUBLIC_001);
        }
    }

    /**
     * 公開経路の入口の判定（組織 → 大会）。公開・埋め込みの大会単位の全経路が最初に呼ぶ。
     */
    public void verifyPublicAccess(Long orgId, Long tournamentId) {
        requirePublicOrganization(orgId);
        tournamentService.verifyPublicAccess(orgId, tournamentId);
    }

    /** 組織 → 大会 → 部門（divId が tId 配下）の判定。 */
    private void verifyPublicDivision(Long orgId, Long tournamentId, Long divisionId) {
        verifyPublicAccess(orgId, tournamentId);
        tournamentService.verifyDivisionInTournament(tournamentId, divisionId);
    }

    // ===== 大会 =====

    /** 公開大会一覧。組織が公開でなければ 404（空ページにしない。公開組織 API と同じ）。 */
    public Page<PublicTournamentResponse> listPublicTournaments(Long orgId, Pageable pageable) {
        requirePublicOrganization(orgId);
        return tournamentService.listPublicTournaments(orgId, pageable);
    }

    /** 公開大会詳細。 */
    public PublicTournamentResponse getPublicTournament(Long orgId, Long tournamentId) {
        requirePublicOrganization(orgId);
        return tournamentService.getPublicTournament(orgId, tournamentId);
    }

    // ===== 部門・参加チーム・節（新設） =====

    /** 部門一覧（階層・表示順）。 */
    public List<PublicDivisionResponse> listDivisions(Long orgId, Long tournamentId) {
        verifyPublicAccess(orgId, tournamentId);
        return divisionRepository.findByTournamentIdOrderByLevelAscSortOrderAsc(tournamentId).stream()
                .map(d -> new PublicDivisionResponse(d.getId(), d.getName(), d.getLevel(), d.getSortOrder()))
                .toList();
    }

    /** 参加チーム一覧（シード順）。 */
    public List<PublicParticipantResponse> listParticipants(Long orgId, Long tournamentId, Long divisionId) {
        verifyPublicDivision(orgId, tournamentId, divisionId);
        List<TournamentParticipantEntity> participants = participantRepository.findByDivisionIdOrderBySeedAsc(divisionId);
        Map<Long, PublicTeamRef> teams = resolveTeams(orgId, participants);
        return participants.stream()
                .map(p -> {
                    PublicTeamRef team = teams.get(p.getId());
                    return new PublicParticipantResponse(p.getId(), team.displayName(), team.teamSlug(), p.getSeed(),
                            p.getStatus() != null ? p.getStatus().name() : null);
                })
                .toList();
    }

    /** 節ごとの結果（節番号順、節の中は試合番号順）。 */
    public List<PublicMatchdayResponse> listMatchdays(Long orgId, Long tournamentId, Long divisionId) {
        verifyPublicDivision(orgId, tournamentId, divisionId);
        var matchdays = matchdayRepository.findByDivisionIdOrderByMatchdayNumberAsc(divisionId);
        if (matchdays.isEmpty()) {
            return List.of();
        }
        Map<Long, List<TournamentFixtureEntity>> fixturesByMatchday = fixtureRepository.findByDivisionId(divisionId)
                .stream()
                .sorted(FIXTURE_ORDER)
                .collect(Collectors.groupingBy(TournamentFixtureEntity::getMatchdayId, LinkedHashMap::new,
                        Collectors.toList()));
        Map<Long, PublicTeamRef> teams = resolveTeams(orgId,
                participantRepository.findByDivisionIdOrderBySeedAsc(divisionId));
        return matchdays.stream()
                .map(md -> new PublicMatchdayResponse(md.getId(), md.getName(), md.getMatchdayNumber(),
                        md.getScheduledDate(), md.getStatus() != null ? md.getStatus().name() : null,
                        fixturesByMatchday.getOrDefault(md.getId(), List.of()).stream()
                                .map(f -> toFixture(f, teams)).toList()))
                .toList();
    }

    // ===== 順位表・マトリクス・ブラケット・ランキング（既存経路の公開 DTO 化） =====

    /** 順位表（順位順）。 */
    public List<PublicStandingResponse> getStandings(Long orgId, Long tournamentId, Long divisionId) {
        verifyPublicDivision(orgId, tournamentId, divisionId);
        List<TournamentStandingEntity> standings = standingRepository.findByDivisionIdOrderByRankAsc(divisionId);
        if (standings.isEmpty()) {
            return List.of();
        }
        // StandingsQueryService#getStandings の行ごと findById（N+1）を避け、部門の参加チームを 1 回で引く
        Map<Long, PublicTeamRef> teams = resolveTeams(orgId,
                participantRepository.findByDivisionIdOrderBySeedAsc(divisionId));
        return standings.stream()
                .map(s -> new PublicStandingResponse(teamOf(teams, s.getParticipantId()), s.getRank(),
                        s.getPlayed(), s.getWins(), s.getDraws(), s.getLosses(),
                        s.getScoreFor(), s.getScoreAgainst(), s.getScoreDifference(),
                        s.getPoints(), s.getBonusPoints(), s.getSetsWon(), s.getSetsLost(), s.getForm(),
                        s.getPromotionZone() != null ? s.getPromotionZone().name() : null,
                        toInstant(s.getLastCalculatedAt())))
                .toList();
    }

    /** 対戦マトリクス。 */
    public PublicMatrixResponse getMatrix(Long orgId, Long tournamentId, Long divisionId) {
        verifyPublicDivision(orgId, tournamentId, divisionId);
        List<TournamentParticipantEntity> participants = participantRepository.findByDivisionIdOrderBySeedAsc(divisionId);
        Map<Long, PublicTeamRef> teams = resolveTeams(orgId, participants);
        Map<String, PublicMatrixResponse.Cell> cells = new LinkedHashMap<>();
        for (TournamentFixtureEntity f : fixtureRepository.findByDivisionId(divisionId)) {
            if (f.getHomeParticipantId() != null && f.getAwayParticipantId() != null) {
                cells.put(f.getHomeParticipantId() + "_" + f.getAwayParticipantId(),
                        new PublicMatrixResponse.Cell(f.getId(), f.getHomeScore(), f.getAwayScore(),
                                f.getResult() != null ? f.getResult().name() : null));
            }
        }
        return new PublicMatrixResponse(participants.stream().map(p -> teams.get(p.getId())).toList(), cells);
    }

    /** ブラケット（大会の全試合を試合番号順）。BYE・未確定の枠は home / away が null。 */
    public List<PublicFixtureResponse> getBracket(Long orgId, Long tournamentId) {
        verifyPublicAccess(orgId, tournamentId);
        List<TournamentFixtureEntity> fixtures = fixtureRepository.findByTournamentId(tournamentId).stream()
                .sorted(FIXTURE_ORDER).toList();
        Set<Long> participantIds = new HashSet<>();
        for (TournamentFixtureEntity f : fixtures) {
            if (f.getHomeParticipantId() != null) {
                participantIds.add(f.getHomeParticipantId());
            }
            if (f.getAwayParticipantId() != null) {
                participantIds.add(f.getAwayParticipantId());
            }
        }
        Map<Long, PublicTeamRef> teams = participantIds.isEmpty() ? Map.of()
                : resolveTeams(orgId, participantRepository.findAllById(participantIds));
        return fixtures.stream().map(f -> toFixture(f, teams)).toList();
    }

    /**
     * 個人ランキング。選手名の解決は {@link RankingsCalculationService#getRankings} に任せ（F19.1 本人可視性）、
     * 応答から選手の user ID と大会 ID を外す。
     */
    public Page<PublicRankingResponse> getRankings(Long orgId, Long tournamentId, String statKey, Pageable pageable,
                                                   Long viewerUserId) {
        verifyPublicAccess(orgId, tournamentId);
        return rankingsCalculationService.getRankings(tournamentId, statKey, pageable, viewerUserId)
                .map(PublicTournamentQueryService::toRanking);
    }

    // ===== 写し =====

    /** 試合番号順（未設定は 0）、同じなら ID 順。既存のブラケットの並びと同じ。 */
    private static final Comparator<TournamentFixtureEntity> FIXTURE_ORDER = Comparator
            .comparingInt((TournamentFixtureEntity f) -> f.getMatchNumber() != null ? f.getMatchNumber() : 0)
            .thenComparing(TournamentFixtureEntity::getId);

    private static PublicFixtureResponse toFixture(TournamentFixtureEntity f, Map<Long, PublicTeamRef> teams) {
        return new PublicFixtureResponse(f.getId(), f.getMatchdayId(), f.getMatchNumber(),
                toInstant(f.getScheduledDatetime()),
                f.getVenue(),
                f.getHomeParticipantId() != null ? teamOf(teams, f.getHomeParticipantId()) : null,
                f.getAwayParticipantId() != null ? teamOf(teams, f.getAwayParticipantId()) : null,
                f.getWinnerParticipantId(), f.getHomeScore(), f.getAwayScore(),
                f.getHomePenaltyScore(), f.getAwayPenaltyScore(),
                f.getResult() != null ? f.getResult().name() : null, f.getLeg(),
                f.getStatus() != null ? f.getStatus().name() : null,
                f.getNextMatchId(), f.getNextMatchSlot() != null ? f.getNextMatchSlot().name() : null);
    }

    /** 参加 ID の枠。参加行が見つからない（削除等）ときは名前を出さない枠にする。 */
    private static PublicTeamRef teamOf(Map<Long, PublicTeamRef> teams, Long participantId) {
        PublicTeamRef team = teams.get(participantId);
        return team != null ? team : new PublicTeamRef(participantId, null, null);
    }

    private static PublicRankingResponse toRanking(IndividualRankingResponse r) {
        var context = r.getContext();
        var stat = r.getStat();
        return new PublicRankingResponse(r.getRank(),
                context != null ? context.participantId() : null,
                context != null ? context.displayName() : null,
                context != null ? context.anonymized() : null,
                context != null ? context.avatarUrl() : null,
                context != null ? context.matchesPlayed() : null,
                stat != null ? stat.statKey() : null,
                stat != null ? stat.rankingLabel() : null,
                stat != null ? stat.totalValueInt() : null,
                stat != null ? stat.totalValueDecimal() : null,
                stat != null ? stat.totalValueTime() : null,
                toInstant(r.getLastCalculatedAt()));
    }

    /**
     * サーバーの壁時計（JST）で保持している日時を瞬間へ写す（公開 DTO は日時方針どおり {@link Instant}）。
     * 直列化結果はログイン後画面の {@code LocalDateTime}（未認証は UTC へ変換して出力）と同じ瞬間になる。
     */
    private static Instant toInstant(LocalDateTime serverWallClock) {
        return serverWallClock == null ? null
                : serverWallClock.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant();
    }

    /**
     * 参加チームの表示名と公開 slug を一括で解決する（参加 ID → 枠）。
     *
     * <p>表示名: 参加登録の表示名（主催者が大会用に付けた名前）があればそれ、無ければ主催組織に ACTIVE 加盟中の
     * チームの名前（F08.7 参加チームの名前解決と同じ。{@link NameResolverService#resolveTeamNames}）。
     * どちらも無ければ null。slug: 主催組織に加盟中かつ公開チーム（PUBLIC・ACTIVE・未アーカイブ・未削除）のときだけ。
     * 主催組織に ACTIVE 加盟中の非公開チームは名前だけ出してリンク先を出さない（マスター裁定 D-3）。
     * アーカイブ済み・削除済み・非加盟のチームは名前も null（{@code ParticipantTeamNameEnricher} と同じ結果。殿裁定 2026-12-30）。
     * 閲覧者によって変えない（ログイン済みでも未認証と同じ）。</p>
     *
     * <p>SQL は件数によらず加盟判定・名前・公開判定・slug の各 1 回（参加 0 件なら発行しない）。</p>
     *
     * @param hostOrgId 主催組織（{@link #verifyPublicAccess} で大会の組織と一致を確かめた orgId）
     */
    private Map<Long, PublicTeamRef> resolveTeams(Long hostOrgId, Collection<TournamentParticipantEntity> participants) {
        Set<Long> teamIds = participants.stream().map(TournamentParticipantEntity::getTeamId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> memberTeamIds = Set.copyOf(teamOrgMembershipQueryService.findActiveTeamIdsIn(hostOrgId, teamIds));
        Map<Long, String> names = nameResolverService.resolveTeamNames(memberTeamIds);
        Map<Long, String> slugs = nameResolverService.resolveTeamSlugs(teamQueryService.findPublicIds(memberTeamIds));
        Map<Long, PublicTeamRef> result = new HashMap<>();
        for (TournamentParticipantEntity p : participants) {
            String displayName = p.getDisplayName() != null && !p.getDisplayName().isBlank()
                    ? p.getDisplayName() : names.get(p.getTeamId());
            result.put(p.getId(), new PublicTeamRef(p.getId(), displayName, slugs.get(p.getTeamId())));
        }
        return result;
    }
}
