package com.mannschaft.app.bulletin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 添付ファイルレスポンスDTO。
 */
@Schema(name = "BulletinAttachmentResponse")
@Getter
@Builder(toBuilder = true)
@AllArgsConstructor
public class AttachmentResponse {

    private final Long id;
    private final String targetType;
    private final Long targetId;
    private final String fileKey;
    private final String originalFilename;
    private final Long fileSize;
    private final String contentType;
    private final Long createdBy;
    private final LocalDateTime createdAt;
    /** 作成者が名無しのとき true（createdBy は null）。 */
    private final Boolean anonymous;
    /** 閲覧者本人の添付か（サーバー判定）。 */
    private final Boolean isMine;
    private final Boolean canDelete;

    public AttachmentResponse(Long id, String targetType, Long targetId, String fileKey, String originalFilename,
                              Long fileSize, String contentType, Long createdBy, LocalDateTime createdAt) {
        this(id, targetType, targetId, fileKey, originalFilename, fileSize, contentType, createdBy, createdAt,
                false, null, null);
    }
}
