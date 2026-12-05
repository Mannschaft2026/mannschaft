package com.mannschaft.app.payment;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F08.9 会費課金・ペイウォール（membership billing / paywall）専用エラーコード。
 *
 * <p><b>コード採番（衝突回避の根拠）:</b><br>
 * 決済ドメインには既に2系統のコードが存在する。
 * <ul>
 *   <li>{@link PaymentErrorCode}（F08.2 会員費決済）: {@code PAYMENT_001}〜{@code PAYMENT_027}</li>
 *   <li>{@link com.mannschaft.app.payment.connect.ConnectPaymentErrorCode}（F22.1 謝礼決済 Connect）:
 *       {@code PAYMENT_C001}〜{@code PAYMENT_C050}</li>
 * </ul>
 * 本 F08.9 では上記いずれとも文字列が重複しない独立プレフィックス {@code MEMBERSHIP_BILLING_xxx} を採用する。
 * コード文字列の重複は {@code GlobalExceptionHandler.ERROR_CODE_STATUS_MAP} の解決を曖昧にするため避ける。
 * （{@code PAYMENT_Cxxx} を継続採番すると将来 F22.1 の追番と衝突しうるため、ドメイン由来の独立系列を切る。）</p>
 *
 * <p><b>HTTP ステータス:</b> {@code GlobalExceptionHandler.ERROR_CODE_STATUS_MAP} に明示登録する。
 * {@code Severity.WARN} の既定は 400 のため、403/409 は登録漏れすると 400 にフォールバックする（#1279 前科）。</p>
 *
 * <p>設計書: docs/features/F08.9_membership_billing_paywall/03_security.md §2「代理払いの認可」</p>
 */
@Getter
@RequiredArgsConstructor
public enum MembershipBillingErrorCode implements ErrorCode {

    /**
     * 払い手が受益者の会費を払う権原を持たない（払い手 ≠ 受益者の核心 IDOR 対策）。403。
     *
     * <p>SELF（本人）/ GUARDIAN（保護者リンク）/ GUARDIAN_PROXY（後見切替中の保護者）/
     * ADMIN_MANUAL（scope ADMIN の手動記録）のいずれの権原も成立しない場合に投げる。</p>
     */
    MEMBERSHIP_PAYER_NOT_AUTHORIZED(
            "MEMBERSHIP_BILLING_001",
            "この受益者の会費を支払う権限がありません",
            Severity.WARN),

    /**
     * 既に有効な支払い記録が存在する（二重課金防止）。409。
     *
     * <p>同一受益者・同一 payment_item に対して既に PAID な記録がある場合に投げる。</p>
     */
    MEMBERSHIP_ALREADY_PAID(
            "MEMBERSHIP_BILLING_002",
            "この支払い項目には既に有効な支払い記録が存在します",
            Severity.WARN),

    /**
     * 後見切替セッション中（acting-as / {@code X-Proxy-For-User-Id} 付き）に、
     * 子の認証クリティカル操作（パスワード変更・2FA設定・メール変更・退会・退会取消）を
     * 代理しようとした（なりすまし防止の安全境界）。403。
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/03_security.md §3.2
     * 「切替セッションの安全境界（なりすまし防止）」。これらは認証クリティカルゆえ代理不可。</p>
     */
    MEMBERSHIP_AUTHENTICATION_CRITICAL_OPERATION(
            "MEMBERSHIP_BILLING_003",
            "後見切替セッション中はこの認証に関わる操作を代理で行えません",
            Severity.WARN),

    /**
     * 後見切替を開始しようとした子が年齢ポリシーで封印段階（中学生以降等）に達しているため切替できない。403。
     *
     * <p>{@code GuardianshipAgePolicyRegistry.forCountry(child.country_code).resolve(...).switchAllowed == false}
     * の場合に投げる。生年月日が解決できず安全側に封印された場合も本コード。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §2.2
     * （{@code GUARDIANSHIP_SWITCH_AGE_LOCKED}）／03_security.md §3「後見切替の年齢ゲート」。</p>
     */
    GUARDIANSHIP_SWITCH_AGE_LOCKED(
            "MEMBERSHIP_BILLING_004",
            "このお子さまは年齢到達のため後見切替できません",
            Severity.WARN),

