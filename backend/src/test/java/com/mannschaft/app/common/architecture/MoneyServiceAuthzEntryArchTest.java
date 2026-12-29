package com.mannschaft.app.common.architecture;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.AbstractClassesTransformer;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.library.freeze.FreezingArchRule;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.persistence.Entity;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.all;

/**
 * 金銭系 Service の public メソッドが認可を経ずに呼べないかを見張る番人（CMP-261012-2337・陣立て書 第3.1版）。
 *
 * <h2>保証範囲（S1）</h2>
 * <ul>
 *   <li>β1（{@code [MONEY-ENTRY]}）: HTTP の入口（Controller の Mapping メソッド）が、認可なしの金銭メソッドを
 *       <b>直接</b>呼ぶ（メソッド参照を含む）なら、その EP 自身に局所の認可（{@code @PreAuthorize}・監査済マーカー 4 種・
 *       EP 本体か同じクラスの helper を深さ 3 まで辿った先からの認可クラスの直接呼び出し）があること。</li>
 *   <li>γ（{@code [MONEY-ORPHAN]}）: 認可なしの金銭メソッドが、本番に外部の呼び出し元（他のトップレベルクラスからの
 *       呼び出し・メソッド参照）も起動注釈も持たないこと（CMP-260909-2149 型）。</li>
 *   <li>HTTP の入口 → W6b に登録した Facade → tx 本体の経路は、既存の {@link AuthzTxFacadeRegistryArchTest} が受け持つ。</li>
 * </ul>
 *
 * <h2>機械検査の対象外（S1 の限定。β1・γ が緑でも保証しない）</h2>
 * <ol>
 *   <li>非 Controller の部品（Facade・バックグラウンドの部品・ドメイン間の窓口・内部の部品）を経由する経路</li>
 *   <li>認可した対象 ID と、金銭メソッドに渡す ID の一致</li>
 *   <li>認可と呼び出しの順序</li>
 *   <li>HTTP 以外の入口（バッチ・イベント・Webhook・STOMP）</li>
 *   <li>リフレクション・SpEL による呼び出し</li>
 *   <li>金銭系の定義（M-A・M-B）から外れる金額</li>
 * </ol>
 * これらは Wave4（{@link AuthzControllerGuardArchTest}）・D-3T・結合試験に委ねる。
 *
 * <h2>定義</h2>
 * <ul>
 *   <li>金銭系 Service = M-A（{@link Rules#coreMoneyPackages()} の各パッケージとその下位にある {@code @Service} の具象クラス）
 *       ∪ M-B（{@link Rules#moneyEntities()} の {@code @Entity} を、直接の上位 interface の型引数に持つ
 *       {@code *Repository} を、フィールドに持つ {@code @Service}）。</li>
 *   <li>対象メソッド = {@link AuthzTxFacadeRegistryArchTest#effectivePublicMethods} から、上位の interface で宣言された
 *       static メソッドを除いたもの（interface の static は実装クラスに継承されない）。</li>
 *   <li>認可なし = メソッド・宣言クラス・金銭系 Service のいずれにも {@code @PreAuthorize}・{@code @AuthorizedInService} が無く、
 *       {@link Rules#appRootPackage()} の中を深さ 2 まで（ラムダを含めて）辿っても {@link #isAuthorizationClass} に届かないもの。</li>
 *   <li>認可クラスの集合 = Wave4 の集合（{@code AccessControlService}・{@code ContentVisibilityChecker}・{@code *AccessGuard}・
 *       {@code *AccessService}・{@code *AccessGate}）∪ {@code *AccessPolicy} ∪ {@code *Authorizer}。この拡張はこの番人だけのもので、
 *       Wave4・W6b の判定は変えない。</li>
 *   <li>起動注釈（γ の救済の根拠）: {@link #LAUNCH_ANNOTATIONS} の固定した優先順。{@code @SchedulerLock}・{@code @PodLocalScheduled}・
 *       {@code @Async}・{@code @BatchEndpointExempt} は付随注釈で、単独では根拠にしない。</li>
 * </ul>
 *
 * <h2>凍結キー（第 8 ストア。1 違反 1 行・自然順・重複なし）</h2>
 * 行番号・helper の経路・ラムダの番号は含めない。引数型は参照型が {@link JavaClass#getName()}（入れ子は {@code $}）、
 * プリミティブ型は Java の型名。継承・default メソッドのキーは宣言クラス。
 * <ul>
 *   <li>γ: {@code <宣言クラス>.<名前>(<引数型, ...>) [MONEY-ORPHAN] is a money service method without authorization and without production callers}</li>
 *   <li>β1: {@code <Controller>.<EP>(<引数型, ...>) [MONEY-ENTRY] directly calls unauthorized money service method <宣言クラス>.<名前>(<引数型, ...>) without local authorization}。
 *       EP に帰属できない呼び出し（Controller の public でない Mapping、Controller の中の入れ子クラスの Mapping など）も、
 *       呼び出し元（ラムダは名前の部分のメソッド）を先頭に書いて違反にする。</li>
 * </ul>
 * 既存違反は {@link FreezingArchRule} で凍結し、新しい違反だけを赤にする。解消した行はストアから自動で消える。
 */
