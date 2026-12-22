package com.mannschaft.app.tournament.roster;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentFixtureEntity;
import com.mannschaft.app.tournament.entity.TournamentFixtureRosterEntity;
import com.mannschaft.app.tournament.entity.TournamentMatchdayEntity;
import com.mannschaft.app.tournament.entity.TournamentParticipantEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRosterRepository;
import com.mannschaft.app.tournament.repository.TournamentMatchdayRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.roster.dto.RosterCandidateResponse;
import com.mannschaft.app.tournament.roster.dto.SubmitRosterRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 試合メンバー表の「選手・役員 userId の検証」と「選手候補」を担う窓口（CMP-261201-2239・マスター裁定 2026-12-01）。
 *
 * <p>「その participant のチームの割当可能メンバー」という単一の述語（{@link #isAssignable}）を一か所に置き、
 * 提出の検証（{@link FixtureRosterService}）と候補 API（{@link #listCandidates}）の両方が同じ判定を使う。
 * 候補に出た人が提出で弾かれる食い違いを構造的に起こさないための集約である。</p>
 *
 * <p>前例 {@code ShiftSlotFacade} と同じく、本クラスは {@code @Transactional} を<b>付けない</b>（クラスにもメソッドにも）。
 * 検証・候補取得は読み取りだけで、{@link FixtureRosterService} の提出トランザクションの中から呼ばれたときは
 * その中で、候補 API から直接呼ばれたときは Repository ごとの読み取りで動く。D-3T（越境 Repository への推移的到達）
 * の入口を増やさないための配置でもある。</p>
 *
 * <p>設計書: docs/features/F08.7.1_tournament_extensions/05_match_roster.md §5.1</p>
 */
@Service
@RequiredArgsConstructor
public class FixtureRosterPlayerFacade {

    private static final String TEAM = "TEAM";

    private final TournamentFixtureRepository matchRepository;
    private final TournamentMatchdayRepository matchdayRepository;
    private final TournamentDivisionRepository divisionRepository;
    private final TournamentParticipantRepository participantRepository;
    private final TournamentFixtureRosterRepository rosterRepository;
    private final FixtureRosterStaffRepository staffRepository;
    private final AccessControlService accessControlService;
    /** 閲覧に親チーム上限を課す共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final UserStatusLookupService userStatusLookupService;

    // ========================================================================
    // 候補 API
    // ========================================================================

    /**
     * 提出者のチームが選手として登録できる候補（割当可能メンバー）を返す（rosters/me/candidates・代表者のみ）。
     *
     * <p>認可（対戦当事者 → 代表者）は提出と同じ順序・同じ判定。非対戦当事者は 403 TOUR_046、
     * 一般メンバーは 403 TOUR_047。</p>
     */
    public List<RosterCandidateResponse> listCandidates(Long tournamentId, Long matchId, Long userId) {
        TournamentFixtureEntity match = resolveMatchInTournamentOrThrow(tournamentId, matchId);
        TournamentParticipantEntity participant = resolveMyParticipant(match, userId);
        requireTeamRepresentative(userId, participant.getTeamId());

        Long teamId = participant.getTeamId();
        Set<Long> assignableIds = assignableSubset(accessControlService.listActiveMemberIds(teamId, TEAM), teamId);
        return displayNames(assignableIds).entrySet().stream()
                .map(e -> new RosterCandidateResponse(e.getKey(), e.getValue()))
                .sorted(Comparator.comparing(RosterCandidateResponse::displayName)
                        .thenComparing(RosterCandidateResponse::userId))
                .toList();
    }

    // ========================================================================
    // 割当可能メンバーの判定・提出内容の検証
    // ========================================================================

    /**
     * その participant のチームの「割当可能メンバー」か。検証と候補 API の両方がこの述語を使う。
     *
     * <p>前例 {@code ShiftSlotFacade#requireAssignableMembers} と同じ考え方: 正式メンバー以上
     * （{@code isRegularMemberOrAbove}。SUPPORTER のみ・退団・他チームは false）かつ利用可能なユーザー
     * （{@code isActive}。凍結・アーカイブ・死亡・論理削除・不存在は false）。
     * {@code listActiveRegularMemberIds} 単独では SUPPORTER 在籍の ADMIN 等と食い違うため使わない。</p>
     */
    boolean isAssignable(Long userId, Long teamId) {
        return userId != null && assignableSubset(List.of(userId), teamId).contains(userId);
    }

    /**
     * 候補のうち割当可能メンバーである者を一括で返す（述語の本体。クエリ数は候補数に依らず定数）。
     * 単数の {@link #isAssignable} も候補 API・提出の検証もこれを通るため、判定は一か所にしかない。
     */
    Set<Long> assignableSubset(Collection<Long> userIds, Long teamId) {
        Set<Long> candidates = new HashSet<>();
        for (Long id : userIds) {
            if (id != null && id > 0) {
                candidates.add(id);
            }
        }
        if (candidates.isEmpty()) {
            return candidates;
        }
        // 正式メンバー（role_kind=MEMBER）を一括で取得し、残りの在籍者（SUPPORTER 在籍）のうち ADMIN/DEPUTY_ADMIN だけを加える
        // （単数版 isRegularMemberOrAbove の「MEMBER 在籍 または 在籍 かつ ADMIN 以上」と同じ意味）
        Set<Long> result = new HashSet<>(accessControlService.listActiveRegularMemberIds(teamId, TEAM));
        result.retainAll(candidates);
        Set<Long> others = new HashSet<>(accessControlService.listActiveMemberIds(teamId, TEAM));
        others.retainAll(candidates);
        others.removeAll(result);
        // SUPPORTER 在籍のうち ADMIN/DEPUTY_ADMIN だけを加える。一括の権限ロール取得は D-3T の新規違反になるため単数の判定を使うが、
        // 対象は「正式メンバーでない在籍者（SUPPORTER）」だけで、正式メンバーの人数には比例しない
        for (Long id : others) {
            if (accessControlService.isAdminOrAbove(id, teamId, TEAM)) {
                result.add(id);
            }
        }
        result.retainAll(userStatusLookupService.filterActive(result));
        return result;
    }

    /**
     * 提出内容を検証する。順序: 提出内重複 400（TOUR_063）→ 在籍 422（TOUR_021）→ 相手チーム競合 409（TOUR_064）。
     *
     * <p>呼び出し側で認可・締切を通した後、旧行の DELETE より前にだけ呼ぶこと
     * （非代表に 422/409 を返さない・失敗時は何も変えない）。</p>
     *
     * <p>差分方式: 現在保存済みの行にいる userId（途中退団者など）は変更なしで再提出できる。新しく加わる userId だけを
     * 在籍検査する。ただし userId&lt;=0 と存在しないユーザーは常に拒否する。役員は userId なしを許可し、
     * 付けるなら同じ方針で検査する。</p>
     */
    void validateSubmission(TournamentFixtureEntity match, TournamentParticipantEntity participant,
                            SubmitRosterRequest request) {
        List<SubmitRosterRequest.PlayerEntry> players =
                request.getPlayers() == null ? List.of() : request.getPlayers();
        List<SubmitRosterRequest.StaffEntry> staff = request.getStaff() == null ? List.of() : request.getStaff();

        Set<Long> seen = new HashSet<>();
        for (SubmitRosterRequest.PlayerEntry p : players) {
            if (p.getUserId() != null && !seen.add(p.getUserId())) {
                throw new BusinessException(TournamentErrorCode.ROSTER_DUPLICATE_PLAYER);
            }
        }

        Long teamId = participant.getTeamId();
        Set<Long> savedPlayers = new HashSet<>();
        for (TournamentFixtureRosterEntity r : rosterRepository
                .findByMatchIdAndParticipantId(match.getId(), participant.getId())) {
            savedPlayers.add(r.getUserId());
        }
        Set<Long> savedStaff = new HashSet<>();
        for (FixtureRosterStaffEntity s : staffRepository
                .findByMatchIdAndParticipantIdOrderByCreatedAtAsc(match.getId(), participant.getId())) {
            if (s.getUserId() != null) {
                savedStaff.add(s.getUserId());
            }
        }
        // 判定は一括（件数に比例してクエリを出さない）。新規に加わる userId は割当可能メンバーか、保存済みの userId は存在するかだけを見る
        List<Long> newIds = new java.util.ArrayList<>();
        List<Long> savedIds = new java.util.ArrayList<>();
        for (SubmitRosterRequest.PlayerEntry p : players) {
            (savedPlayers.contains(p.getUserId()) ? savedIds : newIds).add(p.getUserId());
        }
        for (SubmitRosterRequest.StaffEntry st : staff) {
            if (st.getUserId() != null) { // 名前だけの外部の人は従来どおり許可
                (savedStaff.contains(st.getUserId()) ? savedIds : newIds).add(st.getUserId());
            }
        }
        Set<Long> assignable = assignableSubset(newIds, teamId);
        Set<Long> existing = savedIds.isEmpty() ? Set.of() : displayNames(savedIds).keySet();
        if (!assignable.containsAll(newIds) || !existing.containsAll(savedIds)) {
            throw new BusinessException(TournamentErrorCode.USER_NOT_TEAM_MEMBER);
        }

        Set<Long> takenByOpponent = opponentPlayerUserIds(match.getId(), participant.getId());
        for (SubmitRosterRequest.PlayerEntry p : players) {
            if (takenByOpponent.contains(p.getUserId())) {
                throw new BusinessException(TournamentErrorCode.ROSTER_PLAYER_ALREADY_REGISTERED);
            }
        }
    }

    /** 同じ試合で、自分以外の participant が提出済みの選手 userId（UNIQUE(match_id, user_id) の競合相手）。 */
    Set<Long> opponentPlayerUserIds(Long matchId, Long myParticipantId) {
        Set<Long> ids = new LinkedHashSet<>();
        for (TournamentFixtureRosterEntity r
                : rosterRepository.findByMatchIdOrderByParticipantIdAscJerseyNumberAsc(matchId)) {
            if (!r.getParticipantId().equals(myParticipantId)) {
                ids.add(r.getUserId());
            }
        }
        return ids;
    }

    /** 表示名を一括で引く。解決できない userId（不存在・論理削除・0 以下）は結果に含めない（呼び出し側で null 表示）。 */
    Map<Long, String> displayNames(Collection<Long> userIds) {
        return userStatusLookupService.findDisplayNames(userIds);
    }

    // ========================================================================
    // 解決・認可（FixtureRosterService と共有）
    // ========================================================================

    /**
     * IDOR 検証チェーン: matchId → matchday → division → tId 帰属を確認して match を返す。
     */
    TournamentFixtureEntity resolveMatchInTournamentOrThrow(Long tournamentId, Long matchId) {
        TournamentFixtureEntity match = matchRepository.findById(matchId)
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.MATCH_NOT_FOUND));
        TournamentMatchdayEntity matchday = matchdayRepository.findById(match.getMatchdayId())
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.MATCH_NOT_FOUND));
        TournamentDivisionEntity division = divisionRepository.findById(matchday.getDivisionId())
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.MATCH_NOT_FOUND));
        // 他大会の match を渡す IDOR を 404 で弾く
        if (!division.getTournamentId().equals(tournamentId)) {
            throw new BusinessException(TournamentErrorCode.MATCH_NOT_FOUND);
        }
        return match;
    }

    /**
     * 呼び出しユーザーの所属チームが当該試合の対戦当事者（home/away participant）のどちらかであることを解決する。
     * いずれの当事者チームにも所属しなければ 403（ROSTER_TEAM_NOT_IN_MATCH）。
     */
    TournamentParticipantEntity resolveMyParticipant(TournamentFixtureEntity match, Long userId) {
        if (userId == null) {
            throw new BusinessException(TournamentErrorCode.ROSTER_TEAM_NOT_IN_MATCH);
        }
        for (Long pid : new Long[]{match.getHomeParticipantId(), match.getAwayParticipantId()}) {
            if (pid == null) continue;
            TournamentParticipantEntity participant = participantRepository.findById(pid).orElse(null);
            if (participant != null
                    && scopeContentAccessGate.canAccessScopeContent(userId, participant.getTeamId(), TEAM)) {
                return participant;
            }
        }
        throw new BusinessException(TournamentErrorCode.ROSTER_TEAM_NOT_IN_MATCH);
    }

    void requireTeamRepresentative(Long userId, Long teamId) {
        if (userId == null || !accessControlService.isAdminOrAbove(userId, teamId, TEAM)) {
            throw new BusinessException(TournamentErrorCode.ROSTER_EDIT_FORBIDDEN);
        }
    }
}
