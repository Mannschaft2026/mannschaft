package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.entity.UuidV7Entity;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.freeze.FreezingArchRule;

import jakarta.persistence.Entity;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * 新規 Entity の主キー規約の番人テスト（D-2b）: <b>{@code @Entity} が付いたクラスは
 * {@link UuidV7Entity} を継承すべき</b>。
 *
 * <p>設計指針: {@code CLAUDE.md}「DB 設計の原則 #6」— 新規に作成するテーブルの
 * Entity は {@link UuidV7Entity} を継承し、主キーを UUIDv7 にすること。
 * BIGINT AUTO_INCREMENT は単一の発番サーバーが必要でシャーディングできないため、
 * 新規テーブルから先行して UUIDv7 へ移行する方針。
 *
 * <h2>凍結方式（FreezingArchRule）</h2>
 * <p>既存テーブルの BIGINT Entity が多数存在し、原則 #6 は「新規テーブルのみ」を
 * 対象とする（既存テーブルの ID 型変更は破壊的変更につき禁止）。そのため
 * {@link FreezingArchRule} で既存の BIGINT Entity を凍結ストア
 * （{@code src/test/resources/archunit_store/}）に記録し、<b>新規に追加された
 * {@code @Entity} のみ</b> fail させる。
 *
 * <p>これにより、新しい Entity クラスを追加した瞬間に「{@link UuidV7Entity} を
 * 継承していない」ことを機械的に検知できる。既存 Entity を UUIDv7 へ移行すると
 * {@code freeze.refreeze=true} によりストアが自動縮小される（{@code archunit.properties}）。
 *
 * <p>{@link CrossDomainEntityImportArchTest} と同一の凍結ストアディレクトリを共用する。
 *
 * <h2>設計是認の凍結例外（違反隠蔽ではない）</h2>
 * <p>凍結ストアには「移行猶予中の既存 BIGINT Entity」に加え、<b>設計上 UUIDv7 を意図的に
 * 適用しない正当な例外</b>も登録されている:</p>
 * <ul>
 *   <li>{@code ranch.entity.RanchOperationalControlEntity}（F04.7・V245）— id=1固定の管理singletonをロックし、全運営変更を直列化する。独立発番しない設計是認例外で、一般Entityの規則は緩めない。</li>
 *   <li>{@code ranch.entity.RanchCollectibleCatalogEntity}（F04.7 Phase 1・02 §5）— 承認済み置物の自然キー {@code collectible_key} を主キーとし、代理 UUID を追加して同一性を二重管理しない設計是認例外。</li>
 *   <li>{@code village.entity.VillageFestivalLivePostEntity}（F17.2 Wave2 ③・設計書 §5.4/§13.1）
 *       — お祭りの実況投稿の紐付け表。独立発番の代理キーを必要とせず、参照2本の組
 *       {@code (festival_id, timeline_post_id)} が一意で足りる<b>複合自然キー</b>を主キーとする。
 *       CLAUDE.md 原則 #6 の明記された例外（「参照2本の組が一意・独立発番不要」）に該当し、
 *       設計是認済み。したがって本エントリは「違反隠蔽」ではなく「設計是認例外の正規登録」であり、
 *       他 Entity へ緩めてはならない（新規 Entity は原則どおり UuidV7Entity を継承すること）。</li>
 *   <li>{@code billing.ActiveBillingContractOperationPointerEntity}（Billing Center PR6a・V196・
 *       設計書 05_billing_center.md §5）— 1 契約につき進行中の操作 Saga を高々 1 件に限る lease 表。
 *       主キーは {@code billing_contracts.id} <b>そのもの</b>（{@code PRIMARY KEY (contract_id)}）で
 *       あり、DDL に {@code id} 列自体が存在しない。
 *       <b>例外区分</b>: {@code docs/architecture/domain_db_design_principles.md} 原則 6 の
 *       「1:1 従属表（主キーが親の UUIDv7 そのもの）」。原則 6 の意図は<b>将来シャーディングした
 *       ときに各ノードが独立して主キーを発番できること</b>であり、本表の主キーは親が発番した
 *       UUIDv7 をそのまま用いるため、その意図は<b>既に完全に満たされている</b>（BIGINT
 *       AUTO_INCREMENT のような中央発番はどこにも現れない）。むしろ代理キーを足すと
 *       「1 契約 1 lease」を別途 UNIQUE 制約で守る必要が生じ、排他の担保が弱くなる。
 *       V196 で確定済みの DDL であり、新規 migration での作り直しは行わない。</li>
 *   <li>{@code publicview.PublicPostCommentEntity}（CMP-019 Wave7）— 既存 DDL の主キーが
 *       {@code CHAR(36)} のため、同じ UUIDv7 を文字列で保存する
 *       {@code UuidV7CharEntity} を継承する。既存行を保つための互換例外。</li>
 *   <li>{@code postal.entity.PostalCodeRegionEntity}（CMP-261216-1824・2026-12-23 マスター裁可）— 日本郵便 KEN_ALL の
 *       「郵便番号→地方公共団体コード」マスタ。全テナント共通の公開参照データで、引き当ては必ず
 *       {@code (postal_code, city_code)} の複合自然キーで行う。CLAUDE.md 原則 #6 のマスタ例外に該当し、
 *       既存の {@code weather.entity.PostalCodeEntity}（GeoNames マスタ）と同じ扱いの設計是認例外。</li>
 * </ul>
 */
@AnalyzeClasses(
    packages = "com.mannschaft.app",
    importOptions = ImportOption.DoNotIncludeTests.class
)
@ArchTag(ArchUnitTestTag.ARCHUNIT)
class EntityUuidV7ConventionArchTest {

    @ArchTest
    static final ArchRule entities_should_extend_uuid_v7_entity =
        FreezingArchRule.freeze(
            classes().that().areAnnotatedWith(Entity.class)
                .should().beAssignableTo(UuidV7Entity.class)
                .because("CLAUDE.md DB 設計の原則 #6 — 新規 Entity は UuidV7Entity を"
                    + "継承し主キーを UUIDv7 にすること。既存 BIGINT Entity は凍結し、"
                    + "新規追加された @Entity のみ fail させる")
                // 凍結ストアの照合キー（rule description）を固定し、僅かな文言差で
                // 別ルール扱い＝新規ストア生成（＝新規違反の取りこぼし）になるのを防ぐ。
                .as("entities should extend UuidV7Entity (D-2b)"));
}
