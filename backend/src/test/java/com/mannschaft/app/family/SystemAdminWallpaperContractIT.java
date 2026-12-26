package com.mannschaft.app.family;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.family.entity.TemplateWallpaperEntity;
import com.mannschaft.app.family.repository.TemplateWallpaperRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261224-1648: テンプレート壁紙の管理 API 契約テスト。
 *
 * <p>画像は署名付き URL で直接アップロードし、サーバーが採番したキーだけを受け付ける。
 * 公開の切替は行を残し、削除は別の操作。外部境界の R2 だけをモックする。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("テンプレート壁紙管理 API の契約テスト")
class SystemAdminWallpaperContractIT extends AbstractMySqlIntegrationTest {

    private static final String PATH = "/api/v1/system-admin/template-wallpapers";
    private static final String KEY = "template-wallpapers/0f8fad5b-d9cb-469f-a165-70867728950e.png";
    private static final String SIGNED = "https://r2.example.test/signed";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private TemplateWallpaperRepository repository;
    @PersistenceContext private EntityManager em;

    @MockitoBean
    private R2StorageService r2StorageService;

    @BeforeEach
    void setUp() {
        MembershipTestHelper.insertActiveUser(em, 920924801L);
        em.flush();
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class)))
                .willAnswer(i -> new PresignedUploadResult(SIGNED, i.getArgument(0), 600));
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class))).willReturn(SIGNED);
        given(r2StorageService.objectExists(anyString())).willReturn(true);
        given(r2StorageService.getObjectSize(anyString())).willReturn(1024L);
    }

    private ResultActions postJson(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private static Map<String, Object> createBody(String imageKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateSlug", "*");
        body.put("name", "契約テスト壁紙");
        body.put("imageUrl", imageKey);
        body.put("thumbnailUrl", imageKey);
        body.put("category", "FUN");
        body.put("sortOrder", 7);
        return body;
    }

    private Long saveRow() {
        Long id = repository.save(TemplateWallpaperEntity.builder()
                .templateSlug("*").name("既存").imageUrl(KEY).thumbnailUrl(KEY)
                .category(WallpaperCategory.DEFAULT).sortOrder(0).build()).getId();
        em.flush();
        em.clear();
        return id;
    }

    private ResultActions patchStatus(Long id, String json) throws Exception {
        return mockMvc.perform(patch(PATH + "/" + id).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("アップロード URL はサーバーがキーを採番して返す")
    void uploadUrlIsIssued() throws Exception {
        postJson(PATH + "/upload-url", Map.of("contentType", "image/webp", "fileSize", 10 * 1024 * 1024))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.uploadUrl").value(SIGNED))
                .andExpect(jsonPath("$.data.r2Key").value(org.hamcrest.Matchers.matchesPattern(
                        "template-wallpapers/[0-9a-f-]{36}\\.webp")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"contentType\":\"image/gif\",\"fileSize\":10}",
            "{\"contentType\":\"image/svg+xml\",\"fileSize\":10}",
            "{\"contentType\":\"image/png\",\"fileSize\":0}",
            "{\"contentType\":\"image/png\",\"fileSize\":-1}",
            "{\"contentType\":\"image/png\",\"fileSize\":10485761}",
            "{\"contentType\":\"image/png\"}",
    })
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("許可しない形式・サイズのアップロード URL は 400")
    void uploadUrlRejectsInvalidFile(String json) throws Exception {
        mockMvc.perform(post(PATH + "/upload-url").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("アップロードしたキーで作成でき、応答は署名付き表示 URL")
    void createWithUploadedKey() throws Exception {
        long before = repository.count();
        postJson(PATH, createBody(KEY))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.imageUrl").value(SIGNED))
                .andExpect(jsonPath("$.data.thumbnailUrl").value(SIGNED))
                .andExpect(jsonPath("$.data.category").value("FUN"))
                .andExpect(jsonPath("$.data.active").value(true));
        assertThat(repository.count()).isEqualTo(before + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "data:image/png;base64,iVBORw0KGgo=",
            "https://example.com/a.png",
            "/wallpapers/common/white.webp",
            "receipt/logo/0f8fad5b-d9cb-469f-a165-70867728950e.png",
            "template-wallpapers/../receipt/a.png",
            "template-wallpapers/a.png",
    })
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("専用 prefix の採番キー以外は 400")
    void createRejectsOtherValues(String value) throws Exception {
        long before = repository.count();
        postJson(PATH, createBody(value)).andExpect(status().isBadRequest());
        assertThat(repository.count()).isEqualTo(before);
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("実体の無いキーは 400")
    void createRejectsMissingObject() throws Exception {
        given(r2StorageService.objectExists(KEY)).willReturn(false);
        postJson(PATH, createBody(KEY)).andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("10MB を超える実体は 400")
    void createRejectsOversizedObject() throws Exception {
        given(r2StorageService.getObjectSize(KEY)).willReturn(10L * 1024 * 1024 + 1);
        postJson(PATH, createBody(KEY)).andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("slug が無い作成は 400")
    void createRequiresSlug() throws Exception {
        Map<String, Object> body = createBody(KEY);
        body.remove("templateSlug");
        postJson(PATH, body).andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("シードの静的パスは一覧でそのまま返る")
    void seedPathsAreReturnedAsIs() throws Exception {
        repository.save(TemplateWallpaperEntity.builder()
                .templateSlug("aaa-seed").name("静的").imageUrl("/wallpapers/x.webp")
                .thumbnailUrl("/wallpapers/x_thumb.webp").category(WallpaperCategory.DEFAULT).sortOrder(0).build());
        em.flush();
        mockMvc.perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.templateSlug=='aaa-seed')].imageUrl").value("/wallpapers/x.webp"));
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("公開の切替は行を残し、再公開できる")
    void toggleKeepsRow() throws Exception {
        Long id = saveRow();
        patchStatus(id, "{\"isActive\":false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));
        em.flush();
        em.clear();
        assertThat(repository.findById(id)).get().extracting(TemplateWallpaperEntity::getIsActive).isEqualTo(false);
        patchStatus(id, "{\"isActive\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("存在しない ID の切替は 404")
    void toggleUnknownIdIsNotFound() throws Exception {
        patchStatus(999_999_999L, "{\"isActive\":false}").andExpect(status().isNotFound());
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("isActive が無い切替は 400")
    void toggleRequiresIsActive() throws Exception {
        patchStatus(saveRow(), "{}").andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("削除は行を消す")
    void deleteRemovesRow() throws Exception {
        Long id = saveRow();
        mockMvc.perform(delete(PATH + "/" + id)).andExpect(status().isNoContent());
        em.flush();
        em.clear();
        assertThat(repository.findById(id)).isEmpty();
    }

    @Test
    @WithMockUser(username = "920924801")
    @DisplayName("SYSTEM_ADMIN でない利用者は 403")
    void nonSystemAdminIsForbidden() throws Exception {
        postJson(PATH + "/upload-url", Map.of("contentType", "image/png", "fileSize", 10))
                .andExpect(status().isForbidden());
        patchStatus(1L, "{\"isActive\":false}").andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("未認証は 401")
    void unauthenticatedIsUnauthorized() throws Exception {
        patchStatus(1L, "{\"isActive\":false}").andExpect(status().isUnauthorized());
    }

    @Test
    @ExtendedScopeClosed
    @WithMockUser(username = "920924801", roles = "SYSTEM_ADMIN")
    @DisplayName("先行リリースの閉鎖中は新しい口も 403（FEATURE_GATE_001）")
    void closedDuringEarlyRelease() throws Exception {
        postJson(PATH + "/upload-url", Map.of("contentType", "image/png", "fileSize", 10))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
        patchStatus(1L, "{\"isActive\":false}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
    }
}