    /**
     * 後見切替を開始しようとした相手に有効な保護者リンクが存在しない。403。
     *
     * <p>parental_consent_links（APPROVED）も care_links（ACTIVE PARENT）も成立しない場合に投げる。
     * 他人の子になりすます試行（IDOR）もここで弾く。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §2.2
     * （{@code GUARDIANSHIP_LINK_NOT_FOUND}）。</p>
     */
    GUARDIANSHIP_LINK_NOT_FOUND(
            "MEMBERSHIP_BILLING_005",
            "有効な保護者リンクが見つからないため後見切替できません",
            Severity.WARN),

    /**
     * 自立移行の引き継ぎ（パスワード設定リンク送付）に必要な子のメールアドレスが解決できない。400。
     *
     * <p>子が未登録メール かつ {@code childEmail} も未指定の場合に投げる。逆に子に既存メールが
     * あるのに {@code childEmail} を指定した場合（上書き要求＝メール変更フローの迂回）も本コードで弾く。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §2.3
     * （{@code handover/initiate}・子メールが無ければ保護者が登録）。</p>
     */
    GUARDIANSHIP_HANDOVER_EMAIL_REQUIRED(
            "MEMBERSHIP_BILLING_006",
            "引き継ぎにはお子さまのメールアドレスが必要です",
            Severity.WARN),

    /**
     * 協会請求（payment_requests）が見つからない。404。
     *
     * <p>存在しない／論理削除済み／IDOR（他テナント・他チーム宛て）を秘匿して 404 で返す。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §7。</p>
     */
    PAYMENT_REQUEST_NOT_FOUND(
            "MEMBERSHIP_BILLING_007",
            "請求が見つかりません",
            Severity.WARN),

    /**
     * 協会請求が現在の状態では実行できない操作（取消/支払いの状態制約）。409。
     *
     * <p>取消は DRAFT/SENT のみ、支払いは SENT/VIEWED/OVERDUE のみ。それ以外の状態からの操作で投げる。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §7。</p>
     */
    PAYMENT_REQUEST_INVALID_STATUS(
            "MEMBERSHIP_BILLING_008",
            "この請求は現在の状態ではその操作を実行できません",
            Severity.WARN),

    /**
     * 協会請求が支払い済み（二重支払い防止）。409。
     *
     * <p>{@code status=PAID} の請求に対して再度支払いを試みた場合に投げる（02_api §7
     * {@code PAYMENT_REQUEST_ALREADY_PAID}）。</p>
     */
    PAYMENT_REQUEST_ALREADY_PAID(
            "MEMBERSHIP_BILLING_009",
            "この請求は既に支払い済みです",
            Severity.WARN),

    /**
     * 協会請求の支払いで、着金先（協会の Connect 口座）が READY（payouts_enabled）でない。409。
     *
     * <p>READY 検証は<b>支払い時</b>に行う（発行時ではない・即時モードゆえ HELD にしない）。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §7 / 11。</p>
     */
    PAYMENT_REQUEST_CONNECT_NOT_READY(
            "MEMBERSHIP_BILLING_010",
            "請求先の着金口座の登録が完了していません",
            Severity.WARN),

    /**
     * 協会請求の支払い操作者が、請求先チームの ADMIN でない（または請求先チーム不一致）。403。
     *
     * <p>{@code payment_requests.payer_scope_id == teamId} かつ team ADMIN を要求する（03_security §1・
     * 02_api §7 {@code PAYMENT_REQUEST_NOT_FOR_THIS_TEAM}）。IDOR を秘匿して 403 で返す。</p>
     */
    PAYMENT_REQUEST_NOT_FOR_THIS_TEAM(
            "MEMBERSHIP_BILLING_011",
            "この請求を支払う権限がありません",
            Severity.WARN),

