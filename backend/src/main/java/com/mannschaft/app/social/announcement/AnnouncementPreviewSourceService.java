package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.bulletin.service.BulletinReadFacade;
import com.mannschaft.app.cms.service.BlogPostPreviewService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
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
import java.util.List;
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
    private final AnnouncementWithdrawnAuthorIds withdrawnAuthorIds;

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
                feed.getSourceType(), feed.getSourceId(), null, null, hideWithdrawnAuthor(body), List.of());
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
                feed.getSourceType(), feed.getSourceId(), url, null, hideWithdrawnAuthor(body),
                bulletinReadFacade.listThreadAttachments(feed.getSourceId(), viewer));
    }

    /**
     * 掲示板の投稿者が退会者なら {@code author.id} を null にする（CMP-261218-1643）。本サービスは取引を持たないので、
     * ここでの照会は取引の外になる（掲示板の読取は Facade の中で閉じている）。掲示板本体の詳細 API は変えない。
     */
    private ThreadResponse hideWithdrawnAuthor(ThreadResponse body) {
        ThreadResponse.AuthorDto author = body.getAuthor();
        if (author == null || author.id() == null) {
            return body;
        }
        Set<Long> existing = withdrawnAuthorIds.existingAmong(List.of(author.id()));
        if (existing.contains(author.id())) {
            return body;
        }
        return body.toBuilder()
                .author(new ThreadResponse.AuthorDto(
                        null, author.displayName(), author.avatarUrl(), author.anonymous()))
                .build();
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
