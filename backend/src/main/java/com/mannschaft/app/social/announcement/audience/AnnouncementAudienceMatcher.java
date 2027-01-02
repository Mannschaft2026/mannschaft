package com.mannschaft.app.social.announcement.audience;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.mannschaft.app.organization.teamgroup.service.OrgTeamGroupService;
import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedGroupSnapshotEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedGroupSnapshotRepository;
import com.mannschaft.app.social.announcement.AnnouncementFeedQueryRepository;
import com.mannschaft.app.social.announcement.AnnouncementFeedQueryRepository.OrgFeedCursor;
import com.mannschaft.app.social.announcement.AnnouncementFeedRepository;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService.TeamOrgGroupAssignment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 組織告知がチームのダッシュボードに表示されるかの判定（F01.2.1 §8.2）。
 *
 * <p>判定は次のとおり。いずれも「そのチームが告知の組織に今も ACTIVE で加盟している」ことが前提（離脱したら出ない。
 * 全チーム宛て・チームを選ぶも同じ。AC-E01・H25）。</p>
 * <ul>
 *   <li>全チーム宛て（宛先の記録なし）: 表示する</li>
 *   <li>チームを選ぶ（{@code target_team_ids}）: 選ばれていれば表示する（グループの移動・削除に影響されない。AC-H29）。
 *       保存値は厳密な JSON の配列として解析する（{@link #parseTeamSelection}。CMP-261231-1134）</li>
 *   <li>グループ宛て: 次のいずれかで表示する（OR）
 *     <ol>
 *       <li>動的: チームの現在の所属グループが生存していて宛先グループに含まれる（AC-H01・H02・H04）</li>
 *       <li>動的（未分類）: 現在の所属が NULL または削除済みグループで、告知が未分類を含む（AC-H03）</li>
 *       <li>スナップショット: 送信時にそのチームが対象だったグループが今は削除済み（AC-H20・H23・H24）</li>
 *     </ol></li>
 * </ul>
 *
 * <p><b>判定の意味の正は本クラスの {@link #judge} だけ</b>。ダッシュボードの取得（{@link #findVisibleOrgFeeds}）は
 * DB 側で「judge が必ず落とす行」だけを前絞りし、残りを judge に通してから件数を数える。</p>
 *
 * <p>他ドメインへは Service 経由で ID・プリミティブだけを受け渡す（AC-G128）。トランザクションを持たない
 * （呼び出し元のダッシュボードも持たない）。各読み取りは呼び出し先の Service / Repository が自分の tx で行う
 * （tx の外で読むため、関連を持つ Entity の関連には触れない。スナップショットは feedId・groupId の列だけを読む）。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AnnouncementAudienceMatcher {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** {@code target_team_ids} の解析器。配列の後に別の値が続くもの（{@code [3] [4]}）も不正として扱う。 */
    private static final ObjectReader TEAM_IDS_READER = JSON.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 文字列の要素として受ける正準形（{@code Long.toString()} の正の値。先頭の 0・符号・空白・小数点なし）。 */
    private static final Pattern CANONICAL_POSITIVE_LONG = Pattern.compile("[1-9][0-9]{0,18}");

    /** WARN に載せる保存値の最大文字数（500 チームの配列でもログを肥大させない）。 */
    private static final int WARN_VALUE_MAX_CHARS = 200;

    /** 組織告知を読み進める 1 ページの行数。 */
    static final int PAGE_SIZE = 50;

    /** 1 組織あたりに読み進める行数の上限（根拠は {@link #findVisibleOrgFeeds} の Javadoc）。 */
    static final int MAX_SCANNED_PER_ORG = 500;

    private final TeamOrgMembershipQueryService membershipQueryService;
    private final OrgTeamGroupService orgTeamGroupService;
    private final AnnouncementFeedGroupSnapshotRepository snapshotRepository;
    private final AnnouncementFeedQueryRepository feedQueryRepository;
    private final AnnouncementFeedRepository feedRepository;

    /**
     * チーム {@code teamId} のダッシュボードに出す組織告知を、宛先の判定を通ったものだけで、
     * 組織ごとにピン留め優先・新着順に最大 {@code limitPerOrg} 件ずつ返す（F01.2.1 §8.2・§15）。
     *
     * <p><b>件数の上限は判定の後に掛ける</b>。先に上位 N 件を取ってから判定すると、他グループ宛ての新しい
     * 告知が N 件以上あるとき、その後ろにある自チーム宛ての告知を取りこぼす。そこで組織ごとにキーセットで
     * {@value #PAGE_SIZE} 行ずつ読み進め、各ページを {@link #judge} に通し、{@code limitPerOrg} 件そろうか
     * 行が尽きるまで続ける。</p>
     *
     * <p>DB 側の前絞り（{@code AnnouncementFeedQueryRepository#findOrgScopePageForTeamDashboard}）は judge が
     * 必ず落とす行（どの表示条件にも当たり得ないグループ宛て）だけを除く。judge が表示する行は前絞りで決して
     * 除かれないため、結果は「全候補を judge に通して新しい順に limitPerOrg 件」と一致する
     * （{@code AnnouncementAudiencePagingConsistencyIT} が固定）。</p>
     *
     * <p><b>走査の上限</b>: 1 組織あたり {@value #MAX_SCANNED_PER_ORG} 行（{@value #PAGE_SIZE} 行 × 10 ページ）。
     * 1 ページは SQL 最大 2 本（フィード 1・スナップショット 0〜1）なので、1 組織あたり最悪 20 本で止まる
     * （ダッシュボード 1 回の応答時間を告知の履歴の長さに比例させないため）。前絞りの後に judge で落ちる行は
     * 「他チームを選んだ告知」「生存グループに所属するチームから見た、未分類を含む他グループ宛ての告知」
     * 「送信時の所属グループが今も生きていて、その後に別グループへ移ったチームのスナップショット」などに限られ、
     * 自チーム宛ての告知より新しいこれらが 500 行を超えて積み上がることは通常の運用では起きない。
     * 上限に達したときは取りこぼしを黙らせず WARN を残す。</p>
     *
     * <p>SQL 本数: チームの加盟 1、組織ごとにページ数 ×（フィード 1＋スナップショット 0〜1）、
     * 生存グループ 0〜1（グループ宛ての候補が現れたときに 1 回だけ）。1 ページに収まる限り告知の件数に比例しない。</p>
     *
     * @param teamId              閲覧中のチーム ID
     * @param allowedVisibilities 閲覧者が閲覧できる visibility 値の集合
     * @param limitPerOrg         1 組織あたりの最大件数（判定を通った後の件数）
     * @return 表示する組織告知（組織ごとにピン留め優先・新着順）
     */
    public List<AnnouncementFeedEntity> findVisibleOrgFeeds(Long teamId, Set<String> allowedVisibilities,
                                                            int limitPerOrg) {
        List<AnnouncementFeedEntity> visible = new ArrayList<>();
        if (teamId == null || allowedVisibilities == null || allowedVisibilities.isEmpty() || limitPerOrg <= 0) {
            return visible;
        }
        TeamContext ctx = loadContext(teamId);
        // チームが ACTIVE で加盟していない組織の告知は judge が必ず落とすので、読みに行かない（AC-E01・H25）
        for (Long orgId : ctx.activeOrgs()) {
            visible.addAll(findVisibleInOrg(ctx, orgId, allowedVisibilities, limitPerOrg));
        }
        return visible;
    }

    private List<AnnouncementFeedEntity> findVisibleInOrg(TeamContext ctx, Long orgId, Set<String> allowedVisibilities,
                                                          int limitPerOrg) {
        List<AnnouncementFeedEntity> picked = new ArrayList<>();
        // ページの間にピン留めが変わると、既に読んだ行が次のページにもう一度現れうる。ID で重複を除き、件数に数えない
        Set<Long> seen = new HashSet<>();
        OrgFeedCursor after = null;
        int scanned = 0;
        while (picked.size() < limitPerOrg) {
            if (scanned >= MAX_SCANNED_PER_ORG) {
                log.warn("組織告知の走査が上限 {} 行に達したため打ち切ります（teamId={}, orgId={}, 表示 {} 件）。"
                                + "これより古い宛先一致の告知はダッシュボードに出ません",
                        MAX_SCANNED_PER_ORG, ctx.teamId(), orgId, picked.size());
                break;
            }
            List<AnnouncementFeedEntity> page = feedQueryRepository.findOrgScopePageForTeamDashboard(
                    orgId, allowedVisibilities, ctx.teamId(), ctx.groupByOrg().get(orgId), after, PAGE_SIZE);
            scanned += page.size();
            if (page.isEmpty() && after != null && !feedRepository.existsById(after.feedId())) {
                // 位置の行が読み進める間に物理削除されると、それより後ろを辿れない。黙って終えず痕跡を残す
                log.warn("組織告知の読み進めの位置（feedId={}）が削除されたため打ち切ります（teamId={}, orgId={}, 表示 {} 件）",
                        after.feedId(), ctx.teamId(), orgId, picked.size());
                break;
            }
            List<AnnouncementFeedEntity> fresh = page.stream().filter(f -> seen.add(f.getId())).toList();
            Set<Long> matched = judge(ctx, fresh);
            for (AnnouncementFeedEntity feed : fresh) {
                if (picked.size() >= limitPerOrg) {
                    break;
                }
                if (matched.contains(feed.getId())) {
                    picked.add(feed);
                }
            }
            if (page.size() < PAGE_SIZE) {
                break;
            }
            after = OrgFeedCursor.of(page.get(page.size() - 1));
        }
        return picked;
    }

    /** 候補フィードのうち、チーム {@code teamId} のダッシュボードに表示するものの ID を返す。 */
    public Set<Long> matchingFeedIds(Long teamId, Collection<AnnouncementFeedEntity> candidates) {
        if (teamId == null || candidates == null || candidates.isEmpty()) {
            return new LinkedHashSet<>();
        }
        return judge(loadContext(teamId), candidates);
    }

    /** チームの ACTIVE な加盟（組織と所属グループ）を 1 回の SQL で読み、判定の文脈を作る。 */
    private TeamContext loadContext(Long teamId) {
        Map<Long, UUID> groupByOrg = new HashMap<>();
        Set<Long> activeOrgs = new LinkedHashSet<>();
        for (TeamOrgGroupAssignment a : membershipQueryService.findActiveOrgGroupAssignments(teamId)) {
            activeOrgs.add(a.organizationId());
            groupByOrg.put(a.organizationId(), a.groupId());
        }
        return new TeamContext(teamId, activeOrgs, groupByOrg);
    }

    /**
     * 表示判定の本体（§8.2。判定の意味の唯一の正）。候補のうち表示するものの ID を返す。
     *
     * <p>生存グループは文脈ごとに 1 回だけ読む（グループ宛ての候補が現れたときだけ）。スナップショットは
     * 呼び出しごとに、その候補のうちグループ宛てのフィードの範囲だけを 1 回で読む。</p>
     */
    private Set<Long> judge(TeamContext ctx, Collection<AnnouncementFeedEntity> candidates) {
        Set<Long> matched = new LinkedHashSet<>();
        Set<Long> activeOrgs = ctx.activeOrgs();
        if (candidates == null || candidates.isEmpty() || activeOrgs.isEmpty()) {
            return matched;
        }

        List<AnnouncementFeedEntity> groupFeeds = candidates.stream()
                .filter(f -> activeOrgs.contains(f.getScopeId()) && !hasTeamSelection(f) && isGroupAudience(f))
                .toList();
        Set<UUID> liveGroups = Set.of();
        Map<Long, Set<String>> snapshotGroupsByFeed = Map.of();
        if (!groupFeeds.isEmpty()) {
            liveGroups = ctx.liveGroups(orgTeamGroupService);
            snapshotGroupsByFeed = new HashMap<>();
            for (AnnouncementFeedGroupSnapshotEntity s : snapshotRepository.findByTeamIdAndFeedIdIn(
                    ctx.teamId(), groupFeeds.stream().map(AnnouncementFeedEntity::getId).toList())) {
                snapshotGroupsByFeed.computeIfAbsent(s.getFeedId(), k -> new HashSet<>()).add(s.getGroupId());
            }
        }

        for (AnnouncementFeedEntity feed : candidates) {
            if (!activeOrgs.contains(feed.getScopeId())) {
                continue;
            }
            if (judgeOne(feed, ctx.teamId(), ctx.groupByOrg().get(feed.getScopeId()), liveGroups,
                    snapshotGroupsByFeed.getOrDefault(feed.getId(), Set.of()))) {
                matched.add(feed.getId());
            }
        }
        return matched;
    }

    /** 宛先の指定がある告知か（チームを選ぶ・グループ宛て。全チーム宛て＝宛先の記録なしは false）。 */
    public static boolean isAudienceRestricted(AnnouncementFeedEntity feed) {
        return hasTeamSelection(feed) || isGroupAudience(feed);
    }

    /**
     * 1 件の告知が 1 つのチームを宛先に含むかの純関数（判定の意味の唯一の正。ダッシュボードの一覧・プレビュー・一括既読で共用する）。
     *
     * <p>呼び出し側が「チームが告知の組織に ACTIVE で加盟している（アーカイブ・論理削除を除く）」ことを確かめたうえで呼ぶ。
     * 全チーム宛て＝true、チームを選ぶ＝選ばれていれば true（グループの移動・削除に影響されない）、グループ宛て＝
     * 現在の所属グループ・未分類・スナップショットの OR。</p>
     *
     * @param currentGroup   チームの現在の所属グループ（未分類は null）
     * @param liveGroups     組織の生存グループ
     * @param snapshotGroups 送信時にこのチームが対象だったグループ ID（スナップショット）
     */
    static boolean judgeOne(AnnouncementFeedEntity feed, Long teamId, UUID currentGroup, Set<UUID> liveGroups,
                            Set<String> snapshotGroups) {
        Set<Long> selectedTeams = hasTeamSelection(feed) ? parseTeamSelection(feed) : null;
        return judgeOne(feed, selectedTeams, teamId, currentGroup, liveGroups, snapshotGroups);
    }

    /**
     * {@link #judgeOne(AnnouncementFeedEntity, Long, UUID, Set, Set)} の、チームの指定を解析済みで受ける版
     * （複数チームを照合するときに、告知1件につき1回だけ解析するため。AC-B10）。
     *
     * @param selectedTeams {@link #parseTeamSelection} の結果。「チームを選ぶ」でない告知は null
     */
    private static boolean judgeOne(AnnouncementFeedEntity feed, Set<Long> selectedTeams, Long teamId,
                                    UUID currentGroup, Set<UUID> liveGroups, Set<String> snapshotGroups) {
        if (selectedTeams != null) {
            // 不正な保存値は空集合（どのチームにも一致しない）。グループ宛て・全チーム宛てへは転じない
            return selectedTeams.contains(teamId);
        }
        if (isGroupAudience(feed)) {
            return matchesGroups(feed, currentGroup, liveGroups, snapshotGroups);
        }
        return true;
    }

    /**
     * 1 件の告知について、候補チームのうち宛先に含まれるチームの ID を返す（プレビューの宛先資格 Qa。ALIC-1 §2.7）。
     *
     * <p>SQL はチーム数に依らず、加盟とグループ 1 本・生存グループ 0〜1 本（グループ宛て時）・スナップショット 0〜1 本。</p>
     */
    public Set<Long> matchingTeams(AnnouncementFeedEntity feed, Collection<Long> teamIds) {
        if (feed == null || feed.getId() == null) {
            return new LinkedHashSet<>();
        }
        Set<Long> teams = new LinkedHashSet<>();
        matchingPairs(List.of(feed), teamIds).forEach((feedId, matched) -> teams.addAll(matched));
        return teams;
    }

    /**
     * 複数の告知について、候補チームのうち宛先に含まれるチームの ID を告知ごとに返す（一括既読 read-batch の判定。ALIC-1 §2.7）。
     *
     * <p>告知が属する組織ごとに SQL を発行する（read-batch は 1 組織のパス配下なので通常 1 組織）。
     * 告知の件数・チーム数に比例して SQL は増えない。宛先に含まれるチームが無い告知はキーに現れない。</p>
     *
     * @return 告知 ID → 宛先に含まれる候補チーム ID
     */
    public Map<Long, Set<Long>> matchingPairs(Collection<AnnouncementFeedEntity> feeds, Collection<Long> teamIds) {
        Map<Long, Set<Long>> result = new HashMap<>();
        if (feeds == null || feeds.isEmpty() || teamIds == null || teamIds.isEmpty()) {
            return result;
        }
        Map<Long, List<AnnouncementFeedEntity>> byOrg = new java.util.LinkedHashMap<>();
        for (AnnouncementFeedEntity feed : feeds) {
            if (feed != null && feed.getId() != null && feed.getScopeId() != null) {
                byOrg.computeIfAbsent(feed.getScopeId(), k -> new ArrayList<>()).add(feed);
            }
        }
        for (Map.Entry<Long, List<AnnouncementFeedEntity>> entry : byOrg.entrySet()) {
            Long orgId = entry.getKey();
            List<AnnouncementFeedEntity> orgFeeds = entry.getValue();
            Map<Long, UUID> groupByTeam = new HashMap<>();
            for (var a : membershipQueryService.findActiveTeamGroupAssignmentsIn(orgId, teamIds)) {
                groupByTeam.put(a.teamId(), a.groupId());
            }
            if (groupByTeam.isEmpty()) {
                continue;
            }
            List<AnnouncementFeedEntity> groupFeeds = orgFeeds.stream()
                    .filter(f -> !hasTeamSelection(f) && isGroupAudience(f)).toList();
            Set<UUID> liveGroups = Set.of();
            Map<Long, Map<Long, Set<String>>> snapshots = Map.of();
            if (!groupFeeds.isEmpty()) {
                liveGroups = orgTeamGroupService.findLiveGroupIds(List.of(orgId));
                snapshots = new HashMap<>();
                List<Long> feedIds = groupFeeds.stream().map(AnnouncementFeedEntity::getId).toList();
                for (int from = 0; from < feedIds.size(); from += SNAPSHOT_IN_CHUNK) {
                    List<Long> chunk = feedIds.subList(from, Math.min(feedIds.size(), from + SNAPSHOT_IN_CHUNK));
                    for (AnnouncementFeedGroupSnapshotEntity s
                            : snapshotRepository.findByTeamIdInAndFeedIdIn(groupByTeam.keySet(), chunk)) {
                        snapshots.computeIfAbsent(s.getFeedId(), k -> new HashMap<>())
                                .computeIfAbsent(s.getTeamId(), k -> new HashSet<>()).add(s.getGroupId());
                    }
                }
            }
            for (AnnouncementFeedEntity feed : orgFeeds) {
                // チームの指定は告知1件につき1回だけ解析する（チームごとの照合の内側で解析しない。AC-B10）
                Set<Long> selectedTeams = hasTeamSelection(feed) ? parseTeamSelection(feed) : null;
                for (Map.Entry<Long, UUID> team : groupByTeam.entrySet()) {
                    Set<String> snapshotGroups = snapshots.getOrDefault(feed.getId(), Map.of())
                            .getOrDefault(team.getKey(), Set.of());
                    if (judgeOne(feed, selectedTeams, team.getKey(), team.getValue(), liveGroups, snapshotGroups)) {
                        result.computeIfAbsent(feed.getId(), k -> new LinkedHashSet<>()).add(team.getKey());
                    }
                }
            }
        }
        return result;
    }

    /**
     * {@link #matchingPairs} の複数組織版（CMP-261231-1620。チームのダッシュボードの組織告知は、チームが加盟している複数の組織の
     * 告知が混ざる）。結果の意味は {@link #matchingPairs} と同じで、SQL は<b>組織の数にも告知・チームの数にも比例しない</b>
     * （加盟と所属グループ 1 本〔チーム 500 件ごと〕・生存グループ 0〜1 本・スナップショット 0〜1 本〔告知 500 件ごと〕）。
     *
     * <p>加盟の取得結果は (組織 ID, チーム ID, 所属グループ ID) の組で、告知ごとに<b>その告知の所有組織での</b>所属グループだけで
     * 照合する（同じチームが組織 A ではグループ g1、組織 B ではグループ g2 に属しうるため、他の組織での所属で一致させない）。
     * スナップショットも告知 ID で引くので組織をまたがない。1 組織用の {@link #matchingPairs} は変えない。</p>
     *
     * @return 告知 ID → 宛先に含まれる候補チーム ID
     */
    public Map<Long, Set<Long>> matchingPairsAcross(Collection<AnnouncementFeedEntity> feeds, Collection<Long> teamIds) {
        Map<Long, Set<Long>> result = new HashMap<>();
        if (feeds == null || feeds.isEmpty() || teamIds == null || teamIds.isEmpty()) {
            return result;
        }
        List<AnnouncementFeedEntity> targets = feeds.stream()
                .filter(f -> f != null && f.getId() != null && f.getScopeId() != null).toList();
        Set<Long> orgIds = new LinkedHashSet<>();
        targets.forEach(f -> orgIds.add(f.getScopeId()));
        if (orgIds.isEmpty()) {
            return result;
        }
        // 組織 ID → チーム ID → 所属グループ（その組織での所属。未分類は null）
        Map<Long, Map<Long, UUID>> groupByOrgTeam = new HashMap<>();
        for (var a : membershipQueryService.findActiveTeamGroupAssignmentsAcross(orgIds, teamIds)) {
            groupByOrgTeam.computeIfAbsent(a.organizationId(), k -> new HashMap<>()).put(a.teamId(), a.groupId());
        }
        if (groupByOrgTeam.isEmpty()) {
            return result;
        }
        List<AnnouncementFeedEntity> groupFeeds = targets.stream()
                .filter(f -> groupByOrgTeam.containsKey(f.getScopeId()) && !hasTeamSelection(f) && isGroupAudience(f))
                .toList();
        Set<UUID> liveGroups = Set.of();
        Map<Long, Map<Long, Set<String>>> snapshots = Map.of();
        if (!groupFeeds.isEmpty()) {
            Set<Long> groupOrgs = new LinkedHashSet<>();
            groupFeeds.forEach(f -> groupOrgs.add(f.getScopeId()));
            liveGroups = orgTeamGroupService.findLiveGroupIds(groupOrgs);
            Set<Long> teams = new LinkedHashSet<>();
            groupByOrgTeam.values().forEach(m -> teams.addAll(m.keySet()));
            snapshots = new HashMap<>();
            List<Long> feedIds = groupFeeds.stream().map(AnnouncementFeedEntity::getId).toList();
            for (int from = 0; from < feedIds.size(); from += SNAPSHOT_IN_CHUNK) {
                List<Long> chunk = feedIds.subList(from, Math.min(feedIds.size(), from + SNAPSHOT_IN_CHUNK));
                for (AnnouncementFeedGroupSnapshotEntity s : snapshotRepository.findByTeamIdInAndFeedIdIn(teams, chunk)) {
                    snapshots.computeIfAbsent(s.getFeedId(), k -> new HashMap<>())
                            .computeIfAbsent(s.getTeamId(), k -> new HashSet<>()).add(s.getGroupId());
                }
            }
        }
        for (AnnouncementFeedEntity feed : targets) {
            Map<Long, UUID> groupByTeam = groupByOrgTeam.getOrDefault(feed.getScopeId(), Map.of());
            if (groupByTeam.isEmpty()) {
                continue;
            }
            // チームの指定は告知1件につき1回だけ解析する（matchingPairs と同じ。AC-B10）
            Set<Long> selectedTeams = hasTeamSelection(feed) ? parseTeamSelection(feed) : null;
            for (Map.Entry<Long, UUID> team : groupByTeam.entrySet()) {
                Set<String> snapshotGroups = snapshots.getOrDefault(feed.getId(), Map.of())
                        .getOrDefault(team.getKey(), Set.of());
                if (judgeOne(feed, selectedTeams, team.getKey(), team.getValue(), liveGroups, snapshotGroups)) {
                    result.computeIfAbsent(feed.getId(), k -> new LinkedHashSet<>()).add(team.getKey());
                }
            }
        }
        return result;
    }

    /** スナップショット取得の IN 句 1 回あたりのフィード数。 */
    private static final int SNAPSHOT_IN_CHUNK = 500;

    private static boolean matchesGroups(AnnouncementFeedEntity feed, UUID currentGroup, Set<UUID> liveGroups,
                                         Set<String> snapshotGroupIds) {
        boolean currentLive = currentGroup != null && liveGroups.contains(currentGroup);
        if (currentLive) {
            if (parseGroupIds(feed.getTargetGroupIds()).contains(currentGroup.toString())) {
                return true;
            }
        } else if (Boolean.TRUE.equals(feed.getIncludeUnassigned())) {
            return true;
        }
        // スナップショット判定: 送信時の対象グループが今は削除済みのものだけ（生存グループは上の動的判定が正）
        for (String groupId : snapshotGroupIds) {
            if (!isLive(groupId, liveGroups)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLive(String groupId, Set<UUID> liveGroups) {
        try {
            return liveGroups.contains(UUID.fromString(groupId));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean hasTeamSelection(AnnouncementFeedEntity feed) {
        return isPresentJson(feed.getTargetTeamIds());
    }

    /** グループ宛て（target_group_ids・include_unassigned・target_audience のいずれかの記録を持つ）か。 */
    private static boolean isGroupAudience(AnnouncementFeedEntity feed) {
        return isPresentJson(feed.getTargetGroupIds())
                || Boolean.TRUE.equals(feed.getIncludeUnassigned())
                || isPresentJson(feed.getTargetAudience());
    }

    private static boolean isPresentJson(String json) {
        return json != null && !json.isBlank() && !"null".equals(json);
    }

    /**
     * 「チームを選ぶ」の保存値（{@code target_team_ids}）を厳密な JSON として解析し、選ばれたチーム ID の集合を返す
     * （CMP-261231-1134。呼び出し側が {@link #hasTeamSelection} を確かめてから呼ぶ）。
     *
     * <p>受けるのは JSON の配列で、要素がすべて次のどちらかのものだけ:</p>
     * <ul>
     *   <li>JSON の整数型で、正・long の範囲（保存の正規形。MySQL の JSON 列は {@code [1, 3]} のように空白入りで読み戻す）</li>
     *   <li>{@code Long.toString()} の正準形の文字列（{@code "3"}。先頭の 0・符号・空白・小数点を含むものは受けない）</li>
     * </ul>
     *
     * <p>それ以外（小数・指数・0・負数・long 超過・真偽値・null・入れ子・オブジェクト・配列でない値・壊れた JSON・
     * 配列の後に続く値）は、要素が1つでも当たれば<b>配列全体を不正</b>とし、空集合（どのチームにも一致しない）を返して
     * WARN を残す。不正でも「制限あり」のまま扱い、グループ宛て・全チーム宛てには転じない（閉じる側に倒す）。</p>
     */
    private static Set<Long> parseTeamSelection(AnnouncementFeedEntity feed) {
        String json = feed.getTargetTeamIds();
        JsonNode root;
        try {
            root = TEAM_IDS_READER.readTree(json);
        } catch (JsonProcessingException e) {
            return invalidTeamSelection(feed, "JSON として読めない");
        }
        if (root == null || !root.isArray()) {
            return invalidTeamSelection(feed, "JSON の配列ではない");
        }
        Set<Long> teams = new HashSet<>(Math.max(16, root.size() * 2));
        for (JsonNode element : root) {
            Long teamId = canonicalTeamId(element);
            if (teamId == null) {
                return invalidTeamSelection(feed, "正の long の整数・正準形の文字列でない要素を含む");
            }
            teams.add(teamId);
        }
        return teams;
    }

    /** 要素が受け入れる形ならチーム ID を、そうでなければ null を返す。 */
    private static Long canonicalTeamId(JsonNode element) {
        if (element.isIntegralNumber()) {
            if (!element.canConvertToLong()) {
                return null;
            }
            long value = element.longValue();
            return value > 0 ? value : null;
        }
        if (element.isTextual()) {
            String text = element.textValue();
            if (!CANONICAL_POSITIVE_LONG.matcher(text).matches()) {
                return null;
            }
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                // 19 桁で long を超えるもの
                return null;
            }
        }
        return null;
    }

    private static Set<Long> invalidTeamSelection(AnnouncementFeedEntity feed, String reason) {
        String json = feed.getTargetTeamIds();
        String shown = json.length() > WARN_VALUE_MAX_CHARS ? json.substring(0, WARN_VALUE_MAX_CHARS) + "…" : json;
        log.warn("target_team_ids が不正（{}）なため、どのチームにも一致しない宛先として扱います（feedId={}）: {}",
                reason, feed.getId(), shown);
        return Set.of();
    }

    private static Set<String> parseGroupIds(String json) {
        if (!isPresentJson(json)) {
            return Set.of();
        }
        try {
            return new HashSet<>(List.of(JSON.readValue(json, String[].class)));
        } catch (JsonProcessingException e) {
            // 壊れた記録は閉じる側（宛先なし）に倒す。握りつぶさず痕跡を残す
            log.warn("target_group_ids を読めないため宛先なしとして扱います: {}", json, e);
            return Set.of();
        }
    }

    /** 1 回の表示判定の文脈（チームの加盟・所属グループと、遅延して 1 回だけ読む生存グループ）。 */
    private static final class TeamContext {

        private final Long teamId;
        private final Set<Long> activeOrgs;
        private final Map<Long, UUID> groupByOrg;
        private Set<UUID> liveGroups;

        TeamContext(Long teamId, Set<Long> activeOrgs, Map<Long, UUID> groupByOrg) {
            this.teamId = teamId;
            this.activeOrgs = activeOrgs;
            this.groupByOrg = groupByOrg;
        }

        Long teamId() {
            return teamId;
        }

        Set<Long> activeOrgs() {
            return activeOrgs;
        }

        Map<Long, UUID> groupByOrg() {
            return groupByOrg;
        }

        Set<UUID> liveGroups(OrgTeamGroupService service) {
            if (liveGroups == null) {
                liveGroups = service.findLiveGroupIds(activeOrgs);
            }
            return liveGroups;
        }
    }
}
