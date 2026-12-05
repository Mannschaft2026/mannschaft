package com.mannschaft.app.support.test;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.admin.service.FeatureFlagService;
import org.mockito.Mockito;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestContextAnnotationUtils;
import org.springframework.test.context.support.AbstractTestExecutionListener;

import java.lang.reflect.Method;

/**
 * 範囲外 API の閉鎖キー（{@value ExtendedScopeClosed#CLOSURE_KEY}）を、自動テストでは<b>既定で開く</b>全体リスナー
 * （陣 A1・マスター裁可 2026-12-04 の 2）。{@code META-INF/spring.factories} で全 Spring テストに登録する。
 *
 * <h2>なぜ要るか</h2>
 * <p>本番・開発 DB では閉鎖キーは seed で {@code is_enabled = 0}（閉鎖）であり、範囲外の全 {@code @RestController} が
 * クラス単位の {@code @RequireFeature} で閉じている。テストは Flyway を走らせず {@code feature_flags} が空なので、
 * 何もしなければ閉鎖キーは「行なし＝フェイルクローズ」で閉じ、範囲外 API の既存テスト（数百件）が一斉に
 * {@code 403 FEATURE_GATE_001} になる。閉鎖は「範囲外を外から叩けなくする」ための入口の蓋であり、
 * 範囲外機能そのものの振る舞いを確かめる既存テストの前提ではない。そこで既定を ON にし、
 * 閉鎖そのものを検証するテストだけ {@link ExtendedScopeClosed} 札で OFF にする。</p>
 *
 * <h2>何をするか</h2>
 * <ul>
 *   <li>各テストメソッドの前（{@link #beforeTestMethod}）に、閉鎖キーの行を upsert する。札が無ければ
 *       {@code is_enabled = 1}、札（テストメソッド・テストクラス・{@code @Nested} の外側クラスのいずれか）があれば
 *       {@code is_enabled = 0}。行を消すのではなく 0 の行を置くのは、本番 seed と同じ形にし、管理 API
 *       {@code PUT /api/v1/system-admin/feature-flags/{key}} で ON に切り替えられるようにするため。</li>
 *   <li>upsert と対で、{@code featureFlags} キャッシュの閉鎖キーを evict し、{@code featureFlagsPublicList} を落とす
 *       （{@link FeatureFlagTestSupport} の「行を入れるだけでは足りない」と同じ理由。前のテストの値が残るため）。</li>
 *   <li>{@link #prepareTestInstance} でもクラス単位の札に従って同じ処理をする（PER_CLASS の {@code @BeforeAll}
 *       など、最初のテストメソッドより前に範囲外 API を叩く準備処理のため）。</li>
 * </ul>
 *
 * <h2>順序（{@link #ORDER} = 3000）</h2>
 * <p>DI リスナー（2000）と {@code ContextKeyTestExecutionListener}（2100）の後＝コンテキストのロード後、
 * {@code TransactionalTestExecutionListener}（4000）の前＝テスト用トランザクションの開始前。
 * テスト TX の外で書くので、upsert はテスト TX のロールバックに巻き込まれず、テスト本体からも見える。</p>
 *
 * <h2>対象外</h2>
 * <p>{@code feature_flags} の Repository Bean を持たないコンテキスト（{@code @WebMvcTest} 等のスライス、最小構成の
 * {@code @ContextConfiguration}）では何もしない。そうしたコンテキストには {@code FeatureGateAspect} も
 * DB も無いため、閉鎖キーの状態に意味が無い。コンテキストを持たないテスト（Spring を使わない単体テスト）には
 * そもそも呼ばれない。{@code FeatureFlagService} を {@code @MockitoBean} で置き換えるテストは本リスナーの
 * 行では開かないので、そのテスト自身で閉鎖キーをスタブする（例: {@code AbstractSpotlightIT}）。</p>
 */
public class ExtendedScopeClosureTestExecutionListener extends AbstractTestExecutionListener {

    /** DI（2000）・ContextKey（2100）の後、TransactionalTestExecutionListener（4000）の前。 */
    public static final int ORDER = 3000;

