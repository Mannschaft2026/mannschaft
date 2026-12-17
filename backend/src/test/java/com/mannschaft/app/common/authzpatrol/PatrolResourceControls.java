package com.mannschaft.app.common.authzpatrol;

/**
 * 資源隊の書き込みの許可リスト（戦役 CMP-261216-0851 第2段。中身は資源隊が書く）。
 *
 * <p>契約隊 §6.2 の取り決めどおり、{@code AuthzMatrixPatrolBase#writePolicy()} を「両隊の新規ファイルを順に呼ぶ 2 段の形」にした
 * 主体隊が、未作成の資源隊のファイルの雛形として空の {@link #register} を置いた。資源隊はこのファイルの中身だけを変える。</p>
 */
final class PatrolResourceControls {

    private PatrolResourceControls() {
    }

    /** 実在資源を要る書き込みの正常対照を登録する（雛形: まだ何も登録しない）。{@code resources} は null のことがある。 */
    static void register(PatrolWritePolicy.Builder b, PatrolResourceIds resources) {
    }
}
