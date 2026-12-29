/**
 * 金銭系 Service の認可経由の番人（CMP-261012-2337・{@code MoneyServiceAuthzEntryArchTest}）の自己試験の検体。
 *
 * <p>{@code com.mannschaft.app} の外に置くのは、Spring の部品走査・Entity の走査・Spring Data の Repository 走査・
 * {@code BatchEndpointRegistry} が届かないようにするため（{@code @Service}・{@code @Entity}・{@code @Scheduled}・
 * {@code @BatchEndpoint} を付けた検体が {@code @SpringBootTest} の文脈に混ざらない。先例: {@code com.mannschaft.modulithfixture}）。
 * 番人の自己試験は fixture の表（{@code Rules}）でアプリのルートを {@code com.mannschaft} にして、このパッケージを解析する。</p>
 *
 * <ul>
 *   <li>{@code pay} — M-A（金銭の中核パッケージ）として扱う</li>
 *   <li>{@code payroll} — 名前の先頭だけが {@code pay} と同じ別パッケージ（M-A に含めない境界の検体）</li>
 *   <li>{@code shop} — M-B（登録簿の Entity の Repository を持つ Service）と、登録簿の不備の検体</li>
 *   <li>{@code catalog} — M-A の外にある、金額らしい列を持つ Entity（除外表の検体）</li>
 *   <li>{@code web} — Controller（β1 の検体）</li>
 *   <li>{@code client} — Controller でない呼び出し元</li>
 * </ul>
 */
package com.mannschaft.moneyauthzfixture;
