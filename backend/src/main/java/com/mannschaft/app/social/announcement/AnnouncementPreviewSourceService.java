package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.service.BulletinReadFacade;
import com.mannschaft.app.cms.service.BlogPostPreviewService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.ContentGateAccessService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.social.announcement.dto.AnnouncementPreviewResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.web.util.UriUtils;

/** 元ドメインの読取境界を使う。本文取得前の metadata には署名処理・業務更新を含めない。 */
@Service
@RequiredArgsConstructor
public class AnnouncementPreviewSourceService {
    private final BlogPostPreviewService blogPostService;
    private final BulletinReadFacade bulletinReadFacade;
    private final NameResolverService nameResolverService;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final ContentGateAccessService contentGateAccessService;

    Metadata metadata(AnnouncementFeedEntity feed, Long viewer) {
        assertProvisionedScope(feed);
        String slug = nameResolverService.resolveScopeSlug(feed.getScopeType().name(), feed.getScopeId());
        if (slug == null || slug.isBlank()) throw notFound();
        if (feed.getSourceType() == AnnouncementSourceType.BLOG_POST) {
            var source = blogPostService.getPreviewMetadata(feed.getSourceId(), viewer);
            assertScope(feed, source.scopeType(), source.scopeId());
            if (source.slug() == null || source.slug().isBlank()) throw notFound();
            return new Metadata(source.accessState(), source.slug(), slug, source.lockGate());
        }
        var source = bulletinReadFacade.getPreviewMetadata(feed.getSourceId(), viewer);
        assertScope(feed, source.scopeType(), source.scopeId());
        return new Metadata("FULL", null, slug, null);
    }

    /**
     * {@link #metadata} の委任版。閲覧者の組織での役割ではなく、宛先チームでの委任役割（"MEMBER" / "SUPPORTER"）で元コンテンツの
     * F00 を評価する（ALIC-1 §2.2）。課金・状態・所有スコープ照合は直属経路と共通。
     */
    Metadata metadataDelegated(AnnouncementFeedEntity feed, Long viewer, String delegatedRole) {
        assertProvisionedScope(feed);
        String slug = nameResolverService.resolveScopeSlug(feed.getScopeType().name(), feed.getScopeId());
        if (slug == null || slug.isBlank()) throw notFound();
        if (feed.getSourceType() == AnnouncementSourceType.BLOG_POST) {
            var source = blogPostService.getPreviewMetadataDelegated(feed.getSourceId(), viewer, delegatedRole);
            assertScope(feed, source.scopeType(), source.scopeId());
            if (source.slug() == null || source.slug().isBlank()) throw notFound();
            return new Metadata(source.accessState(), source.slug(), slug, source.lockGate());
        }
        var source = bulletinReadFacade.getPreviewMetadataDelegated(feed.getSourceId(), viewer, delegatedRole);
        assertScope(feed, source.scopeType(), source.scopeId());
        return new Metadata("FULL", null, slug, null);
    }

    /**
     * {@link #full} の委任版。元のページへの遷移先・添付は組織のメンバーだけが開けるので、<b>sourceUrl は null・添付は空</b>で返す
     * （画面は「元のページ・添付は組織のメンバーだけが開けます」と注記する）。
     */
    AnnouncementPreviewResponse fullDelegated(AnnouncementFeedEntity feed, Long viewer, String delegatedRole) {
        assertProvisionedScope(feed);
        if (feed.getSourceType() == AnnouncementSourceType.BLOG_POST) {
            var preview = blogPostService.getPreviewByIdDelegated(feed.getSourceId(), viewer,
                    feed.getScopeType().name(), feed.getScopeId(), delegatedRole);
            var body = preview.post();
            if ("LOCKED".equals(body.getAccessState())) return locked(feed, viewer, null, preview.lockGate());
            String slug = body.getContent().slug();
            if (slug == null || slug.isBlank()) throw notFound();
            return AnnouncementPreviewResponse.full(feed.getId(), feed.getScopeType(), feed.getScopeId(),
                    feed.getSourceType(), feed.getSourceId(), null, body, null, List.of());
        }
        var body = bulletinReadFacade.getThreadDelegated(ScopeType.valueOf(feed.getScopeType().name()),
                feed.getScopeId(), feed.getSourceId(), viewer, delegatedRole);
        return AnnouncementPreviewResponse.full(feed.getId(), feed.getScopeType(), feed.getScopeId(),
                feed.getSourceType(), feed.getSourceId(), null, null, body, List.of());
    }