    /**
     * 立替/精算記録（team_payment_advances）が見つからない。404。
     *
     * <p>存在しない／論理削除済み／IDOR（他チーム宛て）を秘匿して 404 で返す。</p>
     */
    PAYMENT_ADVANCE_NOT_FOUND(
            "MEMBERSHIP_BILLING_012",
            "立替記録が見つかりません",
            Severity.WARN),

    /**
     * 立替が既に精算済み（重複確認防止）。409。
     *
     * <p>{@code settlement_status=SETTLED} の立替に対して再度精算確認を試みた場合に投げる
     * （02_api §10 {@code ADVANCE_ALREADY_SETTLED}）。</p>
     */
    PAYMENT_ADVANCE_ALREADY_SETTLED(
            "MEMBERSHIP_BILLING_013",
            "この立替は既に精算済みです",
            Severity.WARN),

    /**
     * 協会請求の配信（send）で、請求先チームに受信できる ADMIN/DEPUTY_ADMIN が一人も居ない。409。
     *
     * <p>確認必須通知の受信者ゼロは配信不能（チーム体制の不備）。状態制約の
     * {@link #PAYMENT_REQUEST_INVALID_STATUS}（取消/支払いの状態違反）と混同しないよう専用コードに分離する
     * （02_api §7「受信者ゼロ・DRAFT 以外は 409」のうち受信者ゼロ側）。</p>
     */
    PAYMENT_REQUEST_NO_RECIPIENTS(
            "MEMBERSHIP_BILLING_014",
            "この請求を配信できる管理者が請求先チームにいません",
            Severity.WARN),

    /**
     * 継続課金（membership_subscriptions）が見つからない。404。
     *
     * <p>存在しない／論理削除済み／IDOR（他人のサブスク）を秘匿して 404 で返す。解約・スキップ・再開の無権原
     * （払い手本人でも受益者の後見保護者でもない。払い手でない受益者本人を含む）もこのコードで返し、
     * status・{@code error.code}・{@code error.message} を不在と完全一致させる（CMP-261203-2305・
     * {@code docs/security/01_authorization_baseline.md} §3.3.2）。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §4。</p>
     */
    SUBSCRIPTION_NOT_FOUND(
            "MEMBERSHIP_BILLING_015",
            "継続課金が見つかりません",
            Severity.WARN),

    /**
     * 継続課金が ACTIVE でないためその操作を実行できない（スキップ等）。409。
     *
     * <p>{@code PENDING}/{@code CANCELLED}/{@code EXPIRED} ではスキップ／再開などの ACTIVE 限定操作を実行できない
     * （02_api §4.3 {@code SUBSCRIPTION_NOT_ACTIVE}）。</p>
     */
    SUBSCRIPTION_NOT_ACTIVE(
            "MEMBERSHIP_BILLING_016",
            "この継続課金は有効な状態ではないためその操作を実行できません",
            Severity.WARN),

    /**
     * 継続課金が既に今月スキップ済み（二重スキップ防止）。409。
     *
     * <p>{@code skip_until} がセット済みのサブスクに対して再度スキップを試みた場合に投げる
     * （02_api §4.3 {@code SUBSCRIPTION_ALREADY_SKIPPED}）。</p>
     */
    SUBSCRIPTION_ALREADY_SKIPPED(
            "MEMBERSHIP_BILLING_017",
            "この継続課金は既に今月スキップが適用されています",
            Severity.WARN),

