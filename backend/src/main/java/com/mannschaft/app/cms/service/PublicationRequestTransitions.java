package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.common.BusinessException;

import java.util.EnumMap;
import java.util.Map;

/**
 * 掲載申請の状態遷移表（CMP-261207-0834。仕様 F06.1:2413-2420「掲載申請フロー」の遷移表が正本）。
 *
 * <p>表にある遷移は次の 6 本だけで、それ以外は {@code BusinessException(CMS_008)}（409）を投げる
 * （試練 {@code PublicationRequestTransitionsTest}）。審査の判定順は「認可 → version → 状態」なので、本表は
 * 認可と version の照合を通った後に引く。</p>
 * <ul>
 *   <li>PENDING --取消--&gt; CANCELLED（申請者）</li>
 *   <li>PENDING --承認--&gt; APPROVED、PENDING --却下--&gt; REJECTED（スコープ管理者）</li>
 *   <li>PENDING --連動の取消--&gt; CANCELLED（掲載元の削除・作者の退会申請）</li>
 *   <li>APPROVED --取り下げ--&gt; WITHDRAWN（スコープ管理者・作者）、APPROVED --連動の取り下げ--&gt; WITHDRAWN</li>
 * </ul>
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

    private static final Map<PublicationRequestStatus, Map<Action, PublicationRequestStatus>> TABLE = table();

    private PublicationRequestTransitions() {
    }

    private static Map<PublicationRequestStatus, Map<Action, PublicationRequestStatus>> table() {
        Map<PublicationRequestStatus, Map<Action, PublicationRequestStatus>> t =
                new EnumMap<>(PublicationRequestStatus.class);
        for (PublicationRequestStatus status : PublicationRequestStatus.values()) {
            t.put(status, new EnumMap<>(Action.class));
        }
        t.get(PublicationRequestStatus.PENDING).put(Action.CANCEL, PublicationRequestStatus.CANCELLED);
        t.get(PublicationRequestStatus.PENDING).put(Action.APPROVE, PublicationRequestStatus.APPROVED);
        t.get(PublicationRequestStatus.PENDING).put(Action.REJECT, PublicationRequestStatus.REJECTED);
        t.get(PublicationRequestStatus.PENDING).put(Action.CASCADE_CANCEL, PublicationRequestStatus.CANCELLED);
        t.get(PublicationRequestStatus.APPROVED).put(Action.WITHDRAW, PublicationRequestStatus.WITHDRAWN);
        t.get(PublicationRequestStatus.APPROVED).put(Action.CASCADE_WITHDRAW, PublicationRequestStatus.WITHDRAWN);
        return t;
    }

    /**
     * 遷移後の状態を返す。表に無い遷移は 409 {@code CMS_008}。
     *
     * @param from   現在の状態
     * @param action 操作
     * @return 遷移後の状態
     */
    public static PublicationRequestStatus next(PublicationRequestStatus from, Action action) {
        PublicationRequestStatus to = from == null ? null : TABLE.get(from).get(action);
        if (to == null) {
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
        return to;
    }
}
