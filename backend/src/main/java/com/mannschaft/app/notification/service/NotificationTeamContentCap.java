package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 通知の読み出し時の親チーム上限（CMP-261124-0159 PR-N・F00 §20.3.1・AC-0159-39）。
 *
 * <p>送り元スコープが非公開チーム（{@code MEMBERS_AND_ABOVE}）で、閲覧者がそのチームの正式メンバー以上でない通知を、
 * 通知一覧・未読件数・通知の個別操作（既読・未読戻し・スヌーズ）・個人ダッシュボードのお知らせ欄・統合インボックスから外す。
 * 行は削除しない（K-4。既に送った Web Push・メールの本文は取り消せない）。非公開化で外したことを知らせる通知は
 * 受信者本人（{@code PERSONAL}）のスコープで保存されるため、この除外の対象にならない。</p>
 *
 * <p>判定は共通の門の一括版 {@link ScopeContentAccessGate#findTeamIdsBeyondContentCap}（閲覧者本人の読み取り＝区分 (a)）を
 * 1 回だけ呼ぶ。候補は本人宛ての通知の送り元チーム ID（重複なし）で、通知の件数・チーム数に比例して問い合わせを増やさない。
 * 公開側のチーム（および脱退した公開チーム）の通知は従来どおり出す（在籍の有無で絞る {@code filterAccessibleTeamIds} では
 * 公開チームを脱退した人の過去の通知まで消えてしまい、公開側の挙動が変わるため、上限を越えるものだけを返す一括版を使う）。</p>
 *
 * <p>トランザクションを持たない（呼び出し側の読み取りトランザクションに参加する）。門は越境読み取り専用の認可境界（D-3T）。</p>
 */
@Component
@RequiredArgsConstructor
public class NotificationTeamContentCap {

    private static final String TEAM = "TEAM";

    private final NotificationRepository notificationRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 本人宛ての通知の送り元チームのうち、本人が親チーム上限を越えるチーム ID（読み出しから外すチーム）。
     *
     * @param userId 閲覧者本人
     * @return 外すチーム ID（無ければ空集合。空のときは呼び出し側が従来のクエリを使う）
     */
    public Set<Long> findHiddenTeamIds(Long userId) {
        if (userId == null) {
            return Set.of();
        }
        List<Long> teamIds = notificationRepository.findDistinctTeamScopeIdsByUserId(userId);
        if (teamIds == null || teamIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> hidden = scopeContentAccessGate.findTeamIdsBeyondContentCap(userId, teamIds);
        return hidden == null ? Set.of() : hidden;
    }

    /**
     * 指定のチーム ID 群（フォルダ内のチーム等）のうち、本人が親チーム上限を越えるもの。
     *
     * @param userId  閲覧者本人
     * @param teamIds 候補のチーム ID
     * @return 外すチーム ID
     */
    public Set<Long> findHiddenTeamIds(Long userId, List<Long> teamIds) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> hidden = scopeContentAccessGate.findTeamIdsBeyondContentCap(userId, teamIds);
        return hidden == null ? Set.of() : hidden;
    }

    /**
     * 通知 1 件が本人に見えないか（通知の個別操作用）。不在の通知と同一の応答にするため、呼び出し側は真なら不在と同じ例外を投げる。
     *
     * <p>応答で通知の中身を返す読み取り相当の操作（既読・未読戻し・スヌーズは POST だが本人の行の状態だけを変え、通知を返す）なので、
     * 一覧と同じ区分 (a) を明示する（{@link ScopeContentAccessGate#isBeyondTeamContentCapUnlessSystemAdminForContentRead}。
     * 一覧に出る通知と個別操作の結果を食い違わせない）。</p>
     */
    public boolean isHidden(Long userId, NotificationScopeType scopeType, Long scopeId) {
        if (scopeType != NotificationScopeType.TEAM || scopeId == null) {
            return false;
        }
        return scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdminForContentRead(userId, scopeId, TEAM);
    }
}