@AnalyzeClasses(
    packages = "com.mannschaft.app",
    importOptions = ImportOption.DoNotIncludeTests.class
)
@ArchTag(ArchUnitTestTag.ARCHUNIT)
class MoneyServiceAuthzEntryArchTest {

    /** 凍結ストアの照合キー（{@code stored.rules} のルール説明）。AC-5 で固定。 */
    static final String RULE_DESCRIPTION =
        "money service methods must not be callable without authorization (CMP-261012-2337)";

    /** γ（本番に呼び出し元が無い認可なしの金銭メソッド）の行の印。 */
    static final String ORPHAN_TAG = "[MONEY-ORPHAN]";

    /** β1（Controller が認可なしの金銭メソッドを局所の認可なしに直接呼ぶ）の行の印。 */
    static final String ENTRY_TAG = "[MONEY-ENTRY]";

    private static final String ORPHAN_TAIL =
        " " + ORPHAN_TAG + " is a money service method without authorization and without production callers";
    private static final String ENTRY_MIDDLE = " " + ENTRY_TAG + " directly calls unauthorized money service method ";
    private static final String ENTRY_TAIL = " without local authorization";

    /** 金銭系 Service の種別。 */
    enum MoneyKind {
        /** 金銭の中核パッケージの下にある {@code @Service}。 */
        M_A,
        /** 登録簿の Entity の Repository をフィールドに持つ {@code @Service}。 */
        M_B
    }

    /**
     * 番人の入力一式（本番の表と、自己試験の fixture の表を同じ判定に通すため）。
     *
     * @param appRootPackage    認可の BFS で展開するアプリのルートパッケージ（本番は {@code com.mannschaft.app}）
     * @param coreMoneyPackages M-A のパッケージ（本番は payment・billing・receipt・budget・shiftbudget の 5 つ）
     * @param moneyEntities     登録簿（M-A の外にある金銭の {@code @Entity} の FQN）
     * @param excludedEntities  除外表（金額らしい列を持つが金銭系にしない {@code @Entity} の FQN → 理由）
     */
    record Rules(
            String appRootPackage,
            Set<String> coreMoneyPackages,
            Set<String> moneyEntities,
            Map<String, String> excludedEntities) {
    }

    private static final String APP = "com.mannschaft.app.";