    AnnouncementPreviewResponse full(AnnouncementFeedEntity feed, Long viewer, Metadata metadata) {
        assertProvisionedScope(feed);
        if (feed.getSourceType() == AnnouncementSourceType.BLOG_POST) {
            var preview = blogPostService.getPreviewById(feed.getSourceId(), viewer,
                    feed.getScopeType().name(), feed.getScopeId());
            var body = preview.post();
            // metadata の後に元ブログの課金状態が変わった（再判定で LOCKED）場合も、ロック表示を付けて返す
            if ("LOCKED".equals(body.getAccessState())) return locked(feed, viewer, null, preview.lockGate());
            String slug = body.getContent().slug();
            if (slug == null || slug.isBlank()) throw notFound();
            String url = "/blog/posts/" + encode(slug) + "?"
                    + (feed.getScopeType() == AnnouncementScopeType.TEAM ? "teamId=" : "organizationId=") + feed.getScopeId();
            return AnnouncementPreviewResponse.full(feed.getId(), feed.getScopeType(), feed.getScopeId(),
                    feed.getSourceType(), feed.getSourceId(), url, body, null, List.of());
        }
        var body = bulletinReadFacade.getThread(ScopeType.valueOf(feed.getScopeType().name()),
                feed.getScopeId(), feed.getSourceId(), viewer);
        String url = (feed.getScopeType() == AnnouncementScopeType.TEAM ? "/teams/" : "/organizations/")
                + encode(metadata.scopeSlug()) + "/bulletin?threadId=" + feed.getSourceId();
        return AnnouncementPreviewResponse.full(feed.getId(), feed.getScopeType(), feed.getScopeId(),
                feed.getSourceType(), feed.getSourceId(), url, null, body,
                bulletinReadFacade.listThreadAttachments(feed.getSourceId(), viewer));
    }

    private void assertProvisionedScope(AnnouncementFeedEntity feed) {
        if (isScopeDenied(feed)) throw notFound();
    }

    /**
     * 告知の所有スコープが本文を読ませない状態か（準備中、または論理削除された非アクティブな組織）。管理者・システム管理者も同じ。
     * プレビューの本文取得前の確認であり、組織告知の一覧も同じ判定を使って、プレビューが 404 になる組織の告知を出さない
     * （組織単位で 1 回の判定。告知の件数に比例しない）。
     */
    boolean isScopeDenied(AnnouncementFeedEntity feed) {
        if ((feed.getScopeType() == AnnouncementScopeType.TEAM && teamService.isProvisioned(feed.getScopeId()))
                || (feed.getScopeType() == AnnouncementScopeType.ORGANIZATION
                    && organizationService.isProvisioned(feed.getScopeId()))) return true;
        // 論理削除された（非アクティブな）組織の告知は、委任経路でも直属経路でも読ませない
        return feed.getScopeType() == AnnouncementScopeType.ORGANIZATION
                && !organizationService.isActiveOrganization(feed.getScopeId());
    }

