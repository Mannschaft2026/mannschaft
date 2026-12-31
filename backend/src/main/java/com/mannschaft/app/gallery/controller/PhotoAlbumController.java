package com.mannschaft.app.gallery.controller;

import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.gallery.dto.AlbumResponse;
import com.mannschaft.app.gallery.dto.CreateAlbumRequest;
import com.mannschaft.app.gallery.dto.DownloadResponse;
import com.mannschaft.app.gallery.dto.MediaUploadUrlRequest;
import com.mannschaft.app.gallery.dto.MediaUploadUrlResponse;
import com.mannschaft.app.gallery.dto.PhotoResponse;
import com.mannschaft.app.gallery.dto.UpdateAlbumRequest;
import com.mannschaft.app.gallery.dto.UploadPhotosRequest;
import com.mannschaft.app.gallery.dto.UploadPhotosResponse;
import com.mannschaft.app.gallery.service.GalleryAlbumAccessGuard;
import com.mannschaft.app.gallery.service.GalleryMediaUploadService;
import com.mannschaft.app.gallery.service.PhotoAlbumService;
import com.mannschaft.app.gallery.service.PhotoService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * 写真アルバムコントローラー。アルバムのCRUD・写真アップロード・ダウンロードAPIを提供する。
 */
@RestController
@RequestMapping("/api/v1/gallery/albums")
@Tag(name = "写真アルバム", description = "F06.2 ギャラリーアルバムCRUD・写真管理")
@RequiredArgsConstructor
public class PhotoAlbumController {

    private final PhotoAlbumService albumService;
    private final PhotoService photoService;
    private final GalleryMediaUploadService mediaUploadService;
    /** ID を受ける入口の門。サービス呼び出しを包み、見られないアルバムは 404 にする。 */
    private final GalleryAlbumAccessGuard albumAccessGuard;


