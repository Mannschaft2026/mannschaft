package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.ChartErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * カルテの管理経路の認可（CMP-261205-2113）。
 *
 * <p>カルテ（顧客の施術記録・アレルギー等）はチームの管理者だけが扱う。管理者とは
 * チームの ADMIN、または {@code MANAGE_CHARTS} を持つ DEPUTY_ADMIN（既定では DEPUTY_ADMIN は持たない）。
 * MEMBER・SUPPORTER・GUEST・非所属・SYSTEM_ADMIN（チームの管理者でない場合）は 403（COMMON_002）。</p>
 *
 * <p>判定は {@link ScopeContentAccessGate} を通す（中身の読み取り資格 → 管理権限の順）。
 * 呼び出し側は対象カルテを引く前に呼ぶこと（存在の有無で応答を変えないため。他チームのカルテ ID は
 * 自チームの経路で引いても 404 になる）。</p>
 *
 * <p>{@code @Transactional} を持たない（認可の境界は D-3T の走査が止まる門に置く）。</p>
 */
@Component
@RequiredArgsConstructor
public class ChartAccessAuthorizer {

    private static final String SCOPE_TEAM = "TEAM";

    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * カルテの管理経路を要求する。管理者でなければ 403（COMMON_002）。
     *
     * @param userId 操作者
     * @param teamId 経路のチーム ID
     */
    public void requireManage(Long userId, Long teamId) {
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, SCOPE_TEAM);
        // MANAGE_CHARTS は V288 で登録（ADMIN にだけ既定付与。権限名カタログの番人が文字列リテラルを照合する）
        if (!scopeContentAccessGate.hasScopeAdminOrPermission(userId, teamId, SCOPE_TEAM, "MANAGE_CHARTS")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * カルテの顧客がチームに在籍する有効な正式メンバーであることを要求する（CMP-261205-2114）。
     * 満たさなければ 422（CHART_015）。存在しない利用者・null（匿名化済み）も同じ 422 にし、利用者の有無を漏らさない。
     *
     * <p>作成・コピーで {@link #requireManage} の後、保存の前に呼ぶ（管理者でない人には 403 を先に返す）。</p>
     *
     * @param customerUserId 顧客の利用者 ID（null 可）
     * @param teamId         経路のチーム ID
     */
    public void requireCustomerInTeam(Long customerUserId, Long teamId) {
        if (!scopeContentAccessGate.isActiveRegularTeamMember(customerUserId, teamId)) {
            throw new BusinessException(ChartErrorCode.CUSTOMER_NOT_IN_TEAM);
        }
    }

    /**
     * カルテの担当者がチームの管理者として在籍する有効な利用者であることを要求する（CMP-261206-1753）。
     * 満たさなければ 422（CHART_022）。存在しない利用者・他チーム・脱退・SUPPORTER・MEMBER・GUEST・
     * ACTIVE でない利用者も同じ 422 にし、利用者の有無や理由を漏らさない。
     *
     * <p>null は「担当者なし」として照会せずに通す。作成・コピーでは顧客の検証の後、更新では送られた担当者が null でなければ
     * 変えていなくても毎回（CMP-261207-0105）、いずれも {@link #requireManage} の後・保存の前に呼ぶ。</p>
     *
     * <p>判定から保存までの間に担当者の在籍・ロールが変わる競合（TOCTOU）は扱わない（設計書 F07.4「担当者（staff_user_id）の条件」）。</p>
     *
     * @param staffUserId 担当者の利用者 ID（null 可）
     * @param teamId      経路のチーム ID
     */
    public void requireStaffInTeam(Long staffUserId, Long teamId) {
        if (staffUserId == null) {
            return;
        }
        if (!scopeContentAccessGate.isActiveTeamStaff(staffUserId, teamId)) {
            throw new BusinessException(ChartErrorCode.STAFF_NOT_IN_TEAM);
        }
    }

    /**
     * カルテの担当者候補（{@link #requireStaffInTeam} を通る利用者）の ID 一覧（昇順。CMP-261207-0105）。
     *
     * <p>判定は {@link ScopeContentAccessGate#listActiveTeamStaffIds} に委ね、{@link #requireStaffInTeam} と同じ
     * {@link ScopeContentAccessGate#isActiveTeamStaff} を共有する（候補に出る ⇔ 作成・更新・コピーが通る）。
     * 呼び出し側は先に {@link #requireManage} を呼ぶこと。</p>
     *
     * @param teamId 経路のチーム ID
     * @return 担当者になれる利用者 ID
     */
    public List<Long> listStaffCandidateIds(Long teamId) {
        return scopeContentAccessGate.listActiveTeamStaffIds(teamId);
    }
}
