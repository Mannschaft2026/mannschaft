package com.mannschaft.app.filesharing.dto;

/**
 * 他ドメインが参照するファイルの、スコープ照合つきの閲覧結果（CMP-261201-2347 A4-5）。
 *
 * <p>{@code available=false}（不在・別スコープ・閲覧権限なし）のときは、ファイル名と DL 禁止の有無を返さない（null）。
 * 見られないファイルの名前や性質を漏らさないため。</p>
 *
 * @param fileId           ファイル ID（呼び出し側が渡した順・値のまま）
 * @param available        閲覧できるか
 * @param name             ファイル名（閲覧できるときだけ）
 * @param downloadDisabled 実効の DL 禁止（フォルダ OR ファイル。閲覧できるときだけ）
 */
public record ScopedSharedFileView(Long fileId, boolean available, String name, Boolean downloadDisabled) {

    /** 閲覧できないファイル。 */
    public static ScopedSharedFileView unavailable(Long fileId) {
        return new ScopedSharedFileView(fileId, false, null, null);
    }
}
