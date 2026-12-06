package com.mannschaft.app.skill.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.skill.SkillStatus;
import com.mannschaft.app.skill.dto.SkillSearchItemResponse;
import com.mannschaft.app.skill.entity.MemberSkillEntity;
import com.mannschaft.app.skill.repository.MemberSkillRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * スキル・資格検索サービス。
 * カテゴリ・ステータス・期限切れ有無などでメンバーの資格を検索する。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class SkillSearchService {

    private final MemberSkillRepository memberSkillRepository;
    private final NameResolverService nameResolverService;

    /**
     * スコープ内のメンバーを資格条件で検索する。
     *
     * @param scopeType          スコープ種別
     * @param scopeId            スコープID
     * @param categoryId         カテゴリIDフィルタ（任意）
     * @param status             ステータスフィルタ（任意）
     * @param includeExpired     期限切れを含むか（false の場合は EXPIRED を除外）
     * @param keyword            資格名キーワード（任意）
     * @return 検索結果（資格情報 + ユーザー表示名）のリスト
     */
    public ApiResponse<List<SkillSearchItemResponse>> searchMembers(
            String scopeType, Long scopeId,
            Long categoryId, SkillStatus status, boolean includeExpired, String keyword) {

        // スコープに紐づく全スキル（deleted_at IS NULL）をDB側でフィルタして取得
        Stream<MemberSkillEntity> stream = memberSkillRepository
                .findByScopeTypeAndScopeIdAndDeletedAtIsNull(scopeType, scopeId)
                .stream();

        // カテゴリフィルタ
        if (categoryId != null) {
            stream = stream.filter(s -> categoryId.equals(s.getSkillCategoryId()));
        }

        // ステータスフィルタ
        if (status != null) {
            stream = stream.filter(s -> s.getStatus() == status);
        } else if (!includeExpired) {
            stream = stream.filter(s -> s.getStatus() != SkillStatus.EXPIRED);
        }

        // キーワードフィルタ（資格名部分一致）
        if (keyword != null && !keyword.isBlank()) {
            String lower = keyword.toLowerCase();
            stream = stream.filter(s -> s.getName().toLowerCase().contains(lower));
        }

        List<MemberSkillEntity> skills = stream.toList();

        // ユーザー表示名を一括解決（N+1 回避）
        List<Long> userIds = skills.stream().map(MemberSkillEntity::getUserId).distinct().toList();
        Map<Long, String> displayNames = nameResolverService.resolveUserDisplayNames(userIds);

        // レスポンス構築
        List<SkillSearchItemResponse> result = skills.stream()
                .map(s -> {
                    // 証明書の有無（CMP-261012-0313）。判定式は MemberSkillResponse（SkillMapper#toResponse）と同じ。
                    // キーそのものは返さない（F07.5 §6: 他メンバーには has_certificate フラグのみ）。
                    boolean hasCertificate =
                            s.getCertificateS3Key() != null && !s.getCertificateS3Key().isBlank();
                    // 期限切れフラグ（有効期限が今日より前 && status=ACTIVE）
                    boolean isExpiringSoon = s.getExpiresAt() != null
                            && s.getStatus() == SkillStatus.ACTIVE
                            && s.getExpiresAt().isBefore(LocalDate.now().plusDays(30));
                    return new SkillSearchItemResponse(
                            s.getId(),
                            s.getUserId(),
                            displayNames.getOrDefault(s.getUserId(), "不明なユーザー"),
                            s.getSkillCategoryId(),
                            s.getName(),
                            s.getIssuer(),
                            s.getAcquiredOn(),
                            s.getExpiresAt(),
                            s.getStatus().name(),
                            // 保存値はサーバ基準ゾーンの壁時計（UserZoneLocalDateTimeParser.SERVER_ZONE）。瞬間として返す
                            s.getVerifiedAt() == null ? null
                                    : s.getVerifiedAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime(),
                            hasCertificate,
                            isExpiringSoon);
                })
                .toList();

        log.info("スキル検索: scope={}/{}, hits={}", scopeType, scopeId, result.size());
        return ApiResponse.of(result);
    }
}
