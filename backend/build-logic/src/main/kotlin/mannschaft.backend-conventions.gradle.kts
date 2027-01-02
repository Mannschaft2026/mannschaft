import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

plugins {
    java
    jacoco
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

configurations {
    compileOnly {
        extendsFrom(configurations.annotationProcessor.get())
    }
}

repositories {
    mavenCentral()
}

val mapstructVersion = "1.6.3"

// -----------------------------------------------------------------------------
// Spring Boot BOM の版の個別上書き（CMP-261225-2113）
// -----------------------------------------------------------------------------
// io.spring.dependency-management は BOM のプロパティ（tomcat.version など）を依存の解決時にプロジェクトの
// プロパティから読むので、ここで extra に置けば root の Spring Boot BOM（3.5.16）の既定版を上書きできる。
// いずれも Boot 3.5.16 の BOM の版に残る CVE を消すための一時的な上書きで、Boot 4（Framework 7）へ移行して
// BOM の既定版が追いついたら不要になる。そのときにここを消すこと（消し忘れると古い版に固定され続ける）。
//
// Tomcat: BOM 既定 10.1.55 → 10.1.57。10.1.55 以前に残る Tomcat の CVE（OWASP Dependency-Check の報告）を消す。
//   10.1.57 でも残る CVE（10.1.58 で修正）のうち到達しないものは owasp-suppression.xml に理由付きで抑制してある。
extra["tomcat.version"] = "10.1.57"
// Netty: BOM 既定 4.1.135.Final → 4.1.137.Final。WebClient（reactor-netty）経由で使う netty の CVE を消す。
extra["netty.version"] = "4.1.137.Final"
// Log4j2: BOM 既定 2.24.3 → 2.25.4。log4j-api / log4j-to-slf4j（ログは Logback へ橋渡し）の 2.24.3 に残る CVE を消す。
extra["log4j2.version"] = "2.25.4"
// MySQL Connector/J: BOM 既定 9.7.0 → 9.6.0（上げるのではなく戻す。これだけは Boot 4 移行でなく修正版の公開で外す）。
//   9.7.0 には Oracle CPU 2026-07 の CVE-2026-60586（7.7）・CVE-2026-60623（7.1）・CVE-2026-60624（6.5）・
//   CVE-2026-61082（6.5）が残る。影響範囲は 9.7.0〜9.7.1 で、Boot 3.5.13 まで使っていた 9.6.0 は範囲外。
//   Maven Central の最新が 9.7.0 で修正版がまだ無いため、範囲外の 9.6.0 に戻す。
//   解除条件: 9.7.2 以上か 9.8 系の修正版が Maven Central に出たら、この行を消して BOM の版（か修正版）へ戻す。
//   migration-baseline（backend/scripts/migration-baseline/lib.sh の CONNECTOR_VERSION）も同じ版にそろえること。
extra["mysql.version"] = "9.6.0"

dependencies {
    // F12.3: 新規GDPR ZIPのWinZip AES-256保護（標準ZIP暗号は使わない）
    implementation("net.lingala.zip4j:zip4j:2.11.6")
    implementation("com.ibm.icu:icu4j:78.3")
    // Spring Boot Starters
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    // L1-M: Boot 3.5 系で実測した版を固定。公開 Registry SPI は compile classpath に置く。
    implementation("org.springframework.modulith:spring-modulith-starter-jpa:1.4.13")
    implementation("org.springframework.modulith:spring-modulith-events-core:1.4.13")
    // 本番のモジュール検出で、共通監査マーカーを型単位で公開する。
    implementation("org.springframework.modulith:spring-modulith-core:1.4.13")
    // Modulith の推移依存による番人の版上げを防ぎ、採用版を全構成で固定する。
    constraints {
        implementation("com.tngtech.archunit:archunit") {
            version { strictly("1.3.0") }
        }
        // web-push 5.1.1（最終版）の推移依存の CVE を消すための上書き（CMP-261225-2113）。
        // jose4j: web-push が VAPID の JWT（ES256）の署名に使う。0.7.0 には CVE-2023-31582・CVE-2023-51775・
        //   CVE-2024-29371 が残る。署名に使う API（JsonWebSignature / JwtClaims）は 0.9.6 でも同じ。
        implementation("org.bitbucket.b_c:jose4j") {
            version { require("0.9.6") }
            because("web-push 5.1.1 が持ち込む jose4j 0.7.0 の CVE を消す（CMP-261225-2113）")
        }
        // async-http-client: web-push の PushAsyncService だけが使う（このアプリは PushService を使い、
        //   送信は Apache HttpAsyncClient で行う）。2.10.4 には CVE-2026-45300（Cookie の別オリジン漏れ）が残るので
        //   2.x の最新へ上げる。web-push を更新するか置き換えたら見直す。
        implementation("org.asynchttpclient:async-http-client") {
            version { require("2.16.1") }
            because("web-push 5.1.1 が持ち込む async-http-client 2.10.4 の CVE-2026-45300 を消す（CMP-261225-2113）")
        }
        // swagger-ui の webjar: springdoc 2.8.17 が持ち込む 5.32.2 は DOMPurify 3.3.2 を同梱しており、
        //   CVE-2026-65898（3.4.11 未満）などが残る。DOMPurify 3.4.17 を同梱する 5.36.0 に上げる
        //   （npm の swagger-ui-dist 5.36.0 の swagger-ui-bundle.js で DOMPurify.version="3.4.17" を確認）。
        //   本番（application-prod.yml）は swagger-ui を無効にしているが、開発・検証の環境で配るので上げる。
        //   springdoc を DOMPurify 3.4.11 以上の swagger-ui を持ち込む版に上げたら消す。
        //   5.36.0（webjar の最新）同梱の DOMPurify 3.4.17 に残る CVE-2026-144292・CVE-2026-140391（SAFE_FOR_TEMPLATES の回避。
        //   3.4.18 で修正）は、swagger-ui が SAFE_FOR_TEMPLATES を使わず本番で配信しないため owasp-suppression.xml に抑制してある。
        //   springdoc は同梱の springdoc.config.properties の springdoc.swagger-ui.version（5.32.2）で webjar を探すが、
        //   SwaggerUiWebjarVersionEnvironmentPostProcessor がクラスパス上の webjar の版をその設定へ入れるので、版はここ1か所で足りる
        //   （application.yml に版を書かない。番人は SwaggerUiWebjarVersionTest）。
        implementation("org.webjars:swagger-ui") {
            version { require("5.36.0") }
            because("swagger-ui 5.32.2 同梱の DOMPurify 3.3.2 の CVE-2026-65898 などを消す（CMP-261225-2113）")
        }
    }
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // F10.5 Phase 10-α: Micrometer Prometheus registry — /actuator/prometheus 公開と
    // http.server.requests / cache.gets / hikaricp.* 等の自動計測点を有効化
    implementation("io.micrometer:micrometer-registry-prometheus")
    // === OpenTelemetry トレーシング（F10.5 Phase 10-β: 分散トレーシング） ===
    // Micrometer Tracing Bridge: Spring Boot の @Observed / TraceContext を OTel に接続
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    // OpenTelemetry OTLP エクスポーター: Jaeger/Tempo 等へ gRPC でスパンを送信
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    implementation("org.springframework.boot:spring-boot-starter-aop")
    implementation("org.springframework.retry:spring-retry")

    // Flyway (MySQL)
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-mysql")

    // MapStruct
    implementation("org.mapstruct:mapstruct:$mapstructVersion")
    annotationProcessor("org.mapstruct:mapstruct-processor:$mapstructVersion")

    // Lombok（MapStruct より先に処理させるため annotationProcessor の順序に注意）
    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok-mapstruct-binding:0.2.0")

    // OpenAPI / Swagger UI
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.17")

    // JSON ログ出力（本番用）
    implementation("net.logstash.logback:logstash-logback-encoder:8.0")

    // JWT
    implementation("io.jsonwebtoken:jjwt-api:0.13.0")
    runtimeOnly("io.jsonwebtoken:jjwt-impl:0.13.0")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.13.0")

    // TOTP (RFC 6238)
    implementation("com.eatthepath:java-otp:0.4.0")

    // WebAuthn4J
    implementation("com.webauthn4j:webauthn4j-core:0.28.4.RELEASE")

    // WebP 画像変換（ImageIO SPI — サムネイル・アップロード画像のWebP出力用）
    implementation("org.sejda.imageio:webp-imageio:0.1.6")

    // Cloudflare R2（S3互換 API）+ AWS SES
    // R2 は S3 SDK でアクセスするため cloudfront 依存は不要
    implementation(platform("software.amazon.awssdk:bom:2.29.45"))
    implementation("software.amazon.awssdk:s3")
    implementation("software.amazon.awssdk:sesv2")

    // === spring-cloud-aws SQS（F09.6 Phase 8a: SES バウンス/苦情通知の SQS リスナー化） ===
    // SES → SNS Topic → SQS Queue → @SqsListener の受信入口。HTTP webhook を廃止し
    // SQS 内部認証（AWS SigV4）に切り替えることで SNS 署名検証コードが不要になる。
    // BOM 3.3.x は Spring Boot 3.5 系・AWS SDK v2（既存 software.amazon.awssdk:bom）と
    // 共存可能（spring-cloud-aws は AWS SDK v2 上に構築されている）。
    // starter-sqs は io.awspring.cloud:sqs（@SqsListener / SqsTemplate）を引き込む。
    implementation(platform("io.awspring.cloud:spring-cloud-aws-dependencies:3.3.0"))
    implementation("io.awspring.cloud:spring-cloud-aws-starter-sqs")

    // User-Agent パース（F12.4 セッション管理）
    implementation("com.github.ua-parser:uap-java:1.6.1")

    // MySQL
    runtimeOnly("com.mysql:mysql-connector-j")

    // H2: openapi-gen プロファイルで MySQL なしの generateOpenApiDocs タスクを実行するためのインメモリDB。
    // 本番の bootJar（productionRuntimeClasspath）には入れない（CMP-261225-2113）。
    // developmentOnly は Spring Boot プラグインの構成で、runtimeClasspath（= sourceSets.main.runtimeClasspath。
    // generateOpenApiDocs のフォークと bootRun が使う）には入るが productionRuntimeClasspath には入らない。
    // この convention には Boot プラグインの型付きアクセサが無いので構成名の文字列で宣言する。
    "developmentOnly"("com.h2database:h2")
    // H2 を使うテスト（@BillingRepositoryJpaTest を付けた DataJpaTest 群・ErrorReportAsyncExecutorAsyncIntegrationTest）用。
    // developmentOnly はテストのクラスパスに入らないので別に宣言する。
    testRuntimeOnly("com.h2database:h2")

    // Test
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:mysql")
    // 試験用のドライバ層の問い合わせ割り込み（support.test.BoundSqlCapture）が Connector/J の QueryInterceptor を
    // 実装するため、コンパイルクラスパスにも乗せる（実行時は runtimeOnly で既に存在する同じ成果物。追加取得なし）。
    testCompileOnly("com.mysql:mysql-connector-j")
    // [test-jvm-heap] 計測用 LauncherSessionListener（TestJvmHeapLoggingLauncherSessionListener）が
    // org.junit.platform.launcher.LauncherSessionListener を実装するため、testRuntimeOnly から
    // testImplementation へ変更しコンパイルクラスパスにも乗せる（実行時の挙動は変わらない。
    // 既に testRuntimeOnly で実行時には存在していたため追加の依存取得は発生しない）。
    testImplementation("org.junit.platform:junit-platform-launcher")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
    // 番人3（CMP-260826-1457）の値の流れ解析は ASM 標準の Analyzer（asm-analysis）に載せる。ArchUnit が shade する ASM は
    // コア部分だけで tree/analysis を含まないため、テストに限って追加する
    testImplementation("org.ow2.asm:asm-analysis:9.8")

    // === F12.1 PDF生成共通基盤 ===
    // Thymeleaf: PDF用HTMLテンプレートエンジン（画面描画には使わない）
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
    // Flying Saucer: HTML/CSS → PDF変換（OpenPDFバックエンド、iText非依存）
    implementation("org.xhtmlrenderer:flying-saucer-pdf-openpdf:9.4.0")
    // OpenPDF: 低レベルPDF操作（オーバーレイ等）
    implementation("com.github.librepdf:openpdf:2.0.3")
    // Apache Batik: SVG→PNG変換（電子印鑑の描画に使用）
    implementation("org.apache.xmlgraphics:batik-transcoder:1.17")
    implementation("org.apache.xmlgraphics:batik-codec:1.17")

    // PDF内容検証用（テストスコープのみ）
    testImplementation("org.apache.pdfbox:pdfbox:3.0.3")

    // === F09.13 Phase 1-γ Excel生成共通基盤（Apache POI） ===
    // SXSSFWorkbook によるストリーミング生成で大量レコード（〜20,000件）に対応
    implementation("org.apache.poi:poi:5.5.1")
    implementation("org.apache.poi:poi-ooxml:5.5.1")

    // === Markdown → HTML 変換 ===
    implementation("com.vladsch.flexmark:flexmark-all:0.64.8")

    // === Stripe Connect 決済 ===
    // ⚠️ 28.x 固定。29.x(basil)以降は invoice.application_fee_amount / transfer_data / charge 等が
    //    新 Invoice Payments 構造へ移行して invoice から消え、P5 継続課金の「invoice.created draft 窓で
    //    application_fee_amount を固定上書きする手数料機構」が黙殺で壊れる（HTTP 200 で無視される）。
    //    PoC 2026-06-05 実証（API バージョン 2025-02-24.acacia で成立・basil 系で黙殺を確認）。
    //    詳細: docs/features/F08.9_membership_billing_paywall/README §11-3 / scripts/poc/README_f089_p5_poc.md §0。
    //    更新時は P5 invoice 上書き機構の再設計（新 Invoice Payments 構造への移行）が必須。
    implementation("com.stripe:stripe-java:28.2.0")

    // === HTTP クライアント（Claude API 等の外部 API 呼び出し） ===
    implementation("org.springframework.boot:spring-boot-starter-webflux")

    // === RSS/Atom フィード生成（ROME） ===
    implementation("com.rometools:rome:2.1.0")

    // ShedLock
    implementation("net.javacrumbs.shedlock:shedlock-spring:6.2.0")
    implementation("net.javacrumbs.shedlock:shedlock-provider-jdbc-template:6.2.0")

    // === QRコード生成（ZXing） ===
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.zxing:javase:3.5.3")

    // === Bucket4j レート制限（F12.5 エラーレポート） ===
    implementation("com.bucket4j:bucket4j-core:8.10.1")

    // === Caffeine キャッシュ（F11.1 SyncRateLimitFilter の TTL 付きバケット保持） ===
    // ConcurrentHashMap は Eviction がなく長期稼働で OOM を招くため、
    // expireAfterAccess + maximumSize で自動淘汰されるキャッシュに差し替える。
    implementation("com.github.ben-manes.caffeine:caffeine:3.1.8")

    // === HTML サニタイズ（F02.5 publish-daily extra_comment 用。将来 F04.1 統合検討） ===
    implementation("org.jsoup:jsoup:1.22.2")

    // === F04.3 PWA Push: VAPID署名 + Web Push HTTP送信 ===
    // web-push-java: VAPID鍵ペア署名・暗号化ペイロード送信の実装ライブラリ
    // bcprov: BouncyCastle暗号プロバイダー（web-push-javaが内部で使用するEC鍵操作の依存）
    implementation("nl.martijndwars:web-push:5.1.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    // === F08.8 Phase 2: Resilience4j Bulkhead（シミュレーション計算の同時実行制限） ===
    implementation("io.github.resilience4j:resilience4j-spring-boot3:2.2.0")
    implementation("io.github.resilience4j:resilience4j-bulkhead:2.2.0")
}

tasks.withType<Test> {
    // 通常スイートは従来どおり JST 固定。CMP-023 の非JST CIだけが
    // -Ptest.timezone=America/Los_Angeles で明示的に上書きする。
    // System.getProperty("user.timezone") では Gradle JVM 側の値を拾ってしまうため、
    // Test ワーカーへ渡す値は Gradle property を唯一の入口にする。
    val testTimezone = providers.gradleProperty("test.timezone").orElse("Asia/Tokyo").get()
    // =====================================================================
    // @Tag("perf") 運用（β4 fan-out 実測 IT の分離）
    // ---------------------------------------------------------------------
    // 重量級の実測 IT（合成1万人 fan-out・出欠1万・投稿1万）は CI smoke に載せると
    // 壁時計を大きく食うため、JUnit タグ "perf" を付けて通常の `test` からは除外する。
    // 専用タスク `perfTest`（下で register）だけが includeTags("perf") で実行する。
    // タグ filter はタスク名で分岐して 1 箇所に閉じ、useJUnitPlatform の呼び出し順に
    // 依存しない決定論的な構成にする。
    // =====================================================================
    val isPerfTask = name == "perfTest"
    // =====================================================================
    // @Tag("archunit") / @ArchTag("archunit") 運用（CMP-261002-1606・ArchUnit の別 JVM 化）
    // ---------------------------------------------------------------------
    // ArchUnit の本番取り込み（ProductionClasses ホルダと @AnalyzeClasses の ClassCache）は
    // 1 JVM あたり約 1.1GB を占める（MAT 実測）。Spring テストコンテキストを積む IT と同じ
    // ワーカー JVM で走ると -Xmx4g を超えて shard 5 が OOM した。ArchUnit は Spring を要しないため、
    // 通常の `test` からはタグ "archunit" を除外し、専用タスク `archTest`（下で register）だけが
    // 1 JVM でまとめて走らせる。付け忘れ・Spring との混在は番人 ArchUnitTestTagGuardTest が検出する。
    // =====================================================================
    val isArchTask = name == "archTest"
    // =====================================================================
    // @Tag("er-diagram") 運用（CMP-261103-1940・ER 図の自動生成と照合）
    // ---------------------------------------------------------------------
    // Flyway 全適用済み MySQL（Testcontainers）の information_schema から docs/architecture/er/ を
    // 生成・照合するテストは Docker を要し重いため、通常の `test` と `archTest` からはタグ
    // "er-diagram" を除外し、専用タスク generateErDiagrams（書き出し）/ checkErDiagrams（照合）
    // だけが実行する。純ロジックの単体テストはタグを付けず通常の `test` で走る。
    // =====================================================================
    val isErDiagramTask = name == "generateErDiagrams" || name == "checkErDiagrams"
    // =====================================================================
    // @Tag("authz-patrol") 運用（戦役 CMP-261216-0851・認可の機械巡回試験）
    // ---------------------------------------------------------------------
    // 先行リリース範囲内の全 API を複数の主体で叩く巡回試験（Docker の MySQL を使う IT 4 shard ＋ 非 Docker の番人）は、
    // 現状の違反を数え上げるのが目的で壁時計も食うため、通常の `test` と `archTest` からはタグ "authz-patrol" を除外し、
    // 専用タスク `authzPatrolTest`（下で register）だけが実行する（当面は夜間実行の想定。PR 必須ジョブには載せない）。
    // =====================================================================
    val isAuthzPatrolTask = name == "authzPatrolTest"
    // main 側（CMP-261002-1606 以前からの既存機構）: archUnitTest は各 runner で
    // 全 ArchUnit エンジンの番人（@AnalyzeClasses による走査）を Spring テストとは別の JVM で
    // まとめて実行する（includeEngines("archunit") により junit-jupiter 側のテストは含めない）。
    // archTest（タグ方式・CMP-261002-1606 新規）とは別経路として両方維持する。
    val isArchUnitTask = name == "archUnitTest"
    val isFreezeIntegrityTask = name == "archUnitFreezeStoreIntegrityTest"
    useJUnitPlatform {
        // engine 分離（main 既存機構）: archUnitTest だけが ArchUnit 専用 JUnit エンジンを使う。
        // それ以外（test/perfTest/archTest）は従来どおり junit-jupiter エンジンのみで、
        // archunit エンジンの @AnalyzeClasses を二重に走らせない。
        if (isArchUnitTask) {
            includeEngines("archunit")
        } else {
            excludeEngines("archunit")
        }
        // タグ分離（CMP-261002-1606 新規）: archTest はタグ "archunit" 付き junit-jupiter テストだけを走らせる。
        // archUnitTest（main 既存機構）は @AnalyzeClasses に @ArchTag("archunit") も付いているため、
        // タグ "archunit" を除外すると 0 件実行になってしまう。perf のみ除外し archunit は除外しない。
        when {
            isPerfTask -> includeTags("perf")
            isArchTask -> {
                includeTags("archunit")
                excludeTags("perf", "er-diagram", "authz-patrol")
            }
            isArchUnitTask -> excludeTags("perf")
            isErDiagramTask -> includeTags("er-diagram")
            isAuthzPatrolTask -> includeTags("authz-patrol")
            else -> excludeTags("perf", "archunit", "er-diagram", "authz-patrol")
        }
    }
    // テスト数が 180+ の SpringBootTest を含み、累積でヒープが膨らむ。
    // 2g → 3g（OOM 対策） → 4g（F09.13 Phase 1-γ: Apache POI 5.2.5 導入による Jackson Mixin OOM 対策）。
    // POI は内部で大量の XSD スキーマをロードしてヒープ・メタスペースを圧迫する。
    // ubuntu-latest は 7GB RAM。G1GC と SoftRef 積極解放で長時間テストのヒープ枯渇を防ぐ。
    // archTest: ArchUnit の本番取り込み 2 系統（ClassCache 約 0.58GB + ProductionClasses 約 0.49GB）を
    // 1 JVM で共有し、取り込み時の一時オブジェクトと各テストの依存グラフ分の余裕を足して 3g とする。
    maxHeapSize = if (isArchTask) "3g" else "4g"
    // N テストごとに JVM を fork し直し、累積メモリ（特に MySQL Connector の AbandonedConnectionCleanup が
    // WeakReference 監視している放置 Connection オブジェクトの累積）をリセットする。
    //
    // 【100 → 500 に緩和した理由（CMP-045・CI shard の 60 分打ち切り根治）】
    // 既定値 100 は「CI 全テスト OOM 根治」（2026-05-07）で導入されたが、同じコミットで入れた
    // -Dcom.mysql.cj.disableAbandonedConnectionCleanup=true が OOM の真因（cleanup スレッドの
    // WeakReference 累積）を潰しており、forkEvery はコミットメッセージ自身が「万一漏れがあった
    // 場合の補助的な堤」と書いているとおり二重の保険だった。その保険の代償が桁違いに大きい:
    //
    //   - AbstractMySqlIntegrationTest（継承 348 クラス）の singleton コンテナは
    //     「JVM 内でしか singleton ではない」。JVM を捨てるたび static 初期化が再走し、
    //     withReuse(false) の MySQL コンテナが再起動、Spring TestContext キャッシュも全消滅する。
    //   - 対照実験（同一テスト・テスト実正味 23.3 秒で不変）: fork.every=0 → 390 秒 /
    //     fork.every=50 → 1285 秒。1 fork あたり +447 秒（保守見積でも +357 秒）。
    //   - 本番 shard4 は :test 41.96 分に対しテスト実正味 7.4 分。約 14 回の fork が
    //     34.6 分を食い潰しており、これが 60 分 timeout 打ち切りの支配項だった。
    //
    // 【なぜ 0 ではなく 500 か（ローカル実測 2026-08-15）】
    // Testcontainers を使う IT 184 クラス（2517 テスト・CI 1 shard 相当）を fork.every=0 /
    // maxParallelForks=2 で完走させたところ OOM もヒープダンプも発生しなかったが、
    // 各ワーカー JVM のヒープは 4g 上限に対し 3.9g 使用まで張り付いた（G1 が辛うじて維持）。
    // ubuntu-latest は 7GB RAM で 4g × 2 fork が同時に上限へ達すると OS 側で詰む。
    // よって「fork しない」ではなく「1 JVM あたりのテスト数を 5 倍に緩める」を採る。
    // 500 なら 1 shard あたりの fork 回数が約 14 → 約 3 に減り固定コストの大半を落としつつ、
    // 実測で安全域だった水準の半分以下でヒープを定期リセットできる。
    // ※ この値を 100 に戻すと CI shard は再び 60 分打ち切りに戻る。変更時は必ず再実測すること。
    //
    // 【500 → 180 に是正（すべて CI 実走の実測にもとづく・2026-08-26）】
    //
    // 最重要: forkEvery は【1 ワーカーが処理したテストクラス数】で数える。
    // maxParallelForks=2 なら 1 ワーカーの担当は shard 全体（350〜384 クラス）の約半分であり、
    // 【shard 全体のクラス数と forkEvery を直接比べてはならない】。
    // この一点を見落として値を二度外した（190 / 200）。以後は必ず計測器の実数で確かめること。
    //
    // 本ファイルの計測器が CI ログへ出す "[test-jvm] 起動したテスト JVM 数" の実測値:
    //
    //   forkEvery | 起動した JVM 数 (shard0..5) | shard 壁時計 平均 / 最長
    //   ----------+-----------------------------+--------------------------
    //   500(旧)   | 4  4  4  4  4  4            | 41.9 分 / 46.8 分
    //   90        | 14 16 14 14 16 14           | 56.0 分 / 59.2 分  ← 60分打切りに余裕なし
    //   180(採用) | 8  8  8  8  8  8            | 49.4 分 / 51.5 分  ← 採用（基準の2倍）
    //
    // 90 は JVM 数こそ増えるが最長 59.2 分で【打ち切り 60 分にほぼ接している】ため採れない。
    // 上記2点から「JVM 1 個増あたり約 1.28 分」を得て、基準値 4 の約2倍を狙える 180 を採る。
    // 目的は「ヒープを実際にリセットさせること」であって fork 回数の最大化ではない。
    //
    // ※ 値を変えたら【必ず CI ログの "[test-jvm]" と shard 壁時計の両方】を見ること。
    //   クラス数だけを見て緩めると、また実際の JVM 数が増えないまま「直したつもり」になる。
    //
    // ローカル（WSL2 Docker）環境では -Pfork.every=0 で無効化し、1コンテナ共有で高速化できる。
    // perfTask は単一クラスの重量級 IT ゆえ forkEvery=0（1 JVM 共有）で無駄な再 fork を避ける。
    // archTest は取り込み結果を JVM 内で共有することが目的のため forkEvery=0・並列 fork なし（1 JVM）。
    // fork し直すと取り込みが JVM の数だけ繰り返され、並列 fork すると取り込みの複製がワーカー数だけ増える。
    // ArchUnit engine も全 compiled class を選別する。通常の180 class毎の再起動では
    // 毎runnerで多数JVMを作るため、全ルールの取り込みを1 JVMにまとめる。
    setForkEvery(if (isPerfTask || isArchTask || isArchUnitTask || isErDiagramTask || isAuthzPatrolTask) 0L else ((project.findProperty("fork.every") as String?)?.toLong() ?: 180L))
    // ローカル（WSL2 Docker）環境では Testcontainers の並列コンテナ起動が WSL2 ポートミラーリングの
    // タイミング問題を引き起こすため、-Pmax.parallel.forks=1 で上書きできるようにする。
    // CI 環境ではデフォルト 2 のまま動作する。
    // perfTask は単一クラスのため並列 fork しない（Testcontainer/測定の相互干渉を避ける）。
    // archUnitTest（main 既存機構・archunit エンジン分離）も main と同様に並列 fork 1 を維持する。
    maxParallelForks =
        if (isPerfTask || isArchTask || isArchUnitTask || isErDiagramTask || isAuthzPatrolTask) 1 else (
            (project.findProperty("max.parallel.forks") as String?)?.toInt() ?: 2
            )
    // GC を明示し OOM 時にヒープダンプを残す（CI で再発時の調査用）
    //
    // -Dcom.mysql.cj.disableAbandonedConnectionCleanup=true:
    //   MySQL Connector/J の AbandonedConnectionCleanupThread を無効化する。
    //   このスレッドは「close() を呼ばずに参照を捨てた Connection」を WeakReference で監視し
    //   GC 後に物理 close するためのものだが、HikariCP は必ず Connection.close() を保証するため
    //   本来クリーンアップ対象は発生しない。にもかかわらず Connection 取得のたびに WeakReference
    //   が内部 Set に積まれ続け、GC 跡地が AbandonedConnectionCleanupThread の「mysql-cj-abandoned-
    //   connection-cleanup」スレッド由来の OutOfMemoryError を引き起こす（実際に CI で 27 分の沈黙
    //   後に発生）。本フラグで cleanup スレッド自体の起動を抑止し、Hikari に Connection ライフサイクル
    //   を完全に委譲する。これは MySQL Connector/J 公式の HikariCP 連携推奨設定。
    //
    // -Duser.timezone=<test.timezone>:
    //   通常はテスト JVM のデフォルトタイムゾーンを Asia/Tokyo に明示固定する。
    //   forkEvery(100L) でフレッシュ JVM が起動するたび、CI ランナー (UTC) のデフォルト TZ が
    //   採用され、JDBC URL の serverTimezone=Asia/Tokyo と不整合となり、LocalDate が 1 日ずれる
    //   問題が発生していた（ShiftBudgetAllocationRepositoryTest で expected 2026-06-01 / but was
    //   2026-05-31）。JVM 側で TZ を JST に固定することで JDBC との一貫性を保証し、テスト結果が
    //   実行時刻・実行環境（ローカル/CI）に依存しないようにする。
    // 【テスト JVM 数の計測器（実測 2026-08-26）】
    // forkEvery が実際に発火したかを「計算」で二度続けて外したため、回数そのものを数える。
    //
    // Gradle はワーカー JVM ごとに "Gradle Test Executor N" という名前のスイートを1つ作る。
    // その名前を beforeSuite で集めれば、【実際に起動したテスト JVM の個数】がそのまま得られる
    // （テスト側に依存も追加コードも要らない。junit-platform-launcher は test の
    //  コンパイルクラスパスに無いため、JUnit のリスナー実装では計測できなかった）。
    //
    // 出力は root スイートの afterSuite で行うので、テストが失敗した回でも必ず出る
    // （OOM で落ちた回こそ、この数字が要る）。CI ログを "[test-jvm]" で grep せよ。
    // beforeSuite は複数ワーカーのイベントを受けるため、スレッド安全な集合を使う。
    val testJvmNames: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val executedTestCount = AtomicLong(-1L)
    val testTaskName = name
    addTestListener(object : org.gradle.api.tasks.testing.TestListener {
        override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {
            if (suite.name.startsWith("Gradle Test Executor")) {
                testJvmNames.add(suite.name)
            }
        }
        override fun afterSuite(
            suite: org.gradle.api.tasks.testing.TestDescriptor,
            result: org.gradle.api.tasks.testing.TestResult
        ) {
            if (suite.parent == null) {
                logger.lifecycle("[test-jvm] タスク = $testTaskName")
                logger.lifecycle(
                    "[test-jvm] 起動したテスト JVM 数 = ${testJvmNames.size}" +
                        "（forkEvery=${forkEvery} / maxParallelForks=${maxParallelForks}）" +
                        " ※ forkEvery はワーカー単位で数える"
                )
                logger.lifecycle("[test-jvm] 内訳: " + testJvmNames.joinToString(", "))
                // [test-count] タスクごとの実行テスト数。archTest が「走ったこと」をログで示し、
                // 0 件なら下の doLast で失敗させる（走らない番人は最悪。CMP-261002-1606）。
                executedTestCount.set(result.testCount)
                logger.lifecycle(
                    "[test-count] ${testTaskName}: 実行 ${result.testCount} 件" +
                        "（成功 ${result.successfulTestCount} / 失敗 ${result.failedTestCount} / skip ${result.skippedTestCount}）"
                )
            }
        }
        override fun beforeTest(testDescriptor: org.gradle.api.tasks.testing.TestDescriptor) {}
        override fun afterTest(
            testDescriptor: org.gradle.api.tasks.testing.TestDescriptor,
            result: org.gradle.api.tasks.testing.TestResult
        ) {}
    })

    // 【テスト JVM の実効最大ヒープの転送（CMP-261002-1606）】
    // TestJvmHeapLoggingLauncherSessionListener（src/test/.../common/testing）がワーカー JVM 内で
    // "[test-jvm-heap] pid=... maxMemory=...MB" を標準出力に出す。しかし下の testLogging は
    // showStandardStreams=false のため、Gradle が捕捉した標準出力は CI ログに出ない。
    // 全出力を出すとログが溢れるので、この接頭辞の行だけを lifecycle へ転送する。
    // （ランチャーセッション開始時の出力はテストクラスに属さないが、Gradle はワーカーの
    //   "Gradle Test Executor N" スイートに帰属させて本リスナーへ渡すことを実測で確認済み）
    // CI ログを "[test-jvm-heap]" で grep せよ。
    addTestOutputListener(object : org.gradle.api.tasks.testing.TestOutputListener {
        override fun onOutput(
            testDescriptor: org.gradle.api.tasks.testing.TestDescriptor,
            outputEvent: org.gradle.api.tasks.testing.TestOutputEvent
        ) {
            outputEvent.message.lineSequence()
                .filter { it.startsWith("[test-jvm-heap]") }
                .forEach { logger.lifecycle(it) }
        }
    })

    // 【ヒープダンプはワーカーごとに分ける（実測 2026-08-26）】
    // 以前は -XX:HeapDumpPath=build/heap-dump.hprof という【固定ファイル名】だったため、
    // maxParallelForks=2 の 2 ワーカーが OOM 時に同一ファイルへ同時に書き込み、
    // 出来上がったダンプが 6.97GB になった。-Xmx4g のワーカー 1 個から 4g を超える
    // ダンプが出ることは原理的にあり得ず、この数字は【解析者を誤らせる嘘の値】である
    // （実際 shard5 の OOM 調査で「1 プロセスが 7GB 使った」という誤読を招き、
    //  真因（fork が 0 回でコンテキストが蓄積していたこと）の特定を遅らせた）。
    // ディレクトリを指定すると JVM が java_pid<PID>.hprof を各自作るため衝突しない。
    val heapDumpDir = project.layout.buildDirectory.dir("heap-dumps").get().asFile
    doFirst { heapDumpDir.mkdirs() }
    jvmArgs(
        "-XX:+UseG1GC",
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=${heapDumpDir.absolutePath}",
        "-Dcom.mysql.cj.disableAbandonedConnectionCleanup=true",
        "-Duser.timezone=$testTimezone",
        // 非JST契約テストが「指定した値が実際のワーカーへ届いた」ことを検証するための期待値。
        "-Dmannschaft.test.expected-jvm-timezone=$testTimezone"
    )
    // 【Spring テストコンテキストキャッシュの上限（MAT 実測・CMP-261002-1606 run 37196327170）】
    // shard 0 の OOM 時、ヒープの 59%（2.48GB）を Spring テストコンテキスト 17 個
    // （平均約146MB・最大177MB）が占めていた。spring.test.context.cache.maxSize は
    // 未設定で既定 32。テスト構成の種類が多く、1 JVM に十数個が溜まると -Xmx4g を超える。
    // 10 × 最大177MB ≒ 1.8GB なら 4g に余裕があり、それを超える分は LRU で close される
    // （根治は独自 @MockitoBean 等を共通構成へ寄せてコンテキスト種類自体を減らすこと。
    //  CMP-261004-2047 で追跡。本設定はあくまで応急の上限）。
    // -Pspring.test.context.cache.maxSize=N で上書き可能（archTest は Spring を使わないため無害）。
    val contextCacheMaxSizeOverride = project.findProperty("spring.test.context.cache.maxSize") as String?
    systemProperty(
        "spring.test.context.cache.maxSize",
        contextCacheMaxSizeOverride ?: "10"
    )
    // CMP-261111-0508: コンテキスト構成ごとの並べ替え（ContextGroupClassOrderer）と起動計測（[ci-ctx]）は :test だけに効かせる。
    // archTest / archUnitTest / archUnitFreezeStoreIntegrityTest ほかには何も渡さない（決定は ContextOrdererSettings に集約）。
    // -PcontextOrderer=false で Orderer だけ外せる（計測ログは常に有効）。
    val contextOrdererOption = providers.gradleProperty(ContextOrdererSettings.GRADLE_PROPERTY).orNull
    ContextOrdererSettings.systemProperties(name, contextOrdererOption).forEach { (key, value) -> systemProperty(key, value) }
    // SpringTestContextCacheMaxSizeGuardTest が「既定値 10 が本当に効いているか」と
    // 「-P で明示的に上書きされたか」を区別するためのフラグ。
    // これが無いと、ガードは期待値も実測値も同じ system property から読むため、
    // 既定値が誤って 32 に戻っても常に一致して green になる（偽 green）。
    systemProperty(
        "mannschaft.test.contextCacheMaxSize.overridden",
        (contextCacheMaxSizeOverride != null).toString()
    )

    // （旧: D-4 CrossDomainForeignKeyArchTest の baseline 再凍結スイッチ archunit.fk.refreeze を
    //  ここで伝播していたが、クロスドメイン FK 全廃 [158→0 件] 達成に伴い番人を baseline 方式から
    //  「1 件でも検出したら fail」する恒久 ArchRule へ格上げしたため不要になり撤去した。）

    // =====================================================================
    // -PexcludeMigrationTests の値を先に読む（下記シャード割当ロジックが、
    // 「実際にこの実行で走るクラス集合」に対して貪欲法を適用するために必要）。
    // 意味・背景は下の「Flyway マイグレーション再生テストの条件付き除外」節を参照。
    // =====================================================================
    val excludeMigrationTests =
        (project.findProperty("excludeMigrationTests") as String?)?.toBoolean() ?: false

    // =====================================================================
    // CI テストシャーディング（backend CI 高速化② → 実行時間ベースの重み付け振り分けへ改良）
    // ---------------------------------------------------------------------
    // -Pshard.total=N -Pshard.index=i（0 始まり）を受け取り、テストクラスを N 分割する。
    //
    // 【振り分けアルゴリズム（CMP-261111-0508 で更新）】
    //   実行対象のトップレベルクラス集合（コンパイル済み .class から抽象・ヘルパー・専用タスク用タグ付きを除いたもの）
    //   を、貪欲法（bin packing の Longest Processing Time first）で決定論的に割り付ける。
    //   重みは backend/src/test/resources/shard-weights.properties（クラス単位の実測秒数、
    //   backend/scripts/regen-shard-weights.sh で生成）の値。重み表に無いクラス（新規テスト等）は
    //   ハッシュではなく「重み表の中央値」を既定重みとして同じ貪欲法に参加させる
    //   （重み表が空・全 0 なら固定 1.0 秒）。同重みは FQCN 昇順、合計が同じ shard は index の小さい方を選ぶため、
    //   クラスの列挙順に依存しない。重み表ファイルが無い場合も全クラスが既定重みで割り付く。
    //
    //   「1 クラス＝ちょうど 1 shard」: 集合の全クラスが assignShards の戻り値で 0..N-1 のどれか 1 つに入る。
    //   集合に入らないクラス（抽象・ヘルパー・タグで別タスクが実行するもの・走査の取りこぼし）も、
    //   従来の FQCN ハッシュでちょうど 1 つの shard に入れる（全 shard で重複実行されない）。
    //   通常の `test` の集合には @AnalyzeClasses だけのクラスを入れない（archUnitTest が実行する）。
    //
    //   偏りと重み表の鮮度は verifyShardCoverage が ShardBalanceGuard で検査する（未掲載数・予測 max/avg 比）。
    //
    // 【除外プロファイルごとの構成時計算（重要）】
    //   excludeMigrationTests=true の実行では、下の「Flyway マイグレーション再生テストの
    //   条件付き除外」フィルタにより migration+Flyway クラス（全体の実行時間の約8割）が
    //   別途まるごと除外される。もし貪欲法を「migration 込みの全クラス」に対して行うと、
    //   それらが消費する重み予算のせいで残りのクラスの均等化が崩れる
    //   （実測: migration込みで最適化した重み表を使うと、通常 PR＝migration除外時の
    //   6shard 実行時間が最大/最小比 2.19 倍まで悪化した。通常 PR がほとんどの経路である
    //   ため看過できない回帰）。そのため貪欲法は「この実行で実際に走るクラス集合」
    //   （excludeMigrationTests=true なら migration+Flyway を除いた残り）に対してのみ行う。
    //
    // - プロパティ未指定時は何も除外しない＝全テスト実行（現状動作を完全維持）。
    // - GitHub Actions の matrix で各 shard を別ランナーへ割り当て、壁時計を縮める。
    // - クラス名ベースのため、同一クラス内の @Test／@Nested は必ず同じ shard に
    //   入る（Testcontainers の Spring コンテキスト共有・@DirtiesContext の整合を壊さない）。
    // - ハッシュは String.hashCode()（JDK 間で仕様安定）を Int.MIN_VALUE 対策で
    //   Long 化し正規化する決定論的関数。実行環境・実行順に依存しない。
    //
    // exclude { FileTreeElement } には ShardAssignment.shouldExcludeForAssignedShard() の戻り値を
    // そのまま渡す（パス正規化・bucket 判定・否定を丸ごと関数内に閉じ込め、外側で
    // 追加の判定・反転を書かない。verifyShardCoverage も同じ関数を直接呼ぶ）。
    //
    // 【重み表の再生成】テストクラスが大幅に増減した時に
    //   backend/scripts/regen-shard-weights.sh を実行（詳細は同スクリプト参照）。
    // =====================================================================
    val shardTotal = (project.findProperty("shard.total") as String?)?.toIntOrNull()
    val shardIndex = (project.findProperty("shard.index") as String?)?.toIntOrNull()
    if (isArchTask && shardTotal != null) {
        // archTest は shard 分割しない（ArchUnit の取り込みは 1 回で全クラス分を賄うため、分割すると
        // 取り込みが shard 数だけ繰り返されるだけで速くならない）。CI では専用ジョブで 1 回だけ走らせる。
        logger.lifecycle("[archTest] -Pshard.* は archTest には適用しない（全 ArchUnit テストを 1 JVM で実行する）")
    }
    if (!isArchTask && !isArchUnitTask && !isErDiagramTask && !isAuthzPatrolTask && !isFreezeIntegrityTask && shardTotal != null && shardIndex != null && shardTotal > 1) {
        require(shardIndex in 0 until shardTotal) {
            "shard.index ($shardIndex) は 0..${shardTotal - 1} の範囲でなければならない（shard.total=$shardTotal）"
        }

        // 重み表の読み込み・割り付け・判定は ShardAssignment（build-logic）に一本化されており、
        // verifyShardCoverage タスクも同じ関数・同じ実行集合の作り方を使う（二重実装の禁止）。
        val weightsFile = file("src/test/resources/shard-weights.properties")
        val weights = ShardAssignment.loadWeights(weightsFile)
        // Spring テストコンテキスト構成の対応表（CMP-261108-1103）。同じ構成のクラスを同じ shard へ寄せる。
        // 表が無ければ従来どおりクラス単位の LPT になる。
        val contextGroupsFile = file("src/test/resources/shard-context-groups.properties")
        val contextGroups = ShardAssignment.loadContextGroups(contextGroupsFile)
        // 走査は相対パスの基準となる元ディレクトリから行い、通常の test でのみ配布順を調整する。
        val roots = if (name == "test") testClassesDirs else null
        if (roots != null) {
            testClassesDirs = ShardAssignment.orderForForks(roots, contextGroups, forkEvery)
        }
        // 実行対象のトップレベルクラス集合は、コンパイル済みクラスから「クラス走査の直前（実行時）」に
        // 1 回だけ作る（構成時にはまだコンパイルされていない）。重み表に無いクラスもハッシュではなく
        // 既定重み（重み表の中央値）付きで貪欲法に参加させる。
        val assignment by lazy {
            val compiled = CompiledTestClassScanner.scan((roots ?: testClassesDirs).files)
            val runnable = ShardAssignment.runnableTopLevelClasses(compiled, excludeMigrationTests, isArchUnitTask)
            val result = ShardAssignment.assignShards(runnable, weights, shardTotal, contextGroups)
            val defaultWeight = ShardAssignment.defaultWeight(weights)
            val shardTotals = ShardAssignment.predictedShardSeconds(result, weights, shardTotal, contextGroups)
            logger.lifecycle(
                "[shard] 重み表 ${weightsFile.name}（${weights.size} 件・既定重み %.3f 秒）で".format(defaultWeight) +
                    " ${result.size} クラス（うち未掲載 ${ShardBalanceGuard.unlistedCount(runnable, weights)}）を貪欲法で割り付けた" +
                    "（構成対応 ${if (contextGroups.isEmpty()) "なし" else "${contextGroups.classKey.size} クラス・${contextGroups.keyCost.size} 構成"}）" +
                    "（excludeMigrationTests=$excludeMigrationTests）。" +
                    "shard 別予測合計(秒): " + shardTotals.mapIndexed { i, t -> "$i=${"%.1f".format(t)}" }.joinToString(", ")
            )
            result
        }

        logger.lifecycle("[shard] テストを $shardTotal 分割し index=$shardIndex のみ実行する")
        exclude { element ->
            ShardAssignment.shouldExcludeForAssignedShard(element.path, element.isDirectory, shardIndex, shardTotal, assignment)
        }
    }

    // =====================================================================
    // Flyway マイグレーション再生テストの条件付き除外（backend CI 高速化③）
    // ---------------------------------------------------------------------
    // -PexcludeMigrationTests=true を受け取ると、Flyway マイグレーション再生テスト
    // （V1 → 最新までの 150 本超を毎回リプレイして 1 件 assert するクラス群）を除外する。
    //
    // 【なぜ必要か】実測（PR #2380）で、これらが各 shard の計測テスト時間の
    //   72〜88% を占めていた。1 クラス＝テスト 1 件で 60〜113 秒かかる。
    //   一方これらが検証するのは「マイグレーション SQL 自体の正しさ」であり、
    //   db/migration/** が変わらない PR では結果が変わり得ない。
    //
    // 【抑制ではなく条件付き実行】db/migration/** を触る PR では CI 側が本プロパティ
    //   を渡さない＝従来どおり全件実行する。加えて backend-nightly-full.yml が
    //   毎晩フル実行し、除外分がどの PR でも走らないまま腐ることを防ぐ。
    //   （免罪符化の防止。memory: feedback_baseline_suppression_is_debt）
    //
    // 【セレクタ】「.migration. パッケージ配下」かつ「単純クラス名に Flyway を含む」
    //   の AND を取る（ShardAssignment.isMigrationReplayClass に集約）。防御的に AND
    //   とする理由:
    //   - パッケージのみだと MigrationPrimaryKeyConventionTest（規約 guard・コンテナ不要）
    //     や StoragePathMigrationBatchServiceTest（Mockito 単体テスト）まで巻き込む。
    //   - クラス名 Flyway のみだと FlywayTimestampNamingGuardTest（採番 guard・高速）や
    //     SharedFileLinkFlywayColumnIT / ProxyInputConsentS3KeyFlywaySchemaTest
    //     （こちらは @SpringBootTest を使う＝性質が異なる）まで巻き込む。
    //   AND により対象は約70クラス。大半が MySQLContainer を自前起動し、
    //   @SpringBootTest を使わない純 Flyway + 生 JDBC のテストであることを確認済み。
    //
    // exclude { FileTreeElement } には ShardAssignment.shouldExcludeMigrationReplay() の
    // 戻り値をそのまま渡す（上のシャードフィルタと同じ理由で、パス正規化・判定を
    // 関数内に閉じ込める。verifyShardCoverage も同じ関数を直接呼ぶ）。
    // =====================================================================
    if (excludeMigrationTests) {
        logger.lifecycle(
            "[migration] Flyway マイグレーション再生テストを除外する" +
                "（db/migration/** 無変更のため。フル実行は backend-nightly-full.yml が担保）"
        )
        exclude { element ->
            ShardAssignment.shouldExcludeMigrationReplay(element.path, element.isDirectory)
        }
    }

    if (isArchTask) {
        // ArchUnit はコードを実行しないためカバレッジを取らない。jacocoTestReport は `test` の実行データを
        // 前提にしており、archTest から finalizedBy すると archTest 単独実行で `test` 全体を巻き込むおそれがある。
        extensions.configure<org.gradle.testing.jacoco.plugins.JacocoTaskExtension> { isEnabled = false }
        doLast {
            if (executedTestCount.get() <= 0L) {
                throw GradleException(
                    "[archTest] ArchUnit テストが 1 件も実行されなかった（タグ \"archunit\" の付与・" +
                        "useJUnitPlatform のタグ設定を確認せよ。走らない番人は最悪。CMP-261002-1606）"
                )
            }
        }
    } else if (isErDiagramTask) {
        // ER 図の生成・照合はコードカバレッジを取らない（jacoco 終端集計に巻き込まない）。
        extensions.configure<org.gradle.testing.jacoco.plugins.JacocoTaskExtension> { isEnabled = false }
    } else if (!isArchUnitTask && !isFreezeIntegrityTask) {
        // 先行する ArchUnit 実行（archUnitTest/archUnitFreezeStoreIntegrityTest）では確定せず、
        // 既存の test/perfTest 等の終端集計を維持する。
        finalizedBy(tasks.jacocoTestReport)
    }
    testLogging {
        // 失敗時に完全スタックトレースを出力する。CI ログのみで NPE 起源を追跡できるようにする。
        showStandardStreams = false
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
        showExceptions = true
        showCauses = true
    }
}

// 全 ArchUnit engine の番人を新しい JVM で実行する。クラス名で選別しない。
// withType<Test> の heap・タグ・profile 設定を継承する。shard 分割はせず各 runner で全件実解析する。
// 通常 test の必須依存なので、番人の失敗は既存の CI ゲートを失敗させる。
val archUnitTest = tasks.register<Test>("archUnitTest") {
    group = "verification"
    description = "全 ArchUnit 番人を Spring テストから分離した JVM で実行する"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    inputs.files(fileTree("src/test/resources/archunit_store"))
    // 解析による縮小はキャッシュ復元で再現できない。毎runnerで実解析する。
    outputs.upToDateWhen { false }
    doFirst {
        // 宣言値ではなく、この実行で解決された jar の版を CI の対照証跡に残す。
        val archUnitJars = classpath.files.filter { it.name.startsWith("archunit-") }
            .map { it.name }.sorted()
        logger.lifecycle("[archunit-runtime] " + archUnitJars.joinToString(", "))
    }
}
val freezeIntegrityClass = ShardAssignment.FREEZE_INTEGRITY_CLASS
val archUnitFreezeStoreIntegrityTest = tasks.register<Test>("archUnitFreezeStoreIntegrityTest") {
    group = "verification"
    description = "各runnerのArchUnit解析後に全8凍結ストアの対応と行数を検証する"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeEngines("junit-jupiter") }
    filter {
        includeTestsMatching(freezeIntegrityClass)
        isFailOnNoMatchingTests = true
    }
    maxHeapSize = "128m"
    forkEvery = 0
    maxParallelForks = 1
    inputs.files(fileTree("src/test/resources/archunit_store"))
    outputs.upToDateWhen { false }
    mustRunAfter(archUnitTest)
    // onlyIfで必須classを検査する。欠損をfalse(SKIP)に置き換えない。
    onlyIf("凍結番人classが存在する") {
        val requiredClass = freezeIntegrityClass.replace('.', '/') + ".class"
        check(testClassesDirs.files.any { it.resolve(requiredClass).isFile }) {
            "凍結番人class欠損: $requiredClass（NO-SOURCEを合格にしない）"
        }
        true
    }
    doFirst {
        // CLI --testsはこの必須番人だけ解除。通常test/archの指定は変えない。
        setTestNameIncludePatterns(emptyList())
    }
}
archUnitTest.configure { finalizedBy(archUnitFreezeStoreIntegrityTest) }
tasks.named<Test>("test") {
    dependsOn(archUnitTest, archUnitFreezeStoreIntegrityTest)
    exclude("com/mannschaft/app/common/architecture/ArchUnitFreezeStoreIntegrityTest*.class")
}

// =============================================================================
// perfTest: @Tag("perf") の重量級実測 IT だけを実行する専用タスク
// -----------------------------------------------------------------------------
// 使い方:
//   cd backend
//   ./gradlew perfTest -Pmax.parallel.forks=1
// 通常の `test`（CI smoke）は withType<Test> の excludeTags("perf") で perf を除外する。
// perfTest は includeTags("perf")（タスク名分岐で自動適用）で perf のみを走らせる。
// heap / jvmArgs / testLogging 等の共通設定は withType<Test> から継承する。
// =============================================================================
tasks.register<Test>("perfTest") {
    group = "verification"
    description = "@Tag(\"perf\") の β4 fan-out 実測 IT のみを実行する（測定専用・CI smoke からは分離）"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    // 通常の check/build には載せない（明示実行のみ）。
    shouldRunAfter(tasks.named("test"))
}

// =============================================================================
// archTest: ArchUnit を使うテスト（@Tag/@ArchTag "archunit"）だけを Spring 系とは別の JVM で実行する
// -----------------------------------------------------------------------------
// 【なぜ分けるか（CMP-261002-1606・MAT 実測）】CI shard 5 のテスト JVM（-Xmx4g）が OOM した。
//   ArchUnit の本番取り込み（@AnalyzeClasses の ClassCache 約 0.58GB ＋ ProductionClasses 約 0.49GB）が
//   Spring テストコンテキスト（15 個 1.44GB）と同じワーカー JVM に乗って上限を押し上げていた。
//   ArchUnit は Spring を要しないため、別 JVM（このタスク）へ切り出す。
// 【構成】タグ filter・heap 3g・forkEvery=0・maxParallelForks=1・shard 分割なし・jacoco 無効は
//   withType<Test> の isArchTask 分岐で設定する。[test-jvm] / [test-jvm-heap] / [test-count] ログと
//   ヒープダンプ（build/heap-dumps）は `test` と共通。結果 XML は build/test-results/archTest/。
//   1 件も実行されなければ失敗する（走らない番人は最悪）。
// 【どこで走るか】`check`（= `build`）に載せる。CI は backend-ci.yml / backend-deploy.yml /
//   backend-nightly-full.yml の専用ジョブ（arch-test）で 1 回だけ走らせ、集約ゲートの needs に入れる。
// 使い方: cd backend && ./gradlew archTest
// =============================================================================
val archTest = tasks.register<Test>("archTest") {
    group = "verification"
    description = "ArchUnit を使うテスト（タグ archunit）だけを Spring 系とは別の 1 JVM で実行する（CMP-261002-1606）"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    shouldRunAfter(tasks.named("test"))
}
tasks.named("check") {
    dependsOn(archTest)
}

// =============================================================================
// authzPatrolTest: @Tag("authz-patrol") の認可の機械巡回試験だけを実行する専用タスク（戦役 CMP-261216-0851）
// -----------------------------------------------------------------------------
// 通常の `test` / `archTest` には含まれない（withType<Test> のタグ分岐）。check/build にも載せない（明示実行のみ）。
// 使い方・読み方: docs/security/authz_matrix_patrol.md   例: ./scripts/gradle-turnstile.sh ./gradlew authzPatrolTest
// =============================================================================
tasks.register<Test>("authzPatrolTest") {
    group = "verification"
    description = "@Tag(\"authz-patrol\") の認可の機械巡回試験（先行リリース範囲内の全 API × 複数の主体）だけを実行する（CMP-261216-0851）"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

// =============================================================================
// generateErDiagrams / checkErDiagrams: ER 図（docs/architecture/er/）の生成と照合（CMP-261103-1940）
// -----------------------------------------------------------------------------
// どちらも Flyway 全適用済み MySQL（Testcontainers）を要する @Tag("er-diagram") のテストだけを走らせる。
// 通常の `test` / `archTest` には含まれない（withType<Test> のタグ分岐）。
//   generateErDiagrams: er.mode=generate。生成結果で docs/architecture/er/ を（一時dir経由で）置き換える。
//   checkErDiagrams   : er.mode=check。コミット済み er/ と生成結果が一致しなければ失敗する。
// -Der.requireDocker=true（CI で指定）なら Docker 不在時に skip ではなく失敗する。
// 使い方: cd backend && ./gradlew generateErDiagrams   /   ./gradlew checkErDiagrams
// =============================================================================
fun registerErDiagramTask(taskName: String, mode: String, desc: String) =
    tasks.register<Test>(taskName) {
        group = "verification"
        description = desc
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        systemProperty("er.mode", mode)
        systemProperty("er.outputDir", rootProject.layout.projectDirectory.dir("../docs/architecture/er").asFile.absolutePath)
        System.getProperty("er.requireDocker")?.let { systemProperty("er.requireDocker", it) }
        // 常に実行する（Docker/スキーマ依存でキャッシュ判定できない）。
        outputs.upToDateWhen { false }
    }
registerErDiagramTask(
    "generateErDiagrams", "generate",
    "Flyway 全適用済み MySQL から docs/architecture/er/ の ER 図を再生成する（CMP-261103-1940）"
)
registerErDiagramTask(
    "checkErDiagrams", "check",
    "コミット済み docs/architecture/er/ が現在のスキーマの生成結果と一致するか照合する（CMP-261103-1940）"
)

// =============================================================================
// verifyShardCoverage: CI テストシャード重み付け振り分けの取りこぼし検証タスク
// -----------------------------------------------------------------------------
// 【検証方法（重要・改訂版）】
// - 割当を独自に再計算するのではなく、実際にコンパイルされた .class ファイルの
//   **生の相対パス文字列**（Gradle の FileTreeElement.path と同一形式）に対して、
//   実運用と全く同じ ShardAssignment.shouldExcludeForAssignedShard() /
//   shouldExcludeMigrationReplay() を直接呼ぶ。正規化・bucket 判定・否定を
//   これらの関数の外で再実装しないため、正規化の破損や否定の反転が起きれば
//   検証も同じ壊れ方の影響を受けて必ず fail する。
// - shardIndex = 0..total-1 の「全パターン」へ実際に適用し、各 .class ファイルが
//   （migration 除外対象でない限り）ちょうど1つの shard で実行されることを確認する。
// - migration 除外プロファイル（excludeMigrationTests=true）では、migration+Flyway
//   クラスは「どの shard でも実行されない」ことこそが正しい仕様なので、そちらは
//   0 件であることを確認する（1件でも実行対象に残っていれば bug）。
// - 同一トップレベルクラスに属する複数 .class ファイル（ネストクラス）が同じ shard に
//   乗ることを、ShardAssignment を経由しない単純な文字列グルーピングで独立に検証する
//   （'$' 除去などの正規化が壊れて兄弟ネストクラスが別 shard へ割れる事故を検出する）。
// - 貪欲割当は「実際にそのプロファイルで走るクラス集合」に対して行う
//   （excludeMigrationTests=true なら migration+Flyway を除いた重みで貪欲法を実行する。
//    build.gradle.kts の Test.exclude 側と同じロジック）。
// - 4パターン（重み表あり/なし × migration除外あり/なし）全てを検証する。
//
// 使い方: cd backend && ./gradlew verifyShardCoverage -Pshard.total=8
// （testClasses への依存によりコンパイルは自動で行われる）
// =============================================================================
tasks.register("verifyShardCoverage") {
    group = "verification"
    description = "実際の Test.exclude 述語（ShardAssignment.shouldExcludeForAssignedShard 等）を、" +
        "コンパイル済み.classファイルの生パスと全shardIndexへ直接適用し、4プロファイルで取りこぼし・重複・" +
        "ネスト分断が無いことを検証する"
    dependsOn(tasks.named("testClasses"))
    // 実行時の Task.project 参照は非推奨（Gradle 10 でエラー）のため、プロパティは構成時に Provider として受け取る。
    val shardTotalProperty = providers.gradleProperty("shard.total")
    doLast {
        val total = shardTotalProperty.orNull?.toIntOrNull() ?: 8
        require(total > 1) { "shard.total は 2 以上を指定すること（現在: $total）" }

        // コンパイル済み .class ファイル全件の「生の相対パス」（posix "/" 区切り、".class" 付き）を集める。
        // ここで dedup や '$' 除去はしない（ネストクラスファイルも個別に保持し、後段の
        // sibling grouping で独立に検証するため）。
        val classesDirs = sourceSets["test"].output.classesDirs.files
        val classFiles = mutableListOf<ShardCoverageClassFile>()
        classesDirs.forEach { dir ->
            if (!dir.exists()) return@forEach
            dir.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".class") }
                .forEach { f ->
                    val relPosix = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                    val topLevelFqcn = ShardAssignment.fqcnTopLevelFromClassPath(relPosix)
                    // 全runner必須の専用stageは通常1shardモデルからだけ外す。
                    if (topLevelFqcn != freezeIntegrityClass) {
                        classFiles.add(ShardCoverageClassFile(relPosix, topLevelFqcn))
                    }
                }
        }
        val topLevelCount = classFiles.map { it.topLevelFqcn }.distinct().size
        logger.lifecycle(
            "[verifyShardCoverage] コンパイル済み .class ファイル総数: ${classFiles.size} / " +
                "トップレベルクラス数: $topLevelCount"
        )

        val weightsFile = file("src/test/resources/shard-weights.properties")
        val rawWeights = ShardAssignment.loadWeights(weightsFile)
        val contextGroups = ShardAssignment.loadContextGroups(file("src/test/resources/shard-context-groups.properties"))
        // 実行側（Test.exclude）と同じ走査・同じ関数で「実行対象のトップレベルクラス集合」を作る。
        val compiledTestClasses = CompiledTestClassScanner.scan(classesDirs)

        fun verifyProfile(
            label: String,
            excludeMigrationTests: Boolean,
            weightsInput: Map<String, Double>,
            archUnitTask: Boolean = false,
            groupsInput: ShardAssignment.ContextGroups = ShardAssignment.ContextGroups.EMPTY,
        ) {
            // Test.exclude 側と同じ関数・同じ集合の作り方で割り当てを求める（二重実装の禁止）。
            val runnable = ShardAssignment.runnableTopLevelClasses(compiledTestClasses, excludeMigrationTests, archUnitTask)
            val assignment = ShardAssignment.assignShards(runnable, weightsInput, total, groupsInput)
            val defaultWeight = ShardAssignment.defaultWeight(weightsInput)
            val predicted = ShardAssignment.predictedShardSeconds(assignment, weightsInput, total, groupsInput)

            val shardCounts = IntArray(total)
            val zeroButShouldBeOne = mutableListOf<String>()
            val multiAssigned = mutableListOf<Pair<String, Int>>()
            val migrationLeaked = mutableListOf<String>()

            classFiles.forEach { cf ->
                val migrationExcluded = excludeMigrationTests && ShardAssignment.isMigrationReplayClass(cf.topLevelFqcn)
                // トップレベルクラスの .class ファイルか（ネストクラスのファイル名は必ず '$' を含む）。
                // 集計（shardCounts / shardSeconds）はレポート表示用の数値であり、同一トップレベル
                // クラスに属する複数 .class ファイル分の重複加算を避けるため、代表ファイル
                // （トップレベル自身の .class）1件のみをカウントする。
                // 取りこぼし・重複割当・migration漏れの判定（このあとの if/when）は
                // 全 .class ファイルに対して行う（ネストクラス単位の正規化バグも検出するため）。
                val isTopLevelFile = !cf.path.substringAfterLast('/').removeSuffix(".class").contains('$')
                var includedCount = 0
                for (shardIndex in 0 until total) {
                    // 実運用と全く同じ2つの述語をそのまま呼ぶ（OR で除外＝どちらかが true なら除外）。
                    val shardExcluded =
                        ShardAssignment.shouldExcludeForAssignedShard(cf.path, false, shardIndex, total, assignment)
                    val migrationFilterExcluded =
                        excludeMigrationTests && ShardAssignment.shouldExcludeMigrationReplay(cf.path, false)
                    val executedHere = !shardExcluded && !migrationFilterExcluded
                    if (executedHere) {
                        includedCount++
                        if (isTopLevelFile) shardCounts[shardIndex]++
                    }
                }
                if (migrationExcluded) {
                    if (includedCount != 0) migrationLeaked.add(cf.path)
                } else {
                    // コンパイル済みの全クラス（実行対象集合の外＝走査の取りこぼし・抽象・ヘルパーも含む。
                    // ネストクラスのファイルも）がちょうど 1 つの shard に属する。集合外のクラスは
                    // FQCN ハッシュで 1 shard に入る。どの shard でも除外されない（＝全 shard で走る）のを防ぐ。
                    when {
                        includedCount == 0 -> zeroButShouldBeOne.add(cf.path)
                        includedCount >= 2 -> multiAssigned.add(cf.path to includedCount)
                    }
                }
            }

            // ネストクラスの sibling grouping 検証。
            // 【重要】グルーピングキーは ShardAssignment.fqcnTopLevelFromClassPath() を
            // 一切呼ばない、完全に独立した文字列操作（substringBefore('$')）で作る。
            // cf.topLevelFqcn（＝ ShardAssignment 経由で算出済みの値）を使ってグルーピング
            // すると、まさに検証対象の正規化関数が壊れた場合に「壊れた基準で壊れた結果を
            // 自己採点する」自己欺瞞になり、検出できなくなる（実際に substringBefore('$') を
            // 意図的に外す破壊テストで、topLevelFqcn によるグルーピングでは検出できないことを
            // 確認した）。生パスから独立に切り出した groupKey を使うことで、この種の
            // 正規化破損を確実に検出する。
            val siblingMismatch = mutableListOf<String>()
            classFiles.groupBy { it.path.substringBefore('$') }.forEach { (groupKey, files) ->
                if (files.size <= 1) return@forEach
                // migration グループの判定も ShardAssignment を経由しない独立実装で行う
                // （グルーピング自体の独立性を保つため。実際の除外可否判定は
                // ShardAssignment.shouldExcludeMigrationReplay() が別途行っている）。
                val independentFqcn = groupKey.removeSuffix(".class").replace('/', '.')
                val independentSimpleName = independentFqcn.substringAfterLast('.')
                val isMigrationGroup = excludeMigrationTests &&
                    independentFqcn.contains(".migration.") && independentSimpleName.contains("Flyway")
                if (isMigrationGroup) return@forEach
                val shardsUsed = files.mapNotNull { cf ->
                    (0 until total).firstOrNull { shardIndex ->
                        !ShardAssignment.shouldExcludeForAssignedShard(cf.path, false, shardIndex, total, assignment)
                    }
                }.toSet()
                if (shardsUsed.size > 1) siblingMismatch.add(groupKey)
            }

            logger.lifecycle(
                "[verifyShardCoverage] [$label] shard別実行クラス数: " +
                    shardCounts.mapIndexed { i, c -> "$i=$c" }.joinToString(", ") +
                    " / shard別予測合計秒(未掲載は既定重み ${"%.3f".format(defaultWeight)} 秒" +
                    (if (groupsInput.isEmpty()) "" else "・構成対応あり（正味＋構成ごとの読み込み1回）") + "): " +
                    predicted.mapIndexed { i, t -> "$i=${"%.1f".format(t)}" }.joinToString(", ")
            )

            if (zeroButShouldBeOne.isNotEmpty()) {
                logger.error(
                    "[verifyShardCoverage] [$label] どの shard でも実行されないクラスが " +
                        "${zeroButShouldBeOne.size} 件ある（取りこぼし）: " +
                        zeroButShouldBeOne.take(20).joinToString(", ")
                )
            }
            if (multiAssigned.isNotEmpty()) {
                logger.error(
                    "[verifyShardCoverage] [$label] 2 つ以上の shard で実行されるクラスが " +
                        "${multiAssigned.size} 件ある（重複割当）: " +
                        multiAssigned.take(20).joinToString(", ") { (p, n) -> "$p(${n}件)" }
                )
            }
            if (migrationLeaked.isNotEmpty()) {
                logger.error(
                    "[verifyShardCoverage] [$label] migration除外プロファイルなのに実行対象へ漏れているクラスが " +
                        "${migrationLeaked.size} 件ある: " + migrationLeaked.take(20).joinToString(", ")
                )
            }
            if (siblingMismatch.isNotEmpty()) {
                logger.error(
                    "[verifyShardCoverage] [$label] ネストクラスが異なる shard に分断されているトップレベル" +
                        "クラスが ${siblingMismatch.size} 件ある: " + siblingMismatch.take(20).joinToString(", ")
                )
            }

            require(
                zeroButShouldBeOne.isEmpty() && multiAssigned.isEmpty() &&
                    migrationLeaked.isEmpty() && siblingMismatch.isEmpty()
            ) {
                "[$label] 取りこぼし${zeroButShouldBeOne.size}件・重複${multiAssigned.size}件・" +
                    "migration漏れ${migrationLeaked.size}件・ネスト分断${siblingMismatch.size}件を検出した" +
                    "（詳細は上の [verifyShardCoverage] ログを参照）"
            }
        }

        verifyProfile("重み表なし・migration除外なし（フル実行プロファイル）", false, emptyMap())
        verifyProfile("重み表なし・migration除外あり（通常PRプロファイル）", true, emptyMap())
        verifyProfile("重み表あり・migration除外なし（nightly-fullプロファイル）", false, rawWeights, groupsInput = contextGroups)
        verifyProfile("重み表あり・migration除外あり（通常PRプロファイル）", true, rawWeights, groupsInput = contextGroups)
        // 構成対応表が無い・読めない場合の従来経路（クラス単位の LPT）も同じ検査を通ることを確かめる。
        verifyProfile("重み表あり・構成対応なし・migration除外あり", true, rawWeights)
        // archUnitTest（@AnalyzeClasses も実行集合に数える）の割り当てでも同じ検査を行う。
        verifyProfile("archUnitTest・重み表あり・migration除外なし", false, rawWeights, archUnitTask = true)
        verifyProfile("archUnitTest・重み表あり・migration除外あり", true, rawWeights, archUnitTask = true)

        logger.lifecycle("[verifyShardCoverage] OK: 通常 :test の5プロファイルと archUnitTest の2プロファイルで、全クラスが" +
            "ちょうど1 shard・migration漏れ・ネスト分断なしを確認した")

        // 重み表の鮮度と shard 偏りの番人（CMP-261111-0508）。full 集合（migration 込み）で未掲載数を1回、
        // full と migration 除外の両集合で予測 max/avg 比を評価する。違反があればタスクを失敗させる。
        val fullRunnable = ShardAssignment.runnableTopLevelClasses(compiledTestClasses, false)
        val migrationExcludedRunnable = ShardAssignment.runnableTopLevelClasses(compiledTestClasses, true)
        logger.lifecycle(
            "[verifyShardCoverage] 番人実測: 実行対象 ${fullRunnable.size} クラス / 重み表未掲載 " +
                "${ShardBalanceGuard.unlistedCount(fullRunnable, rawWeights)} 件（上限 ${ShardBalanceGuard.MAX_UNLISTED_CLASSES}） / " +
                "予測 max/avg 比 full=%.4f, migration除外=%.4f（上限 %.2f）".format(
                    ShardBalanceGuard.predictedImbalanceRatio(fullRunnable, rawWeights, total, contextGroups),
                    ShardBalanceGuard.predictedImbalanceRatio(migrationExcludedRunnable, rawWeights, total, contextGroups),
                    ShardBalanceGuard.MAX_IMBALANCE_RATIO,
                )
        )
        val balanceViolations = ShardBalanceGuard.violations(fullRunnable, rawWeights, total, contextGroups)
        balanceViolations.forEach { logger.error("[verifyShardCoverage] $it") }
        require(balanceViolations.isEmpty()) {
            "重み表の鮮度または shard 偏りの番人に違反した（${balanceViolations.size} 件。詳細は上のログを参照）"
        }
    }
}

tasks.jacocoTestReport {
    // archTest は isArchTask 分岐で Jacoco を無効化しているため実行データを生成しない。
    // 合算対象は `test`（通常の shard 実行）のみでよい。
    reports {
        csv.required = true
    }
}