    /**
     * {@link #isScopeDenied} の一括版（CMP-261231-1620）。告知の所有スコープの集合のうち、本文を読ませないもの（準備中のチーム・組織、
     * 論理削除された組織）を返す。組織・チームの数によらず、組織 1 本・チーム 1 本で判定する。
     */
    Set<ScopeKey> deniedScopes(Collection<ScopeKey> scopes) {
        if (scopes == null || scopes.isEmpty()) return Set.of();
        Set<Long> orgIds = new LinkedHashSet<>();
        Set<Long> teamIds = new LinkedHashSet<>();
        for (ScopeKey scope : scopes) {
            if (ORGANIZATION.equals(scope.scopeType())) orgIds.add(scope.scopeId());
            else if (TEAM.equals(scope.scopeType())) teamIds.add(scope.scopeId());
        }
        Set<ScopeKey> denied = new LinkedHashSet<>();
        if (!orgIds.isEmpty()) {
            organizationService.findProvisionedOrInactiveIds(orgIds).forEach(id -> denied.add(new ScopeKey(ORGANIZATION, id)));
        }
        if (!teamIds.isEmpty()) {
            teamService.findProvisionedIds(teamIds).forEach(id -> denied.add(new ScopeKey(TEAM, id)));
        }
        return denied;
    }

    /**
     * 告知ごとの元コンテンツ（ブログ・掲示板）の<b>元の判定</b>を一括で求める（CMP-261231-1620。単票の {@link #metadata}・
     * {@link #metadataDelegated} と同じ判定を、件数に比例しない SQL で行う）。告知自身の課金・所有スコープの準備中の判定は含めない
     * （呼び出し側 {@link AnnouncementSourceReadability} が行う）。
     *
     * <p>判定の順は単票と同じ: 直属の資格がある告知は閲覧者本人の役割で元の F00 を評価し、だめなら（または直属の資格が無ければ）
     * 委任の資格がある告知だけを委任役割で評価し直す。記事・スレッドの取得と元ブログの課金は ID の重複を除いて 1 回ずつ、
     * F00 は直属 1 組と委任役割（MEMBER・SUPPORTER）ごとに 1 組。所有スコープの照合は告知ごと（元の所有スコープが告知の
     * 所有スコープと違う・個人ブログは DENIED）。元ブログの課金が未充足の記事は、記事の所有スコープが {@code adminScopes} に
     * 含まれる（閲覧者がそのスコープの ADMIN）ときだけ素通しする（SYSTEM_ADMIN・DEPUTY_ADMIN・宛先チームの ADMIN は素通ししない）。</p>
     *
     * @param requests    元がブログ・掲示板の告知（他の種別は渡さない）
     * @param adminScopes 閲覧者が ADMIN である所有スコープ（呼び出し側が既に解いた役割から作る。ここでは役割を照会しない）
     * @return 告知 ID → FULL／LOCKED／DENIED
     */
    Map<Long, AnnouncementSourceReadability.SourceState> classifySources(
            List<AnnouncementSourceReadability.SourceRequest> requests, Long viewer, Set<ScopeKey> adminScopes) {
        Map<Long, AnnouncementSourceReadability.SourceState> result = new LinkedHashMap<>();
        if (requests == null || requests.isEmpty()) return result;
        List<AnnouncementSourceReadability.SourceRequest> blogs = requests.stream()
                .filter(r -> r.sourceType() == AnnouncementSourceType.BLOG_POST).toList();
        List<AnnouncementSourceReadability.SourceRequest> threads = requests.stream()
                .filter(r -> r.sourceType() == AnnouncementSourceType.BULLETIN_THREAD).toList();
        if (!blogs.isEmpty()) classifyBlogs(blogs, viewer, adminScopes, result);
        if (!threads.isEmpty()) classifyThreads(threads, viewer, result);
        return result;
    }

