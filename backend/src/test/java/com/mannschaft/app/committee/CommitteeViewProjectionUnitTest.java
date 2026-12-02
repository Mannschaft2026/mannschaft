package com.mannschaft.app.committee;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mannschaft.app.committee.controller.CommitteeController;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteePurposeTag;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.committee.service.CommitteeService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.committee.dto.CommitteeViewLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Constructor;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 委員会の閲覧段階（非委員向け縮小表示 / 委員・管理者向け全項目）の判定を、DB 無しの単体で固定する（CMP-261126-1101 試練）。
 *
 * <p>実 {@link CommitteeController} と実 {@link CommitteeService} を、リポジトリと {@link AccessControlService} だけを
 * Mockito に差し替えて組み立てる。コンストラクタは型で引数を解決して呼ぶので、実装で依存が増えても
 * （増えた依存は Mockito の mock で埋まる）本テストは壊れない。判定は JSON のキー集合で行い、
 * 非委員向け DTO の型名には依存しない。</p>
 *
 * <p>一覧の N+1 は「委員会 1 件と 6 件で、委員会メンバーリポジトリ・認可サービスへの呼び出し回数が変わらない」ことで検査する。</p>
 */
class CommitteeViewProjectionUnitTest {

    private static final Long ORG_ID = 1L;
    private static final Long NON_MEMBER = 100L;
    private static final Long ACTIVE_MEMBER = 200L;
    private static final Long ADMIN = 300L;
    private static final Long COMMITTEE_ID = 10L;
    private static final String DESCRIPTION = "単体の説明文";

    private final List<CommitteeEntity> world = new ArrayList<>();
    private CommitteeRepository committeeRepository;
    private CommitteeMemberRepository committeeMemberRepository;
    private AccessControlService accessControlService;
    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json()
            .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();

