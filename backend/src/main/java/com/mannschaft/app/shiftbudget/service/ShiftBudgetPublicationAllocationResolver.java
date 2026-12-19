package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 旧・新公開経路で計上先を選ぶ規則を共有する。 */
@Slf4j(topic = "com.mannschaft.app.shiftbudget.listener.ShiftBudgetConsumptionRecordListener")
public final class ShiftBudgetPublicationAllocationResolver {
    private ShiftBudgetPublicationAllocationResolver() {}

    /**
     * スロット日付に該当する allocation を、計上先の組織から解決する（F01.2.1 §9.2 #14）。
     *
     * <ol>
     *   <li>チーム個別の割当（{@code team_id = T}）を持ち、T が ACTIVE 加盟している組織。作成時に
     *       重なる期間は 1 組織に限られるので通常 1 件。複数なら決められないのでスキップ</li>
     *   <li>無ければ、T が ACTIVE 加盟している組織のうち、組織全体割当（{@code team_id IS NULL}）を持つ組織。
     *       ちょうど 1 件のときだけ採用する。複数の親が組織全体割当を持つ場合は計上先を決められないため、
     *       任意の 1 件に計上せずスキップする</li>
     * </ol>
     */
    public static Optional<ShiftBudgetAllocationEntity> resolve(ShiftBudgetAllocationRepository allocationRepository,
                                                                 Long teamId, LocalDate slotDate) {
        List<Long> teamScopeOrgIds = allocationRepository
                .findOrganizationIdsWithTeamAllocationContaining(teamId, slotDate);
        if (teamScopeOrgIds.size() > 1) {
            log.error("F08.7 hook: 同じチーム・日付に複数の組織が割当を持つ（重複禁止の破れ）。計上しない: "
                    + "teamId={}, slotDate={}, organizationIds={}", teamId, slotDate, teamScopeOrgIds);
            return Optional.empty();
        }
        if (teamScopeOrgIds.size() == 1) {
            return allocationRepository.findContainingPeriod(
                    teamScopeOrgIds.get(0), teamId, slotDate);
        }
        List<Long> orgWideOrgIds = allocationRepository
                .findOrganizationIdsWithOrgWideAllocationContaining(teamId, slotDate);
        if (orgWideOrgIds.size() == 1) {
            return allocationRepository.findContainingPeriod(orgWideOrgIds.get(0), null, slotDate);
        }
        return Optional.empty();
    }
}