    private void classifyBlogs(List<AnnouncementSourceReadability.SourceRequest> requests, Long viewer,
                               Set<ScopeKey> adminScopes, Map<Long, AnnouncementSourceReadability.SourceState> result) {
        var batch = blogPostService.loadPreviewBatch(sourceIds(requests), viewer);
        if (batch.gateUnavailable()) {
            // 元ブログの課金の一括判定が失敗した: 元がブログの告知だけを出さない（fail-closed。掲示板の告知は巻き込まない）
            requests.forEach(r -> result.put(r.feedId(), AnnouncementSourceReadability.SourceState.DENIED));
            return;
        }
        Map<Long, ScopeKey> owners = new LinkedHashMap<>();
        batch.scopes().forEach((id, scope) -> owners.put(id, new ScopeKey(scope.scopeType(), scope.scopeId())));
        Set<Long> directReadable = blogPostService.filterPreviewReadable(batch, directIds(requests, owners));
        Map<String, Set<Long>> delegatedReadable = new LinkedHashMap<>();
        delegatedIds(requests, owners, directReadable).forEach((role, ids) ->
                delegatedReadable.put(role, blogPostService.filterPreviewReadableDelegated(batch, ids, role)));
        for (var r : requests) {
            if (!readable(r, owners, directReadable, delegatedReadable)) {
                result.put(r.feedId(), AnnouncementSourceReadability.SourceState.DENIED);
            } else if (batch.paywallSatisfied(r.sourceId()) || adminScopes.contains(owners.get(r.sourceId()))) {
                result.put(r.feedId(), AnnouncementSourceReadability.SourceState.FULL);
            } else {
                result.put(r.feedId(), AnnouncementSourceReadability.SourceState.LOCKED);
            }
        }
    }

    private void classifyThreads(List<AnnouncementSourceReadability.SourceRequest> requests, Long viewer,
                                 Map<Long, AnnouncementSourceReadability.SourceState> result) {
        Map<Long, ScopeKey> owners = new LinkedHashMap<>();
        bulletinReadFacade.findPreviewScopes(sourceIds(requests))
                .forEach((id, m) -> owners.put(id, new ScopeKey(m.scopeType(), m.scopeId())));
        Set<Long> direct = directIds(requests, owners);
        Set<Long> directReadable = direct.isEmpty() ? Set.of() : bulletinReadFacade.filterPreviewReadable(direct, viewer);
        Map<String, Set<Long>> delegatedReadable = new LinkedHashMap<>();
        delegatedIds(requests, owners, directReadable).forEach((role, ids) ->
                delegatedReadable.put(role, bulletinReadFacade.filterPreviewReadableDelegated(ids, viewer, role)));
        for (var r : requests) {
            result.put(r.feedId(), readable(r, owners, directReadable, delegatedReadable)
                    ? AnnouncementSourceReadability.SourceState.FULL : AnnouncementSourceReadability.SourceState.DENIED);
        }
    }

    private static Set<Long> sourceIds(List<AnnouncementSourceReadability.SourceRequest> requests) {
        Set<Long> ids = new LinkedHashSet<>();
        requests.forEach(r -> { if (r.sourceId() != null) ids.add(r.sourceId()); });
        return ids;
    }

    /** 告知の所有スコープと元の所有スコープが一致するか（単票の {@link #assertScope}）。 */
    private static boolean ownerMatches(AnnouncementSourceReadability.SourceRequest r, Map<Long, ScopeKey> owners) {
        ScopeKey owner = r.sourceId() == null ? null : owners.get(r.sourceId());
        return owner != null && owner.equals(r.feedScope());
    }

    /** 直属の資格で評価する元の ID（直属の資格があり、所有スコープが一致する告知の元）。 */
    private static Set<Long> directIds(List<AnnouncementSourceReadability.SourceRequest> requests,
                                       Map<Long, ScopeKey> owners) {
        Set<Long> ids = new LinkedHashSet<>();
        requests.stream().filter(r -> r.directAllowed() && ownerMatches(r, owners)).forEach(r -> ids.add(r.sourceId()));
        return ids;
    }

    /** 委任役割ごとに評価し直す元の ID（直属で読めなかった、または直属の資格が無い告知のうち、委任の資格があるもの）。 */
    private static Map<String, Set<Long>> delegatedIds(List<AnnouncementSourceReadability.SourceRequest> requests,
                                                       Map<Long, ScopeKey> owners, Set<Long> directReadable) {
        Map<String, Set<Long>> byRole = new LinkedHashMap<>();
        for (var r : requests) {
            if (r.delegatedRole() == null || !ownerMatches(r, owners)
                    || (r.directAllowed() && directReadable.contains(r.sourceId()))) {
                continue;
            }
            byRole.computeIfAbsent(r.delegatedRole(), k -> new LinkedHashSet<>()).add(r.sourceId());
        }
        return byRole;
    }

