package com.mannschaft.app.role.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.dto.InviteCardData;
import com.mannschaft.app.role.dto.InviteScopeState;
import com.mannschaft.app.role.entity.InviteTokenEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 招待カードの描画契約データ（{@link InviteCardData}）を、複数のカードについてまとめて解決する（F04.12・設計書 §5・A-4。
 * 名無しさん第1弾 CMP-261222-2300 AC8: チャットの一覧でカードの件数に比例して照会しない）。
 *
 * <p>トークンは 1 回でまとめて取り、招待先の名前・閉鎖の世代・宛先の在籍は、招待先 ID の集合で種別（TEAM・ORGANIZATION）
 * ごとに 1 回ずつ引く（カードの件数・招待先の数に比例しない。Codex 検分2回目 P2-2）。</p>
 *
 * <p><strong>{@code isTarget}（IDOR 核心・設計書 §5）:</strong> {@code viewerUserId == token.targetUserId}。</p>
 *
 * <p><strong>{@code status}（状態機械・設計書 §5・M-1）:</strong> JOINED（宛先が既にスコープに在籍。
 * {@link AccessControlService#isMember} と同じ判定を宛先まとめて引く。{@link #joinedTargets} 参照）→
 * REVOKED（{@code revoked_at} 非 NULL、またはスコープの世代が古い）→ EXPIRED（{@code expires_at < NOW()}・ちょうどは有効）
 * → PENDING。</p>
 *
 * <p>本クラスは {@code @Transactional} を持たない（各読み取りは各ドメインの公開 Service の読み取りに任せる）。
 * 単件の入口 {@link MembershipInviteService#resolveInviteCardData} もこのクラスに委ねる（判定を 1 か所に保つ）。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class InviteCardDataResolver {

    private static final String TEAM = "TEAM";
    private static final String ORGANIZATION = "ORGANIZATION";

    private final InviteTokenRepository inviteTokenRepository;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final InviteScopeStateService scopeStates;

    /**
     * 招待カードの描画データをまとめて解決する。
     *
     * @param tokenIds     招待トークン ID（{@code chat_messages.invite_token_id}。null 要素は無視）
     * @param viewerUserId 現在の閲覧ユーザー ID（宛先本人判定に使用。未認証は null）
     * @return トークン ID → 描画データ。トークンが存在しないものは含めない（カードは inviteData 無しで描画される）
     */
    public Map<Long, InviteCardData> resolve(Collection<Long> tokenIds, Long viewerUserId) {
        if (tokenIds == null) {
            return Map.of();
        }
        List<Long> ids = tokenIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, InviteTokenEntity> tokens = new HashMap<>();
        for (InviteTokenEntity token : inviteTokenRepository.findAllById(ids)) {
            tokens.put(token.getId(), token);
        }
        Set<Long> teamIds = new HashSet<>();
        Set<Long> orgIds = new HashSet<>();
        for (InviteTokenEntity token : tokens.values()) {
            if (token.getTeamId() != null) {
                teamIds.add(token.getTeamId());
            } else if (token.getOrganizationId() != null) {
                orgIds.add(token.getOrganizationId());
            }
        }
        // 招待先の名前・宛先の在籍・閉鎖の世代は、招待先 ID の集合で種別ごとに 1 回ずつ引く（招待先の数に比例しない。AC8）
        Map<Long, TeamService.TeamSummary> teams = teamIds.isEmpty() ? Map.of() : teamService.findTeamSummaries(teamIds);
        Map<Long, OrganizationService.OrganizationSummary> orgs =
                orgIds.isEmpty() ? Map.of() : organizationService.findOrganizationSummaries(orgIds);
        Map<String, Set<Long>> joined = joinedTargets(tokens.values());
        Map<String, InviteScopeState> states = scopeStatesToCheck(tokens.values(), joined);
        LocalDateTime now = utcNow().atZoneSameInstant(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDateTime();
        Map<Long, InviteCardData> result = new HashMap<>();
        for (Long id : ids) {
            InviteTokenEntity token = tokens.get(id);
            if (token == null) {
                // トークンは revoke でも物理削除されない（revoked_at を立てるのみ）。
                // 到達し得ない想定だが、万一欠落していれば inviteData 無しで返す（500 を出さない）。
                log.warn("招待カードのトークンが見つかりません: tokenId={}", id);
                continue;
            }
            boolean isTeam = token.getTeamId() != null;
            String scopeType = isTeam ? TEAM : ORGANIZATION;
            Long scopeId = isTeam ? token.getTeamId() : token.getOrganizationId();
            String scopeKey = scopeType + ":" + scopeId;
            String scopeName = isTeam
                    ? java.util.Optional.ofNullable(teams.get(scopeId)).map(TeamService.TeamSummary::name).orElse(null)
                    : java.util.Optional.ofNullable(orgs.get(scopeId))
                            .map(OrganizationService.OrganizationSummary::name).orElse(null);
            boolean isTarget = viewerUserId != null && viewerUserId.equals(token.getTargetUserId());
            String status = status(token, scopeKey, joined, states, now);
            // 平文トークンはどこにも出さない（DB にはハッシュしか無い）。宛先本人は tokenId で承諾・辞退する。
            result.put(id, new InviteCardData(token.getId(), scopeType, scopeId, scopeName, status, isTarget,
                    toApiTimestamp(token.getExpiresAt())));
        }
        return result;
    }

    private static String status(InviteTokenEntity token, String scopeKey, Map<String, Set<Long>> joined,
                                 Map<String, InviteScopeState> states, LocalDateTime now) {
        if (isJoined(token, scopeKey, joined)) {
            return "JOINED";
        }
        InviteScopeState state = states.get(scopeKey);
        // 世代の判定は InviteScopeStateService#isCurrent と同じ（state.accepts）。行が無ければ失効扱い。
        if (token.getRevokedAt() != null || state == null || !state.accepts(token.getScopeClosureGeneration())) {
            return "REVOKED";
        }
        // M-1: 既存 isValid() は expiresAt.isBefore(now) で判定するため、ちょうど（==）は有効（PENDING）。
        LocalDateTime expiresAt = token.getExpiresAt();
        if (expiresAt != null && expiresAt.isBefore(now)) {
            return "EXPIRED";
        }
        return "PENDING";
    }

    private static boolean isJoined(InviteTokenEntity token, String scopeKey, Map<String, Set<Long>> joined) {
        Long targetUserId = token.getTargetUserId();
        return targetUserId != null && joined.getOrDefault(scopeKey, Set.of()).contains(targetUserId);
    }

    /**
     * 世代の確認が要るカード（JOINED でも取消済みでもないもの）の招待先について、閉鎖の状態を種別ごとに 1 回で読む
     * （{@link InviteScopeStateService#readAll}）。キーは「種別:ID」。
     */
    private Map<String, InviteScopeState> scopeStatesToCheck(Collection<InviteTokenEntity> tokens,
                                                            Map<String, Set<Long>> joined) {
        Set<Long> teamIds = new HashSet<>();
        Set<Long> orgIds = new HashSet<>();
        for (InviteTokenEntity token : tokens) {
            boolean isTeam = token.getTeamId() != null;
            Long scopeId = isTeam ? token.getTeamId() : token.getOrganizationId();
            String scopeKey = (isTeam ? TEAM : ORGANIZATION) + ":" + scopeId;
            if (scopeId == null || token.getRevokedAt() != null || isJoined(token, scopeKey, joined)) {
                continue;
            }
            (isTeam ? teamIds : orgIds).add(scopeId);
        }
        Map<String, InviteScopeState> states = new HashMap<>();
        if (!teamIds.isEmpty()) {
            scopeStates.readAll(TEAM, teamIds).forEach((id, state) -> states.put(TEAM + ":" + id, state));
        }
        if (!orgIds.isEmpty()) {
            scopeStates.readAll(ORGANIZATION, orgIds).forEach((id, state) -> states.put(ORGANIZATION + ":" + id, state));
        }
        return states;
    }

    /**
     * 宛先のうち既に在籍している人を、招待先の種別ごとに 1 回で引く（宛先の人数・招待先の数に依らない）。
     * TEAM は {@link ScopeContentAccessGate#filterAccessibleUserIdsByTeam}（在籍 {@code left_at IS NULL}。非公開チームでは
     * 正規メンバー行か管理者ロールも要るが、非公開チームにはサポーター・ゲストが在籍しない不変条件があるため、単件の
     * {@link AccessControlService#isMember} と同じ結果になる）、ORGANIZATION は
     * {@link ScopeContentAccessGate#filterOrganizationMembersByOrganizationWithoutExemption}（在籍だけ。isMember と同一）。
     * キーは「種別:ID」。
     */
    private Map<String, Set<Long>> joinedTargets(Collection<InviteTokenEntity> tokens) {
        Map<Long, Set<Long>> targetsByTeam = new HashMap<>();
        Map<Long, Set<Long>> targetsByOrg = new HashMap<>();
        for (InviteTokenEntity token : tokens) {
            if (token.getTargetUserId() == null) {
                continue;
            }
            if (token.getTeamId() != null) {
                targetsByTeam.computeIfAbsent(token.getTeamId(), k -> new HashSet<>()).add(token.getTargetUserId());
            } else if (token.getOrganizationId() != null) {
                targetsByOrg.computeIfAbsent(token.getOrganizationId(), k -> new HashSet<>())
                        .add(token.getTargetUserId());
            }
        }
        Map<String, Set<Long>> joined = new HashMap<>();
        if (!targetsByTeam.isEmpty()) {
            scopeContentAccessGate.filterAccessibleUserIdsByTeam(targetsByTeam)
                    .forEach((id, users) -> joined.put(TEAM + ":" + id, users));
        }
        if (!targetsByOrg.isEmpty()) {
            scopeContentAccessGate.filterOrganizationMembersByOrganizationWithoutExemption(targetsByOrg)
                    .forEach((id, users) -> joined.put(ORGANIZATION + ":" + id, users));
        }
        return joined;
    }

    private static OffsetDateTime utcNow() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private static OffsetDateTime toApiTimestamp(LocalDateTime value) {
        return value == null ? null
                : value.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime();
    }
}