    /** 本番の表（マスター御裁可 2026-12-29・裁可事項 1: M-A 5 パッケージ・登録簿 22 件・除外表 15 件）。 */
    static final Rules RULES = new Rules(
        "com.mannschaft.app",
        Set.of(APP + "payment", APP + "billing", APP + "receipt", APP + "budget", APP + "shiftbudget"),
        Set.of(
            APP + "advertising.entity.AdDailyStatsEntity",
            APP + "advertising.entity.AdInvoiceEntity",
            APP + "advertising.entity.AdInvoiceItemEntity",
            APP + "advertising.campaign.entity.AdMessagingCampaign",
            APP + "advertising.entity.AdRateCardEntity",
            APP + "analytics.entity.AnalyticsDailyRevenueEntity",
            APP + "promotion.entity.CouponEntity",
            APP + "event.entity.EventTicketTypeEntity",
            APP + "facility.entity.FacilityBookingEntity",
            APP + "facility.entity.FacilityBookingEquipmentEntity",
            APP + "facility.entity.FacilityBookingPaymentEntity",
            APP + "parking.entity.ParkingSpacePriceHistoryEntity",
            APP + "parking.entity.ParkingSubleasePaymentEntity",
            APP + "promotion.entity.PromotionBillingRecordEntity",
            APP + "property.entity.PropertyWorkPackageEntity",
            APP + "recruitment.entity.RecruitmentCancellationRecordEntity",
            APP + "recruitment.entity.RecruitmentListingEntity",
            APP + "repairplan.entity.RepairQuoteCard",
            APP + "reservation.entity.ReservationMenuEntity",
            APP + "shift.entity.ShiftHourlyRateEntity",
            APP + "ticket.entity.TicketPaymentEntity",
            APP + "ticket.entity.TicketProductEntity"),
        Map.ofEntries(
            Map.entry(APP + "actionmemo.entity.ActionMemoEntity", "progressRate は進捗率で、金額ではない"),
            Map.entry(APP + "todo.entity.ProjectEntity", "progressRate は進捗率で、金額ではない"),
            Map.entry(APP + "todo.entity.ProjectMilestoneEntity", "progressRate は進捗率で、金額ではない"),
            Map.entry(APP + "todo.entity.TodoEntity", "progressRate は進捗率で、金額ではない"),
            Map.entry(APP + "analytics.entity.AnalyticsMonthlySnapshotEntity",
                "userChurnRate・revenueChurnRate は解約率の集計値で、金額ではない"),
            Map.entry(APP + "school.entity.AttendanceRequirementRuleEntity",
                "maxAbsenceRate・minAttendanceRate・warningThresholdRate は出席率の閾値で、金額ではない"),
            Map.entry(APP + "school.entity.AttendanceRequirementEvaluationEntity",
                "currentAttendanceRate は出席率で、金額ではない"),
            Map.entry(APP + "school.entity.StudentAttendanceSummaryEntity",
                "attendanceRate・periodAttendanceRate は出席率で、金額ではない"),
            Map.entry(APP + "resident.entity.PropertyListingEntity",
                "askingPrice は物件掲示の希望価格の表示で、アプリ内の金銭の移動が無い"),
            Map.entry(APP + "reservation.entity.ReservationSlotTemplateEntity",
                "price は予約枠の雛形の価格の表示・設定で、この Entity を通る金銭の移動が無い"),
            Map.entry(APP + "reservation.entity.ReservationSlotEntity",
                "price は予約枠の価格の表示・設定で、この Entity を通る金銭の移動が無い"),
            Map.entry(APP + "equipment.entity.EquipmentItemEntity",
                "purchasePrice は備品の購入価格の記録で、アプリ内の決済が無い"),
            Map.entry(APP + "parking.entity.ParkingWatchlistEntity",
                "maxPrice は空き区画の通知条件の上限価格で、金銭の移動が無い"),
            Map.entry(APP + "repairplan.entity.RepairPlanItem",
                "estimatedAmount は修繕計画の概算額で、見積り（RepairQuoteCard・登録簿）や決済ではない"),
            Map.entry(APP + "recruitment.entity.RecruitmentTemplateEntity",
                "defaultPrice は募集の雛形の既定価格で、実際の価格は募集（RecruitmentListingEntity・登録簿）が持つ")));

    @ArchTest
    static final ArchRule money_service_methods_must_not_be_callable_without_authorization =
        FreezingArchRule.freeze(rule(RULES));

    // ------------------------------------------------------------------
    // 判定に使う注釈・名前
    // ------------------------------------------------------------------

    /** 自己認可の注釈（メソッド・宣言クラス・金銭系 Service のどれかに付けば認可あり）。 */
    private static final List<String> SELF_AUTHORIZATION_ANNOTATIONS =
        List.of(PreAuthorize.class.getName(), AuthorizedInService.class.getName());

    /** EP の局所の認可の注釈（メソッドか宣言クラス）。{@code @SelfScopedEndpoint} はメソッドだけを見る。 */
    private static final List<String> ENDPOINT_MARKERS = List.of(
        PreAuthorize.class.getName(), AuthorizedInService.class.getName(),
        AuthorizedByPathConfig.class.getName(), IntentionallyPublic.class.getName());

    /**
     * 起動注釈（本番から呼び出し元が無くても γ にしない根拠）。並びは集計の固定の優先順（§2.5）。
     * Kafka・RabbitMQ は依存に無いため FQN の文字列で判定する。
     */
    static final List<String> LAUNCH_ANNOTATIONS = List.of(
        Scheduled.class.getName(),
        BatchEndpoint.class.getName(),
        TransactionalEventListener.class.getName(),
        EventListener.class.getName(),
        "org.springframework.kafka.annotation.KafkaListener",
        "org.springframework.amqp.rabbit.annotation.RabbitListener",
        PostConstruct.class.getName(),
        PreDestroy.class.getName());

