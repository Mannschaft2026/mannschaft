package com.mannschaft.app.common.storage;

import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Cloudflare R2 を使用したストレージサービス実装。
 * R2 は S3 互換 API を使用するため、AWS S3 SDK でアクセスする。
 * 一時ファイルは "tmp/" プレフィックスで単一バケット内に配置する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class R2StorageService implements StorageService {

    private final S3Client s3Client;
    private final S3Presigner s3Presigner;
    private final StorageProperties storageProperties;

    @Override
    public PresignedUploadResult generateUploadUrl(String r2Key, String contentType, Duration ttl) {
        try {
            // cache-control をここで設定してはいけない理由:
            // presign リクエストに cache-control を含めると、署名ヘッダー（X-Amz-SignedHeaders）に
            // "cache-control" が追加される。するとブラウザの fetch(PUT) が同一の Cache-Control
            // 値を送らない限り署名不一致（403/AccessDenied）になり、ブラウザ直アップロードが
            // 原理的に不可能になる。cache-control はサーバー側送信（upload メソッド）の関心事。
            PutObjectRequest objectRequest = PutObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .contentType(contentType)
                    .build();

            PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                    .signatureDuration(ttl)
                    .putObjectRequest(objectRequest)
                    .build();

            String url = s3Presigner.presignPutObject(presignRequest).url().toString();
            log.debug("R2 Pre-signed upload URL生成: key={}", r2Key);
            return new PresignedUploadResult(url, r2Key, ttl.toSeconds());
        } catch (Exception e) {
            log.error("R2 Pre-signed upload URL生成失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.PRESIGNED_URL_FAILED, e);
        }
    }

    @Override
    public String generateDownloadUrl(String r2Key, Duration ttl) {
        try {
            GetObjectRequest objectRequest = GetObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .build();

            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(ttl)
                    .getObjectRequest(objectRequest)
                    .build();

            String url = s3Presigner.presignGetObject(presignRequest).url().toString();
            log.debug("R2 Pre-signed download URL生成: key={}", r2Key);
            return url;
        } catch (Exception e) {
            log.error("R2 Pre-signed download URL生成失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.PRESIGNED_URL_FAILED, e);
        }
    }

    @Override
    public String generateDownloadUrl(String r2Key, Duration ttl, String downloadFileName) {
        try {
            GetObjectRequest objectRequest = GetObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .responseContentDisposition(DownloadContentDisposition.attachment(downloadFileName))
                    .build();

            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(ttl)
                    .getObjectRequest(objectRequest)
                    .build();

            String url = s3Presigner.presignGetObject(presignRequest).url().toString();
            log.debug("R2 Pre-signed download URL生成（保存名つき）: key={}", r2Key);
            return url;
        } catch (Exception e) {
            log.error("R2 Pre-signed download URL生成失敗（保存名つき）: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.PRESIGNED_URL_FAILED, e);
        }
    }

    @Override
    public void upload(String r2Key, byte[] data, String contentType) {
        try {
            PutObjectRequest request = PutObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .contentType(contentType)
                    .cacheControl(CachePolicy.resolve(r2Key))
                    .build();

            s3Client.putObject(request, RequestBody.fromBytes(data));
            log.debug("R2アップロード完了: key={}, size={}", r2Key, data.length);
        } catch (Exception e) {
            log.error("R2アップロード失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.UPLOAD_FAILED, e);
        }
    }

    @Override
    public void upload(String r2Key, InputStream data, long contentLength, String contentType) {
        try {
            PutObjectRequest request = PutObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .contentType(contentType)
                    .contentLength(contentLength)
                    .cacheControl(CachePolicy.resolve(r2Key))
                    .build();

            s3Client.putObject(request, RequestBody.fromInputStream(data, contentLength));
            log.debug("R2ストリームアップロード完了: key={}, size={}", r2Key, contentLength);
        } catch (Exception e) {
            log.error("R2ストリームアップロード失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.UPLOAD_FAILED, e);
        }
    }

    @Override
    public void delete(String r2Key) {
        try {
            DeleteObjectRequest request = DeleteObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .build();

            s3Client.deleteObject(request);
            log.debug("R2オブジェクト削除: key={}", r2Key);
        } catch (Exception e) {
            log.error("R2オブジェクト削除失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.DELETE_FAILED, e);
        }
    }

    @Override
    public void deleteAll(List<String> r2Keys) {
        if (r2Keys == null || r2Keys.isEmpty()) {
            return;
        }
        try {
            List<ObjectIdentifier> identifiers = r2Keys.stream()
                    .map(key -> ObjectIdentifier.builder().key(key).build())
                    .toList();

            DeleteObjectsRequest request = DeleteObjectsRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .delete(Delete.builder().objects(identifiers).build())
                    .build();

            s3Client.deleteObjects(request);
            log.debug("R2オブジェクト一括削除: count={}", r2Keys.size());
        } catch (Exception e) {
            log.error("R2オブジェクト一括削除失敗: keys={}", r2Keys, e);
            throw new BusinessException(StorageErrorCode.DELETE_FAILED, e);
        }
    }

    @Override
    public byte[] download(String r2Key) {
        try {
            GetObjectRequest request = GetObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .build();

            byte[] data = s3Client.getObjectAsBytes(request).asByteArray();
            log.debug("R2ダウンロード完了: key={}, size={}", r2Key, data.length);
            return data;
        } catch (Exception e) {
            log.error("R2ダウンロード失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.DOWNLOAD_FAILED, e);
        }
    }

    /**
     * R2 オブジェクトのサイズをバイト単位で返す（HEAD リクエスト）。
     *
     * @param r2Key オブジェクトキー
     * @return ファイルサイズ（バイト）
     */
    public long getObjectSize(String r2Key) {
        try {
            HeadObjectRequest request = HeadObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .build();
            long size = s3Client.headObject(request).contentLength();
            log.debug("R2オブジェクトサイズ取得: key={}, size={}", r2Key, size);
            return size;
        } catch (Exception e) {
            log.error("R2オブジェクトサイズ取得失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.DOWNLOAD_FAILED, e);
        }
    }

    /**
     * R2 オブジェクトの先頭 n バイトを返す（レンジ GET）。
     * マジックバイト検証に使用する。
     *
     * @param r2Key    オブジェクトキー
     * @param numBytes 取得バイト数
     * @return 先頭バイト列
     */
    public byte[] readFirstBytes(String r2Key, int numBytes) {
        try {
            GetObjectRequest request = GetObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .range("bytes=0-" + (numBytes - 1))
                    .build();
            byte[] data = s3Client.getObjectAsBytes(request).asByteArray();
            log.debug("R2先頭バイト取得: key={}, bytes={}", r2Key, data.length);
            return Arrays.copyOf(data, numBytes);
        } catch (Exception e) {
            log.error("R2先頭バイト取得失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.DOWNLOAD_FAILED, e);
        }
    }

    /**
     * R2 オブジェクトの存在確認。
     *
     * @param r2Key オブジェクトキー
     * @return 存在する場合 true
     */
    public boolean objectExists(String r2Key) {
        try {
            HeadObjectRequest request = HeadObjectRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(r2Key)
                    .build();
            s3Client.headObject(request);
            return true;
        } catch (software.amazon.awssdk.services.s3.model.NoSuchKeyException e) {
            return false;
        } catch (Exception e) {
            log.error("R2オブジェクト存在確認失敗: key={}", r2Key, e);
            throw new BusinessException(StorageErrorCode.DOWNLOAD_FAILED, e);
        }
    }

    /**
     * R2 画像の縦横サイズを返す（フルダウンロード + ImageIO）。
     * 添付ファイル登録時のメタデータ取得に使用する。
     *
     * @param r2Key オブジェクトキー
     * @return [width, height]。取得失敗時は空配列
     */
    public int[] getImageDimensions(String r2Key) {
        try {
            byte[] data = download(r2Key);
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(data));
            if (image == null) return new int[0];
            return new int[]{image.getWidth(), image.getHeight()};
        } catch (Exception e) {
            log.warn("R2画像サイズ取得失敗（ピクセル値はNULLで保存）: key={}", r2Key, e);
            return new int[0];
        }
    }

    /**
     * 同一バケット内でオブジェクトをコピーする（CopyObject）。
     *
     * <p>F13 Phase 5-b: ストレージパス移行バッチで使用。旧パス → 新パスへのコピー。
     * 旧パスの削除は行わない（R2 ライフサイクルルールで 30 日後に自動削除される想定）。</p>
     *
     * @param srcKey  コピー元 R2 オブジェクトキー
     * @param destKey コピー先 R2 オブジェクトキー
     */
    public void copyObject(String srcKey, String destKey) {
        try {
            CopyObjectRequest request = CopyObjectRequest.builder()
                    .sourceBucket(storageProperties.getBucket())
                    .sourceKey(srcKey)
                    .destinationBucket(storageProperties.getBucket())
                    .destinationKey(destKey)
                    .build();
            s3Client.copyObject(request);
            log.debug("R2オブジェクトコピー完了: srcKey={}, destKey={}", srcKey, destKey);
        } catch (Exception e) {
            log.error("R2オブジェクトコピー失敗: srcKey={}, destKey={}", srcKey, destKey, e);
            throw new BusinessException(StorageErrorCode.UPLOAD_FAILED, e);
        }
    }

    // ==================== Multipart Upload API ====================

    /**
     * Multipart Upload を開始し、R2 uploadId を返す。
     * 大容量ファイル（100MB 超）のアップロード開始時に呼び出す。
     *
     * @param key         R2 オブジェクトキー
     * @param contentType ファイルの MIME タイプ
     * @return R2 Multipart Upload ID
     */
    public String createMultipartUpload(String key, String contentType) {
        try {
            CreateMultipartUploadRequest request = CreateMultipartUploadRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(key)
                    .contentType(contentType)
                    .build();
            String uploadId = s3Client.createMultipartUpload(request).uploadId();
            log.info("R2 Multipart Upload 開始: key={}, uploadId={}", key, uploadId);
            return uploadId;
        } catch (Exception e) {
            log.error("R2 Multipart Upload 開始失敗: key={}", key, e);
            throw new BusinessException(StorageErrorCode.UPLOAD_FAILED, e);
        }
    }

    /**
     * 複数のパート番号に対する Presigned PUT URL を一括発行する。
     * クライアントはこの URL に対して直接 PUT リクエストを送信してパートをアップロードする。
     *
     * @param key         R2 オブジェクトキー
     * @param uploadId    R2 Multipart Upload ID
     * @param partNumbers アップロードするパート番号のリスト（1〜10000）
     * @param ttl         Presigned URL の有効期限
     * @return パート番号と Presigned URL のペアのリスト
     */
    public List<PresignedPartUrl> createPresignedPartUrls(
            String key, String uploadId, List<Integer> partNumbers, Duration ttl) {
        try {
            return partNumbers.stream()
                    .map(partNumber -> {
                        UploadPartRequest uploadPartRequest = UploadPartRequest.builder()
                                .bucket(storageProperties.getBucket())
                                .key(key)
                                .uploadId(uploadId)
                                .partNumber(partNumber)
                                .build();
                        UploadPartPresignRequest presignRequest = UploadPartPresignRequest.builder()
                                .signatureDuration(ttl)
                                .uploadPartRequest(uploadPartRequest)
                                .build();
                        String url = s3Presigner.presignUploadPart(presignRequest).url().toString();
                        return new PresignedPartUrl(partNumber, url);
                    })
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("R2 Multipart Presigned URL 発行失敗: key={}, uploadId={}", key, uploadId, e);
            throw new BusinessException(StorageErrorCode.PRESIGNED_URL_FAILED, e);
        }
    }

    /**
     * 全パートのアップロード完了後、R2 にオブジェクトを組み立てる。
     * クライアントが全パートをアップロードし終えたら呼び出す。
     *
     * @param key      R2 オブジェクトキー
     * @param uploadId R2 Multipart Upload ID
     * @param parts    完了済みパート情報（パート番号と ETag のリスト）
     */
    public void completeMultipartUpload(String key, String uploadId, List<CompletedPart> parts) {
        try {
            CompleteMultipartUploadRequest request = CompleteMultipartUploadRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(key)
                    .uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
                    .build();
            s3Client.completeMultipartUpload(request);
            log.info("R2 Multipart Upload 完了: key={}, uploadId={}, parts={}", key, uploadId, parts.size());
        } catch (Exception e) {
            log.error("R2 Multipart Upload 完了失敗: key={}, uploadId={}", key, uploadId, e);
            throw new BusinessException(StorageErrorCode.UPLOAD_FAILED, e);
        }
    }

    /**
     * Multipart Upload を中断し、アップロード済みパートを破棄する。
     * タイムアウトやユーザーキャンセル時に呼び出す。
     *
     * @param key      R2 オブジェクトキー
     * @param uploadId R2 Multipart Upload ID
     */
    public void abortMultipartUpload(String key, String uploadId) {
        try {
            AbortMultipartUploadRequest request = AbortMultipartUploadRequest.builder()
                    .bucket(storageProperties.getBucket())
                    .key(key)
                    .uploadId(uploadId)
                    .build();
            s3Client.abortMultipartUpload(request);
            log.info("R2 Multipart Upload 中断: key={}, uploadId={}", key, uploadId);
        } catch (Exception e) {
            log.error("R2 Multipart Upload 中断失敗: key={}, uploadId={}", key, uploadId, e);
            throw new BusinessException(StorageErrorCode.DELETE_FAILED, e);
        }
    }

    /**
     * Presigned パート URL を表す値オブジェクト。
     *
     * @param partNumber パート番号（1〜10000）
     * @param uploadUrl  Presigned PUT URL
     */
    public record PresignedPartUrl(int partNumber, String uploadUrl) {}
}