    @BeforeEach
    void setUp() throws Exception {
        committeeRepository = Mockito.mock(CommitteeRepository.class, worldAnswer());
        committeeMemberRepository = Mockito.mock(CommitteeMemberRepository.class);
        accessControlService = Mockito.mock(AccessControlService.class);
        stubOrganization();

        Map<Class<?>, Object> provided = new HashMap<>();
        provided.put(CommitteeRepository.class, committeeRepository);
        provided.put(CommitteeMemberRepository.class, committeeMemberRepository);
        provided.put(AccessControlService.class, accessControlService);
        provided.put(ScopeContentAccessGate.class, new ScopeContentAccessGate(
                accessControlService, Mockito.mock(MembersOnlyTeamQuery.class)));
        CommitteeService service = construct(CommitteeService.class, provided);
        provided.put(CommitteeService.class, service);
        CommitteeController controller = construct(CommitteeController.class, provided);

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(new StaticMessageSource()))
                .setCustomArgumentResolvers(new PageableHandlerMethodArgumentResolver())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void 非委員のNAME_ONLY詳細は開示フラグ既定で名前だけ() throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        assertThat(keys(detail(NON_MEMBER, 200))).isEqualTo(CommitteeNameOnlyProjectionIT.BASE_KEYS);
    }

    @Test
    void 非委員のNAME_ONLY詳細は開示を選んだ状態と期間だけを足す() throws Exception {
        CommitteeEntity committee = committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        // 開示フラグのフィールドが無い間はここで失敗する（未実装による red）
        ReflectionTestUtils.setField(committee, "discloseStatus", true);
        ReflectionTestUtils.setField(committee, "disclosePeriod", true);
        Set<String> expected = new LinkedHashSet<>(CommitteeNameOnlyProjectionIT.BASE_KEYS);
        expected.addAll(List.of("status", "startDate", "endDate"));
        assertThat(keys(detail(NON_MEMBER, 200))).isEqualTo(expected);
    }

    @Test
    void 非委員のNAME_AND_PURPOSE詳細は目的タグと説明文を常に足す() throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_AND_PURPOSE, CommitteeStatus.ACTIVE);
        Set<String> expected = new LinkedHashSet<>(CommitteeNameOnlyProjectionIT.BASE_KEYS);
        expected.addAll(List.of("purposeTag", "description"));
        JsonNode data = detail(NON_MEMBER, 200);
        assertThat(keys(data)).isEqualTo(expected);
        assertThat(data.path("description").asText()).isEqualTo(DESCRIPTION);
    }

    @Test
    void 現役委員の詳細は全項目と開示設定とmyRole() throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        activeMember(COMMITTEE_ID);
        JsonNode data = detail(ACTIVE_MEMBER, 200);
        assertThat(keys(data)).containsAll(CommitteeNameOnlyProjectionIT.FULL_DETAIL_KEYS);
        assertThat(data.path("myRole").asText()).isEqualTo("VICE_CHAIR");
        assertThat(data.path("createdBy").asLong()).isEqualTo(999L);
    }

    @Test
    void 委員でない組織ADMINの詳細は全項目でmyRoleはnullのキーとして存在() throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.HIDDEN, CommitteeStatus.ACTIVE);
        JsonNode data = detail(ADMIN, 200);
        assertThat(keys(data)).containsAll(CommitteeNameOnlyProjectionIT.FULL_DETAIL_KEYS);
        assertThat(data.has("myRole")).isTrue();
        assertThat(data.path("myRole").isNull()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = CommitteeStatus.class, names = {"DRAFT", "CANCELLED_DRAFT"})
    void 草案は非委員の詳細で404(CommitteeStatus draft) throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_AND_PURPOSE, draft);
        MockHttpServletResponse response = detailRaw(NON_MEMBER);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(404);
        assertThat(objectMapper.readTree(response.getContentAsString()).has("data")).isFalse();
    }

    @Test
    void 一覧は非委員の各行を詳細と同じ縮小表示のキー集合で返す() throws Exception {
        for (long id = 10; id <= 12; id++) {
            committee(id, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        }
        JsonNode content = list(NON_MEMBER).path("content");
        assertThat(content).hasSize(3);
        content.forEach(item -> assertThat(keys(item)).isEqualTo(CommitteeNameOnlyProjectionIT.BASE_KEYS));
    }

    @Test
    void 一覧は委員会の件数で役割取得と認可判定の呼び出し回数が増えない() throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        int single = listInvocations();

        for (long id = 11; id <= 15; id++) {
            committee(id, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        }
        Mockito.clearInvocations(committeeMemberRepository, accessControlService);
        assertThat(list(NON_MEMBER).path("content")).hasSize(6);
        int many = invocationCount();
        assertThat(many).as("委員会 1 件=%s 回、6 件=%s 回（N+1 にしない）", single, many).isEqualTo(single);
    }

    @Test
    void 一覧は管理者判定を1回だけ行う() throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        for (Long actor : List.of(NON_MEMBER, ADMIN)) {
            Mockito.clearInvocations(accessControlService);
            list(actor);
            verify(accessControlService, times(1)).isAdminOrAbove(eq(actor), eq(ORG_ID), anyString());
        }
    }

    @ParameterizedTest
    @CsvSource({"status", "startDate", "endDate", "purposeTag", "description"})
    void 非管理者の一覧は隠した項目での並び替えを400で拒否し管理者は通す(String property) throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        login(NON_MEMBER);
        MockHttpServletResponse rejected = mockMvc.perform(get("/api/v1/organizations/{orgId}/committees", ORG_ID)
                .param("sort", property + ",asc")).andReturn().getResponse();
        assertThat(rejected.getStatus()).as(rejected.getContentAsString()).isEqualTo(400);
        assertThat(objectMapper.readTree(rejected.getContentAsString()).path("error").path("code").asText())
                .isEqualTo("COMMON_001");

        login(ADMIN);
        MockHttpServletResponse allowed = mockMvc.perform(get("/api/v1/organizations/{orgId}/committees", ORG_ID)
                .param("sort", property + ",asc")).andReturn().getResponse();
        assertThat(allowed.getStatus()).as(allowed.getContentAsString()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource({"id", "name", "createdAt"})
    void 非管理者の一覧は許可リスト内の項目で並び替えられる(String property) throws Exception {
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        login(NON_MEMBER);
        MockHttpServletResponse allowed = mockMvc.perform(get("/api/v1/organizations/{orgId}/committees", ORG_ID)
                .param("sort", property + ",desc")).andReturn().getResponse();
        assertThat(allowed.getStatus()).as(allowed.getContentAsString()).isEqualTo(200);
    }

    @ParameterizedTest
    @EnumSource(value = CommitteeStatus.class, names = {"DRAFT", "CANCELLED_DRAFT"})
    void 草案の作成者本人は委員でなくても詳細と一覧で全項目を受け取る(CommitteeStatus draft) throws Exception {
        CommitteeEntity own = committee(COMMITTEE_ID, CommitteeVisibility.HIDDEN, draft);
        ReflectionTestUtils.setField(own, "createdBy", NON_MEMBER);

        JsonNode detail = detail(NON_MEMBER, 200);
        assertThat(keys(detail)).containsAll(CommitteeNameOnlyProjectionIT.FULL_DETAIL_KEYS);
        assertThat(detail.path("viewLevel").asText()).isEqualTo("FULL");
        JsonNode item = list(NON_MEMBER).path("content").get(0);
        assertThat(item.path("viewLevel").asText()).isEqualTo("FULL");
        assertThat(item.path("description").isMissingNode()).isTrue();
    }

    @Test
    void 草案でない委員会では作成者でも委員でなければ縮小表示() throws Exception {
        CommitteeEntity own = committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        ReflectionTestUtils.setField(own, "createdBy", NON_MEMBER);
        assertThat(detail(NON_MEMBER, 200).path("viewLevel").asText()).isEqualTo("LIMITED");
    }

    @Test
    void 閲覧段階の判定は草案の作成者だけを追加で全項目にする() {
        assertThat(CommitteeViewLevel.resolve(false, null)).isEqualTo(CommitteeViewLevel.LIMITED);
        assertThat(CommitteeViewLevel.resolve(false, null, false)).isEqualTo(CommitteeViewLevel.LIMITED);
        assertThat(CommitteeViewLevel.resolve(false, null, true)).isEqualTo(CommitteeViewLevel.FULL);
        assertThat(CommitteeViewLevel.resolve(true, null, false)).isEqualTo(CommitteeViewLevel.FULL);
        assertThat(CommitteeViewLevel.resolve(false, CommitteeRole.MEMBER, false)).isEqualTo(CommitteeViewLevel.FULL);
    }

    @Test
    void 親組織に在籍しない委員長のPATCHは不在と同じ404で何も保存しない() throws Exception {
        // CMP-261125-2349 X2/X9: 旧期待値は 403（COMMON_002）。親組織に在籍しない委員（残存所属。PR #4424）は
        // 委員会に「見えない」利用者なので、不在 ID と同じ 404 にする（403 だと委員会の実在が判別できる）。
        committee(COMMITTEE_ID, CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE);
        activeMember(COMMITTEE_ID);
        when(accessControlService.isMember(eq(ACTIVE_MEMBER), eq(ORG_ID), anyString())).thenReturn(false);

        login(ACTIVE_MEMBER);
        MockHttpServletResponse response = mockMvc.perform(patch("/api/v1/committees/{id}", COMMITTEE_ID)
                .contentType(MediaType.APPLICATION_JSON).content("{\"description\":\"書換え\"}"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(404);
        JsonNode error = objectMapper.readTree(response.getContentAsString());
        assertThat(error.has("data")).isFalse();
        assertThat(error.path("error").path("code").asText()).isEqualTo("COMMITTEE_NOT_FOUND");
        verify(committeeRepository, never()).save(any());
    }

    // ========================================
    // ヘルパ
    // ========================================

    private int listInvocations() throws Exception {
        Mockito.clearInvocations(committeeMemberRepository, accessControlService);
        assertThat(list(NON_MEMBER).path("content")).hasSize(1);
        return invocationCount();
    }

    private int invocationCount() {
        Collection<?> members = Mockito.mockingDetails(committeeMemberRepository).getInvocations();
        Collection<?> access = Mockito.mockingDetails(accessControlService).getInvocations();
        return members.size() + access.size();
    }

    private JsonNode detail(Long actor, int expected) throws Exception {
        MockHttpServletResponse response = detailRaw(actor);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(expected);
        return objectMapper.readTree(response.getContentAsString()).path("data");
    }

    private MockHttpServletResponse detailRaw(Long actor) throws Exception {
        login(actor);
        return mockMvc.perform(get("/api/v1/committees/{id}", COMMITTEE_ID)).andReturn().getResponse();
    }

    private JsonNode list(Long actor) throws Exception {
        login(actor);
        MockHttpServletResponse response = mockMvc.perform(get("/api/v1/organizations/{orgId}/committees", ORG_ID)
                .param("page", "0").param("size", "20")).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(response.getContentAsString()).path("data");
    }

    private static void login(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> keys = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private CommitteeEntity committee(Long id, CommitteeVisibility visibility, CommitteeStatus status) {
        CommitteeEntity committee = CommitteeEntity.builder().organizationId(ORG_ID).name("単体-" + id)
                .description(DESCRIPTION).purposeTag(CommitteePurposeTag.ELECTION)
                .startDate(LocalDate.of(2026, 4, 1)).endDate(LocalDate.of(2027, 3, 31))
                .visibilityToOrg(visibility).status(status).createdBy(999L).build();
        ReflectionTestUtils.setField(committee, "id", id);
        ReflectionTestUtils.setField(committee, "createdAt", LocalDateTime.of(2026, 1, 1, 0, 0));
        ReflectionTestUtils.setField(committee, "updatedAt", LocalDateTime.of(2026, 1, 2, 0, 0));
        world.add(committee);
        return committee;
    }

    private void activeMember(Long committeeId) {
        CommitteeMemberEntity member = CommitteeMemberEntity.builder().committeeId(committeeId).userId(ACTIVE_MEMBER)
                .role(CommitteeRole.VICE_CHAIR).joinedAt(LocalDateTime.now()).build();
        when(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, ACTIVE_MEMBER))
                .thenReturn(Optional.of(member));
        when(committeeMemberRepository.existsByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, ACTIVE_MEMBER))
                .thenReturn(true);
        when(committeeMemberRepository.findActiveCommitteeIdsByUserId(ACTIVE_MEMBER)).thenReturn(List.of(committeeId));
        when(committeeMemberRepository.findByCommitteeIdAndLeftAtIsNull(committeeId)).thenReturn(List.of(member));
    }

    /** 3 人とも ORG_ID の在籍者。ADMIN だけが組織管理者。checkMembership は既定で例外を投げない（在籍扱い）。 */
    private void stubOrganization() {
        for (Long user : List.of(NON_MEMBER, ACTIVE_MEMBER, ADMIN)) {
            boolean admin = ADMIN.equals(user);
            when(accessControlService.isMember(eq(user), eq(ORG_ID), anyString())).thenReturn(true);
            when(accessControlService.isMemberOrDescendant(eq(user), eq(ORG_ID), anyString())).thenReturn(true);
            when(accessControlService.isRegularMemberOrAbove(eq(user), eq(ORG_ID), anyString())).thenReturn(true);
            when(accessControlService.isAdminOrAbove(eq(user), eq(ORG_ID), anyString())).thenReturn(admin);
            when(accessControlService.isAdmin(eq(user), eq(ORG_ID), anyString())).thenReturn(admin);
            when(accessControlService.findAffiliatedScopeIds(eq(user), anyString())).thenReturn(Set.of(ORG_ID));
            when(accessControlService.findAdminOrAboveScopeIds(eq(user), anyString()))
                    .thenReturn(admin ? Set.of(ORG_ID) : Set.of());
            when(accessControlService.getRoleName(eq(user), eq(ORG_ID), anyString()))
                    .thenReturn(admin ? "ADMIN" : "MEMBER");
            when(accessControlService.resolveEffectiveRoleName(eq(user), eq(ORG_ID), anyString()))
                    .thenReturn(admin ? "ADMIN" : "MEMBER");
            when(accessControlService.hasRoleOrAbove(eq(user), eq(ORG_ID), anyString(), any()))
                    .thenAnswer(inv -> admin || !"ADMIN".equals(inv.getArgument(3))
                            && !"DEPUTY_ADMIN".equals(inv.getArgument(3)));
        }
    }

    /**
     * CommitteeRepository の mock 既定応答。どのクエリ名で呼ばれても「世界」にある委員会を返す
     * （可視性・状態の絞り込みを DB クエリで行う実装でも、本テストの世界は全件 ACTIVE の可視委員会なので結果が変わらない）。
     * 単一取得（Optional）は第 1 引数の ID で引く。
     */
    private Answer<Object> worldAnswer() {
        return (InvocationOnMock invocation) -> {
            Class<?> type = invocation.getMethod().getReturnType();
            Object[] args = invocation.getArguments();
            if (Page.class.isAssignableFrom(type)) {
                Pageable pageable = Pageable.unpaged();
                for (Object arg : args) {
                    if (arg instanceof Pageable p) {
                        pageable = p;
                    }
                }
                return new PageImpl<>(new ArrayList<>(world), pageable, world.size());
            }
            if (Optional.class.equals(type)) {
                Object key = args.length > 0 ? args[0] : null;
                return world.stream().filter(c -> c.getId().equals(key)).findFirst();
            }
            if (List.class.isAssignableFrom(type)) {
                return new ArrayList<>(world);
            }
            return Mockito.RETURNS_DEFAULTS.answer(invocation);
        };
    }

    /** 最大引数のコンストラクタを、型で解決した依存（無ければ mock）で呼ぶ。 */
    @SuppressWarnings("unchecked")
    private static <T> T construct(Class<T> type, Map<Class<?>, Object> provided) throws Exception {
        Constructor<?> ctor = null;
        for (Constructor<?> candidate : type.getDeclaredConstructors()) {
            if (ctor == null || candidate.getParameterCount() > ctor.getParameterCount()) {
                ctor = candidate;
            }
        }
        Object[] args = new Object[ctor.getParameterCount()];
        Class<?>[] params = ctor.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            Object value = null;
            for (Map.Entry<Class<?>, Object> entry : provided.entrySet()) {
                if (params[i].isAssignableFrom(entry.getKey())) {
                    value = entry.getValue();
                }
            }
            if (value == null && params[i].getSimpleName().equals("CommitteeAccessGuard")) {
                value = construct(params[i], provided);
            }
            args[i] = value != null ? value : Mockito.mock(params[i]);
        }
        ctor.setAccessible(true);
        return (T) ctor.newInstance(args);
    }
}
