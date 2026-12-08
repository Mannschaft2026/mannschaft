package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.ChartErrorCode;
import com.mannschaft.app.chart.ChartMapper;
import com.mannschaft.app.chart.dto.IntakeFormResponse;
import com.mannschaft.app.chart.dto.UpdateIntakeFormRequest;
import com.mannschaft.app.chart.entity.ChartIntakeFormEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartIntakeFormRepository;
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
import java.util.Optional;

/**
 * 問診票サービス。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ChartIntakeFormService {

    private final ChartIntakeFormRepository intakeFormRepository;
    private final ChartRecordRepository recordRepository;
    private final ChartMapper chartMapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** F00.5 メンバーシップ・ロール判定のスコープ種別（チーム）。 */
    private static final String SCOPE_TEAM = "TEAM";

    /**
     * カルテの問診票一覧を取得する。
     */
    public List<IntakeFormResponse> getIntakeForms(Long teamId, Long chartId, Long actorUserId) {
        // 認可（読み取りの共通の門。親チーム上限を含む）を存在確認より先に行い、非所属者には対象の有無によらず同一応答にする
        // （カルテの取得は findByIdAndTeamId で path の teamId に束縛されるため、認可対象と取得対象のスコープは一致する）。
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TEAM);
        recordRepository.findByIdAndTeamId(chartId, teamId)
                .orElseThrow(() -> new BusinessException(ChartErrorCode.CHART_NOT_FOUND));

        List<ChartIntakeFormEntity> forms = intakeFormRepository.findByChartRecordId(chartId);
        return chartMapper.toIntakeFormResponseList(forms);
    }

    /**
     * 問診票を更新（upsert）する。
     */
    @Transactional
    public IntakeFormResponse updateIntakeForm(Long teamId, Long chartId, Long actorUserId,
                                                UpdateIntakeFormRequest request) {
        ChartRecordEntity record = recordRepository.findByIdAndTeamId(chartId, teamId)
                .orElseThrow(() -> new BusinessException(ChartErrorCode.CHART_NOT_FOUND));
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, record.getTeamId(), SCOPE_TEAM);

        Optional<ChartIntakeFormEntity> existing = intakeFormRepository.findByChartRecordIdAndFormType(
                chartId, request.getFormType());

        ChartIntakeFormEntity entity;
        if (existing.isPresent()) {
            entity = existing.get();
            entity.updateContent(request.getContent());
            if (request.getElectronicSealId() != null) {
                entity.sign(request.getElectronicSealId());
            }
        } else {
            entity = ChartIntakeFormEntity.builder()
                    .chartRecordId(chartId)
                    .formType(request.getFormType())
                    .content(request.getContent())
                    .electronicSealId(request.getElectronicSealId())
                    .isInitial(request.getIsInitial() != null ? request.getIsInitial() : true)
                    .build();
            if (request.getElectronicSealId() != null) {
                entity.sign(request.getElectronicSealId());
            }
        }

        ChartIntakeFormEntity saved = intakeFormRepository.save(entity);
        log.info("問診票更新: chartId={}, formType={}", chartId, request.getFormType());
        return chartMapper.toIntakeFormResponse(saved);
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
