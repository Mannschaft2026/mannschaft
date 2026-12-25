package com.mannschaft.app.common.migration;

import com.mannschaft.app.payment.service.MemberRefundWithdrawalPrivacyService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import com.mannschaft.app.cms.migration.FlywayBlogPostSharesDropMigrationTest;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.EncryptionServiceHolder;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverFlywayAssertions;
import com.mannschaft.app.common.entity.UuidV7Entity;
import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import com.mannschaft.app.circulation.RecipientStatus;
import com.mannschaft.app.circulation.entity.CirculationRecipientEntity;
import com.mannschaft.app.school.entity.FamilyAttendanceNoticeEntity;
import com.mannschaft.app.school.entity.FamilyNoticeType;
import com.mannschaft.app.committee.entity.CommitteeDistributionLogEntity;
import com.mannschaft.app.committee.entity.ConfirmationMode;
import com.mannschaft.app.committee.entity.DistributionScope;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.AttributeOverrides;
import jakarta.persistence.Converter;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.MappedSuperclass;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy;
import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.mapping.Column;
import org.hibernate.mapping.Component;
import org.hibernate.mapping.PersistentClass;
import org.hibernate.mapping.Property;
import org.hibernate.mapping.Selectable;
import org.hibernate.mapping.ToOne;
import org.hibernate.mapping.Value;
import org.hibernate.type.BasicType;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.orm.jpa.hibernate.SpringImplicitNamingStrategy;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * <b>fresh（まっさら）な MySQL に対し、全 Flyway マイグレーションがバージョン順で
 * 最後まで成功すること</b>、および<b>その実スキーマが全 Entity のマッピングを満たすこと</b>を
 * 検証する番人テスト。
 *
 * <h2>このテストが守る不変条件</h2>
 * <p>本番・staging・CI・新規開発環境のいずれも、初回構築時は空の DB に対して
 * Flyway がマイグレーションを<b>バージョン昇順</b>で適用する。
 * したがって「後発バージョンのマイグレーションが作成するカラム / テーブルを、
 * 先発バージョンのマイグレーションが参照する」という<b>順序逆転</b>があると、
 * fresh setup が途中で失敗してアプリが起動できない。</p>
 *
 * <p>さらに、Flyway が構築し終えたスキーマが Entity のマッピングを満たしていなければ、
 * アプリは起動できても ORM が {@code Unknown column} で全滅する。
 * こちらを守るのが {@link #全Entityのマッピング列がFlywayスキーマに存在する()} である。</p>
 *
 * <h2>なぜ既存テストで検出できなかったか</h2>
 * <p>本プロジェクトの通常の統合テスト環境（{@code src/test/resources/application-test.yml}）は
 * {@code spring.jpa.hibernate.ddl-auto=create} + {@code spring.flyway.enabled=false} で動作する。
 * すなわちテスト DB のスキーマは <b>Entity から生成</b>され、<b>Flyway マイグレーションは一切実行されない</b>。
 * このため Flyway マイグレーションの順序逆転も、Flyway スキーマと Entity の乖離も、
 * 通常のテストでは原理的に永遠に検出できない構造だった。
 * 実際に V3.147（{@code todos.linked_shift_slot_id}）が V13.014 で追加される
 * {@code linked_schedule_id} を {@code AFTER} 句で先行参照していたバグが長らく隠れ、
 * 既存環境では {@code spring.flyway.out-of-order=true} によって偶然回避されてきた。</p>
 *
 * <h2>本テストの方針</h2>
 * <p>上記の盲点を塞ぐため、本テストは Spring コンテキストを起動せず、Testcontainers の
 * 実 MySQL 8.0 に対して {@link Flyway} を Java API で直接実行する。
 * {@code outOfOrder(false)}（＝本番の fresh 構築と同条件）で
 * {@code classpath:db/migration} の全マイグレーションを適用し、例外なく完了することを検証する。</p>
 *
 * <p>{@code @SpringBootTest} を使わないのは、それを使うと上記の
 * {@code application-test.yml}（{@code flyway.enabled=false}）が効いてしまい、
 * 本テストの目的（実 Flyway 実行）が達成できないためである。</p>
 *
 * <h2>Flyway 実スキーマを要する番人テストの相乗り先</h2>
 * <p>MySQL コンテナ起動 + 全マイグレーション適用は CI 時間の主要コストである。
 * そのため「Flyway 実スキーマを必要とする番人テスト」は<b>本クラスに相乗りさせ、
 * コンテナ起動と migrate を 1 回に集約する</b>方針とする
 * （新しいクラスを作るとコンテナが 1 個増える）。
 * 各テストメソッドは実行順に依存しないよう、冪等な {@link #migrateFromScratch()} を先頭で呼ぶ
 * （2 回目以降の migrate は適用済みのため実質 no-op）。</p>
 *
 * <p>Docker 未起動環境では {@code @EnabledIf} によりスキップされる。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
// from-scratch 適用（@Order(1)）を先に走らせ、その実スキーマを番人テスト（@Order(2)）が使う。
// 順序を固定しないと「migrationsExecuted が正であること」の検証が実行順に依存して壊れる。
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIf("com.mannschaft.app.common.migration.FlywayFromScratchMigrationTest#isDockerAvailable")
@DisplayName("Flyway from-scratch 全マイグレーション順序適用テスト")
class FlywayFromScratchMigrationTest {

    /** Entity 走査の起点パッケージ。 */
    private static final String ENTITY_BASE_PACKAGE = "com.mannschaft.app";
    private static final Pattern MYSQL_VARCHAR_COLUMN_TYPE =
            Pattern.compile("^varchar\\s*\\(\\s*(\\d+)\\s*\\)$");
    private static final Pattern MAPPED_VARCHAR_SQL_TYPE =
            Pattern.compile("^varchar\\s*\\(\\s*(\\d+)\\s*\\)", Pattern.CASE_INSENSITIVE);

    /**
     * <b>既知の未返済ドリフト台帳 — 空であること（2026-09-29 全額返済・CMP-260924-0010）</b>
     *
     * <p>この台帳は<b>空でなければならない</b>。Entity に列を足したら同じ PR で
     * migration（{@code ALTER TABLE ... ADD COLUMN}）も足すこと。
     * 番人が赤くなったとき、ここへ列を<b>追記して黙らせてはならない</b>。
     * 凍結は技術的負債であり免罪符ではない（2026-07-28 に 22 件を凍結して導入したが、
     * 凍結された列は本番相当環境で {@code Unknown column} により当該 API を 500 にし続けていた）。
     * 増やさず、migration で返済せよ。</p>
     *
     * <p>返済の履歴（左が Hibernate が発行する列名、括弧内が Flyway 実列名）:</p>
     * <ul>
     *   <li><b>命名戦略の数字 / 末尾大文字の罠（旧 11 件・2026-08-20 に Issue #2856 で全額返済）</b> —
     *       {@code s3Key} → {@code s3key} / {@code positionX} → {@code positionx} /
     *       {@code r2ObjectKey} → {@code r2object_key} / {@code alertSent30d} → {@code alert_sent30d}。
     *       いずれも Entity 側に {@code @Column(name=...)} を明示して是正済みのため台帳から削除した。
     *       再発は {@code common.architecture.EntityDigitBoundaryColumnNameGuardTest}（静的走査）と
     *       {@code common.schema.EntityDigitBoundaryColumnFlywaySchemaIT}（実 Flyway スキーマ）が防ぐ。</li>
     *   <li><b>{@code circulation_recipients} の {@code skip_reason / skipped_by / skipped_at}
     *       （旧 3 件・2026-09-29 に CMP-260924-0010 で返済）</b> —
     *       V9.175 のコメントは「V9.171 で追加済み」と書いているが、
     *       V9.171 は {@code create_name_disclosure_change_logs} で無関係。実際にはどこにも存在しなかった。
     *       V230（{@code add_skip_columns_to_circulation_recipients}）で列を追加した。</li>
     *   <li><b>{@code tournament_entry_members.member_number}・
     *       {@code tournament_entry_template_members.created_at/updated_at}（旧 4 件・うち
     *       {@code content_reports.content_hidden} は 2026-09-22 に CMP-260920-0705 で返済、
     *       残る 3 件は 2026-09-29 に CMP-260924-0010 で返済）</b> —
     *       {@code queue_tickets.guest_phone} と同型（Entity にだけ足して migration を忘れた）。
     *       {@code content_reports.content_hidden} は本番相当環境で
     *       {@code Unknown column 'cre1_0.content_hidden'} により運営の通報一覧
     *       {@code GET /api/v1/admin/moderation/reports} が常時 500 になっており、
     *       V220 で列を追加して台帳から削除した。残る 3 件は V230 で列を追加した。</li>
     *   <li><b>{@code shift_budget_allocations} の {@code *_uq}（旧 3 件・2026-09-09 に返済）</b> —
     *       Entity が {@code @GeneratedColumn} で生成カラムを宣言していたが、Flyway（V11.030）は
     *       MySQL 8.0 の制約（FK ベースカラムに STORED 生成カラム不可、Error 3192）により
     *       関数インデックスで同じ一意制約を実装しており、列そのものが存在しなかった。
     *       Entity 側の宣言を撤去して是正済み（実機で {@code Unknown column 'deleted_at_uq'} により
     *       F08.7 シフト予算 API が全て 500 になっていた）。
     *       DB 側の一意性が残っていることは
     *       {@link #shift_budget_allocationsの一意性が関数インデックスで担保されている()} が守る。</li>
     *   <li><b>{@code BaseEntity} の {@code created_at} / {@code updated_at}（旧 16 件・
     *       2026-09-29 に CMP-260924-0010 で返済。凍結時の Javadoc は「17 件」と書いていたが実数は 16）</b> —
     *       {@link com.mannschaft.app.common.BaseEntity} は全継承 Entity に
     *       {@code createdAt} / {@code updatedAt} を持たせ、{@code @PrePersist} /
     *       {@code @PreUpdate} で必ず書き込むが、これらのテーブルの CREATE TABLE は
     *       片方または両方を作っていなかった。V230（{@code add_missing_base_entity_timestamps}）で
     *       列を追加し、既存行は元の日時列（{@code created_at} / {@code recorded_at} / {@code voted_at}）
     *       から埋め戻した。{@code committee_distribution_logs} の Entity が
     *       {@code updated_at} を {@code @AttributeOverride} で書き込み不可にしていた回避策も撤去した。</li>
     * </ul>
     *
     * <p>返済 migration の既存データ経路・冪等性・Entity との整合は、本クラスの「返済AC-*」テストと
     * {@link UnpaidDriftRepaymentFixture}（migrate 中の Callback）が守る。</p>
     */
    private static final Set<String> KNOWN_UNPAID_DRIFT = Set.of();

    /**
     * fresh DB 検証用の MySQL コンテナ。
     *
     * <p>{@code --log_bin_trust_function_creators=1} を付与している理由:
     * V13.045 などが {@code CREATE TRIGGER} を含むが、MySQL 8.0 はバイナリログ有効
     * （{@code log_bin=ON}）かつ接続ユーザーに SUPER 権限が無い場合、
     * {@code log_bin_trust_function_creators=OFF}（デフォルト）だと
     * <b>Error 1419（SUPER 権限が無くトリガ/関数を作成できない）</b>で失敗する。
     * 本番・dev の MySQL（AWS RDS 含む。RDS では SUPER を付与できないため
     * パラメータグループで {@code log_bin_trust_function_creators=1} を設定するのが定石）
     * では当該設定によりトリガ作成が許可されており、現に dev DB には
     * {@code trg_rss_block_update_after_lock} 等のトリガが存在する。
     * Testcontainers のデフォルト（非 root ユーザー + binlog ON + trust OFF）は
     * 本番より厳しくトリガ作成を拒否してしまうため、本番と同条件に揃える。
     * これは順序逆転検証（本テストの目的）と無関係な権限差異による偽陽性を排除するための
     * 環境忠実化であり、症状の握りつぶしではない。</p>
     */
    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_fromscratch")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * CMP-261008-1407: シフト4表の version を INT UNSIGNED → BIGINT へ移す migration の前後を検証する Callback。
     * 初回 migrate（fresh DB）の証拠だけを持つ。コンテナ起動ごとに証拠を捨てる。
     */
    private static final ShiftVersionBigintMigrationFixture SHIFT_VERSION_FIXTURE = new ShiftVersionBigintMigrationFixture();

    /**
     * CMP-261216-1649 AC-60b・60c: 共有の表の DROP の直前と直後で発火する Callback。直前に共有の行を入れ、直後に表・制約・索引が
     * 消えて親の記事が変わらないことを確かめる。初回 migrate（fresh DB）の証拠だけを持つ。コンテナ起動ごとに証拠を捨てる。
     */
    private static final FlywayBlogPostSharesDropMigrationTest.Fixture SHARE_TABLE_DROP_FIXTURE =
            new FlywayBlogPostSharesDropMigrationTest.Fixture();

    @BeforeAll
    void startContainer() {
        SHIFT_VERSION_FIXTURE.resetForContainer();
        SHARE_TABLE_DROP_FIXTURE.resetForContainer();
        MYSQL.start();
    }

    @AfterAll
    void stopContainer() {
        MYSQL.stop();
    }

    /**
     * fresh な MySQL に対し、全マイグレーションをバージョン昇順（out-of-order 無効）で適用する。
     *
     * <p>順序逆転（後発オブジェクトへの先行参照）が 1 件でもあれば、
     * 該当マイグレーションで {@link org.flywaydb.core.api.exception.FlywayException} が送出され、
     * 本テストは失敗する。これにより fresh setup の破綻を恒久的に検知する。</p>
     */
    @Test
    @Order(1)
    @DisplayName("全マイグレーションをバージョン順に適用_例外なく最後まで完了する")
    void 全マイグレーションがバージョン順で最後まで成功する() {
        // when: 全マイグレーションを適用（順序逆転があればここで例外）
        MigrateResult result = migrateFromScratch();

        // then: 1 件以上が適用され、最後まで成功している
        assertThat(result.success).as("全マイグレーションが成功すること").isTrue();
        assertThat(result.migrationsExecuted)
                .as("fresh DB なので 1 件以上のマイグレーションが適用されること")
                .isPositive();
    }

    @Test
    @Order(2)
    @DisplayName("A裁可: 成立返金の操作者を保持し、照合済み情報だけ消去する")
    void memberRefundWithdrawalObeysConfirmedOutcome() {
        migrateFromScratch();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        var privacy = new MemberRefundWithdrawalPrivacyService(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        tx.executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            long actor = 1_649_001L;
            var success = insertRefundWithdrawalAttempt(jdbc, actor, 1_649_001L, "SUCCEEDED");
            var failed = insertRefundWithdrawalAttempt(jdbc, actor, 1_649_002L, "FAILED");
            var unsent = insertRefundWithdrawalAttempt(jdbc, actor, 1_649_003L, "RESERVED");
            var unknown = insertRefundWithdrawalAttempt(jdbc, actor, 1_649_004L, "SENDING");
            var submitted = insertRefundWithdrawalAttempt(jdbc, actor, 1_649_005L, "SUBMITTED");
            var unrelated = insertRefundWithdrawalAttempt(jdbc, actor + 1, 1_649_006L, "FAILED");

            assertThat(privacy.clearResolvedForWithdrawal(actor)).isFalse();
            assertThat(readRefundWithdrawalAttempt(jdbc, success))
                    .containsEntry("actor_user_id", actor)
                    .containsEntry("stripe_refund_id", "re_1649001")
                    .containsEntry("session_hash", null).containsEntry("binding_hash", null);
            assertThat(readRefundWithdrawalAttempt(jdbc, failed))
                    .containsEntry("actor_user_id", null)
                    .containsEntry("session_hash", null).containsEntry("binding_hash", null);
            assertThat(readRefundWithdrawalAttempt(jdbc, unsent))
                    .containsEntry("status", "FAILED").containsEntry("actor_user_id", null)
                    .containsEntry("session_hash", null);
            assertThat(readRefundWithdrawalAttempt(jdbc, unknown))
                    .containsEntry("status", "SENDING").containsEntry("actor_user_id", actor)
                    .containsEntry("session_hash", "session-test");
            assertThat(readRefundWithdrawalAttempt(jdbc, submitted))
                    .containsEntry("status", "SUBMITTED").containsEntry("actor_user_id", actor)
                    .containsEntry("session_hash", "session-test");
            assertThat(readRefundWithdrawalAttempt(jdbc, unrelated)).containsEntry("actor_user_id", actor + 1);

            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM member_refund_reauthorizations
                    WHERE actor_user_id = ? AND session_hash = 'session-test'
                    """, Integer.class, actor)).isEqualTo(2);
            assertThat(privacy.clearResolvedForWithdrawal(actor)).isFalse();
            assertThat(privacy.clearResolvedForWithdrawal(actor + 2)).isTrue();
        });
    }

    private String insertRefundWithdrawalAttempt(JdbcTemplate jdbc, long actor, long payment, String status) {
        String id = java.util.UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO member_refund_attempts
                    (id, approval_id, member_payment_id, payment_item_id, actor_user_id, session_hash, binding_hash,
                     stripe_payment_intent_id, stripe_charge_id, amount_minor, captured_minor, refunded_minor,
                     currency, status, stripe_refund_id, created_at, updated_at)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(UUID()), ?, 1, ?, 'session-test', 'binding-test',
                        ?, ?, 100, 100, 0, 'JPY', ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, id, payment, actor, "pi_" + payment, "ch_" + payment, status,
                "RESERVED".equals(status) || "SENDING".equals(status) ? null : "re_" + payment);
        jdbc.update("""
                INSERT INTO member_refund_reauthorizations
                    (id, member_refund_attempt_id, approval_id, actor_user_id, session_hash, binding_hash, created_at)
                VALUES (UUID_TO_BIN(UUID()), UUID_TO_BIN(?), UUID_TO_BIN(UUID()), ?,
                        'session-test', 'binding-test', UTC_TIMESTAMP(6))
                """, id, actor);
        return id;
    }

    private java.util.Map<String, Object> readRefundWithdrawalAttempt(JdbcTemplate jdbc, String id) {
        return jdbc.queryForMap("""
                SELECT CAST(actor_user_id AS SIGNED) AS actor_user_id, status, stripe_refund_id,
                       session_hash, binding_hash
                FROM member_refund_attempts WHERE id = UUID_TO_BIN(?)
                """, id);
    }

    @Test
    @Order(2)
    @DisplayName("返金 enum の読取先行表は Flyway 適用後に空で読める")
    void refundApprovalReadFirstTablesStartEmpty() throws SQLException {
        migrateFromScratch();
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT status FROM member_refund_attempts")) {
                assertThat(rows.next()).isFalse();
            }
            try (var rows = statement.executeQuery("SELECT status, fee_bearer FROM escrow_refund_attempts")) {
                assertThat(rows.next()).isFalse();
            }
        }
    }

    @Test
    @Order(2)
    @DisplayName("C09 AC-16: Flywayスキーマで免除の制約と読み取り範囲を限定する実行計画を確認する")
    void validatesRecruitmentWaiverSchemaAndPlans() throws SQLException {
        migrateFromScratch();
        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            RecruitmentNoShowWaiverFlywayAssertions.verify(connection);
        }
    }

    @Test
    @Order(2)
    @DisplayName("CMP-261021-1328: フレンドのペア一意制約と操作の所有・期限条件")
    void friendFollowOperationSchemaPreservesPairAndOperationConstraints() throws SQLException {
        migrateFromScratch();
        try (Connection conn = connect();
             var pair = conn.prepareStatement("""
                     INSERT INTO team_friend_pair_states
                          (id, team_a_id, team_b_id, created_at, updated_at)
                     VALUES (UUID_TO_BIN(?), ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                     """);
             var invalidOperation = conn.prepareStatement("""
                     INSERT INTO team_friend_follow_operations
                          (id, pair_state_id, actor_user_id, a_to_b, cancel_generation, created_follow,
                           expires_at, created_at, updated_at)
                     VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 1, TRUE, 0, TRUE,
                             UTC_TIMESTAMP(6) + INTERVAL 15 MINUTE, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                     """)) {
            conn.setAutoCommit(false);
            try {
                String pairId = UUID.randomUUID().toString();
                pair.setString(1, pairId);
                pair.setLong(2, 902801);
                pair.setLong(3, 902802);
                assertThat(pair.executeUpdate()).isEqualTo(1);
                pair.setString(1, UUID.randomUUID().toString());
                assertThatThrownBy(pair::executeUpdate).isInstanceOf(SQLException.class)
                        .hasMessageContaining("uk_team_friend_pair_state");
                pair.setLong(2, 902803);
                assertThatThrownBy(pair::executeUpdate).isInstanceOf(SQLException.class)
                        .hasMessageContaining("chk_team_friend_pair_state_order");
                invalidOperation.setString(1, UUID.randomUUID().toString());
                invalidOperation.setString(2, pairId);
                assertThatThrownBy(invalidOperation::executeUpdate).isInstanceOf(SQLException.class)
                        .hasMessageContaining("chk_team_friend_follow_operation_created");

                try (var st = conn.createStatement();
                     var indexes = st.executeQuery("""
                             SELECT COLUMN_NAME FROM information_schema.STATISTICS
                              WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'team_friend_follow_operations'
                                AND INDEX_NAME = 'idx_team_friend_follow_operation_expiry'
                              ORDER BY SEQ_IN_INDEX
                             """)) {
                    assertThat(indexes.next()).isTrue();
                    assertThat(indexes.getString("Column_name")).isEqualTo("expires_at");
                    assertThat(indexes.next()).isTrue();
                    assertThat(indexes.getString("Column_name")).isEqualTo("id");
                    assertThat(indexes.next()).isFalse();
                }
            } finally {
                conn.rollback();
            }
        }
    }

    /**
     * <b>Flyway が構築した実スキーマが、全 Entity のマッピング列を備えていることを検証する。</b>
     *
     * <h2>守る不変条件</h2>
     * <p>Entity にフィールドを足したのに migration を書き忘れると、Flyway で構築した環境
     * （本番 / staging / 新規開発環境）で Hibernate が存在しない列を含む SQL を発行し、
     * {@code Unknown column} で当該ドメインの API が全滅する。
     * {@code ddl-auto=create} のテスト環境では Entity からスキーマが生成されるため
     * この乖離は原理的に見えず、実際に {@code queue_tickets.guest_phone} が
     * 4 ヶ月間気付かれずに残っていた（2026-03-23 追加 → 2026-07-28 発見）。</p>
     *
     * <h2>なぜ {@code ddl-auto=validate} をそのまま使わないのか</h2>
     * <p>Hibernate の {@code SchemaValidator} は列の<b>型</b>も突き合わせるため、
     * {@code BIGINT UNSIGNED} / 桁数違いなど「ORM は壊れないが定義がずれている」差分まで
     * 検出し、720 超のテーブルに対して大量のノイズを生む。
     * さらに最初の 1 件で例外を投げて打ち切るため、負債の全量を一度に把握できない。</p>
     *
     * <p>本テストはそこで、Hibernate 自身が構築した {@link Metadata}
     * （＝ Spring Boot と同じ {@link CamelCaseToUnderscoresNamingStrategy} /
     * {@link SpringImplicitNamingStrategy} を適用した、権威ある物理名）を使い、
     * <b>テーブル・列の存在と、実スキーマで VARCHAR と判明した列の長さ</b>を全件突き合わせる。
     * VARCHAR 長は Entity の {@link Column#getLength()} が実 VARCHAR 長を超える場合だけ違反とする。
     * CHAR / TEXT / ENUM 等は長さ比較の対象外だが、型が未取得・解釈不能な場合は診断する。</p>
     *
     * <p>CMP-260930-2313 の長さ照合は、既存の {@code Namespace → Table → Column} 物理表巡回が持つ
     * effective metadata の範囲に限る。将来の複数宣言の最大長保証や別の Value walker は行わない。
     * 同一物理列の宣言集約等、現在の巡回で表現できない範囲はこの番人の保証外である。</p>
     *
     * <h2>Spring コンテキストは起動しない</h2>
     * <p>{@code MetadataSources} を直接組み立てるため {@code @SpringBootTest} は不要。
     * MySQL コンテナも本クラスのものを再利用するため、本テストの追加による
     * CI コスト増は「Entity 走査 + メタデータ構築 + JDBC メタデータ読み取り」のみで、
     * コンテナ起動も Spring コンテキスト起動も増えない。</p>
     */
    @Test
    @Order(2)
    @DisplayName("全Entityのマッピング列の存在とVARCHAR長がFlyway実スキーマと一致する")
    void 全Entityのマッピング列がFlywayスキーマに存在する() throws Exception {
        // given: Flyway 実スキーマ（単独実行にも耐えるよう冪等に再適用。適用済みなら no-op）
        migrateFromScratch();
        Map<String, Set<String>> actualSchema = readActualSchema();
        Map<String, Map<String, String>> actualTypes = readActualColumnTypes();

        StandardServiceRegistry registry = buildServiceRegistry();
        try {
            Metadata metadata = buildHibernateMetadata(registry);

            // when: Entity 由来の物理テーブル / 列を実スキーマと突き合わせる
            List<String> violations = new ArrayList<>();
            int entityCount = metadata.getEntityBindings().size();
            int physicalTableCount = 0;
            int mappedColumnCount = 0;
            int actualVarcharColumnCount = 0;
            for (Namespace namespace : metadata.getDatabase().getNamespaces()) {
                for (org.hibernate.mapping.Table table : namespace.getTables()) {
                    // @Subselect / ビューマッピング（例: RepairFundBalanceView）は実テーブルではない
                    if (!table.isPhysicalTable()) {
                        continue;
                    }
                    physicalTableCount++;
                    String tableName = table.getName().toLowerCase(Locale.ROOT);
                    Set<String> actualColumns = actualSchema.get(tableName);
                    if (actualColumns == null) {
                        violations.add(tableName + " … テーブルが Flyway スキーマに存在しない");
                    }
                    for (Column column : table.getColumns()) {
                        mappedColumnCount++;
                        String key = tableName + "." + column.getName().toLowerCase(Locale.ROOT);
                        if (actualColumns != null
                                && !actualColumns.contains(column.getName().toLowerCase(Locale.ROOT))
                                && !KNOWN_UNPAID_DRIFT.contains(key)) {
                            violations.add(key);
                        }
                        String actualType = actualTypes.getOrDefault(tableName, Map.of()).get(
                                column.getName().toLowerCase(Locale.ROOT));
                        if (actualType != null && actualType.trim().toLowerCase(Locale.ROOT).startsWith("varchar")) {
                            actualVarcharColumnCount++;
                        }
                        String varcharViolation = varcharLengthViolation(key, column, actualType, metadata);
                        if (varcharViolation != null) {
                            violations.add(varcharViolation);
                        }
                    }
                }
            }

            System.out.println("[CMP2313] effective metadata inventory: entities=" + entityCount
                    + ", physicalTables=" + physicalTableCount
                    + ", mappedColumns=" + mappedColumnCount
                    + ", actualVarcharColumns=" + actualVarcharColumnCount);

            // then: 凍結済みの既知ドリフト以外は 1 件も存在しない
            if (!violations.isEmpty()) {
                violations.sort(String::compareTo);
                StringBuilder sb = new StringBuilder();
                sb.append("Entity metadata と Flyway 実スキーマの存在 / VARCHAR 長が一致しません。\n")
                  .append("Flyway で構築した環境（本番・staging・新規開発環境）では Hibernate が\n")
                  .append("存在しない列による Unknown column や VARCHAR 長不足による Data too long で\n")
                  .append("当該ドメインの API が失敗します。\n")
                  .append("VARCHAR 長違反は Entity 宣言長が実 DB 長を超えた列、または長さを解釈できない列です。\n")
                  .append("CMP-260930-2313 effective metadata 棚卸し: entities=").append(entityCount)
                  .append(", physicalTables=").append(physicalTableCount)
                  .append(", mappedColumns=").append(mappedColumnCount)
                  .append(", actualVarcharColumns=").append(actualVarcharColumnCount).append("\n")
                  .append("対処は次のいずれか（ドメインの設計判断）:\n")
                  .append("  (a) Flyway に ALTER TABLE ... ADD COLUMN の migration を追加する\n")
                  .append("      （採番規約は CLAUDE.md / backend/.claudecode.md §18）\n")
                  .append("  (b) 実列名が既にある場合は Entity 側に @Column(name = \"...\") を明示する\n")
                  .append("      （Spring の命名戦略は s3Key → s3key のように数字の直後を区切らない）\n")
                  .append("違反一覧:\n");
                for (String v : violations) {
                    sb.append("  ✗ ").append(v).append('\n');
                }
                fail(sb.toString());
            }
            assertThat(entityCount).as("CMP-260930-2313: Entity metadata を走査している").isPositive();
            assertThat(physicalTableCount).as("CMP-260930-2313: 物理 Table metadata を走査している").isPositive();
            assertThat(mappedColumnCount).as("CMP-260930-2313: Column metadata を走査している").isPositive();
            assertThat(actualVarcharColumnCount).as("CMP-260930-2313: 実VARCHAR列を比較している").isPositive();
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    /**
     * Entity がないアーカイブ表の列欠落を、設計書に明記された4組だけで検査する。
     * 型・NULL・DEFAULT・PK・索引・列順は比較せず、アーカイブ専用列を許容する。
     */
    @Test
    @Order(2)
    void cmp0012_実Flywayの既知4組に本体の全列がある() throws SQLException {
        migrateFromScratch();
        assertThat(archiveColumnViolations(readActualSchema()))
                .as("本体の全列を対応するarchiveへ保持する（CMP-260924-0012）")
                .isEmpty();
    }

    @Test
    @Order(2)
    void cmp0012_同じ列を持つ4組は合格する() {
        assertThat(archiveColumnViolations(archiveColumnFixture())).isEmpty();
    }

    @Test
    @Order(2)
    void cmp0012_アーカイブ専用列は許容する() {
        Map<String, Set<String>> schema = archiveColumnFixture();
        schema.forEach((table, columns) -> {
            if (table.endsWith("_archive")) {
                columns.add("archived_at");
            }
        });
        assertThat(archiveColumnViolations(schema)).isEmpty();
    }

    @ParameterizedTest(name = "列欠落 [{index}] {0}.{1}")
    @CsvSource({
            "content_reports, content_hidden",
            "report_actions, note",
            "direct_mail_logs, body_html",
            "direct_mail_recipients, status"
    })
    @Order(2)
    void cmp0012_各組のアーカイブ列欠落を検出する(String sourceTable, String column) {
        Map<String, Set<String>> schema = archiveColumnFixture();
        String archiveTable = sourceTable + "_archive";
        assertThat(schema.get(archiveTable).remove(column)).as("欠落検体の前提").isTrue();

        assertThat(archiveColumnViolations(schema))
                .containsExactly(sourceTable + " -> " + archiveTable + "." + column);
    }

    @ParameterizedTest(name = "表欠落 [{index}] {0}")
    @ValueSource(strings = {"content_reports", "content_reports_archive"})
    @Order(2)
    void cmp0012_片側テーブルの欠落を合格にしない(String table) {
        Map<String, Set<String>> schema = archiveColumnFixture();
        assertThat(schema.remove(table)).as("欠落検体の前提").isNotNull();

        assertThat(archiveColumnViolations(schema)).containsExactly(table + " … テーブルが存在しない");
    }

    @ParameterizedTest(name = "空列集合 [{index}] {0}")
    @ValueSource(strings = {"content_reports", "content_reports_archive"})
    @Order(2)
    void cmp0012_片側の空列集合を合格にしない(String table) {
        Map<String, Set<String>> schema = archiveColumnFixture();
        schema.get(table).clear();

        assertThat(archiveColumnViolations(schema)).containsExactly(table + " … 列集合が空");
    }

    @Test
    @Order(2)
    void cmp0012_archiveのsender_typeはNOT_NULLでDEFAULTを持たない() throws Exception {
        migrateFromScratch();
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            assertThat(senderTypeDefinition(conn)).isEqualTo("varchar|20|NO|null");
            // 新規保存では送信者種類を必須にする（DEFAULT で黙って埋めない）
            try (Statement st = conn.createStatement()) {
                org.junit.jupiter.api.Assertions.assertThrows(SQLException.class,
                        () -> st.executeUpdate(archiveInsertSql(null)));
            }
        }
    }

    /**
     * 既存値の保持・途中再開（既に列がある状態で migration を再実行）・想定外定義の検出を、
     * 追加のコンテナや全 migration の再走行なしに、V262 の SQL だけを同じスキーマへ再実行して確かめる。
     */
    @Test
    @Order(2)
    void cmp0012_archiveのsender_type追加は再実行で既存値を保持し想定外定義を検出する() throws Exception {
        migrateFromScratch();
        String script = new String(new PathMatchingResourcePatternResolver()
                .getResources("classpath*:db/migration/V262.*__add_sender_type_to_direct_mail_logs_archive.sql")[0]
                .getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        List<String> statements = new ArrayList<>();
        StringBuilder body = new StringBuilder();
        for (String line : script.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                body.append(line).append('\n');
            }
        }
        for (String part : body.toString().split(";")) {
            if (!part.isBlank()) {
                statements.add(part.trim());
            }
        }
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement st = conn.createStatement()) {
            try {
                st.executeUpdate(archiveInsertSql("SYSTEM_AD"));
                st.executeUpdate(archiveInsertSql("unknown"));
                // 再実行しても定義・既存値（大文字小文字を含む）は変わらない
                for (String sql : statements) {
                    st.execute(sql);
                }
                assertThat(senderTypeDefinition(conn)).isEqualTo("varchar|20|NO|null");
                try (ResultSet rs = st.executeQuery(
                        "SELECT sender_type FROM direct_mail_logs_archive WHERE subject = 'cmp0012-seed' ORDER BY id")) {
                    List<String> values = new ArrayList<>();
                    while (rs.next()) {
                        values.add(rs.getString(1));
                    }
                    assertThat(values).containsExactly("SYSTEM_AD", "unknown");
                }
                // 想定外の NULL 可否は握りつぶさず失敗する
                st.execute("ALTER TABLE direct_mail_logs_archive MODIFY COLUMN sender_type VARCHAR(20) NULL");
                org.junit.jupiter.api.Assertions.assertThrows(SQLException.class, () -> {
                    for (String sql : statements) {
                        st.execute(sql);
                    }
                });
                // 後始末（検出で中断しても一時表が残らないよう接続を閉じる前に落とす）
                st.execute("DROP TEMPORARY TABLE IF EXISTS cmp0012_sender_type_guard");
                st.execute("ALTER TABLE direct_mail_logs_archive MODIFY COLUMN sender_type VARCHAR(20) NOT NULL");
            } finally {
                st.executeUpdate("DELETE FROM direct_mail_logs_archive WHERE subject = 'cmp0012-seed'");
                st.execute("DROP TEMPORARY TABLE IF EXISTS cmp0012_sender_type_guard");
                st.execute("ALTER TABLE direct_mail_logs_archive MODIFY COLUMN sender_type VARCHAR(20) NOT NULL");
            }
        }
    }

    private static String senderTypeDefinition(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE, COLUMN_DEFAULT "
                     + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                     + "AND TABLE_NAME = 'direct_mail_logs_archive' AND COLUMN_NAME = 'sender_type'")) {
            assertThat(rs.next()).as("direct_mail_logs_archive.sender_type が存在すること").isTrue();
            return rs.getString(1) + "|" + rs.getLong(2) + "|" + rs.getString(3) + "|" + rs.getString(4);
        }
    }

    private static String archiveInsertSql(String senderType) {
        return "INSERT INTO direct_mail_logs_archive (scope_type, scope_id, sender_id, "
                + (senderType == null ? "" : "sender_type, ")
                + "subject, body_markdown, body_html, recipient_type, archived_at) VALUES ('TEAM', 1, 1, "
                + (senderType == null ? "" : "'" + senderType + "', ")
                + "'cmp0012-seed', 'm', 'h', 'ALL', NOW())";
    }

    /**
     * F10.1とF09.6が同一スキーマと定めた4組の列存在だけを検査する。
     * 表の欠落や空集合を合格にせず、archive専用列は許容する。
     */
    static List<String> archiveColumnViolations(Map<String, Set<String>> schema) {
        List<String> violations = new ArrayList<>();
        for (String sourceTable : List.of("content_reports", "report_actions",
                "direct_mail_logs", "direct_mail_recipients")) {
            String archiveTable = sourceTable + "_archive";
            boolean invalidTable = false;
            for (String table : List.of(sourceTable, archiveTable)) {
                Set<String> columns = schema.get(table);
                if (columns == null) {
                    violations.add(table + " … テーブルが存在しない");
                    invalidTable = true;
                } else if (columns.isEmpty()) {
                    violations.add(table + " … 列集合が空");
                    invalidTable = true;
                }
            }
            if (invalidTable) {
                continue;
            }
            Set<String> archiveColumns = schema.get(archiveTable);
            schema.get(sourceTable).stream()
                    .filter(column -> !archiveColumns.contains(column))
                    .sorted()
                    .forEach(column -> violations.add(sourceTable + " -> " + archiveTable + "." + column));
        }
        return violations;
    }

    /** 他の組の欠落で対照が失敗しないよう、常に4組全部を備えた変更可能な検体を返す。 */
    private static Map<String, Set<String>> archiveColumnFixture() {
        Map<String, Set<String>> sourceColumns = Map.of(
                "content_reports", Set.of("id", "content_hidden"),
                "report_actions", Set.of("id", "note"),
                "direct_mail_logs", Set.of("id", "body_html"),
                "direct_mail_recipients", Set.of("id", "status"));
        Map<String, Set<String>> schema = new HashMap<>();
        sourceColumns.forEach((table, columns) -> {
            schema.put(table, new HashSet<>(columns));
            schema.put(table + "_archive", new HashSet<>(columns));
        });
        return schema;
    }

    /**
     * <b>{@code shift_budget_allocations} の一意性が実 DB 上に残っていることを検証する。</b>
     *
     * <p>Entity から {@code @UniqueConstraint}（生成カラム参照）を撤去した是正（2026-09-09）により、
     * この表の一意性は <b>Flyway の関数インデックス {@code uq_sba_scope_category_period} だけ</b>が
     * DB 側の担保となった。Entity には表現手段が無いため、誰かが移行から
     * この索引を落としても Java 側では何も壊れず、
     * 「同一スコープの割当が二重に作られる」事故が静かに発生しうる。
     * そこで実スキーマ上に UNIQUE 索引が存在し、NULL-safe 化の COALESCE 式を
     * 7 要素すべてについて持つことを直接検査する。</p>
     *
     * <p>アプリ層の重複防止（{@code ShiftBudgetAllocationService.findLiveByScope} の
     * {@code SELECT ... FOR UPDATE}）は併存する二重化であり、本索引の代替ではない。</p>
     */
    @Test
    @Order(3)
    @DisplayName("shift_budget_allocations の一意性が関数インデックスで担保されている")
    void shift_budget_allocationsの一意性が関数インデックスで担保されている() throws Exception {
        // given: Flyway 実スキーマ（単独実行にも耐えるよう冪等に再適用）
        migrateFromScratch();

        String createTable;
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             java.sql.Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SHOW CREATE TABLE shift_budget_allocations")) {
            assertThat(rs.next()).as("shift_budget_allocations が存在すること").isTrue();
            createTable = rs.getString(2);
        }

        // 式インデックスは SHOW CREATE TABLE 上で改行・空白が入りうるため、空白を潰して比較する
        String normalized = createTable.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);

        assertThat(normalized)
                .as("UNIQUE 索引 uq_sba_scope_category_period が存在すること（DDL: %s）", createTable)
                .contains("uniquekey`uq_sba_scope_category_period`");
        assertThat(normalized)
                .as("team_id の NULL-safe 化（COALESCE 番兵値）が索引に含まれること（DDL: %s）", createTable)
                .contains("coalesce(`team_id`,0)");
        assertThat(normalized)
                .as("project_id の NULL-safe 化が索引に含まれること（DDL: %s）", createTable)
                .contains("coalesce(`project_id`,0)");
        assertThat(normalized)
                .as("deleted_at の NULL-safe 化が索引に含まれること（DDL: %s）", createTable)
                .contains("coalesce(`deleted_at`,");
    }

    // ==================================================================
    // 凍結台帳 22 列の返済 migration（V230・CMP-260924-0010）の番人
    // 既存データ経路の検査は migrate 中の Callback（UnpaidDriftRepaymentFixture）が行い、
    // ここでは AC ごとにその結果を報告する。最終スキーマを要する検査はここで直接行う。
    // ==================================================================

    @Test
    @Order(10)
    @DisplayName("返済AC-3: 返済22列の型・長さ・NULL可否がEntityマッピングと整合する")
    void 返済列の型と長さとNULL可否がEntityと整合する() throws Exception {
        migrateFromScratch();
        try (Connection conn = connect()) {
            assertThat(UnpaidDriftRepaymentFixture.columnDefinitionViolations(conn))
                    .as("返済 22 列の定義違反").isEmpty();
        }
    }

    @Test
    @Order(11)
    @DisplayName("返済AC-4: 既存行の updated_at は created_at から・出欠の created_at は recorded_at から・proxy_votes は voted_at から埋め戻される")
    void 返済migrationで既存行の新列が元の日時列から埋め戻される() throws Throwable {
        migrateFromScratch();
        UnpaidDriftRepaymentFixture.assertPassed("AC-4");
    }

    @Test
    @Order(12)
    @DisplayName("返済AC-5a: 途中まで列が足された状態から完遂し、V230 の3本を再実行しても成功して列定義と値が変わらない")
    void 返済migrationは途中状態からも再実行でも完遂する() throws Throwable {
        migrateFromScratch();
        UnpaidDriftRepaymentFixture.assertPassed("AC-5a");
    }

    @Test
    @Order(13)
    @DisplayName("返済AC-5b: 途中状態で既に在った列の番兵値は返済 migration で上書きされない")
    void 返済migrationは既に在った列の値を上書きしない() throws Throwable {
        migrateFromScratch();
        UnpaidDriftRepaymentFixture.assertPassed("AC-5b");
    }

    @Test
    @Order(14)
    @DisplayName("返済AC-6: committee_distribution_logs を Entity で保存→取得でき、更新で updated_at が進む")
    void 委員会伝達ログをEntityで保存取得更新できる() throws Exception {
        migrateFromScratch();
        // 構造: updated_at を書き込み不可にしていた回避策（@AttributeOverride）が撤去されていること
        assertThat(CommitteeDistributionLogEntity.class.getAnnotation(AttributeOverrides.class))
                .as("CommitteeDistributionLogEntity に @AttributeOverrides が残っていないこと").isNull();
        assertThat(CommitteeDistributionLogEntity.class.getAnnotation(AttributeOverride.class))
                .as("CommitteeDistributionLogEntity に @AttributeOverride が残っていないこと").isNull();

        try (SessionFactory sf = sessionFactory(CommitteeDistributionLogEntity.class)) {
            Long id;
            try (Session s = sf.openSession()) {
                s.beginTransaction();
                CommitteeDistributionLogEntity log = CommitteeDistributionLogEntity.builder()
                        .committeeId(1L)
                        .contentType("CUSTOM_MESSAGE")
                        .customTitle("返済検証")
                        .targetScope(DistributionScope.COMMITTEE_ONLY)
                        .announcementEnabled(false)
                        .confirmationMode(ConfirmationMode.NONE)
                        .createdBy(1L)
                        .build();
                s.persist(log);
                s.getTransaction().commit();
                id = log.getId();
            }
            assertThat(id).isNotNull();

            LocalDateTime firstUpdatedAt;
            try (Session s = sf.openSession()) {
                CommitteeDistributionLogEntity found = s.find(CommitteeDistributionLogEntity.class, id);
                assertThat(found).as("findById で取得できること").isNotNull();
                assertThat(found.getUpdatedAt()).as("updated_at が読めること").isNotNull();
                firstUpdatedAt = found.getUpdatedAt();
            }
            try (Connection conn = connect()) {
                assertThat(UnpaidDriftRepaymentFixture.queryLong(conn,
                        "SELECT COUNT(*) FROM committee_distribution_logs WHERE id = " + id
                                + " AND updated_at = created_at"))
                        .as("保存時に Entity が updated_at を created_at と同じ値で書き込むこと").isEqualTo(1L);
            }

            Thread.sleep(1_500); // DATETIME は秒精度のため 1 秒以上空ける

            try (Session s = sf.openSession()) {
                s.beginTransaction();
                s.find(CommitteeDistributionLogEntity.class, id).applyGeneratedIds("[1]", null);
                s.getTransaction().commit();
            }
            try (Session s = sf.openSession()) {
                CommitteeDistributionLogEntity found = s.find(CommitteeDistributionLogEntity.class, id);
                assertThat(found.getAnnouncementFeedIds()).isEqualTo("[1]");
                assertThat(found.getUpdatedAt()).as("更新で updated_at が進むこと").isAfter(firstUpdatedAt);
            }
        }
    }

    @Test
    @Order(15)
    @DisplayName("返済AC-7a: 本人スキップは skipped_at だけを保存し skip_reason / skipped_by は null")
    void 本人スキップはskipped_atのみ保存される() throws Exception {
        migrateFromScratch();
        try (SessionFactory sf = sessionFactory(CirculationRecipientEntity.class)) {
            Long id = persistRecipient(sf, 800_701L);
            try (Session s = sf.openSession()) {
                s.beginTransaction();
                s.find(CirculationRecipientEntity.class, id).skip();
                s.getTransaction().commit();
            }
            try (Session s = sf.openSession()) {
                CirculationRecipientEntity r = s.find(CirculationRecipientEntity.class, id);
                assertThat(r.getStatus()).isEqualTo(RecipientStatus.SKIPPED);
                assertThat(r.getSkippedAt()).as("skipped_at が保存されること").isNotNull();
                assertThat(r.getSkipReason()).as("本人スキップは skip_reason が null").isNull();
                assertThat(r.getSkippedBy()).as("本人スキップは skipped_by が null").isNull();
            }
        }
    }

    @Test
    @Order(16)
    @DisplayName("返済AC-7b: 管理者スキップは skip_reason / skipped_by / skipped_at の3列すべてを保存する")
    void 管理者スキップは3列すべて保存される() throws Exception {
        migrateFromScratch();
        try (SessionFactory sf = sessionFactory(CirculationRecipientEntity.class)) {
            Long id = persistRecipient(sf, 800_702L);
            try (Session s = sf.openSession()) {
                s.beginTransaction();
                s.find(CirculationRecipientEntity.class, id).adminSkip(1L, "長期不在のため");
                s.getTransaction().commit();
            }
            try (Session s = sf.openSession()) {
                CirculationRecipientEntity r = s.find(CirculationRecipientEntity.class, id);
                assertThat(r.getStatus()).isEqualTo(RecipientStatus.SKIPPED);
                assertThat(r.getSkipReason()).isEqualTo("長期不在のため");
                assertThat(r.getSkippedBy()).isEqualTo(1L);
                assertThat(r.getSkippedAt()).isNotNull();
            }
        }
    }

    @Test
    @Order(17)
    @DisplayName("返済AC-7c: 返済前から在る回覧受信者行の skip 系3列は null のまま、Entity でも読める")
    void 既存の回覧受信者行はskip系3列がnullのまま読める() throws Throwable {
        migrateFromScratch();
        // V230 適用直後に、返済前にシードした行で検査済み（シード行は検査後に削除される）
        UnpaidDriftRepaymentFixture.assertPassed("AC-7c");

        // 最終スキーマでも、返済前の列だけで書かれた行（skip 系 3 列を知らない INSERT）を Entity で読める
        long id;
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            st.execute("SET FOREIGN_KEY_CHECKS = 0");
            st.executeUpdate("INSERT INTO circulation_recipients (document_id, user_id, sort_order, status, "
                    + "tilt_angle, is_flipped) VALUES (800703, 1, 0, 'PENDING', 0, 0)");
            id = UnpaidDriftRepaymentFixture.queryLong(conn,
                    "SELECT id FROM circulation_recipients WHERE document_id = 800703");
        }
        try (SessionFactory sf = sessionFactory(CirculationRecipientEntity.class);
             Session s = sf.openSession()) {
            CirculationRecipientEntity r = s.find(CirculationRecipientEntity.class, id);
            assertThat(r).as("既存形の行を Entity で読めること").isNotNull();
            assertThat(r.getSkipReason()).isNull();
            assertThat(r.getSkippedBy()).isNull();
            assertThat(r.getSkippedAt()).isNull();
        }
    }

    @Test
    @Order(18)
    @DisplayName("返済AC-8: proxy_votes / daily_attendance_records / tournament_entry_members / tournament_entry_template_members に Entity と同じ列で INSERT・SELECT できる")
    void 返済対象テーブルにEntityと同じ列でINSERTとSELECTができる() throws Exception {
        migrateFromScratch();
        String ts = "2024-05-06 07:08:09";
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            st.execute("SET FOREIGN_KEY_CHECKS = 0");

            st.executeUpdate("INSERT INTO proxy_votes (motion_id, user_id, vote_type, is_proxy_vote, delegation_id, "
                    + "voted_at, created_at, updated_at) VALUES (800801, 1, 'APPROVE', 0, NULL, "
                    + "'" + ts + "', '" + ts + "', '" + ts + "')");
            assertThat(UnpaidDriftRepaymentFixture.queryLong(conn, "SELECT COUNT(*) FROM proxy_votes "
                    + "WHERE motion_id = 800801 AND created_at = '" + ts + "' AND updated_at = '" + ts + "'"))
                    .isEqualTo(1L);

            st.executeUpdate("INSERT INTO daily_attendance_records (team_id, student_user_id, attendance_date, status, "
                    + "recorded_by, recorded_at, created_at, updated_at) VALUES (800802, 1, '2024-05-06', 'ATTENDING', 1, "
                    + "'" + ts + "', '" + ts + "', '" + ts + "')");
            assertThat(UnpaidDriftRepaymentFixture.queryLong(conn, "SELECT COUNT(*) FROM daily_attendance_records "
                    + "WHERE team_id = 800802 AND created_at = '" + ts + "' AND updated_at = '" + ts + "'"))
                    .isEqualTo(1L);

            String memberNumber = "M".repeat(50); // Entity の length=50 いっぱい
            // 主キー・外部キー列は V234（CMP-260929-0654）で BINARY(16) になったため UUID_TO_BIN で入れる
            String temId = "00000000-0000-7000-8000-0000000ac801";
            String tetmId = "00000000-0000-7000-8000-0000000ac802";
            String tetmDefaultId = "00000000-0000-7000-8000-0000000ac803";
            String templateId = "00000000-0000-7000-8000-0000000ac804";
            st.executeUpdate("INSERT INTO tournament_entry_members (id, participant_id, user_id, member_number, "
                    + "sort_order, created_at, updated_at) VALUES (UUID_TO_BIN('" + temId + "'), 800803, 1, '"
                    + memberNumber + "', 0, '" + ts + "', '" + ts + "')");
            assertThat(UnpaidDriftRepaymentFixture.queryString(conn,
                    "SELECT member_number FROM tournament_entry_members WHERE id = UUID_TO_BIN('" + temId + "')"))
                    .isEqualTo(memberNumber);

            st.executeUpdate("INSERT INTO tournament_entry_template_members (id, template_id, user_id, sort_order, "
                    + "created_at, updated_at) VALUES (UUID_TO_BIN('" + tetmId + "'), UUID_TO_BIN('" + templateId
                    + "'), 1, 0, '" + ts + "', '" + ts + "')");
            assertThat(UnpaidDriftRepaymentFixture.queryLong(conn, "SELECT COUNT(*) FROM "
                    + "tournament_entry_template_members WHERE id = UUID_TO_BIN('" + tetmId + "') "
                    + "AND created_at = '" + ts + "' AND updated_at = '" + ts + "'")).isEqualTo(1L);

            // 日時を省略した INSERT でも DEFAULT で埋まる（Entity を経由しない経路の保険）
            st.executeUpdate("INSERT INTO tournament_entry_template_members (id, template_id, user_id, sort_order) "
                    + "VALUES (UUID_TO_BIN('" + tetmDefaultId + "'), UUID_TO_BIN('" + templateId + "'), 2, 0)");
            assertThat(UnpaidDriftRepaymentFixture.queryLong(conn, "SELECT COUNT(*) FROM "
                    + "tournament_entry_template_members WHERE id = UUID_TO_BIN('" + tetmDefaultId + "') "
                    + "AND created_at IS NOT NULL AND updated_at IS NOT NULL")).isEqualTo(1L);
        }
    }

    // ==================================================================
    // CMP-260930-2313: VARCHAR 長 guard の比較単位テスト
    // ==================================================================
    @Test
    @DisplayName("CMP-260930-2313: 宣言長より短い実VARCHARを検出する")
    void varcharLengthGuardは宣言長より短い実DB長を違反にする() {
        Column column = new Column("fixture_column");
        column.setLength(10L);

        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "varchar(9)"))
                .as("Entity宣言長10より短い実VARCHAR長9は違反")
                .isEqualTo("fixture_table.fixture_column … Entity effective VARCHAR length 10 / DB VARCHAR length 9");
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "varchar(10)"))
                .as("同じ長さは違反でない")
                .isNull();
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "varchar(11)"))
                .as("DB側が長い場合は違反でない")
                .isNull();
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "char(10)"))
                .as("実DBがVARCHARでない列は対象外")
                .isNull();
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "text"))
                .as("TEXT列は対象外")
                .isNull();
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "enum('a','b')"))
                .as("ENUM列は対象外")
                .isNull();
        Column unknownLength = new Column("fixture_column");
        unknownLength.setLength((Long) null);
        assertThat(varcharLengthViolation("fixture_table.fixture_column", unknownLength, "varchar(10)"))
                .as("VARCHAR列のEntity length nullはkey付き診断")
                .isEqualTo("fixture_table.fixture_column … Entity effective VARCHAR length が未解決 (null)");
        Column nonPositiveLength = new Column("fixture_column");
        nonPositiveLength.setLength(0L);
        assertThat(varcharLengthViolation("fixture_table.fixture_column", nonPositiveLength, "varchar(10)"))
                .as("VARCHAR列のEntity長0はkey付き診断")
                .isEqualTo("fixture_table.fixture_column … Entity effective VARCHAR length が未解決 (0)");
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "varchar(?)"))
                .as("不正なVARCHAR表記はkey付き診断")
                .isEqualTo("fixture_table.fixture_column … DB COLUMN_TYPE を解釈できない (varchar(?))");
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "varchar(0)"))
                .as("0長のVARCHARはkey付き診断")
                .isEqualTo("fixture_table.fixture_column … DB VARCHAR 長が不正 (0)");
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, null))
                .as("型未取得はkey付き診断")
                .isEqualTo("fixture_table.fixture_column … DB COLUMN_TYPE が未取得");
        assertThat(varcharLengthViolation("fixture_table.fixture_column", column, "  "))
                .as("空の型はkey付き診断")
                .isEqualTo("fixture_table.fixture_column … DB COLUMN_TYPE が未取得");
    }

    @Test
    @DisplayName("CMP-260930-2313: 実bootの暗黙String長はMySQL実効255で比較する")
    void varcharLengthGuardは実bootの暗黙Stringを実効長で比較する() {
        StandardServiceRegistry registry = varcharLengthFixtureRegistry();
        try {
            Metadata metadata = varcharLengthFixtureMetadata(registry);
            Column column = varcharLengthFixtureColumn(metadata, "implicit_value");
            assertThat(column.getLength()).as("暗黙Stringのraw lengthは未設定").isNull();
            assertThat(column.getColumnSize(new MySQLDialect(), metadata).getLength())
                    .as("Hibernateの型とMySQL方言が解決する暗黙長").isEqualTo(255L);
            org.assertj.core.api.SoftAssertions.assertSoftly(softly -> {
                softly.assertThat(varcharLengthViolation("varchar_length_fixture.implicit_value", column, "varchar(255)", metadata))
                        .as("実効長と同じDB255は正常").isNull();
                softly.assertThat(varcharLengthViolation("varchar_length_fixture.implicit_value", column, "varchar(254)", metadata))
                        .as("実効長より1短いDB254はkey付き違反")
                        .isEqualTo("varchar_length_fixture.implicit_value … Entity effective VARCHAR length 255 / DB VARCHAR length 254");
            });
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    @Test
    @DisplayName("CMP-260930-2313: 実bootの明示VARCHAR宣言幅をraw既定長より優先する")
    void varcharLengthGuardは実bootの明示VARCHAR宣言幅を比較する() {
        StandardServiceRegistry registry = varcharLengthFixtureRegistry();
        try {
            Metadata metadata = varcharLengthFixtureMetadata(registry);
            Column column = varcharLengthFixtureColumn(metadata, "explicit_value");
            assertThat(column.getLength()).as("明示DDLでもraw lengthはJPA既定値").isEqualTo(255L);
            assertThat(column.getSqlType()).as("実bootが保持した明示DDL").isEqualTo("VARCHAR(10)");
            org.assertj.core.api.SoftAssertions.assertSoftly(softly -> {
                softly.assertThat(varcharLengthViolation("varchar_length_fixture.explicit_value", column, "varchar(10)", metadata))
                        .as("宣言したDB10は正常").isNull();
                softly.assertThat(varcharLengthViolation("varchar_length_fixture.explicit_value", column, "varchar(9)", metadata))
                        .as("宣言幅より1短いDB9はkey付き違反")
                        .isEqualTo("varchar_length_fixture.explicit_value … Entity effective VARCHAR length 10 / DB VARCHAR length 9");
            });
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    @Test
    @DisplayName("CMP-260930-2313: 実bootのreadonly生成列も明示VARCHAR幅で比較する")
    void varcharLengthGuardは実bootのreadonly生成列を明示幅で比較する() {
        StandardServiceRegistry registry = varcharLengthFixtureRegistry();
        try {
            Metadata metadata = varcharLengthFixtureMetadata(registry);
            Column column = varcharLengthFixtureColumn(metadata, "generated_value");
            Property property = metadata.getEntityBinding(VarcharLengthFixture.class.getName())
                    .getProperty("generatedValue");
            assertThat(property.isInsertable()).isFalse();
            assertThat(property.isUpdateable()).isFalse();
            assertThat(column.getLength()).as("readonly生成列もraw lengthはJPA既定値").isEqualTo(255L);
            assertThat(column.getSqlType()).as("生成式を含む実bootの明示DDL")
                    .isEqualTo("VARCHAR(100) GENERATED ALWAYS AS (trim(explicit_value)) STORED");
            org.assertj.core.api.SoftAssertions.assertSoftly(softly -> {
                softly.assertThat(varcharLengthViolation("varchar_length_fixture.generated_value", column, "varchar(100)", metadata))
                        .as("readonlyでも宣言したDB100は正常").isNull();
                softly.assertThat(varcharLengthViolation("varchar_length_fixture.generated_value", column, "varchar(99)", metadata))
                        .as("readonlyを一律skipせずDB99の不足を検出する")
                        .isEqualTo("varchar_length_fixture.generated_value … Entity effective VARCHAR length 100 / DB VARCHAR length 99");
            });
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    @Test
    @DisplayName("CMP-260930-2313: family attendanceのreason_detailは最大1000文字を暗号化保存して復号できる")
    void familyAttendanceReasonDetailは最大1000文字を暗号化保存して復号できる() throws Exception {
        migrateFromScratch();

        EncryptionService previousHolderValue = EncryptionServiceHolder.peek();
        EncryptionServiceHolder.set(new EncryptionService(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8),
                "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8)));
        try {
            try (SessionFactory sf = sessionFactory(FamilyAttendanceNoticeEntity.class)) {
                String shortValue = "欠席連絡";
                Long shortId = persistFamilyAttendanceNotice(sf, shortValue);
                String shortCiphertext = readFamilyAttendanceReasonCiphertext(shortId);
                assertThat(shortCiphertext)
                        .as("短いreason_detailも暗号文で保存される")
                        .isNotNull()
                        .isNotEqualTo(shortValue);
                assertThat(shortCiphertext.length())
                        .as("短い値は暗号形式の長さで保存される")
                        .isEqualTo(encryptedBase64Length(shortValue));
                assertThat(loadFamilyAttendanceReasonDetail(sf, shortId)).isEqualTo(shortValue);

                String maximumValue = "あ".repeat(1000);
                assertThat(maximumValue.length()).as("BMP文字数は1000").isEqualTo(1000);
                int maximumUtf8Bytes = maximumValue.getBytes(StandardCharsets.UTF_8).length;
                assertThat(maximumUtf8Bytes).as("UTF-8では3000 bytes").isEqualTo(3000);

                Long maximumId = persistFamilyAttendanceNotice(sf, maximumValue);
                String maximumCiphertext = readFamilyAttendanceReasonCiphertext(maximumId);
                assertThat(maximumCiphertext)
                        .as("保存値は暗号文であり平文ではない")
                        .isNotNull()
                        .isNotEqualTo(maximumValue);
                assertThat(maximumCiphertext.length())
                        .as("IV 12 bytes + GCM tag 16 bytes + UTF-8 3000 bytesをBase64化した4040文字")
                        .isEqualTo(4040);
                assertThat(maximumCiphertext.length()).isEqualTo(encryptedBase64Length(maximumValue));
                assertThat(loadFamilyAttendanceReasonDetail(sf, maximumId)).isEqualTo(maximumValue);
            }
        } finally {
            EncryptionServiceHolder.set(previousHolderValue);
        }
    }

    private static Long persistFamilyAttendanceNotice(SessionFactory sf, String reasonDetail) {
        try (Session session = sf.openSession()) {
            Transaction transaction = session.beginTransaction();
            FamilyAttendanceNoticeEntity notice = FamilyAttendanceNoticeEntity.builder()
                    .teamId(1L)
                    .studentUserId(1L)
                    .submitterUserId(1L)
                    .attendanceDate(java.time.LocalDate.of(2026, 11, 10))
                    .noticeType(FamilyNoticeType.ABSENCE)
                    .reasonDetail(reasonDetail)
                    .build();
            try {
                session.persist(notice);
                transaction.commit();
                return notice.getId();
            } catch (RuntimeException failure) {
                if (transaction.isActive()) {
                    try {
                        transaction.rollback();
                    } catch (RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                throw failure;
            }
        }
    }

    private static String readFamilyAttendanceReasonCiphertext(Long id) throws SQLException {
        try (Connection connection = connect();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT reason_detail FROM family_attendance_notices WHERE id = ?")) {
            statement.setLong(1, id);
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).as("保存済みfamily noticeが1件").isTrue();
                String ciphertext = result.getString(1);
                assertThat(result.next()).as("同じIDの行は1件").isFalse();
                return ciphertext;
            }
        }
    }

    private static String loadFamilyAttendanceReasonDetail(SessionFactory sf, Long id) {
        try (Session session = sf.openSession()) {
            FamilyAttendanceNoticeEntity notice = session.find(FamilyAttendanceNoticeEntity.class, id);
            assertThat(notice).as("別Sessionからfamily noticeを読み出せる").isNotNull();
            return notice.getReasonDetail();
        }
    }

    private static int encryptedBase64Length(String plainText) {
        int plainTextBytes = plainText.getBytes(StandardCharsets.UTF_8).length;
        return 4 * ((plainTextBytes + 12 + 16 + 2) / 3);
    }

    /** 接続先を設定せず、JDBC metadata取得も無効にしてMySQL方言だけを明示する。 */
    private static StandardServiceRegistry varcharLengthFixtureRegistry() {
        return new StandardServiceRegistryBuilder()
                .applySetting(AvailableSettings.DIALECT, MySQLDialect.class.getName())
                .applySetting(AvailableSettings.ALLOW_METADATA_ON_BOOT, false)
                .build();
    }

    /** 手製Columnではなく、検体だけを明示登録した実Hibernate bootのmetadataを用いる。 */
    private static Metadata varcharLengthFixtureMetadata(StandardServiceRegistry registry) {
        assertThat(isFromTestSourceSet(VarcharLengthFixture.class))
                .as("検体は本番全Entity走査から除外されるテストソースセットに置く").isTrue();
        return new MetadataSources(registry)
                .addAnnotatedClass(VarcharLengthFixture.class)
                .getMetadataBuilder()
                .applyPhysicalNamingStrategy(new CamelCaseToUnderscoresNamingStrategy())
                .applyImplicitNamingStrategy(new SpringImplicitNamingStrategy())
                .build();
    }

    /** 本番番人と同じNamespace→Table→Columnから検体列を取得する（別Value walkerは作らない）。 */
    private static Column varcharLengthFixtureColumn(Metadata metadata, String columnName) {
        List<Column> matches = new ArrayList<>();
        for (Namespace namespace : metadata.getDatabase().getNamespaces()) {
            for (org.hibernate.mapping.Table table : namespace.getTables()) {
                if (!table.isPhysicalTable() || !"varchar_length_fixture".equals(table.getName())) {
                    continue;
                }
                for (Column column : table.getColumns()) {
                    if (columnName.equals(column.getName())) {
                        matches.add(column);
                    }
                }
            }
        }
        assertThat(matches).as("実bootの検体列 %s が一意に存在する", columnName).hasSize(1);
        return matches.getFirst();
    }

    /** 本番scanには登録せず、上のmetadata構築だけに明示登録する検体。DDL実行や永続化はしない。 */
    @Entity
    @jakarta.persistence.Table(name = "varchar_length_fixture")
    private static class VarcharLengthFixture {
        @jakarta.persistence.Id
        Long id;

        String implicitValue;

        @jakarta.persistence.Column(columnDefinition = "VARCHAR(10)")
        String explicitValue;

        @jakarta.persistence.Column(
                columnDefinition = "VARCHAR(100) GENERATED ALWAYS AS (trim(explicit_value)) STORED",
                insertable = false, updatable = false)
        String generatedValue;
    }

    // ==================================================================
    // AC-7（CMP-260929-0654）: Entity の UUID 列の型と Flyway 実スキーマの列型の一致
    // ==================================================================

    /**
     * <b>Entity の UUID 型の列（主キーと外部キー）の DB 列型が、Hibernate が実際に書く表現と一致することを検証する。</b>
     *
     * <h2>守る不変条件</h2>
     * <p>{@link com.mannschaft.app.common.entity.UuidV7Entity} 系は Hibernate 標準の BINARY 表現（16 バイト）で書くため
     * DDL は {@code BINARY(16)} でなければならない。{@code UuidV7CharEntity} 系（{@code @JdbcTypeCode(CHAR)}）は
     * 36 文字の文字列で書くため {@code CHAR(36)} が正である。食い違うと保存・取得のたびに
     * {@code Incorrect string value} / {@code Data too long} で落ちる。
     * {@code ddl-auto=create} のテスト環境は Entity から DDL を生成するため、この食い違いは原理的に見えず、
     * 大会エントリー系 5 表 6 列（CMP-260929-0654）が長く残っていた。</p>
     *
     * <p><b>期待型の決め方</b>: 列の {@code columnDefinition} ではなく、Hibernate が UUID を書き込む際の
     * JDBC 型（{@code @JdbcTypeCode}）で決める。{@code columnDefinition = "CHAR(36)"} だけを付けて
     * JDBC 型を CHAR にし忘れた Entity は、DDL と columnDefinition が一致しても実行時に壊れるため、
     * それを見逃さないためである。</p>
     *
     * <p><b>凍結台帳（例外リスト）は作らない。</b>違反は migration か Entity を直して 0 にすること。</p>
     */
    @Test
    @Order(20)
    @DisplayName("AC-7: 全EntityのUUID列（主キー・外部キー）の型がFlyway実スキーマの binary(16) / char(36) と一致する")
    void 全EntityのUUID列の型がFlywayスキーマと一致する() throws Exception {
        migrateFromScratch();
        Map<String, Map<String, String>> actualTypes = readActualColumnTypes();

        StandardServiceRegistry registry = buildServiceRegistry();
        try {
            Metadata metadata = buildHibernateMetadata(registry);
            List<String> violations = uuidColumnTypeViolations(metadata, actualTypes);
            if (!violations.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                sb.append("Entity の UUID 列と Flyway 実スキーマの列型が一致しません。\n")
                  .append("UuidV7Entity 系は binary(16)、UuidV7CharEntity 系（@JdbcTypeCode(CHAR)）は char(36) が正です。\n")
                  .append("対処は migration で列型を直す（V234 が手本。UUID_TO_BIN で既存行を保持する）か、\n")
                  .append("Entity の基底クラスを DDL に合わせること。この番人に例外を足して黙らせてはなりません。\n")
                  .append("違反一覧:\n");
                violations.stream().sorted().forEach(v -> sb.append("  ✗ ").append(v).append('\n'));
                fail(sb.toString());
            }
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    /**
     * M01: 採用済み Registry DDL の現契約を固定する characterization test。
     * 初回から green になり得る。全体起動や公式 UUID の採番方式は別試験の責務とし、
     * 本番マッピング走査の対象外であるライブラリ所有表も実 Flyway の列定義で検証する。
     */
    @Test
    @Order(20)
    @DisplayName("M01: Registry 2表の列型・精度・照合順序が正式Flyway実スキーマで成立する")
    void moduleEventRegistryの2表と列定義がFlywayスキーマと一致する() throws SQLException {
        migrateFromScratch();
        assertThat(readActualSchema().get("event_publication"))
                .as("公式 Registry は採用版の六列だけを持つ")
                .containsExactlyInAnyOrder("completion_date", "publication_date", "id",
                        "event_type", "listener_id", "serialized_event");
        try (Connection conn = connect()) {
            for (String table : List.of("event_publication", "event_publication_attempts")) {
                try (var statement = conn.prepareStatement("SELECT TABLE_COLLATION FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
                    statement.setString(1, table);
                    try (ResultSet row = statement.executeQuery()) {
                        assertThat(row.next()).as("%s が実在する", table).isTrue();
                        assertThat(row.getString(1)).as("%s の照合順序", table).isEqualTo("utf8mb4_0900_ai_ci");
                        assertThat(row.next()).isFalse();
                    }
                }
            }
            assertModuleEventColumn(conn, "event_publication", "id", "binary", "binary(16)", 16, false);
            assertModuleEventColumn(conn, "event_publication", "completion_date", "datetime", "datetime(6)", null, true);
            assertModuleEventColumn(conn, "event_publication", "publication_date", "datetime", "datetime(6)", null, false);
            for (String column : List.of("event_type", "listener_id", "serialized_event")) {
                assertModuleEventColumn(conn, "event_publication", column, "varchar", "varchar(255)", 255, false);
            }
            for (String column : List.of("id", "publication_id", "claim_token", "operation_id", "episode_id")) {
                assertModuleEventColumn(conn, "event_publication_attempts", column, "binary", "binary(16)", 16,
                        column.equals("operation_id") || column.equals("episode_id"));
            }
            for (String column : List.of("last_attempt_at", "lease_until", "quarantined_at", "created_at", "updated_at")) {
                assertModuleEventColumn(conn, "event_publication_attempts", column, "datetime", "datetime(6)", null,
                        !column.equals("created_at") && !column.equals("updated_at"));
            }
            assertModuleEventColumn(conn, "event_publication_attempts", "status", "varchar", "varchar(32)", 32, false);
            assertModuleEventColumn(conn, "event_publication_attempts", "failure_code", "varchar", "varchar(64)", 64, true);
            assertModuleEventColumn(conn, "event_publication_attempts", "resolver_key", "varchar", "varchar(100)", 100, true);
            assertModuleEventColumn(conn, "event_publication_attempts", "scope_type", "varchar", "varchar(16)", 16, true);
        }
    }

    /** M01 の列契約。期待値は V260（L1-M 新設 migration）の採用済み定義と DB 設計原則8に対応する。 */
    private static void assertModuleEventColumn(Connection conn, String table, String column,
            String dataType, String columnType, Integer length, boolean nullable) throws SQLException {
        try (var statement = conn.prepareStatement("SELECT DATA_TYPE, COLUMN_TYPE, CHARACTER_MAXIMUM_LENGTH, "
                + "IS_NULLABLE, DATETIME_PRECISION, CHARACTER_SET_NAME, COLLATION_NAME "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?")) {
            statement.setString(1, table);
            statement.setString(2, column);
            try (ResultSet row = statement.executeQuery()) {
                assertThat(row.next()).as("%s.%s が実在する", table, column).isTrue();
                assertThat(row.getString("DATA_TYPE")).as("%s.%s DATA_TYPE", table, column).isEqualTo(dataType);
                assertThat(row.getString("COLUMN_TYPE")).as("%s.%s COLUMN_TYPE", table, column).isEqualTo(columnType);
                assertThat(row.getObject("CHARACTER_MAXIMUM_LENGTH", Long.class))
                        .as("%s.%s 長さ", table, column).isEqualTo(length == null ? null : length.longValue());
                assertThat(row.getString("IS_NULLABLE")).as("%s.%s NULL可否", table, column)
                        .isEqualTo(nullable ? "YES" : "NO");
                if (dataType.equals("datetime")) {
                    assertThat(row.getInt("DATETIME_PRECISION")).as("%s.%s 日時精度", table, column).isEqualTo(6);
                }
                if (dataType.equals("varchar")) {
                    assertThat(row.getString("CHARACTER_SET_NAME")).as("%s.%s 文字セット", table, column).isEqualTo("utf8mb4");
                    assertThat(row.getString("COLLATION_NAME")).as("%s.%s 照合順序", table, column).isEqualTo("utf8mb4_0900_ai_ci");
                }
                assertThat(row.next()).isFalse();
            }
        }
    }

    /**
     * CMP-261208-0559: ブログ本文の入力上限（50000 字）を和文（3 バイト/字）でも保存できるよう、本文2列が MEDIUMTEXT である。
     * TEXT（65535 バイト）のままだと 21846 字を超える和文の作成・PUT・自動保存・リビジョン保存が 500 になる。
     * NOT NULL・文字セット・照合順序と、本文を含む FULLTEXT 索引は変えない。
     */
    @Test
    @Order(20)
    @DisplayName("CMP-261208-0559: blog_posts.body / blog_post_revisions.body が MEDIUMTEXT で和文 50000 字を保存できる")
    void ブログ本文2列はMEDIUMTEXTで和文50000字を保存できる() throws SQLException {
        migrateFromScratch();
        try (Connection conn = connect()) {
            for (String table : List.of("blog_posts", "blog_post_revisions")) {
                try (var statement = conn.prepareStatement("SELECT DATA_TYPE, IS_NULLABLE, CHARACTER_SET_NAME, "
                        + "COLLATION_NAME FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = 'body'")) {
                    statement.setString(1, table);
                    try (ResultSet row = statement.executeQuery()) {
                        assertThat(row.next()).as("%s.body が実在する", table).isTrue();
                        assertThat(row.getString("DATA_TYPE")).as("%s.body DATA_TYPE", table).isEqualTo("mediumtext");
                        assertThat(row.getString("IS_NULLABLE")).as("%s.body NULL可否", table).isEqualTo("NO");
                        assertThat(row.getString("CHARACTER_SET_NAME")).as("%s.body 文字セット", table)
                                .isEqualTo("utf8mb4");
                        assertThat(row.getString("COLLATION_NAME")).as("%s.body 照合順序", table)
                                .isEqualTo("utf8mb4_0900_ai_ci");
                    }
                }
            }
            List<String> fulltextColumns = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COLUMN_NAME, INDEX_TYPE FROM information_schema.STATISTICS "
                         + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'blog_posts' "
                         + "AND INDEX_NAME = 'ft_bp_title_body' ORDER BY SEQ_IN_INDEX")) {
                while (rs.next()) {
                    assertThat(rs.getString("INDEX_TYPE")).isEqualTo("FULLTEXT");
                    fulltextColumns.add(rs.getString("COLUMN_NAME"));
                }
            }
            assertThat(fulltextColumns).as("本文を含む FULLTEXT 索引は残る").containsExactly("title", "body");

            String body = "あ".repeat(50_000);
            try (Statement st = conn.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS = 0");
                st.executeUpdate("INSERT INTO blog_posts (id, user_id, title, slug, body, status, allow_comments, pinned, "
                        + "cross_post_to_timeline, created_at, updated_at) VALUES (9905590, 1, 't', 'cmp-0559', '"
                        + body + "', 'DRAFT', 0, 0, 0, UTC_TIMESTAMP(), UTC_TIMESTAMP())");
                st.executeUpdate("INSERT INTO blog_post_revisions (blog_post_id, revision_number, title, body) "
                        + "VALUES (9905590, 1, 't', '" + body + "')");
                try (ResultSet rs = st.executeQuery("SELECT CHAR_LENGTH(p.body), CHAR_LENGTH(r.body) FROM blog_posts p "
                        + "JOIN blog_post_revisions r ON r.blog_post_id = p.id WHERE p.id = 9905590")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).as("blog_posts.body の字数").isEqualTo(50_000);
                    assertThat(rs.getInt(2)).as("blog_post_revisions.body の字数").isEqualTo(50_000);
                }
                st.executeUpdate("DELETE FROM blog_post_revisions WHERE blog_post_id = 9905590");
                st.executeUpdate("DELETE FROM blog_posts WHERE id = 9905590");
                st.execute("SET FOREIGN_KEY_CHECKS = 1");
            }
        }
    }

    /**
     * 番人自身の検証（負のテスト）: 実スキーマの列型を食い違わせた入力を与えると、番人が違反を返すこと。
     * 「違反 0 件」が、検査が走っていない偽 green でないことを示す。
     */
    @Test
    @Order(21)
    @DisplayName("AC-7: 負のテスト: 列型を食い違わせると番人が違反を返す（UuidV7系がchar(36)・UuidV7CharEntity系がbinary(16)）")
    void UUID列型の番人は食い違いを検出する() throws Exception {
        migrateFromScratch();
        Map<String, Map<String, String>> actualTypes = readActualColumnTypes();
        assertThat(actualTypes.get("tournament_entry_members")).as("検査対象の表が実スキーマに在ること").isNotNull();
        assertThat(actualTypes.get("user_interest_tags")).isNotNull();

        StandardServiceRegistry registry = buildServiceRegistry();
        try {
            Metadata metadata = buildHibernateMetadata(registry);
            List<String> clean = uuidColumnTypeViolations(metadata, actualTypes);
            assertThat(clean).as("前提: 歪める前は違反 0 件").isEmpty();

            // (1) UuidV7Entity 系の主キー・外部キー列を char(36) だと偽る
            Map<String, Map<String, String>> tampered = deepCopy(actualTypes);
            tampered.get("tournament_entry_members").put("id", "char(36)");
            tampered.get("tournament_entry_template_members").put("template_id", "char(36)");
            tampered.get("user_interest_tags").put("id", "char(36)");
            assertThat(uuidColumnTypeViolations(metadata, tampered))
                    .as("binary(16) が正の列を char(36) にすると違反になる")
                    .anyMatch(v -> v.startsWith("tournament_entry_members.id "))
                    .anyMatch(v -> v.startsWith("tournament_entry_template_members.template_id "))
                    .anyMatch(v -> v.startsWith("user_interest_tags.id "));

            // (2) UuidV7CharEntity 系（char(36) が正）の主キーを binary(16) だと偽る
            String charTable = tableOfFirstCharUuidEntity(metadata);
            Map<String, Map<String, String>> tampered2 = deepCopy(actualTypes);
            tampered2.get(charTable).put("id", "binary(16)");
            assertThat(uuidColumnTypeViolations(metadata, tampered2))
                    .as("char(36) が正の列（%s.id）を binary(16) にすると違反になる", charTable)
                    .anyMatch(v -> v.startsWith(charTable + ".id "));

            // (3) 文字列型（varchar(36)）も「binary(16) か char(36)」以外として違反になる
            Map<String, Map<String, String>> tampered3 = deepCopy(actualTypes);
            tampered3.get("tournament_entry_templates").put("id", "varchar(36)");
            assertThat(uuidColumnTypeViolations(metadata, tampered3))
                    .anyMatch(v -> v.startsWith("tournament_entry_templates.id "));
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    /**
     * 負のテスト: 通常の所有側 {@code @OneToOne @JoinColumn} の FK 列も検査対象であること
     * （mappedBy 側は列を所有しないため誤検出しないこと）。
     */
    @Test
    @Order(22)
    @DisplayName("AC-7: 負のテスト: 所有側 @OneToOne @JoinColumn の FK 列の型ずれを検出し、mappedBy 側は誤検出しない")
    void 所有側OneToOneのFK列も検査される() {
        StandardServiceRegistry registry = buildServiceRegistry();
        try {
            Metadata metadata = new MetadataSources(registry)
                    .addAnnotatedClass(FakeO2oParent.class)
                    .addAnnotatedClass(FakeO2oChild.class)
                    .getMetadataBuilder()
                    .applyPhysicalNamingStrategy(new CamelCaseToUnderscoresNamingStrategy())
                    .applyImplicitNamingStrategy(new SpringImplicitNamingStrategy())
                    .build();

            Map<String, Map<String, String>> ok = new HashMap<>();
            ok.put("fake_o2o_parent", new HashMap<>(Map.of("id", "binary(16)")));
            ok.put("fake_o2o_child", new HashMap<>(Map.of("id", "binary(16)", "parent_id", "binary(16)")));
            assertThat(uuidColumnTypeViolations(metadata, ok)).as("型が揃っていれば違反 0 件").isEmpty();

            Map<String, Map<String, String>> bad = deepCopy(ok);
            bad.get("fake_o2o_child").put("parent_id", "char(36)");
            assertThat(uuidColumnTypeViolations(metadata, bad))
                    .as("所有側 OneToOne の FK 列（fake_o2o_child.parent_id）の型ずれを検出する")
                    .anyMatch(v -> v.startsWith("fake_o2o_child.parent_id "));
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    @Test
    @Order(23)
    @DisplayName("CMP-1456: 本人申請履歴の索引が正式Flywayでrequester・作成時刻降順・ID降順に作られる")
    void 本人申請履歴索引の列順と降順を確認する() throws SQLException {
        List<String> columns = new java.util.ArrayList<>();
        try (Connection conn = connect(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COLUMN_NAME, COLLATION FROM information_schema.STATISTICS "
                     + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'village_join_requests' "
                     + "AND INDEX_NAME = 'idx_vjr_requester_created_at_id' ORDER BY SEQ_IN_INDEX")) {
            while (rs.next()) {
                columns.add(rs.getString("COLUMN_NAME") + ":" + rs.getString("COLLATION"));
            }
        }
        assertThat(columns).containsExactly("requester_user_id:A", "created_at:D", "id:D");
    }

    /** 上記負のテスト用の検体（本番ソースセットではないため scanMappedClasses の対象外）。 */
    @jakarta.persistence.Entity
    @jakarta.persistence.Table(name = "fake_o2o_parent")
    static class FakeO2oParent extends com.mannschaft.app.common.entity.UuidV7Entity {
        /** mappedBy 側（FK 列を所有しない）。 */
        @jakarta.persistence.OneToOne(mappedBy = "parent")
        FakeO2oChild child;
    }

    @jakarta.persistence.Entity
    @jakarta.persistence.Table(name = "fake_o2o_child")
    static class FakeO2oChild extends com.mannschaft.app.common.entity.UuidV7Entity {
        /** 所有側（FK 列 parent_id を持つ）。 */
        @jakarta.persistence.OneToOne
        @jakarta.persistence.JoinColumn(name = "parent_id")
        FakeO2oParent parent;
    }

    /**
     * 全 Entity（主キー・基本属性・埋め込み・ToOne の外部キー・コレクション表）の UUID 型の列を走査し、
     * Hibernate が書き込む JDBC 型から期待される DB 列型（binary(16) / char(36)）と実スキーマを突き合わせる。
     */
    private static List<String> uuidColumnTypeViolations(Metadata metadata,
                                                         Map<String, Map<String, String>> actualTypes) {
        Set<String> violations = new java.util.TreeSet<>();
        for (PersistentClass pc : metadata.getEntityBindings()) {
            if (pc.getTable() == null || !pc.getTable().isPhysicalTable()) {
                continue;
            }
            checkUuidValue(metadata, pc.getIdentifier(), actualTypes, violations);
            for (Property property : pc.getProperties()) {
                checkUuidValue(metadata, property.getValue(), actualTypes, violations);
            }
        }
        for (org.hibernate.mapping.Collection collection : metadata.getCollectionBindings()) {
            if (collection.getCollectionTable() == null) {
                continue;
            }
            checkUuidValue(metadata, collection.getKey(), actualTypes, violations);
            checkUuidValue(metadata, collection.getElement(), actualTypes, violations);
        }
        return new ArrayList<>(violations);
    }

    private static void checkUuidValue(Metadata metadata, Value value,
                                       Map<String, Map<String, String>> actualTypes, Set<String> violations) {
        if (value == null) {
            return;
        }
        if (value instanceof Component component) {
            for (Property p : component.getProperties()) {
                checkUuidValue(metadata, p.getValue(), actualTypes, violations);
            }
            return;
        }
        Value typed = value;
        if (value instanceof ToOne toOne) {
            // 除外するのは「FK 列を所有しない側」だけ。Hibernate のマッピング上、org.hibernate.mapping.OneToOne は
            // mappedBy 側（列なし）と共有主キー（@MapsId / @PrimaryKeyJoinColumn。列は自身の主キーで検査済み）に限られる。
            // 通常の所有側 @OneToOne @JoinColumn は ManyToOne として表現され、FK 列をここで検査する。
            if (toOne instanceof org.hibernate.mapping.OneToOne || toOne.getReferencedEntityName() == null) {
                return;
            }
            PersistentClass target = metadata.getEntityBinding(toOne.getReferencedEntityName());
            if (target == null) {
                return;
            }
            typed = target.getIdentifier();
            if (typed instanceof Component) {
                return; // 複合主キーは UUID 単独列ではない
            }
        }
        String expected = expectedUuidColumnType(typed);
        if (expected == null) {
            return; // UUID 列ではない
        }
        String table = value.getTable() == null ? null : value.getTable().getName().toLowerCase(Locale.ROOT);
        if (table == null || !actualTypes.containsKey(table)) {
            return; // テーブルの存在は別の番人が守る
        }
        for (Selectable selectable : value.getSelectables()) {
            if (!(selectable instanceof Column column)) {
                continue;
            }
            String name = column.getName().toLowerCase(Locale.ROOT);
            String actual = actualTypes.get(table).get(name);
            if (actual == null) {
                continue; // 列の存在は別の番人が守る
            }
            if (!expected.equals(actual)) {
                violations.add(table + "." + name + " … 期待 " + expected + " / 実スキーマ " + actual);
            }
        }
    }

    /** UUID 型でなければ null。UUID なら Hibernate が書く JDBC 型から期待される DB 列型を返す。 */
    private static String expectedUuidColumnType(Value value) {
        if (value.getType() == null || value.getType().getReturnedClass() != java.util.UUID.class) {
            return null;
        }
        if (!(value.getType() instanceof BasicType<?> basic)) {
            return "?（BasicType ではない UUID 列）";
        }
        int code = basic.getJdbcType().getJdbcTypeCode();
        return switch (code) {
            case java.sql.Types.CHAR, java.sql.Types.VARCHAR, java.sql.Types.LONGVARCHAR -> "char(36)";
            case java.sql.Types.BINARY, java.sql.Types.VARBINARY, java.sql.Types.LONGVARBINARY,
                 org.hibernate.type.SqlTypes.UUID -> "binary(16)";
            default -> "?（JDBC 型コード " + code + "）";
        };
    }

    private static String tableOfFirstCharUuidEntity(Metadata metadata) {
        for (PersistentClass pc : metadata.getEntityBindings()) {
            if ("char(36)".equals(expectedUuidColumnType(pc.getIdentifier()))
                    && pc.getTable() != null && pc.getTable().isPhysicalTable()) {
                return pc.getTable().getName().toLowerCase(Locale.ROOT);
            }
        }
        throw new IllegalStateException("UuidV7CharEntity 系の Entity が 1 つも見つからない（負のテストの前提が崩れた）");
    }

    private static Map<String, Map<String, String>> deepCopy(Map<String, Map<String, String>> source) {
        Map<String, Map<String, String>> copy = new HashMap<>();
        source.forEach((table, columns) -> copy.put(table, new HashMap<>(columns)));
        return copy;
    }

    private static String varcharLengthViolation(String key, Column column, String actualColumnType) {
        return varcharLengthViolation(key, column, actualColumnType, null);
    }

    private static String varcharLengthViolation(String key, Column column, String actualColumnType,
                                                 Metadata metadata) {
        if (actualColumnType == null || actualColumnType.isBlank()) {
            return key + " … DB COLUMN_TYPE が未取得";
        }
        String normalizedType = actualColumnType.trim().toLowerCase(Locale.ROOT);
        if (!normalizedType.startsWith("varchar")) {
            return null;
        }

        Matcher matcher = MYSQL_VARCHAR_COLUMN_TYPE.matcher(normalizedType);
        if (!matcher.matches()) {
            return key + " … DB COLUMN_TYPE を解釈できない (" + normalizedType + ")";
        }
        long actualLength;
        try {
            actualLength = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            return key + " … DB COLUMN_TYPE を解釈できない (" + normalizedType + ")";
        }
        if (actualLength <= 0) {
            return key + " … DB VARCHAR 長が不正 (" + actualLength + ")";
        }
        if (column == null) {
            return key + " … Entity column が未取得";
        }
        Long entityLength = effectiveVarcharLength(column, metadata);
        if (entityLength == null || entityLength <= 0) {
            return key + " … Entity effective VARCHAR length が未解決 (" + entityLength + ")";
        }
        if (entityLength > actualLength) {
            return key + " … Entity effective VARCHAR length " + entityLength
                    + " / DB VARCHAR length " + actualLength;
        }
        return null;
    }

    /** 明示SQL型を優先し、その他はHibernate 6.6のDialect-aware Size解決値を使う。 */
    private static Long effectiveVarcharLength(Column column, Metadata metadata) {
        String sqlType = column.getSqlType();
        if (sqlType != null && !sqlType.isBlank()
                && sqlType.trim().toLowerCase(Locale.ROOT).startsWith("varchar")) {
            Matcher matcher = MAPPED_VARCHAR_SQL_TYPE.matcher(sqlType.trim());
            if (!matcher.find()) {
                return null;
            }
            try {
                return Long.parseLong(matcher.group(1));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (metadata != null) {
            try {
                return column.getColumnSize(metadata.getDatabase().getDialect(), metadata).getLength();
            } catch (RuntimeException e) {
                return null;
            }
        }
        return column.getLength();
    }
    /** テーブル名（小文字）→ 列名（小文字）→ COLUMN_TYPE（小文字。例: binary(16) / char(36)）。 */
    private static Map<String, Map<String, String>> readActualColumnTypes() throws SQLException {
        Map<String, Map<String, String>> types = new HashMap<>();
        try (Connection conn = connect(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE "
                     + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()")) {
            while (rs.next()) {
                types.computeIfAbsent(rs.getString(1).toLowerCase(Locale.ROOT), k -> new HashMap<>())
                        .put(rs.getString(2).toLowerCase(Locale.ROOT), rs.getString(3).toLowerCase(Locale.ROOT));
            }
        }
        return types;
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    @Test
    @Order(3)
    void シフトversionの旧UINT32既存行を全列保全してBIGINTへ移行する() throws Exception {
        migrateFromScratch();
        try (Connection connection = connect()) {
            SHIFT_VERSION_FIXTURE.assertUpgradeVerified(connection);
        }
    }

    @Test
    @Order(3)
    void シフトversionはBIGINT非負NOTNULLかつ省略時0である() throws Exception {
        migrateFromScratch();
        try (Connection connection = connect();
             SessionFactory factory = ShiftVersionBigintMigrationFixture.sessionFactory(
                     MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            ShiftVersionBigintMigrationFixture.assertDefinitionsAndConstraints(factory, connection);
        }
    }

    @Test
    @Order(3)
    void シフト4Entityは実Flywayスキーマの型validateと旧UINT32を越える更新に成功する() throws Exception {
        migrateFromScratch();
        try (Connection connection = connect();
             SessionFactory factory = ShiftVersionBigintMigrationFixture.sessionFactory(
                     MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            ShiftVersionBigintMigrationFixture.assertHibernateUpdates(factory, connection);
        }
    }

    @Test
    @Order(3)
    void シフトversionのLong上限更新失敗は全業務列をロールバックする() throws Exception {
        migrateFromScratch();
        try (Connection connection = connect();
             SessionFactory factory = ShiftVersionBigintMigrationFixture.sessionFactory(
                     MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            ShiftVersionBigintMigrationFixture.assertOverflowRollsBack(factory, connection);
        }
    }

    @Test
    @Order(3)
    void シフトversionを旧UINT32上限から増分後に古いwriterの更新を拒否する() throws Exception {
        migrateFromScratch();
        try (Connection connection = connect();
             SessionFactory factory = ShiftVersionBigintMigrationFixture.sessionFactory(
                     MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            ShiftVersionBigintMigrationFixture.assertStaleWriterRejected(factory, connection);
        }
    }

    @Test
    @Order(23)
    @DisplayName("CMP1243本人設定38親の最終owner索引とusers FK撤廃、4子の同domain CASCADEを確認する")
    void personalSettingsOwnershipAndChildForeignKeys() throws SQLException {
        migrateFromScratch();
        List<String> userOwnedTables = List.of(
                "dashboard_widget_settings", "dashboard_scope_tab_order", "chat_contact_folders", "my_scope_folders",
                "user_calendar_sync_settings", "user_quick_memo_settings", "notification_settings", "user_interest_tags",
                "shared_file_stars", "contact_request_blocks", "user_action_memo_settings", "action_memo_tags",
                "point_card_user_settings", "point_card_groups", "timeline_bookmarks", "search_saved_queries",
                "appearance_settings", "user_nav_settings", "gamification_user_settings", "user_reflection_settings",
                "personal_timetable_settings", "user_blog_settings", "chat_message_bookmarks", "kb_page_favorites",
                "user_mutes", "user_favorites", "scope_member_calendar_settings", "notification_preferences",
                "notification_type_preferences", "push_subscriptions", "user_calendar_layer_settings",
                "user_weather_locations", "inbox_item_states", "notification_labels", "inbox_label_links",
                "timetable_slot_user_note_fields", "seal_scope_defaults");
        try (Connection conn = connect()) {
            List<String> absentOwnerIndexes = new ArrayList<>();
            List<String> unexpectedUsersForeignKeys = new ArrayList<>();
            for (String table : userOwnedTables) {
                if (!hasLeadingIndex(conn, table, "user_id")) {
                    absentOwnerIndexes.add(table + ".user_id");
                }
                collectUsersForeignKeys(conn, table, unexpectedUsersForeignKeys);
            }
            for (String column : List.of("blocker_id", "blocked_id")) {
                if (!hasLeadingIndex(conn, "user_blocks", column)) {
                    absentOwnerIndexes.add("user_blocks." + column);
                }
            }
            if (!hasLeadingIndex(conn, "contact_request_blocks", "blocked_id")) {
                absentOwnerIndexes.add("contact_request_blocks.blocked_id");
            }
            collectUsersForeignKeys(conn, "user_blocks", unexpectedUsersForeignKeys);
            assertThat(absentOwnerIndexes).as("本人または削除対象の関係をowner列から探索できる最終索引").isEmpty();
            assertThat(unexpectedUsersForeignKeys).as("users実DELETEでアプリ強処理の欠落が隠れない最終schema").isEmpty();
            assertCascade(conn, "chat_contact_folder_items", "folder_id", "chat_contact_folders");
            assertCascade(conn, "my_scope_folder_items", "folder_id", "my_scope_folders");
            assertCascade(conn, "action_memo_tag_links", "tag_id", "action_memo_tags");
            assertCascade(conn, "point_card_group_items", "group_id", "point_card_groups");
        }
    }

    @Test
    @Order(24)
    @DisplayName("CMP1243実Flywayでuser実DELETE後の親残存とowner親DELETEによる4子0・別owner保持を実seedで証明する")
    void personalSettingsOwnerDeleteCascadesOnlyOwnedChildren() throws SQLException {
        migrateFromScratch();
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);
            try {
                PersonalSettingCascadeFixture target = seedSettingCascadeFixture(conn);
                PersonalSettingCascadeFixture other = seedSettingCascadeFixture(conn);
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM users WHERE id = " + target.userId());
                }
                assertThat(readCascadeCounts(conn, target).values()).as("user本体DELETEだけでは4親・4子は消えない")
                        .containsOnly(1L);
                try (Statement st = conn.createStatement()) {
                    // owner-domain DELETEが発行された場合の同domain FK金型だけを証明する。
                    // 実service/AFTER_COMMITとの接続はPersonalSettingsAccountPurgeITが担う。
                    for (String table : List.of("chat_contact_folders", "my_scope_folders", "action_memo_tags", "point_card_groups")) {
                        st.executeUpdate("DELETE FROM " + table + " WHERE user_id = " + target.userId());
                    }
                }
                assertThat(readCascadeCounts(conn, target).values()).as("本人の4親DELETE後、論理親の子も含めて0")
                        .containsOnly(0L);
                assertThat(readCascadeCounts(conn, other).values()).as("別ownerの4親・4子は保持").containsOnly(1L);
            } finally {
                // 本試練のseed/DELETEだけをrollbackし、同containerの他試練fixtureを変更しない。
                conn.rollback();
            }
        }
    }

    private static boolean hasLeadingIndex(Connection conn, String table, String column) throws SQLException {
        try (ResultSet indexes = conn.getMetaData().getIndexInfo(conn.getCatalog(), null, table, false, false)) {
            while (indexes.next()) {
                if (indexes.getInt("ORDINAL_POSITION") == 1 && column.equalsIgnoreCase(indexes.getString("COLUMN_NAME"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void collectUsersForeignKeys(Connection conn, String table, List<String> foreignKeys) throws SQLException {
        try (ResultSet keys = conn.getMetaData().getImportedKeys(conn.getCatalog(), null, table)) {
            while (keys.next()) {
                if ("users".equalsIgnoreCase(keys.getString("PKTABLE_NAME"))) {
                    foreignKeys.add(table + "." + keys.getString("FKCOLUMN_NAME"));
                }
            }
        }
    }

    private static void assertCascade(Connection conn, String child, String column, String parent) throws SQLException {
        List<String> actual = new ArrayList<>();
        try (ResultSet keys = conn.getMetaData().getImportedKeys(conn.getCatalog(), null, child)) {
            while (keys.next()) {
                if (column.equalsIgnoreCase(keys.getString("FKCOLUMN_NAME"))) {
                    actual.add(keys.getString("PKTABLE_NAME") + "/" + keys.getShort("DELETE_RULE"));
                }
            }
        }
        assertThat(actual).as("%s.%s の最終FK", child, column)
                .containsExactly(parent + "/" + DatabaseMetaData.importedKeyCascade);
        assertThat(hasLeadingIndex(conn, child, column)).as("%s.%s のCASCADE探索索引", child, column).isTrue();
    }

    private record PersonalSettingCascadeFixture(long userId, long chatFolder, long scopeFolder, long tag, String group) {}

    private static PersonalSettingCascadeFixture seedSettingCascadeFixture(Connection conn) throws SQLException {
        long owner = insertGeneratedKey(conn, "INSERT INTO users (email,last_name,first_name,display_name,status,created_at,updated_at)"
                + " VALUES ('cmp1243-" + UuidV7.generate() + "@example.invalid','試練','本人','本人','ACTIVE',NOW(),NOW())");
        long chat = insertGeneratedKey(conn, "INSERT INTO chat_contact_folders (user_id,name) VALUES (" + owner + ",'私有分類')");
        long scope = insertGeneratedKey(conn, "INSERT INTO my_scope_folders (user_id,scope_type,name,deleted_at) VALUES ("
                + owner + ",'TEAM','論理削除済の私有分類',NOW())");
        long tag = insertGeneratedKey(conn, "INSERT INTO action_memo_tags (user_id,name,deleted_at) VALUES ("
                + owner + ",'論理削除済の私有タグ',NOW())");
        long memo = insertGeneratedKey(conn, "INSERT INTO action_memos (user_id,memo_date,content) VALUES ("
                + owner + ",CURRENT_DATE(),'CASCADE試練の本文')");
        String group = UuidV7.generate().toString();
        String card = UuidV7.generate().toString();
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO point_card_groups (id,user_id,name) VALUES ('" + group + "'," + owner + ",'私有分類')");
            st.executeUpdate("INSERT INTO user_point_cards (id,user_id,display_name,barcode_value) VALUES ('"
                    + card + "'," + owner + ",X'01',X'02')");
            st.executeUpdate("INSERT INTO chat_contact_folder_items (folder_id,item_type,item_id) VALUES (" + chat + ",'CONTACT'," + owner + ")");
            st.executeUpdate("INSERT INTO my_scope_folder_items (folder_id,scope_id) VALUES (" + scope + ",123)");
            st.executeUpdate("INSERT INTO action_memo_tag_links (memo_id,tag_id) VALUES (" + memo + "," + tag + ")");
            st.executeUpdate("INSERT INTO point_card_group_items (id,group_id,card_id) VALUES ('"
                    + UuidV7.generate() + "','" + group + "','" + card + "')");
        }
        return new PersonalSettingCascadeFixture(owner, chat, scope, tag, group);
    }

    private static long insertGeneratedKey(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = st.getGeneratedKeys()) {
                assertThat(keys.next()).as("所有fixtureの採番").isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static Map<String, Long> readCascadeCounts(Connection conn, PersonalSettingCascadeFixture fixture) throws SQLException {
        Map<String, String> predicates = Map.of(
                "chat_contact_folders", "id = " + fixture.chatFolder(),
                "chat_contact_folder_items", "folder_id = " + fixture.chatFolder(),
                "my_scope_folders", "id = " + fixture.scopeFolder(),
                "my_scope_folder_items", "folder_id = " + fixture.scopeFolder(),
                "action_memo_tags", "id = " + fixture.tag(),
                "action_memo_tag_links", "tag_id = " + fixture.tag(),
                "point_card_groups", "id = '" + fixture.group() + "'",
                "point_card_group_items", "group_id = '" + fixture.group() + "'");
        Map<String, Long> counts = new HashMap<>();
        try (Statement st = conn.createStatement()) {
            for (Map.Entry<String, String> predicate : predicates.entrySet()) {
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + predicate.getKey() + " WHERE " + predicate.getValue())) {
                    assertThat(rs.next()).isTrue();
                    counts.put(predicate.getKey(), rs.getLong(1));
                }
            }
        }
        return counts;
    }

    @Test
    @DisplayName("GDPR CHAR64: 正式DDLで削除完了証跡の実Hibernate validateが通る")
    void 削除完了証跡のメールハッシュを正式CHAR64スキーマで検証できる() throws Exception {
        migrateFromScratch();
        assertAccountPurgeHashColumn();
        assertThatCode(() -> {
            try (SessionFactory ignored = accountPurgeValidatedSessionFactory()) {
                // SessionFactory構築時に、当Entityと正式Flywayスキーマの型を実検証する。
            }
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("GDPR CHAR64: 64桁hexをcommit後の別Sessionから完全一致で読み戻せる")
    void 削除完了証跡の64桁メールハッシュを永続化して再読込できる() throws Exception {
        migrateFromScratch();
        UUID ownedId = UuidV7.generate();
        String emailHash = "0123456789abcdef".repeat(4);
        try (SessionFactory sf = accountPurgeValidatedSessionFactory()) {
            try (Session session = sf.openSession()) {
                session.beginTransaction();
                AccountPurgeCompletionStatusEntity status = new AccountPurgeCompletionStatusEntity();
                status.setId(ownedId);
                status.setUserId(9_215_100L); // クロスドメインFKを持たない参照値。
                status.setEmailHash(emailHash);
                status.setDomainName("role");
                status.setStatus("PENDING");
                status.setAttemptedAt(LocalDateTime.of(2026, 10, 8, 13, 0));
                session.persist(status);
                session.getTransaction().commit();
            }
            try (Session session = sf.openSession()) {
                AccountPurgeCompletionStatusEntity found = session.find(AccountPurgeCompletionStatusEntity.class, ownedId);
                assertThat(found).isNotNull();
                assertThat(found.getEmailHash()).isEqualTo(emailHash).matches("[0-9a-f]{64}");
            }
            assertAccountPurgeHashColumn();
        } finally {
            // commit途中の失敗も、この試練が生成したUUIDの1行だけを後始末する。
            try (Connection connection = connect();
                 var statement = connection.prepareStatement("DELETE FROM account_purge_completion_status WHERE id = ?")) {
                statement.setBytes(1, ByteBuffer.allocate(16).putLong(ownedId.getMostSignificantBits())
                        .putLong(ownedId.getLeastSignificantBits()).array());
                statement.executeUpdate();
            }
        }
    }

    @Test
    @DisplayName("GDPR retry_count: 0・127・128・255をcommit後の別SessionとJDBCから保持できる")
    void 削除完了証跡のretry回数はunsigned上限まで保持できる() throws Exception {
        migrateFromScratch();
        UUID ownedId = UuidV7.generate();
        try (SessionFactory factory = accountPurgeValidatedSessionFactory()) {
            boolean persisted = false;
            for (int retryCount : new int[] {0, 127, 128, 255}) {
                try (Session session = factory.openSession()) {
                    session.beginTransaction();
                    if (!persisted) {
                        session.persist(accountPurgeRetryStatus(ownedId, retryCount));
                    } else {
                        session.find(AccountPurgeCompletionStatusEntity.class, ownedId).setRetryCount(retryCount);
                    }
                    session.getTransaction().commit();
                    persisted = true;
                }
                try (Session session = factory.openSession()) {
                    AccountPurgeCompletionStatusEntity found = session.find(AccountPurgeCompletionStatusEntity.class, ownedId);
                    assertThat(found).isNotNull();
                    assertThat(found.getRetryCount()).isEqualTo(retryCount);
                }
                assertThat(accountPurgeRetrySnapshot(ownedId).get("retry_count")).isEqualTo(Integer.toString(retryCount));
            }
            assertAccountPurgeRetryColumn();
        } finally {
            deleteOwnedAccountPurgeStatus(ownedId);
        }
    }

    @Test
    @DisplayName("GDPR retry_count: 256の更新拒否後もcommit済み255の全列を保持する")
    void 削除完了証跡のretry回数は範囲外更新をrollbackして既存行を保全する() throws Exception {
        migrateFromScratch();
        UUID ownedId = UuidV7.generate();
        try (SessionFactory factory = accountPurgeValidatedSessionFactory()) {
            try (Session session = factory.openSession()) {
                session.beginTransaction();
                session.persist(accountPurgeRetryStatus(ownedId, 255));
                session.getTransaction().commit();
            }
            Map<String, String> before = accountPurgeRetrySnapshot(ownedId);
            assertThat(before.get("retry_count")).isEqualTo("255");
            assertThatThrownBy(() -> {
                try (Session session = factory.openSession()) {
                    var transaction = session.beginTransaction();
                    try {
                        session.find(AccountPurgeCompletionStatusEntity.class, ownedId).setRetryCount(256);
                        session.flush();
                        transaction.commit();
                    } catch (RuntimeException error) {
                        if (transaction.isActive()) {
                            transaction.rollback();
                        }
                        throw error;
                    }
                }
            }).isInstanceOf(jakarta.persistence.PersistenceException.class).satisfies(error -> {
                Throwable cause = error;
                while (cause != null && !(cause instanceof SQLException)) {
                    cause = cause.getCause();
                }
                assertThat(cause).isInstanceOf(SQLException.class);
                SQLException sqlError = (SQLException) cause;
                assertThat(sqlError.getErrorCode()).isEqualTo(1264);
                // MySQLの範囲外拒否は22003。Connector/Jの書込みDataTruncationは22001を返す。
                assertThat(sqlError.getSQLState()).isIn("22003", "22001");
            });
            try (Session session = factory.openSession()) {
                assertThat(session.find(AccountPurgeCompletionStatusEntity.class, ownedId).getRetryCount()).isEqualTo(255);
            }
            assertThat(accountPurgeRetrySnapshot(ownedId)).isEqualTo(before);
            assertAccountPurgeRetryColumn();
        } finally {
            deleteOwnedAccountPurgeStatus(ownedId);
        }
    }

    private static AccountPurgeCompletionStatusEntity accountPurgeRetryStatus(UUID id, int retryCount) {
        AccountPurgeCompletionStatusEntity status = new AccountPurgeCompletionStatusEntity();
        status.setId(id);
        status.setUserId(9_215_101L);
        status.setEmailHash("0123456789abcdef".repeat(4));
        status.setDomainName("role");
        status.setStatus("PENDING");
        status.setAttemptedAt(LocalDateTime.of(2026, 10, 8, 13, 0));
        status.setRetryCount(retryCount);
        return status;
    }

    private static Map<String, String> accountPurgeRetrySnapshot(UUID id) throws SQLException {
        try (Connection connection = connect();
             var statement = connection.prepareStatement("SELECT HEX(id) AS id, user_id, email_hash, domain_name, status, "
                     + "attempted_at, completed_at, retry_count, last_retried_at FROM account_purge_completion_status WHERE id = ?")) {
            statement.setBytes(1, ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array());
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                Map<String, String> row = new HashMap<>();
                for (int index = 1; index <= result.getMetaData().getColumnCount(); index++) {
                    row.put(result.getMetaData().getColumnLabel(index), result.getString(index));
                }
                assertThat(result.next()).isFalse();
                return row;
            }
        }
    }

    private static void assertAccountPurgeRetryColumn() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet column = statement.executeQuery("SELECT COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS "
                     + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'account_purge_completion_status' AND COLUMN_NAME = 'retry_count'")) {
            assertThat(column.next()).isTrue();
            assertThat(column.getString("COLUMN_TYPE")).isEqualTo("tinyint unsigned");
            assertThat(column.getString("IS_NULLABLE")).isEqualTo("NO");
            assertThat(column.getString("COLUMN_DEFAULT")).isEqualTo("0");
            assertThat(column.next()).isFalse();
        }
    }

    private static void deleteOwnedAccountPurgeStatus(UUID id) throws SQLException {
        try (Connection connection = connect();
             var statement = connection.prepareStatement("DELETE FROM account_purge_completion_status WHERE id = ?")) {
            statement.setBytes(1, ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array());
            statement.executeUpdate();
        }
    }

    private static void assertAccountPurgeHashColumn() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet column = statement.executeQuery("SELECT COLUMN_TYPE, IS_NULLABLE FROM information_schema.COLUMNS "
                     + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'account_purge_completion_status' "
                     + "AND COLUMN_NAME = 'email_hash'")) {
            assertThat(column.next()).isTrue();
            assertThat(column.getString("COLUMN_TYPE")).isEqualTo("char(64)");
            assertThat(column.getString("IS_NULLABLE")).isEqualTo("NO");
            assertThat(column.next()).isFalse();
        }
    }

    private static SessionFactory accountPurgeValidatedSessionFactory() {
        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySetting(AvailableSettings.DIALECT, MySQLDialect.class.getName())
                .applySetting(AvailableSettings.JAKARTA_JDBC_DRIVER, "com.mysql.cj.jdbc.Driver")
                .applySetting(AvailableSettings.JAKARTA_JDBC_URL, MYSQL.getJdbcUrl())
                .applySetting(AvailableSettings.JAKARTA_JDBC_USER, MYSQL.getUsername())
                .applySetting(AvailableSettings.JAKARTA_JDBC_PASSWORD, MYSQL.getPassword())
                .applySetting(AvailableSettings.HBM2DDL_AUTO, "validate")
                .build();
        try {
            return new MetadataSources(registry)
                    .addAnnotatedClass(UuidV7Entity.class)
                    .addAnnotatedClass(AccountPurgeCompletionStatusEntity.class)
                    .getMetadataBuilder()
                    .applyPhysicalNamingStrategy(new CamelCaseToUnderscoresNamingStrategy())
                    .applyImplicitNamingStrategy(new SpringImplicitNamingStrategy())
                    .build().buildSessionFactory();
        } catch (RuntimeException error) {
            StandardServiceRegistryBuilder.destroy(registry);
            throw error;
        }
    }

    private static SessionFactory sessionFactory(Class<?> entity) {
        return UnpaidDriftRepaymentFixture.buildSessionFactory(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword(), entity);
    }

    private static Long persistRecipient(SessionFactory sf, long documentId) {
        try (Session s = sf.openSession()) {
            s.beginTransaction();
            CirculationRecipientEntity recipient = CirculationRecipientEntity.builder()
                    .documentId(documentId)
                    .userId(1L)
                    .build();
            s.persist(recipient);
            s.getTransaction().commit();
            return recipient.getId();
        }
    }

    /**
     * 本番の fresh 構築と同条件（out-of-order 無効）で全マイグレーションを適用する。冪等。
     *
     * <p>{@link UnpaidDriftRepaymentFixture} を Callback として登録し、V230（返済 migration）の
     * 直前に既存行をシード・直後に既存データ経路を検査する（初回の from-scratch 適用でだけ発火する）。</p>
     */
    private static MigrateResult migrateFromScratch() {
        Flyway flyway = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .outOfOrder(false)
                .callbacks(new UnpaidDriftRepaymentFixture(), SHIFT_VERSION_FIXTURE, SHARE_TABLE_DROP_FIXTURE)
                .load();
        return flyway.migrate();
    }

    /**
     * Flyway 適用後の実スキーマを JDBC メタデータから読み取る。
     *
     * @return テーブル名（小文字）→ 列名（小文字）の集合
     */
    private static Map<String, Set<String>> readActualSchema() throws SQLException {
        Map<String, Set<String>> schema = new HashMap<>();
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), null, "%", "%")) {
                while (rs.next()) {
                    String table = rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
                    String column = rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                    schema.computeIfAbsent(table, k -> new HashSet<>()).add(column);
                }
            }
        }
        return schema;
    }

    /**
     * Hibernate のサービスレジストリを構築する。
     *
     * <p>実 MySQL への接続情報を渡すことで方言解決を本番と同条件にする
     * （方言も明示指定して JDBC メタデータ取得に失敗した場合の揺れを排除する）。</p>
     */
    private static StandardServiceRegistry buildServiceRegistry() {
        return new StandardServiceRegistryBuilder()
                .applySetting(AvailableSettings.DIALECT, MySQLDialect.class.getName())
                .applySetting(AvailableSettings.JAKARTA_JDBC_DRIVER, "com.mysql.cj.jdbc.Driver")
                .applySetting(AvailableSettings.JAKARTA_JDBC_URL, MYSQL.getJdbcUrl())
                .applySetting(AvailableSettings.JAKARTA_JDBC_USER, MYSQL.getUsername())
                .applySetting(AvailableSettings.JAKARTA_JDBC_PASSWORD, MYSQL.getPassword())
                .build();
    }

    /**
     * 全 Entity / MappedSuperclass / Embeddable / Converter を走査して Hibernate メタデータを構築する。
     *
     * <p>命名戦略は Spring Boot の既定（{@code application.yml} でも上書きしていない）と
     * 同一のものを明示適用する。これにより「Hibernate が実際に発行する物理列名」を
     * 権威ある形で得られる。Spring Boot 3.5 の {@code HibernateProperties.Naming} の既定は
     * physical = {@link CamelCaseToUnderscoresNamingStrategy}（Hibernate 本体のクラス。
     * Spring の {@code SpringPhysicalNamingStrategy} が Hibernate へ移管されたもの）、
     * implicit = {@link SpringImplicitNamingStrategy} である。</p>
     */
    private static Metadata buildHibernateMetadata(StandardServiceRegistry registry)
            throws ClassNotFoundException {
        MetadataSources sources = new MetadataSources(registry);
        for (Class<?> mappedClass : scanMappedClasses()) {
            sources.addAnnotatedClass(mappedClass);
        }
        return sources.getMetadataBuilder()
                .applyPhysicalNamingStrategy(new CamelCaseToUnderscoresNamingStrategy())
                .applyImplicitNamingStrategy(new SpringImplicitNamingStrategy())
                .build();
    }

    /**
     * {@code com.mannschaft.app} 配下の JPA マッピング対象クラス（本番ソースセットのみ）を走査する。
     *
     * <p>テストソースセットにも番人メタテスト用のダミー Entity
     * （{@code DummyD6ExposedEntity} 等）が存在する。これらは Flyway に対応テーブルを持たないのが
     * 正しい姿であり、本テストの対象は本番の Entity のみであるため、
     * クラスの出所（{@code build/classes/java/test}）で機械的に除外する。
     * 台帳に載せて握りつぶすのではなく、そもそも検査対象から外すのが筋である。</p>
     */
    private static List<Class<?>> scanMappedClasses() throws ClassNotFoundException {
        // 既定の isCandidateComponent は「具象かつ独立したクラス」だけを通すため、
        // abstract な @MappedSuperclass（BaseEntity / UuidV7Entity）が漏れる。全件通すよう上書きする。
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false) {
                    @Override
                    protected boolean isCandidateComponent(AnnotatedBeanDefinition beanDefinition) {
                        return true;
                    }
                };
        scanner.addIncludeFilter(new AnnotationTypeFilter(Entity.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(MappedSuperclass.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Embeddable.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Converter.class));

        List<Class<?>> classes = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(ENTITY_BASE_PACKAGE)) {
            String className = definition.getBeanClassName();
            if (className == null) {
                continue;
            }
            Class<?> mappedClass = Class.forName(className);
            if (!isFromTestSourceSet(mappedClass)) {
                classes.add(mappedClass);
            }
        }
        assertThat(classes)
                .as("com.mannschaft.app 配下の JPA マッピングクラスが走査できること")
                .isNotEmpty();
        return classes;
    }

    /** クラスがテストソースセット（{@code build/classes/java/test}）由来かどうかを判定する。 */
    private static boolean isFromTestSourceSet(Class<?> clazz) {
        java.security.ProtectionDomain domain = clazz.getProtectionDomain();
        if (domain == null || domain.getCodeSource() == null
                || domain.getCodeSource().getLocation() == null) {
            return false; // 出所不明なら本番扱い（検査する側に倒す）
        }
        String location = domain.getCodeSource().getLocation().getPath();
        return location.contains("/classes/java/test");
    }

    @Test
    @Order(90)
    void チームポイント6表の所有境界と申請索引が存在する() throws Exception {
        migrateFromScratch();
        try (Connection connection = connect()) {
            LoyaltyMigrationFixture.verify(connection);
        }
        try (Connection conn = connect(); Statement statement = conn.createStatement()) {
            for (String suffix : List.of("programs", "rules", "rewards", "accounts", "transactions", "award_requests")) {
                String table = "team_loyalty_" + suffix;
                try (ResultSet columns = conn.getMetaData().getColumns(conn.getCatalog(), null, table, "id")) {
                    assertThat(columns.next()).as(table + " UUID主キー").isTrue();
                    assertThat(columns.getString("TYPE_NAME")).isEqualToIgnoringCase("BINARY");
                    assertThat(columns.getInt("COLUMN_SIZE")).isEqualTo(16);
                }
                try (ResultSet result = statement.executeQuery("SELECT TABLE_COLLATION FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='" + table + "'")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString(1)).isEqualTo("utf8mb4_0900_ai_ci");
                }
                try (ResultSet keys = conn.getMetaData().getImportedKeys(conn.getCatalog(), null, table)) {
                    while (keys.next()) {
                        assertThat(keys.getString("PKTABLE_NAME")).as("他ドメインFKを作らない").startsWith("team_loyalty_");
                        assertThat(keys.getShort("DELETE_RULE")).isEqualTo((short) DatabaseMetaData.importedKeyRestrict);
                    }
                }
            }
            try (ResultSet result = statement.executeQuery("SELECT COLUMN_NAME FROM information_schema.STATISTICS "
                    + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='team_loyalty_award_requests' "
                    + "AND INDEX_NAME='idx_tlar_pending_current' ORDER BY SEQ_IN_INDEX")) {
                List<String> columns = new ArrayList<>();
                while (result.next()) columns.add(result.getString(1));
                assertThat(columns).containsExactly("team_id", "status", "program_version", "rule_version", "award_on", "expires_at", "id");
            }
            try (ResultSet result = statement.executeQuery("SELECT GENERATION_EXPRESSION,EXTRA FROM information_schema.COLUMNS "
                    + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='team_loyalty_award_requests' AND COLUMN_NAME='pending_unique_key'")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).containsIgnoringCase("PENDING");
                assertThat(result.getString(2)).contains("VIRTUAL GENERATED");
            }
            try (ResultSet result = statement.executeQuery("SELECT scope FROM permissions WHERE name='TEAM_LOYALTY_OPERATE'")) {
                assertThat(result.next()).as("権限を実カタログへ登録する").isTrue();
                assertThat(result.getString(1)).isEqualTo("TEAM");
                assertThat(result.next()).isFalse();
            }
            try (ResultSet result = statement.executeQuery("SELECT r.name,rp.is_default FROM role_permissions rp "
                    + "JOIN roles r ON r.id=rp.role_id JOIN permissions p ON p.id=rp.permission_id "
                    + "WHERE p.name='TEAM_LOYALTY_OPERATE'")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo("ADMIN");
                assertThat(result.getBoolean(2)).isTrue();
                assertThat(result.next()).as("DEPUTY天井行も恒常付与も登録しない").isFalse();
            }
        }
    }
    @Test
    @Order(2)
    void PLATFORM一意制約は既存全scopeと履歴を保持し重複時は旧行を残して停止する() throws Exception {
        migrateFromScratch();
        try (Connection connection = connect()) {
            PlatformCardMigrationFixture.verify(connection);
        }
    }

    @Test
    @Order(91)
    void チームポイント追加migrationは旧F18カードと残高履歴を保持する() throws Exception {
        migrateFromScratch();
        // 同所有Testcontainersの専用接続だけでclone schemaを作り、共有DBやglobalGRANTへ触れない。
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
            LoyaltyLegacyMigrationFixture.verify(connection);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261216-1649: 共有の表の DROP（手順は FlywayBlogPostSharesDropMigrationTest が持つ）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @Order(92)
    @DisplayName("CMP-261216-1649 AC-60b: 全 migration の後、共有の表も fk_bps_post・uq_bps_post_team・uq_bps_post_org・idx_bps_team・"
            + "idx_bps_org・idx_bps_shared_by・chk_blog_share_scope も無い。DROP の migration はちょうど 1 本で適用済み、"
            + "版は \\d+\\.\\d{14}、再 migrate は 0 件")
    void cmp1649_共有の表のDROP後に表も制約も索引も残らない() throws Exception {
        migrateFromScratch();
        SHARE_TABLE_DROP_FIXTURE.assertDroppedAfterFullMigration(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    @Test
    @Order(93)
    @DisplayName("CMP-261216-1649 AC-60c: DROP の直前に山田さんの個人記事 2 件と、それをサッカー部・協会へ共有した 3 行があっても "
            + "migrate は成功して共有の表が無くなり、blog_posts の行数と status・updated_at・deleted_at・version は変わらない")
    void cmp1649_共有の行があってもDROPが通り親の記事を巻き込まない() throws Exception {
        migrateFromScratch();
        SHARE_TABLE_DROP_FIXTURE.assertDroppedWithRows(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    @Test
    @Order(94)
    @DisplayName("CMP-261216-1649 AC-60c: 別 schema に B 経由で DROP の直前まで流し、共有が 0 行のまま残りを流しても成功して表が無くなる")
    void cmp1649_共有が0行でもDROPが通る() throws Exception {
        migrateFromScratch();
        withEmptySchema("cmp1649_share_drop_zero_rows", url ->
                FlywayBlogPostSharesDropMigrationTest.verifyZeroRowsInFreshSchema(url, "root", MYSQL.getPassword()));
    }

    @Test
    @Order(95)
    @DisplayName("CMP-261216-1649 AC-60c-2: 別 schema に B 経由で DROP の直前まで流し、共有の表だけを手で DROP してから流すと、"
            + "migrate は失敗し、DROP の migration は成功扱いにならず、blog_posts は変わらない（IF EXISTS を付けた実装はここで落ちる）")
    void cmp1649_共有の表が欠けているとDROPのmigrateが失敗する() throws Exception {
        migrateFromScratch();
        withEmptySchema("cmp1649_share_drop_missing", url ->
                FlywayBlogPostSharesDropMigrationTest.verifyMissingTableFailsInFreshSchema(url, "root", MYSQL.getPassword()));
    }

    @FunctionalInterface
    private interface SchemaCheck {
        void run(String schemaUrl) throws Exception;
    }

    /**
     * 共有の検査用 DB を汚さないよう、同じコンテナに空の schema を作って検査し、終わったら消す（コンテナは増やさない）。
     */
    private static void withEmptySchema(String schema, SchemaCheck check) throws Exception {
        String schemaUrl = MYSQL.getJdbcUrl().replaceFirst("/" + MYSQL.getDatabaseName() + "(?=$|\\?)", "/" + schema);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + schema);
            statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        try {
            check.run(schemaUrl);
        } finally {
            try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 Statement statement = root.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS " + schema);
            }
        }
    }

    @Test
    @Order(25)
    @DisplayName("CMP1730のUUIDv7進捗1行・singleton・cursor・retry制約が正式Flywayで成立する")
    void reservationPendingExpireStateMigrationContract() throws SQLException {
        migrateFromScratch();
        var types = readActualColumnTypes().get("reservation_pending_expire_scan_state");
        assertThat(types.get("id")).isEqualTo("binary(16)");
        assertThat(types.get("updated_at")).isEqualTo("datetime(6)");
        byte[] seedId;
        try (Connection conn = connect(); Statement statement = conn.createStatement()) {
            try (ResultSet row = statement.executeQuery("SELECT id, singleton_key, cycle_high_water, "
                    + "last_inspected_id, run_epoch, retry_primary_ids, updated_at "
                    + "FROM reservation_pending_expire_scan_state")) {
                assertThat(row.next()).isTrue();
                seedId = row.getBytes(1);
                var bytes = java.nio.ByteBuffer.wrap(seedId);
                var uuid = new java.util.UUID(bytes.getLong(), bytes.getLong());
                assertThat(uuid.version()).isEqualTo(7);
                assertThat(uuid.variant()).isEqualTo(2);
                assertThat(row.getInt(2)).isEqualTo(1);
                assertThat(row.getLong(3)).isZero();
                assertThat(row.getLong(4)).isZero();
                assertThat(row.getLong(5)).isZero();
                assertThat(row.getString(6)).isEqualTo("[]");
                assertThat(row.getTimestamp(7)).isNotNull();
                assertThat(row.next()).isFalse();
            }
            try (ResultSet row = statement.executeQuery("SELECT TABLE_COLLATION FROM information_schema.TABLES "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'reservation_pending_expire_scan_state'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("utf8mb4_0900_ai_ci");
            }
            // この試験が行う有効/不正更新はrollbackし、正式seedを他の相乗り試験へ保全する。
            conn.setAutoCommit(false);
            try {
                for (String sql : List.of(
                        "UPDATE reservation_pending_expire_scan_state SET singleton_key = 2",
                        "UPDATE reservation_pending_expire_scan_state SET last_inspected_id = 1",
                        "UPDATE reservation_pending_expire_scan_state SET run_epoch = -1",
                        "UPDATE reservation_pending_expire_scan_state SET retry_primary_ids = '{}'",
                        "INSERT INTO reservation_pending_expire_scan_state SELECT "
                                + "UNHEX('01999999777770008000000000001730'), singleton_key, cycle_high_water, "
                                + "last_inspected_id, run_epoch, retry_primary_ids, updated_at "
                                + "FROM reservation_pending_expire_scan_state")) {
                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> statement.executeUpdate(sql))
                            .isInstanceOf(SQLException.class);
                }
                String fiveHundred = java.util.stream.LongStream.rangeClosed(1, 500).mapToObj(Long::toString)
                        .collect(java.util.stream.Collectors.joining(",", "[", "]"));
                try (var update = conn.prepareStatement("UPDATE reservation_pending_expire_scan_state "
                        + "SET retry_primary_ids = ?")) {
                    update.setString(1, fiveHundred);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                    update.setString(1, fiveHundred.substring(0, fiveHundred.length() - 1) + ",501]");
                    org.assertj.core.api.Assertions.assertThatThrownBy(update::executeUpdate)
                            .isInstanceOf(SQLException.class);
                }
            } finally {
                conn.rollback();
            }
        }
        migrateFromScratch();
        try (Connection conn = connect(); Statement statement = conn.createStatement();
             ResultSet row = statement.executeQuery("SELECT id, retry_primary_ids FROM reservation_pending_expire_scan_state")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getBytes(1)).containsExactly(seedId);
            assertThat(row.getString(2)).isEqualTo("[]");
            assertThat(row.next()).isFalse();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // CMP-260826-1457: 招待・共有トークンの平文保存をハッシュ保存へ統一（全失効）の検査枠
    //
    // 各波（W1〜W2）は「自分の表のメソッドを1つ足すだけ」にする（新しい試験クラスは作らない）。
    // メソッドは表名のアルファベット順に、下の「各波の検査メソッド」の位置へ並べる（差分の衝突箇所を分散させる）。
    // 共通ヘルパ（tokenHashMigration...）は W0 が置く。各波は列の形（平文列の削除・*_hash 列の型・一意索引）を
    // ヘルパで検査し、AC-7（旧平文では照合に当たらない）・AC-8（行を削除しない）は自分の表専用の Migration IT で検査する。
    // ---------------------------------------------------------------------------------------------

    /** SHA-256 の hex 表記の長さ（ハッシュ列の長さ）。 */
    private static final int TOKEN_HASH_COLUMN_LENGTH = 64;

    /**
     * 全失効の移行が済んだ表の期待形。
     *
     * @param table            表名
     * @param plaintextColumn  移行前に平文を保存していた列（移行後は存在しない）
     * @param hashColumn       移行後のハッシュ列
     * @param hashNullable     ハッシュ列が NULL 許容か（preview_token 等の NULL 許容列の系統だけ true）
     */
    record TokenHashMigrationExpectation(String table, String plaintextColumn, String hashColumn, boolean hashNullable) {
    }

    /** 平文列が消え、ハッシュ列が SHA-256 hex64 の形（VARCHAR/CHAR(64)・NOT NULL 指定どおり・一意索引つき）であることを検査する。 */
    private static void assertTokenHashMigrated(Connection conn, TokenHashMigrationExpectation expected) throws SQLException {
        assertThat(columnExists(conn, expected.table(), expected.plaintextColumn()))
                .as("%s.%s: 平文の列が残っていない（全失効・平文は捨てる）", expected.table(), expected.plaintextColumn())
                .isFalse();
        try (ResultSet column = conn.getMetaData().getColumns(conn.getCatalog(), null, expected.table(), expected.hashColumn())) {
            assertThat(column.next())
                    .as("%s.%s: ハッシュ列が存在する", expected.table(), expected.hashColumn()).isTrue();
            assertThat(column.getInt("COLUMN_SIZE"))
                    .as("%s.%s: SHA-256 hex64 の長さ", expected.table(), expected.hashColumn())
                    .isEqualTo(TOKEN_HASH_COLUMN_LENGTH);
            assertThat(column.getString("IS_NULLABLE"))
                    .as("%s.%s: NULL 許容の指定", expected.table(), expected.hashColumn())
                    .isEqualTo(expected.hashNullable() ? "YES" : "NO");
        }
        assertThat(hasSingleColumnUniqueIndex(conn, expected.table(), expected.hashColumn()))
                .as("%s.%s: 照合に使う一意索引がある", expected.table(), expected.hashColumn()).isTrue();
    }

    private static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getColumns(conn.getCatalog(), null, table, column)) {
            return rs.next();
        }
    }

    /** 指定列だけを対象にする一意索引（主キーを含む）があるか。 */
    private static boolean hasSingleColumnUniqueIndex(Connection conn, String table, String column) throws SQLException {
        String sql = "SELECT INDEX_NAME FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND NON_UNIQUE = 0 "
                + "GROUP BY INDEX_NAME HAVING COUNT(*) = 1 AND MAX(COLUMN_NAME) = ?";
        try (var statement = conn.prepareStatement(sql)) {
            statement.setString(1, table);
            statement.setString(2, column);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    // 各波の検査メソッド（表名のアルファベット順）。各波はここへ自分の表のメソッドを1つ足す:
    //   @Test @Order(...) void <表名>のtokenはハッシュ化され全失効する() throws Exception {
    //       migrateFromScratch();
    //       try (Connection conn = connect()) {
    //           assertTokenHashMigrated(conn, new TokenHashMigrationExpectation("<表名>", "<旧平文列>", "<hash列>", false));
    //       }
    //   }

    /**
     * P1（系統1）の移行直前の版。origin/main の最大版（#4371 招待承諾の分離で入った invite_token_claims 作成）で、
     * invite_tokens.token が平文のまま残っている。P1 の移行 migration（V258）はこれより後の版になる
     * （採番はマージ時点の最大 major+1）。
     */
    private static final String INVITE_TOKENS_PRE_HASH_TARGET = "257.20261107130657";

    @Test
    @Order(28)
    @DisplayName("CMP-260826-1457 W1 P1: invite_tokens の token はハッシュ化され、移行前の招待は行を残したまま全失効する（AC-7・AC-8・AC-12e）")
    void invite_tokensのtokenはハッシュ化され全失効する() throws Exception {
        // 共有の検査用 DB を汚さないよう、同じコンテナに別 schema を作って「移行直前の版まで適用 → 平文行を置く → 残りを適用」する。
        String schema = "cmp1457_invite_tokens";
        String schemaUrl = MYSQL.getJdbcUrl().replaceFirst("/" + MYSQL.getDatabaseName() + "(?=$|\\?)", "/" + schema);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + schema);
            statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        try {
            Flyway.configure().dataSource(schemaUrl, "root", MYSQL.getPassword()).locations("classpath:db/migration")
                    .outOfOrder(false).target(INVITE_TOKENS_PRE_HASH_TARGET).load().migrate();

            String sharedPlaintext = java.util.UUID.randomUUID().toString();
            String targetedPlaintext = java.util.UUID.randomUUID().toString();
            String revokedPlaintext = java.util.UUID.randomUUID().toString();
            LocalDateTime future = LocalDateTime.of(2099, 1, 2, 3, 4, 5);
            LocalDateTime alreadyRevoked = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
            long sharedId;
            long targetedId;
            long revokedId;
            try (Connection conn = DriverManager.getConnection(schemaUrl, "root", MYSQL.getPassword())) {
                // 共有リンク型（有効）・宛先指定型の未解決（PENDING）・既に失効済み の 3 行
                sharedId = insertPlaintextInvite(conn, sharedPlaintext, "team_id", 900001L, future, 10, 3, null, null);
                targetedId = insertPlaintextInvite(conn, targetedPlaintext, "team_id", 900001L, future, 1, 0, null, 900777L);
                revokedId = insertPlaintextInvite(conn, revokedPlaintext, "organization_id", 900002L, future, null, 0,
                        alreadyRevoked, null);
            }

            Flyway.configure().dataSource(schemaUrl, "root", MYSQL.getPassword()).locations("classpath:db/migration")
                    .outOfOrder(false).load().migrate();

            try (Connection conn = DriverManager.getConnection(schemaUrl, "root", MYSQL.getPassword())) {
                assertTokenHashMigrated(conn, new TokenHashMigrationExpectation("invite_tokens", "token", "token_hash", false));

                // AC-8: 行を削除しない（ID・スコープ・宛先・利用回数・上限・発行者が残る）
                try (var select = conn.prepareStatement("SELECT id, team_id, organization_id, target_user_id, used_count, "
                        + "max_uses, created_by, token_hash, revoked_at FROM invite_tokens WHERE id IN (?, ?, ?) ORDER BY id")) {
                    select.setLong(1, sharedId);
                    select.setLong(2, targetedId);
                    select.setLong(3, revokedId);
                    Map<Long, Map<String, Object>> rows = new HashMap<>();
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) {
                            Map<String, Object> row = new HashMap<>();
                            row.put("team_id", rs.getObject("team_id"));
                            row.put("organization_id", rs.getObject("organization_id"));
                            row.put("target_user_id", rs.getObject("target_user_id"));
                            row.put("used_count", rs.getInt("used_count"));
                            row.put("max_uses", rs.getObject("max_uses"));
                            row.put("created_by", rs.getObject("created_by"));
                            row.put("token_hash", rs.getString("token_hash"));
                            row.put("revoked_at", rs.getObject("revoked_at", LocalDateTime.class));
                            rows.put(rs.getLong("id"), row);
                        }
                    }
                    assertThat(rows).as("移行で招待の行が消えていない").containsOnlyKeys(sharedId, targetedId, revokedId);
                    assertThat(((Number) rows.get(sharedId).get("team_id")).longValue()).isEqualTo(900001L);
                    assertThat(rows.get(sharedId).get("used_count")).isEqualTo(3);
                    assertThat(((Number) rows.get(sharedId).get("max_uses")).intValue()).isEqualTo(10);
                    assertThat(((Number) rows.get(targetedId).get("target_user_id")).longValue()).isEqualTo(900777L);
                    assertThat(((Number) rows.get(revokedId).get("organization_id")).longValue()).isEqualTo(900002L);
                    for (Map<String, Object> row : rows.values()) {
                        assertThat(((Number) row.get("created_by")).longValue()).isEqualTo(77L);
                        assertThat((String) row.get("token_hash")).matches("^[0-9a-f]{64}$");
                    }
                    assertThat(rows.values().stream().map(row -> row.get("token_hash")).distinct().count())
                            .as("乱数で埋めたハッシュは行ごとに異なる").isEqualTo(3L);

                    // AC-8・AC-12e: 失効列のある表は失効状態になる（宛先指定型の未解決招待も業務状態のうえで終わる）。既失効の日時は保つ
                    assertThat(rows.get(sharedId).get("revoked_at")).as("共有リンク型が失効していない").isNotNull();
                    assertThat(rows.get(targetedId).get("revoked_at")).as("宛先指定型の未解決招待が失効していない").isNotNull();
                    assertThat(rows.get(revokedId).get("revoked_at")).isEqualTo(alreadyRevoked);
                }

                // AC-7: 移行前の平文はどれも照合（hash(平文) の等値検索）に当たらない
                try (var lookup = conn.prepareStatement("SELECT COUNT(*) FROM invite_tokens "
                        + "WHERE token_hash IN (SHA2(?, 256), SHA2(?, 256), SHA2(?, 256))")) {
                    lookup.setString(1, sharedPlaintext);
                    lookup.setString(2, targetedPlaintext);
                    lookup.setString(3, revokedPlaintext);
                    try (ResultSet rs = lookup.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getLong(1)).as("移行前の平文で照合に当たる行がある").isZero();
                    }
                }
            }
        } finally {
            try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 Statement statement = root.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS " + schema);
            }
        }
    }

    /** 移行直前の版の invite_tokens へ平文行を JDBC で置く（旧 schema には新 Entity を永続化できないため）。 */
    private static long insertPlaintextInvite(Connection conn, String plaintext, String scopeColumn, Long scopeId,
                                              LocalDateTime expiresAt, Integer maxUses, int usedCount,
                                              LocalDateTime revokedAt, Long targetUserId) throws SQLException {
        try (var insert = conn.prepareStatement("INSERT INTO invite_tokens (token, " + scopeColumn + ", role_id, "
                + "expires_at, max_uses, used_count, revoked_at, target_user_id, created_by, created_at) "
                + "SELECT ?, ?, id, ?, ?, ?, ?, ?, 77, UTC_TIMESTAMP() FROM roles WHERE name = 'MEMBER'",
                Statement.RETURN_GENERATED_KEYS)) {
            insert.setString(1, plaintext);
            insert.setLong(2, scopeId);
            insert.setObject(3, expiresAt);
            insert.setObject(4, maxUses);
            insert.setInt(5, usedCount);
            insert.setObject(6, revokedAt);
            insert.setObject(7, targetUserId);
            assertThat(insert.executeUpdate()).isEqualTo(1);
            try (ResultSet keys = insert.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    /** W2 filesharing の移行直前の版（origin/main の最大版）。shared_file_links.token が平文のまま残っている。 */
    private static final String SHARED_FILE_LINKS_PRE_HASH_TARGET = "267.20261124005850";

    @Test
    @Order(29)
    @DisplayName("CMP-260826-1457 W2 filesharing: shared_file_links の token はハッシュ化され、移行前のリンクは行を残したまま全失効する（AC-x1・AC-A）")
    void shared_file_linksのtokenはハッシュ化され全失効する() throws Exception {
        String schema = "cmp1457_shared_file_links";
        String schemaUrl = MYSQL.getJdbcUrl().replaceFirst("/" + MYSQL.getDatabaseName() + "(?=$|\\?)", "/" + schema);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + schema);
            statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        try {
            Flyway.configure().dataSource(schemaUrl, "root", MYSQL.getPassword()).locations("classpath:db/migration")
                    .outOfOrder(false).target(SHARED_FILE_LINKS_PRE_HASH_TARGET).load().migrate();

            String activePlaintext = java.util.UUID.randomUUID().toString();
            String inactivePlaintext = java.util.UUID.randomUUID().toString();
            long activeId;
            long inactiveId;
            try (Connection conn = DriverManager.getConnection(schemaUrl, "root", MYSQL.getPassword())) {
                try (Statement fk = conn.createStatement()) {
                    // 本試験の対象は token 列の移行。前提の shared_files / users 行は置かない
                    fk.execute("SET FOREIGN_KEY_CHECKS = 0");
                }
                activeId = insertPlaintextFileLink(conn, activePlaintext, true);
                inactiveId = insertPlaintextFileLink(conn, inactivePlaintext, false);
            }

            Flyway.configure().dataSource(schemaUrl, "root", MYSQL.getPassword()).locations("classpath:db/migration")
                    .outOfOrder(false).load().migrate();

            try (Connection conn = DriverManager.getConnection(schemaUrl, "root", MYSQL.getPassword())) {
                assertTokenHashMigrated(conn, new TokenHashMigrationExpectation("shared_file_links", "token", "token_hash", false));

                // AC-A: 行・ID・参照元(file_id)・利用回数・DL可否・発行者は残り、全件が失効している
                try (var select = conn.prepareStatement("SELECT id, file_id, access_count, download_allowed, created_by, "
                        + "is_active, token_hash FROM shared_file_links WHERE id IN (?, ?) ORDER BY id")) {
                    select.setLong(1, activeId);
                    select.setLong(2, inactiveId);
                    List<String> hashes = new ArrayList<>();
                    int rows = 0;
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) {
                            rows++;
                            assertThat(rs.getLong("file_id")).isEqualTo(910001L);
                            assertThat(rs.getInt("access_count")).isEqualTo(4);
                            assertThat(rs.getBoolean("download_allowed")).isTrue();
                            assertThat(rs.getLong("created_by")).isEqualTo(77L);
                            assertThat(rs.getBoolean("is_active")).as("移行前に有効だったリンクも失効する").isFalse();
                            assertThat(rs.getString("token_hash")).matches("^[0-9a-f]{64}$");
                            hashes.add(rs.getString("token_hash"));
                        }
                    }
                    assertThat(rows).as("移行で行が消えていない").isEqualTo(2);
                    assertThat(hashes.stream().distinct().count()).as("乱数で埋めたハッシュは行ごとに異なる").isEqualTo(2L);
                }

                // AC-A: 移行前の平文はどれも照合（hash(平文) の等値検索）に当たらない
                try (var lookup = conn.prepareStatement("SELECT COUNT(*) FROM shared_file_links "
                        + "WHERE token_hash IN (SHA2(?, 256), SHA2(?, 256))")) {
                    lookup.setString(1, activePlaintext);
                    lookup.setString(2, inactivePlaintext);
                    try (ResultSet rs = lookup.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getLong(1)).as("移行前の平文で照合に当たる行がある").isZero();
                    }
                }
            }
        } finally {
            try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 Statement statement = root.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS " + schema);
            }
        }
    }

    /** 移行直前の版の shared_file_links へ平文行を JDBC で置く（旧 schema には新 Entity を永続化できないため）。 */
    private static long insertPlaintextFileLink(Connection conn, String plaintext, boolean active) throws SQLException {
        try (var insert = conn.prepareStatement("INSERT INTO shared_file_links (file_id, token, expires_at, access_count, "
                + "created_by, created_at, is_active, download_allowed) VALUES (910001, ?, ?, 4, 77, UTC_TIMESTAMP(), ?, TRUE)",
                Statement.RETURN_GENERATED_KEYS)) {
            insert.setString(1, plaintext);
            insert.setObject(2, LocalDateTime.of(2099, 1, 2, 3, 4, 5));
            insert.setBoolean(3, active);
            assertThat(insert.executeUpdate()).isEqualTo(1);
            try (ResultSet keys = insert.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    @Test
    @Order(26)
    @DisplayName("CMP-260826-1457 W0: 全失効の検査ヘルパが、既にハッシュ保存の村招待表で成立する（枠の健全性）")
    void 全失効の検査ヘルパは既にハッシュ保存の表で成立する() throws Exception {
        migrateFromScratch();
        try (Connection conn = connect()) {
            assertTokenHashMigrated(conn,
                    new TokenHashMigrationExpectation("village_invitations", "token", "token_hash", false));
        }
    }

    @Test
    @Order(27)
    @DisplayName("CMP-260826-1457 W0: 全失効の検査ヘルパは、平文列が残る表を不合格にする（陰性対照）")
    void 全失効の検査ヘルパは平文列が残る表を不合格にする() throws Exception {
        migrateFromScratch();
        try (Connection conn = connect()) {
            // 移行前の形（平文列 token が残る表）は、各波が移行するまで不合格になるはず。
            // P1 で invite_tokens を移行したため、まだ平文のままの contact_invite_tokens（系統2）を使う。
            // その表の移行が入ったら、この陰性対照は別の未移行表（event_guest_invite_tokens など）へ付け替える。
            if (columnExists(conn, "contact_invite_tokens", "token")) {
                assertThatThrownBy(() -> assertTokenHashMigrated(conn,
                        new TokenHashMigrationExpectation("contact_invite_tokens", "token", "token_hash", false)))
                        .isInstanceOf(AssertionError.class);
            }
        }
    }

    @Test
    @Order(26)
    @DisplayName("CMP1243 refresh_tokens.user_id の FK が同domain ON DELETE CASCADE である（実purge完走は EntityDigitBoundaryColumnFlywaySchemaIT）")
    void refreshTokensUserFkIsCascade() throws SQLException {
        migrateFromScratch();
        try (Connection conn = connect()) {
            assertCascade(conn, "refresh_tokens", "user_id", "users");
        }
    }

    /** W2 committee の移行直前の版（origin/main の最大版）。committee_invitations.invite_token が平文のまま残っている。 */
    private static final String COMMITTEE_INVITATIONS_PRE_HASH_TARGET = "267.20261124005850";

    @Test
    @Order(31)
    @DisplayName("CMP-260826-1457 W2 committee: committee_invitations の invite_token はハッシュ化され、移行前の未解決招集は行を残したまま全失効する（AC-x1・AC-A）")
    void committee_invitationsのtokenはハッシュ化され全失効する() throws Exception {
        String schema = "cmp1457_committee_invitations";
        String schemaUrl = MYSQL.getJdbcUrl().replaceFirst("/" + MYSQL.getDatabaseName() + "(?=$|\\?)", "/" + schema);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + schema);
            statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        try {
            Flyway.configure().dataSource(schemaUrl, "root", MYSQL.getPassword()).locations("classpath:db/migration")
                    .outOfOrder(false).target(COMMITTEE_INVITATIONS_PRE_HASH_TARGET).load().migrate();

            String pendingPlaintext = java.util.UUID.randomUUID().toString();
            String expiredPlaintext = java.util.UUID.randomUUID().toString();
            String acceptedPlaintext = java.util.UUID.randomUUID().toString();
            long pendingId;
            long expiredId;
            long acceptedId;
            List<Long> committeeIds;
            try (Connection conn = DriverManager.getConnection(schemaUrl, "root", MYSQL.getPassword())) {
                // 親の委員会行を置く（committee_invitations.committee_id の FK は同ドメイン CASCADE で残っている）。
                // organization_id / invitee_user_id / invited_by の FK はクロスドメインのため V62 で撤去済み
                long committee1 = insertCommitteeRow(conn, 1);
                long committee2 = insertCommitteeRow(conn, 2);
                long committee3 = insertCommitteeRow(conn, 3);
                pendingId = insertPlaintextCommitteeInvitation(conn, committee1, pendingPlaintext, null, null);
                expiredId = insertPlaintextCommitteeInvitation(conn, committee2, expiredPlaintext,
                        LocalDateTime.of(2026, 1, 2, 3, 4, 5), "EXPIRED");
                acceptedId = insertPlaintextCommitteeInvitation(conn, committee3, acceptedPlaintext,
                        LocalDateTime.of(2026, 2, 3, 4, 5, 6), "ACCEPTED");
                committeeIds = List.of(committee1, committee2, committee3);
            }

            Flyway.configure().dataSource(schemaUrl, "root", MYSQL.getPassword()).locations("classpath:db/migration")
                    .outOfOrder(false).load().migrate();

            try (Connection conn = DriverManager.getConnection(schemaUrl, "root", MYSQL.getPassword())) {
                assertTokenHashMigrated(conn,
                        new TokenHashMigrationExpectation("committee_invitations", "invite_token", "invite_token_hash", false));

                // AC-A: 行・ID・委員会・宛先・提案ロール・招集者は残る
                try (var select = conn.prepareStatement("SELECT id, committee_id, invitee_user_id, proposed_role, invited_by, "
                        + "resolved_at, resolution, invite_token_hash FROM committee_invitations "
                        + "WHERE id IN (?, ?, ?) ORDER BY id")) {
                    select.setLong(1, pendingId);
                    select.setLong(2, expiredId);
                    select.setLong(3, acceptedId);
                    Map<Long, Map<String, Object>> rows = new HashMap<>();
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) {
                            Map<String, Object> row = new HashMap<>();
                            row.put("committee_id", rs.getLong("committee_id"));
                            row.put("invitee_user_id", rs.getLong("invitee_user_id"));
                            row.put("proposed_role", rs.getString("proposed_role"));
                            row.put("invited_by", rs.getLong("invited_by"));
                            row.put("resolved_at", rs.getObject("resolved_at", LocalDateTime.class));
                            row.put("resolution", rs.getString("resolution"));
                            row.put("invite_token_hash", rs.getString("invite_token_hash"));
                            rows.put(rs.getLong("id"), row);
                        }
                    }
                    assertThat(rows).as("移行で招集の行が消えていない").containsOnlyKeys(pendingId, expiredId, acceptedId);
                    assertThat(rows.get(pendingId).get("committee_id")).isEqualTo(committeeIds.get(0));
                    assertThat(rows.get(pendingId).get("invitee_user_id")).isEqualTo(77L);
                    assertThat(rows.get(pendingId).get("proposed_role")).isEqualTo("CHAIR");
                    assertThat(rows.get(pendingId).get("invited_by")).isEqualTo(88L);

                    // 移行前に未解決（有効）だった招集は失効する。再招集を止めない（未解決の存在検査に当たらない）
                    assertThat(rows.get(pendingId).get("resolved_at")).as("未解決だった招集は失効して解決済みになる").isNotNull();
                    assertThat(rows.get(pendingId).get("resolution")).isEqualTo("EXPIRED");
                    // すでに解決済みの招集は解決日時・結果を変えない
                    assertThat(rows.get(expiredId).get("resolved_at")).isEqualTo(LocalDateTime.of(2026, 1, 2, 3, 4, 5));
                    assertThat(rows.get(expiredId).get("resolution")).isEqualTo("EXPIRED");
                    assertThat(rows.get(acceptedId).get("resolved_at")).isEqualTo(LocalDateTime.of(2026, 2, 3, 4, 5, 6));
                    assertThat(rows.get(acceptedId).get("resolution")).isEqualTo("ACCEPTED");

                    List<Object> hashes = rows.values().stream().map(r -> r.get("invite_token_hash")).toList();
                    assertThat(hashes).allSatisfy(h -> assertThat((String) h).matches("^[0-9a-f]{64}$"));
                    assertThat(hashes.stream().distinct().count()).as("乱数で埋めたハッシュは行ごとに異なる").isEqualTo(3L);
                }
                try (var unresolved = conn.createStatement();
                     ResultSet rs = unresolved.executeQuery("SELECT COUNT(*) FROM committee_invitations WHERE resolved_at IS NULL")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).as("移行後に未解決の招集が残っていない").isZero();
                }

                // AC-A: 移行前の平文はどれも照合（hash(平文) の等値検索）に当たらない
                try (var lookup = conn.prepareStatement("SELECT COUNT(*) FROM committee_invitations "
                        + "WHERE invite_token_hash IN (SHA2(?, 256), SHA2(?, 256), SHA2(?, 256))")) {
                    lookup.setString(1, pendingPlaintext);
                    lookup.setString(2, expiredPlaintext);
                    lookup.setString(3, acceptedPlaintext);
                    try (ResultSet rs = lookup.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getLong(1)).as("移行前の平文で照合に当たる行がある").isZero();
                    }
                }
            }
        } finally {
            try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 Statement statement = root.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS " + schema);
            }
        }
    }

    /** 移行直前の版の committees へ親行を JDBC で置く。 */
    private static long insertCommitteeRow(Connection conn, int seq) throws SQLException {
        try (var insert = conn.prepareStatement("INSERT INTO committees (organization_id, name, status) "
                + "VALUES (910001, ?, 'ACTIVE')", Statement.RETURN_GENERATED_KEYS)) {
            insert.setString(1, "cmp1457-committee-" + seq);
            assertThat(insert.executeUpdate()).isEqualTo(1);
            try (ResultSet keys = insert.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    /** 移行直前の版の committee_invitations へ平文行を JDBC で置く（旧 schema には新 Entity を永続化できないため）。 */
    private static long insertPlaintextCommitteeInvitation(Connection conn, long committeeId, String plaintext,
                                                           LocalDateTime resolvedAt, String resolution) throws SQLException {
        try (var insert = conn.prepareStatement("INSERT INTO committee_invitations (committee_id, invitee_user_id, "
                + "proposed_role, invite_token, invited_by, expires_at, resolved_at, resolution) "
                + "VALUES (?, 77, 'CHAIR', ?, 88, ?, ?, ?)", Statement.RETURN_GENERATED_KEYS)) {
            insert.setLong(1, committeeId);
            insert.setString(2, plaintext);
            insert.setObject(3, LocalDateTime.of(2099, 1, 2, 3, 4, 5));
            insert.setObject(4, resolvedAt);
            insert.setString(5, resolution);
            assertThat(insert.executeUpdate()).isEqualTo(1);
            try (ResultSet keys = insert.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
