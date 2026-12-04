package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostStatus;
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
import org.springframework.beans.factory.annotation.Qualifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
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

    private final BlogPostRepository postRepository;
    private final BlogPostRevisionRepository revisionRepository;
    private final CmsMapper cmsMapper;
    private final AccessControlService accessControlService;
    private final ContentVisibilityChecker contentVisibilityChecker;
    /** 業務ローカル時刻の壁時計（{@code ClockConfig#wallClock}）。published_at と同一の時間基準。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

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
     * <p>復元後の状態: 非公開（UNPUBLISHED）の記事は非公開のまま、それ以外は下書き（DRAFT）へ戻す
     * （CMP-261202-1047）。</p>
     */
    @Transactional
    public BlogPostResponse restoreRevision(Long postId, Long revisionId, Long userId) {
        BlogPostEntity entity = findPostOrThrow(postId);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        BlogPostRevisionEntity revision = revisionRepository.findById(revisionId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.REVISION_NOT_FOUND));
        if (!revision.getBlogPostId().equals(postId)) {
            // BOLA対策: revisionId が postId 配下でない越境アクセスは、存在秘匿のため不在と同一コードで404。
            throw new BusinessException(CmsErrorCode.REVISION_NOT_FOUND);
        }

        // 現在の状態をリビジョンとして保存
        saveRevision(entity, userId);

        // 復元
        entity.update(revision.getTitle(), entity.getSlug(), revision.getBody(),
                entity.getExcerpt(), entity.getCoverImageUrl(), entity.getVisibility(),
                entity.getPriority(), calculateReadingTime(revision.getBody()));
        // 復元した内容は未公開扱いに戻す。issue #2616 の回帰対策（AC-19）として
        // BlogPostEntity#unpublish が到来済みの published_at を破棄するため、
        // 復元で下書きに戻った記事が予約公開バッチに再公開されることはない。
        // 基準時刻はエンティティではなく Service が取る。published_at は JVM 既定ゾーン基準の
        // 壁時計で書かれるため、UTC 固定の既定 Clock ではなく wallClock を使う
        // （取り違えると JST 環境で 9 時間ずれ、到来済みの published_at を破棄し損ねる）。
        // CMP-261202-1047: 非公開（UNPUBLISHED）の記事は復元しても非公開のまま（公開日時も保つ）。公開面に出ないうえ
        // 予約公開バッチの対象でもないため、下書きへ戻す必要がない。下書きへ戻すと管理者の一覧からも消える。
        if (entity.getStatus() != PostStatus.UNPUBLISHED) {
            entity.unpublish(LocalDateTime.now(wallClock));
        }

        BlogPostEntity saved = postRepository.save(entity);
        log.info("リビジョン復元: postId={}, revisionId={}", postId, revisionId);
        return cmsMapper.toBlogPostResponse(saved);
    }

    /**
     * リビジョンを保存する。
     *
     * <p>10 版を超える場合は最古のリビジョンを物理削除する。
     * {@link BlogPostService#updatePost} からも呼び出されるため public で公開する
     * （他ドメインからの直接呼び出しは想定しない、ファサード越しに利用すること）。
     *
     * <p>このメソッドは {@link BlogPostService#updatePost} の {@code @Transactional} 内から
     * 呼ばれ、Spring の Self-Invocation 回避のために別 Bean を経由する。
     * 呼び出し元のトランザクションに参加するよう {@code Propagation.REQUIRED}（デフォルト）で動作する。
     */
    @Transactional
    public void saveRevision(BlogPostEntity entity, Long editorId) {
        long count = revisionRepository.countByBlogPostId(entity.getId());

        // 10版を超える場合は最古のリビジョンを削除
        if (count >= 10) {
            revisionRepository.findFirstByBlogPostIdOrderByRevisionNumberAsc(entity.getId())
                    .ifPresent(revisionRepository::delete);
        }

        BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder()
                .blogPostId(entity.getId())
                .revisionNumber((int) count + 1)
                .title(entity.getTitle())
                .body(entity.getBody())
                .editorId(editorId)
                .build();
        revisionRepository.save(revision);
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
