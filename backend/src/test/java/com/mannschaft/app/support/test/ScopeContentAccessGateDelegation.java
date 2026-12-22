package com.mannschaft.app.support.test;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;

/**
 * CMP-261124-0159: 単体テストで共通の門 {@link ScopeContentAccessGate} のモックを、公開側のチームでの門の挙動
 * （{@link AccessControlService#isMember} / {@link AccessControlService#checkMembership} と同じ判定）へ委譲させる。
 *
 * <p>門への置き換え前に {@code AccessControlService} の所属判定をスタブしていた既存の単体テストを、そのスタブのまま
 * 効かせるための部品（親チーム上限＝非公開チームの分岐は返さない。上限そのものは門の単体テスト・Matrix IT が固定する）。
 * スタブは lenient（使わないテストでも厳格スタブの違反にしない）。</p>
 */
public final class ScopeContentAccessGateDelegation {

    private ScopeContentAccessGateDelegation() {
    }

    /** 門のモックの読み取り・書き込み用の判定を、所属判定のモックへ委譲する。 */
    public static void delegateTo(ScopeContentAccessGate gate, AccessControlService accessControlService) {
        lenient().when(gate.canAccessScopeContent(any(), any(), any())).thenAnswer(invocation ->
                accessControlService.isMember(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2)));
        // 管理者判定（isScopeAdminOrAbove）は checkAdminOrAbove のスタブ（拒否の例外）に従わせる
        lenient().when(gate.isScopeAdminOrAbove(any(), any(), any())).thenAnswer(invocation -> {
            try {
                accessControlService.checkAdminOrAbove(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2));
                return true;
            } catch (com.mannschaft.app.common.BusinessException e) {
                return false;
            }
        });
        // CMP-261124-0159 PR-SA: 免除なしの区分 (b) も公開側のチームでは所属判定と同一
        lenient().when(gate.canAccessScopeContentWithoutExemption(any(), any(), any())).thenAnswer(invocation ->
                accessControlService.isMember(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2)));
        lenient().doAnswer(invocation -> {
            accessControlService.checkMembership(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2));
            return null;
        }).when(gate).checkScopeContentAccess(any(), any(), any());
        lenient().doAnswer(invocation -> {
            accessControlService.checkMembership(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2));
            return null;
        }).when(gate).checkMembershipForWrite(any(), any(), any());
    }
}
