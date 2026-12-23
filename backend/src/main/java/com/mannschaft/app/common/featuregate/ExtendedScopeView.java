package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.HeaderKind;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collections;
import java.util.List;

/**
 * 範囲外機能の<b>表示版</b>（開放中 {@code OPEN}／閉鎖中 {@code CLOSED}）を 1 つの要求の中で確定させ、
 * 保存のときに FE が添えた表示版と照合する部品（陣 A4-7 T0）。
 *
 * <h2>何のためにあるか</h2>
 * <p>範囲外を隠した一覧（モジュール・通知種別・権限・一般機能の表示）を取得したときの開閉状態を FE に持たせ、保存のときに
 * 要求ヘッダ {@value #HEADER_NAME} として添えさせる。保存の時点で開閉が変わっていれば、更新せずに 409
 * {@code FEATURE_GATE_002} を返す。これで「閉鎖中の画面から開放後に保存して、非表示だった値を消す」事故と、その逆向きの事故を防ぐ。
 * 表示版は<b>楽観ロックの代わりにはならない</b>（同じ状態に戻る間の別の利用者の編集は検出しない）。</p>
 *
 * <h2>使い方</h2>
 * <ul>
 *   <li>{@link #current()}: 絞り込みに使う開閉の<b>確定値</b>。要求属性にあればそれを使い、無ければ
 *       {@link ExtendedScopeGate#isOpen()} を 1 回だけ評価して属性に保存する。一覧の絞り込みと応答ヘッダが必ず同じ値になる。
 *       キャッシュされた結果の中（{@code @Cacheable} のメソッド内）では呼ばない。</li>
 *   <li>{@link #requireMatch()}: 書き込みの Service が、<b>認可と在籍の確認の後・閉鎖の判定の前</b>に呼ぶ。区分（任意／必須）は
 *       {@link ExtendedScopeViewTargets} の一覧から引く（{@link ExtendedScopeViewInterceptor} が要求属性に残す）。
 *       区分を明示する {@link #requireMatch(HeaderKind)} もある。</li>
 * </ul>
 *
 * <h2>HTTP 要求がないとき（Service を直接呼ぶ試験・バッチ）の契約</h2>
 * <ul>
 *   <li>{@link #current()} は毎回 {@link ExtendedScopeGate#isOpen()} を評価する（保存先の属性が無い）。</li>
 *   <li>{@code requireMatch} はヘッダを照合しない（OPTIONAL・REQUIRED とも素通し）。省くのは<b>ヘッダの検証の境界だけ</b>で、
 *       認可と閉鎖の判定は呼び出し側が省いてはならない。</li>
 * </ul>
 *
 * <h2>照合の順序（陣立て書 §2-0）</h2>
 * <p>ヘッダの形式（無い・不正）なら 400 {@code FEATURE_GATE_003}、形式が正しく現在と違えば 409 {@code FEATURE_GATE_002}。
 * 閉鎖の 403 {@code FEATURE_GATE_001} はこの後で呼び出し側が判定する。</p>
 */
@Component
@RequiredArgsConstructor
public class ExtendedScopeView {

    /** 表示版を運ぶ HTTP ヘッダ（応答では確定値、書き込みの要求では FE が取得時に受け取った値）。 */
    public static final String HEADER_NAME = "X-Extended-Scope-View";

    /** 要求属性: 確定した表示版（{@link Mode}）。 */
    static final String MODE_ATTRIBUTE = ExtendedScopeView.class.getName() + ".mode";

    /** 要求属性: 対象一覧から引いたヘッダ区分（{@link HeaderKind}）。{@link ExtendedScopeViewInterceptor} が残す。 */
    static final String KIND_ATTRIBUTE = ExtendedScopeView.class.getName() + ".kind";

    /** 表示版。開放中は {@link #OPEN}、閉鎖中（行が無い場合を含む）は {@link #CLOSED}。 */
    public enum Mode {
        OPEN, CLOSED;

        /** 開放中か。 */
        public boolean isOpen() {
            return this == OPEN;
        }
    }

    private final ExtendedScopeGate extendedScopeGate;

    /**
     * いまの表示版を返す。HTTP 要求の中では要求属性に保存して 1 要求 1 回だけ評価する。
     *
     * @return 開放中は {@link Mode#OPEN}、閉鎖中は {@link Mode#CLOSED}
     */
    public Mode current() {
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return evaluate();
        }
        Object cached = request.getAttribute(MODE_ATTRIBUTE);
        if (cached instanceof Mode mode) {
            return mode;
        }
        Mode mode = evaluate();
        request.setAttribute(MODE_ATTRIBUTE, mode);
        return mode;
    }

    /** いまの表示版が閉鎖中か（{@link #current()} の読みやすさのための別名）。 */
    public boolean isClosed() {
        return current() == Mode.CLOSED;
    }

    /**
     * 要求ヘッダの表示版を、対象一覧の区分に従って照合する。
     * 区分が付いていない要求（一覧に載っていない API から呼ばれた場合）は {@link HeaderKind#OPTIONAL} と同じに扱う。
     *
     * @throws BusinessException ヘッダの形式が不正なら {@code FEATURE_GATE_003}（400）、現在と違えば {@code FEATURE_GATE_002}（409）
     * @throws IllegalStateException 対象一覧の区分が {@link HeaderKind#RESPONSE_ONLY} の API から呼ばれたとき（実装の誤り）
     */
    public void requireMatch() {
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return;
        }
        Object kind = request.getAttribute(KIND_ATTRIBUTE);
        if (kind == HeaderKind.RESPONSE_ONLY) {
            throw new IllegalStateException("応答ヘッダだけの対象（GET）で表示版の照合は呼べない: "
                    + request.getMethod() + " " + request.getRequestURI());
        }
        requireMatch(kind instanceof HeaderKind k ? k : HeaderKind.OPTIONAL);
    }

    /**
     * 要求ヘッダの表示版を、指定した区分で照合する。
     *
     * @param kind {@link HeaderKind#OPTIONAL}（ヘッダが無ければ素通し）または {@link HeaderKind#REQUIRED}（無ければ 400）
     * @throws BusinessException ヘッダの形式が不正なら {@code FEATURE_GATE_003}（400）、現在と違えば {@code FEATURE_GATE_002}（409）
     * @throws IllegalArgumentException {@link HeaderKind#RESPONSE_ONLY} を渡したとき
     */
    public void requireMatch(HeaderKind kind) {
        if (kind == HeaderKind.RESPONSE_ONLY) {
            throw new IllegalArgumentException("RESPONSE_ONLY は照合の対象ではない");
        }
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return;
        }
        List<String> values = Collections.list(request.getHeaders(HEADER_NAME));
        if (values.isEmpty()) {
            if (kind == HeaderKind.REQUIRED) {
                throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_003);
            }
            return;
        }
        Mode sent = values.size() == 1 ? parse(values.get(0)) : null;
        if (sent == null) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_003);
        }
        if (sent != current()) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_002);
        }
    }

    private Mode evaluate() {
        return extendedScopeGate.isOpen() ? Mode.OPEN : Mode.CLOSED;
    }

    /** 大文字小文字・前後の空白を許さず、{@code OPEN}／{@code CLOSED} だけを受け付ける。それ以外は null。 */
    private static Mode parse(String value) {
        if (Mode.OPEN.name().equals(value)) {
            return Mode.OPEN;
        }
        if (Mode.CLOSED.name().equals(value)) {
            return Mode.CLOSED;
        }
        return null;
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }
}
