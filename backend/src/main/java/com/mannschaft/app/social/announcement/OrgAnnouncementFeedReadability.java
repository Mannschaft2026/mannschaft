package com.mannschaft.app.social.announcement;

import com.mannschaft.app.cms.service.BlogPostPreviewService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 組織告知の一覧に出してよい行を、<b>本文プレビューが 404 にならない行だけ</b>に絞る（一覧 ⊆ 本文。CMP-261011-0035）。
 * <b>トランザクションを持たず、{@code @Transactional} のクラス・メソッドからは呼ばない</b>
 * （{@link OrgAnnouncementAudienceAccess} と同じ。ArchUnit F04）。
 *
 * <p>組織の一覧は<b>直属範囲（直属資格 Qd）だけ</b>で判定する（マスター裁可 ALIC-1 D08）。宛先チームの委任資格 Qa で
 * 読める告知は組織の一覧に加えない（チーム側の一覧に出る）。プレビューが読める告知のうち、Qd で読めるものは一覧に出て、
 * 一覧に出たものはプレビューで必ず読める。</p>
 *
 * <p>プレビュー（{@link AnnouncementPreviewService}）の直属経路と同じ判定を、取得行をまとめて行う。</p>
 * <ol>
 *   <li><b>所有スコープ</b> — 準備中・論理削除された組織は、管理者も含めて全員不可
 *       （{@link AnnouncementPreviewSourceService#isScopeDenied}。プレビューと共有。組織単位で 1 回）。</li>
 *   <li><b>告知の直属資格</b> — {@link OrgAnnouncementAudienceAccess#evaluateAll} の {@code directAllowed}
 *       （宛先条件と可視性）。</li>
 *   <li><b>元コンテンツの可視性</b> — 元がブログ・掲示板の告知は、閲覧者本人の役割で F00 を一括評価する。ブログはプレビューと
 *       同じ strict 課金の一括結果（{@link BlogPostPreviewService#filterPreviewReadable}。課金 HIDDEN は管理者も除外）、
 *       掲示板は {@link ContentVisibilityChecker#filterAccessible}。SQL 本数は告知の件数に比例しない。</li>
 * </ol>
 *
 * <p>元がブログ・掲示板以外の告知は、プレビューが 404 ではなく別のエラーになる種別であり、元コンテンツの可視性による絞り込みは
 * 行わない（直属資格だけで判定する）。</p>
 */
@Component
@RequiredArgsConstructor
public class OrgAnnouncementFeedReadability {

    private final OrgAnnouncementAudienceAccess audienceAccess;
    private final ContentVisibilityChecker visibilityChecker;
    private final BlogPostPreviewService blogPreviewService;
    private final AnnouncementPreviewSourceService previewSourceService;

    /**
     * 閲覧者が本文プレビューを開ける行のうち、直属範囲で読めるものだけを、入力の順序のまま返す。
     *
     * @param feeds    同じ組織の組織告知
     * @param viewerId 閲覧者
     */
    public List<AnnouncementFeedEntity> filterReadable(List<AnnouncementFeedEntity> feeds, Long viewerId) {
        return classifyReadable(feeds, viewerId).feeds();
    }

    /**
     * {@link #filterReadable} と同じ行（同じ SQL）を返し、あわせて行ごとの<b>元の判定</b>
     * （{@link AnnouncementSourceReadability.SourceState}。直属の資格だけで求める）を返す（CMP-261231-1620 AC-1620-15）。
     * 元ブログの課金が未充足の行は LOCKED（記事の所有スコープ＝この組織の ADMIN だけ素通し）。呼び出し側は告知自身の課金と
     * {@link AnnouncementSourceReadability#compose} で合成し、LOCKED の行は抜粋・元の ID を返さない（一覧の件数・未読は変えない）。
     */
    public ReadableFeeds classifyReadable(List<AnnouncementFeedEntity> feeds, Long viewerId) {
        if (feeds == null || feeds.isEmpty()) {
            return new ReadableFeeds(List.of(), Map.of());
        }
        // 準備中・論理削除された組織は、プレビューが管理者も含めて 404 にする。一覧も同じ判定で空にする（組織単位で 1 回）
        if (previewSourceService.isScopeDenied(feeds.get(0))) {
            return new ReadableFeeds(List.of(), Map.of());
        }
        Map<Long, OrgAnnouncementAudienceAccess.Access> access = audienceAccess.evaluateAll(feeds, viewerId);
        // 同じ組織の告知（一覧は 1 組織ずつ）。組織が複数混じる入力は想定しない
        Long orgId = feeds.get(0).getScopeId();

        Map<ReferenceType, Set<Long>> sourceIds = new HashMap<>();
        for (AnnouncementFeedEntity feed : feeds) {
            OrgAnnouncementAudienceAccess.Access a = access.get(feed.getId());
            ReferenceType type = referenceTypeOf(feed);
            if (a != null && a.directAllowed() && type != null && feed.getSourceId() != null) {
                sourceIds.computeIfAbsent(type, k -> new HashSet<>()).add(feed.getSourceId());
            }
        }
        // 元がブログの記事はプレビューと同じ strict 課金（HIDDEN は管理者でも除外）で、掲示板は F00 で一括評価する。
        // ブログは読める記事ごとに課金が満たされているかも同じ SQL で受け取る（元ブログ LOCKED の行の抜粋を伏せるため）
        Map<Long, Boolean> blogPaywall = new HashMap<>();
        Map<ReferenceType, Set<Long>> sourceReadable = new HashMap<>();
        sourceIds.forEach((type, ids) -> {
            if (type == ReferenceType.BLOG_POST) {
                blogPaywall.putAll(blogPreviewService.classifyPreviewReadable(ids, viewerId, orgId));
                sourceReadable.put(type, blogPaywall.keySet());
            } else {
                sourceReadable.put(type, visibilityChecker.filterAccessible(type, ids, viewerId));
            }
        });

        List<AnnouncementFeedEntity> readable = new ArrayList<>();
        Map<Long, AnnouncementSourceReadability.SourceState> states = new HashMap<>();
        for (AnnouncementFeedEntity feed : feeds) {
            OrgAnnouncementAudienceAccess.Access a = access.get(feed.getId());
            // 結果に含まれない ID は不許可（fail-closed）
            if (a == null || !a.directAllowed()) {
                continue;
            }
            ReferenceType type = referenceTypeOf(feed);
            if (type == null) {
                readable.add(feed);
                states.put(feed.getId(), AnnouncementSourceReadability.SourceState.NOT_APPLICABLE);
            } else if (sourceReadable.getOrDefault(type, Set.of()).contains(feed.getSourceId())) {
                readable.add(feed);
                // 元ブログの課金の素通しは記事の所有スコープ（この組織）の ADMIN だけ（DEPUTY_ADMIN・SYSTEM_ADMIN は素通ししない）
                boolean lockedBlog = type == ReferenceType.BLOG_POST
                        && !Boolean.TRUE.equals(blogPaywall.get(feed.getSourceId()))
                        && a.directRole() != com.mannschaft.app.dashboard.ViewerRole.ADMIN;
                states.put(feed.getId(), lockedBlog ? AnnouncementSourceReadability.SourceState.LOCKED
                        : AnnouncementSourceReadability.SourceState.FULL);
            }
        }
        return new ReadableFeeds(readable, states);
    }

    /**
     * 一覧に出してよい行と、その行ごとの元の判定（FULL／LOCKED／NOT_APPLICABLE）。
     *
     * @param feeds        一覧に出してよい行（入力の順序のまま）
     * @param sourceStates 告知 ID → 元の判定（{@code feeds} の全行が現れる）
     */
    public record ReadableFeeds(List<AnnouncementFeedEntity> feeds,
                                Map<Long, AnnouncementSourceReadability.SourceState> sourceStates) {
    }

    /** 元コンテンツの F00 種別。プレビューが本文を返す種別（ブログ・掲示板）以外は null。 */
    private static ReferenceType referenceTypeOf(AnnouncementFeedEntity feed) {
        if (feed.getSourceType() == AnnouncementSourceType.BLOG_POST) {
            return ReferenceType.BLOG_POST;
        }
        if (feed.getSourceType() == AnnouncementSourceType.BULLETIN_THREAD) {
            return ReferenceType.BULLETIN_THREAD;
        }
        return null;
    }
}
