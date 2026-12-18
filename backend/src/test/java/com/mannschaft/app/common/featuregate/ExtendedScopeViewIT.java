package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.Target;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;

/**
 * 表示版ヘッダ（陣 A4-7 T0・S0）の実 HTTP 統合試験。
 *
 * <ul>
 *   <li>一覧（{@link ExtendedScopeViewTargets}）の対象 API にだけ {@code X-Extended-Scope-View} が付く。対象外には付かない。</li>
 *   <li>例外の応答（404・403 等）にも残る。Security で終わる 401 には付かない。</li>
 *   <li>対象の GET は {@code Cache-Control: no-store}。</li>
 *   <li>CORS: 応答ヘッダを公開し、要求ヘッダを許可する。</li>
 *   <li>一覧の全項目が実在する Controller のマッピングと一致する（パスの書き間違いを検出）。</li>
 * </ul>
 * <p>実 API での 400・403・409 は扱わない（業務 Service が照合を呼ぶ T2・T3a・T4 の試験が扱う）。</p>
 */
@DisplayName("表示版ヘッダの実 HTTP 統合試験（A4-7 T0 / S0）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeViewIT extends AbstractMySqlIntegrationTest {

    private static final String HEADER = "X-Extended-Scope-View";
    private static final String ORIGIN = "http://localhost:3000";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    private static RequestPostProcessor loginUser() {
        return user("926120701").roles("USER");
    }

    @Test
    @DisplayName("一覧の全項目が、実在する Controller のメソッドとパスに一致する（書き間違い・改名の検出）")
    void 一覧は実在のマッピングと一致する() {
        Set<String> actual = new HashSet<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            if (info.getPathPatternsCondition() == null) {
                continue;
            }
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                for (RequestMethod method : info.getMethodsCondition().getMethods()) {
                    actual.add(method.name() + " " + ExtendedScopeViewTargets.normalize(pattern));
                }
            }
        }
        for (Target target : ExtendedScopeViewTargets.all()) {
            assertThat(actual).as("対象一覧に実在しない API: %s %s", target.method(), target.pathPattern())
                    .contains(target.method() + " " + target.pathPattern());
        }
    }

    @Test
    @DisplayName("対象の GET（開放中）: 応答ヘッダ OPEN と no-store が付く")
    void 対象のGETは開放中にOPENを返す() throws Exception {
        for (String path : new String[]{"/api/v1/permissions", "/api/v1/notification-type-preferences"}) {
            MvcResult result = mockMvc.perform(get(path).with(loginUser())).andReturn();
            assertThat(result.getResponse().getHeader(HEADER)).as(path).isEqualTo("OPEN");
            assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).as(path).contains("no-store");
        }
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("対象の GET（閉鎖中）: 応答ヘッダ CLOSED と no-store が付く")
    void 対象のGETは閉鎖中にCLOSEDを返す() throws Exception {
        for (String path : new String[]{"/api/v1/permissions", "/api/v1/notification-type-preferences"}) {
            MvcResult result = mockMvc.perform(get(path).with(loginUser())).andReturn();
            assertThat(result.getResponse().getHeader(HEADER)).as(path).isEqualTo("CLOSED");
            assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).as(path).contains("no-store");
        }
    }

    @Test
    @DisplayName("例外の応答（存在しないスコープの 404・認可の拒否など）にも付く")
    void 例外の応答にも残る() throws Exception {
        for (String path : new String[]{
                "/api/v1/teams/a47-t0-no-such-team/modules",
                "/api/v1/teams/a47-t0-no-such-team/permission-groups",
                "/api/v1/organizations/a47-t0-no-such-org/feature-display-policies",
                "/api/v1/admin/member-permissions"}) {
            MvcResult result = mockMvc.perform(get(path).with(loginUser())).andReturn();
            assertThat(result.getResponse().getStatus()).as(path).isGreaterThanOrEqualTo(400);
            assertThat(result.getResponse().getHeader(HEADER)).as(path).isIn("OPEN", "CLOSED");
        }
    }

    @Test
    @DisplayName("一覧に無い API には付かない（通知設定・認証・公開フラグなど）")
    void 対象外には付かない() throws Exception {
        for (String path : new String[]{"/api/v1/notification-settings", "/api/v1/notification-preferences",
                "/api/v1/modules", "/api/v1/public/feature-flags"}) {
            MvcResult result = mockMvc.perform(get(path).with(loginUser())).andReturn();
            assertThat(result.getResponse().getHeader(HEADER)).as(path).isNull();
        }
    }

    @Test
    @DisplayName("未認証（Security で 401 になる）には付かない")
    void 未認証には付かない() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/permissions")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(result.getResponse().getHeader(HEADER)).isNull();
    }

    @Test
    @DisplayName("CORS: 応答ヘッダ X-Extended-Scope-View を FE に公開する")
    void CORSで応答ヘッダを公開する() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/permissions").with(loginUser())
                .header(HttpHeaders.ORIGIN, ORIGIN)).andReturn();
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS))
                .isNotNull().containsIgnoringCase(HEADER);
    }

    @Test
    @DisplayName("CORS: プリフライトで要求ヘッダ X-Extended-Scope-View を許可する")
    void CORSで要求ヘッダを許可する() throws Exception {
        MvcResult result = mockMvc.perform(options("/api/v1/admin/member-permissions")
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpMethod.PUT.name())
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type," + HEADER.toLowerCase()))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS))
                .isNotNull().containsIgnoringCase(HEADER);
        assertThat(result.getResponse().getHeader(HEADER)).isNull();
    }
}
