package com.mannschaft.app.role.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.dto.InviteCardData;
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
 * <p>トークンは 1 回でまとめて取り、スコープ名・スコープの世代・宛先の在籍はスコープごとに 1 回だけ引いて
 * 同じスコープのカードで使い回す（件数ではなく、一覧に出るスコープの種類の数で決まる）。</p>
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
        Map<String, String> scopeNames = new HashMap<>();
        Map<String, Set<Long>> joined = joinedTargets(tokens.values());
        Map<String, Boolean> current = new HashMap<>();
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
            String scopeName = scopeNames.computeIfAbsent(scopeKey, k -> resolveScopeName(scopeType, scopeId));
            boolean isTarget = viewerUserId != null && viewerUserId.equals(token.getTargetUserId());
            String status = status(token, scopeType, scopeId, scopeKey, joined, current, now);
            // 平文トークンはどこにも出さない（DB にはハッシュしか無い）。宛先本人は tokenId で承諾・辞退する。
            result.put(id, new InviteCardData(token.getId(), scopeType, scopeId, scopeName, status, isTarget,
                    toApiTimestamp(token.getExpiresAt())));
        }
        return result;
    }

    private String status(InviteTokenEntity token, String scopeType, Long scopeId, String scopeKey,
                          Map<String, Set<Long>> joined, Map<String, Boolean> current, LocalDateTime now) {
        Long targetUserId = token.getTargetUserId();
        if (targetUserId != null && joined.getOrDefault(scopeKey, Set.of()).contains(targetUserId)) {
            return "JOINED";
        }
        if (token.getRevokedAt() != null || !current.computeIfAbsent(
                scopeKey + "#" + token.getScopeClosureGeneration(),
                k -> scopeStates.isCurrent(scopeType, scopeId, token.getScopeClosureGeneration()))) {
            return "REVOKED";
        }
        // M-1: 既存 isValid() は expiresAt.isBefore(now) で判定するため、ちょうど（==）は有効（PENDING）。
        LocalDateTime expiresAt = token.getExpiresAt();
        if (expiresAt != null && expiresAt.isBefore(now)) {
            return "EXPIRED";
        }
        return "PENDING";
    }

    /**
     * スコープごとに、宛先のうち既に在籍している人を 1 回で引く（宛先の人数に依らない）。
     * TEAM は {@link ScopeContentAccessGate#filterAccessibleUserIdsInTeam}（在籍 {@code left_at IS NULL}。非公開チームでは
     * 正規メンバー行か管理者ロールも要るが、非公開チームにはサポーター・ゲストが在籍しない不変条件があるため、単件の
     * {@link AccessControlService#isMember} と同じ結果になる）、ORGANIZATION は
     * {@link ScopeContentAccessGate#filterOrganizationMembersWithoutExemption}（在籍だけ。isMember と同一）。
     */
    private Map<String, Set<Long>> joinedTargets(Collection<InviteTokenEntity> tokens) {
        Map<String, Set<Long>> targetsByScope = new HashMap<>();
        Map<String, Long> scopeIds = new HashMap<>();
        for (InviteTokenEntity token : tokens) {
            if (token.getTargetUserId() == null) {
                continue;
            }
            boolean isTeam = token.getTeamId() != null;
            Long scopeId = isTeam ? token.getTeamId() : token.getOrganizationId();
            String key = (isTeam ? TEAM : ORGANIZATION) + ":" + scopeId;
            targetsByScope.computeIfAbsent(key, k -> new HashSet<>()).add(token.getTargetUserId());
            scopeIds.put(key, scopeId);
        }
        Map<String, Set<Long>> joined = new HashMap<>();
        targetsByScope.forEach((key, targets) -> {
            Long scopeId = scopeIds.get(key);
            joined.put(key, key.startsWith(TEAM + ":")
                    ? scopeContentAccessGate.filterAccessibleUserIdsInTeam(scopeId, targets)
                    : scopeContentAccessGate.filterOrganizationMembersWithoutExemption(scopeId, targets));
        });
        return joined;
    }

    private String resolveScopeName(String scopeType, Long scopeId) {
        if (TEAM.equals(scopeType)) {
            return teamService.findTeamSummary(scopeId).map(TeamService.TeamSummary::name).orElse(null);
        }
        return organizationService.findOrganizationSummary(scopeId)
                .map(OrganizationService.OrganizationSummary::name).orElse(null);
    }

    private static OffsetDateTime utcNow() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private static OffsetDateTime toApiTimestamp(LocalDateTime value) {
        return value == null ? null
                : value.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime();
    }
}
