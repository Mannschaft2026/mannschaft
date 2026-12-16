package com.mannschaft.app.support.test;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 範囲外 API の閉鎖キー（{@link #CLOSURE_KEY}）を<b>閉じた状態</b>でテストを走らせる札（陣 A1・範囲外 API の閉鎖）。
 *
 * <h2>既定は ON、閉鎖を検証するテストだけ OFF（マスター裁可 2026-12-04）</h2>
 * <p>本番・開発 DB では閉鎖キーは seed で {@code is_enabled = 0}（閉鎖）だが、自動テストは既定で ON とする。
 * 既存の範囲外 API のテスト（数百件）が閉鎖で一斉に 403 になるのを避けるためである。
 * 既定 ON は全体の {@code TestExecutionListener}（{@code META-INF/spring.factories} 登録）が、
 * 各テストメソッドの前（{@code @Transactional} のテスト TX 開始より前）に
 * {@code feature_flags} へ閉鎖キーを upsert（{@code is_enabled = 1}）し、フラグキャッシュを落として行う。</p>
 *
 * <p>本札がテストメソッドまたはテストクラス（{@code @Nested} の外側を含む）に付いていれば、
 * 同リスナーは閉鎖キーを <b>{@code is_enabled = 0} の行として</b> upsert し、キャッシュを落とす
 * （行を消すのではなく 0 の行を置く: 本番の seed と同じ形にし、管理 API
 * {@code PUT /api/v1/system-admin/feature-flags/{key}} で ON に切り替えられるようにするため）。</p>
 *
 * <h2>置き場所</h2>
 * <p>本札と定数はテスト側だけに置く（本番コードは閉鎖キーを {@code @RequireFeature} の文字列リテラルで書く。
 * {@code FeatureGateAnnotationKeyGuardTest} が定数参照を拒否するため）。札を解釈するのは
 * {@link ExtendedScopeClosureTestExecutionListener}。</p>
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface ExtendedScopeClosed {

    /** 範囲外 API 全体を1キーで閉じる閉鎖キー（feature_flags.flag_key）。 */
    String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";
}