    private static final String ACCESS_CONTROL_SERVICE_FQN = "com.mannschaft.app.common.AccessControlService";
    private static final String CONTENT_VISIBILITY_CHECKER_FQN =
        "com.mannschaft.app.common.visibility.ContentVisibilityChecker";
    /** Wave4 の語尾（{@code AccessGuard}・{@code AccessService}・{@code AccessGate}）に、この番人だけ 2 つを加えたもの。 */
    private static final List<String> AUTHORIZATION_SUFFIXES =
        List.of("AccessGuard", "AccessService", "AccessGate", "AccessPolicy", "Authorizer");

    /** 自己認可の BFS の深さ（起点＝0）。 */
    private static final int SELF_AUTHORIZATION_DEPTH = 2;
    /** EP の局所の認可で辿る、同じクラスの helper の深さ（起点＝0）。 */
    private static final int ENDPOINT_HELPER_DEPTH = 3;

    /** 金額の型（AC-1・AC-2）。 */
    private static final Set<String> MONEY_FIELD_TYPES =
        Set.of("java.math.BigDecimal", "java.lang.Long", "java.lang.Integer", "long", "int");
    /** 金額らしい列の名前（AC-2 の母集団）。 */
    private static final Pattern MONEY_FIELD_NAME =
        Pattern.compile("(?i).*(amount|price|fee|rate|wage|salary|yen|cost)");
    private static final String REPOSITORY_SUFFIX = "Repository";
    private static final String LAMBDA_PREFIX = "lambda$";

    // ------------------------------------------------------------------
    // 定義・登録簿・網羅性（AC-1・AC-2）
    // ------------------------------------------------------------------

    /** 金銭系 Service（FQN → 種別）。M-A と M-B の両方に当たるものは M-A とする。 */
    static Map<String, MoneyKind> moneyServices(JavaClasses classes, Rules rules) {
        Set<String> moneyRepositories = new HashSet<>();
        repositoriesByEntity(classes, rules).values().forEach(moneyRepositories::addAll);
        Map<String, MoneyKind> result = new TreeMap<>();
        for (JavaClass clazz : classes) {
            if (!clazz.isAnnotatedWith(Service.class) || clazz.isInterface()
                    || clazz.getModifiers().contains(JavaModifier.ABSTRACT)) {
                continue;
            }
            if (inPackages(clazz.getPackageName(), rules.coreMoneyPackages())) {
                result.put(clazz.getName(), MoneyKind.M_A);
            } else if (clazz.getFields().stream()
                    .anyMatch(field -> moneyRepositories.contains(field.getRawType().getName()))) {
                result.put(clazz.getName(), MoneyKind.M_B);
            }
        }
        return result;
    }

    /** AC-2 の母集団: M-A のパッケージの外にある、金額の型で金額らしい名前の列を持つ {@code @Entity} の FQN。 */
    static Set<String> moneyEntityPopulation(JavaClasses classes, Rules rules) {
        Set<String> result = new TreeSet<>();
        for (JavaClass clazz : classes) {
            if (clazz.isAnnotatedWith(Entity.class)
                    && !inPackages(clazz.getPackageName(), rules.coreMoneyPackages())
                    && hasMoneyField(clazz)) {
                result.add(clazz.getName());
            }
        }
        return result;
    }

    /** AC-1: 登録簿の不備（空・不在・金額の型が無い・Repository が 0・M-B が 0・M-A のパッケージが空）。空なら健全。 */
    static List<String> registryProblems(JavaClasses classes, Rules rules) {
        List<String> problems = new ArrayList<>();
        if (rules.moneyEntities().isEmpty()) {
            problems.add("登録簿が空");
        }
        Map<String, List<String>> repositories = repositoriesByEntity(classes, rules);
        for (String entity : new TreeSet<>(rules.moneyEntities())) {
            if (!classes.contain(entity) || !classes.get(entity).isAnnotatedWith(Entity.class)) {
                problems.add("登録した @Entity が存在しない: " + entity);
                continue;
            }
            if (!hasMoneyField(classes.get(entity))) {
                problems.add("登録した @Entity が金額の型の列を持たない: " + entity);
            }
            if (repositories.get(entity).isEmpty()) {
                problems.add("登録した @Entity を型引数に持つ Repository が 0 件: " + entity);
            }
        }
        Map<String, MoneyKind> services = moneyServices(classes, rules);
        if (!services.containsValue(MoneyKind.M_B)) {
            problems.add("M-B（登録簿の Repository を持つ @Service）が 0 件");
        }
        for (String core : new TreeSet<>(rules.coreMoneyPackages())) {
            boolean present = services.entrySet().stream()
                .anyMatch(e -> e.getValue() == MoneyKind.M_A
                    && inPackages(classes.get(e.getKey()).getPackageName(), Set.of(core)));
            if (!present) {
                problems.add("M-A のパッケージに金銭系 Service が 0 件: " + core);
            }
        }
        return problems;
    }

