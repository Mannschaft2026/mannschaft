package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.CmsMapper;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.RevisionResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.BlogPostRevisionRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * ブログ記事リビジョンサービス。
 *
 * <p>リビジョン履歴の取得・復元、PUBLISHED 記事更新時の自動スナップショット保存を担当する。
 * リファクタリング第10弾で {@link BlogPostService} から分離。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogPostRevisionService {

    /** 記事ごとに保持するリビジョンの上限。 */
    static final int MAX_REVISIONS = 10;

    private final BlogPostRepository postRepository;
    private final BlogPostRevisionRepository revisionRepository;
    private final CmsMapper cmsMapper;
    private final AccessControlService accessControlService;
    private final ContentVisibilityChecker contentVisibilityChecker;

    /**
     * リビジョン一覧を取得する。
     *
     * <p>認可根治戦役 Wave3-B7: 従来は認可判定が皆無だった（記事の実存確認のみ）ため、
     * 非メンバーでも他人の記事のリビジョン履歴（下書き含む編集履歴）を閲覧できた。
     * {@link ContentVisibilityChecker#assertCanView} で {@code getById} と同一の
     * 可視性判定を適用する。閲覧不可は不存在 ID と同一の {@link CmsErrorCode#POST_NOT_FOUND}（404 CMS_001）に
     * 畳む（存在オラクル対策、{@link BlogPostViewAccessGuard}）。</p>
     */
    public List<RevisionResponse> listRevisions(Long postId) {
        findPostOrThrow(postId);
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        // 存在オラクル対策: 閲覧不可（他人の下書き等）も不存在 ID と同一の 404 CMS_001 に畳む。
        BlogPostViewAccessGuard.assertCanViewOrNotFound(contentVisibilityChecker, postId, viewerUserId);
        return cmsMapper.toRevisionResponseList(
                revisionRepository.findByBlogPostIdOrderByCreatedAtDesc(postId));
    }

    /**
     * リビジョンから復元する。
     *
     * <p>認可根治戦役 Wave3-B7: 2点の根治を行う。
     * ①書込認可: 投稿者本人 or スコープADMIN以外は、記事を閲覧できるなら403、閲覧できないなら不存在と同一の
     * 404 CMS_001（{@link BlogPostViewAccessGuard#assertWritableOrHide}。CMP-261125-2033 存在オラクル対策。
     * 記事の門が先に走るため、閲覧不可の記事では revisionId の存否に関わらず 404 CMS_001）。
     * ②BOLA是正: {@code revisionId} が {@code postId} 配下のリビジョンでない場合
     * （＝他記事のリビジョンIDを流用した越境アクセス）は、存在秘匿のため
     * 単純な不在と同一の {@link CmsErrorCode#REVISION_NOT_FOUND}（404）を返す。</p>
     *
     * <p>復元後の状態: 復元は題名・本文だけを選んだ版に戻す操作であり、どの状態でも status・published_at・
     * first_published_at を変えない（CMP-261206-2116。殿の裁可 2026-12-06。以前は UNPUBLISHED 以外を DRAFT へ
     * 戻しており、公開中の記事を古い版へ戻すだけで公開が止まっていた）。版の保存・version 加算・flush を
     * PUT（{@link BlogPostService#updatePost}）と同様に行う: 上書き前の版をリビジョンに保存し、version を必ず 1 進め、
     * flush して応答の audit.version を加算後の値にする。PUT と異なる点は 2 つ: ①リビジョンは記事の状態を問わず
     * 保存する（PUT は PUBLISHED のときだけ）。②本文媒体の紐付け（bindBodyMedia）と楽観ロック例外の CMS_009 への
     * 写像は通らない（記事行を FOR UPDATE で先に読むので並行更新との衝突は起きず、旧版本文の媒体はその版を
     * 保存した PUT の時点で紐付け済み）。</p>
     */
    @Transactional
    public BlogPostResponse restoreRevision(Long postId, Long revisionId, Long userId) {
        // 記事行を FOR UPDATE で読み、並行 PUT・復元と直列化する（リビジョン採番の衝突防止。CMP-261205-0530）。
        BlogPostEntity entity = postRepository.findForPublicationUpdate(postId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        BlogPostRevisionEntity revision = revisionRepository.findById(revisionId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.REVISION_NOT_FOUND));
        if (!revision.getBlogPostId().equals(postId)) {
            // BOLA対策: revisionId が postId 配下でない越境アクセスは、存在秘匿のため不在と同一コードで404。
            throw new BusinessException(CmsErrorCode.REVISION_NOT_FOUND);
        }

        // 現在の状態をリビジョンとして保存
        saveRevision(entity, userId);

        // 復元: 題名・本文だけを戻す。状態・公開日時（published_at・first_published_at）・slug・要約・カバー画像・
        // 公開範囲・優先度は変えない（CMP-261206-2116）。公開中の記事は公開のまま中身が入れ替わる（PUT と同じ扱い）。
        // 予約中の DRAFT（未来の published_at）も予約を保ち、予約日時に復元後の中身が公開される。
        entity.update(revision.getTitle(), entity.getSlug(), revision.getBody(),
                entity.getExcerpt(), entity.getCoverImageUrl(), entity.getVisibility(),
                entity.getPriority(), calculateReadingTime(revision.getBody()));
        // 今と同じ中身の版への復元でも version を必ず進める（PUT と同じ。entity が dirty にならないと加算されない）
        entity.forceVersionIncrement();

        BlogPostEntity saved = postRepository.save(entity);
        // flush して、応答の audit.version を加算後の値にする（編集画面が次の保存へ送る version になる）
        postRepository.flush();
        log.info("リビジョン復元: postId={}, revisionId={}", postId, revisionId);
        return cmsMapper.toBlogPostResponse(saved);
    }

    /**
     * リビジョンを保存する。
     *
     * <p>採番は記事内の最大番号+1（削除と独立）。10 版を超える分は古い順に物理削除する。
     *
     * <p><b>前提</b>: 呼び出し元が、同じトランザクションで記事行を {@code findForPublicationUpdate}（FOR UPDATE）で
     * 読んでいること（{@link BlogPostService#updatePost}・{@link #restoreRevision}）。これにより同一記事の保存が
     * 直列化され、最大番号の読み取りが先行コミットの版を見る。ロック無しで呼ぶと、並行保存が同じ番号を採って
     * 一意制約 {@code uq_bpr_post_revision} 違反になりうる。
     * {@link BlogPostService#updatePost} からも呼び出されるため public で公開する
     * （他ドメインからの直接呼び出しは想定しない、ファサード越しに利用すること）。
     *
     * <p>このメソッドは {@link BlogPostService#updatePost} の {@code @Transactional} 内から
     * 呼ばれ、Spring の Self-Invocation 回避のために別 Bean を経由する。
     * 呼び出し元のトランザクションに参加するよう {@code Propagation.REQUIRED}（デフォルト）で動作する。
     */
    @Transactional
    public void saveRevision(BlogPostEntity entity, Long editorId) {
        Long postId = entity.getId();
        // 番号は「件数+1」ではなく「最大番号+1」。古い版を削除して件数が上限で止まっても、番号は単調増加で衝突しない。
        int nextNumber = revisionRepository.findMaxRevisionNumberByBlogPostId(postId).orElse(0) + 1;
        revisionRepository.saveAndFlush(BlogPostRevisionEntity.builder()
                .blogPostId(postId)
                .revisionNumber(nextNumber)
                .title(entity.getTitle())
                .body(entity.getBody())
                .editorId(editorId)
                .build());

        // 上限を超えた古い版を削除（既に上限超過・番号欠番のデータがあっても新しい順に MAX_REVISIONS 件だけ残す）
        List<BlogPostRevisionEntity> newestFirst = revisionRepository.findByBlogPostIdOrderByRevisionNumberDesc(postId);
        if (newestFirst.size() > MAX_REVISIONS) {
            revisionRepository.deleteAll(newestFirst.subList(MAX_REVISIONS, newestFirst.size()));
        }
    }

    /**
     * 記事エンティティを取得する。存在しない場合は例外をスローする。
     */
    private BlogPostEntity findPostOrThrow(Long id) {
        return postRepository.findById(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
    }

    /**
     * 推定読了時間を算出する（日本語: 500文字/分、最小1分）。
     */
    private short calculateReadingTime(String body) {
        if (body == null || body.isEmpty()) {
            return 1;
        }
        int charCount = body.length();
        int minutes = (int) Math.ceil((double) charCount / 500);
        return (short) Math.max(1, minutes);
    }
}
