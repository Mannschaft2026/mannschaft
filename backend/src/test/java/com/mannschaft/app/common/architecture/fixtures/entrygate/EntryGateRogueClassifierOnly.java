package com.mannschaft.app.common.architecture.fixtures.entrygate;

import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;

/**
 * 番人 {@code MembersOnlyTeamEntryChokePointTest} の自己検査用。静的なロール分類（{@code isSupporterOrGuestRole}）だけを呼び、
 * ロック付きの公開範囲判定（{@code assertSupporterEntryAllowed} / {@code lockAndCheckMembersOnly}）を呼ばない見本
 * （関所から判定を削除した状態。本番コードには置かない）。
 */
public class EntryGateRogueClassifierOnly {

    public boolean classifyOnly(String roleName) {
        return MembersOnlyTeamEntryGuard.isSupporterOrGuestRole(roleName);
    }
}
