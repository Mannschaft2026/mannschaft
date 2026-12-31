package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * ダッシュボードの告知の元コンテンツ（ブログ・掲示板）の資格を、<b>本文プレビューと同じ判定で一括に</b>求める部品
 * （CMP-261231-1620・S7。F02.8 §10.3・F02.6 §4）。<b>トランザクションを持たず、{@code @Transactional} のクラス・メソッドからは
 * 呼ばない</b>（キャッシュなしの役割解決を含む {@link OrgAnnouncementAudienceAccess} を呼ぶため。ArchUnit F04）。
 *
 * <h2>2 つの判定</h2>
 * <ul>
 *   <li><b>元の判定</b>（{@link SourceState}）— 元コンテンツを閲覧者が直属→委任の順で読めるかと、元ブログの課金。告知自身の課金は
 *       含めない。FULL（読めて課金も満たす、または記事の所有スコープの ADMIN）／LOCKED（読めるが元ブログの課金が未充足）／
 *       DENIED（F00 で読めない・元ブログの課金 HIDDEN・所有スコープの不一致・個人ブログ・告知の所有スコープが準備中・論理削除・
 *       組織告知の資格なし）／NOT_APPLICABLE（元がブログ・掲示板以外。本文プレビューの対象外の種別は元の資格を見ない）。</li>
 *   <li><b>最終結果</b>（{@link FinalState}）— 元の判定と告知自身の課金の合成。規則は {@link #compose} の 1 か所だけに置き、
 *       ダッシュボード 2 本・組織一覧で別に書かない。</li>
 * </ul>
 *
 * <h2>判定の順（本文プレビュー {@link AnnouncementPreviewService} と同じ）</h2>
 * <ol>
 *   <li>告知の所有スコープが準備中・論理削除なら DENIED（スコープの集合で一括。{@link AnnouncementPreviewSourceService#deniedScopes}）。</li>
 *   <li>組織告知は {@link OrgAnnouncementAudienceAccess#evaluateAcross} で直属の資格 Qd・委任の資格 Qa を求める（直属の役割は
 *       呼び出し側が既に解いたものを受け取る）。どちらも無ければ DENIED。チーム告知は直属だけ（取得の条件で可視性は判定済み）。</li>
 *   <li>直属の資格があれば閲覧者本人の役割で元の F00、だめなら（または直属の資格が無ければ）委任役割で F00
 *       （{@link AnnouncementPreviewSourceService#classifySources}）。</li>
 *   <li>元ブログの課金: HIDDEN は管理者も DENIED、LOCKED は<b>記事の所有スコープの ADMIN だけ</b>素通し（DEPUTY_ADMIN・宛先チームの
 *       ADMIN・SYSTEM_ADMIN は素通ししない）。</li>
 * </ol>
 *
 * <p>委任の入口は {@link AnnouncementPreviewSourceService} を経由して呼ぶ（ArchUnit F02 の許可リストを変えない）。役割の照会・
 * SYSTEM_ADMIN の判定はここでは行わない（呼び出し側が既に解いた所有スコープ別の役割だけを使う）。SQL は告知の件数・組織の数に
 * 比例しない。</p>
 */
@Component
@RequiredArgsConstructor
public class AnnouncementSourceReadability {

    private final OrgAnnouncementAudienceAccess audienceAccess;
    private final AnnouncementPreviewSourceService previewSourceService;

    /** 元の判定（告知自身の課金は含めない）。 */
    public enum SourceState {
        /** 元を読めて、元ブログの課金も満たす（または記事の所有スコープの ADMIN）。 */
        FULL,
        /** 元を読めるが、元ブログの課金が未充足。 */
        LOCKED,
        /** 元を読めない（F00・元ブログの課金 HIDDEN・所有スコープの不一致・告知の資格なし等）。 */
        DENIED,
        /** 元がブログ・掲示板以外（本文プレビューの対象外の種別。元の資格を見ない）。 */
        NOT_APPLICABLE
    }

    /** 告知自身の課金（{@code ContentGateType.ANNOUNCEMENT}）の状態。 */
    public enum FeedGate {
        /** 題名も隠す（管理者も）。判定結果が無いときも fail-closed でこれ。 */
        HIDDEN,
        /** 本文を読めない（告知の所有スコープの ADMIN は素通し）。 */
        LOCKED,
        /** 課金なし・充足・告知の所有スコープの ADMIN。 */
        FULL;

        /**
         * 告知の課金の判定結果から状態を作る。
         *
         * @param ownerAdminBypass 閲覧者が告知の所有スコープの ADMIN か（宛先チームの ADMIN・SYSTEM_ADMIN は含めない）
         */
        public static FeedGate of(GateCheckResponse gate, boolean ownerAdminBypass) {
            if (gate == null || gate.isTitleHidden()) {
                return HIDDEN;
            }
            return gate.isAccessible() || ownerAdminBypass ? FULL : LOCKED;
        }
    }

    /** 最終結果（ダッシュボード・組織一覧に返す形）。 */
    public enum FinalState {
        /** 項目ごと出さない（題名も出さない）。 */
        OMIT,
        /** 題名だけ（{@code source_*}・抜粋・宛先の記録を返さない）。 */
        LOCKED,
        /** 今と同じ全項目。 */
        FULL
    }

    /**
     * 元の判定と告知自身の課金を合成する（合成の規則の唯一の置き場所）。
     * 告知 HIDDEN または元 DENIED → 出さない／告知 LOCKED または元 LOCKED → LOCKED／それ以外（両方 FULL、元が NOT_APPLICABLE）→ FULL。
     */
    public static FinalState compose(SourceState source, FeedGate feedGate) {
        if (feedGate == null || feedGate == FeedGate.HIDDEN || source == null || source == SourceState.DENIED) {
            return FinalState.OMIT;
        }
        if (feedGate == FeedGate.LOCKED || source == SourceState.LOCKED) {
            return FinalState.LOCKED;
        }
        return FinalState.FULL;
    }

    /** 元の判定の対象（本文プレビューの対象種別）か。 */
    public static boolean isPreviewSource(AnnouncementFeedEntity feed) {
        return feed != null && (feed.getSourceType() == AnnouncementSourceType.BLOG_POST
                || feed.getSourceType() == AnnouncementSourceType.BULLETIN_THREAD);
    }

    /**
     * ダッシュボードの告知（チーム告知・組織告知の混在可。複数の組織を含んでよい）の元の判定を一括で求める。
     *
     * @param feeds       判定する告知（取得の条件で告知の可視性・宛先は判定済み）
     * @param viewerId    閲覧者
     * @param directRoles 閲覧者の、告知の所有スコープでの直属の役割（キャッシュなし。呼び出し側が既に解いたもの）。
     *                    組織告知の Qd と、元ブログの課金の ADMIN 素通しに使う。対応に無いスコープは PUBLIC 扱い
     * @return 告知 ID → 元の判定（入力の全告知が現れる）
     */
    public Map<Long, SourceState> classify(List<AnnouncementFeedEntity> feeds, Long viewerId,
                                           Map<ScopeKey, ViewerRole> directRoles) {
        Map<Long, SourceState> result = new LinkedHashMap<>();
        if (feeds == null || feeds.isEmpty()) {
            return result;
        }
        Map<ScopeKey, ViewerRole> roles = directRoles == null ? Map.of() : directRoles;
        List<AnnouncementFeedEntity> targets = new ArrayList<>();
        for (AnnouncementFeedEntity feed : feeds) {
            if (feed == null || feed.getId() == null) {
                continue;
            }
            if (!isPreviewSource(feed)) {
                result.put(feed.getId(), SourceState.NOT_APPLICABLE);
            } else if (scopeOf(feed) == null || feed.getSourceId() == null) {
                result.put(feed.getId(), SourceState.DENIED);
            } else {
                targets.add(feed);
            }
        }
        if (targets.isEmpty()) {
            return result;
        }

        // 1) 告知の所有スコープが準備中・論理削除（本文プレビューの isScopeDenied と同じ。スコープの集合で一括）
        Set<ScopeKey> scopes = new LinkedHashSet<>();
        targets.forEach(feed -> scopes.add(scopeOf(feed)));
        Set<ScopeKey> deniedScopes = previewSourceService.deniedScopes(scopes);

        // 2) 組織告知の直属の資格 Qd・委任の資格 Qa（複数組織を一括。直属の役割は受け取ったものを使う）
        List<AnnouncementFeedEntity> orgFeeds = targets.stream()
                .filter(feed -> feed.getScopeType() == AnnouncementScopeType.ORGANIZATION
                        && !deniedScopes.contains(scopeOf(feed)))
                .toList();
        Map<Long, OrgAnnouncementAudienceAccess.Access> access = orgFeeds.isEmpty() ? Map.of()
                : audienceAccess.evaluateAcross(orgFeeds, viewerId, orgRoles(roles));

        List<SourceRequest> requests = new ArrayList<>();
        for (AnnouncementFeedEntity feed : targets) {
            ScopeKey scope = scopeOf(feed);
            if (deniedScopes.contains(scope)) {
                result.put(feed.getId(), SourceState.DENIED);
                continue;
            }
            if (feed.getScopeType() == AnnouncementScopeType.TEAM) {
                requests.add(new SourceRequest(feed.getId(), feed.getSourceType(), feed.getSourceId(), scope, true, null));
                continue;
            }
            OrgAnnouncementAudienceAccess.Access a = access.get(feed.getId());
            if (a == null || !a.allowed()) {
                // 組織告知を読む資格が無い（プレビューは 404）。結果に無い告知も fail-closed
                result.put(feed.getId(), SourceState.DENIED);
                continue;
            }
            requests.add(new SourceRequest(feed.getId(), feed.getSourceType(), feed.getSourceId(), scope,
                    a.directAllowed(), a.delegatedAllowed() ? a.delegatedRole() : null));
        }

        // 3) 元の F00（直属→委任）と元ブログの課金
        Map<Long, SourceState> sources = previewSourceService.classifySources(requests, viewerId, adminScopes(roles));
        for (SourceRequest request : requests) {
            // 結果に無い告知は評価不能として fail-closed
            result.put(request.feedId(), sources.getOrDefault(request.feedId(), SourceState.DENIED));
        }
        return result;
    }

    /** 閲覧者が ADMIN である所有スコープ（元ブログの課金の素通し。DEPUTY_ADMIN は含めない）。 */
    private static Set<ScopeKey> adminScopes(Map<ScopeKey, ViewerRole> roles) {
        Set<ScopeKey> admins = new LinkedHashSet<>();
        roles.forEach((scope, role) -> {
            if (role == ViewerRole.ADMIN) {
                admins.add(scope);
            }
        });
        return admins;
    }

    private static Map<Long, ViewerRole> orgRoles(Map<ScopeKey, ViewerRole> roles) {
        Map<Long, ViewerRole> byOrg = new LinkedHashMap<>();
        roles.forEach((scope, role) -> {
            if (ORGANIZATION.equals(scope.scopeType())) {
                byOrg.put(scope.scopeId(), role);
            }
        });
        return byOrg;
    }

    private static ScopeKey scopeOf(AnnouncementFeedEntity feed) {
        if (feed.getScopeType() == null || feed.getScopeId() == null) {
            return null;
        }
        return new ScopeKey(feed.getScopeType().name(), feed.getScopeId());
    }

    private static final String ORGANIZATION = "ORGANIZATION";

    /**
     * 元の判定の入力 1 件（告知ごと）。告知の一意制約は (所有スコープ, 元の種別, 元の ID) なので、同じ元を別の所有スコープの告知が
     * 参照しうる。所有スコープの照合と結果は告知ごとに持つ。
     *
     * @param feedScope     告知の所有スコープ（期待する元の所有スコープ）
     * @param directAllowed 直属の資格で元を評価するか
     * @param delegatedRole 委任の資格で評価し直すときの委任役割（"MEMBER" / "SUPPORTER"。資格なしは null）
     */
    record SourceRequest(Long feedId, AnnouncementSourceType sourceType, Long sourceId, ScopeKey feedScope,
                         boolean directAllowed, String delegatedRole) {
        SourceRequest {
            Objects.requireNonNull(feedId);
            Objects.requireNonNull(feedScope);
        }
    }
}
