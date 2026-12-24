package com.mannschaft.app.gdpr.api;

/** ナレッジベースが所有する退会者設定の消去を手動で再試行する窓口。 */
public interface KnowledgebaseSettingsPurgeParticipant {

    /** 所有側での消去が確定した場合に true を返す。完了状態の更新は GDPR が行う。 */
    boolean retryPurge(Long userId);
}
