package com.mannschaft.app.common.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * テストが RequestContextHolder に HTTP 要求を残しても、次のテストへ漏れないことの回帰テスト（共通拡張 RequestContextClearExtension が担う）。
 *
 * <p>1つ目のメソッドは、例外ハンドラの無い standalone の {@code MockMvc.perform} から例外が抜けて要求が残る状態を作る
 * （{@code MockMvc.perform} は例外が抜けると要求を元に戻さない）。2つ目のメソッドは要求が空であることを検証する。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RequestContextAutoClearTest {

    @RestController
    static class FailingController {
        @GetMapping("/request-context-leak")
        public String fail() {
            throw new IllegalStateException("漏れ元の再現");
        }
    }

    @Test
    @Order(1)
    void leaksRequestOnPurpose() {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FailingController()).build();
        assertThatThrownBy(() -> mvc.perform(get("/request-context-leak")))
                .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(RequestContextHolder.getRequestAttributes()).as("前提: 要求がスレッドに残る").isNotNull();
    }

    @Test
    @Order(2)
    void requestIsClearedAfterPreviousTest() {
        assertThat(RequestContextHolder.getRequestAttributes()).isNull();
    }
}
