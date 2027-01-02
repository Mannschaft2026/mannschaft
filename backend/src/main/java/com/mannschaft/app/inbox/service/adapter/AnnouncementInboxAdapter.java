package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.dashboard.service.RoleResolver;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.service.InboxDedupeKeyResolver;
import com.mannschaft.app.inbox.service.InboxItemContent;
import com.mannschaft.app.inbox.service.InboxItemRow;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxSourceAdapter;
import com.mannschaft.app.inbox.service.InboxSourceRows;
import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedRepository;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.AnnouncementContent;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.AnnouncementRow;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.ScopeAccess;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.AnnouncementSourcePublicationGuard;
import com.mannschaft.app.social.announcement.AnnouncementVisibility;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * F04.11 統合通知インボックス：ANNOUNCEMENT ソースアダプタ（F02.6/F02.8 announcement_feeds）。
 *
 * <p>本人の所属スコープ（チーム/組織）の有効なお知らせフィードを {@link AnnouncementInboxQueryService} で取得し
 * （可視性の条件はダッシュボードが使う {@code findByScope} と同じ定数）、既読有無を被せて統一の形へ正規化する
 * （読み取りのみ・書き込み越境なし＝CLAUDE.md 原則5）。
 * priority は {@code titleCache} の元コンテンツ優先度（URGENT/IMPORTANT/NORMAL）を写像する。
 * 設計書: 03_business_logic.md §2・01_data_model.md §3.2・04_security_operations.md §1.2。</p>
 *
 * <p><b>スコープ解決</b>: 本人のACTIVEな所属スコープの列挙を踏襲し、Inboxでは
 * {@code RoleResolver.resolveViewerRolesFresh} で最新ロールを一括解決する。
 * Dashboardの単件ロール解決と60秒キャッシュは維持する。閲覧者ロール → 可視 visibility 集合の変換は
 * {@link AnnouncementVisibility} の正準マッピングに委譲する（写経複製を排除し漏洩を根治）。</p>
 */
@Component
@RequiredArgsConstructor
public class AnnouncementInboxAdapter implements InboxSourceAdapter {

    private static final int GATE_BATCH_SIZE = 1000;

    private final MembershipScopeQueryService membershipScopeQueryService;
    private final RoleResolver roleResolver;
    private final AnnouncementInboxQueryService announcementInboxQueryService;
    private final AnnouncementFeedRepository announcementFeedRepository;
    private final InboxPriorityNormalizer priorityNormalizer;
    private final InboxDedupeKeyResolver dedupeKeyResolver;
    private final PaymentGateService paymentGateService;
    private final AnnouncementSourcePublicationGuard sourcePublication;

    @Override
    public InboxSourceType sourceType() {
        return InboxSourceType.ANNOUNCEMENT;
    }

    /** 上限は全スコープの合計に掛ける（課金の判定で隠れる分も数に入る）。 */
    @Override
    public InboxSourceRows fetchRows(Long userId, int maxItems) {
        List<ScopeAccess> scopes = accessibleScopes(userId);
        if (scopes.isEmpty()) {
            return new InboxSourceRows(List.of(), false);
        }
        List<AnnouncementRow> fetched = announcementInboxQueryService.findRows(scopes, maxItems + 1);
        List<AnnouncementRow> feeds = fetched.subList(0, Math.min(fetched.size(), maxItems));
        Map<Long, GateCheckResponse> gates = checkGates(userId, feeds.stream()
                .map(f -> target(f.id(), f.scopeType(), f.scopeId())).toList());
        List<AnnouncementRow> visible = feeds.stream().filter(f -> isListed(gates.get(f.id()))).toList();
        Set<Long> readIds = announcementInboxQueryService.findReadIds(userId,
                visible.stream().map(AnnouncementRow::id).toList());
        return new InboxSourceRows(
                visible.stream().map(f -> toRow(f, readIds.contains(f.id()), isLocked(gates.get(f.id())))).toList(),
                fetched.size() > maxItems);
    }

