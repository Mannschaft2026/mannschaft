package com.mannschaft.app.common;

/** 操作スコープの削除状態と閉鎖世代のコミット済みスナップショット。 */
public record ScopeClosureState(boolean deleted, long closureGeneration) {

    /** 削除済みスコープのIDと閉鎖世代だけを取得する射影。 */
    public interface DeletedGenerationRow {
        Long getId();

        Long getClosureGeneration();
    }
}
