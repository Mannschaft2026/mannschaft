package com.mannschaft.app.gallery.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * ギャラリーメディア（写真・動画）用 Presigned Upload URL 発行リクエスト。
 */
@Getter
@RequiredArgsConstructor
public class MediaUploadUrlRequest {

    /** メディア種別: PHOTO / VIDEO / THUMBNAIL（動画用サムネイル画像） */
    @NotBlank
    @Pattern(regexp = "PHOTO|VIDEO|THUMBNAIL", message = "PHOTO・VIDEO・THUMBNAIL のいずれかを指定してください")
    private final String mediaType;

    /** MIME タイプ */
    @NotBlank
    private final String contentType;

    /**
     * ファイルサイズ（バイト）。
     * F13 Phase 4-δ: {@link com.mannschaft.app.gallery.service.GalleryMediaUploadService} の
     * クォータチェックに使用する。null の場合はクォータチェックをスキップする（後方互換）。
     */
    @Positive
    private final Long fileSize;
}
