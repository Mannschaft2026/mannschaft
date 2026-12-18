package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaExceededException;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.files.dto.StartMultipartUploadRequest;
import com.mannschaft.app.files.dto.StartMultipartUploadResponse;
import com.mannschaft.app.files.service.MultipartUploadService;
import com.mannschaft.app.schedule.dto.ScheduleMediaUploadUrlRequest;
import com.mannschaft.app.schedule.dto.ScheduleMediaUploadUrlResponse;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.entity.ScheduleMediaUploadEntity;
import com.mannschaft.app.schedule.repository.ScheduleMediaUploadRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;

/**
 * スケジュールメディア（写真・動画）のアップロード URL 発行を担当するサービス。
 *
 * <ul>
 *   <li>IMAGE（100MB 以下） → Presigned PUT URL（単発）を発行する。</li>
 *   <li>VIDEO または 100MB 超 → Multipart Upload を開始し uploadId を返す。</li>
 *   <li>リクエストバリデーション・クォータチェック・使用量加算を行う。</li>
 * </ul>
 *
 * <p>本クラスはリファクタリング第6弾で {@link ScheduleMediaService} から書き込み系（アップロード）を分離して
 * 抽出したものである。挙動は完全に維持し、{@link ScheduleMediaService} がファサードとして呼び出す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScheduleMediaUploadService {

    // ==================== 定数 ====================

    /** 許可する画像 MIME タイプ */
    private static final Set<String> ALLOWED_IMAGE_TYPES = Set.of(
            "image/jpeg", "image/png", "image/webp", "image/gif", "image/heic"
    );

    /** 許可する動画 MIME タイプ */
    private static final Set<String> ALLOWED_VIDEO_TYPES = Set.of(
            "video/mp4", "video/webm", "video/quicktime"
    );

    /** IMAGE ファイルサイズ上限（50MB） */
    private static final long IMAGE_MAX_BYTES = 50L * 1024 * 1024;

    /** VIDEO アップロード上限サイズ（1GB） */
    private static final long VIDEO_MAX_BYTES = 1024L * 1024 * 1024;

    /** 1スケジュールあたりの画像上限枚数 */
    private static final int MAX_IMAGE_PER_SCHEDULE = 50;

    /** 1スケジュールあたりの動画上限本数 */
    private static final int MAX_VIDEO_PER_SCHEDULE = 5;

    /** Presigned PUT URL の有効期限 */
    private static final Duration UPLOAD_URL_TTL = Duration.ofSeconds(600);

    /** Presigned URL の有効秒数（レスポンス用） */
    private static final int UPLOAD_URL_TTL_SECONDS = 600;

    /** Multipart 推奨パートサイズ（10MB） */
    private static final long RECOMMENDED_PART_SIZE = 10L * 1024 * 1024;

    /** 画像ファイルに対して Multipart Upload を適用するしきい値（100MB） */
    private static final long MULTIPART_THRESHOLD_BYTES = 100L * 1024 * 1024;

    /**
     * R2 オブジェクトキープレフィックステンプレート。
     *
     * <p><b>F13 Phase 5-a</b>: 新統一パス命名規則 {@code schedules/{scopeType}/{scopeId}/{scheduleId}/}
     * に変更。スコープ種別（TEAM/ORGANIZATION/PERSONAL）とスコープ ID を含める。</p>
     */
    private static final String SCHEDULE_PREFIX_TEMPLATE = "schedules/%s/%d/%d/";

    /** F13 Phase 4-γ: storage_usage_logs.reference_type に記録するテーブル名。 */
    private static final String REFERENCE_TYPE = "schedule_media_uploads";

    // ==================== 依存 ====================

    private final R2StorageService r2StorageService;
    private final MultipartUploadService multipartUploadService;
    private final ScheduleMediaUploadRepository scheduleMediaUploadRepository;
    private final ScheduleRepository scheduleRepository;
    /** F13 Phase 4-γ: 統合ストレージクォータサービス。 */
    private final StorageQuotaService storageQuotaService;
    private final ScheduleMediaAclService mediaAclService;
    private final com.mannschaft.app.common.storage.acl.StorageAclService storageAclService;

    // ==================== 公開メソッド ====================

    /**
     * スケジュールに添付するメディアのアップロード URL を発行する。
     * IMAGE（100MB 以下）→ Presigned PUT URL を発行する。
     * VIDEO または 100MB 超 → Multipart Upload を開始し uploadId を返す。
     *
     * <p><b>F13 Phase 4-γ</b>: アップロード URL 発行前に {@link StorageQuotaService#checkQuota} で
     * クォータを確認する。超過時は 409 Conflict を返す。</p>
     *
     * @param scheduleId スケジュール ID
     * @param uploaderId アップロードを行うユーザー ID
     * @param req        リクエスト情報
     * @return アップロード URL 発行レスポンス
     */
    @Transactional
    public ScheduleMediaUploadUrlResponse generateUploadUrl(
            Long scheduleId, Long uploaderId, ScheduleMediaUploadUrlRequest req) {

        // スケジュール存在確認
        ScheduleEntity schedule = mediaAclService.requireUploadable(scheduleId, uploaderId);

        validateRequest(scheduleId, req);

        // F13 Phase 4-γ: 統合クォータチェック（presign 前）
        ScheduleMediaService.ScopeResolution scope = ScheduleMediaService.resolveScopeFor(schedule, uploaderId);
        try {
            storageQuotaService.checkQuota(scope.scopeType(), scope.scopeId(), req.getFileSize());
        } catch (StorageQuotaExceededException e) {
            log.info("スケジュールメディアのクォータ超過: scheduleId={}, uploaderId={}, scope={}/{}, requested={}",
                    scheduleId, uploaderId, scope.scopeType(), scope.scopeId(), e.getRequestedBytes());
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "ストレージ容量が不足しているためアップロードできません");
        }

        // F13 Phase 5-a: スコープ種別・スコープIDを含む新統一パスを生成
        String prefix = String.format(SCHEDULE_PREFIX_TEMPLATE,
                scope.scopeType().name(), scope.scopeId(), scheduleId);

        // VIDEO または 100MB 超 → Multipart Upload
        if ("VIDEO".equals(req.getMediaType()) || req.getFileSize() > MULTIPART_THRESHOLD_BYTES) {
            return handleVideoUpload(scheduleId, uploaderId, req, prefix, scope);
        } else {
            // IMAGE（100MB 以下）→ Presigned PUT URL
            return handleImageUpload(scheduleId, uploaderId, req, prefix, scope);
        }
    }

    // ==================== プライベートメソッド ====================

    /**
     * リクエストのバリデーションを行う。
     * MIME タイプ・サイズ・スケジュールあたり枚数／本数を検証する。
     *
     * @param scheduleId スケジュール ID
     * @param req        リクエスト
     */
    private void validateRequest(Long scheduleId, ScheduleMediaUploadUrlRequest req) {
        if ("IMAGE".equals(req.getMediaType())) {
            if (!ALLOWED_IMAGE_TYPES.contains(req.getContentType())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "サポートされていない画像形式です: " + req.getContentType());
            }
            if (req.getFileSize() > IMAGE_MAX_BYTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "画像サイズが上限（50MB）を超えています");
            }
            // スケジュールあたりの画像枚数上限チェック
            int count = scheduleMediaUploadRepository.countByScheduleIdAndMediaType(scheduleId, "IMAGE");
            if (count >= MAX_IMAGE_PER_SCHEDULE) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "1スケジュールあたりの画像上限（" + MAX_IMAGE_PER_SCHEDULE + "枚）を超えています");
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
            // スケジュールあたりの動画本数上限チェック
            int count = scheduleMediaUploadRepository.countByScheduleIdAndMediaType(scheduleId, "VIDEO");
            if (count >= MAX_VIDEO_PER_SCHEDULE) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "1スケジュールあたりの動画上限（" + MAX_VIDEO_PER_SCHEDULE + "本）を超えています");
            }
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "mediaType は IMAGE または VIDEO を指定してください");
        }
    }

    /**
     * 画像アップロード URL 発行処理（100MB 以下）。
     * R2 の Presigned PUT URL を発行し、schedule_media_uploads に INSERT する。
     *
     * <p><b>F13 Phase 4-γ</b>: INSERT 完了直後に {@link StorageQuotaService#recordUpload} で
     * 使用量を加算する。IMAGE は Presigned URL 発行 + DB INSERT が同時に行われるため、
     * presign 時に recordUpload する（confirm ステップはない）。</p>
     *
     * @param scheduleId スケジュール ID
     * @param uploaderId アップロードを行うユーザー ID
     * @param req        リクエスト情報
     * @param prefix     R2 オブジェクトキープレフィックス
     * @param scope      解決済みストレージスコープ
     * @return レスポンス（uploadUrl, expiresIn を設定。uploadId は null）
     */
    private ScheduleMediaUploadUrlResponse handleImageUpload(
            Long scheduleId, Long uploaderId, ScheduleMediaUploadUrlRequest req, String prefix,
            ScheduleMediaService.ScopeResolution scope) {

        // R2 オブジェクトキー生成: {prefix}{uuid}.{ext}
        String ext = resolveImageExtension(req.getContentType());
        String uuid = UUID.randomUUID().toString();
        String r2Key = prefix + uuid + "." + ext;

        // R2StorageService.generateUploadUrl() で Presigned PUT URL 発行
        PresignedUploadResult result = r2StorageService.generateUploadUrl(r2Key, req.getContentType(), UPLOAD_URL_TTL);

        // schedule_media_uploads に INSERT
        ScheduleMediaUploadEntity entity = ScheduleMediaUploadEntity.builder()
                .scheduleId(scheduleId)
                .uploaderId(uploaderId)
                .mediaType("IMAGE")
                .r2Key(r2Key)
                .fileName(req.getFileName())
                .fileSize(req.getFileSize())
                .contentType(req.getContentType())
                .processingStatus("UPLOADING")
                .build();
        ScheduleMediaUploadEntity saved = scheduleMediaUploadRepository.save(entity);
        var target = ScheduleMediaAclService.targetOf(
                scheduleRepository.findById(scheduleId).orElseThrow(), saved);
        storageAclService.registerPending(r2Key, uploaderId, target.scope(), req.getContentType(),
                UPLOAD_URL_TTL, target.parent());

        log.info("画像アップロード Presigned URL 発行: uploaderId={}, scheduleId={}, mediaId={}, key={}",
                uploaderId, scheduleId, saved.getId(), r2Key);

        return ScheduleMediaUploadUrlResponse.builder()
                .mediaId(saved.getId())
                .mediaType("IMAGE")
                .r2Key(r2Key)
                .uploadUrl(result.uploadUrl())
                .expiresIn(UPLOAD_URL_TTL_SECONDS)
                .build();
    }

    /** 単発PUT画像のR2実在を確認してから、ACLと使用量を一度だけ確定する。 */
    @Transactional
    public void confirmImageUpload(Long scheduleId, UUID mediaId, Long uploaderId) {
        ScheduleMediaUploadEntity media = scheduleMediaUploadRepository.findByIdForUploadCompletion(mediaId)
                .orElseThrow(() -> new com.mannschaft.app.common.BusinessException(
                        com.mannschaft.app.common.storage.StorageErrorCode.ACL_NOT_FOUND));
        if (!java.util.Objects.equals(media.getScheduleId(), scheduleId)
                || !java.util.Objects.equals(media.getUploaderId(), uploaderId)
                || !"IMAGE".equals(media.getMediaType())) {
            throw new com.mannschaft.app.common.BusinessException(
                    com.mannschaft.app.common.storage.StorageErrorCode.ACL_NOT_FOUND);
        }
        if ("READY".equals(media.getProcessingStatus())) {
            return;
        }
        if (!"UPLOADING".equals(media.getProcessingStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "画像アップロードは完了確認できない状態です");
        }

        ScheduleEntity schedule = mediaAclService.requireUploadable(scheduleId, uploaderId);
        var target = ScheduleMediaAclService.targetOf(schedule, media);
        if (!r2StorageService.objectExists(media.getR2Key())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "アップロード済み画像が見つかりません");
        }
        long actualSize = r2StorageService.getObjectSize(media.getR2Key());
        if (actualSize != media.getFileSize()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "アップロード済み画像のサイズが申告値と一致しません");
        }
        ScheduleMediaService.ScopeResolution scope = ScheduleMediaService.resolveScopeFor(schedule, uploaderId);
        storageAclService.claimPending(media.getR2Key(), uploaderId,
                target.scope(), target.parent(), target.binding());
        // CMP-261217-0206: R2 の確認を終えてから契約行をロックし、ロック後の値で上限を判定して加算する（1 回）。
        // 超過は 409 にし、取引ごと巻き戻す（媒体は UPLOADING・ACL は PENDING のまま）。
        try {
            storageQuotaService.recordUuidUploadWithinQuota(
                    scope.scopeType(), scope.scopeId(), actualSize,
                    StorageFeatureType.SCHEDULE_MEDIA, REFERENCE_TYPE, media.getId(), uploaderId);
        } catch (StorageQuotaExceededException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "ストレージ容量が不足しているためアップロードを完了できません");
        }
        media.updateProcessingStatus("READY");
        scheduleMediaUploadRepository.save(media);
    }

    /**
     * 動画アップロード（Multipart Upload 開始）処理。
     * VIDEO または 100MB 超の IMAGE に対して Multipart Upload を開始し、
     * schedule_media_uploads に INSERT する。
     * 100MB 超の IMAGE でも mediaType は IMAGE を維持する。
     *
     * <p><b>F13 Phase 4-γ</b>: Multipart 開始の後に {@link StorageQuotaService#recordUuidUploadWithinQuota} で
     * 使用量を加算する（CMP-261217-0206: presign 時の checkQuota は目安で、確定時はロック後の値で上限を判定する）。</p>
     *
     * @param scheduleId スケジュール ID
     * @param uploaderId アップロードを行うユーザー ID
     * @param req        リクエスト情報
     * @param prefix     R2 オブジェクトキープレフィックス（"schedules/{scheduleId}/"）
     * @param scope      解決済みストレージスコープ
     * @return レスポンス（uploadId, partSize を設定。uploadUrl は null）
     */
    private ScheduleMediaUploadUrlResponse handleVideoUpload(
            Long scheduleId, Long uploaderId, ScheduleMediaUploadUrlRequest req, String prefix,
            ScheduleMediaService.ScopeResolution scope) {

        // ファイル名から拡張子を決定
        String ext = "VIDEO".equals(req.getMediaType())
                ? resolveVideoExtension(req.getContentType())
                : resolveImageExtension(req.getContentType());
        String fileName = UUID.randomUUID() + "." + ext;

        // Multipart Upload セッションの prefix は "schedules/{scheduleId}/" を指定
        // ScheduleMedia 専用のプレフィックスとして渡す
        String multipartPrefix = prefix; // "schedules/{scheduleId}/"

        StartMultipartUploadRequest startReq = new StartMultipartUploadRequest(
                null,                    // folderId（schedule 経由なので不要）
                fileName,                // fileName
                req.getContentType(),    // contentType
                req.getFileSize(),       // fileSize
                1,                       // partCount（仮値。クライアントが実際のパート数を決定する）
                RECOMMENDED_PART_SIZE,   // partSize
                multipartPrefix          // targetPrefix（"schedules/{scheduleId}/"）
        );

        String r2Key = prefix + fileName;

        // 実際のメディア種別を保持する（100MB 超の IMAGE でも mediaType は "IMAGE" のまま）
        String actualMediaType = req.getMediaType();
        String processingStatus = "VIDEO".equals(actualMediaType) ? "PENDING" : "READY";

        // schedule_media_uploads に INSERT
        ScheduleMediaUploadEntity entity = ScheduleMediaUploadEntity.builder()
                .scheduleId(scheduleId)
                .uploaderId(uploaderId)
                .mediaType(actualMediaType)
                .r2Key(r2Key)
                .fileName(req.getFileName())
                .fileSize(req.getFileSize())
                .contentType(req.getContentType())
                .processingStatus(processingStatus)
                .build();
        ScheduleMediaUploadEntity saved = scheduleMediaUploadRepository.save(entity);
        StartMultipartUploadResponse startResponse =
                multipartUploadService.startContentUpload(uploaderId, startReq, r2Key);

        log.info("Multipart Upload 開始: uploaderId={}, scheduleId={}, mediaId={}, uploadId={}, key={}",
                uploaderId, scheduleId, saved.getId(), startResponse.getUploadId(), startResponse.getFileKey());

        // F13 Phase 4-γ: 使用量加算（Multipart 開始＋DB INSERT 完了を確定とみなす）。
        // CMP-261217-0206: multipart の開始（R2 呼び出し）の後で契約行をロックし、ロック後の値で上限を判定して加算する。
        // 超過で取引が巻き戻れば、MultipartUploadService の補償（abort、失敗時は補償台帳）が働く。
        try {
            storageQuotaService.recordUuidUploadWithinQuota(
                    scope.scopeType(), scope.scopeId(), req.getFileSize(),
                    StorageFeatureType.SCHEDULE_MEDIA,
                    REFERENCE_TYPE, saved.getId(), uploaderId);
        } catch (StorageQuotaExceededException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "ストレージ容量が不足しているためアップロードできません");
        }

        return ScheduleMediaUploadUrlResponse.builder()
                .mediaId(saved.getId())
                .mediaType(actualMediaType)
                .r2Key(startResponse.getFileKey())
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
