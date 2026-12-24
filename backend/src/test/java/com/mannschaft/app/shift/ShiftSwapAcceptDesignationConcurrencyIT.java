package com.mannschaft.app.shift;

import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261223-1753（試練）: 複数指名（S2）の 2 人が同時に承諾しても、成功する遷移は 1 つだけで、受諾者と最終状態が整合する。
 *
 * <p>宛先は作成後に変わらないので新しいロックは足さない（陣立て書の改訂 4）。片方は 200、もう片方は状態検証の
 * 409 {@code SHIFT_013} か楽観ロックの 409（{@code COMMON_003}／{@code SHIFT_018}）。是正の前後で green であるべき対照
 * （是正で指名確認を足しても、指名された 2 人の競合の扱いが変わらないこと）。commit が要るので所有 fixture を commit し、
 * 所有行だけを後始末する {@link ShiftSwapApprovalTestSupport} に載せる。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261223-1753 複数指名の同時承諾の実MySQL契約")
class ShiftSwapAcceptDesignationConcurrencyIT extends ShiftSwapApprovalTestSupport {

    @RepeatedTest(5)
    @DisplayName("同時承諾: 指名された b と c が同時に承諾すると片方 200・片方 409。最終状態は ACCEPTED で受諾者は 200 を受けた人")
    void 複数指名の2人が同時に承諾しても成功は1回だけ() throws Exception {
        Long slot = slot(List.of(a), ShiftScheduleStatus.PUBLISHED);
        Long swap = inTx(() -> swaps.save(ShiftSwapRequestEntity.builder().slotId(slot).requesterId(a)
                .status(SwapRequestStatus.PENDING).reason("同時承諾の試練").isOpenCall(false)
                .recipientMode("SPECIFIC").targetUserIds("[" + b + "," + c + "]").build()).getId());

        List<Long> accepters = List.of(b, c);
        List<MockHttpServletResponse> responses = new ArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
            for (Long accepter : accepters) {
                futures.add(executor.submit(() -> {
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return mockMvc.perform(post("/api/v1/shifts/swap-requests/{id}/accept", swap)
                            .header("Accept-Language", "ja").header("Authorization", bearer(accepter)))
                            .andReturn().getResponse();
                }));
            }
            start.countDown();
            for (Future<MockHttpServletResponse> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
        }

        assertThat(responses.stream().map(MockHttpServletResponse::getStatus).toList())
                .as("片方 200・片方 409").containsExactlyInAnyOrder(200, 409);
        Long winner = null;
        for (int i = 0; i < responses.size(); i++) {
            MockHttpServletResponse response = responses.get(i);
            if (response.getStatus() == 200) {
                winner = accepters.get(i);
                assertThat(json(response).at("/data/accepterId").asLong()).isEqualTo(winner);
            } else {
                assertThat(json(response).at("/error/code").asText()).as(response.getContentAsString())
                        .isIn("SHIFT_013", "SHIFT_018", "COMMON_003");
            }
        }
        Long expectedWinner = winner;
        inTx(() -> {
            ShiftSwapRequestEntity after = swaps.findById(swap).orElseThrow();
            assertThat(after.getStatus()).isEqualTo(SwapRequestStatus.ACCEPTED);
            assertThat(after.getAccepterId()).as("受諾者は 200 を受けた人").isEqualTo(expectedWinner);
            assertThat(after.getVersion()).as("成功した遷移は 1 回だけ").isEqualTo(1L);
            return null;
        });
        assertThat(assigned(slot)).as("承諾では担当は変わらない").containsExactly(a);
    }
}
