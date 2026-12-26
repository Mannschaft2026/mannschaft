package com.mannschaft.app.skill.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * スキル検索（メンバーを資格条件で検索）の1件分のレスポンス。
 *
 * <p>JSON の項目名は、型を明示する前の {@code Map<String, Object>} 表現と同一。
 * {@code verifiedAt}（承認した瞬間）は時刻方針（docs/architecture/datetime_policy_utc_instant_vs_wallclock.md）に従い
 * オフセット付きの {@link OffsetDateTime} で返す（保存値はサーバ基準ゾーンの壁時計なので、そのゾーンで瞬間に直す）。</p>
 *
 * <p>証明書のキーそのものは返さず、有無のフラグ {@code hasCertificate} のみを返す（F07.5 §6）。</p>
 */
public record SkillSearchItemResponse(
        Long memberSkillId,
        Long userId,
        String displayName,
        Long categoryId,
        String skillName,
        String issuer,
        LocalDate acquiredOn,
        LocalDate expiresAt,
        String status,
        OffsetDateTime verifiedAt,
        boolean hasCertificate,
        boolean expiringSoon
) {
}