    private static final String CLOSURE_KEY = ExtendedScopeClosed.CLOSURE_KEY;

    @Override
    public int getOrder() {
        return ORDER;
    }

    /**
     * static {@code @BeforeAll} は {@code prepareTestInstance} より前に走るため、クラスの札に従って先に upsert する。
     * コンテキストが未ロードなら何もしない（ロード後の {@code prepareTestInstance} が担う）。
     */
    @Override
    public void beforeTestClass(TestContext testContext) {
        apply(testContext, !isClosed(testContext.getTestClass(), null));
    }

    @Override
    public void prepareTestInstance(TestContext testContext) {
        apply(testContext, !isClosed(testContext.getTestClass(), null));
    }

    @Override
    public void beforeTestMethod(TestContext testContext) {
        apply(testContext, !isClosed(testContext.getTestClass(), testContext.getTestMethod()));
    }

    /** 札がテストメソッド、テストクラス、または {@code @Nested} の外側クラスに付いていれば閉鎖（OFF）。 */
    static boolean isClosed(Class<?> testClass, Method testMethod) {
        if (testMethod != null && AnnotatedElementUtils.hasAnnotation(testMethod, ExtendedScopeClosed.class)) {
            return true;
        }
        return TestContextAnnotationUtils.hasAnnotation(testClass, ExtendedScopeClosed.class);
    }

    private static void apply(TestContext testContext, boolean enabled) {
        if (!testContext.hasApplicationContext()) {
            return;
        }
        ApplicationContext context = testContext.getApplicationContext();
        FeatureFlagRepository repository = context.getBeanProvider(FeatureFlagRepository.class).getIfUnique();
        if (repository == null) {
            return;
        }
        FeatureFlagEntity entity = repository.findByFlagKey(CLOSURE_KEY)
                .orElseGet(() -> FeatureFlagEntity.builder()
                        .flagKey(CLOSURE_KEY)
                        .description("テスト用: 範囲外 API の閉鎖キー（既定 ON、@ExtendedScopeClosed で OFF）")
                        .build());
        if (entity.getId() == null || !Boolean.valueOf(enabled).equals(entity.getIsEnabled())) {
            entity.updateFlag(enabled, null);
            repository.save(entity);
        }
        evictClosureKey(context.getBeanProvider(CacheManager.class).getIfUnique());
        warmClosureKey(context, enabled);
    }

    /**
     * evict の直後に、FeatureGateAspect が使うのと同じ経路（{@link FeatureFlagService#isEnabled}）で閉鎖キーを読み、
     * {@code featureFlags} キャッシュを温めた状態でテストを始める。温めないと、テスト内の最初の範囲外リクエストだけ
     * feature_flags の SELECT が1本多くなり、クエリ数を数える IT が1回目だけ +1 になる（本番ではキャッシュが温まっており、
     * テスト仕組み由来の差）。{@code FeatureFlagService} が無い／モックのコンテキストでは何もしない
     * （モックの値はそのテスト自身がスタブする）。キャッシュが無効でも読むだけで害は無い。
     * 読んだ値が札どおりでなければ、upsert／evict の不整合なので即座に落とす。
     */
    private static void warmClosureKey(ApplicationContext context, boolean enabled) {
        FeatureFlagService service = context.getBeanProvider(FeatureFlagService.class).getIfUnique();
        if (service == null || Mockito.mockingDetails(service).isMock()) {
            return;
        }
        boolean actual = service.isEnabled(CLOSURE_KEY);
        if (actual != enabled) {
            throw new IllegalStateException("閉鎖キー " + CLOSURE_KEY + " の読み戻しが札と食い違う: 期待="
                    + enabled + ", 実際=" + actual + "（upsert／キャッシュ evict の不整合）");
        }
    }

    private static void evictClosureKey(CacheManager cacheManager) {
        if (cacheManager == null) {
            return;
        }
        Cache flags = cacheManager.getCache("featureFlags");
        if (flags != null) {
            flags.evict(CLOSURE_KEY);
        }
        Cache publicList = cacheManager.getCache("featureFlagsPublicList");
        if (publicList != null) {
            publicList.clear();
        }
    }
}
