package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.ChartErrorCode;
import com.mannschaft.app.chart.ChartPhotoUrlProvider;
import com.mannschaft.app.chart.dto.MyChartDetailResponse;
import com.mannschaft.app.chart.dto.MyChartPhotoResponse;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * マイカルテ詳細（顧客本人向け）の組み立て（CMP-261205-2113 AC-15・M-3・M-6）。
 *
 * <p>カルテは {@code customer_user_id = 認証主体} かつ {@code is_shared_to_customer = true} で引く。
 * 経路の id は絞り込み条件にすぎず、他人のカルテ・共有されていないカルテ・削除済みカルテは 404（CHART_001）。
 * チームへの在籍は問わない（M-6: 脱退後も自分に共有されたカルテは見られる）。</p>
 *
 * <p>応答は顧客向けの専用 DTO。薬剤レシピ・身体チャート・カスタム項目・ピン・版・担当者 ID・
 * セクション設定・共有していない写真は返さない（M-3）。</p>
 *
 * <p>{@code @Transactional} を持たない「tx の外のファサード」（前例 CMP-261125-2114）。
 * 読み取りは各リポジトリ呼び出しの暗黙 tx で足りる。</p>
 */
@Component
@RequiredArgsConstructor
public class ChartMyFacade {

    private final ChartRecordRepository recordRepository;
    private final ChartPhotoRepository photoRepository;
    private final ChartPhotoUrlProvider photoUrlProvider;
    private final NameResolverService nameResolverService;

    /**
     * 本人かつ共有済みのカルテ詳細を返す。
     *
     * @param userId  認証主体（顧客本人）
     * @param chartId カルテ ID
     * @return 顧客向けのカルテ詳細
     */
    public MyChartDetailResponse getMyChart(Long userId, Long chartId) {
        ChartRecordEntity entity = recordRepository
                .findByIdAndCustomerUserIdAndIsSharedToCustomerTrue(chartId, userId)
                .orElseThrow(() -> new BusinessException(ChartErrorCode.CHART_NOT_FOUND));

        // 写真の署名は本人かつ共有済みのカルテを引けた後（認可後）にだけ行い、共有済みの写真だけを署名する
        // （CMP-260907-0001）。期限は署名より先に取り、応答の期限が実際の署名期限より後にならないようにする。
        // F10.9 サポート閲覧（代理）中は署名 URL（写真の取得に使える資格情報）と期限だけをマスクし、本文は返す
        // （ChartResponseBuilder#buildChartResponse と同じ扱い。credential_get_allowlist.txt に理由を記載）。
        boolean maskPhotoUrl = SupportAccessContextHolder.isActive();
        List<MyChartPhotoResponse> photos = photoRepository
                .findByChartRecordIdAndIsSharedToCustomerTrueOrderBySortOrder(entity.getId()).stream()
                .map(p -> {
                    if (maskPhotoUrl) {
                        return new MyChartPhotoResponse(p.getId(), p.getPhotoType(), null, null);
                    }
                    LocalDateTime expiresAt = photoUrlProvider.getExpiresAt();
                    return new MyChartPhotoResponse(
                            p.getId(),
                            p.getPhotoType(),
                            photoUrlProvider.generateSignedUrl(p.getS3Key()),
                            toInstant(expiresAt));
                })
                .toList();

        String teamName = nameResolverService.resolveTeamNames(List.of(entity.getTeamId())).get(entity.getTeamId());
        String staffDisplayName = entity.getStaffUserId() != null
                ? nameResolverService.resolveUserDisplayName(entity.getStaffUserId())
                : null;

        return new MyChartDetailResponse(
                entity.getId(),
                entity.getTeamId(),
                teamName,
                entity.getCustomerUserId(),
                entity.getVisitDate(),
                staffDisplayName,
                entity.getChiefComplaint(),
                entity.getTreatmentNote(),
                entity.getNextRecommendation(),
                entity.getNextVisitRecommendedDate(),
                entity.getAllergyInfo(),
                photos);
    }

    /**
     * 写真 URL 提供者が返す壁時計（サーバー基準ゾーンの {@link LocalDateTime}）を、起きた瞬間の {@link Instant} へ直す。
     * 時刻方針（docs/architecture/datetime_policy_utc_instant_vs_wallclock.md）に従い、新しい DTO は瞬間型で返す。
     */
    private static Instant toInstant(LocalDateTime serverWallClock) {
        return serverWallClock == null ? null
                : serverWallClock.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant();
    }
}