    private static boolean readable(AnnouncementSourceReadability.SourceRequest r, Map<Long, ScopeKey> owners,
                                    Set<Long> directReadable, Map<String, Set<Long>> delegatedReadable) {
        if (!ownerMatches(r, owners)) return false;
        if (r.directAllowed() && directReadable.contains(r.sourceId())) return true;
        return r.delegatedRole() != null
                && delegatedReadable.getOrDefault(r.delegatedRole(), Set.of()).contains(r.sourceId());
    }

    private static final String TEAM = "TEAM";
    private static final String ORGANIZATION = "ORGANIZATION";

    private static void assertScope(AnnouncementFeedEntity feed, String type, Long id) {
        if (!feed.getScopeType().name().equals(type) || !Objects.equals(feed.getScopeId(), id)) throw notFound();
    }
    private static String encode(String value) { return UriUtils.encodePathSegment(value, StandardCharsets.UTF_8); }
    private static BusinessException notFound() { return new BusinessException(AnnouncementErrorCode.ANNOUNCE_001); }

    /**
     * LOCKED の応答を、ロックしているゲート（お知らせ自体の ANNOUNCEMENT ゲート・元ブログの POST ゲート）の未充足項目の和集合と
     * 閲覧者の購入可否（payable）から組み立てる（CMP-261205-0005）。参照・本文・添付は返さない。
     *
     * <p>呼び出しは実在・可視・titleHidden=false の確定後に限る（応答の差が存在オラクルにならないよう、404 の判定は先に済ませる）。
     * 受益者判定のスコープはお知らせの所有スコープ（元コンテンツの所有スコープとの一致は確認済み）。</p>
     *
     * <p><b>事前条件（titleHidden）</b>: どちらのゲートも titleHidden=true であってはならない。titleHidden は呼び出し元が
     * 先に 404（{@code ANNOUNCE_001}）へ畳む決まりで（お知らせ側は {@link AnnouncementPreviewService}、元ブログ側は
     * {@code BlogPostPreviewService} の metadata）、ここへ来たら呼び出し元の不具合である。その場合は項目名・金額を
     * 一切載せずに {@link IllegalStateException}（500）で止める。404 に丸めると不具合が隠れ、ロック表示にすると隠すべき
     * 項目が漏れるため、どちらにもしない。</p>
     *
     * @param feedLockGate   お知らせ自体のゲートがロックしているときの判定（ロックしていなければ null）
     * @param sourceLockGate 元ブログのゲートがロックしているときの判定（ロックしていなければ null）
     * @throws IllegalStateException どちらかのゲートが titleHidden=true のとき（事前条件違反）
     */
    AnnouncementPreviewResponse locked(AnnouncementFeedEntity feed, Long viewer, GateCheckResponse feedLockGate,
                                       GateCheckResponse sourceLockGate) {
        if ((feedLockGate != null && feedLockGate.isTitleHidden())
                || (sourceLockGate != null && sourceLockGate.isTitleHidden())) {
            throw new IllegalStateException("titleHidden のゲートは 404 に畳んでから呼ぶこと（ロック表示に合成しない）");
        }
        var target = new ContentGateTarget(feed.getId(),
                feed.getScopeType() == AnnouncementScopeType.TEAM ? feed.getScopeId() : null,
                feed.getScopeType() == AnnouncementScopeType.ORGANIZATION ? feed.getScopeId() : null);
        List<GateCheckResponse> gates = new ArrayList<>(2);
        gates.add(feedLockGate);
        gates.add(sourceLockGate);
        return AnnouncementPreviewResponse.locked(feed.getId(), feed.getScopeType(), feed.getScopeId(),
                contentGateAccessService.describeLock(viewer, target, gates));
    }

    /**
     * @param lockGate 元ブログが LOCKED のときだけ、その POST ゲートの判定（掲示板・FULL は null）
     */
    public record Metadata(String accessState, String postSlug, String scopeSlug, GateCheckResponse lockGate) {}
}