    /**
     * アルバム一覧を取得する。
     *
     * <p>契約: {@code teamId} と {@code organizationId} はちょうど一方を指定する（両方・どちらも無しは 400 COMMON_001）。
     * {@code page} は 0 以上、{@code size} は 1 以上（違反は 400 COMMON_001）。{@code size} が 100 を超えたら 100 に切り詰める。</p>
     */
    @GetMapping
    @Operation(summary = "アルバム一覧",
            description = "teamId か organizationId のどちらか一方を必ず指定する（両方指定・どちらも無しは 400 COMMON_001）。"
                    + "page は 0 以上、size は 1 以上で、違反すると 400 COMMON_001（error.fieldErrors に page / size）。page が大きすぎて OFFSET が int を超える場合も 400 COMMON_001（field=page）。size の上限は 100 で、"
                    + "超える値を指定してもエラーにせず 100 件に切り詰める（応答の meta.size は切り詰め後の値）。"
                    + "総件数は meta.total。閲覧者に見えるアルバムだけが対象で、所属が無い場合は 200 の空配列（meta.total=0）。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "teamId と organizationId の両方指定・どちらも無し、page が負、size が 1 未満（COMMON_001）",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @Schema(implementation = com.mannschaft.app.common.ErrorResponse.class)))
    public ResponseEntity<PagedResponse<AlbumResponse>> listAlbums(
            @Parameter(description = "チーム ID。organizationId と排他（どちらか一方が必須）")
            @RequestParam(required = false) Long teamId,
            @Parameter(description = "組織 ID。teamId と排他（どちらか一方が必須）")
            @RequestParam(required = false) Long organizationId,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false) String visibility,
            @Parameter(description = "ページ番号（0 始まり）", schema = @Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "1 ページの件数（1 以上。入力の上限は設けず、100 を超える値も受け付けて応答を 100 件に切り詰める）",
                    schema = @Schema(type = "integer", format = "int32", minimum = "1", defaultValue = "20"))
            @RequestParam(defaultValue = "20") int size) {
        // page<0・size<1・巨大な page（OFFSET の桁あふれ）は 400 COMMON_001（fieldErrors 付き）、size が上限（100）を超えたら 100 へ丸める。
        // 一覧は閲覧者に見える分だけを返す絞り込みで拒否経路が無いため、ここで組み立ててよい（規約: PageRequests を必ず通す）。
        Page<AlbumResponse> result = albumService.listAlbums(teamId, organizationId, q, from, to, visibility,
                PageRequests.of(page, size));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * アルバム詳細を取得する（写真リスト含む）。
     */
    @GetMapping("/{id}")
    @Operation(summary = "アルバム詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<AlbumResponse>> getAlbum(@PathVariable Long id) {
        AlbumResponse response = albumAccessGuard.withViewableAlbum(
                id, SecurityUtils.getCurrentUserId(), () -> albumService.getAlbum(id));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * アルバムを作成する。
     */
    @PostMapping
    @Operation(summary = "アルバム作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<AlbumResponse>> createAlbum(
            @Valid @RequestBody CreateAlbumRequest request) {
        AlbumResponse response = albumService.createAlbum(SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * アルバムを更新する。
     */
    @PutMapping("/{id}")
    @Operation(summary = "アルバム更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<AlbumResponse>> updateAlbum(
            @PathVariable Long id,
            @Valid @RequestBody UpdateAlbumRequest request) {
        AlbumResponse response = albumAccessGuard.withViewableAlbum(
                id, SecurityUtils.getCurrentUserId(),
                () -> albumService.updateAlbum(id, SecurityUtils.getCurrentUserId(), request));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * アルバムを削除する（論理削除）。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "アルバム削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteAlbum(@PathVariable Long id) {
        albumAccessGuard.withViewableAlbum(
                id, SecurityUtils.getCurrentUserId(),
                () -> albumService.deleteAlbum(id, SecurityUtils.getCurrentUserId()));
        return ResponseEntity.noContent().build();
    }

    /**
     * 写真をアップロードする。
     */
    @PostMapping("/{id}/photos")
    @Operation(summary = "写真アップロード")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "アップロード成功")
    public ResponseEntity<ApiResponse<UploadPhotosResponse>> uploadPhotos(
            @PathVariable Long id,
            @Valid @RequestBody UploadPhotosRequest request) {
        UploadPhotosResponse response = albumAccessGuard.withViewableAlbum(
                id, SecurityUtils.getCurrentUserId(),
                () -> photoService.uploadPhotos(id, SecurityUtils.getCurrentUserId(), request));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * アルバム内写真一覧を取得する。
     */
    @GetMapping("/{id}/photos")
    @Operation(summary = "写真一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<PhotoResponse>> listPhotos(
            @PathVariable Long id,
            @RequestParam(defaultValue = "sort_order") String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "30") int size) {
        Page<PhotoResponse> result = albumAccessGuard.withViewableAlbum(
                id, SecurityUtils.getCurrentUserId(),
                () -> photoService.listPhotos(id, sort, PageRequest.of(page, size), SecurityUtils.getCurrentUserId()));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * メディアアップロード用 Presigned URL を発行する。
     */
    @PostMapping("/{id}/media/upload-url")
    @Operation(summary = "メディアアップロード Presigned URL 発行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "URL発行成功")
    public ResponseEntity<ApiResponse<MediaUploadUrlResponse>> getMediaUploadUrl(
            @PathVariable Long id,
            @Valid @RequestBody MediaUploadUrlRequest request) {
        MediaUploadUrlResponse response = albumAccessGuard.withViewableAlbum(
                id, SecurityUtils.getCurrentUserId(),
                () -> mediaUploadService.generateUploadUrl(id, request, SecurityUtils.getCurrentUserId()));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * アルバム一括ダウンロード（ZIP）。
     */
    @SupportAccessDenied
    @GetMapping("/{id}/download")
    @Operation(summary = "アルバム一括ダウンロード")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "ダウンロードURL生成成功")
    public ResponseEntity<ApiResponse<DownloadResponse>> downloadAlbum(
            @PathVariable Long id,
            @RequestParam(required = false) List<Long> photoIds,
            @RequestParam(defaultValue = "100") int limit) {
        DownloadResponse response = albumAccessGuard.withViewableAlbum(
                id, SecurityUtils.getCurrentUserId(),
                () -> photoService.getAlbumDownloadUrl(id, SecurityUtils.getCurrentUserId(), photoIds, limit));
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
