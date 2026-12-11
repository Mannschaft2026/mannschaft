package com.mannschaft.app.tournament.roster;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.team.service.TeamUniformSetLookupService;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.entity.TournamentFixtureEntity;
import com.mannschaft.app.tournament.entity.TournamentFixtureRosterEntity;
import com.mannschaft.app.tournament.entity.TournamentMatchdayEntity;
import com.mannschaft.app.tournament.entity.TournamentParticipantEntity;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateEntity;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateMemberEntity;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateMemberRepository;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRosterRepository;
import com.mannschaft.app.tournament.repository.TournamentMatchdayRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.tournament.roster.dto.ApplyRosterTemplateRequest;
import com.mannschaft.app.tournament.roster.dto.FixtureRosterResponse;
import com.mannschaft.app.tournament.roster.dto.OrganizerRosterView;
import com.mannschaft.app.tournament.roster.dto.RosterPlayerResponse;
import com.mannschaft.app.tournament.roster.dto.RosterStaffResponse;
import com.mannschaft.app.tournament.roster.dto.SubmitRosterRequest;
import com.mannschaft.app.tournament.roster.dto.UpdateFixtureRosterDeadlineRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 試合メンバー表サービス（F08.7.1/05）。
 *
 * <p>自チーム（チーム代表 ADMIN/DEPUTY）によるメンバー表の作成・提出（エントリーテンプレ流用）と、
 * 主催組織 ADMIN による締切設定・全チーム閲覧を担う。既存 {@code tournament_match_rosters}
 * （管理者向け一括 CRUD は {@code FixtureService}）を活用し、本サービスは自チーム提出フロー・
 * テンプレ適用・締切ロック・項目拡充（協会登録番号・ユニフォーム・ベンチ役員）を担当する。</p>
 *
 * <h2>認可（設計書 §5）</h2>
 * <ul>
 *   <li>自チーム roster の取得（rosters/me GET）: 当該チーム MEMBER 以上（対戦当事者チームのみ）。</li>
 *   <li>自チーム roster の提出/テンプレ適用（PUT / apply-template）: 当該チームの ADMIN/DEPUTY のみ。</li>
 *   <li>全チーム roster 閲覧（rosters GET）/ 締切設定（PATCH）: 主催組織 ADMIN / SYSTEM_ADMIN。</li>
 * </ul>
 *
 * <p>締切後ロック（{@code roster_deadline} 超過）の提出/適用は 409。存在しない match / 大会は 404（IDOR 統一）。
 * 提出は監査ログ（{@link AuditEventType#TOURNAMENT_ROSTER_SUBMITTED}）に残す。</p>
 *
 * <h2>選手・役員 userId の検証（CMP-261201-2239・マスター裁定 2026-12-01）</h2>
 * <ul>
 *   <li>選手にできるのは、その participant のチームの「正式メンバー」（ADMIN/DEPUTY_ADMIN/MEMBER。SUPPORTER 不可）で、
 *       かつ利用可能なユーザー（凍結・アーカイブ・死亡・論理削除は不可）に限る（{@link FixtureRosterPlayerFacade#isAssignable}）。</li>
 *   <li>役員は userId なし（外部の人）を許可し、付けるならその在籍正式メンバーに限る。</li>
 *   <li>保存済みの行にいる userId（途中退団者など）は変更なしの再提出を許す（差分方式）。新しく加わる userId だけを検査する。
 *       userId&lt;=0 と存在しないユーザーは常に拒否する。</li>
 *   <li>UNIQUE(match_id, user_id) は両チームをまたぐため、相手チームが同試合に提出済みの選手は 409 TOUR_064。</li>
 * </ul>
 *
 * <p>設計書: docs/features/F08.7.1_tournament_extensions/05_match_roster.md</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class FixtureRosterService {

    private final TournamentRepository tournamentRepository;
    private final TournamentFixtureRepository matchRepository;
    private final TournamentMatchdayRepository matchdayRepository;
    private final TournamentParticipantRepository participantRepository;
    private final TournamentFixtureRosterRepository rosterRepository;
    private final FixtureRosterStaffRepository staffRepository;
    private final TournamentEntryTemplateRepository templateRepository;
    private final TournamentEntryTemplateMemberRepository templateMemberRepository;
    private final TournamentEntryTemplateStaffRepository templateStaffRepository;
    private final TeamUniformSetLookupService uniformSetLookupService;
    private final AccessControlService accessControlService;
    /** 閲覧に親チーム上限を課す共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    /** 選手・役員 userId の検証・認可解決・表示名（非 @Transactional の窓口。D-3T の入口を増やさない） */
    private final FixtureRosterPlayerFacade playerFacade;
    private final AuditLogService auditLogService;

    /** 同一試合・同一選手の一意制約名（V8.046）。競合保険で他の制約違反と区別するのに使う。 */
    private static final String UQ_MATCH_USER = "uq_tmr_match_user";

    // ========================================================================
    // 自チーム分の取得・提出・テンプレ適用
    // ========================================================================

    /**
     * 自チーム分の現在のメンバー表を取得する（rosters/me GET・当該チーム MEMBER 以上）。
     */
    public FixtureRosterResponse getMyRoster(Long tournamentId, Long matchId, Long userId) {
        TournamentFixtureEntity match = resolveMatchInTournamentOrThrow(tournamentId, matchId);
        TournamentParticipantEntity participant = resolveMyParticipant(match, userId);
        requireTeamMember(userId, participant.getTeamId());
        return buildResponse(match, participant);
    }

    /**
     * 自チーム分メンバー表を提出する（UPSERT＝全置換・当該チーム ADMIN/DEPUTY のみ・締切後 409）。
     */
    @Transactional
    public FixtureRosterResponse submitMyRoster(Long tournamentId, Long matchId, Long userId,
                                              SubmitRosterRequest request) {
        TournamentFixtureEntity match = resolveMatchInTournamentOrThrow(tournamentId, matchId);
        TournamentParticipantEntity participant = resolveMyParticipant(match, userId);
        requireTeamRepresentative(userId, participant.getTeamId());
        requireNotPastDeadline(match);

        // 検査はすべて delete より前に行い、失敗時は何も変えない（認可 → 締切 → 重複 → 在籍 → 相手チーム競合）
        playerFacade.validateSubmission(match, participant, request);

        replacePlayers(match.getId(), participant, request, userId);
        replaceStaff(match.getId(), participant.getId(), request);

        recordSubmissionAudit(match, participant, userId);
        return buildResponse(match, participant);
    }

    /**
     * エントリーテンプレを自チーム分メンバー表へ適用する（テンプレ → roster 複製・ADMIN/DEPUTY のみ・締切後 409）。
     */
    @Transactional
    public FixtureRosterResponse applyTemplate(Long tournamentId, Long matchId, Long userId,
                                             ApplyRosterTemplateRequest request) {
        TournamentFixtureEntity match = resolveMatchInTournamentOrThrow(tournamentId, matchId);
        TournamentParticipantEntity participant = resolveMyParticipant(match, userId);
        requireTeamRepresentative(userId, participant.getTeamId());
        requireNotPastDeadline(match);

        // テンプレ取得＋自チーム所有確認（他チームのテンプレ適用は 404／IDOR）
        TournamentEntryTemplateEntity template = templateRepository
                .findByIdAndTeamIdAndDeletedAtIsNull(request.getTemplateId(), participant.getTeamId())
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.ENTRY_TEMPLATE_NOT_FOUND));

        // ユニフォーム既定セット指定時は自チームのものか検証（他チームのセットは 404）
        UUID defaultUniformSetId = resolveOwnedUniformSetOrNull(request.getDefaultUniformSetId(), participant.getTeamId());

        boolean hasExisting = !rosterRepository
                .findByMatchIdAndParticipantId(match.getId(), participant.getId()).isEmpty();
        if (hasExisting && !request.isOverwriteExisting()) {
            // 既存があり上書き指定なしなら現状維持（テンプレ未適用）
            return buildResponse(match, participant);
        }

        // 全置換（上書き or 新規）でテンプレを複製。delete は JPQL の一括 DELETE で、この時点で DB に流れる。
        // 派生 delete だと DELETE が flush まで遅れ、IDENTITY の saveAll が先に INSERT して
        // uq_tmr_match_user に当たり 500 になっていた（CMP-261127-2135）。
        rosterRepository.deleteByMatchIdAndParticipantId(match.getId(), participant.getId());
        staffRepository.deleteByMatchIdAndParticipantId(match.getId(), participant.getId());

        // 割当不可の選手（退団・SUPPORTER・凍結等）と、相手チームが同試合に提出済みの選手は除外する（件数は応答で知らせる）
        Set<Long> takenByOpponent = playerFacade.opponentPlayerUserIds(match.getId(), participant.getId());
        Set<Long> added = new HashSet<>();
        int skipped = 0;
        // 割当可否は一括で判定する（テンプレの人数に比例してクエリを出さない）
        List<TournamentEntryTemplateMemberEntity> members =
                templateMemberRepository.findByTemplateIdOrderBySortOrderAsc(template.getId());
        List<TournamentEntryTemplateStaffEntity> templateStaff =
                templateStaffRepository.findByTemplateIdOrderBySortOrderAsc(template.getId());
        List<Long> checkIds = new ArrayList<>();
        members.forEach(m -> checkIds.add(m.getUserId()));
        templateStaff.forEach(st -> checkIds.add(st.getUserId()));
        Set<Long> assignable = playerFacade.assignableSubset(checkIds, participant.getTeamId());
        List<TournamentFixtureRosterEntity> newRosters = new ArrayList<>();
        for (TournamentEntryTemplateMemberEntity m : members) {
            Long memberUserId = m.getUserId();
            if (!assignable.contains(memberUserId)
                    || takenByOpponent.contains(memberUserId)
                    || !added.add(memberUserId)) {
                skipped++;
                continue;
            }
            newRosters.add(TournamentFixtureRosterEntity.builder()
                    .matchId(match.getId())
                    .participantId(participant.getId())
                    .userId(memberUserId)
                    .isStarter(true)
                    .jerseyNumber(m.getJerseyNumber())
                    .position(m.getPosition())
                    .registrationNumber(m.getRegistrationNumber())
                    .uniformSetId(defaultUniformSetId)
                    .build());
        }
        saveRostersOrConflict(newRosters);

        List<FixtureRosterStaffEntity> newStaff = new ArrayList<>();
        for (TournamentEntryTemplateStaffEntity s : templateStaff) {
            // 割当不可の役員 userId は null 化する（氏名は残す。外部の人として扱う）
            Long staffUserId = (s.getUserId() != null && assignable.contains(s.getUserId()))
                    ? s.getUserId() : null;
            newStaff.add(FixtureRosterStaffEntity.builder()
                    .matchId(match.getId())
                    .participantId(participant.getId())
                    .role(s.getRole())
                    .name(s.getName())
                    .userId(staffUserId)
                    .build());
        }
        if (!newStaff.isEmpty()) {
            staffRepository.saveAll(newStaff);
        }

        recordSubmissionAudit(match, participant, userId);
        log.info("メンバー表テンプレ適用: matchId={}, participantId={}, templateId={}, players={}, skipped={}, staff={}",
                match.getId(), participant.getId(), template.getId(), newRosters.size(), skipped, newStaff.size());
        return withSkippedPlayerCount(buildResponse(match, participant), skipped);
    }

    // ========================================================================
    // 主催組織 ADMIN: 全チーム閲覧・締切設定
    // ========================================================================

    /**
     * 全チーム分の提出状況・内容を閲覧する（主催者ビュー・主催組織 ADMIN / SYSTEM_ADMIN）。
     *
     * <p>全 read 経路で認可を通し、提出内容の漏洩を防ぐ（設計書 §4）。</p>
     */
    public List<OrganizerRosterView> listAllRosters(Long tournamentId, Long matchId, Long userId) {
        TournamentEntity tournament = findTournamentOrThrow(tournamentId);
        TournamentFixtureEntity match = resolveMatchInTournamentOrThrow(tournamentId, matchId);
        requireOrganizerAdmin(userId, tournament.getOrganizationId());

        TournamentMatchdayEntity matchday = matchdayRepository.findById(match.getMatchdayId())
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.MATCH_NOT_FOUND));

        List<Long> participantIds = new ArrayList<>();
        if (match.getHomeParticipantId() != null) participantIds.add(match.getHomeParticipantId());
        if (match.getAwayParticipantId() != null) participantIds.add(match.getAwayParticipantId());

        List<OrganizerRosterView> views = new ArrayList<>();
        for (Long pid : participantIds) {
            TournamentParticipantEntity participant = participantRepository.findById(pid).orElse(null);
            if (participant == null || !participant.getDivisionId().equals(matchday.getDivisionId())) {
                continue;
            }
            List<TournamentFixtureRosterEntity> rosters = rosterRepository
                    .findByMatchIdAndParticipantIdOrderByJerseyNumberAscIdAsc(match.getId(), pid);
            List<FixtureRosterStaffEntity> staff = staffRepository
                    .findByMatchIdAndParticipantIdOrderByCreatedAtAsc(match.getId(), pid);
            Map<Long, String> names = resolveDisplayNames(
                    rosters.stream().map(TournamentFixtureRosterEntity::getUserId).toList());

            List<RosterPlayerResponse> players = rosters.stream().map(r -> toPlayer(r, names)).toList();
            List<RosterStaffResponse> staffResponses = staff.stream().map(this::toStaff).toList();

            views.add(OrganizerRosterView.builder()
                    .participantId(pid)
                    .teamId(participant.getTeamId())
                    .teamDisplayName(participant.getDisplayName())
                    .submitted(!rosters.isEmpty())
                    .playerCount(players.size())
                    .staffCount(staffResponses.size())
                    .players(players)
                    .staff(staffResponses)
                    .build());
        }
        return views;
    }

    /**
     * 試合のメンバー表提出締切を設定する（主催組織 ADMIN / SYSTEM_ADMIN）。
     */
    @Transactional
    public void updateRosterDeadline(Long tournamentId, Long matchId, Long userId,
                                     UpdateFixtureRosterDeadlineRequest request) {
        TournamentEntity tournament = findTournamentOrThrow(tournamentId);
        TournamentFixtureEntity match = resolveMatchInTournamentOrThrow(tournamentId, matchId);
        requireOrganizerAdmin(userId, tournament.getOrganizationId());

        match.setRosterDeadline(request.getRosterDeadline());
        matchRepository.save(match);

        String metadata = String.format(
                "{\"source\":\"TOURNAMENT_MATCH_ROSTER\",\"match_id\":%d,\"roster_deadline\":%s}",
                matchId,
                request.getRosterDeadline() == null ? "null" : "\"" + request.getRosterDeadline() + "\"");
        auditLogService.record(AuditEventType.TOURNAMENT_ROSTER_DEADLINE_UPDATED.name(),
                userId, null, null, tournament.getOrganizationId(), null, null, null, metadata);
        log.info("メンバー表締切設定: matchId={}, deadline={}, by={}", matchId, request.getRosterDeadline(), userId);
    }

    // ========================================================================
    // 内部ヘルパー: 解決・認可・締切
    // ========================================================================

    private TournamentEntity findTournamentOrThrow(Long tournamentId) {
        return tournamentRepository.findById(tournamentId)
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.TOURNAMENT_NOT_FOUND));
    }

    /** IDOR 検証チェーン（matchId → matchday → division → tId 帰属）。実体は {@link FixtureRosterPlayerFacade}。 */
    private TournamentFixtureEntity resolveMatchInTournamentOrThrow(Long tournamentId, Long matchId) {
        return playerFacade.resolveMatchInTournamentOrThrow(tournamentId, matchId);
    }

    /** 呼び出しユーザーの所属チームが対戦当事者のどちらかであることを解決する（403 ROSTER_TEAM_NOT_IN_MATCH）。 */
    private TournamentParticipantEntity resolveMyParticipant(TournamentFixtureEntity match, Long userId) {
        return playerFacade.resolveMyParticipant(match, userId);
    }

    private void requireTeamMember(Long userId, Long teamId) {
        // 非公開チーム（MEMBERS_AND_ABOVE）では正式メンバー以上だけが自チームのメンバー表を読める（共通の門）。
        if (userId == null || !scopeContentAccessGate.canAccessScopeContent(userId, teamId, "TEAM")) {
            throw new BusinessException(TournamentErrorCode.ROSTER_TEAM_NOT_IN_MATCH);
        }
    }

    /**
     * 提出・テンプレ適用は自チームの ADMIN/DEPUTY のみ（403 ROSTER_EDIT_FORBIDDEN）。
     *
     * <p>判定は {@link FixtureRosterPlayerFacade#requireTeamRepresentative} と同一。認可番人
     * （{@code AuthzControllerGuardArchTest}）が Controller から 2 ホップ以内で認可呼び出しを探すため、
     * 窓口へ委譲せずここでも直接 {@link AccessControlService} を呼ぶ。</p>
     */
    private void requireTeamRepresentative(Long userId, Long teamId) {
        if (userId == null || !accessControlService.isAdminOrAbove(userId, teamId, "TEAM")) {
            throw new BusinessException(TournamentErrorCode.ROSTER_EDIT_FORBIDDEN);
        }
    }

    private void requireOrganizerAdmin(Long userId, Long organizationId) {
        if (userId != null && accessControlService.isSystemAdmin(userId)) {
            return;
        }
        if (userId != null && accessControlService.isAdmin(userId, organizationId, "ORGANIZATION")) {
            return;
        }
        throw new BusinessException(TournamentErrorCode.ROSTER_MANAGE_FORBIDDEN);
    }

    private void requireNotPastDeadline(TournamentFixtureEntity match) {
        LocalDateTime deadline = match.getRosterDeadline();
        if (deadline != null && LocalDateTime.now().isAfter(deadline)) {
            throw new BusinessException(TournamentErrorCode.ROSTER_DEADLINE_PASSED);
        }
    }

    private UUID resolveOwnedUniformSetOrNull(UUID uniformSetId, Long teamId) {
        if (uniformSetId == null) {
            return null;
        }
        if (!uniformSetLookupService.existsOwnedByTeam(uniformSetId, teamId)) {
            throw new BusinessException(TournamentErrorCode.UNIFORM_SET_NOT_FOUND);
        }
        return uniformSetId;
    }

    // ========================================================================
    // 内部ヘルパー: 永続化（全置換 UPSERT）
    // ========================================================================

    private void replacePlayers(Long matchId, TournamentParticipantEntity participant,
                                SubmitRosterRequest request, Long userId) {
        // 旧行の DELETE を、後続の saveAll（IDENTITY のため persist で即 INSERT）より先に DB へ流す。
        // 派生 delete では DELETE が flush まで遅れ、再提出が uq_tmr_match_user に当たっていた（CMP-261127-2135）。
        rosterRepository.deleteByMatchIdAndParticipantId(matchId, participant.getId());
        if (request.getPlayers() == null || request.getPlayers().isEmpty()) {
            return;
        }
        List<TournamentFixtureRosterEntity> rosters = new ArrayList<>();
        for (SubmitRosterRequest.PlayerEntry p : request.getPlayers()) {
            UUID uniformSetId = resolveOwnedUniformSetOrNull(p.getUniformSetId(), participant.getTeamId());
            rosters.add(TournamentFixtureRosterEntity.builder()
                    .matchId(matchId)
                    .participantId(participant.getId())
                    .userId(p.getUserId())
                    .isStarter(p.getIsStarter() != null ? p.getIsStarter() : true)
                    .jerseyNumber(p.getJerseyNumber())
                    .position(p.getPosition())
                    .registrationNumber(p.getRegistrationNumber())
                    .uniformSetId(uniformSetId)
                    .build());
        }
        saveRostersOrConflict(rosters);
    }

    /**
     * 選手行を保存する。事前検査をすり抜けた競合（検査と INSERT の間に相手チームが同じ選手を提出した）で
     * {@code uq_tmr_match_user} に当たったときだけ 409 TOUR_064 に変換する。
     *
     * <p>IDENTITY 主キーのため saveAll は persist の時点で INSERT する。違反後の Session は再利用せず、
     * 即座に例外を投げて呼び出し元のトランザクションをロールバックさせる。他の制約違反は変換しない。</p>
     */
    private void saveRostersOrConflict(List<TournamentFixtureRosterEntity> rosters) {
        if (rosters.isEmpty()) {
            return;
        }
        try {
            rosterRepository.saveAll(rosters);
        } catch (DataIntegrityViolationException e) {
            if (violatesMatchUserUnique(e)) {
                throw new BusinessException(TournamentErrorCode.ROSTER_PLAYER_ALREADY_REGISTERED);
            }
            throw e;
        }
    }

    private static boolean violatesMatchUserUnique(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.hibernate.exception.ConstraintViolationException cve
                    && cve.getConstraintName() != null
                    && cve.getConstraintName().toLowerCase().contains(UQ_MATCH_USER)) {
                return true;
            }
            if (t.getMessage() != null && t.getMessage().toLowerCase().contains(UQ_MATCH_USER)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private void replaceStaff(Long matchId, Long participantId, SubmitRosterRequest request) {
        staffRepository.deleteByMatchIdAndParticipantId(matchId, participantId);
        if (request.getStaff() == null || request.getStaff().isEmpty()) {
            return;
        }
        List<FixtureRosterStaffEntity> staff = new ArrayList<>();
        for (SubmitRosterRequest.StaffEntry s : request.getStaff()) {
            staff.add(FixtureRosterStaffEntity.builder()
                    .matchId(matchId)
                    .participantId(participantId)
                    .role(s.getRole())
                    .name(s.getName())
                    .userId(s.getUserId())
                    .build());
        }
        staffRepository.saveAll(staff);
    }

    private void recordSubmissionAudit(TournamentFixtureEntity match, TournamentParticipantEntity participant,
                                       Long userId) {
        String metadata = String.format(
                "{\"source\":\"TOURNAMENT_MATCH_ROSTER\",\"match_id\":%d,\"participant_id\":%d,\"team_id\":%d}",
                match.getId(), participant.getId(), participant.getTeamId());
        auditLogService.record(AuditEventType.TOURNAMENT_ROSTER_SUBMITTED.name(),
                userId, null, participant.getTeamId(), null, null, null, null, metadata);
    }

    // ========================================================================
    // 内部ヘルパー: レスポンス組み立て
    // ========================================================================

    private FixtureRosterResponse buildResponse(TournamentFixtureEntity match,
                                              TournamentParticipantEntity participant) {
        List<TournamentFixtureRosterEntity> rosters = rosterRepository
                .findByMatchIdAndParticipantIdOrderByJerseyNumberAscIdAsc(match.getId(), participant.getId());
        List<FixtureRosterStaffEntity> staff = staffRepository
                .findByMatchIdAndParticipantIdOrderByCreatedAtAsc(match.getId(), participant.getId());
        Map<Long, String> names = resolveDisplayNames(
                rosters.stream().map(TournamentFixtureRosterEntity::getUserId).toList());

        boolean locked = match.getRosterDeadline() != null
                && LocalDateTime.now().isAfter(match.getRosterDeadline());

        return FixtureRosterResponse.builder()
                .matchId(match.getId())
                .participantId(participant.getId())
                .teamId(participant.getTeamId())
                .rosterDeadline(match.getRosterDeadline())
                .locked(locked)
                .skippedPlayerCount(0)
                .players(rosters.stream().map(r -> toPlayer(r, names)).toList())
                .staff(staff.stream().map(this::toStaff).toList())
                .build();
    }

    /** テンプレ適用でスキップした選手数を応答に載せる（適用以外の応答は 0）。 */
    private static FixtureRosterResponse withSkippedPlayerCount(FixtureRosterResponse r, int skipped) {
        return FixtureRosterResponse.builder()
                .matchId(r.matchId())
                .participantId(r.participantId())
                .teamId(r.teamId())
                .rosterDeadline(r.rosterDeadline())
                .locked(r.locked())
                .skippedPlayerCount(skipped)
                .players(r.players())
                .staff(r.staff())
                .build();
    }

    private RosterPlayerResponse toPlayer(TournamentFixtureRosterEntity r, Map<Long, String> names) {
        return RosterPlayerResponse.builder()
                .id(r.getId())
                .userId(r.getUserId())
                .displayName(names.get(r.getUserId()))
                .isStarter(r.getIsStarter())
                .jerseyNumber(r.getJerseyNumber())
                .position(r.getPosition())
                .registrationNumber(r.getRegistrationNumber())
                .uniformSetId(r.getUniformSetId())
                .build();
    }

    private RosterStaffResponse toStaff(FixtureRosterStaffEntity s) {
        return RosterStaffResponse.builder()
                .id(s.getId())
                .role(s.getRole())
                .name(s.getName())
                .userId(s.getUserId())
                .build();
    }

    /** 表示名を一括で引く。解決できない userId は結果に含めない（呼び出し側で null 表示）。 */
    private Map<Long, String> resolveDisplayNames(List<Long> userIds) {
        return playerFacade.displayNames(userIds);
    }
}
