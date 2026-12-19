package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Purpose;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 書き込み系の巡回の許可リスト（戦役 CMP-261216-0851 第2段、AC-6）。
 *
 * <p>書き込み（POST/PUT/PATCH/DELETE）は、既定では<b>拒否が期待される主体</b>（{@link PatrolEngine#deniedSubjects}）でしか叩かない。
 * 正常に成功し得る書き込みを叩きたいときは、ここに<b>行（メソッド・パス）と主体を明示して</b>登録する。登録は 2 種類:</p>
 * <ul>
 *   <li>{@link #withControl}: 正常対照。対象スコープの権限者が 2xx で書き込めること（認可到達の確認）。</li>
 *   <li>{@link #withContract}: 個別契約。行ごとに期待する応答（ステータス）を決める（例: 競合で 409、上限で 422）。</li>
 * </ul>
 * <p>登録した書き込みも含め、すべての書き込み要求は {@code PatrolStateGuard} の検出・復元の対象になる（成功した変化は違反にしないが、
 * 次の要求の前に要求前の状態へ復元する）。登録のない主体で書き込もうとすると {@link PatrolEngine#requireWriteAllowed} が例外にする。
 * 登録の口は {@code AuthzMatrixPatrolBase#writePolicy()}（後続の資源隊・主体隊が編集する）。</p>
 */
public final class PatrolWritePolicy {

    /**
     * 登録された書き込み 1 件。
     *
     * @param expectedStatus 期待するステータス（0 は「期待どおり成功（2xx で、期待した Controller が処理）」）
     * @param body           JSON 本文（null は既定の空 JSON）
     */
    public record Contract(String method, String path, Subject subject, Purpose purpose, String body, int expectedStatus) {
    }

    private static final PatrolWritePolicy DENY_ONLY = new PatrolWritePolicy(Map.of());

    private final Map<String, List<Contract>> byRow;

    private PatrolWritePolicy(Map<String, List<Contract>> byRow) {
        this.byRow = byRow;
    }

    /** 拒否が期待される主体でしか書き込まない（正常対照・個別契約なし）。 */
    public static PatrolWritePolicy denyOnly() {
        return DENY_ONLY;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 対象行に登録された正常対照・個別契約（登録順）。 */
    public List<Contract> contractsOf(PatrolRow row) {
        return byRow.getOrDefault(row.method() + "\t" + row.path(), List.of());
    }

    public int size() {
        return byRow.values().stream().mapToInt(List::size).sum();
    }

    public static final class Builder {
        private final Map<String, List<Contract>> byRow = new HashMap<>();

        /** 正常対照: 対象スコープの権限者（通常 {@link Subject#ADMIN}）が 2xx で書き込めること。 */
        public Builder withControl(String method, String path, Subject subject, String body) {
            return add(new Contract(method, path, subject, Purpose.CONTROL, body, 0));
        }

        /** 個別契約: 行ごとに期待するステータスを決める。 */
        public Builder withContract(String method, String path, Subject subject, String body, int expectedStatus) {
            return add(new Contract(method, path, subject, Purpose.CONTRACT, body, expectedStatus));
        }

        private Builder add(Contract c) {
            if (c.subject() == Subject.UNAUTH) {
                throw new IllegalArgumentException("未認証は拒否が期待される主体。正常対照・個別契約には登録できない: " + c);
            }
            byRow.computeIfAbsent(c.method() + "\t" + c.path(), k -> new ArrayList<>()).add(c);
            return this;
        }

        public PatrolWritePolicy build() {
            return new PatrolWritePolicy(Map.copyOf(byRow));
        }
    }
}