    /**
     * 【非推奨・未使用】継続課金の操作者がサブスクの所有者（払い手 / 後見保護者）でない。旧 403。
     *
     * <p>CMP-261203-2305 で、解約・スキップ・再開の無権原は不在と完全一致の {@link #SUBSCRIPTION_NOT_FOUND}（404）へ
     * 統一したため、本コードはどこからも投げられない。無権原と不在を別コードにすると、応答の差から契約 ID の実在が
     * 判る存在オラクルになる（{@code docs/security/01_authorization_baseline.md} §3.3.2）。</p>
     *
     * <p>enum 定数は互換のため残している（GlobalExceptionHandler の写像・messages も同様）。新規に使ってはならない。</p>
     *
     * @deprecated 無権原は {@link #SUBSCRIPTION_NOT_FOUND} を使う（CMP-261203-2305）。
     */
    @Deprecated
    SUBSCRIPTION_NOT_AUTHORIZED(
            "MEMBERSHIP_BILLING_018",
            "この継続課金を操作する権限がありません",
            Severity.WARN),

    /**
     * 継続課金の加入対象が継続課金項目（{@code is_recurring=true}）でない。409。
     *
     * <p>単発項目に対して subscribe を試みた場合に投げる（02_api §4.1「is_recurring=true 項目のみ」）。</p>
     */
    SUBSCRIPTION_ITEM_NOT_RECURRING(
            "MEMBERSHIP_BILLING_019",
            "この支払い項目は継続課金に対応していません",
            Severity.WARN),

    /**
     * 継続課金の加入（subscribe）で、払い手の既定支払い方法（PaymentMethod）が未保存。409。
     *
     * <p>案b の継続課金は次サイクル以降を off_session で課金するため、加入前に SetupIntent で PM を保存し
     * Customer の default に設定しておく必要がある。未保存（{@code stripe_customers.default_payment_method IS NULL}）の
     * まま subscribe を試みた場合に投げる。FE は先に
     * {@code POST /api/v1/me/payment-methods/setup-intent} → confirm → {@code /confirm} の導線へ誘導する
     * （02_api §4.1 {@code SUBSCRIPTION_PAYMENT_METHOD_NOT_SAVED}）。</p>
     */
    SUBSCRIPTION_PAYMENT_METHOD_NOT_SAVED(
            "MEMBERSHIP_BILLING_020",
            "継続課金の加入には支払い方法の登録が必要です",
            Severity.WARN),

    /**
     * 既に同一受益者・同一項目で有効な継続課金（PENDING/ACTIVE/PAST_DUE）が存在する（二重加入防止）。409。
     *
     * <p>subscribe の冪等性: 同じ受益者×項目に終端でない（CANCELLED/EXPIRED でない）サブスクが既にある場合に投げる
     * （02_api §4.1 {@code SUBSCRIPTION_ALREADY_EXISTS}）。</p>
     */
    SUBSCRIPTION_ALREADY_EXISTS(
            "MEMBERSHIP_BILLING_021",
            "この受益者・項目には既に有効な継続課金が存在します",
            Severity.WARN),

    /**
     * 継続課金がスキップ中でないため再開できない（スキップ未適用時の resume）。409。
     *
     * <p>{@code skip_until} が未設定の継続課金に対して resume を試みた場合に投げる
     * （02_api §4.3 resume 操作の逆条件）。</p>
     */
    SUBSCRIPTION_NOT_SKIPPED(
            "MEMBERSHIP_BILLING_022",
            "この継続課金は今月スキップが適用されていないため再開できません",
            Severity.WARN),

    /**
     * 継続課金の加入（subscribe）で、保存済み既定カードが off-session（払い手不在）での初回課金に使えない。402。
     *
     * <p>R2-1 根治: P5 案b の初回会費は保存済み既定 PaymentMethod を用いた server-side off-session confirm で
     * 即時確定する。Stripe がこの確定を {@code authentication_required}（3DS が必要だが off-session では実行不能）
     * または {@code card_declined} 等で拒否した場合に投げる。症状を隠さず（Stripe 例外を握り潰さず）専用コードで
     * 返し、FE は「カード再認証（オンセッションでの再 confirm）」または別カード登録の導線へ誘導する。
     * 確定前の PaymentIntent はサービス側で cancel して孤児を残さない。</p>
     *
     * <p>402（Payment Required）: カード自体は登録済みだが当該決済が成立しなかったことを表す
     * （未保存=409 {@link #SUBSCRIPTION_PAYMENT_METHOD_NOT_SAVED} とは区別する）。</p>
     *
     * <p>設計書: docs/features/F08.9_membership_billing_paywall/02_api_design.md §4.1（初回 off-session confirm）。</p>
     */
    SUBSCRIPTION_OFF_SESSION_AUTHENTICATION_REQUIRED(
            "MEMBERSHIP_BILLING_023",
            "保存済みのカードで初回の会費を確定できませんでした。カードの再認証または別のカードの登録が必要です",
            Severity.WARN),

