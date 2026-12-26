package com.mannschaft.app.resident.dto;

/**
 * 居住者台帳から他ドメインへ渡す最小限の参照（氏名・連絡先などの個人情報は含めない）。
 *
 * @param dwellingUnitId 居住者の住戸 ID
 * @param userId         居住者のアカウント（ユーザー）ID。アカウントを持たない居住者は null
 */
public record ResidentDwellingRef(Long dwellingUnitId, Long userId) {
}
