package com.mannschaft.app.chart.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.util.List;

/**
 * マイカルテ詳細（顧客本人向け）レスポンスDTO（CMP-261205-2113 M-3）。
 *
 * <p>顧客本人へ共有済みのカルテについて、本人に見せる項目だけを返す。管理者向けの
 * {@link ChartRecordResponse} にある薬剤レシピ・身体チャート・カスタム項目・ピン留め・version・
 * 担当者の userId・セクション設定は返さない。写真は共有済みのものだけを返す。</p>
 */
@Getter
@RequiredArgsConstructor
public class MyChartDetailResponse {

    private final Long id;
    private final Long teamId;
    private final String teamName;
    private final Long customerUserId;
    private final LocalDate visitDate;
    private final String staffDisplayName;
    private final String chiefComplaint;
    private final String treatmentNote;
    private final String nextRecommendation;
    private final LocalDate nextVisitRecommendedDate;
    private final String allergyInfo;
    private final List<MyChartPhotoResponse> photos;
}