    /** AC-2: 網羅性の不備（未分類・理由が空白・古くなった除外）。空なら健全。 */
    static List<String> coverageProblems(JavaClasses classes, Rules rules) {
        List<String> problems = new ArrayList<>();
        Set<String> population = moneyEntityPopulation(classes, rules);
        for (String entity : population) {
            if (!rules.moneyEntities().contains(entity) && !rules.excludedEntities().containsKey(entity)) {
                problems.add("登録簿にも除外表にも無い金額らしい @Entity: " + entity);
            }
        }
        for (Map.Entry<String, String> exclusion : new TreeMap<>(rules.excludedEntities()).entrySet()) {
            if (exclusion.getValue() == null || exclusion.getValue().isBlank()) {
                problems.add("除外の理由が空白: " + exclusion.getKey());
            }
            if (!population.contains(exclusion.getKey())) {
                problems.add("母集団に無い古い除外: " + exclusion.getKey());
            }
        }
        return problems;
    }

    /** 登録簿の Entity → その Entity を直接の上位 interface の型引数に持つ {@code *Repository} interface の FQN。 */
    private static Map<String, List<String>> repositoriesByEntity(JavaClasses classes, Rules rules) {
        Map<String, List<String>> result = new TreeMap<>();
        for (String entity : rules.moneyEntities()) {
            result.put(entity, new ArrayList<>());
        }
        for (JavaClass clazz : classes) {
            if (!clazz.isInterface() || !clazz.getSimpleName().endsWith(REPOSITORY_SUFFIX)) {
                continue;
            }
            for (JavaType superInterface : clazz.getInterfaces()) {
                if (!(superInterface instanceof JavaParameterizedType parameterized)) {
                    continue;
                }
                for (JavaType argument : parameterized.getActualTypeArguments()) {
                    List<String> repositories = result.get(argument.toErasure().getName());
                    if (repositories != null && !repositories.contains(clazz.getName())) {
                        repositories.add(clazz.getName());
                    }
                }
            }
        }
        return result;
    }

    private static boolean hasMoneyField(JavaClass clazz) {
        for (JavaField field : clazz.getFields()) {
            if (MONEY_FIELD_TYPES.contains(field.getRawType().getName())
                    && MONEY_FIELD_NAME.matcher(field.getName()).matches()) {
                return true;
            }
        }
        return false;
    }

    private static boolean inPackages(String packageName, Set<String> packages) {
        return packages.stream().anyMatch(p -> packageName.equals(p) || packageName.startsWith(p + "."));
    }

    // ------------------------------------------------------------------
    // 認可の判定
    // ------------------------------------------------------------------

    /** この番人の認可クラス集合（Wave4 の集合 ∪ {@code *AccessPolicy} ∪ {@code *Authorizer}）。 */
    static boolean isAuthorizationClass(JavaClass clazz) {
        String fullName = clazz.getFullName();
        if (ACCESS_CONTROL_SERVICE_FQN.equals(fullName) || CONTENT_VISIBILITY_CHECKER_FQN.equals(fullName)) {
            return true;
        }
        String simpleName = clazz.getSimpleName();
        return AUTHORIZATION_SUFFIXES.stream().anyMatch(simpleName::endsWith);
    }

    /** 金銭メソッドが自分で認可しているか（注釈か、深さ 2 までの BFS で認可クラスに届く）。 */
    private static boolean isSelfAuthorized(JavaClass service, JavaMethod method, Rules rules) {
        for (String annotation : SELF_AUTHORIZATION_ANNOTATIONS) {
            if (method.isAnnotatedWith(annotation) || method.getOwner().isAnnotatedWith(annotation)
                    || service.isAnnotatedWith(annotation)) {
                return true;
            }
        }
        return reachesAuthorization(method, SELF_AUTHORIZATION_DEPTH,
            callee -> callee.getOwner().getPackageName().startsWith(rules.appRootPackage()));
    }

