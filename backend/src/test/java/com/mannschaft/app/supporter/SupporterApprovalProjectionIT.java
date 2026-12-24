package com.mannschaft.app.supporter;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import com.mannschaft.app.supporter.dto.BulkApproveRequest;
import com.mannschaft.app.supporter.service.ApplicantProjection;
import com.mannschaft.app.supporter.service.SupporterService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.general;
import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.run;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261010-1128 AC-1128-19e: 承認の投影（Controller が取引の外で取るスコープで絞った {@code (applicationId, userId)}）の後に
 * 作られた申請を、承認の Service が処理しないこと（実 MySQL・Service 直呼び）。
 *
 * <p>試験の継ぎ目: DB に PENDING で実在する ID を投影に含めずに渡す（＝投影の後にコミットされた申請と同じ状況）。
 * 個別・一括とも 404 {@code SUPPORTER_003}、users・申請の行ロックを取らない（取引を開いたまま
 * {@code performance_schema.data_locks} で観測）、申請・在籍・{@code user_roles} の書き込みなし、500 なし。</p>
 *
 * <p><b>コンパイル待ち</b>: {@link ApplicantProjection} と、{@code SupporterService#approve(Long, String, Long, ApplicantProjection)}・
 * {@code #bulkApprove(BulkApproveRequest, String, Long, ApplicantProjection)} は実装で作られる（陣立て書 §2.3）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 投影の後に作られた申請は承認しない（AC-1128-19e・Service 直呼び）")
class SupporterApprovalProjectionIT extends RestrictedSupporterItSupport {

    @Autowired private SupporterService supporterService;

    /** 取引を開いたまま {@code call} を呼び、業務例外のコードを返す。返す前に {@code observe} で行ロックを観測する。 */
    private String callHoldingTransaction(Runnable call, Consumer<Void> observe) {
        return tx.execute(status -> {
            String code = null;
            try {
                call.run();
            } catch (BusinessException e) {
                code = e.getErrorCode().getCode();
            }
            observe.accept(null);
            status.setRollbackOnly();
            return code;
        });
    }

    private void assertNoRowLocks(List<Long> userIds, List<Long> applicationIds) {
        try {
            for (Long userId : userIds) {
                assertThat(grantedRowLocks("users", userId)).as("users %s の行ロック", userId).isZero();
            }
            for (Long id : applicationIds) {
                assertThat(grantedRowLocks("supporter_applications", id)).as("申請 %s の行ロック", id).isZero();
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long writes(Scope scope, List<Long> userIds) {
        long total = 0;
        for (Long u : userIds) {
            total += allMemberships(scope, u) + userRoleNames(scope, u).size();
        }
        return total;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-19e: 投影に無い実在の PENDING の個別承認は 404 SUPPORTER_003、ロックも書き込みもしない")
    void 個別承認(Scope scope) {
        Long late = newUser();
        Long lateApp = insertPending(scope, late);
        String code = callHoldingTransaction(() -> run(general(), () -> supporterService.approve(lateApp, scope.name(),
                fixture.scopeId(scope), ApplicantProjection.of(Map.of()))),
                v -> assertNoRowLocks(List.of(late), List.of(lateApp)));
        assertThat(code).isEqualTo("SUPPORTER_003");
        assertThat(applicationStatus(lateApp)).isEqualTo("PENDING");
        assertThat(writes(scope, List.of(late))).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-19e: 既存の PENDING と投影に無い PENDING を混ぜた一括は 404 SUPPORTER_003 で全体を巻き戻す。ロック・書き込みなし")
    void 一括承認(Scope scope) {
        Long known = newUser();
        Long late = newUser();
        Long knownApp = insertPending(scope, known);
        Long lateApp = insertPending(scope, late);
        String code = callHoldingTransaction(() -> run(general(known), () -> supporterService.bulkApprove(
                objectMapper.convertValue(Map.of("applicationIds", List.of(knownApp, lateApp)), BulkApproveRequest.class), scope.name(), fixture.scopeId(scope),
                ApplicantProjection.of(Map.of(knownApp, known)))),
                v -> assertNoRowLocks(List.of(known, late), List.of(knownApp, lateApp)));
        assertThat(code).isEqualTo("SUPPORTER_003");
        assertThat(applicationStatus(knownApp)).isEqualTo("PENDING");
        assertThat(applicationStatus(lateApp)).isEqualTo("PENDING");
        assertThat(writes(scope, List.of(known, late))).isZero();
    }

    @Test
    @DisplayName("AC-1128-19e (i): メンバー限定のチームで投影に無い ID を指定 → 404 SUPPORTER_003（TEAM_073 ではない）・ロックなし")
    void 投影欠落はメンバー限定より先() {
        Long late = newUser();
        Long lateApp = insertPending(Scope.TEAM, late);
        setColumn(Scope.TEAM, "visibility", "MEMBERS_AND_ABOVE");
        String code = callHoldingTransaction(() -> run(general(), () -> supporterService.approve(lateApp, "TEAM",
                fixture.teamId, ApplicantProjection.of(Map.of()))),
                v -> {
                    assertNoRowLocks(List.of(late), List.of(lateApp));
                    try {
                        assertThat(grantedRowLocks("teams", fixture.teamId)).as("チーム行のロック").isZero();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
        assertThat(code).isEqualTo("SUPPORTER_003");
        assertThat(applicationStatus(lateApp)).isEqualTo("PENDING");
    }
}
