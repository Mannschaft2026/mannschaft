package com.mannschaft.app.reservation.dto;

import com.mannschaft.app.reservation.ApprovalMode;
import com.mannschaft.app.reservation.ReservationResourceNameType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261225-0240 Q1: 予約設定 PATCH のうち「呼び方以外の項目を含むか」の判定（{@link UpdateReservationSettingRequest#touchesManagedSettings}）。
 *
 * <p>呼び方（{@code resourceNameType} / {@code resourceNameCustom}）だけなら MANAGE_RESERVATIONS のない副管理者でも変えられ、
 * それ以外の項目が 1 つでも入っていれば予約管理の門が要る。項目を足したときに判定へ足し忘れないよう、全項目を列挙して固定する。</p>
 */
@DisplayName("UpdateReservationSettingRequest#touchesManagedSettings（CMP-261225-0240 Q1）")
class UpdateReservationSettingRequestTest {

    /** 呼び方の項目（管理の権限が要らない）。 */
    private static final Set<String> NAMING_FIELDS = Set.of("resourceNameType", "resourceNameCustom");

    /** 各項目に入れる null でない値。 */
    private static final Map<String, Object> SAMPLE = Map.of(
            "allowPublicReservation", Boolean.FALSE,
            "approvalMode", ApprovalMode.AUTO,
            "cancelDeadlineHours", 0,
            "remindBeforeHours", "24",
            "resourceNameType", ReservationResourceNameType.SEAT,
            "resourceNameCustom", "席",
            "pendingExpireHours", 1,
            "clearPendingExpireHours", Boolean.FALSE);

    @Test
    @DisplayName("全項目が null なら false")
    void 全項目nullはfalse() {
        assertThat(build(null).touchesManagedSettings()).isFalse();
    }

    @Test
    @DisplayName("項目ごとに: 呼び方だけなら false、それ以外（false・0 の値でも）なら true")
    void 項目ごとの判定() {
        List<String> fields = instanceFields();
        assertThat(SAMPLE.keySet()).as("全項目に見本の値があること（項目を足したら判定と見本に足す）")
                .containsExactlyInAnyOrderElementsOf(fields);
        for (String field : fields) {
            assertThat(build(field).touchesManagedSettings())
                    .as(field)
                    .isEqualTo(!NAMING_FIELDS.contains(field));
        }
    }

    @Test
    @DisplayName("呼び方の 2 項目を両方入れても false")
    void 呼び方の両方はfalse() {
        UpdateReservationSettingRequest request = new UpdateReservationSettingRequest(
                null, null, null, null, ReservationResourceNameType.CUSTOM, "ブース", null, null);
        assertThat(request.touchesManagedSettings()).isFalse();
    }

    private static List<String> instanceFields() {
        return Arrays.stream(UpdateReservationSettingRequest.class.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()))
                .map(Field::getName)
                .toList();
    }

    /** 指定した 1 項目だけ値を入れた要求（null なら全項目 null）。項目の宣言順と構築子の引数順は一致する（Lombok）。 */
    private static UpdateReservationSettingRequest build(String only) {
        try {
            List<String> fields = instanceFields();
            Constructor<?> ctor = Arrays.stream(UpdateReservationSettingRequest.class.getDeclaredConstructors())
                    .filter(c -> c.getParameterCount() == fields.size())
                    .findFirst()
                    .orElseThrow();
            Object[] args = new Object[fields.size()];
            if (only != null) {
                args[fields.indexOf(only)] = SAMPLE.get(only);
            }
            return (UpdateReservationSettingRequest) ctor.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