    /** EP の局所の認可（注釈・マーカー、または EP 本体か同じトップレベルクラスの helper を深さ 3 まで辿った認可クラスの呼び出し）。 */
    private static boolean hasLocalAuthorization(JavaMethod endpoint) {
        for (String marker : ENDPOINT_MARKERS) {
            if (endpoint.isAnnotatedWith(marker) || endpoint.getOwner().isAnnotatedWith(marker)) {
                return true;
            }
        }
        if (endpoint.isAnnotatedWith(SelfScopedEndpoint.class)) {
            return true;
        }
        JavaClass controller = topLevel(endpoint.getOwner());
        return reachesAuthorization(endpoint, ENDPOINT_HELPER_DEPTH,
            callee -> topLevel(callee.getOwner()).equals(controller)
                || controller.isAssignableTo(callee.getOwner().getName()));
    }

    /**
     * 起点から呼び出しを（ラムダの中も含めて）BFS で辿り、訪問したメソッドのどれかが認可クラスを直接呼ぶか。
     *
     * @param expand 展開してよい呼び出し先（アプリのパッケージ内、または同じクラスの中）
     */
    private static boolean reachesAuthorization(JavaMethod start, int maxDepth,
            Predicate<JavaMethod> expand) {
        Set<String> visited = new HashSet<>();
        visited.add(start.getFullName());
        Deque<MethodAtDepth> queue = new ArrayDeque<>();
        queue.add(new MethodAtDepth(start, 0));
        while (!queue.isEmpty()) {
            MethodAtDepth current = queue.poll();
            List<JavaMethodCall> calls = callsIncludingLambdas(current.method());
            for (JavaMethodCall call : calls) {
                if (isAuthorizationClass(call.getTargetOwner())) {
                    return true;
                }
            }
            if (current.depth() >= maxDepth) {
                continue;
            }
            for (JavaMethodCall call : calls) {
                Optional<JavaMethod> resolved = call.getTarget().resolveMember();
                if (resolved.isEmpty() || !expand.test(resolved.get())) {
                    continue;
                }
                if (visited.add(resolved.get().getFullName())) {
                    queue.add(new MethodAtDepth(resolved.get(), current.depth() + 1));
                }
            }
        }
        return false;
    }

    /** メソッド自身と、その中のラムダ（{@code lambda$<名前>$N}）からの呼び出し。 */
    private static List<JavaMethodCall> callsIncludingLambdas(JavaMethod method) {
        List<JavaMethodCall> calls = new ArrayList<>(method.getMethodCallsFromSelf());
        String lambdaPrefix = LAMBDA_PREFIX + method.getName() + "$";
        for (JavaMethod candidate : method.getOwner().getMethods()) {
            if (candidate.getName().startsWith(lambdaPrefix)) {
                calls.addAll(candidate.getMethodCallsFromSelf());
            }
        }
        return calls;
    }

    private record MethodAtDepth(JavaMethod method, int depth) {
    }

    // ------------------------------------------------------------------
    // β1・γ の判定（AC-3・AC-4・AC-5）
    // ------------------------------------------------------------------

    /** β1 と γ の凍結キー（自然順・重複なし）。 */
    static List<String> violations(JavaClasses classes, Rules rules) {
        return evaluate(classes, rules).lines();
    }

    /** β1 の対象のうち、どの正規の EP にも帰属できない呼び出し（{@code 呼び出し元 -> 金銭メソッド}、自然順・重複なし）。 */
    static List<String> unattributedEntryCalls(JavaClasses classes, Rules rules) {
        return evaluate(classes, rules).unattributed();
    }

    /** 凍結前のルール。説明は {@link #RULE_DESCRIPTION}、違反の行は {@link #violations} と一致する。 */
    static ArchRule rule(Rules rules) {
        AbstractClassesTransformer<String> lines =
            new AbstractClassesTransformer<>("money service authorization violations") {
                @Override
                public Iterable<String> doTransform(JavaClasses classes) {
                    return violations(classes, rules);
                }
            };
        return all(lines)
            .should(new ArchCondition<String>("not exist") {
                @Override
                public void check(String line, ConditionEvents events) {
                    events.add(SimpleConditionEvent.violated(line, line));
                }
            })
            .allowEmptyShould(true)
            .as(RULE_DESCRIPTION);
    }

