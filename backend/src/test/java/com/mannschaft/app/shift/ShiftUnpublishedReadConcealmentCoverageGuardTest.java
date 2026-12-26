package com.mannschaft.app.shift;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-260905-1630（番人）: shift の参照系（全 GET）と変更依頼の作成・交代申請の作成が、未公開シフト表の存在秘匿の
 * 検査表（{@link ShiftUnpublishedReadConcealmentContractIT#Ep} と ID 起点の表、
 * {@link ShiftSwapUnpublishedConcealmentContractIT#COVERED_ENDPOINTS}）か、理由付きの除外表の
 * <b>どちらかに必ず分類されている</b>ことを固定する（全件網羅方式）。
 *
 * <p>書込 EP のうち対象に含めるのは、一般メンバーが未公開シフト表（またはその枠）を入力に取れる作成の 2 本
 * （{@value #CHANGE_REQUEST_CREATE}・{@value #SWAP_REQUEST_CREATE}。CMP-260903-0701 で交代申請の作成を追加）。
 * 他の書込 EP は 05_unpublished_visibility.md §3.7.3 の「残存」のとおり本番人の対象外。</p>
 *
 * <p>Spring の文脈は起動せず、{@code com.mannschaft.app.shift.controller} の {@code @RestController} を
 * クラスパス走査し、クラスの {@code @RequestMapping} とメソッドのマッピングを連結した「METHOD path」を作る
 * （{@code ShiftPdfController} のようにクラス側だけに path を持つものも連結で拾う）。新しい GET を足したのに
 * どちらの表にも載せなければ失敗する。表に載っているのに Controller から消えた EP も失敗させる（表の陳腐化防止）。</p>
 *
 * <p>メソッド側の {@code @RequestMapping} で HTTP メソッドを指定しない（＝全メソッドを受ける）ハンドラは GET も
 * 受けるので、GET として分類を強制する（指定漏れで番人をすり抜けさせない）。</p>
 *
 * <p><b>走査範囲は {@value #CONTROLLER_PACKAGE} パッケージに限る。</b>他パッケージからシフトのデータを返す EP
 * （例: ダッシュボードの要対応のシフト希望など）は本番人の対象外で、それぞれの機能の IT が未公開の扱いを固定する。</p>
 */
@DisplayName("CMP-260905-1630 番人: shift の参照系は未公開の存在秘匿の検査表か除外表に分類されている")
class ShiftUnpublishedReadConcealmentCoverageGuardTest {

    private static final String CONTROLLER_PACKAGE = "com.mannschaft.app.shift.controller";
    private static final String SHIFTS = "/api/v1/shifts";
    /** 変更依頼の作成（CMP-260905-1630）。 */
    private static final String CHANGE_REQUEST_CREATE = "POST /api/v1/shifts/change-requests";
    /** 交代申請の作成（CMP-260903-0701。変更依頼の作成と同じ扱い）。 */
    private static final String SWAP_REQUEST_CREATE = "POST /api/v1/shifts/swap-requests";
    /** 交代申請の一覧（teamId 指定。閲覧権限の無い人に未公開の枠の依頼を含めないことを交代申請の秘匿 IT が検査する）。 */
    private static final String SWAP_REQUEST_LIST = "GET /api/v1/shifts/swap-requests";

    /** 秘匿の検査対象外とする EP と、その理由（別の IT が固定している・未公開のシフト表を入力に取らない等）。 */
    static final Map<String, String> EXCLUDED = new LinkedHashMap<>();

    static {
        // シフト表 ID 起点で既に揃っているもの（別の IT が未公開の 404 を固定）
        EXCLUDED.put("GET " + SHIFTS + "/schedules/{scheduleId}",
                "詳細。ShiftUnpublishedScheduleVisibilityContractIT が未公開 404 を固定");
        EXCLUDED.put("GET " + SHIFTS + "/schedules/{scheduleId}/slots",
                "枠一覧。ShiftUnpublishedScheduleVisibilityContractIT が未公開 404 を固定");
        EXCLUDED.put("GET " + SHIFTS + "/schedules/{scheduleId}/pdf",
                "PDF。ShiftUnpublishedScheduleVisibilityContractIT・ShiftPdfVisibilityFailClosedTest が未公開 404 を固定");
        EXCLUDED.put("GET " + SHIFTS + "/schedules/{scheduleId}/summary",
                "充足サマリー。ShiftScheduleSummaryVisibilitySecurityContractIT が未公開 404 を固定");
        EXCLUDED.put("GET " + SHIFTS + "/schedules/{scheduleId}/break-warnings",
                "休憩不足の警告。ShiftBreakWarningContractIT が未公開 404 を固定");
        // ID 起点だが一般メンバーには状態に依らず不在と同じ応答
        EXCLUDED.put("GET " + SHIFTS + "/assignment-runs/{runId}",
                "run 詳細。管理者以外は同チームでも状態に依らず 404 SHIFT_024（ShiftAutoAssignScopeContractIT）");
        // teamId 直接指定（隠蔽対象の ID を入力に取らない。未公開は一覧から除外）
        EXCLUDED.put("GET " + SHIFTS + "/schedules",
                "teamId 指定の一覧。越境も不在も 403、一般メンバーには未公開を含めない（ShiftUnpublishedScheduleVisibilityContractIT）");
        EXCLUDED.put("GET " + SHIFTS + "/positions", "teamId 指定のポジション一覧。シフト表に依存しない");
        EXCLUDED.put("GET " + SHIFTS + "/availability", "本人の勤務可能時間。シフト表に依存しない");
        EXCLUDED.put("GET " + SHIFTS + "/hourly-rate", "時給。シフト表に依存しない");
        EXCLUDED.put("GET " + SHIFTS + "/hourly-rates", "チームの時給一括。シフト表に依存しない");
        EXCLUDED.put("GET " + SHIFTS + "/hourly-rates/upcoming", "チームの適用開始前の時給一括。シフト表に依存しない");
        EXCLUDED.put("GET " + SHIFTS + "/teams/{teamId}/work-constraints", "勤務制約。シフト表に依存しない");
        EXCLUDED.put("GET " + SHIFTS + "/teams/{teamId}/work-constraints/members/{userId}", "勤務制約。シフト表に依存しない");
        EXCLUDED.put("GET " + SHIFTS + "/teams/{teamId}/work-constraints/default", "勤務制約の既定。シフト表に依存しない");
        // 本人スコープ（自分が出したもの・自分の割当だけ。未公開の扱いは 05_unpublished_visibility.md §8 B-1・B-3 の別件）
        EXCLUDED.put("GET " + SHIFTS + "/my/requests", "本人の希望履歴（@SelfScopedEndpoint。B-3）");
        EXCLUDED.put("GET " + SHIFTS + "/my/confirmed-slots", "本人の確定シフト（@SelfScopedEndpoint。B-1）");
        EXCLUDED.put("GET " + SHIFTS + "/my/swap-requests",
                "本人の交代申請の保存履歴（@SelfScopedEndpoint。B-3）。裁可により未公開でも本人の記録は返す。"
                        + "枠の日時・親の内容を返さないことは ShiftOwnHistoryContractIT が固定");
    }

    @Test
    @DisplayName("全 GET と変更依頼・交代申請の作成が、検査表か除外表のどちらかに分類されている（未分類なし・重複なし・陳腐化なし）")
    void 全参照系が分類されている() throws Exception {
        Set<String> declared = declaredEndpoints();
        Set<String> covered = coveredByIt();

        Set<String> unclassified = new TreeSet<>(declared);
        unclassified.removeAll(covered);
        unclassified.removeAll(EXCLUDED.keySet());
        assertThat(unclassified)
                .as("未分類の EP。ShiftUnpublishedReadConcealmentContractIT の表に足して秘匿を検査するか、"
                        + "理由を付けて EXCLUDED に載せること")
                .isEmpty();

        Set<String> both = new TreeSet<>(covered);
        both.retainAll(EXCLUDED.keySet());
        assertThat(both).as("検査表と除外表の両方に載っている EP").isEmpty();

        Set<String> stale = new TreeSet<>(covered);
        stale.addAll(EXCLUDED.keySet());
        stale.removeAll(declared);
        assertThat(stale).as("表に載っているが Controller に存在しない EP（表の陳腐化）").isEmpty();

        assertThat(EXCLUDED.values()).as("除外には理由が要る").allSatisfy(reason -> assertThat(reason).isNotBlank());
    }

    @Test
    @DisplayName("走査そのものが空振りしていない（既知の GET と変更依頼・交代申請の作成を拾える）")
    void 走査が空振りしていない() throws Exception {
        assertThat(declaredEndpoints()).contains(
                "GET " + SHIFTS + "/schedules/{scheduleId}/pdf",
                "GET " + SHIFTS + "/requests",
                CHANGE_REQUEST_CREATE,
                SWAP_REQUEST_CREATE);
    }

    @Test
    @DisplayName("CMP-260903-0701: 交代申請の作成と一覧は秘匿の検査表（交代申請の秘匿 IT）に載り、除外表には載らない")
    void 交代申請の作成は検査表に分類されている() {
        assertThat(coveredByIt()).contains(SWAP_REQUEST_CREATE, SWAP_REQUEST_LIST);
        assertThat(EXCLUDED).doesNotContainKeys(SWAP_REQUEST_CREATE, SWAP_REQUEST_LIST);
    }

    @Test
    @DisplayName("HTTP メソッド未指定の @RequestMapping ハンドラは GET として拾い、分類を強制する")
    void メソッド未指定のハンドラはGET扱い() {
        assertThat(endpointsOf(MethodlessMappingController.class)).containsExactlyInAnyOrder(
                "GET " + SHIFTS + "/guard-fixture/any",
                "POST " + SHIFTS + "/guard-fixture/post");
    }

    /**
     * 走査の分岐を確かめるための架空のマッピング。{@code @RestController} を付けない（付けると他の IT の
     * コンポーネント走査で実在の EP として登録されてしまう。{@link #endpointsOf} は注釈の有無を見ない）。
     */
    @RequestMapping(SHIFTS + "/guard-fixture")
    static class MethodlessMappingController {
        @RequestMapping("/any")
        public String any() {
            return "";
        }

        @RequestMapping(path = "/post", method = RequestMethod.POST)
        public String post() {
            return "";
        }
    }

    private static Set<String> coveredByIt() {
        Set<String> covered = new HashSet<>();
        for (ShiftUnpublishedReadConcealmentContractIT.Ep ep : ShiftUnpublishedReadConcealmentContractIT.Ep.values()) {
            covered.add(ep.method + " " + ep.path);
        }
        covered.addAll(ShiftUnpublishedReadConcealmentContractIT.ID_BASED_ENDPOINTS);
        covered.addAll(ShiftSwapUnpublishedConcealmentContractIT.COVERED_ENDPOINTS);
        return covered;
    }

    /** 対象: 全 GET と、変更依頼の作成（POST /change-requests）・交代申請の作成（POST /swap-requests）。 */
    private static Set<String> declaredEndpoints() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<String> endpoints = new TreeSet<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(CONTROLLER_PACKAGE)) {
            endpoints.addAll(endpointsOf(Class.forName(definition.getBeanClassName())));
        }
        return endpoints.stream()
                .filter(e -> e.startsWith("GET ") || e.equals(CHANGE_REQUEST_CREATE) || e.equals(SWAP_REQUEST_CREATE))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * 1 つの Controller が宣言する「METHOD path」。HTTP メソッド未指定のハンドラは全メソッドを受けるので GET として返す
     * （クラス側の {@code @RequestMapping} に method があればそれに従う）。
     */
    static Set<String> endpointsOf(Class<?> controller) {
        RequestMapping classMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
        String[] prefixes = classMapping == null ? new String[]{""} : paths(classMapping);
        RequestMethod[] classMethods = classMapping == null ? new RequestMethod[0] : classMapping.method();
        Set<String> endpoints = new TreeSet<>();
        for (Method method : controller.getDeclaredMethods()) {
            RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
            if (mapping == null) {
                continue;
            }
            RequestMethod[] httpMethods = mapping.method().length > 0 ? mapping.method()
                    : classMethods.length > 0 ? classMethods
                    : new RequestMethod[]{RequestMethod.GET};
            for (RequestMethod httpMethod : httpMethods) {
                for (String prefix : prefixes) {
                    for (String suffix : paths(mapping)) {
                        endpoints.add(httpMethod.name() + " " + prefix + suffix);
                    }
                }
            }
        }
        return endpoints;
    }

    private static String[] paths(RequestMapping mapping) {
        String[] values = Stream.concat(Stream.of(mapping.value()), Stream.of(mapping.path()))
                .distinct().toArray(String[]::new);
        return values.length == 0 ? new String[]{""} : values;
    }
}
