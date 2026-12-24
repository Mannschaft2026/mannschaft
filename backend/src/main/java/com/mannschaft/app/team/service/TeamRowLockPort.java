package com.mannschaft.app.team.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * チーム行の PESSIMISTIC_WRITE を、ほかのドメインの更新トランザクションから取るための公開 port（陣 A4-7 T1）。
 *
 * <p>template ドメインのモジュール切替とテンプレート適用は、有効件数の上限（無料プラン 10）を「件数の数え → 保存」で守る。
 * 一意制約では守れないので、同じチームの切替・適用どうしを、親であるチーム行のロックで直列化する（陣立て書 §2-2-5）。
 * 他ドメインの Repository を直接使わない（原則 D-5）ため、既存の {@code TeamRepository#findByIdForUpdate} を本 port 経由で呼ぶ。
 * 呼び出し側のトランザクションに参加する（REQUIRED。ロックは呼び出し側のコミット・rollback まで保つ）。ドメインをまたぐ MANDATORY は D-3P-1 が禁じるので使わない。この越境は D-3T の監査済み例外 {@code MODULE_LIMIT_SERIALIZATION}（マスター裁可 2026-12-23）として、入口と到達先を Repository 単位で固定している。</p>
 */
@Service
@RequiredArgsConstructor
public class TeamRowLockPort {

    private final TeamRepository teamRepository;

    /**
     * チーム行をロックする。論理削除済み・不存在は {@code TEAM_001}。
     *
     * @param teamId チーム ID
     */
    @Transactional
    public void lockForModuleChange(Long teamId) {
        teamRepository.findByIdForUpdate(teamId)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));
    }
}
