package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.PublicationRequestStatus;

/**
 * 掲載申請の状態遷移表（CMP-261207-0834。仕様 F06.1:2413-2420「掲載申請フロー」の遷移表が正本）。
 *
 * <p>試練（red）のための最小のスタブ。遷移表の本実装は出陣（Service（申請・審査）部隊）で行う。
 * 表に無い遷移は {@code BusinessException(CMS_008)} を投げる契約とする（試練 {@code PublicationRequestTransitionsTest}）。</p>
 */
public final class PublicationRequestTransitions {

    /** 申請に対する操作。 */
    public enum Action {
        /** 申請者の取消（PENDING → CANCELLED）。 */
        CANCEL,
        /** スコープ管理者の承認（PENDING → APPROVED）。 */
        APPROVE,
        /** スコープ管理者の却下（PENDING → REJECTED）。 */
        REJECT,
        /** スコープ管理者・作者の掲載の取り下げ（APPROVED → WITHDRAWN）。 */
        WITHDRAW,
        /** 掲載元の削除・作者の退会申請の連動による取消（PENDING → CANCELLED）。 */
        CASCADE_CANCEL,
        /** 掲載元の削除・作者の退会申請の連動による取り下げ（APPROVED → WITHDRAWN）。 */
        CASCADE_WITHDRAW
    }

    private PublicationRequestTransitions() {
    }

    /**
     * 遷移後の状態を返す。表に無い遷移は 409 {@code CMS_008}。
     *
     * @param from   現在の状態
     * @param action 操作
     * @return 遷移後の状態
     */
    public static PublicationRequestStatus next(PublicationRequestStatus from, Action action) {
        throw new UnsupportedOperationException("CMP-261207-0834: 掲載申請の遷移表は出陣で実装する");
    }
}
