package com.mannschaft.app.circulation.service;

import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.function.Consumer;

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
     * {@code onRegister} には本物の登録を渡す。呼び出し側はそれを別のトランザクションで走らせ、応答の喪失を表す例外を投げる。
     *
     * @return 差し込みを外す手続き
     */
    public static Runnable install(CirculationAttachmentRegistrationService service,
                                   Consumer<Runnable> onRegister) {
        CirculationAttachmentRegistrationService target = AopTestUtils.getUltimateTargetObject(service);
        CirculationAttachmentRegistrar real =
                (CirculationAttachmentRegistrar) ReflectionTestUtils.getField(target, "registrar");
        CirculationAttachmentRegistrar interposed =
                mock(CirculationAttachmentRegistrar.class, delegatesTo(real));
        doAnswer(invocation -> {
            onRegister.accept(() -> {
                real.register(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArgument(2), invocation.getArgument(3));
            });
            throw new IllegalStateException("onRegister は応答の喪失を例外で表すこと");
        }).when(interposed).register(any(), any(), anyString(), any());
        ReflectionTestUtils.setField(target, "registrar", interposed);
        return () -> ReflectionTestUtils.setField(target, "registrar", real);
    }
}
