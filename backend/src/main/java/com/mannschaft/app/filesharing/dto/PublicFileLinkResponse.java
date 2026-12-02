package com.mannschaft.app.filesharing.dto;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Instant;

/**
 * 公開ファイルリンク（未認証）のアクセス応答DTO。
 *
 * <p>未認証の閲覧者へ返すため、<b>表示に必要な項目だけ</b>を持つ。ストレージキー（fileKey）・
 * 作成者ユーザーID（createdBy）・内部ID（id / folderId）・版番号・可視ロールなどの内部情報は
 * 含めない（認証済み向けの {@link FileResponse} とは別型にしている理由）。</p>
 */
@Getter
@RequiredArgsConstructor
public class PublicFileLinkResponse {

    private final String name;
    private final Long fileSize;
    private final String contentType;
    private final String description;
    /** 更新日時。起きた瞬間なので {@link Instant}（元の LocalDateTime 列は SERVER_ZONE の壁時計として解釈して変換）。 */
    private final Instant updatedAt;
    /**
     * このリンクでダウンロードできないか（true の場合 FE はダウンロードボタンを出さない）。
     *
     * <p>ファイル側の {@code download_disabled} だけでなく、リンクが閲覧専用（{@code download_allowed=false}）の場合も
     * {@code true}。すなわち「リンクが閲覧専用 OR ファイル/フォルダが DL 禁止」で、{@code download-url} が
     * 403（FILE_SHARING_019 / FILE_SHARING_017）を返す条件と一致する。</p>
     */
    @Schema(description = "このリンクでダウンロードできないか。リンクが閲覧専用（downloadAllowed=false）"
            + "またはファイル/フォルダがダウンロード禁止なら true（download-url が 403 になる条件と一致）")
    private final Boolean downloadDisabled;

    /**
     * 認証済み向けの {@link FileResponse} から公開してよい項目だけを写す。
     *
     * @param file             ファイルメタ
     * @param downloadDisabled このリンクで DL 不可か（リンク閲覧専用 OR ファイル/フォルダ DL 禁止）。
     *                         ファイル側のフラグ（{@link FileResponse#getDownloadDisabled()}）は使わない。
     */
    public static PublicFileLinkResponse from(FileResponse file, boolean downloadDisabled) {
        return new PublicFileLinkResponse(file.getName(), file.getFileSize(), file.getContentType(),
                file.getDescription(),
                file.getUpdatedAt() == null ? null : file.getUpdatedAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(),
                downloadDisabled);
    }
}
