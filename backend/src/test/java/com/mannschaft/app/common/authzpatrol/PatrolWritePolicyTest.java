package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Client;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Obs;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.PatrolStateRestoreException;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Purpose;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Result;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeShape;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlFactory;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.WriteGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 書き込みの許可リスト（{@link PatrolWritePolicy}）と、判定エンジンの書き込みの扱い（第2段 AC-5・AC-6）の単体試験。Docker を要しない。
 * 状態の比較・復元の実体（DB）は {@code PatrolSandboxIT}。ここでは「叩いてよい主体」「違反にする／しない」「例外時・復元失敗時の流れ」を見る。
 */
@Tag("authz-patrol")
@DisplayName("書き込みの許可リストと違反判定（AC-5・AC-6）")
class PatrolWritePolicyTest {

    private static final String HANDLER = "a.b.C#m";

    private static PatrolRow write(String classification) {
        return new PatrolRow("POST", "/synthetic/teams/{teamId}/x", HANDLER, classification, "PATH", "TEST", "合成");
    }

    private static final UrlFactory URLS = new UrlFactory() {
        @Override
        public String url(PatrolRow row, UrlSpec spec) {
            return row.path().replace("{teamId}", spec.tenant().name());
        }

        @Override
        public boolean multipart(PatrolRow row) {
            return false;
        }

        @Override
        public ScopeShape shape(PatrolRow row) {
            return new ScopeShape(true, false, false);
        }
    };

    /** 状態が変わったことにして説明を返す（期待どおり成功する正常対照でも、違反の拒否でも、同じように変えたことにする）。 */
    private static final class FakeGuard implements WriteGuard {
        final List<String> events = new ArrayList<>();
        boolean changes = true;
        boolean failRestore;

        @Override
        public Object begin() {
            events.add("begin");
            return "token";
        }

        @Override
        public String end(Object token) {
            events.add("end");
            if (failRestore) {
                throw new PatrolStateRestoreException("復元不能", null);
            }
            return changes ? "items: UPDATE 1" : null;
        }

        @Override
        public void abort(Object token, Throwable cause) {
            events.add("abort");
        }
    }

    private static Obs ok(int status) {
        return new Obs(status, null, null, HANDLER, false, null);
    }

