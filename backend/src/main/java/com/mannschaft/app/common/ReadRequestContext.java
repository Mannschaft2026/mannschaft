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
 * <p>HTTP の要求の外（WebSocket・非同期処理・バッチ等）は判別できないため、読み取り側（上限を課す側）に倒す（fail-closed）。</p>
 */
public final class ReadRequestContext {

    private ReadRequestContext() {
    }

    /** 読み取りの要求（HTTP の GET / HEAD、または HTTP の要求の外）なら true。 */
    public static boolean isReadRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) {
            String method = servlet.getRequest().getMethod();
            return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        }
        return true;
    }
}
