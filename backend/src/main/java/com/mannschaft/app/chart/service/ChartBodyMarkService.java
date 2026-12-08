package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.BodyPart;
import com.mannschaft.app.chart.ChartErrorCode;
import com.mannschaft.app.chart.ChartMapper;
import com.mannschaft.app.chart.MarkType;
import com.mannschaft.app.chart.dto.BodyMarksResponse;
import com.mannschaft.app.chart.dto.ChartBodyMarkResponse;
import com.mannschaft.app.chart.dto.UpdateBodyMarksRequest;
import com.mannschaft.app.chart.entity.ChartBodyMarkEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartBodyMarkRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 身体チャートサービス。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ChartBodyMarkService {

    private static final int MAX_MARKS_PER_CHART = 50;

    private final ChartBodyMarkRepository bodyMarkRepository;
    private final ChartRecordRepository recordRepository;
    private final ChartMapper chartMapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** F00.5 メンバーシップ・ロール判定のスコープ種別（チーム）。 */
    private static final String SCOPE_TEAM = "TEAM";

    /**
     * 身体チャートのマークを一括更新する（全件置換）。
     */
    @Transactional
    public BodyMarksResponse updateBodyMarks(Long teamId, Long chartId, Long actorUserId, UpdateBodyMarksRequest request) {
        ChartRecordEntity record = recordRepository.findByIdAndTeamId(chartId, teamId)
                .orElseThrow(() -> new BusinessException(ChartErrorCode.CHART_NOT_FOUND));
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, record.getTeamId(), SCOPE_TEAM);

        if (request.getMarks().size() > MAX_MARKS_PER_CHART) {
            throw new BusinessException(ChartErrorCode.BODY_MARK_LIMIT_EXCEEDED);
        }

        // 既存マークを全削除
        bodyMarkRepository.deleteByChartRecordId(chartId);

        // 新しいマークを一括INSERT
        List<ChartBodyMarkEntity> entities = request.getMarks().stream()
                .<ChartBodyMarkEntity>map(mark -> {
                    // enum バリデーション
                    BodyPart.valueOf(mark.getBodyPart());
                    MarkType.valueOf(mark.getMarkType());

                    return ChartBodyMarkEntity.builder()
                            .chartRecordId(chartId)
                            .bodyPart(mark.getBodyPart())
                            .xPosition(mark.getXPosition())
                            .yPosition(mark.getYPosition())
                            .markType(mark.getMarkType())
                            .severity(mark.getSeverity())
                            .note(mark.getNote())
                            .build();
                })
                .toList();

        List<ChartBodyMarkEntity> saved = bodyMarkRepository.saveAll(entities);
        List<ChartBodyMarkResponse> responses = chartMapper.toBodyMarkResponseList(saved);

        log.info("身体チャート更新: chartId={}, marksCount={}", chartId, saved.size());
        return new BodyMarksResponse(chartId, saved.size(), responses);
    }

    /**
     * 管理者権限（ロール）の確認に、親チーム上限（F00 §20.5.1）を AND する。
     * 在籍を失ってロールだけ残った人は、非公開チームでは通さない（応答に中身を返す書き込みの漏えい防止）。
     * 拒否は管理者権限なしと同一の 403 COMMON_002。公開側のチーム・TEAM 以外では従来どおり。
     */
    private void requireAdminWithinCap(Long userId, Long scopeId, String scopeType) {
        // 管理者判定は共通の門（既存の認可境界）経由。@Transactional の入口から role の Repository へ直接届かせない（D-3T）。
        // 判定は AccessControlService#checkAdminOrAbove と同一（違反時は 403 COMMON_002）。
        if (!scopeContentAccessGate.isScopeAdminOrAbove(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        if (scopeContentAccessGate.isBeyondTeamContentCap(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
