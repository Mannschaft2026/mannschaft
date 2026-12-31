package com.mannschaft.app.todo.security;

import com.mannschaft.app.todo.ProjectVisibility;

import java.util.HashSet;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * 利用者がプロジェクトを見られる所（マイページの集約の検索条件）。
 *
 * @param regularScopeIds       正式メンバー以上の所（全件を見られる）
 * @param supporterScopeIds     中身を見られるサポーターの所
 * @param supporterVisibilities サポーターの所で見られる公開範囲
 */
public record ViewableProjectScopes(Set<Long> regularScopeIds, Set<Long> supporterScopeIds,
                                    Set<ProjectVisibility> supporterVisibilities) {

    /**
     * 開いている所（削除済み・承認前でない所）だけに絞る。
     *
     * @param filterOpenIds スコープ ID の集合から、開いている所だけを返す照会（まとめて1回だけ呼ぶ）
     */
    public ViewableProjectScopes keepOpen(UnaryOperator<Set<Long>> filterOpenIds) {
        Set<Long> all = new HashSet<>(regularScopeIds);
        all.addAll(supporterScopeIds);
        Set<Long> open = filterOpenIds.apply(all);
        return new ViewableProjectScopes(
                regularScopeIds.stream().filter(open::contains).collect(Collectors.toSet()),
                supporterScopeIds.stream().filter(open::contains).collect(Collectors.toSet()), supporterVisibilities);
    }

    /** 見られる所が1つも無いか。 */
    public boolean isEmpty() {
        return regularScopeIds.isEmpty() && supporterScopeIds.isEmpty();
    }
}
