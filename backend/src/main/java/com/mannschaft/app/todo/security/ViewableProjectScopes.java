package com.mannschaft.app.todo.security;

import com.mannschaft.app.todo.ProjectVisibility;

import java.util.Set;

/**
 * 利用者がプロジェクトを見られる所（マイページの集約の検索条件）。
 *
 * @param regularScopeIds       正式メンバー以上の所（全件を見られる）
 * @param supporterScopeIds     中身を見られるサポーターの所
 * @param supporterVisibilities サポーターの所で見られる公開範囲
 */
public record ViewableProjectScopes(Set<Long> regularScopeIds, Set<Long> supporterScopeIds,
                                    Set<ProjectVisibility> supporterVisibilities) {

    /** 見られる所が1つも無いか。 */
    public boolean isEmpty() {
        return regularScopeIds.isEmpty() && supporterScopeIds.isEmpty();
    }
}