    @Test
    @DisplayName("許可リスト: 既定では、拒否が期待される主体（と種別取り違えの主体）以外で書き込めない。正常対照・個別契約の登録がある主体だけ追加で通る")
    void 許可リスト() {
        PatrolRow row = write("ADMIN");
        PatrolWritePolicy none = PatrolWritePolicy.denyOnly();
        PatrolEngine.requireWriteAllowed(row, Subject.UNAUTH, Purpose.DENIED_EXPECTED, none);
        PatrolEngine.requireWriteAllowed(row, Subject.MEMBER, Purpose.DENIED_EXPECTED, none);
        PatrolEngine.requireWriteAllowed(row, Subject.CONFUSION_TEAM_ADMIN, Purpose.DENIED_EXPECTED, none);
        assertThatThrownBy(() -> PatrolEngine.requireWriteAllowed(row, Subject.ADMIN, Purpose.DENIED_EXPECTED, none))
                .as("ADMIN 行の ADMIN は拒否が期待される主体でない").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PatrolEngine.requireWriteAllowed(row, Subject.ADMIN, Purpose.CONTROL, none))
                .as("登録のない正常対照").isInstanceOf(IllegalStateException.class);
        PatrolWritePolicy withControl = PatrolWritePolicy.builder().withControl("POST", row.path(), Subject.ADMIN, "{\"a\":1}").build();
        PatrolEngine.requireWriteAllowed(row, Subject.ADMIN, Purpose.CONTROL, withControl);
        assertThatThrownBy(() -> PatrolEngine.requireWriteAllowed(row, Subject.ADMIN, Purpose.CONTRACT, withControl))
                .as("目的が違えば通らない").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PatrolEngine.requireWriteAllowed(row, Subject.MEMBER, Purpose.CONTROL, withControl))
                .as("登録のない主体").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PatrolWritePolicy.builder().withControl("POST", row.path(), Subject.UNAUTH, null))
                .as("未認証は登録できない").isInstanceOf(IllegalArgumentException.class);
        // 読み取りは対象外
        PatrolEngine.requireWriteAllowed(new PatrolRow("GET", "/x", HANDLER, "ADMIN", "PATH", "TEST", "r"), Subject.ADMIN,
                Purpose.DENIED_EXPECTED, none);
    }

    @Test
    @DisplayName("拒否が期待される書き込みで状態が変われば WRITE_STATE_CHANGED、正常対照の変更は違反にしない。どちらも要求のたびに begin/end が呼ばれる（復元対象）")
    void 変化の違反と正常対照() {
        PatrolRow row = write("ADMIN");
        FakeGuard guard = new FakeGuard();
        Client client = (subject, method, url, multipart) -> ok(subject == Subject.ADMIN ? 200 : 403);
        PatrolWritePolicy policy = PatrolWritePolicy.builder().withControl("POST", row.path(), Subject.ADMIN, null).build();
        PatrolEngine engine = new PatrolEngine(URLS, client, guard, policy);
        engine.runWritePhase(List.of(row));
        Result r = engine.result();
        assertThat(r.violations.values()).extracting(PatrolEngine.Violation::invariant).containsOnly("WRITE_STATE_CHANGED");
        assertThat(r.violations.values()).extracting(PatrolEngine.Violation::subject)
                .as("正常対照（ADMIN）の変更は違反にしない").doesNotContain(Subject.ADMIN)
                .contains(Subject.UNAUTH, Subject.OUTSIDER, Subject.CROSS_TENANT_ADMIN, Subject.MEMBER);
        assertThat(r.writeControlsCalled).isEqualTo(1);
        assertThat(r.writeControlsSucceeded).isEqualTo(1);
        assertThat(r.writeRestores).as("変化があったすべての書き込み要求で復元した").isEqualTo(r.writesCalled);
        long begins = guard.events.stream().filter("begin"::equals).count();
        long ends = guard.events.stream().filter("end"::equals).count();
        assertThat(begins).as("書き込み要求のたびに状態を記録する").isEqualTo(r.writesCalled).isEqualTo(ends);
    }

    @Test
    @DisplayName("状態が変わらなければ違反なし。正常対照が成功しなければ入力生成不能に積む（合格に数えない）")
    void 変化なしと正常対照の不成立() {
        PatrolRow row = write("ADMIN");
        FakeGuard guard = new FakeGuard();
        guard.changes = false;
        Client client = (subject, method, url, multipart) -> ok(403);
        PatrolWritePolicy policy = PatrolWritePolicy.builder().withControl("POST", row.path(), Subject.ADMIN, null).build();
        PatrolEngine engine = new PatrolEngine(URLS, client, guard, policy);
        engine.runWritePhase(List.of(row));
        assertThat(engine.result().violations).isEmpty();
        assertThat(engine.result().writeControlsSucceeded).isZero();
        assertThat(engine.result().uncontrolled).hasSize(1);
    }

    @Test
    @DisplayName("要求の出し手が途中で例外になったら、次の要求の前に abort（要求前への復元）が呼ばれ、例外は握りつぶさず投げる")
    void 途中例外で復元する() {
        PatrolRow row = write("SCOPE_MEMBER");
        FakeGuard guard = new FakeGuard();
        Client client = (subject, method, url, multipart) -> {
            throw new IllegalStateException("注入した例外");
        };
        PatrolEngine engine = new PatrolEngine(URLS, client, guard, PatrolWritePolicy.denyOnly());
        assertThatThrownBy(() -> engine.runWritePhase(List.of(row))).isInstanceOf(IllegalStateException.class).hasMessage("注入した例外");
        assertThat(guard.events).containsExactly("begin", "abort");
    }

    @Test
    @DisplayName("復元できなければ巡回を中断する（PatrolStateRestoreException を握りつぶさず、次の要求を出さない）")
    void 復元不能は中断する() {
        PatrolRow row = write("SCOPE_MEMBER");
        FakeGuard guard = new FakeGuard();
        guard.failRestore = true;
        List<String> issued = new ArrayList<>();
        Client client = (subject, method, url, multipart) -> {
            issued.add(subject.name());
            return ok(403);
        };
        PatrolEngine engine = new PatrolEngine(URLS, client, guard, PatrolWritePolicy.denyOnly());
        assertThatThrownBy(() -> engine.runWritePhase(List.of(row))).isInstanceOf(PatrolStateRestoreException.class);
        assertThat(issued).as("最初の要求で中断し、後続の主体の要求は出さない").hasSize(1);
    }
}
