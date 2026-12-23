package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.service.PublicationRequestTransitions.Action;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.mannschaft.app.cms.PublicationRequestStatus.APPROVED;
import static com.mannschaft.app.cms.PublicationRequestStatus.CANCELLED;
import static com.mannschaft.app.cms.PublicationRequestStatus.PENDING;
import static com.mannschaft.app.cms.PublicationRequestStatus.REJECTED;
import static com.mannschaft.app.cms.PublicationRequestStatus.WITHDRAWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261207-0834 掲載申請の状態遷移表（試練。ドメインの単体テスト）。
 *
 * <p>仕様 F06.1:2413-2420 の遷移表を 5 状態 × 6 操作の全組み合わせで固定する。表に無い遷移は 409 {@code CMS_008}。
 * AC-21（取消は PENDING だけ）、AC-26（承認・却下は PENDING だけ）、AC-76①③（連動で CANCELLED／WITHDRAWN に
 * なった申請はもう承認・却下できない）、AC-41（取り下げ済みは再び取り下げない）を、操作の門の手前の純粋な規則として検査する。</p>
 */
@DisplayName("CMP-261207-0834 掲載申請の状態遷移表（試練）")
class PublicationRequestTransitionsTest {

    /** 仕様の遷移表。キーに無い組み合わせは CMS_008。 */
    private static final Map<PublicationRequestStatus, Map<Action, PublicationRequestStatus>> TABLE = table();

    private static Map<PublicationRequestStatus, Map<Action, PublicationRequestStatus>> table() {
        Map<PublicationRequestStatus, Map<Action, PublicationRequestStatus>> t = new EnumMap<>(PublicationRequestStatus.class);
        for (PublicationRequestStatus s : PublicationRequestStatus.values()) {
            t.put(s, new EnumMap<>(Action.class));
        }
        t.get(PENDING).put(Action.CANCEL, CANCELLED);
        t.get(PENDING).put(Action.APPROVE, APPROVED);
        t.get(PENDING).put(Action.REJECT, REJECTED);
        t.get(PENDING).put(Action.CASCADE_CANCEL, CANCELLED);
        t.get(APPROVED).put(Action.WITHDRAW, WITHDRAWN);
        t.get(APPROVED).put(Action.CASCADE_WITHDRAW, WITHDRAWN);
        return t;
    }

    static Stream<Arguments> allowed() {
        List<Arguments> list = new ArrayList<>();
        TABLE.forEach((from, row) -> row.forEach((action, to) -> list.add(Arguments.of(from, action, to))));
        return list.stream();
    }

    static Stream<Arguments> forbidden() {
        List<Arguments> list = new ArrayList<>();
        for (PublicationRequestStatus from : PublicationRequestStatus.values()) {
            for (Action action : Action.values()) {
                if (!TABLE.get(from).containsKey(action)) {
                    list.add(Arguments.of(from, action));
                }
            }
        }
        return list.stream();
    }

    @ParameterizedTest(name = "AC-21/26/38/56g: {0} --{1}--> {2}")
    @MethodSource("allowed")
    @DisplayName("AC-21・AC-26・AC-38・AC-56g: 表にある遷移は遷移後の状態を返す")
    void 表にある遷移(PublicationRequestStatus from, Action action, PublicationRequestStatus to) {
        assertThat(PublicationRequestTransitions.next(from, action)).isEqualTo(to);
    }

    @ParameterizedTest(name = "AC-21/26/41/76: {0} --{1}--> 409 CMS_008")
    @MethodSource("forbidden")
    @DisplayName("AC-21・AC-26・AC-41・AC-76①③: 表に無い遷移は 409 CMS_008")
    void 表に無い遷移は409(PublicationRequestStatus from, Action action) {
        assertThatThrownBy(() -> PublicationRequestTransitions.next(from, action))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo("CMS_008"));
    }
}
