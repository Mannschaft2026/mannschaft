package com.mannschaft.app.cms.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogMediaUploadUrlRequest;
import com.mannschaft.app.cms.dto.BlogMediaUploadUrlResponse;
import com.mannschaft.app.cms.entity.BlogMediaUploadEntity;
import com.mannschaft.app.cms.repository.BlogMediaUploadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaExceededException;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.files.dto.StartMultipartUploadRequest;
import com.mannschaft.app.files.dto.StartMultipartUploadResponse;
import com.mannschaft.app.files.service.MultipartUploadService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * ブログメディア（画像・動画）アップロード管理サービス。
 * IMAGE → Presigned PUT URL（単発）を発行する。
 * VIDEO → Multipart Upload を開始し uploadId を返す。
 * 孤立メディアの日次クリーンアップも担う。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlogMediaService {

    // ==================== 定数 ====================

    /** 許可する画像 MIME タイプ */
    private static final Set<String> ALLOWED_IMAGE_TYPES = Set.of(
            "image/jpeg", "image/png", "image/webp", "image/gif", "image/heic"
    );

    /** 許可する動画 MIME タイプ */
    private static final Set<String> ALLOWED_VIDEO_TYPES = Set.of(
            "video/mp4", "video/webm", "video/quicktime"
    );

    /** IMAGE 単発 PUT の上限サイズ（100MB） */
    private static final long SINGLE_UPLOAD_MAX_BYTES = 100L * 1024 * 1024;

    /** VIDEO のアップロード上限サイズ（1GB） */
    private static final long VIDEO_MAX_BYTES = 1024L * 1024 * 1024;

    /** 1 記事あたりの動画上限本数 */
    private static final int MAX_VIDEO_PER_POST = 3;

    /** 1 記事あたりの画像上限枚数 */
    private static final int MAX_IMAGE_PER_POST = 30;

    /** Multipart 推奨パートサイズ（10MB） */
    private static final long RECOMMENDED_PART_SIZE = 10L * 1024 * 1024;

    /** Presigned PUT URL の有効期限 */
    private static final Duration IMAGE_UPLOAD_TTL = Duration.ofSeconds(600);

    /** Presigned URL の有効秒数（レスポンス用） */
    private static final int IMAGE_UPLOAD_TTL_SECONDS = 600;

    /** R2 オブジェクトキープレフィックステンプレート: blog/{scopeType}/{scopeId}/ */
    private static final String BLOG_PREFIX_TEMPLATE = "blog/%s/%d/";

    /** F13 Phase 4-δ: storage_usage_logs.reference_type に記録するテーブル名。 */
    static final String REFERENCE_TYPE = "blog_media_uploads";

    // ==================== 依存 ====================

    private final R2StorageService r2StorageService;
    private final MultipartUploadService multipartUploadService;
    private final BlogMediaUploadRepository blogMediaUploadRepository;
    /** F13 Phase 4-δ: 統合ストレージクォータサービス。 */
    private final StorageQuotaService storageQuotaService;
    /** Issue #2601: 1 件処理を REQUIRES_NEW 独立トランザクションで実行する Bean。 */
    private final BlogMediaOrphanCleanupRunner orphanCleanupRunner;
    private final BlogMediaAclService mediaAclService;
    private final com.mannschaft.app.common.storage.acl.StorageAclService storageAclService;

    // ==================== 公開メソッド ====================

    /**
     * ブログ記事本文に埋め込むメディアのアップロード URL を発行する。
     * IMAGE → Presigned PUT URL（単発）を発行する。
     * VIDEO → Multipart Upload を開始し uploadId を返す。
     *
     * <p><b>F13 Phase 4-δ</b>: アップロード URL 発行前に {@link StorageQuotaService#checkQuota} で
     * クォータを確認する。超過時は {@link CmsErrorCode#MEDIA_QUOTA_EXCEEDED} をスローする。</p>
     *
     * @param uploaderId アップロードを行うユーザー ID
     * @param req        リクエスト情報
     * @return アップロード URL 発行レスポンス
     */
    @Transactional
    public BlogMediaUploadUrlResponse generateUploadUrl(Long uploaderId, BlogMediaUploadUrlRequest req) {
        var actualScope = mediaAclService.resolveUploadScope(uploaderId, req);
        validateRequest(req);

        // F13 Phase 4-δ: 統合クォータチェック（presign 前）
        StorageScopeType scopeType = actualScope.scopeType();
        try {
            storageQuotaService.checkQuota(scopeType, req.getScopeId(), req.getFileSize());
        } catch (StorageQuotaExceededException e) {
            log.info("ブログメディアのクォータ超過: uploaderId={}, scope={}/{}, requested={}",
                    uploaderId, scopeType, req.getScopeId(), e.getRequestedBytes());
            throw new BusinessException(CmsErrorCode.MEDIA_QUOTA_EXCEEDED, e);
        }

        String prefix = String.format(BLOG_PREFIX_TEMPLATE, req.getScopeType().toUpperCase(), req.getScopeId());

        if ("IMAGE".equals(req.getMediaType())) {
            return handleImageUpload(uploaderId, req, prefix, scopeType);
        } else {
            return handleVideoUpload(uploaderId, req, prefix, scopeType);
        }
    }

    /**
     * 孤立メディアのクリーンアップ（日次バッチ）。
     * blog_post_id IS NULL かつ 72 時間以上経過したレコードを R2 から削除して物理削除する。
     *
     * <p><b>F13 Phase 4-δ</b>: R2 削除成功後に {@link StorageQuotaService#recordDeletion} で
     * 使用量を減算する。s3Key のプレフィックス（{@code blog/{SCOPE_TYPE}/{SCOPE_ID}/}）から
     * スコープを復元する。スコープ解析に失敗した場合は警告ログのみで減算をスキップする。</p>
     *
     * <p><b>使用量減算は「この実行が実際に削除した行」に対してのみ行う（claim-then-act）。</b>
     * 使用量の更新は read-modify-write（現在値を読んで差分を適用して書き戻す）であり、
     * 同じ孤立行を 2 つの実行が処理すると同じ容量が 2 回引かれて {@code used_bytes} が過少になる。
     * 過少になったクォータは以後の上限判定を誤らせ、ドリフト検出バッチが走るまで是正されない。
     * {@code @SchedulerLock} は同時実行を減らすが、ロック期限切れや手動起動との競合まで塞ぐものではなく、
     * また「冪等である」ことは「同時に走らない」ことを意味しない。
     * そこで減算の前に {@link BlogMediaUploadRepository#deleteOrphanById} で行を<b>先に確保</b>し、
     * 1 行削除できた実行だけが減算する。条件付き DELETE は行ロックで直列化されるため、
     * 同じ行に対して 2 回目以降は 0 行となり、二重減算が構造的に起こり得なくなる。</p>
     *
     * <p><b>Issue #2601</b>: 1 件の処理（行の確保 → R2 削除 → 使用量減算）は
     * {@link BlogMediaOrphanCleanupRunner#cleanupOne} に {@code REQUIRES_NEW} の独立トランザクションで
     * 委譲する。R2 削除は取り消せない外部操作であり、本メソッド全体を単一トランザクションに包むと
     * 途中の 1 件で例外が発生した際にロールバックで DB 行が復活する一方、既に削除済みの R2 オブジェクトは
     * 戻らず実体の無い行が残ってしまう。本メソッド自体は対象一覧の読み取りのみのため
     * {@code @Transactional} を付けない。</p>
     *
     * <p>1 件の呼び出し自体も try で囲む。想定外の例外で 1 件が失敗してもバッチ全体を止めない。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。孤立ブログメディアの物理削除であり、再開後に同じ条件で拾い直せる。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @BatchEndpoint(name = "cms-blog-media-orphan-cleanup", description = "72 時間以上孤立した blog メディアを毎日 02:00 に R2 から物理削除する")
    @Scheduled(cron = "0 0 2 * * *")
    // 起動間隔は日次 02:00。処理量は「72 時間以内に孤立したメディア」に限られるが、1 件ごとに R2 削除 2 回（本体・サムネ）
    // が走るため最悪ケースを 1 件 1 秒 × 数千件と見積もり 1 時間を上限とする。
    @SchedulerLock(name = "cmsBlogMediaOrphanCleanup", lockAtLeastFor = "PT1M", lockAtMostFor = "PT1H")
    public void cleanupOrphanMedia() {
        LocalDateTime cutoff = LocalDateTime.now().minusHours(72);
        List<BlogMediaUploadEntity> orphans = blogMediaUploadRepository
                .findByBlogPostIdIsNullAndCreatedAtBefore(cutoff);

        int deletedCount = 0;
        int r2FailureCount = 0;
        for (BlogMediaUploadEntity orphan : orphans) {
            try {
                BlogMediaOrphanCleanupRunner.OrphanCleanupResult result =
                        orphanCleanupRunner.cleanupOne(orphan, this::resolveScopeFromKey);
                if (result.claimed()) {
                    deletedCount++;
                    if (result.r2DeleteFailed()) {
                        r2FailureCount++;
                    }
                } else {
                    log.debug("孤立メディアは別実行が処理済みのためスキップ: mediaId={}", orphan.getId());
                }
            } catch (Exception e) {
                // 個別メディアの失敗でバッチ全体を停止しない
                log.error("孤立メディアのクリーンアップに失敗しました: mediaId={}", orphan.getId(), e);
            }
        }

        log.info("孤立メディアのクリーンアップ完了: 対象={}件, 本実行が削除={}件, R2削除失敗={}件",
                orphans.size(), deletedCount, r2FailureCount);
    }

    /**
     * R2 キー（{@code blog/{SCOPE_TYPE}/{SCOPE_ID}/...}）からスコープを復元する。
     *
     * @param s3Key R2 オブジェクトキー
     * @return スコープ情報（解析失敗時は空）
     */
    private java.util.Optional<ScopeResolution> resolveScopeFromKey(String s3Key) {
        // blog/{SCOPE_TYPE}/{SCOPE_ID}/... 形式を解析
        if (s3Key == null || !s3Key.startsWith("blog/")) {
            log.warn("ブログメディア削除: s3Key のフォーマットが不正のためクォータ減算をスキップ: key={}", s3Key);
            return java.util.Optional.empty();
        }
        String[] parts = s3Key.split("/");
        if (parts.length < 3) {
            log.warn("ブログメディア削除: s3Key のセグメント数が不足のためクォータ減算をスキップ: key={}", s3Key);
            return java.util.Optional.empty();
        }
        try {
            StorageScopeType scopeType = StorageScopeType.valueOf(parts[1]);
            Long scopeId = Long.parseLong(parts[2]);
            return java.util.Optional.of(new ScopeResolution(scopeType, scopeId));
        } catch (IllegalArgumentException e) {
            log.warn("ブログメディア削除: s3Key のスコープ解析に失敗したためクォータ減算をスキップ: key={}", s3Key);
            return java.util.Optional.empty();
        }
    }

    /**
     * ストレージスコープの解決結果。
     */
    public record ScopeResolution(StorageScopeType scopeType, Long scopeId) {}

    // ==================== プライベートメソッド ====================

    /**
     * リクエストのバリデーションを行う。
     * MIME タイプ・サイズ・記事あたり枚数／本数を検証する。
     *
     * @param req リクエスト
     */
    private void validateRequest(BlogMediaUploadUrlRequest req) {
        if ("IMAGE".equals(req.getMediaType())) {
            if (!ALLOWED_IMAGE_TYPES.contains(req.getContentType())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "サポートされていない画像形式です: " + req.getContentType());
            }
            if (req.getFileSize() > SINGLE_UPLOAD_MAX_BYTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "画像サイズが上限（100MB）を超えています");
            }
            // 記事あたりの画像枚数上限チェック
            if (req.getBlogPostId() != null) {
                int count = blogMediaUploadRepository.countByBlogPostIdAndMediaType(
                        req.getBlogPostId(), "IMAGE");
                if (count >= MAX_IMAGE_PER_POST) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "1記事あたりの画像上限（" + MAX_IMAGE_PER_POST + "枚）を超えています");
                }
            }
        } else if ("VIDEO".equals(req.getMediaType())) {
            if (!ALLOWED_VIDEO_TYPES.contains(req.getContentType())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "サポートされていない動画形式です: " + req.getContentType());
            }
            if (req.getFileSize() > VIDEO_MAX_BYTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "動画サイズが上限（1GB）を超えています。大容量動画はファイル共有機能をご利用ください");
            }
            // 記事あたりの動画本数上限チェック
            if (req.getBlogPostId() != null) {
                int count = blogMediaUploadRepository.countByBlogPostIdAndMediaType(
                        req.getBlogPostId(), "VIDEO");
                if (count >= MAX_VIDEO_PER_POST) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                            "1記事あたりの動画上限（" + MAX_VIDEO_PER_POST + "本）を超えています");
                }
            }
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "mediaType は IMAGE または VIDEO を指定してください");
        }
    }

    /**
     * 画像アップロード URL 発行処理。
     * R2 の Presigned PUT URL を発行し、blog_media_uploads に INSERT する。
     *
     * <p><b>F13 Phase 4-δ</b>: 使用量の加算は発行時には行わず、{@link #confirmImageUpload} で R2 の実在とサイズを
     * 確かめた後に {@link StorageQuotaService#recordUploadWithinQuota} で行う（CMP-261217-0206）。</p>
     *
     * @param uploaderId アップロードを行うユーザー ID
     * @param req        リクエスト情報
     * @param prefix     R2 オブジェクトキープレフィックス
     * @param scopeType  解決済みストレージスコープ種別
     * @return レスポンス（uploadUrl, expiresIn を設定。uploadId は null）
     */
    private BlogMediaUploadUrlResponse handleImageUpload(
            Long uploaderId, BlogMediaUploadUrlRequest req, String prefix,
            StorageScopeType scopeType) {

        // R2 オブジェクトキー生成: {prefix}{uuid}.{ext}
        String ext = resolveImageExtension(req.getContentType());
        String uuid = UUID.randomUUID().toString();
        String r2Key = prefix + uuid + "." + ext;

        // R2StorageService.generateUploadUrl() で Presigned PUT URL 発行
        PresignedUploadResult result = r2StorageService.generateUploadUrl(r2Key, req.getContentType(), IMAGE_UPLOAD_TTL);

        // blog_media_uploads に INSERT
        BlogMediaUploadEntity entity = BlogMediaUploadEntity.builder()
                .blogPostId(req.getBlogPostId())
                .uploaderId(uploaderId)
                .scopeType(scopeType.name())
                .scopeId(req.getScopeId())
                .mediaType("IMAGE")
                .s3Key(r2Key)
                .fileSize(req.getFileSize())
                .contentType(req.getContentType())
                .processingStatus("UPLOADING")
                .build();
        BlogMediaUploadEntity saved = blogMediaUploadRepository.save(entity);
        var target = BlogMediaAclService.targetOf(saved);
        storageAclService.registerPending(r2Key, uploaderId, target.scope(), req.getContentType(),
                IMAGE_UPLOAD_TTL, target.parent());

        log.info("画像アップロード Presigned URL 発行: uploaderId={}, mediaId={}, key={}",
                uploaderId, saved.getId(), r2Key);

        return BlogMediaUploadUrlResponse.builder()
                .mediaId(saved.getId())
                .mediaType("IMAGE")
                .fileKey(r2Key)
                .uploadUrl(result.uploadUrl())
                .expiresIn(IMAGE_UPLOAD_TTL_SECONDS)
                .build();
    }

    /**
     * 単発PUT画像がR2へ実在することをHEADで確認してから、ACLと使用量を一度だけ確定する。
     */
    @Transactional
    public void confirmImageUpload(Long mediaId, Long uploaderId) {
        BlogMediaUploadEntity media = blogMediaUploadRepository.findByIdForUploadCompletion(mediaId)
                .orElseThrow(() -> new BusinessException(com.mannschaft.app.common.storage.StorageErrorCode.ACL_NOT_FOUND));
        if (!java.util.Objects.equals(media.getUploaderId(), uploaderId)
                || !"IMAGE".equals(media.getMediaType())) {
            throw new BusinessException(com.mannschaft.app.common.storage.StorageErrorCode.ACL_NOT_FOUND);
        }
        if ("READY".equals(media.getProcessingStatus())) {
            return;
        }
        if (!"UPLOADING".equals(media.getProcessingStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "画像アップロードは完了確認できない状態です");
        }

        var target = mediaAclService.resolveMultipartTarget(media.getS3Key(), uploaderId)
                .orElseThrow(() -> new BusinessException(com.mannschaft.app.common.storage.StorageErrorCode.ACL_NOT_FOUND));
        if (!r2StorageService.objectExists(media.getS3Key())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "アップロード済み画像が見つかりません");
        }
        long actualSize = r2StorageService.getObjectSize(media.getS3Key());
        if (actualSize != media.getFileSize()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "アップロード済み画像のサイズが申告値と一致しません");
        }
        storageAclService.claimPending(media.getS3Key(), uploaderId,
                target.scope(), target.parent(), target.binding());
        // CMP-261217-0206: R2 の確認を終えてから契約行をロックし、ロック後の値で上限を判定して加算する（1 回）。
        // 超過は CMS_023 に変え、取引ごと巻き戻す（媒体は UPLOADING・ACL は PENDING のまま）。
        try {
            storageQuotaService.recordUploadWithinQuota(
                    StorageScopeType.valueOf(media.getScopeType()), media.getScopeId(), actualSize,
                    StorageFeatureType.CMS, REFERENCE_TYPE, media.getId(), uploaderId);
        } catch (StorageQuotaExceededException e) {
            throw new BusinessException(CmsErrorCode.MEDIA_QUOTA_EXCEEDED, e);
        }
        media.updateProcessingStatus("READY");
        blogMediaUploadRepository.save(media);
    }

    /**
     * 動画アップロード（Multipart Upload 開始）処理。
     * Multipart Upload を開始し、blog_media_uploads に INSERT する。
     *
     * <p><b>F13 Phase 4-δ</b>: Multipart 開始の後に {@link StorageQuotaService#recordUploadWithinQuota} で
     * 使用量を加算する（CMP-261217-0206: presign 時の checkQuota は目安で、確定時はロック後の値で上限を判定する）。</p>
     *
     * @param uploaderId アップロードを行うユーザー ID
     * @param req        リクエスト情報
     * @param prefix     R2 オブジェクトキープレフィックス
     * @param scopeType  解決済みストレージスコープ種別
     * @return レスポンス（uploadId, partSize を設定。uploadUrl は null）
     */
    private BlogMediaUploadUrlResponse handleVideoUpload(
            Long uploaderId, BlogMediaUploadUrlRequest req, String prefix,
            StorageScopeType scopeType) {

        // Multipart Upload を開始する
        // fileName は contentType から拡張子を付けて生成（startUpload 内部でキー生成に使用）
        String ext = resolveVideoExtension(req.getContentType());
        String fileName = UUID.randomUUID() + "." + ext;

        StartMultipartUploadRequest startReq = new StartMultipartUploadRequest(
                null,                    // folderId（blog 経由なので不要）
                fileName,                // fileName
                req.getContentType(),    // contentType
                req.getFileSize(),       // fileSize
                1,                       // partCount（仮値。クライアントが実際のパート数を決定する）
                RECOMMENDED_PART_SIZE,   // partSize
                prefix                   // targetPrefix
        );

        String r2Key = prefix + fileName;

        // blog_media_uploads に INSERT（processingStatus=PENDING: Workers による後処理を待つ）
        BlogMediaUploadEntity entity = BlogMediaUploadEntity.builder()
                .blogPostId(req.getBlogPostId())
                .uploaderId(uploaderId)
                .scopeType(scopeType.name())
                .scopeId(req.getScopeId())
                .mediaType("VIDEO")
                .s3Key(r2Key)
                .fileSize(req.getFileSize())
                .contentType(req.getContentType())
                .processingStatus("PENDING")
                .build();
        BlogMediaUploadEntity saved = blogMediaUploadRepository.save(entity);

        // 保存台帳を先に作り、multipart側が親とscopeをサーバー側で復元できる状態にする。
        StartMultipartUploadResponse startResponse =
                multipartUploadService.startContentUpload(uploaderId, startReq, r2Key);

        log.info("動画 Multipart Upload 開始: uploaderId={}, mediaId={}, uploadId={}, key={}",
                uploaderId, saved.getId(), startResponse.getUploadId(), startResponse.getFileKey());

        // F13 Phase 4-δ: 使用量加算（Multipart 開始＋DB INSERT 完了を確定とみなす）。
        // CMP-261217-0206: multipart の開始（R2 呼び出し）の後で契約行をロックし、ロック後の値で上限を判定して加算する。
        // 超過で取引が巻き戻れば、MultipartUploadService の補償（abort、失敗時は補償台帳）が働く。
        try {
            storageQuotaService.recordUploadWithinQuota(
                    scopeType, req.getScopeId(), req.getFileSize(),
                    StorageFeatureType.CMS,
                    REFERENCE_TYPE, saved.getId(), uploaderId);
        } catch (StorageQuotaExceededException e) {
            throw new BusinessException(CmsErrorCode.MEDIA_QUOTA_EXCEEDED, e);
        }

        return BlogMediaUploadUrlResponse.builder()
                .mediaId(saved.getId())
                .mediaType("VIDEO")
                .fileKey(startResponse.getFileKey())
                .uploadId(startResponse.getUploadId())
                .partSize(RECOMMENDED_PART_SIZE)
                .build();
    }

    /**
     * 画像 MIME タイプから拡張子を返す。
     *
     * @param contentType MIME タイプ
     * @return 拡張子（ドットなし）
     */
    private String resolveImageExtension(String contentType) {
        return switch (contentType) {
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            case "image/gif" -> "gif";
            case "image/heic" -> "heic";
            default -> "bin";
        };
    }

    /**
     * 動画 MIME タイプから拡張子を返す。
     *
     * @param contentType MIME タイプ
     * @return 拡張子（ドットなし）
     */
    private String resolveVideoExtension(String contentType) {
        return switch (contentType) {
            case "video/mp4" -> "mp4";
            case "video/webm" -> "webm";
            case "video/quicktime" -> "mov";
            default -> "bin";
        };
    }
}
