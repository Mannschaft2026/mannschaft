package com.mannschaft.app.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.admin.controller.SystemAdminEmailOutboxController;
import com.mannschaft.app.admin.dto.EmailOutboxDetailResponse;
import com.mannschaft.app.admin.dto.EmailOutboxSummaryResponse;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.RegexPatternTypeFilter;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261230-1648 試練 AC-12: メール受け箱（email outbox）の管理 API 応答 DTO が、メール本文の秘密を運べる形を持たないことの番人。
 *
 * <h2>なぜ番人が要るか</h2>
 * <p>payload（{@code Map<String,String>}）にはパスワード再設定 URL・OTP・回復 URL・ZIP パスワード等が本文 HTML ごと入る。
 * 管理 API は payload の中身を一切返さない（御裁可済みの設計）。後から「調査に便利だから」と Map や本文・URL 系の
 * フィールドを足すと、SYSTEM_ADMIN の画面に秘密がそのまま出る。型と名前で機械的に止める。</p>
 *
 * <h2>検査</h2>
 * <ul>
 *   <li>{@code admin/dto} の {@code EmailOutbox*Response} を走査し（空なら番人が壊れている）、各フィールドについて
 *       <ul>
 *         <li>型が {@code Map}・{@code Collection<Map>}・{@code Object}・{@code JsonNode}（中身の型が見えない）でない</li>
 *         <li>名前に payload / body / subject / url / token / code / password / secret を含まない
 *             （例外は {@link #ALLOWED_NAMES} の状態だけを表す {@code payloadState}）</li>
 *         <li>宛先の平文を表す {@code toAddress} を持たない（マスク済みの {@code maskedToAddress} だけ許す）</li>
 *       </ul></li>
 *   <li>故意に違反させた内部クラスで番人が赤になる自己検査</li>
 * </ul>
 */
@DisplayName("CMP-261230-1648 AC-12: メール受け箱の管理 API 応答に秘密を運ぶフィールドが無い番人")
class EmailOutboxAdminResponseSecretGuardTest {

    private static final String DTO_PACKAGE = "com.mannschaft.app.admin.dto";

    /** 秘密を運びうる名前（大文字小文字を問わず部分一致）。 */
    static final Pattern SECRET_NAME = Pattern.compile(
            "(?i).*(payload|body|subject|url|token|code|password|secret).*");

    /** 名前の部分一致に当たるが秘密を運ばないと御裁可済みのもの（値は PRESENT / PURGED だけ）。 */
    static final Set<String> ALLOWED_NAMES = Set.of("payloadState");

    /** 平文の宛先を表す名前（完全一致）。 */
    static final Set<String> PLAIN_ADDRESS_NAMES = Set.of("toAddress");

    @Test
    @DisplayName("admin/dto の EmailOutbox*Response に Map 型・秘密名・平文宛先のフィールドが無い")
    void 応答DTOに秘密を運ぶフィールドが無い() throws Exception {
        List<Class<?>> targets = scanTargets();
        assertThat(targets).as("走査対象が空なら番人が壊れている（EmailOutbox*Response が admin/dto に無い）")
                .extracting(Class::getSimpleName)
                .contains("EmailOutboxDetailResponse", "EmailOutboxSummaryResponse");

        List<String> violations = new ArrayList<>();
        for (Class<?> type : targets) {
            violations.addAll(violations(type));
        }
        assertThat(violations).as("メール受け箱の管理 API 応答に秘密を運べるフィールドがある").isEmpty();
    }

    @Test
    @DisplayName("詳細 DTO は payload の代わりに payloadState、宛先の代わりに maskedToAddress を持つ")
    void 詳細DTOは状態とマスク済み宛先を持つ() {
        Set<String> names = fieldNames(EmailOutboxDetailResponse.class);
        assertThat(names).as("詳細 DTO のフィールド")
                .contains("payloadState", "maskedToAddress")
                .doesNotContain("payloadVars", "toAddress");
    }

    @Test
    @DisplayName("一覧 DTO は再試行の可否を出し分ける payloadState を持つ（値は PRESENT / PURGED だけ）")
    void 一覧DTOは本文の状態を持つ() {
        assertThat(fieldNames(EmailOutboxSummaryResponse.class)).contains("payloadState");
    }

    @Test
    @DisplayName("現状維持: 詳細 GET は代理閲覧中に拒否される（@SupportAccessDenied）")
    void 詳細GETは代理閲覧で拒否のまま() throws Exception {
        Method detail = SystemAdminEmailOutboxController.class.getDeclaredMethod(
                "getDetail", UUID.class, jakarta.servlet.http.HttpServletRequest.class);
        assertThat(AnnotatedElementUtils.hasAnnotation(detail, SupportAccessDenied.class)
                || AnnotatedElementUtils.hasAnnotation(SystemAdminEmailOutboxController.class, SupportAccessDenied.class))
                .as("詳細 GET の @SupportAccessDenied は外さない").isTrue();
    }

    // ── 自己検査 ─────────────────────────────────────────────

    /** 故意に違反させた応答（番人が赤になることの確認用）。 */
    record BadMapResponse(UUID id, Map<String, String> vars) {
    }

    record BadListOfMapResponse(UUID id, List<Map<String, Object>> rows) {
    }

    record BadNameResponse(UUID id, String renderedBody, String resetUrl, String otpCode, String zipPassword,
                           String mailSubject, String accessToken, String clientSecret, String payloadJson) {
    }

    record BadAddressResponse(UUID id, String toAddress) {
    }

    record BadOpaqueResponse(UUID id, Object anything, JsonNode tree) {
    }

    record GoodResponse(UUID id, String status, String payloadState, String maskedToAddress, int retryCount,
                        String lastError) {
    }

    @Test
    @DisplayName("自己検査: Map・Collection<Map>・秘密名・平文宛先・中身の見えない型で赤になり、許可形は緑")
    void 番人の自己検査() {
        assertThat(violations(BadMapResponse.class)).as("Map 型").anySatisfy(v -> assertThat(v).contains("vars"));
        assertThat(violations(BadListOfMapResponse.class)).as("Collection<Map> 型")
                .anySatisfy(v -> assertThat(v).contains("rows"));
        assertThat(violations(BadNameResponse.class)).as("秘密名は全フィールドが違反").hasSize(8);
        assertThat(violations(BadAddressResponse.class)).as("平文宛先")
                .anySatisfy(v -> assertThat(v).contains("toAddress"));
        assertThat(violations(BadOpaqueResponse.class)).as("Object・JsonNode").hasSize(2);
        assertThat(violations(GoodResponse.class)).as("許可形（payloadState・maskedToAddress）は違反なし").isEmpty();
    }

    // ── 判定 ─────────────────────────────────────────────────

    private static List<Class<?>> scanTargets() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(
                Pattern.quote(DTO_PACKAGE) + "\\.EmailOutbox\\w*Response")));
        List<Class<?>> result = new ArrayList<>();
        for (var bd : scanner.findCandidateComponents(DTO_PACKAGE)) {
            result.add(Class.forName(bd.getBeanClassName()));
        }
        return result;
    }

    static List<String> violations(Class<?> type) {
        List<String> out = new ArrayList<>();
        for (var f : fields(type)) {
            String name = f.name();
            String where = type.getSimpleName() + "." + name;
            if (isOpaque(f.genericType())) {
                out.add(where + " : 中身の型が見えない（" + f.genericType().getTypeName() + "）");
            }
            if (SECRET_NAME.matcher(name).matches() && !ALLOWED_NAMES.contains(name)) {
                out.add(where + " : 秘密を運びうる名前");
            }
            if (PLAIN_ADDRESS_NAMES.contains(name)) {
                out.add(where + " : 平文の宛先（maskedToAddress を使う）");
            }
        }
        return out;
    }

    private static boolean isOpaque(Type genericType) {
        ResolvableType rt = ResolvableType.forType(genericType);
        Class<?> raw = rt.resolve(Object.class);
        if (raw == Object.class || Map.class.isAssignableFrom(raw) || JsonNode.class.isAssignableFrom(raw)) {
            return true;
        }
        if (Collection.class.isAssignableFrom(raw) || raw.isArray()) {
            ResolvableType element = raw.isArray() ? rt.getComponentType() : rt.asCollection().getGeneric(0);
            Class<?> el = element.resolve(Object.class);
            return el == Object.class || Map.class.isAssignableFrom(el) || JsonNode.class.isAssignableFrom(el);
        }
        return false;
    }

    private record FieldInfo(String name, Type genericType) {
    }

    private static List<FieldInfo> fields(Class<?> type) {
        if (type.isRecord()) {
            return Arrays.stream(type.getRecordComponents())
                    .map(c -> new FieldInfo(c.getName(), c.getGenericType()))
                    .toList();
        }
        List<FieldInfo> list = new ArrayList<>();
        for (Field f : type.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
                list.add(new FieldInfo(f.getName(), f.getGenericType()));
            }
        }
        return list;
    }

    private static Set<String> fieldNames(Class<?> type) {
        Set<String> names = new TreeSet<>();
        for (var f : fields(type)) {
            names.add(f.name());
        }
        return names;
    }
}
