package com.mannschaft.app.match.visibility;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.visibility.ContentVisibilityResolver;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.match.entity.MatchEntity;
import com.mannschaft.app.match.repository.MatchRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * F00 {@code ReferenceType.MATCH} の可視性判定 Resolver（F08.10・03 §C.3.2）。
 *
 * <p><b>独自 visibility 述語を書かず F00 正準（{@link ContentVisibilityResolver} /
 * {@code ContentVisibilityChecker}）へ寄せる</b>（メモリ教訓「可視性は必ず F00 経由」）。
 * {@code @Component} で Spring が収集し、{@code ContentVisibilityChecker} が
 * {@link #referenceType()} をキーに自動登録する。</p>
 *
 * <p>matches は UUIDv7 主キーのため <b>UUID 経路</b>（{@link #canViewUuid} /
 * {@link #filterAccessibleUuid}）を実装し、Long 経路はデフォルトのまま fail-closed とする
 * （{@code idKind()==UUID_V7}・03 §C.3.2）。</p>
 *
 * <p><b>可視性ルール（MVP）</b>: 1 試合は両チーム・各選手に統合表示する設計（03 §C.2）ゆえ、
 * 閲覧可否は「閲覧者が当該試合に関係する scope（主体チーム・相手チーム・主催組織）のメンバー以上か」で判定する。
 * 練習試合のチーム可視性レベル（SCOPE_AFFILIATED 等）に基づく公開閲覧の細分は後続フェーズで拡張する余地を残す
 * （本 MVP は所属メンバーに開示・非メンバーは fail-closed）。SystemAdmin は実存確認後に許可する。</p>
 *
 * <p>削除済み match は {@link MatchRepository} の {@code @SQLRestriction("deleted_at IS NULL")}
 * により取得されないため、不在として fail-closed になる（存在を漏らさない）。</p>
 *
 * <p>設計: docs/features/F08.10_match_record_analytics/03_permissions_and_recording_modes.md §C.3.2</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MatchVisibilityResolver implements ContentVisibilityResolver<Enum<?>> {

    private final MatchRepository matchRepository;
    private final AccessControlService accessControlService;
    /** CMP-261124-0159: チーム（主体・相手）の中身を読む共通の門（親チーム上限）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    /** 主催組織の在籍（memberships の離脱していない行。従来の isMember と同じ判定源）を一括で引く。 */
    private final MembershipScopeQueryService membershipScopeQueryService;

    @Override
    public ReferenceType referenceType() {
        return ReferenceType.MATCH;
    }

    // ─── Long 経路（未使用・fail-closed） ─────────────────────────

    @Override
    public boolean canView(Long contentId, Long viewerUserId) {
        // MATCH は UUIDv7 経路専用。Long 経路は呼ばれない想定で fail-closed。
        log.warn("MATCH resolver called via Long path (should be UUID): contentId={}", contentId);
        return false;
    }

    @Override
    public Set<Long> filterAccessible(Collection<Long> contentIds, Long viewerUserId) {
        return Collections.emptySet();
    }

    // ─── UUID 経路（本流） ───────────────────────────────────────

    @Override
    public boolean canViewUuid(UUID contentId, Long viewerUserId) {
        if (contentId == null || viewerUserId == null) {
            return false;
        }
        // テナント絞り込み無しで取得（可視性判定はテナント越境も含めて関係性で判定する）。
        // @SQLRestriction により削除済みは取得されない。
        Optional<MatchEntity> opt = matchRepository.findById(contentId);
        return opt.isPresent() && !authorizedMatchIds(List.of(opt.get()), viewerUserId).isEmpty();
    }

    @Override
    public Set<UUID> filterAccessibleUuid(Collection<UUID> contentIds, Long viewerUserId) {
        if (contentIds == null || contentIds.isEmpty() || viewerUserId == null) {
            return Collections.emptySet();
        }
        // 1 SQL で一括取得し、メモリ上で関係性判定（SQL 数 ≦ 2 の契約・N+1 回避）。
        List<MatchEntity> rows = matchRepository.findAllById(contentIds);
        return authorizedMatchIds(rows, viewerUserId);
    }

    /**
     * 閲覧者が関係 scope（主体チーム・相手チーム・主催組織）のメンバー以上である試合の ID を返す。
     * SystemAdmin は実存確認後に常に許可する。
     *
     * <p>CMP-261124-0159: チーム（主体・相手）は在籍（memberships の離脱していない行。従来の isMember と同じ判定源）から
     * 共通の門の一括版 {@link ScopeContentAccessGate#findTeamIdsBeyondContentCap} で親チーム上限を越えるチームを除いて判定する
     * （非公開チームでは正式メンバー以上だけ。在籍サポーター等は部外者と同じく不可。公開側のチームは従来どおり）。主催組織は
     * 在籍（組織スコープの門は従来の所属判定と同一）を 1 回で引く。記録主体チームが非公開チームで閲覧者が上限を越える試合は、
     * 相手チーム・主催組織の関係があっても許可しない（主体チームの閲覧上限を関係スコープ判定全体に AND する。F00 §20.2 規則 1・7）。
     * 試合数・チーム数に比例して問い合わせない（従来の試合ごとの所属照会を一括化した）。</p>
     */
    private Set<UUID> authorizedMatchIds(List<MatchEntity> rows, Long viewerUserId) {
        List<MatchEntity> matches = rows.stream().filter(m -> m != null && m.getId() != null).toList();
        if (matches.isEmpty()) {
            return Collections.emptySet();
        }
        Set<UUID> accessible = new HashSet<>();
        // SystemAdmin は実在する match に対して常に許可（Checker は高速パスを持たない設計ゆえ Resolver 側で判定）
        if (accessControlService.isSystemAdmin(viewerUserId)) {
            matches.forEach(m -> accessible.add(m.getId()));
            return accessible;
        }
        Set<Long> teamIds = new HashSet<>();
        Set<Long> owningTeamIds = new HashSet<>();
        boolean hasOrganization = false;
        for (MatchEntity match : matches) {
            if (match.getTeamId() != null) {
                teamIds.add(match.getTeamId());
                owningTeamIds.add(match.getTeamId());
            }
            if (match.getOpponentTeamId() != null) {
                teamIds.add(match.getOpponentTeamId());
            }
            hasOrganization |= match.getOrganizationId() != null;
        }
        // チームの在籍（memberships の離脱していない行。従来の isMember と同じ判定源）から、親チーム上限を越えるチームを除く。
        // 上限の判定は、在籍チームと記録主体チームをまとめて 1 回だけ行う（試合数・チーム数に比例しない）。
        Set<Long> readableTeams = new HashSet<>(membershipScopeQueryService.findCurrentMembershipTeamIds(viewerUserId));
        readableTeams.retainAll(teamIds);
        Set<Long> capCandidates = new HashSet<>(readableTeams);
        capCandidates.addAll(owningTeamIds);
        Set<Long> beyondCap = scopeContentAccessGate.findTeamIdsBeyondContentCap(viewerUserId, capCandidates);
        readableTeams.removeAll(beyondCap);
        Set<Long> memberOrganizations = hasOrganization
                ? new HashSet<>(membershipScopeQueryService.findCurrentMembershipOrganizationIds(viewerUserId))
                : Set.of();
        for (MatchEntity match : matches) {
            // CMP-261124-0159: 記録主体チームが非公開チームで閲覧者が上限を越えるなら、相手チーム・主催組織の関係があっても
            // 閲覧させない（主体チームの閲覧上限を関係スコープの判定全体に AND する。主催組織の管理者であることで緩めない）
            if (match.getTeamId() != null && beyondCap.contains(match.getTeamId())) {
                continue;
            }
            boolean ownTeam = match.getTeamId() != null && readableTeams.contains(match.getTeamId());
            // 相手チーム（登録済みの場合）のメンバー以上（共同記録で相手チームも閲覧する）
            boolean opponentTeam = match.getOpponentTeamId() != null
                    && readableTeams.contains(match.getOpponentTeamId());
            // 主催組織（大会/リーグ）のメンバー以上
            boolean organization = match.getOrganizationId() != null
                    && memberOrganizations.contains(match.getOrganizationId());
            if (ownTeam || opponentTeam || organization) {
                accessible.add(match.getId());
            }
        }
        return accessible;
    }
}