    /** 同じ Idempotency-Key が別の会費決済に再利用された。409。 */
    MEMBERSHIP_IDEMPOTENCY_KEY_REUSED(
            "MEMBERSHIP_BILLING_024",
            "この Idempotency-Key は別の会費決済ですでに使用されています",
            Severity.WARN),

    MEMBERSHIP_CHECKOUT_NOT_FOUND(
            "MEMBERSHIP_BILLING_025",
            "支払い状況が見つかりません",
            Severity.WARN),

    /**
     * 継続課金が期末解約の予約中（所属終了などで {@code cancel_at_period_end=true}）のため、加入し直し・再開ができない。409。
     *
     * <p>CMP-261203-1520: 受益者が適格を失うと会費契約は「今の請求期間の終わり」で解約され、期末までは ACTIVE のまま残る。
     * その間の新規加入（subscribe）は二重加入判定に当たるため、{@code SUBSCRIPTION_ALREADY_EXISTS} とは別の本コードで
     * 返し、期末日（{@code {0}}）を文言に含めて「○月○日の終了後にあらためて加入してください」と案内する。
     * スキップ解除（resume）も予約中の契約には行えず、同じコードで拒否する。</p>
     */
    SUBSCRIPTION_ENDING_AT_PERIOD_END(
            "MEMBERSHIP_BILLING_026",
            "この継続課金は{0}で終了する予定のため、現在は新たに加入・再開・スキップできません。終了後にあらためてお申し込みください",
            Severity.WARN),

    /**
     * 利用者の期末解約を処理中（{@code user_cancel_intent_id} が残っている）のため、今月スキップ・再開ができない。409。
     *
     * <p>CMP-261203-2043（アリシゼーション欠陥1）: 利用者の解約は「意図の記録（tx1）→ Stripe の期末解約予約 → DB 確定（tx2）」
     * の順で進み、tx2 が失敗すると Stripe は予約済み・DB は予約なしのまま意図だけが残る（5xx）。この間は一覧上は通常の
     * 継続中に見えるが、後で {@code customer.subscription.updated}・再試行・日次整合が解約予定を確定させる。ここで
     * スキップ・再開を受け付けると、利用者が「解約は失敗した」と考えて行った操作が無通知で解約に上書きされるため拒否する。</p>
     *
     * <p>{@link #SUBSCRIPTION_ENDING_AT_PERIOD_END}（026）と分けるのは、026 が「確定した期末日で終わる」ことを告げて
     * 再加入を案内する文言なのに対し、処理中は期末解約が確定したかがまだ分からない（Stripe が一時的に失敗して意図だけが
     * 残る場合もある）ためである。FE は「解約の手続き中。しばらくしてから一覧を確認」と案内する。</p>
     *
     * <p>無権原は先に不在と同一の 404 {@link #SUBSCRIPTION_NOT_FOUND} を返し、処理中の存在を漏らさない（判定順は
     * 不在 → 権原 → 状態 → 本コード）。</p>
     */
    SUBSCRIPTION_CANCEL_IN_PROGRESS(
            "MEMBERSHIP_BILLING_027",
            "この継続課金は解約の手続き中のため、現在はスキップ・再開できません。しばらくしてから一覧をご確認ください",
            Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