    /** 課金で読めないお知らせは、題名だけを返す（抜粋は返さない）。題名も秘匿のものは含めない。 */
    @Override
    public Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds) {
        List<AnnouncementContent> feeds =
                announcementInboxQueryService.findContents(accessibleScopes(userId), sourceIds);
        Map<Long, GateCheckResponse> gates = checkGates(userId, feeds.stream()
                .map(f -> target(f.id(), f.scopeType(), f.scopeId())).toList());
        return feeds.stream().filter(f -> isListed(gates.get(f.id())))
                .collect(Collectors.toMap(AnnouncementContent::id, f -> new InboxItemContent(
                        f.title(), isLocked(gates.get(f.id())) ? null : f.excerpt(), "/announcements/" + f.id())));
    }

    @Override
    public boolean isVisibleTo(Long userId, Long sourceId) {
        AnnouncementFeedEntity feed = announcementFeedRepository.findById(sourceId).orElse(null);
        if (feed == null) {
            return false;
        }
        // 一覧取得と同じ可視性ロジックの再利用: 失効・削除済みは不可視。
        if (feed.getSourceDeletedAt() != null) {
            return false;
        }
        if (feed.getExpiresAt() != null && !feed.getExpiresAt().isAfter(LocalDateTime.now())) {
            return false;
        }
        // 元のブログ・タイムライン投稿が公開済みでない（下書き・論理削除・不在）なら不可視（N9。一覧クエリと同じ定義）。
        if (!sourcePublication.isPublished(feed.getSourceType(), feed.getSourceId())) {
            return false;
        }
        // 当該 feed のスコープがユーザーの所属スコープに含まれ、かつ role の visibility 範囲に収まるか。
        Map<ScopeKey, String> scopeRole = resolveAccessibleScopes(userId);
        ScopeKey key = new ScopeKey(feed.getScopeType(), feed.getScopeId());
        if (!scopeRole.containsKey(key)) {
            // 未所属スコープ（IDOR）。
            return false;
        }
        String viewerRoleName = scopeRole.get(key);
        if (!AnnouncementVisibility.isVisibleTo(feed.getVisibility(), viewerRoleName)) {
            return false;
        }
        if ("ADMIN".equals(viewerRoleName) || "SYSTEM_ADMIN".equals(viewerRoleName)) {
            return true;
        }
        GateCheckResponse gate = paymentGateService == null ? null : paymentGateService.checkAccess(
                ContentGateType.ANNOUNCEMENT, feed.getId(), userId, targetOf(feed));
        return gate != null && (gate.isAccessible() || !gate.isTitleHidden());
    }

    // ─────────────────────────────────────────────────────────────────
    // スコープ解決（DashboardService 踏襲）
    // ─────────────────────────────────────────────────────────────────

    /**
     * 本人の所属スコープ（TEAM/ORGANIZATION）を列挙し、各スコープでの閲覧者ロール名を解決する。
     *
     * <p>値は {@link ViewerRole#name()}（SYSTEM_ADMIN/ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER/PUBLIC）。
     * 可視性集合への変換は {@link AnnouncementVisibility#allowedFor(String)} に集約しているため、
     * 本メソッドは「どのスコープを、どのロールで見ているか」だけを返す（写経複製の排除）。</p>
     *
     * <p>batch入口のスコープ種別は {@code "TEAM"}/{@code "ORGANIZATION"} 文字列であり、
     * {@link AnnouncementScopeType} から境界で変換する。</p>
     */
    private Map<ScopeKey, String> resolveAccessibleScopes(Long userId) {
        Map<ScopeKey, String> result = new LinkedHashMap<>();

        // チームスコープ（CMP-027: user_roles ∪ memberships の在籍チーム）
        for (Long teamId : membershipScopeQueryService.findActiveTeamIds(userId)) {
            ScopeKey key = new ScopeKey(AnnouncementScopeType.TEAM, teamId);
            if (result.containsKey(key)) {
                continue;
            }
            result.put(key, null);
        }

        // 組織スコープ（CMP-027: user_roles ∪ memberships の在籍組織）
        for (Long orgId : membershipScopeQueryService.findActiveOrganizationIds(userId)) {
            ScopeKey key = new ScopeKey(AnnouncementScopeType.ORGANIZATION, orgId);
            if (result.containsKey(key)) {
                continue;
            }
            result.put(key, null);
        }
        if (!result.isEmpty()) {
            var viewerScopes = result.keySet().stream()
                    .map(scope -> new com.mannschaft.app.common.visibility.ScopeKey(
                            scope.scopeType().name(), scope.scopeId()))
                    .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
            var viewerRoles = roleResolver.resolveViewerRolesFresh(userId, viewerScopes);
            result.replaceAll((scope, ignored) -> {
                ViewerRole role = viewerRoles.get(new com.mannschaft.app.common.visibility.ScopeKey(
                        scope.scopeType().name(), scope.scopeId()));
                return role == null ? null : role.name();
            });
        }
        return result;
    }

    private List<ScopeAccess> accessibleScopes(Long userId) {
        return resolveAccessibleScopes(userId).entrySet().stream()
                .map(e -> new ScopeAccess(e.getKey().scopeType(), e.getKey().scopeId(), e.getValue())).toList();
    }

    // ─────────────────────────────────────────────────────────────────
    // 課金の判定
    // ─────────────────────────────────────────────────────────────────

    /**
     * 課金の判定を {@link #GATE_BATCH_SIZE} 件ずつ行う。判定は SQL が失敗すると全件を「題名も秘匿」にするため、件数が多いだけで
     * 失敗してお知らせが黙って消えることがないよう、1 回に渡す件数を抑える。
     */
    private Map<Long, GateCheckResponse> checkGates(Long userId, List<ContentGateTarget> targets) {
        Map<Long, GateCheckResponse> results = new HashMap<>();
        for (int from = 0; from < targets.size(); from += GATE_BATCH_SIZE) {
            Map<Long, ContentGateTarget> chunk = targets.subList(from, Math.min(from + GATE_BATCH_SIZE, targets.size()))
                    .stream().collect(Collectors.toMap(ContentGateTarget::contentId, Function.identity()));
            results.putAll(paymentGateService.checkAccessBatch(
                    ContentGateType.ANNOUNCEMENT, chunk.keySet(), userId, chunk));
        }
        return results;
    }

    /** 受信箱に出すか（判定できなかったもの・題名も秘匿のものは出さない）。 */
    private static boolean isListed(GateCheckResponse gate) {
        return gate != null && !gate.isTitleHidden();
    }

    /** 題名だけを見せるか（課金で本文を読めない）。{@link #isListed} のものだけに使う。 */
    private static boolean isLocked(GateCheckResponse gate) {
        return !gate.isAccessible();
    }

    private static ContentGateTarget targetOf(AnnouncementFeedEntity feed) {
        return target(feed.getId(), feed.getScopeType(), feed.getScopeId());
    }

    private static ContentGateTarget target(Long feedId, AnnouncementScopeType scopeType, Long scopeId) {
        return scopeType == AnnouncementScopeType.TEAM
                ? new ContentGateTarget(feedId, scopeId, null)
                : new ContentGateTarget(feedId, null, scopeId);
    }

    /**
     * 名寄せ（Phase 3 ①）：feed は終端 sourceType + sourceId を保持するので正規化できる。
     * 正規化不能（ReferenceType 未マッピングの ADVERTISER_CAMPAIGN 等）と課金で読めないものは ANNOUNCEMENT_FEED:{feedId}
     * へフォールバックし畳まない（NOTIFICATION 側の "ANNOUNCEMENT:{id}" 自分自身キーとも衝突しない）。
     */
    private InboxItemRow toRow(AnnouncementRow feed, boolean read, boolean locked) {
        String selfKey = "ANNOUNCEMENT_FEED:" + feed.id();
        return new InboxItemRow(InboxSourceType.ANNOUNCEMENT, feed.id(),
                priorityNormalizer.normalize(InboxSourceType.ANNOUNCEMENT, feed.priority()), feed.createdAt(), read,
                feed.scopeType().name(), feed.scopeId(),
                locked ? selfKey : dedupeKeyResolver.canonicalRefOrSelf(feed.sourceType(), feed.sourceId(), selfKey),
                true);
    }

    /** スコープ識別キー（announcement_feeds の scope_type + scope_id）。 */
    private record ScopeKey(AnnouncementScopeType scopeType, Long scopeId) {
    }
}
