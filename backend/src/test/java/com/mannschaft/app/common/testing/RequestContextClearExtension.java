package com.mannschaft.app.common.testing;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * 全テストの後で RequestContextHolder を空にする JUnit 5 拡張（ServiceLoader による自動検出）。
 *
 * <p>{@code MockMvc.perform} は、例外が呼び出し元へ抜けると、スレッドに置いた HTTP 要求を元に戻さない。例外の伝播を
 * 確かめる単体テストの後に、要求属性へ値を覚える部品（{@code ExtendedScopeView} など）のテストが同じ JVM で走ると、
 * 残った要求の属性を複数のテストが共有して結果が変わる。実行順（CI の分割）しだいで落ちるため、ここで漏れを断つ。
 *
 * <p>beforeEach / beforeAll では消さない（理由は {@link SecurityContextClearExtension} と同じ）。
 */
public class RequestContextClearExtension implements AfterEachCallback, AfterAllCallback {

    @Override
    public void afterEach(ExtensionContext context) {
        RequestContextHolder.resetRequestAttributes();
    }

    @Override
    public void afterAll(ExtensionContext context) {
        RequestContextHolder.resetRequestAttributes();
    }
}
