package com.mannschaft.app.team.service;

import com.mannschaft.app.team.repository.TeamUniformSetRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 他ドメイン（大会のメンバー表など）が {@code TeamUniformSetRepository} に直接依存せず、
 * ユニフォームセットの所有を確認するための窓口（CMP-261201-2239）。
 *
 * <p>論理削除済みのセットは存在しない扱いにする（Entity の {@code @SQLRestriction}）。</p>
 */
@Service
@RequiredArgsConstructor
public class TeamUniformSetLookupService {

    private final TeamUniformSetRepository uniformSetRepository;

    /**
     * 指定のユニフォームセットが、指定のチームのものとして存在するか。
     * 存在しない・論理削除済み・他チームのセットはいずれも false（存在の有無を区別しない）。
     */
    public boolean existsOwnedByTeam(UUID uniformSetId, Long teamId) {
        return uniformSetId != null && teamId != null
                && uniformSetRepository.findByIdAndTeamId(uniformSetId, teamId).isPresent();
    }
}
