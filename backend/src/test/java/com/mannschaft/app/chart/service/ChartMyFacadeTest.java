package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.ChartPhotoUrlProvider;
import com.mannschaft.app.chart.dto.MyChartDetailResponse;
import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.supportaccess.context.SupportAccessContext;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * マイカルテ詳細の写真署名（CMP-261205-2113 × CMP-260907-0001）。
 *
 * <p>本人かつ共有済みのカルテを引けた後（認可後）にだけ、共有済みの写真を署名する。期限は署名より先に取り、
 * 写真 URL 提供者の壁時計（サーバー基準ゾーン）を起きた瞬間の Instant へ直して返す。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChartMyFacade 単体テスト")
class ChartMyFacadeTest {

    private static final Long USER_ID = 100L;
    private static final Long CHART_ID = 10L;
    private static final Long TEAM_ID = 1L;

    @Mock private ChartRecordRepository recordRepository;
    @Mock private ChartPhotoRepository photoRepository;
    @Mock private ChartPhotoUrlProvider photoUrlProvider;
    @Mock private NameResolverService nameResolverService;

    @InjectMocks
    private ChartMyFacade facade;

    @Test
    @DisplayName("本人かつ共有済みのカルテが引けなければ 404 で、写真を引かず署名もしない")
    void 認可前には署名しない() {
        given(recordRepository.findByIdAndCustomerUserIdAndIsSharedToCustomerTrue(CHART_ID, USER_ID))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> facade.getMyChart(USER_ID, CHART_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                        .isEqualTo("CHART_001"));
        verifyNoInteractions(photoRepository, photoUrlProvider);
    }

    @Test
    @DisplayName("共有済みの写真だけを、期限を取ってから署名し、期限を Instant で返す")
    void 共有済み写真だけを署名して期限を瞬間で返す() {
        ChartRecordEntity chart = ChartRecordEntity.builder().teamId(TEAM_ID).customerUserId(USER_ID)
                .visitDate(LocalDate.of(2026, 12, 1)).isSharedToCustomer(true).build();
        ReflectionTestUtils.setField(chart, "id", CHART_ID);
        ChartPhotoEntity shared = ChartPhotoEntity.builder().chartRecordId(CHART_ID).photoType("BEFORE")
                .s3Key("charts/shared.jpg").isSharedToCustomer(true).build();
        ReflectionTestUtils.setField(shared, "id", 5L);
        LocalDateTime expiresAt = LocalDateTime.of(2026, 12, 7, 10, 15);
        given(recordRepository.findByIdAndCustomerUserIdAndIsSharedToCustomerTrue(CHART_ID, USER_ID))
                .willReturn(Optional.of(chart));
        given(photoRepository.findByChartRecordIdAndIsSharedToCustomerTrueOrderBySortOrder(CHART_ID))
                .willReturn(List.of(shared));
        given(photoUrlProvider.getExpiresAt()).willReturn(expiresAt);
        given(photoUrlProvider.generateSignedUrl("charts/shared.jpg")).willReturn("https://signed.example/shared");
        given(nameResolverService.resolveTeamNames(List.of(TEAM_ID))).willReturn(Map.of(TEAM_ID, "チーム"));

        MyChartDetailResponse result = facade.getMyChart(USER_ID, CHART_ID);

        assertThat(result.getPhotos()).hasSize(1);
        assertThat(result.getPhotos().get(0).getSignedUrl()).isEqualTo("https://signed.example/shared");
        assertThat(result.getPhotos().get(0).getSignedUrlExpiresAt())
                .isEqualTo(expiresAt.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant());
        InOrder order = inOrder(recordRepository, photoUrlProvider);
        order.verify(recordRepository).findByIdAndCustomerUserIdAndIsSharedToCustomerTrue(CHART_ID, USER_ID);
        order.verify(photoUrlProvider).getExpiresAt();
        order.verify(photoUrlProvider).generateSignedUrl("charts/shared.jpg");
        // 共有していない写真は検索条件で除かれ、全件検索は使わない
        verify(photoRepository, never()).findByChartRecordIdOrderBySortOrder(any());
    }

    @Test
    @DisplayName("F10.9 代理中_署名URLなし_本文あり: 共有済み写真は返すが署名せず、署名URLと期限は null")
    void 代理中_署名URLなし_本文あり() {
        ChartRecordEntity chart = ChartRecordEntity.builder().teamId(TEAM_ID).customerUserId(USER_ID)
                .visitDate(LocalDate.of(2026, 12, 1)).isSharedToCustomer(true)
                .chiefComplaint("肩こり").build();
        ReflectionTestUtils.setField(chart, "id", CHART_ID);
        ChartPhotoEntity shared = ChartPhotoEntity.builder().chartRecordId(CHART_ID).photoType("BEFORE")
                .s3Key("charts/shared.jpg").isSharedToCustomer(true).build();
        ReflectionTestUtils.setField(shared, "id", 5L);
        given(recordRepository.findByIdAndCustomerUserIdAndIsSharedToCustomerTrue(CHART_ID, USER_ID))
                .willReturn(Optional.of(chart));
        given(photoRepository.findByChartRecordIdAndIsSharedToCustomerTrueOrderBySortOrder(CHART_ID))
                .willReturn(List.of(shared));
        given(nameResolverService.resolveTeamNames(List.of(TEAM_ID))).willReturn(Map.of(TEAM_ID, "チーム"));

        SupportAccessContextHolder.set(new SupportAccessContext(
                java.util.UUID.randomUUID(), 1L, USER_ID, java.time.Instant.now().plusSeconds(600)));
        MyChartDetailResponse result;
        try {
            result = facade.getMyChart(USER_ID, CHART_ID);
        } finally {
            SupportAccessContextHolder.clear();
        }

        assertThat(result.getChiefComplaint()).isEqualTo("肩こり");
        assertThat(result.getPhotos()).hasSize(1);
        assertThat(result.getPhotos().get(0).getId()).isEqualTo(5L);
        assertThat(result.getPhotos().get(0).getPhotoType()).isEqualTo("BEFORE");
        assertThat(result.getPhotos().get(0).getSignedUrl()).isNull();
        assertThat(result.getPhotos().get(0).getSignedUrlExpiresAt()).isNull();
        verifyNoInteractions(photoUrlProvider);
    }
}