    private record Evaluation(List<String> lines, List<String> unattributed) {
    }

    private static Evaluation evaluate(JavaClasses classes, Rules rules) {
        Set<String> lines = new TreeSet<>();
        Set<String> unattributed = new TreeSet<>();
        for (String serviceName : moneyServices(classes, rules).keySet()) {
            JavaClass service = classes.get(serviceName);
            for (JavaMethod method : targetMethods(service)) {
                if (isSelfAuthorized(service, method, rules)) {
                    continue;
                }
                List<JavaCodeUnit> externalOrigins = externalOrigins(service, method);
                if (externalOrigins.isEmpty()) {
                    if (LAUNCH_ANNOTATIONS.stream().noneMatch(method::isAnnotatedWith)) {
                        lines.add(signature(method) + ORPHAN_TAIL);
                    }
                    continue;
                }
                String tail = ENTRY_MIDDLE + signature(method) + ENTRY_TAIL;
                for (JavaCodeUnit origin : externalOrigins) {
                    JavaClass controller = topLevel(origin.getOwner());
                    if (!ControllerEndpoints.isControllerClass(controller)) {
                        continue; // 独立した非 Controller クラスからの呼び出しは S1 の対象外
                    }
                    List<JavaMethod> endpoints = attributedEndpoints(controller, origin);
                    if (endpoints.isEmpty()) {
                        String caller = signature(namedCodeUnit(origin));
                        lines.add(caller + tail);
                        unattributed.add(caller + " -> " + signature(method));
                        continue;
                    }
                    for (JavaMethod endpoint : endpoints) {
                        if (!hasLocalAuthorization(endpoint)) {
                            lines.add(signature(endpoint) + tail);
                        }
                    }
                }
            }
        }
        return new Evaluation(List.copyOf(lines), List.copyOf(unattributed));
    }

    /** 対象メソッド: 有効な public メソッドから、上位の interface で宣言された static メソッドを除いたもの。 */
    private static List<JavaMethod> targetMethods(JavaClass service) {
        return AuthzTxFacadeRegistryArchTest.effectivePublicMethods(service).stream()
            .filter(m -> !(m.getOwner().isInterface() && m.getModifiers().contains(JavaModifier.STATIC)))
            .toList();
    }

    /** 外部の呼び出し元: 宣言の集合への、他のトップレベルクラスからの呼び出しとメソッド参照（bridge からのものは除く）。 */
    private static List<JavaCodeUnit> externalOrigins(JavaClass service, JavaMethod method) {
        JavaClass serviceTop = topLevel(service);
        List<JavaCodeUnit> result = new ArrayList<>();
        for (JavaMethod declaration : declarations(service, method)) {
            List<JavaCodeUnit> origins = new ArrayList<>();
            declaration.getCallsOfSelf().forEach(call -> origins.add(call.getOrigin()));
            declaration.getReferencesToSelf().forEach(reference -> origins.add(reference.getOrigin()));
            for (JavaCodeUnit origin : origins) {
                if (!topLevel(origin.getOwner()).equals(serviceTop)
                        && !origin.getModifiers().contains(JavaModifier.BRIDGE)) {
                    result.add(origin);
                }
            }
        }
        return result;
    }

    /**
     * 宣言の集合: 自分自身・同じ署名を持つ上位型の宣言・bridge が覆う上位型の宣言。
     *
     * <ul>
     *   <li>static メソッドは継承・上書きの関係に無い独立したメソッドなので、同じ署名でも集合に入れない（検分 高-1）。</li>
     *   <li>bridge は、対象メソッドの範囲（{@link AuthzTxFacadeRegistryArchTest#effectivePublicMethods}）と同じく
     *       金銭系 Service 自身とその上位クラスのすべてから探す。親クラスが総称 interface を具体化し、子がそれを継承する場合、
     *       bridge は親クラスにある（検分 高-2）。</li>
     * </ul>
     */
    private static Set<JavaMethod> declarations(JavaClass service, JavaMethod method) {
        Set<JavaMethod> result = new LinkedHashSet<>();
        result.add(method);
        List<JavaClass> supertypes = new ArrayList<>(service.getAllRawInterfaces());
        supertypes.addAll(service.getAllRawSuperclasses());
        addSameSignature(result, supertypes, erasedSignature(method));
        List<JavaClass> bridgeOwners = new ArrayList<>();
        bridgeOwners.add(service);
        bridgeOwners.addAll(service.getAllRawSuperclasses());
        for (JavaClass owner : bridgeOwners) {
            for (JavaMethod bridge : owner.getMethods()) {
                if (bridge.getModifiers().contains(JavaModifier.BRIDGE) && bridge.getName().equals(method.getName())
                        && bridge.getMethodCallsFromSelf().stream()
                            .anyMatch(call -> call.getTarget().resolveMember().map(method::equals).orElse(false))) {
                    addSameSignature(result, supertypes, erasedSignature(bridge));
                }
            }
        }
        return result;
    }

