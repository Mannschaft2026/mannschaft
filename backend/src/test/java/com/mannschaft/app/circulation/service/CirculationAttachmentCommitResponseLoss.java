package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.dto.AttachmentResponse;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * IT で「登録の COMMIT の応答が失われた」状態を作る差し込み（CMP-261227-0758）。
 *
 * <p>サービスが呼ぶ登録だけを差し替え、他の手順は本物の {@link CirculationAttachmentRegistrar} に任せる。
 * 登録の実行者はパッケージ外から見えないため、この置き場所にしている。Spring のコンテキスト構成は変えない。</p>
 */
public final class CirculationAttachmentCommitResponseLoss {

    private CirculationAttachmentCommitResponseLoss() {
    }

    /**
     * 本物の登録を {@code around} で包んで走らせる（未コミットのまま保つ、など）。{@code around} の戻り値・例外が
     * そのまま登録の結果になる。
     *
     * @return 差し込みを外す手続き
     */
    public static Runnable around(CirculationAttachmentRegistrationService service,
                                  UnaryOperator<Supplier<AttachmentResponse>> around) {
        return interpose(service, (real, invocation) -> around.apply(() -> real.register(invocation.getArgument(0),
                invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3))).get());
    }

    /**
     * {@code onRegister} には本物の登録を渡す。呼び出し側はそれを別のトランザクションで走らせ、応答の喪失を表す例外を投げる。
     *
     * @return 差し込みを外す手続き
     */
    public static Runnable install(CirculationAttachmentRegistrationService service,
                                   Consumer<Runnable> onRegister) {
        return interpose(service, (real, invocation) -> {
            onRegister.accept(() -> {
                real.register(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2), invocation.getArgument(3));
            });
            throw new IllegalStateException("onRegister は応答の喪失を例外で表すこと");
        });
    }

    private static Runnable interpose(CirculationAttachmentRegistrationService service,
                                      BiFunction<CirculationAttachmentRegistrar, InvocationOnMock, Object> answer) {
        CirculationAttachmentRegistrationService target = AopTestUtils.getUltimateTargetObject(service);
        CirculationAttachmentRegistrar real =
                (CirculationAttachmentRegistrar) ReflectionTestUtils.getField(target, "registrar");
        CirculationAttachmentRegistrar interposed =
                mock(CirculationAttachmentRegistrar.class, delegatesTo(real));
        doAnswer(invocation -> answer.apply(real, invocation))
                .when(interposed).register(any(), any(), anyString(), any());
        ReflectionTestUtils.setField(target, "registrar", interposed);
        return () -> ReflectionTestUtils.setField(target, "registrar", real);
    }
}
