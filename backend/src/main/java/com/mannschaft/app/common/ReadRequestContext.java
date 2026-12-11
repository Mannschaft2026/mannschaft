package com.mannschaft.app.common;

import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 現在の処理が「読み取りの要求」かを判定する（CMP-261124-0159 PR-SA・F00 §20.2 規則 9）。
 *
 * <p>{@code @PreAuthorize} の管理者判定（{@code AccessGuard}）と秘匿ゲートの管理者短絡（{@link ScopeConcealingAccessGate}）は
 * 読み取りと書き込みの両方の経路から呼ばれる共通部品で、呼び出し箇所から意図を受け取れない。そこで HTTP の安全なメソッド
 * （{@code GET} / {@code HEAD}。RFC 9110 §9.2.1）を読み取りとみなし、非公開チームの親チーム上限（在籍の無いロールを管理者扱い
 * しない）を読み取りにだけ AND する。書き込み（{@code POST} / {@code PUT} / {@code PATCH} / {@code DELETE}）の管理者判定は
 * 本戦役前と同一（在籍の無い {@code user_roles} の ADMIN / DEPUTY_ADMIN も管理者として通す既存契約。F00 §20.5.1 の
 * 「書き込みは不変条件に依拠する」と同じ扱い）。</p>
 *
 * <p>書き込みとみなすのは {@code POST} / {@code PUT} / {@code PATCH} / {@code DELETE} だけで、それ以外（{@code GET} / {@code HEAD}・
 * 不明なメソッド・HTTP の要求の外（WebSocket・非同期処理・バッチ等））は読み取り側（上限を課す側）に倒す（fail-closed）。</p>
 */
public final class ReadRequestContext {

    private ReadRequestContext() {
    }

    /** 読み取りの要求（書き込みのメソッド POST / PUT / PATCH / DELETE 以外。HTTP の要求の外を含む）なら true。 */
    public static boolean isReadRequest() {
        return !isWriteRequest();
    }

    /**
     * HTTP の書き込みのメソッド（POST / PUT / PATCH / DELETE）の要求なら true。
     *
     * <p>共通の門は、閲覧者本人の読み取り用の SYSTEM_ADMIN の上限免除（区分 (a)）を書き込みの要求では効かせない
     * （書き込み・参加・編集の資格へ閲覧用の免除を広げない。CMP-261124-0159 PR-SA・F00 §20.2 規則 6）。</p>
     */
    public static boolean isWriteRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) {
            String method = servlet.getRequest().getMethod();
            return "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                    || "PATCH".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method);
        }
        return false;
    }
}
