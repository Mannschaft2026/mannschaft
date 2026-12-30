package com.mannschaft.app.tournament.dto.publicview;

/**
 * 公開大会の部門（CMP-261216-1827 AC-1）。
 *
 * @param id        部門 ID
 * @param name      部門名
 * @param level     階層（1 が最上位）
 * @param sortOrder 表示順
 */
public record PublicDivisionResponse(Long id, String name, Integer level, Integer sortOrder) {
}
