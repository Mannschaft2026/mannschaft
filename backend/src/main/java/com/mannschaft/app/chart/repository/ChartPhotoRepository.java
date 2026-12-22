package com.mannschaft.app.chart.repository;

import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

/**
 * カルテ写真リポジトリ。
 */
public interface ChartPhotoRepository extends JpaRepository<ChartPhotoEntity, Long> {

    List<ChartPhotoEntity> findByChartRecordIdOrderBySortOrder(Long chartRecordId);

    List<ChartPhotoEntity> findByChartRecordIdAndIsSharedToCustomerTrueOrderBySortOrder(Long chartRecordId);

    long countByChartRecordId(Long chartRecordId);

    /** 管理者向けに、ページ内カルテの全写真件数を一括取得する。写真がないカルテは結果に含まれない。 */
    @Query("SELECT p.chartRecordId, COUNT(p) FROM ChartPhotoEntity p "
            + "WHERE p.chartRecordId IN :chartRecordIds GROUP BY p.chartRecordId")
    List<Object[]> countAllGroupedByChartRecordIds(@Param("chartRecordIds") Collection<Long> chartRecordIds);

    /**
     * 複数カルテの「顧客へ共有済みの」写真件数を GROUP BY で一括取得する（マイカルテ一覧の N+1 回避用）。
     * 顧客本人に見せない写真は数えない（CMP-261205-2113 AC-12: 一覧の件数と詳細の枚数を一致させる）。
     * 共有済みの写真が0枚のカルテは結果に含まれないため、呼び出し側で 0 補完すること。
     * 各要素は {@code [chartRecordId(Long), count(Long)]}。
     */
    @Query("SELECT p.chartRecordId, COUNT(p) FROM ChartPhotoEntity p "
            + "WHERE p.chartRecordId IN :chartRecordIds AND p.isSharedToCustomer = true "
            + "GROUP BY p.chartRecordId")
    List<Object[]> countSharedGroupedByChartRecordIds(@Param("chartRecordIds") Collection<Long> chartRecordIds);
}
