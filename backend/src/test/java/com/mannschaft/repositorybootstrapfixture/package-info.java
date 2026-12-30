/**
 * Repository の生成時期（{@code spring.data.jpa.repositories.bootstrap-mode}）で起動時の検出が変わることを試す検体。
 *
 * <p>{@code com.mannschaft.app} の外に置くのは、部品走査・Entity 走査・Repository 走査が届かないようにするため
 * （壊れた検体が {@code @SpringBootTest} の文脈に混ざらない。先例: {@code com.mannschaft.moneyauthzfixture}）。
 * 使うのは {@code com.mannschaft.app.support.test.RepositoryBootstrapModeSpecimenTest} だけ。</p>
 */
package com.mannschaft.repositorybootstrapfixture;
