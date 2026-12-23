package com.mannschaft.app.budget.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-260909-2152 Codex r7 P2: 訂正の書込み TX（{@link ShiftBudgetCorrectionCommandService#record}）は、年度行・原仕訳・
 * 締め記録のロックを持ったまま別の接続（{@link Propagation#REQUIRES_NEW}）を取らない。
 *
 * <p>同じ年度への並行要求が接続プールを埋めると、後続の要求は年度行を待ち、先頭の要求は別の接続を待つため、接続の
 * タイムアウトまで進めない。対象の訂正行の勤務枠は書込み TX の前に読む（{@link ShiftBudgetCorrectionCommandService#withTargetSlot}）。
 * 書込み TX が依存する Bean に REQUIRES_NEW のメソッドがあれば、書込み TX の中から別の接続を取る経路になりうるため red にする。</p>
 */
@DisplayName("CMP-260909-2152 試練74 訂正の書込み TX はロックを持ったまま別の接続を取らない")
class ShiftBudgetCorrectionTxBoundaryTest {

    @Test
    @DisplayName("試練74 訂正の書込み TX が依存する Bean に REQUIRES_NEW のメソッドが無い")
    void 試練74_書込みTXの依存にREQUIRES_NEWが無い() {
        List<String> requiresNew = new ArrayList<>();
        for (Field field : ShiftBudgetCorrectionCommandService.class.getDeclaredFields()) {
            Class<?> type = field.getType();
            if (!type.getName().startsWith("com.mannschaft.app.")) {
                continue;
            }
            for (Method method : type.getDeclaredMethods()) {
                Transactional tx = method.getAnnotation(Transactional.class);
                if (tx != null && tx.propagation() == Propagation.REQUIRES_NEW) {
                    requiresNew.add(type.getSimpleName() + "#" + method.getName());
                }
            }
        }
        for (Method method : ShiftBudgetCorrectionCommandService.class.getDeclaredMethods()) {
            Transactional tx = method.getAnnotation(Transactional.class);
            if (tx != null && tx.propagation() == Propagation.REQUIRES_NEW) {
                requiresNew.add("ShiftBudgetCorrectionCommandService#" + method.getName());
            }
        }
        assertThat(requiresNew).as("書込み TX の中から別の接続を取る経路").isEmpty();
    }
}
