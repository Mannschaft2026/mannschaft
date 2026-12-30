package com.mannschaft.app.timetable.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.timetable.TimetableErrorCode;
import com.mannschaft.app.timetable.entity.TimetablePeriodTemplateEntity;
import com.mannschaft.app.timetable.repository.TimetablePeriodTemplateRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 時限テンプレートサービス。組織単位の時限マスタを管理する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TimetablePeriodTemplateService {

    private static final int MAX_PERIODS = 15;

    private final TimetablePeriodTemplateRepository periodTemplateRepository;
    private final AccessControlService accessControlService;
    /** 親チーム公開範囲（MEMBERS_AND_ABOVE）を中身の閲覧上限にする共通の門（CMP-261124-0159 PR-W8）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 認可根治Wave2: F00.5 メンバーシップ・ロール判定のスコープ種別（組織）。 */
    private static final String SCOPE_ORGANIZATION = "ORGANIZATION";

    /**
     * 組織の時限テンプレート一覧を取得する。
     */
    public List<TimetablePeriodTemplateEntity> getByOrganization(Long orgId, Long actorUserId) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, orgId, SCOPE_ORGANIZATION);
        return periodTemplateRepository.findByOrganizationIdOrderByPeriodNumber(orgId);
    }

    /**
     * 組織の時限テンプレートを全置換する。
     * 既存レコードを全削除し、新しいテンプレートを一括登録する。
     */
    @Transactional
    public List<TimetablePeriodTemplateEntity> replaceAll(Long orgId, List<PeriodTemplateData> periods,
                                                           Long actorUserId) {
        accessControlService.checkAdminOrHasPermissionInScope(actorUserId, orgId, SCOPE_ORGANIZATION, "MANAGE_TIMETABLE");
        validatePeriods(periods);

        periodTemplateRepository.deleteByOrganizationId(orgId);

        List<TimetablePeriodTemplateEntity> entities = periods.stream()
                .<TimetablePeriodTemplateEntity>map(p -> TimetablePeriodTemplateEntity.builder()
                        .organizationId(orgId)
                        .periodNumber(p.periodNumber())
                        .label(p.label())
                        .startTime(p.startTime())
                        .endTime(p.endTime())
                        .isBreak(p.isBreak())
                        .build())
                .toList();

        return periodTemplateRepository.saveAll(entities);
    }

    private void validatePeriods(List<PeriodTemplateData> periods) {
        if (periods.size() > MAX_PERIODS) {
            throw new BusinessException(TimetableErrorCode.INVALID_PERIOD_OVERRIDE);
        }

        Set<Integer> periodNumbers = new HashSet<>();
        for (PeriodTemplateData period : periods) {
            // period_number 重複チェック
            if (!periodNumbers.add(period.periodNumber())) {
                throw new BusinessException(TimetableErrorCode.INVALID_PERIOD_OVERRIDE);
            }
            // start < end チェック
            if (!period.startTime().isBefore(period.endTime())) {
                throw new BusinessException(TimetableErrorCode.INVALID_PERIOD_OVERRIDE);
            }
        }
    }

    /**
     * 時限テンプレートのデータ。
     */
    public record PeriodTemplateData(
            Integer periodNumber,
            String label,
            LocalTime startTime,
            LocalTime endTime,
            Boolean isBreak
    ) {}
}
