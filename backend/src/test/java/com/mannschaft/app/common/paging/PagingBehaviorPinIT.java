package com.mannschaft.app.common.paging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.actionmemo.entity.ActionMemoEntity;
import com.mannschaft.app.actionmemo.repository.ActionMemoRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261204-1815 AC-12: 第1段で<b>変えない</b>既存のページング補正を固定する（pin）。
 *
 * <p>第1段は生の {@code PageRequest.of} を {@code PageRequests} へ寄せて不正値を 400 にするが、
 * 既に補正で 200 を返している経路の契約は変えない。誤って横展開して 400 化しないよう、現行挙動を固定する。
 * 既存挙動の固定なので、このクラスは<b>初めから緑</b>である（red の証拠には使わない）。</p>
 * <ul>
 *   <li>Spring の {@code Pageable} 引数（application.yml {@code spring.data.web.pageable}）:
 *       page=-1 → 0、size=0 → 既定 20、size=100000 → 100（{@code GET /api/v1/notifications}）</li>
 *   <li>行動メモ一覧の limit 補正（{@code ActionMemoService#normalizeLimit}）:
 *       limit=200 → 200、0 / -1 → 既定 50、201 → 上限 200（{@code GET /api/v1/action-memos}）</li>
 * </ul>
 * <p>他の既存契約（BlogPostListScopeVisibilityIT AC-13 の丸め 200、Recruitment / GlobalSearch の {@code @Max} 400、
 * ActivityControllerTest の {@code @Min} 400）は各既存テストがそのまま固定している。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261204-1815 AC-12 既存のページング補正（Pageable・行動メモ limit）の固定")
class PagingBehaviorPinIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ActionMemoRepository actionMemoRepository;

    @PersistenceContext
    private EntityManager em;

    private Long userId;

    @BeforeEach
    void setUp() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = UserEntity.builder().email("paging-pin-" + key + "@example.com")
                .lastName("試練").firstName("固定").displayName("ページング固定").isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(u);
        userId = u.getId();
        em.flush();
    }

    @Test
    @DisplayName("Pageable 引数: page=-1 → 0、size=0 → 20、size=100000 → 100（いずれも 200）")
    void AC12_Pageable引数の既存補正を固定する() throws Exception {
        JsonNode negativePage = getJson("/api/v1/notifications?page=-1");
        assertThat(negativePage.path("meta").path("page").asInt()).isZero();

        JsonNode zeroSize = getJson("/api/v1/notifications?size=0");
        assertThat(zeroSize.path("meta").path("size").asInt()).isEqualTo(20);

        JsonNode hugeSize = getJson("/api/v1/notifications?size=100000");
        assertThat(hugeSize.path("meta").path("size").asInt()).isEqualTo(100);
    }

    @Test
    @DisplayName("行動メモ limit: 200 → 200、0 / -1 → 50、201 → 200（いずれも 200）")
    void AC12_行動メモのlimit補正を固定する() throws Exception {
        List<ActionMemoEntity> memos = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            memos.add(ActionMemoEntity.builder()
                    .userId(userId).memoDate(LocalDate.now()).content("ページング固定 " + i)
                    .build());
        }
        actionMemoRepository.saveAll(memos);
        em.flush();
        em.clear();

        assertThat(getJson("/api/v1/action-memos?limit=200").path("data").size()).isEqualTo(200);
        assertThat(getJson("/api/v1/action-memos?limit=0").path("data").size()).isEqualTo(50);
        assertThat(getJson("/api/v1/action-memos?limit=-1").path("data").size()).isEqualTo(50);
        assertThat(getJson("/api/v1/action-memos?limit=201").path("data").size()).isEqualTo(200);
    }

    private JsonNode getJson(String url) throws Exception {
        var res = mockMvc.perform(get(url).with(user(userId.toString()))).andReturn().getResponse();
        assertThat(res.getStatus()).as(url).isEqualTo(200);
        return objectMapper.readTree(res.getContentAsString(StandardCharsets.UTF_8));
    }
}
