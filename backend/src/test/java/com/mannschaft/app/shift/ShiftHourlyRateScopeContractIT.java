package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftHourlyRateEntity;
import com.mannschaft.app.shift.repository.ShiftHourlyRateRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamShiftSettingsEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 認可根治戦役 Wave6 追加戦 — shift ドメイン 時給API（{@code ShiftAvailabilityController} の
 * {@code GET/POST /api/v1/shifts/hourly-rate}）の認可契約テスト（試練 / red 先行）。
 *
 * <p>閲覧の仕様（F03.5 設計書 {@code 01_db_design.md} §shift_hourly_rates
 * 「時給の閲覧権限: 本人 + ADMIN / DEPUTY_ADMIN のみ。他メンバーの時給は非公開」に準拠）:</p>
 * <ul>
 *   <li>対象が<b>本人</b>の場合 — 当該チームのメンバーであることを要求</li>
 *   <li>対象が<b>他メンバー</b>の場合 — 呼び出し元が当該チームの ADMIN/DEPUTY_ADMIN であること、
 *       かつ<b>対象ユーザーも当該チームのメンバー</b>であることを要求（BOLA 封鎖）</li>
 *   <li>SYSTEM_ADMIN は短絡しない（CMP-261125-2114）</li>
 *   <li>違反時のステータスは <b>403</b>（shift ドメインの既存規約
 *       {@code ShiftScheduleScopeContractIT} / {@code ShiftSlotScopeContractIT} に揃える）</li>
 * </ul>
 *
 * <p>CMP-261021-0659: 登録・訂正は管理者限定。実 Security フィルタと実 MySQL を通し、
 * 認証主体はリクエストの SecurityContext に設定する。本人の履歴・有効時給閲覧は維持する。</p>
 *
 * <p><b>象限</b>: 別scope ADMIN（BOLA）/ 同一チームの非ADMINメンバー / 本人 / 正当ADMIN /
 * 正当ADMINが非メンバーを対象指定（対象側 BOLA）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("shift ドメイン（時給）認可契約テスト（試練）")
class ShiftHourlyRateScopeContractIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/shifts/hourly-rate";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ShiftHourlyRateRepository hourlyRateRepository;

    @Autowired
    private UserLocaleCache userLocaleCache;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;

    private Long adminTeamAId;   // TEAM A の ADMIN（正当）
    private Long adminTeamBId;   // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberTeamAId;  // TEAM A の非 ADMIN メンバー（時給の持ち主）
    private Long memberTeamBId;  // TEAM B の非 ADMIN メンバー（TEAM A には非所属）
    private Long deputyTeamAId;
    private Long systemAdminId;
    private Authentication currentAuthentication;

    @BeforeAll
    static void prepareHourlyRateUniqueKey(@Autowired JdbcTemplate jdbcTemplate) {
        // test profile は Hibernate DDL で作成するため、V3.076 の一意制約を試験 TX 外で補う。
        // 同日訂正を本番と同じ ON DUPLICATE KEY UPDATE の契約で検証する。
        Integer indexColumns = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'shift_hourly_rates'
                  AND index_name = 'uq_shr_user_team_from'
                """, Integer.class);
        if (indexColumns == 0) {
            jdbcTemplate.execute("""
                    CREATE UNIQUE INDEX uq_shr_user_team_from
                    ON shift_hourly_rates (user_id, team_id, effective_from)
                    """);
        }
    }

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("WAVE6 時給 チームA");
        teamBId = insertTeam("WAVE6 時給 チームB");

        adminTeamAId = insertUser("wave6-rate-admin-team-a@example.com");
        adminTeamBId = insertUser("wave6-rate-admin-team-b@example.com");
        memberTeamAId = insertUser("wave6-rate-member-team-a@example.com");
        memberTeamBId = insertUser("wave6-rate-member-team-b@example.com");
        deputyTeamAId = insertUser("cmp0659-rate-deputy@example.com");
        systemAdminId = insertUser("cmp0659-rate-system-admin@example.com");

        // checkAdminOrAbove（user_roles）と checkMembership（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る（ShiftScheduleScopeContractIT 踏襲）。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, deputyTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputyTeamAId, "DEPUTY_ADMIN", teamAId, null);
        // CMP-261125-2114: シフト管理（時給の登録訂正）は MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ。
        MembershipTestHelper.grantTeamDeputyPermission(em, deputyTeamAId, teamAId, "MANAGE_SHIFTS");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);

        hourlyRateRepository.save(ShiftHourlyRateEntity.builder()
                .userId(memberTeamAId)
                .teamId(teamAId)
                .hourlyRate(new BigDecimal("1200.00"))
                .effectiveFrom(LocalDate.of(2026, 3, 1))
                .build());

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET /shifts/hourly-rate?teamId=&userId=（時給履歴取得）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /shifts/hourly-rate（時給履歴取得）")
    class ListHourlyRates {

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）がteamAメンバーの時給を参照すると403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("userId", memberTeamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("同一チームの非ADMINメンバーが他メンバーの時給を参照すると403")
        void 同一チーム非ADMINが他人の時給を参照すると403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("userId", adminTeamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("date指定でも別scope ADMINは403（BOLA）")
        void date指定でも別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("userId", memberTeamAId.toString())
                            .param("date", LocalDate.of(2026, 4, 1).toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正常系: 本人が自分の時給を参照すると200")
        void 本人は200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("userId", memberTeamAId.toString()))
                    .andExpect(status().isOk());
        }

        @Test
        void 本人は有効時給の値を閲覧できる() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("userId", memberTeamAId.toString())
                            .param("date", "2026-04-01"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].hourlyRate").value(1200));
        }

        @Test
        void 本人の未設定履歴は空配列() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamBId.toString())
                            .param("userId", memberTeamBId.toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isEmpty());
        }

        @Test
        @DisplayName("正常系: 正当ADMINが同一チームメンバーの時給を参照すると200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("userId", memberTeamAId.toString()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("正常系: 正当ADMINがdate指定で同一チームメンバーの時給を参照すると200")
        void 正当ADMINはdate指定でも200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("userId", memberTeamAId.toString())
                            .param("date", LocalDate.of(2026, 4, 1).toString()))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. POST /shifts/hourly-rate?teamId=（時給設定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST /shifts/hourly-rate（時給設定）")
    class CreateHourlyRate {

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）がteamAへ時給を書き込むと403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            long before = hourlyRateRepository.count();
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication)).param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(memberTeamAId))))
                    .andExpect(status().isForbidden());
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
        }

        @Test
        @DisplayName("同一チームの非ADMINメンバーが他メンバーの時給を書き込むと403")
        void 同一チーム非ADMINが他人の時給を書き込むと403() throws Exception {
            setAuth(memberTeamAId);
            long before = hourlyRateRepository.count();
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication)).param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(adminTeamAId))))
                    .andExpect(status().isForbidden());
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
        }

        @Test
        @DisplayName("正当ADMINでも対象が当該チーム非所属なら403（対象側BOLA）")
        void 対象が非メンバーなら403() throws Exception {
            setAuth(adminTeamAId);
            long before = hourlyRateRepository.count();
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication)).param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(memberTeamBId))))
                    .andExpect(status().isForbidden());
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
        }

        @Test
        @DisplayName("AC2: 本人でも新規登録は403で履歴が増えない")
        void 本人の新規登録は403でDB不変() throws Exception {
            setAuth(memberTeamAId);
            long before = hourlyRateRepository.count();
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication)).param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(memberTeamAId))))
                    .andExpect(status().isForbidden());
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
            assertThat(hourlyRateRepository.findByUserIdAndTeamIdAndEffectiveFrom(
                    memberTeamAId, teamAId, LocalDate.of(2026, 5, 1))).isEmpty();
        }

        @Test
        @DisplayName("AC3: 本人の同日訂正は403で保存額と履歴が変わらない")
        void 本人の同日訂正は403でDB不変() throws Exception {
            setAuth(memberTeamAId);
            long before = hourlyRateRepository.count();
            Map<String, Object> body = createBody(memberTeamAId);
            body.put("effectiveFrom", "2026-03-01");

            mockMvc.perform(post(BASE).with(authentication(currentAuthentication)).param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());

            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
            assertThat(hourlyRateRepository.findByUserIdAndTeamIdAndEffectiveFrom(
                    memberTeamAId, teamAId, LocalDate.of(2026, 3, 1)).orElseThrow().getHourlyRate())
                    .isEqualByComparingTo("1200.00");
        }

        @Test
        @DisplayName("正常系: 正当ADMINが同一チームメンバーの時給を登録すると201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            long before = hourlyRateRepository.count();
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication)).param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(memberTeamAId))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.hourlyRate").value(1500));
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before + 1);
            assertThat(hourlyRateRepository.findByUserIdAndTeamIdOrderByEffectiveFromDesc(memberTeamAId, teamAId))
                    .extracting(ShiftHourlyRateEntity::getHourlyRate)
                    .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                    .containsExactly(new BigDecimal("1500.00"), new BigDecimal("1200.00"));
        }

        private Map<String, Object> createBody(Long targetUserId) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("userId", targetUserId);
            body.put("hourlyRate", new BigDecimal("1500.00"));
            body.put("effectiveFrom", LocalDate.of(2026, 5, 1).toString());
            return body;
        }

        @Test
        void 副管理者は同日訂正ができ履歴が増えない() throws Exception {
            setAuth(deputyTeamAId);
            long before = hourlyRateRepository.count();
            Map<String, Object> body = createBody(memberTeamAId);
            body.put("effectiveFrom", "2026-03-01");
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString()).contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.hourlyRate").value(1500));
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
            assertThat(hourlyRateRepository.findByUserIdAndTeamIdAndEffectiveFrom(
                    memberTeamAId, teamAId, LocalDate.of(2026, 3, 1)).orElseThrow().getHourlyRate())
                    .isEqualByComparingTo("1500.00");
        }

        @Test
        @DisplayName("CMP-261125-2114: チームロールを持たないシステム管理者は短絡で登録できず403・DB不変")
        void システム管理者はチームロールが無ければ登録できない() throws Exception {
            setAuth(systemAdminId);
            long before = hourlyRateRepository.count();
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString()).contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(memberTeamBId))))
                    .andExpect(status().isForbidden());
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
            assertThat(hourlyRateRepository.findByUserIdAndTeamIdAndEffectiveFrom(
                    memberTeamBId, teamAId, LocalDate.of(2026, 5, 1))).isEmpty();
        }

        @Test
        void 非所属者の自己登録は403でDB不変() throws Exception {
            setAuth(memberTeamBId);
            long before = hourlyRateRepository.count();
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString()).contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(memberTeamBId))))
                    .andExpect(status().isForbidden());
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
        }

        @Test
        void 未認証の登録は401() throws Exception {
            mockMvc.perform(post(BASE).param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody(memberTeamAId))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        void 必須項目nullと非正数は400でDB不変() throws Exception {
            setAuth(adminTeamAId);
            long before = hourlyRateRepository.count();
            for (String field : List.of("userId", "hourlyRate", "effectiveFrom")) {
                Map<String, Object> body = createBody(memberTeamAId);
                body.put(field, null);
                assertInvalid(body);
            }
            for (BigDecimal rate : List.of(BigDecimal.ZERO, new BigDecimal("-1"))) {
                Map<String, Object> body = createBody(memberTeamAId);
                body.put("hourlyRate", rate);
                assertInvalid(body);
            }
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
        }

        private void assertInvalid(Map<String, Object> body) throws Exception {
            mockMvc.perform(post(BASE).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString()).contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. GET /shifts/hourly-rates/upcoming?teamId=&date=（適用開始前の時給・CMP-261014-1426）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. GET /shifts/hourly-rates/upcoming（適用開始前の時給の一括取得）")
    class ListTeamUpcomingHourlyRates {

        private static final String UPCOMING = "/api/v1/shifts/hourly-rates/upcoming";
        private static final LocalDate BASE_DATE = LocalDate.of(2026, 4, 1);

        @Test
        @DisplayName("AC-1: 基準日当日は含めず翌日は含み、未来が複数なら最も近い 1 行だけを返す")
        void 基準日より後の最も近い1行を返す() throws Exception {
            saveRate(memberTeamAId, teamAId, "1250.00", BASE_DATE);
            saveRate(memberTeamAId, teamAId, "1400.00", BASE_DATE.plusDays(30));
            saveRate(memberTeamAId, teamAId, "1300.00", BASE_DATE.plusDays(1));
            flushAndClear();

            getAs(adminTeamAId, teamAId)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].userId").value(memberTeamAId))
                    .andExpect(jsonPath("$.data[0].teamId").value(teamAId))
                    .andExpect(jsonPath("$.data[0].hourlyRate").value(1300))
                    .andExpect(jsonPath("$.data[0].effectiveFrom").value("2026-04-02"));
        }

        @Test
        @DisplayName("AC-1: 現在の時給が無い人も未来の時給があれば返り、未来の時給が無い人は含まれない")
        void 未来の時給がある人だけが返る() throws Exception {
            saveRate(deputyTeamAId, teamAId, "1300.00", BASE_DATE.plusDays(10));
            saveRate(adminTeamAId, teamAId, "1100.00", BASE_DATE);
            flushAndClear();

            getAs(adminTeamAId, teamAId)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].userId").value(deputyTeamAId));
        }

        @Test
        @DisplayName("AC-1: 未来の時給が誰にも無ければ空配列")
        void 未来の時給が無ければ空配列() throws Exception {
            getAs(adminTeamAId, teamAId)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray())
                    .andExpect(jsonPath("$.data").isEmpty());
        }

        @Test
        @DisplayName("AC-3: 同じ人の別チームの未来の時給は混ざらず、対象チームの最短行だけが返る")
        void 他チームの時給は混ざらない() throws Exception {
            MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
            saveRate(memberTeamAId, teamBId, "9999.00", BASE_DATE.plusDays(1));
            saveRate(memberTeamAId, teamAId, "1300.00", BASE_DATE.plusDays(5));
            saveRate(memberTeamBId, teamBId, "8888.00", BASE_DATE.plusDays(2));
            flushAndClear();

            getAs(adminTeamAId, teamAId)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].teamId").value(teamAId))
                    .andExpect(jsonPath("$.data[0].hourlyRate").value(1300));
        }

        @Test
        @DisplayName("AC-3: 脱退した元メンバーの未来の時給は返らない")
        void 脱退した元メンバーの時給は返らない() throws Exception {
            Long leftUserId = insertUser("cmp1426-rate-left-team-a@example.com");
            MembershipTestHelper.insertMembership(em, leftUserId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
            saveRate(leftUserId, teamAId, "9999.00", BASE_DATE.plusDays(1));
            saveRate(memberTeamAId, teamAId, "1300.00", BASE_DATE.plusDays(1));
            leave(leftUserId);

            getAs(adminTeamAId, teamAId)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].userId").value(memberTeamAId));
        }

        @Test
        @DisplayName("AC-2: MANAGE_SHIFTS 付き DEPUTY_ADMIN は 200")
        void 権限ありDEPUTYは200() throws Exception {
            getAs(deputyTeamAId, teamAId).andExpect(status().isOk());
        }

        @Test
        @DisplayName("AC-2: 時給閲覧切替 ON の権限なし DEPUTY_ADMIN は 200")
        void 切替ONの権限なしDEPUTYは200() throws Exception {
            Long deputyId = insertDeputyWithoutPermission();
            enableHourlyRateView();
            saveRate(memberTeamAId, teamAId, "1300.00", BASE_DATE.plusDays(1));
            flushAndClear();

            getAs(deputyId, teamAId)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1));
        }

        @Test
        @DisplayName("AC-2: 時給閲覧切替 OFF の権限なし DEPUTY_ADMIN は 403")
        void 切替OFFの権限なしDEPUTYは403() throws Exception {
            getAs(insertDeputyWithoutPermission(), teamAId).andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("AC-2: 一般メンバーは時給閲覧切替 ON でも 403")
        void 切替ONでもMEMBERは403() throws Exception {
            enableHourlyRateView();
            flushAndClear();

            getAs(memberTeamAId, teamAId).andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("AC-2: 他チームの ADMIN は 403")
        void 他チームADMINは403() throws Exception {
            getAs(adminTeamBId, teamAId).andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("AC-2: チームロールの無い SYSTEM_ADMIN は 403")
        void システム管理者は403() throws Exception {
            getAs(systemAdminId, teamAId).andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("AC-2: 脱退済みでロール行だけ残る ADMIN は 403")
        void 脱退済みADMINは403() throws Exception {
            leave(adminTeamAId);

            getAs(adminTeamAId, teamAId).andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("AC-2: 脱退済みでロール行だけ残る DEPUTY_ADMIN は 403")
        void 脱退済みDEPUTYは403() throws Exception {
            enableHourlyRateView();
            leave(deputyTeamAId);

            getAs(deputyTeamAId, teamAId).andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("AC-2: 未認証は 401")
        void 未認証は401() throws Exception {
            mockMvc.perform(get(UPCOMING)
                            .param("teamId", teamAId.toString())
                            .param("date", BASE_DATE.toString()))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("AC-2: teamId・date の欠落と不正な日付は 400")
        void 入力不備は400() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get(UPCOMING).with(authentication(currentAuthentication))
                            .param("date", BASE_DATE.toString()))
                    .andExpect(status().isBadRequest());
            mockMvc.perform(get(UPCOMING).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString()))
                    .andExpect(status().isBadRequest());
            for (String invalid : List.of("2026-13-01", "2026/04/01", "abc")) {
                mockMvc.perform(get(UPCOMING).with(authentication(currentAuthentication))
                                .param("teamId", teamAId.toString())
                                .param("date", invalid))
                        .andExpect(status().isBadRequest());
            }
        }

        private org.springframework.test.web.servlet.ResultActions getAs(Long actorId, Long teamId) throws Exception {
            setAuth(actorId);
            return mockMvc.perform(get(UPCOMING).with(authentication(currentAuthentication))
                    .param("teamId", teamId.toString())
                    .param("date", BASE_DATE.toString()));
        }

        private void saveRate(Long userId, Long teamId, String rate, LocalDate from) {
            hourlyRateRepository.save(ShiftHourlyRateEntity.builder()
                    .userId(userId)
                    .teamId(teamId)
                    .hourlyRate(new BigDecimal(rate))
                    .effectiveFrom(from)
                    .build());
        }

        private void flushAndClear() {
            em.flush();
            em.clear();
        }

        /** memberships.left_at を立てる（user_roles の行は残したまま＝脱退済みの状態）。 */
        private void leave(Long userId) {
            em.flush();
            em.createNativeQuery("UPDATE memberships SET left_at = created_at "
                            + "WHERE user_id = :userId AND scope_type = 'TEAM' AND scope_id = :scopeId")
                    .setParameter("userId", userId)
                    .setParameter("scopeId", teamAId)
                    .executeUpdate();
            flushAndClear();
        }

        private Long insertDeputyWithoutPermission() {
            Long userId = insertUser("cmp1426-rate-deputy-noperm@example.com");
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, userId, "DEPUTY_ADMIN", teamAId, null);
            flushAndClear();
            return userId;
        }

        private void enableHourlyRateView() {
            TeamShiftSettingsEntity settings = TeamShiftSettingsEntity.createDefault(teamAId);
            settings.updateDeputyViewToggles(false, true);
            em.persist(settings);
            em.flush();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. GET /shifts/hourly-rates?teamId=&date=（チーム時給一括取得・CMP-260912-1525）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 一括取得は他メンバーの時給を必ず含むため、単数 EP の「本人 + ADMIN/DEPUTY_ADMIN」のうち
     * <b>ADMIN/DEPUTY_ADMIN（または SYSTEM_ADMIN）だけ</b>を許可する。
     * 本人であることは根拠にならない（自分の時給しか読めない経路ではないため）。
     */
    @Nested
    @DisplayName("3. GET /shifts/hourly-rates（チーム時給一括取得）")
    class ListTeamEffectiveHourlyRates {

        private static final String BULK = "/api/v1/shifts/hourly-rates";

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）がteamAの時給を一括取得すると403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get(BULK).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("date", LocalDate.of(2026, 4, 1).toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("同一チームの非ADMINメンバーは403（自分の時給しか読めない経路ではないため本人性は根拠にならない）")
        void 同一チーム非ADMINは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get(BULK).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("date", LocalDate.of(2026, 4, 1).toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非メンバー（teamBの一般メンバー）も403")
        void 非メンバーは403() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(get(BULK).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("date", LocalDate.of(2026, 4, 1).toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正常系: 正当ADMINは200で、基準日時点で有効な時給が返る")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get(BULK).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("date", LocalDate.of(2026, 4, 1).toString()))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .jsonPath("$.data[?(@.userId == " + memberTeamAId + ")].hourlyRate")
                            .exists());
        }

        /**
         * Codex 検分 P1 の検体。
         *
         * <p>単数取得は対象ユーザーの<b>現在の所属</b>まで確認していた
         * （{@code checkHourlyRateAccess} → {@code checkMembership}）。一括取得を teamId だけで
         * 引くと、時給を設定されたあとに脱退した元メンバーの金銭情報まで返る。
         * ここではその行を実際に作って、レスポンスに<b>含まれない</b>ことを固定する。</p>
         */
        @Test
        @DisplayName("AC-5: 脱退した元メンバーの時給は返らない（在籍者のみが対象）")
        void 脱退した元メンバーの時給は返らない() throws Exception {
            // Given: teamA に在籍していた頃に時給を設定され、その後に脱退したユーザー
            Long leftUserId = insertUser("wave6-rate-left-team-a@example.com");
            MembershipTestHelper.insertMembership(em, leftUserId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
            hourlyRateRepository.save(ShiftHourlyRateEntity.builder()
                    .userId(leftUserId)
                    .teamId(teamAId)
                    .hourlyRate(new BigDecimal("9999.00"))
                    .effectiveFrom(LocalDate.of(2026, 3, 1))
                    .build());
            // 脱退させる（memberships.left_at をセット＝AccessControlService#isMember が false になる状態）
            em.flush();
            em.createNativeQuery("UPDATE memberships SET left_at = created_at "
                            + "WHERE user_id = :userId AND scope_type = 'TEAM' AND scope_id = :scopeId")
                    .setParameter("userId", leftUserId)
                    .setParameter("scopeId", teamAId)
                    .executeUpdate();
            em.flush();
            em.clear();

            // When / Then: 在籍中の memberTeamA は返り、脱退した leftUser は返らない
            setAuth(adminTeamAId);
            mockMvc.perform(get(BULK).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            .param("date", LocalDate.of(2026, 4, 1).toString()))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .jsonPath("$.data[?(@.userId == " + memberTeamAId + ")]").exists())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .jsonPath("$.data[?(@.userId == " + leftUserId + ")]").isEmpty());
        }

        @Test
        @DisplayName("基準日が適用開始日より前なら、その時給は返らない（未設定として扱われる）")
        void 適用開始前の時給は返らない() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get(BULK).with(authentication(currentAuthentication))
                            .param("teamId", teamAId.toString())
                            // 時給の effectiveFrom は 2026-03-01。その前日を基準日にする。
                            .param("date", LocalDate.of(2026, 2, 28).toString()))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .jsonPath("$.data.length()").value(0));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. 時給の上限 100,000 円（CMP-261223-1612）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. 時給の上限（CMP-261223-1612）")
    class HourlyRateUpperLimit {

        private static final String BULK = "/api/v1/shifts/hourly-rates";
        private static final LocalDate EXISTING_FROM = LocalDate.of(2026, 3, 1);
        private static final LocalDate NEW_FROM = LocalDate.of(2026, 5, 1);

        @ParameterizedTest
        @ValueSource(strings = {"100000", "0.01"})
        @DisplayName("AC-1: 上限ちょうどと最小の端数は 201 で、保存値も同じ")
        void 上限ちょうどと最小値は登録できる(String rate) throws Exception {
            long before = hourlyRateRepository.count();
            postAs(adminTeamAId, rate, NEW_FROM).andExpect(status().isCreated());
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before + 1);
            assertThat(rateOn(NEW_FROM).getHourlyRate()).isEqualByComparingTo(rate);
        }

        @ParameterizedTest
        @ValueSource(strings = {"100000.01", "100001", "100000000"})
        @DisplayName("AC-2/3: 上限超過（DECIMAL の桁あふれを含む）は 400 で、上限額入りの文言が付き、行は増えない")
        void 上限超過の新規登録は400でDB不変(String rate) throws Exception {
            long before = hourlyRateRepository.count();
            assertOverLimit(postAs(adminTeamAId, rate, NEW_FROM));
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
        }

        @ParameterizedTest
        @ValueSource(strings = {"100000.01", "100001", "100000000"})
        @DisplayName("AC-2/3: 同じ日への上限超過の再登録は 400 で、既存の金額が変わらない")
        void 上限超過の同日訂正は400で既存値不変(String rate) throws Exception {
            long before = hourlyRateRepository.count();
            assertOverLimit(postAs(adminTeamAId, rate, EXISTING_FROM));
            assertUnchanged(before);
        }

        @ParameterizedTest
        @CsvSource({
                "ja, en, 時給",
                "en, ja, hourly",
                "zh, ja, 时薪",
                "ko, ja, 시급",
                "es, ja, hora",
                "de, ja, stunden"
        })
        @DisplayName("AC-5: 上限超過の文言は Accept-Language より利用者の言語が優先され、時給の専用文言で返る")
        void 上限超過の文言は利用者の言語(String userLocale, String acceptLanguage, String hourlyRateWord) throws Exception {
            em.createNativeQuery("UPDATE users SET locale = :locale WHERE id = :id")
                    .setParameter("locale", userLocale)
                    .setParameter("id", adminTeamAId)
                    .executeUpdate();
            userLocaleCache.clear();
            try {
                setAuth(adminTeamAId);
                String message = assertOverLimit(mockMvc.perform(request("100001", NEW_FROM)
                        .with(authentication(currentAuthentication))
                        .header("Accept-Language", acceptLanguage)));
                assertThat(message).containsIgnoringCase(hourlyRateWord);
            } finally {
                // テスト TX の巻き戻し後に、この利用者の言語をキャッシュへ残さない
                userLocaleCache.clear();
            }
        }

        @Test
        @DisplayName("AC-6: 権限なし・他チーム管理者・SYSTEM_ADMIN の超過額は入力検証が先で 400、DB 不変")
        void 権限なしの超過額は400でDB不変() throws Exception {
            long before = hourlyRateRepository.count();
            for (Long actorId : List.of(memberTeamAId, adminTeamBId, systemAdminId)) {
                assertOverLimit(postAs(actorId, "100001", EXISTING_FROM));
            }
            assertUnchanged(before);
        }

        @Test
        @DisplayName("AC-6: 未認証は正しい金額でも超過額でも 401、DB 不変")
        void 未認証は金額によらず401でDB不変() throws Exception {
            long before = hourlyRateRepository.count();
            for (String rate : List.of("100000", "100001")) {
                mockMvc.perform(request(rate, EXISTING_FROM)).andExpect(status().isUnauthorized());
            }
            assertUnchanged(before);
        }

        @Test
        @DisplayName("AC-12: 既存の上限超過の行は、履歴・日付指定・一括の GET で元額のまま返る")
        void 既存の超過行は元額で読める() throws Exception {
            saveExcessRate(NEW_FROM);
            String userId = memberTeamAId.toString();
            getAs(BASE, "userId", userId).andExpect(jsonPath("$.data[0].hourlyRate").value(150000));
            getAs(BASE, "userId", userId, "date", NEW_FROM.toString())
                    .andExpect(jsonPath("$.data[0].hourlyRate").value(150000));
            getAs(BULK, "date", NEW_FROM.toString())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].hourlyRate").value(150000));
        }

        @Test
        @DisplayName("AC-12: 適用開始前の上限超過の行は upcoming で元額・開始日のまま返る")
        void 適用開始前の超過行は元額で読める() throws Exception {
            saveExcessRate(NEW_FROM);
            assertUpcoming(150000);
        }

        @Test
        @DisplayName("AC-12: 既存の超過行へ超過額で再保存すると 400 で、id・金額・件数が変わらない")
        void 既存の超過行への超過額の再保存は400で不変() throws Exception {
            Long id = saveExcessRate(NEW_FROM);
            long before = hourlyRateRepository.count();
            assertOverLimit(postAs(adminTeamAId, "150000", NEW_FROM));
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
            assertThat(rateOn(NEW_FROM).getId()).isEqualTo(id);
            assertThat(rateOn(NEW_FROM).getHourlyRate()).isEqualByComparingTo("150000");
        }

        @Test
        @DisplayName("AC-12: 既存の超過行を上限額へ訂正すると 201 で、同じ id・同じ開始日・件数不変")
        void 既存の超過行は上限額へ訂正できる() throws Exception {
            Long id = saveExcessRate(NEW_FROM);
            long before = hourlyRateRepository.count();
            postAs(adminTeamAId, "100000", NEW_FROM)
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.id").value(id))
                    .andExpect(jsonPath("$.data.effectiveFrom").value(NEW_FROM.toString()));
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
            assertThat(rateOn(NEW_FROM).getId()).isEqualTo(id);
            assertThat(rateOn(NEW_FROM).getHourlyRate()).isEqualByComparingTo("100000");
            assertUpcoming(100000);
        }

        private MockHttpServletRequestBuilder request(String rate, LocalDate from) throws Exception {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("userId", memberTeamAId);
            body.put("hourlyRate", new BigDecimal(rate));
            body.put("effectiveFrom", from.toString());
            return post(BASE).param("teamId", teamAId.toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body));
        }

        private ResultActions postAs(Long actorId, String rate, LocalDate from) throws Exception {
            setAuth(actorId);
            return mockMvc.perform(request(rate, from).with(authentication(currentAuthentication)));
        }

        /** 400 COMMON_001・hourlyRate の項目エラー 1 件・上限額入りの文言を確かめ、その文言を返す。 */
        private String assertOverLimit(ResultActions result) throws Exception {
            String json = result.andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                    .andExpect(jsonPath("$.error.fieldErrors.length()").value(1))
                    .andExpect(jsonPath("$.error.fieldErrors[0].field").value("hourlyRate"))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            String message = objectMapper.readTree(json).at("/error/fieldErrors/0/message").asText();
            // 桁区切りは言語で異なる（100,000 / 100.000）ので数字だけを見る
            assertThat(message.replaceAll("[^0-9]", "")).isEqualTo("100000");
            return message;
        }

        private void assertUnchanged(long before) {
            em.clear();
            assertThat(hourlyRateRepository.count()).isEqualTo(before);
            assertThat(rateOn(EXISTING_FROM).getHourlyRate()).isEqualByComparingTo("1200");
        }

        private ShiftHourlyRateEntity rateOn(LocalDate from) {
            return hourlyRateRepository.findByUserIdAndTeamIdAndEffectiveFrom(memberTeamAId, teamAId, from).orElseThrow();
        }

        /** 上限を設ける前に登録された行（入力検証を通らない額）を直接置く。 */
        private Long saveExcessRate(LocalDate from) {
            Long id = hourlyRateRepository.save(ShiftHourlyRateEntity.builder()
                    .userId(memberTeamAId)
                    .teamId(teamAId)
                    .hourlyRate(new BigDecimal("150000.00"))
                    .effectiveFrom(from)
                    .build()).getId();
            em.flush();
            em.clear();
            return id;
        }

        private void assertUpcoming(int rate) throws Exception {
            getAs(BULK + "/upcoming", "date", NEW_FROM.minusDays(1).toString())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].hourlyRate").value(rate))
                    .andExpect(jsonPath("$.data[0].effectiveFrom").value(NEW_FROM.toString()));
        }

        private ResultActions getAs(String path, String... params) throws Exception {
            setAuth(adminTeamAId);
            MockHttpServletRequestBuilder builder = get(path).with(authentication(currentAuthentication))
                    .param("teamId", teamAId.toString());
            for (int i = 0; i < params.length; i += 2) {
                builder.param(params[i], params[i + 1]);
            }
            return mockMvc.perform(builder).andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuth(Long userId) {
        currentAuthentication = new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of());
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'WAVE6', 'テスト', 'WAVE6 テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
