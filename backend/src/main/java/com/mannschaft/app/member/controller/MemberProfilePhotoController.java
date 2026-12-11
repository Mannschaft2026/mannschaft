package com.mannschaft.app.member.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.member.dto.MemberProfilePhotoResponse;
import com.mannschaft.app.member.service.MemberProfilePhotoService;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * チーム紹介プロフィール写真の専用APIを提供するコントローラー。
 */
@RestController
@RequestMapping("/api/v1/team/members")
@Tag(name = "メンバー紹介写真",
        description = "チーム紹介プロフィール写真の安全なアップロード・表示")
@RequiredArgsConstructor
public class MemberProfilePhotoController {

    private final MemberProfilePhotoService photoService;

    /**
     * 本人の紹介写真をアップロードする。
     *
     * <p>認可は {@link MemberProfilePhotoService#uploadPhoto(Long, Long, MultipartFile)} が、対象プロフィールの
     * TEAM 所属・本人一致・現在の所属・セルフ編集許可を確認して実施する。入力のキーは一切受け取らない。</p>
     */
    @AuthorizedInService
    @PostMapping(value = "/{id}/photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(operationId = "uploadMemberProfilePhoto", summary = "本人の紹介写真をアップロード")
    public ResponseEntity<ApiResponse<MemberProfilePhotoResponse>> uploadPhoto(
            @PathVariable Long id,
            @RequestParam("file") MultipartFile file) {
        return ResponseEntity.ok(ApiResponse.of(photoService.uploadPhoto(id, SecurityUtils.getCurrentUserId(), file)));
    }

    /**
     * 紹介ページを閲覧できる利用者へ短期署名URLを返す。
     *
     * <p>認可は {@link MemberProfilePhotoService#getPhoto(Long, Long)} が既存の紹介ページ閲覧境界を通して
     * 実施する。生のストレージキーは返さず、対象TEAM・プロフィールのサーバー生成名前空間に一致する
     * キーだけを署名する。</p>
     *
     * <p>応答の短期署名 URL は第三者がそのまま使える資格情報なので、サポート閲覧の代理中は拒否する
     * （F10.9。{@code PhotoController#downloadPhoto} と同じ扱い）。</p>
     */
    @SupportAccessDenied
    @AuthorizedInService
    @GetMapping("/{id}/photo")
    @Operation(operationId = "getMemberProfilePhoto", summary = "紹介写真の署名URLを取得")
    public ResponseEntity<ApiResponse<MemberProfilePhotoResponse>> getPhoto(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(photoService.getPhoto(id, SecurityUtils.getCurrentUserId())));
    }
}
