package com.mannschaft.app.common.authzpatrol;

import java.util.Optional;

/**
 * 組（shard）ごとに作った実在資源の参照口（戦役 CMP-261216-0851 第2段。実装は資源隊）。
 *
 * <p>形は契約隊の {@code docs/security/authz_matrix_patrol_stage2_contracts.md} §6.3。主体隊が使うのは {@link #valueFor} だけ
 * （子資源の存在秘匿 AC-12・越境 AC-13 の URL を作る）。資源隊の実装が入るまでは {@code AuthzMatrixPatrolBase#resources()} が
 * null を返し、子資源の検査は「資源未対応」として集計に出る（黙って飛ばさない）。</p>
 */
public interface PatrolResourceIds {

    /**
     * パス変数の値。資源変数でない、または作っていない種別なら empty。{@code spec.tenant()} が
     * {@link PatrolEngine.Tenant#MISSING} なら不在の子 ID（{@code 999999999}・不在 UUID など）を返す。
     */
    Optional<String> valueFor(PatrolRow row, String varName, String prevSegment, PatrolEngine.UrlSpec spec);
}
