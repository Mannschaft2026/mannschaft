package com.mannschaft.app.actionmemo.service;

import com.mannschaft.app.actionmemo.dto.AvailableTeamResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * F02.5 行動メモの投稿先チーム候補（CMP-261124-0159 PR-E2EFIX）。
 *
 * <p>候補の母集団は {@link ActionMemoScopeService#getAvailableTeams}（{@code user_roles ∪ memberships} の所属チーム）。
 * そこから、投稿（書き込み）の判定と同じ基準で投稿できないチームを除く。基準は共通の門の区分 (b)
 * （{@link ScopeContentAccessGate#findTeamIdsBeyondContentCapWithoutExemption}。SYSTEM_ADMIN の免除なし）で、
 * 非公開チーム（{@code MEMBERS_AND_ABOVE}）では正式メンバー以上だけが残る。在籍を失って {@code user_roles} のロールだけが
 * 残った元管理者・サポーター・ゲストには、非公開チームを候補として出さない（チーム名を見せない）。
 * 公開側のチームは除かない（本戦役前と同じ候補）。投稿の経路
 * （{@link ActionMemoPublishingService#publishToTeam} / {@link ActionMemoPublishingService#publishDailyToTeam}）も
 * 同じ区分 (b) の {@link ScopeContentAccessGate#isBeyondTeamContentCap} で拒否する。</p>
 *
 * <p>トランザクションを開かない（{@link ActionMemoScopeService} の読み取りと門の照会を組み合わせるだけ。
 * 門の照会は候補チーム数に比例しない一括判定）。</p>
 */
@Service
@RequiredArgsConstructor
public class ActionMemoPostTargetService {

    private final ActionMemoScopeService actionMemoScopeService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 投稿先として選べるチームの一覧を返す。
     *
     * @param userId 現在のユーザー ID
     * @return 投稿できる所属チーム（入力順）
     */
    public List<AvailableTeamResponse> getAvailableTeams(Long userId) {
        List<AvailableTeamResponse> teams = actionMemoScopeService.getAvailableTeams(userId);
        if (teams.isEmpty()) {
            return teams;
        }
        Set<Long> beyondCap = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(
                userId, teams.stream().map(AvailableTeamResponse::getId).toList());
        if (beyondCap.isEmpty()) {
            return teams;
        }
        return teams.stream().filter(team -> !beyondCap.contains(team.getId())).toList();
    }
}
