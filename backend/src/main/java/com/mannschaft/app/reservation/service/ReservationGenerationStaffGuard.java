package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 枠の自動生成で、テンプレの担当者が今も担当スタッフになれるかを判定し、なれない人のテンプレを警告する
 * （CMP-261216-1048 PR-3。マスター裁定 2026-12-16。F03.4.2「担当者の警告」）。
 *
 * <p>{@link ReservationSlotGenerationService} の 2 つの入口（{@code generateInternal}・{@code generateSingleDay}）が、
 * 5 つの業務の操作（テンプレの保存・営業時間の保存・日次バッチ・手動 generate・臨時営業）のすべてでチャンクより前に呼ぶ。</p>
 *
 * <ul>
 *   <li>判定は自前で書かず {@link ScopeContentAccessGate#filterActiveTeamStaff}（カルテ・施術記録・予約の作成と更新と同じ正本）を
 *       1 実行につき 1 本で使う。担当者が 0 人なら照会しない。<b>照会が例外なら投げる</b>（担当者になれないとみなして全部の枠を
 *       担当なしで作ることはしない。生成全体が失敗する）。</li>
 *   <li>担当者になれない人のテンプレからは<b>枠を作るが担当は NULL</b> にする（予約の受付は止めない）。</li>
 *   <li>警告（宛先の解決と確保・発行）の失敗は生成を止めない（log.warn）。宛先は警告のトランザクションの外で先に解決する:
 *       {@link ScopeContentAccessGate#listActiveTeamAdminRecipients}（在籍中の ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN を、
 *       MEMBER 種別・脱退／アーカイブなし・SUPPORTER 行なし・利用者が未削除かつ ACTIVE に絞る）。認可の読み取りは門だけを通し、
 *       role の Service を直接呼ばない（D-3T）。通知は sourceId=null で可視性の検査が働かないため、この選定がすべて。</li>
 * </ul>
 *
 * <p>トランザクションを開かない（確保・解除は {@link ReservationTemplateStaffWarningService} の REQUIRES_NEW）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReservationGenerationStaffGuard {

    /** 通知の宛先の DEPUTY_ADMIN に要る権限（予約通知の宛先と同じ）。 */
    static final String RECIPIENT_PERMISSION = ReservationManageAccessGate.MANAGE_RESERVATIONS;

    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ReservationTemplateStaffWarningService warningService;

    /**
     * その実行で枠を作り得るテンプレについて、枠に書く担当者を決め、担当者になれない人のテンプレを警告する。
     *
     * @param teamId  チーム ID
     * @param targets その実行で枠を作り得るテンプレ（検知の対象）
     * @return テンプレ ID → 枠に書く担当者（なれる人はその人、なれない人と担当者なしは null）
     * @throws RuntimeException 担当資格の一括照会の失敗（そのまま投げる）
     */
    public Map<UUID, Long> resolveStaffForGeneration(Long teamId, Collection<ReservationSlotTemplateEntity> targets) {
        Map<UUID, Long> staffByTemplate = new HashMap<>();
        if (targets == null || targets.isEmpty()) {
            return staffByTemplate;
        }
        List<Long> staffIds = targets.stream()
                .map(ReservationSlotTemplateEntity::getStaffUserId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (staffIds.isEmpty()) {
            targets.forEach(t -> staffByTemplate.put(t.getId(), null));
            return staffByTemplate;
        }
        // 判定の正本（1 実行につき 1 本）。例外は握らない。
        Set<Long> assignableStaff = scopeContentAccessGate.filterActiveTeamStaff(teamId, staffIds);

        Map<UUID, Long> unassignable = new LinkedHashMap<>();
        Map<UUID, Long> assignableNotified = new LinkedHashMap<>();
        for (ReservationSlotTemplateEntity template : targets) {
            Long staff = template.getStaffUserId();
            if (staff == null) {
                staffByTemplate.put(template.getId(), null);
            } else if (assignableStaff.contains(staff)) {
                staffByTemplate.put(template.getId(), staff);
                if (template.getStaffWarningNotifiedAt() != null) {
                    assignableNotified.put(template.getId(), staff);
                }
            } else {
                staffByTemplate.put(template.getId(), null);
                unassignable.put(template.getId(), staff);
            }
        }
        warn(teamId, unassignable, assignableNotified);
        return staffByTemplate;
    }

    /** 警告（宛先の解決・確保・発行）。失敗しても生成は続ける。 */
    private void warn(Long teamId, Map<UUID, Long> unassignable, Map<UUID, Long> assignableNotified) {
        if (unassignable.isEmpty() && assignableNotified.isEmpty()) {
            return;
        }
        try {
            List<Long> recipients = unassignable.isEmpty() ? List.of() : resolveRecipients(teamId);
            warningService.claimAndPublish(teamId, unassignable, assignableNotified, recipients);
        } catch (RuntimeException e) {
            log.warn("予約枠テンプレの担当者の警告に失敗しました（生成は続けます。次の検知で確保し直せます）: teamId={}, "
                    + "unassignableTemplates={}", teamId, unassignable.keySet(), e);
        }
    }

    /** 宛先: 在籍中の ADMIN と、MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN（両ロールで在籍の条件を揃える）。 */
    private List<Long> resolveRecipients(Long teamId) {
        List<Long> recipients = scopeContentAccessGate.listActiveTeamAdminRecipients(teamId, RECIPIENT_PERMISSION);
        return recipients == null ? List.of() : recipients;
    }
}