    private static void addSameSignature(Set<JavaMethod> result, List<JavaClass> supertypes, String signature) {
        for (JavaClass supertype : supertypes) {
            for (JavaMethod candidate : supertype.getMethods()) {
                if (!candidate.getModifiers().contains(JavaModifier.STATIC)
                        && erasedSignature(candidate).equals(signature)) {
                    result.add(candidate);
                }
            }
        }
    }

    /**
     * 呼び出し元を正規の EP（{@link ControllerEndpoints#areMappingEndpointsOfControllerClasses()}）に帰属させる。
     * 呼び出し元が Mapping ならそれ自身、ラムダは名前の部分のメソッド、それ以外の helper は同じトップレベルクラスの中を
     * 呼び出しとメソッド参照の両方で逆に辿り、辿り着いたすべての EP を返す。空なら帰属できない。
     */
    private static List<JavaMethod> attributedEndpoints(JavaClass controller, JavaCodeUnit origin) {
        JavaCodeUnit start = namedCodeUnit(origin);
        if (isEndpoint(start)) {
            return List.of((JavaMethod) start);
        }
        List<JavaMethod> endpoints = new ArrayList<>();
        Set<JavaCodeUnit> visited = new HashSet<>();
        visited.add(start);
        Deque<JavaCodeUnit> queue = new ArrayDeque<>();
        queue.add(start);
        while (!queue.isEmpty()) {
            if (!(queue.poll() instanceof JavaMethod helper)) {
                continue;
            }
            List<JavaCodeUnit> callers = new ArrayList<>();
            helper.getCallsOfSelf().forEach(call -> callers.add(call.getOrigin()));
            helper.getReferencesToSelf().forEach(reference -> callers.add(reference.getOrigin()));
            for (JavaCodeUnit caller : callers) {
                if (!topLevel(caller.getOwner()).equals(controller)) {
                    continue;
                }
                JavaCodeUnit named = namedCodeUnit(caller);
                if (!visited.add(named)) {
                    continue;
                }
                if (isEndpoint(named)) {
                    endpoints.add((JavaMethod) named);
                } else {
                    queue.add(named);
                }
            }
        }
        return endpoints;
    }

    private static boolean isEndpoint(JavaCodeUnit codeUnit) {
        return codeUnit instanceof JavaMethod method
            && ControllerEndpoints.areMappingEndpointsOfControllerClasses().test(method);
    }

    /** ラムダ（{@code lambda$<名前>$N}）を名前の部分のメソッドに読み替える。それ以外はそのまま。 */
    private static JavaCodeUnit namedCodeUnit(JavaCodeUnit codeUnit) {
        if (!codeUnit.getName().startsWith(LAMBDA_PREFIX)) {
            return codeUnit;
        }
        String name = codeUnit.getName().split("\\$")[1];
        for (JavaMethod candidate : codeUnit.getOwner().getMethods()) {
            if (candidate.getName().equals(name)) {
                return candidate;
            }
        }
        return codeUnit;
    }

    private static JavaClass topLevel(JavaClass clazz) {
        JavaClass current = clazz;
        while (current.getEnclosingClass().isPresent()) {
            current = current.getEnclosingClass().get();
        }
        return current;
    }

    /** 凍結キーの署名: {@code <宣言クラス>.<名前>(<引数型, ...>)}。 */
    private static String signature(JavaCodeUnit codeUnit) {
        return codeUnit.getOwner().getName() + "." + codeUnit.getName() + "("
            + codeUnit.getRawParameterTypes().stream().map(JavaClass::getName).collect(Collectors.joining(", ")) + ")";
    }

    /** 上書きの照合に使う署名（名前と引数の消去型）。 */
    private static String erasedSignature(JavaMethod method) {
        return method.getName() + method.getRawParameterTypes().stream().map(JavaClass::getName).toList();
    }
}
