package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.library.freeze.FreezingArchRule;

import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;
import org.springframework.asm.SpringAsmInfo;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * 推移的クロスドメイン {@code @Transactional} 番人（D-3T）。
 *
 * <p>既存 D-3 ({@link CrossDomainTransactionalArchTest}) は宣言クラスから Repository への
 * 直接依存だけを検査する。本番人はその判定を変更せず、{@code @Transactional} 宣言メソッド
 * （直接注釈・合成注釈ともに対象。クラス宣言の場合は継承したアプリ内メソッドを含む）を入口として、
 * アプリ内の method call と
 * constructor call を visited 集合つき BFS で推移的に辿る。途中のドメインや {@code common}
 * を横断しても探索を継続し、入口の所属ドメインと異なる Repository 型への到達を検出する。
 *
 * <h2>凍結キーと診断の分離</h2>
 * <p>凍結ストアへ渡す違反文は「入口メソッド + 到達 Repository 型」だけで構成し、呼び出し経路や
 * 行番号を含めない。経路診断は {@code -Darchunit.d3t.diagnostics=true} 指定時だけ標準エラーへ
 * 別途出力する。中継 helper の移動や行追加だけで既存負債が新規違反へ化けることを防ぎつつ、
 * 通常 CI のログを既存負債で埋めない。
 *
 * <h2>静的解析上の限界</h2>
 * <p>ArchUnit が {@link com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget#resolveMember()}
 * で解決できる呼び出しと、取込済み本番集合に具象実装が一つだけあるアプリ内interface呼び出しを
 * 展開する。具象実装は子interface・抽象基底を通じた実装も含めて数え、抽象クラス自身は数えない。
 * 候補が0件または複数のときは全実装へ広げず、従来解決できていたdefault本体だけを保持する。
 * reflectionやその他の動的ディスパッチ、lambdaの合成メソッドを常に追跡できるとは限らない。
 * 呼び出し先型自体がRepositoryパッケージなら、実装解決の前に検出する。
 *
 * <h2>越境読み取り専用の認可境界（{@link #AUTHORIZATION_BOUNDARIES}）</h2>
 * <p>{@code common} の中継は原則として通り抜けて探索を続けるが、完全修飾名で登録した次の 3 件だけは
 * 「越境読み取り専用の認可境界」として扱い、そこで展開を止める（境界への呼び出し自体は辿るが、中身へは入らない）:
 * F00 §20 の共通の門 {@code com.mannschaft.app.common.ScopeContentAccessGate}、範囲外の閉鎖判定の門
 * {@code com.mannschaft.app.common.featuregate.ExtendedScopeGate}、FOLLOWERS_ONLY の読取判定の SPI（IF）
 * {@code com.mannschaft.app.common.visibility.FollowBatchService}（CMP-261008-1704）。詳細は定数の Javadoc。
 */
@AnalyzeClasses(packages = "com.mannschaft.app", importOptions = ImportOption.DoNotIncludeTests.class)
@ArchTag(ArchUnitTestTag.ARCHUNIT)
class CrossDomainTransactionalTransitiveArchTest {

    private static final String REPOSITORY_MARKER = ".repository";

    // C09 の確定TXだけが、固定ロック順の中で操作スコープの生存と閉鎖世代を読む。
    private static final String WAIVER_CONFIRM =
            "com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverService.confirm("
                    + "com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverCommand)";
    private static final Map<String, String> WAIVER_SCOPE_READ_LOCKS = Map.of(
            "com.mannschaft.app.team.service.TeamWaiverScopeLockAdapter.lockForWaiver(java.lang.Long)",
            "com.mannschaft.app.team.repository.TeamRepository.findByIdForShare(java.lang.Long)",
            "com.mannschaft.app.organization.service.OrganizationWaiverScopeLockAdapter.lockForWaiver(java.lang.Long)",
            "com.mannschaft.app.organization.repository.OrganizationRepository.findByIdForShare(java.lang.Long)");
    private static final String DIAGNOSTICS_PROPERTY = "archunit.d3t.diagnostics";

    private static final String NOTIFICATION_PAYMENT_EXECUTION =
            "com.mannschaft.app.notification.credit.service.NotificationCreditPaymentIntentExecution.";
    private static final Set<String> NOTIFICATION_PAYMENT_AUTHORIZATION = Set.of(
            "com.mannschaft.app.organization.repository.OrganizationRepository",
            "com.mannschaft.app.role.repository.UserRoleRepository",
            "com.mannschaft.app.role.repository.RoleRepository");

    /**
     * 設計書が 1 トランザクションに閉じることを定めた越境トランザクションの監査済み例外（入口メソッド → 到達してよい Repository）。
     *
     * <p>CMP-261124-0159 非公開化フロー（F01.2 03「非公開化フロー」の「@Transactional の越境（理由の明記）」・
     * {@code domain_db_design_principles.md} 原則 5 の例外）: チームの公開範囲を「メンバー限定」へ変えるとき、
     * 公開範囲の更新とサポーター・ゲストの後始末を 1 トランザクションで行い、「非公開チームにサポーター・ゲストが在籍しない」
     * 不変条件をコミットの時点で成立させる（途中失敗では公開範囲ごとロールバックする。AC-0159-55）。各ドメインには
     * 公開 Service（各ドメインの Repository だけを使う {@code MembersOnlyTransition*Service}・既存の一括無効化メソッド・
     * 既存の {@code TeamService#updateTeam}）経由でのみ触れる。ここに無い Repository へ届く変更は従来どおり赤になる
     * （入口全体の免除ではなく、Repository 単位の列挙）。</p>
     */
    private static final Map<String, Set<String>> AUDITED_BASE = Map.of(
        "com.mannschaft.app.team.service.TeamVisibilityTransitionFacade.updateTeam("
                + "java.lang.Long, com.mannschaft.app.team.dto.UpdateTeamRequest, java.lang.Long)",
        Set.of(
            // membership: 在籍サポーターの一括退出・現役役職の一括離任（TeamService#updateTeam のサポーター数も）
            "com.mannschaft.app.membership.repository.MembershipRepository",
            "com.mannschaft.app.membership.repository.MemberPositionRepository",
            // role: GUEST の一括削除・パーミッショングループ割当の掃除・SUPPORTER 招待トークンの一括失効・認可キャッシュ世代
            //（UserRoleRepository は TeamService#updateTeam のメンバー数でも使う）
            "com.mannschaft.app.role.repository.RoleRepository",
            "com.mannschaft.app.role.repository.UserRoleRepository",
            "com.mannschaft.app.role.repository.PermissionGroupRepository",
            "com.mannschaft.app.role.repository.UserPermissionGroupRepository",
            "com.mannschaft.app.role.repository.InviteTokenRepository",
            "com.mannschaft.app.role.repository.RolePermissionCacheGenerationRepository",
            // supporter: PENDING のサポーター申請の一括却下
            "com.mannschaft.app.supporter.repository.SupporterApplicationRepository",
            // filesharing / signage: 共有リンク・サイネージのトークンの一括無効化（F00 §20.5.3）
            "com.mannschaft.app.filesharing.repository.SharedFileLinkRepository",
            "com.mannschaft.app.signage.repository.SignageAccessTokenRepository",
            // social: 既存の TeamService#updateTeam が応答に載せるフレンドチーム数
            "com.mannschaft.app.social.repository.TeamFriendRepository",
            // chat: 外したサポーターのチーム系チャンネル参加行の一括削除（退出と同じ tx。遅延すると再加入と取り違える）
            "com.mannschaft.app.chat.repository.ChatChannelMemberRepository"),
        // CMP-260902-1454 / F09.13。組織閉鎖、退会、降格、カード失効と Stripe の採番・確定を直列化する。
        // 組織と認可先の状態はロックして読み取る。更新は既存の各ドメインが担当する。
        "com.mannschaft.app.notification.credit.service.NotificationCreditCheckoutService.createApprovedCheckout("
                + "java.lang.Long, com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity, "
                + "java.lang.Long, java.util.UUID)",
        NOTIFICATION_PAYMENT_AUTHORIZATION,
        NOTIFICATION_PAYMENT_EXECUTION + "reserve(java.lang.Long, java.lang.Long, java.lang.String, "
                + "com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity, "
                + "com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentRequest)",
        NOTIFICATION_PAYMENT_AUTHORIZATION,
        NOTIFICATION_PAYMENT_EXECUTION + "ensureIntent(java.lang.Long, java.lang.Long, java.lang.String, "
                + "java.lang.Long)",
        NOTIFICATION_PAYMENT_AUTHORIZATION,
        NOTIFICATION_PAYMENT_EXECUTION + "confirm(java.lang.Long, java.lang.Long, java.lang.String, "
                + "java.lang.Long)",
        NOTIFICATION_PAYMENT_AUTHORIZATION,
        // CMP-260929-2235: ブロック保存と同一スコープの在籍終了を同時に commit/rollback する。
        // 正規退会窓口が在籍期間と現役役職を終了し、監査・終了イベントを発行する。
        "com.mannschaft.app.role.service.BlockService.blockUser("
                + "java.lang.Long, java.lang.String, com.mannschaft.app.role.dto.BlockRequest, java.lang.Long)",
        Set.of("com.mannschaft.app.membership.repository.MembershipRepository",
               "com.mannschaft.app.membership.repository.MemberPositionRepository"),
        // CMP-261207-0834 / F06.1「掲載申請フロー」の退会との連動。申請の取引は申請者の利用者行を最初にロックし、
        // 退会を申請していないことをロックの後で確かめる（退会申請は同じ利用者行 → 掲載元の記事行の順にロックして作者の
        // 申請を取り消すので、取引の外の確認の後に退会がコミットされても退会後の PENDING・写しを作らない）。
        // 利用者行のロックは auth の公開 Service（UserRowLockService）経由のみで、書き込みはしない。
        "com.mannschaft.app.cms.service.BlogPublicationRequestTxService.apply("
                + "java.lang.Long, java.lang.Long, java.lang.Long, java.lang.Long, "
                + "com.mannschaft.app.cms.Visibility, java.lang.String)",
        Set.of("com.mannschaft.app.auth.repository.UserRepository"),
        // CMP-261008-1704 / F04.1・F04.4「ブロックとフォローは併存しない」（Codex 検分で規則上可と判定。マスター御裁可）。
        // フォローは両端の users 行を auth の公開 Service（UserRowLockService）でロックしてから、user の公開 Service
        // （UserBlockQueryService）でブロックの有無を読み、自ドメインの follows にだけ書く。
        "com.mannschaft.app.social.service.FollowService.follow("
                + "java.lang.String, java.lang.Long, java.lang.Long)",
        Set.of("com.mannschaft.app.auth.repository.UserRepository",
               "com.mannschaft.app.user.repository.UserBlockRepository"),
        // ブロックは同じ users 行のロックの下でブロック行を作り、同じ取引で social の公開 Service
        // （FollowService#removeUserFollowsBetween）で両方向の USER→USER フォローを消す（途中失敗は全体をロールバック）。
        "com.mannschaft.app.user.service.UserBlockService.block(java.lang.Long, java.lang.Long)",
        Set.of("com.mannschaft.app.auth.repository.UserRepository",
               "com.mannschaft.app.social.repository.FollowRepository"));

    /**
     * CMP-261217-2355 陣 A4-7 T3a: 管理用の権限グループ単件割当・解除（{@code AdminPermissionGroupController} の assign / unassign）。
     * 到達先をこの 3 Repository に限ることを条件に、オーナー裁可済み（2026-12-22）。
     *
     * <p>従来は全件置換（{@code assignUserPermissionGroups}。D-3T の凍結済み負債）に {@code List.of(id)}／{@code List.of()} を
     * 渡していたため、ほかの割当が消える欠陥があった。変わる行だけを書く差分操作として入口を分けた。各入口は全件置換と同じ
     * 1 取引の中で、次の越境を<b>読み取り・ロック・監査だけ</b>に限って行い、書き込みは自ドメインの user_permission_groups に限る
     * （ここに無い Repository へ届く変更は従来どおり赤になる）。</p>
     * <ul>
     *   <li>{@code auth.repository.UserRepository}: 操作者と対象の users 行を auth の公開 Service {@code UserRowLockService#lockAll}
     *       で ID 昇順にロックする。(user_id, group_id) に一意制約が無いため、ロックの下で割当の有無を確かめて重複行を作らない。
     *       対象の退会・停止とも同じ行のロックで直列化する（全件置換・{@code FollowService#follow} と同じ型）。</li>
     *   <li>{@code membership.repository.MembershipRepository}: ロックの下で対象の在籍・実効ロールを {@code AccessControlService}
     *       （読み取りのみ）で確かめる（グループの対象ロールとの一致・課金権限グループの割当先が DEPUTY_ADMIN か）。</li>
     *   <li>{@code auth.repository.AuditLogRepository}: 課金権限グループの割当の拒否・成功を {@code BillingPermissionGroupGuard} が
     *       auth の公開 Service {@code AuditLogService} で監査する（拒否は即時の非同期記録、成功はコミット後）。</li>
     * </ul>
     */
    private static final Set<String> ADMIN_SINGLE_ASSIGNMENT = Set.of(
            "com.mannschaft.app.auth.repository.UserRepository",
            "com.mannschaft.app.membership.repository.MembershipRepository",
            "com.mannschaft.app.auth.repository.AuditLogRepository");

    /**
     * CMP-261217-2355 陣 A4-7 T1: モジュールの有効件数の上限（無料プラン 10）を同時操作で超えないための直列化と、
     * テンプレート適用の有料資格判定（{@code TMPL_004}）。到達先をこの表の Repository に限ることを条件に、
     * マスター裁可済み（2026-12-23）。
     *
     * <p>上限は「件数の数え → 保存」で守るので一意制約では守れず、管理者 2 人が同時に切替・適用すると 11 件目が入る。
     * そこで、親であるチーム行を team の公開 port {@code TeamRowLockPort#lockForModuleChange}（中身は
     * {@code TeamRepository#findByIdForUpdate}。REQUIRED で呼び出し側の取引に参加）でロックしてから数えて保存する。
     * 書き込みは自ドメインの team_enabled_modules だけ（ここに無い Repository へ届く変更は従来どおり赤になる）。</p>
     * <ul>
     *   <li>{@code toggleTeamModule} → {@code team.repository.TeamRepository}: チーム行のロック。資格判定の到達
     *       （OrganizationRepository・TeamOrgMembershipRepository）は従来から凍結済みの負債で、ここでは免除しない。</li>
     *   <li>{@code applyTemplate} → {@code TeamRepository}（チーム行のロック）と、
     *       {@code organization.repository.OrganizationRepository}・{@code team.repository.TeamOrgMembershipRepository}
     *       （{@code EntitlementQueryService#isEntitled} による有料資格の読み取り。{@code toggleTeamModule} の凍結済みの到達と同じ）。</li>
     * </ul>
     * <p>組織側の {@code toggleOrganizationModule} → {@code OrganizationRepository} は従来から凍結済みなので載せない。</p>
     */
    private static final String MODULE_SERVICE = "com.mannschaft.app.template.service.ModuleService.";
    private static final Map<String, Set<String>> MODULE_LIMIT_SERIALIZATION = Map.of(
            MODULE_SERVICE + "toggleTeamModule(java.lang.Long, com.mannschaft.app.template.dto.ToggleModuleRequest, java.lang.Long)",
            Set.of("com.mannschaft.app.team.repository.TeamRepository"),
            MODULE_SERVICE + "applyTemplate(java.lang.Long, java.lang.Long, java.lang.Long)",
            Set.of("com.mannschaft.app.team.repository.TeamRepository",
                    "com.mannschaft.app.organization.repository.OrganizationRepository",
                    "com.mannschaft.app.team.repository.TeamOrgMembershipRepository"));

    static final Map<String, Set<String>> AUDITED_CROSS_DOMAIN_TRANSACTIONS = java.util.stream.Stream.of(
            AUDITED_BASE.entrySet().stream(),
            Map.of(
                "com.mannschaft.app.role.service.PermissionGroupService.addUserPermissionGroup("
                        + "java.lang.Long, java.lang.Long, java.lang.Long, java.lang.String, java.lang.Long)",
                ADMIN_SINGLE_ASSIGNMENT,
                "com.mannschaft.app.role.service.PermissionGroupService.removeUserPermissionGroup("
                        + "java.lang.Long, java.lang.Long, java.lang.Long, java.lang.String, java.lang.Long)",
                ADMIN_SINGLE_ASSIGNMENT).entrySet().stream(),
            MODULE_LIMIT_SERIALIZATION.entrySet().stream())
        .flatMap(java.util.function.Function.identity())
        .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

    /**
     * 展開を止める「越境読み取り専用の認可境界」の完全修飾クラス名（CMP-261124-0159 PR-D0）。
     *
     * <p>F00 §20 の共通の門 {@code ScopeContentAccessGate} は、各ドメインがドメインの外の認可（在籍・ロール・
     * チームの公開範囲）を Service 経由で問い合わせるための正規の経路であり、読み取り専用の認可ポートである。
     * D-3T の趣旨は「書き込みの整合性が他ドメインの Repository に広がらないこと」なので、門の先にある
     * role / membership の Repository への到達は趣旨に反しない。門の中まで辿ると、門を呼ぶ全ドメインの
     * {@code @Transactional} 入口が {@code UserRoleRepository} / {@code RoleRepository} /
     * {@code MembershipRepository} へ届く扱いになり、移行 PR ごとに数十件の見かけの新規違反が出る
     * （PR-D2 #4963 で 73 件）。殿の裁定（案 B を門の 1 クラスに限って採る。凍結ストアへの大量追加＝案 D、
     * 門の native SQL 化＝案 A は採らない）により、ここで展開を止める。</p>
     *
     * <p>境界にする前提条件として、門が本当に読み取り専用であること（{@code @Transactional} は readOnly のみ・
     * Repository の書き込み系メソッドへ推移的に到達しない・悲観ロックを使わない）を
     * {@code ScopeContentAccessGateReadOnlyArchTest} が機械的に保証する。PR-D0 の裁定時点の対象は門の 1 クラスだったが、
     * その後の裁定で 3 件（門 2 件と IF のポート 1 件。下の各行のコメント）になった。いずれも完全修飾名で 1 件ずつ登録し、
     * ワイルドカードやパッケージ単位の指定はしない（ほかの {@code common} の中継はこれまでどおり通り抜ける。
     * メタテスト {@code CrossDomainTransactionalTransitiveGuardConditionTest} が両方を固定する）。
     * この境界により、門へ移行した各 PR で旧 {@code checkMembership} 経由の凍結行が消えるのは負債の返済ではなく、
     * 境界の定義による付け替えである（{@code docs/architecture/archunit_freeze_history.md}）。</p>
     */
    static final Set<String> AUTHORIZATION_BOUNDARIES = Set.of(
        "com.mannschaft.app.common.ScopeContentAccessGate",
        // 先行リリース（CMP-261201-2347 陣 A3）で範囲内の Service が「範囲外が閉じているか」を問う読み取り専用の門。
        // 中身は FeatureFlagService#isEnabled（readOnly + キャッシュ）1 本で、admin の FeatureFlagRepository へ届く。
        // 展開を止めないと、門を呼ぶ範囲内の @Transactional 入口が全部 admin の Repository への見かけの越境違反になる。
        // 読み取り専用であることは ScopeContentAccessGateReadOnlyArchTest#extended_scope_gate_should_be_read_only が保証する。
        "com.mannschaft.app.common.featuregate.ExtendedScopeGate",
        // CMP-261008-1704（マスター御裁可（最終）1、2026-12-18）: FOLLOWERS_ONLY の読取判定の SPI（IF）。
        // 呼出側（AbstractContentVisibilityResolver）が宣言する型が IF なので、実装クラスではなく IF を登録する。
        // 唯一の実装 FollowReadabilityQueryImpl は @Transactional を持たず、social の FollowRepository・user の
        // UserBlockQueryService・auth の UserEligibilityQueryService（いずれも readOnly）だけを読む。展開を止めないと、
        // 記事を読む cms などの @Transactional 入口が全部 social / user / auth の Repository への見かけの越境違反になる。
        // 読み取り専用であることは ScopeContentAccessGateReadOnlyArchTest#follow_batch_service_should_be_read_only が
        // IF から唯一の実装へ展開して推移的に保証する（実装が 0 件・2 件以上なら赤）。
        "com.mannschaft.app.common.visibility.FollowBatchService");

    @ArchTest
    static final ArchRule transactional_entries_should_not_reach_other_domain_repositories =
        FreezingArchRule.freeze(transitiveRule());

    /**
     * 凍結前の D-3T 規則。メタテストが本番と同じ DSL の経路で評価するために切り出す。
     *
     * <p>that() の絞り込みは {@code @AnalyzeClasses} の取り込み範囲（{@code com.mannschaft.app}）と同じなので、
     * {@link ArchCondition#init(Collection)} に渡る集合＝取り込み全体となり、単一実装の索引が欠けない。
     * 絞り込みを狭めると索引も狭まるため、変えるときは索引を取り込み全体から作り直すこと。</p>
     */
    static ArchRule transitiveRule() {
        return classes().that().resideInAPackage("com.mannschaft.app..")
            .should(notReachOtherDomainRepositories())
            .because("CLAUDE.md DB 設計の原則 #5 — @Transactional 宣言入口から"
                + "推移的に到達する Repository も単一ドメイン内に閉じること。"
                + "既存 D-3 は直接依存の契約として維持し、D-3T は委譲による迂回を検出する")
            .as("transactional entry should not transitively reach other-domain repositories (D-3T)");
    }

    static List<TransitiveViolation> findViolations(JavaClass clazz, Iterable<JavaClass> candidates) {
        return findViolations(clazz, candidates, AUTHORIZATION_BOUNDARIES);
    }

    /** メタテスト用: 認可境界の集合を差し替えて判定する（境界が検出を消していることの確認に使う）。 */
    static List<TransitiveViolation> findViolations(
            JavaClass clazz, Iterable<JavaClass> candidates, Set<String> boundaries) {
        return findViolations(clazz, new SingleImplementationIndex(candidates), boundaries);
    }

    private static List<TransitiveViolation> findViolations(
            JavaClass clazz, SingleImplementationIndex implementations, Set<String> boundaries) {
        String sourceDomain = DomainPackages.domainOf(clazz.getPackageName());
        if (sourceDomain == null || DomainPackages.isSharedDomain(sourceDomain)) {
            return List.of();
        }
        Map<String, TransitiveViolation> unique = new LinkedHashMap<>();
        for (TransactionalEntry entry : transactionalEntries(clazz)) {
            collectViolations(entry, sourceDomain, unique, implementations, boundaries);
        }
        return unique.values().stream()
            .sorted(Comparator.comparing(TransitiveViolation::freezeKey))
            .toList();
    }

    private static List<TransactionalEntry> transactionalEntries(JavaClass clazz) {
        boolean classTransactional = clazz.isAnnotatedWith(Transactional.class)
            || clazz.isMetaAnnotatedWith(Transactional.class);
        return clazz.getAllMethods().stream()
            .filter(method -> method.getOwner().getPackageName()
                .startsWith(DomainPackages.ROOT_PACKAGE + "."))
            .filter(method -> classTransactional
                || (method.getOwner().equals(clazz) && (method.isAnnotatedWith(Transactional.class)
                    || method.isMetaAnnotatedWith(Transactional.class))))
            .sorted(Comparator.comparing(JavaMethod::getFullName))
            .map(method -> new TransactionalEntry(method, logicalEntryName(clazz, method)))
            .toList();
    }

    private static void collectViolations(
            TransactionalEntry entry,
            String sourceDomain,
            Map<String, TransitiveViolation> unique,
            SingleImplementationIndex implementations,
            Set<String> boundaries) {
        Deque<PathNode> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(new PathNode(entry.method(), List.of(displayName(entry.method())), false));
        visited.add(entry.method().getFullName());

        while (!queue.isEmpty()) {
            PathNode current = queue.removeFirst();
            List<JavaCall<?>> calls = current.codeUnit().getCallsFromSelf().stream()
                .sorted(Comparator.comparing(CrossDomainTransactionalTransitiveArchTest::callSortKey))
                .toList();
            for (JavaCall<?> call : calls) {
                JavaClass targetOwner = call.getTarget().getOwner();
                List<String> path = append(current.path(), displayName(call));
                String targetDomain = DomainPackages.domainOf(targetOwner.getPackageName());
                if (isOtherDomainRepository(targetOwner, sourceDomain, targetDomain)
                        && !isAuditedWaiverScopeReadLock(entry.logicalName(), current.codeUnit().getFullName(),
                                call.getTarget().getFullName())
                        && !isAuditedCrossDomainTransaction(entry.logicalName(), targetOwner.getName())
                        && !(current.billingAsyncAudit()
                                && targetOwner.getName().equals("com.mannschaft.app.auth.repository.AuditLogRepository"))) {
                    TransitiveViolation violation = new TransitiveViolation(
                        entry.logicalName(), sourceDomain, targetOwner.getName(), targetDomain,
                        String.join(" -> ", path));
                    unique.putIfAbsent(violation.freezeKey(), violation);
                }
                if (!isWithinApp(targetOwner)) {
                    continue;
                }
                if (boundaries.contains(targetOwner.getName())) {
                    // 越境読み取り専用の認可境界（門 2 件と FollowBatchService）。中身へは展開しない（AUTHORIZATION_BOUNDARIES）。
                    continue;
                }
                boolean billingAsyncAudit = current.billingAsyncAudit()
                        || isBillingSubscriptionAsyncAudit(entry.logicalName(), call);
                for (JavaCodeUnit callee : implementations.resolve(call)) {
                    // 同じメソッドに到達する同期経路も独立して判定する。
                    String visit = billingAsyncAudit ? callee.getFullName() + " [async audit]" : callee.getFullName();
                    if (visited.add(visit)) {
                        queue.addLast(new PathNode(callee, path, billingAsyncAudit));
                    }
                }
            }
        }
    }

    /** Billing の既存監査はプロキシの非同期実行に渡り、Stripe 通知の業務TXと別になる。 */
    private static boolean isBillingSubscriptionAsyncAudit(String entry, JavaCall<?> call) {
        return entry.equals("com.mannschaft.app.billing.BillingSubscriptionWebhookService"
                        + ".handleSubscriptionEventIfBilling(java.lang.String, java.lang.String)")
                && call.getOrigin().getFullName().equals(
                        "com.mannschaft.app.billing.BillingPlanChangeConfirmationService.audit("
                                + "com.mannschaft.app.auth.AuditEventType, "
                                + "com.mannschaft.app.billing.BillingContractChangeEntity, java.lang.String)")
                && call instanceof JavaMethodCall methodCall
                && methodCall.getTarget().getFullName().equals(
                        "com.mannschaft.app.auth.service.AuditLogService.record(java.lang.String, "
                                + "java.lang.Long, java.lang.Long, java.lang.Long, java.lang.Long, "
                                + "java.lang.String, java.lang.String, java.lang.String, java.lang.String)")
                && methodCall.getTarget().resolveMember()
                        .filter(method -> method.isAnnotatedWith(Async.class)).isPresent();
    }

    static boolean isAuditedCrossDomainTransaction(String entry, String repository) {
        return AUDITED_CROSS_DOMAIN_TRANSACTIONS.getOrDefault(entry, Set.of()).contains(repository);
    }

    static boolean isAuditedWaiverScopeReadLock(String entry, String caller, String repositoryMethod) {
        return WAIVER_CONFIRM.equals(entry) && repositoryMethod.equals(WAIVER_SCOPE_READ_LOCKS.get(caller));
    }

    private static boolean isOtherDomainRepository(
            JavaClass target, String sourceDomain, String targetDomain) {
        return isRepositoryPackage(target.getPackageName())
            && targetDomain != null
            && !DomainPackages.isSharedDomain(targetDomain)
            && !sourceDomain.equals(targetDomain);
    }

    private static boolean isWithinApp(JavaClass clazz) {
        return clazz.getPackageName().startsWith(DomainPackages.ROOT_PACKAGE + ".");
    }

    private static boolean isRepositoryPackage(String packageName) {
        return packageName.contains(REPOSITORY_MARKER + ".")
            || packageName.endsWith(REPOSITORY_MARKER);
    }

    private static String callSortKey(JavaCall<?> call) {
        return call.getTarget().getOwner().getName() + "#" + call.getTarget().getFullName();
    }

    private static String logicalEntryName(JavaClass transactionalClass, JavaMethod method) {
        if (method.getOwner().equals(transactionalClass)) {
            return method.getFullName();
        }
        String parameters = method.getRawParameterTypes().stream()
            .map(JavaClass::getName)
            .collect(Collectors.joining(", "));
        return transactionalClass.getName() + "." + method.getName() + "(" + parameters + ")"
            + " [inherited from " + method.getOwner().getName() + "]";
    }

    private static String displayName(JavaCodeUnit codeUnit) {
        return codeUnit.getOwner().getSimpleName() + "." + codeUnit.getName() + "()";
    }

    private static String displayName(JavaCall<?> call) {
        return call.getTarget().getOwner().getSimpleName() + "." + call.getTarget().getName()
            + "() [" + call.getSourceCodeLocation() + "]";
    }

    private static List<String> append(List<String> path, String next) {
        List<String> result = new ArrayList<>(path.size() + 1);
        result.addAll(path);
        result.add(next);
        return List.copyOf(result);
    }

    static ArchCondition<JavaClass> notReachOtherDomainRepositories() {
        return new ArchCondition<>("not transitively reach other-domain repositories from @Transactional entries") {
            private SingleImplementationIndex implementations = new SingleImplementationIndex(List.of());

            @Override
            public void init(Collection<JavaClass> classes) {
                // @AnalyzeClassesが既に取り込んだ集合だけを使い、クラスごとの全候補走査を避ける。
                implementations = new SingleImplementationIndex(classes);
            }

            @Override
            public void check(JavaClass clazz, ConditionEvents events) {
                for (TransitiveViolation violation : findViolations(clazz, implementations, AUTHORIZATION_BOUNDARIES)) {
                    if (Boolean.getBoolean(DIAGNOSTICS_PROPERTY)) {
                        System.err.println("[D-3T] " + violation.diagnosticPath());
                    }
                    events.add(SimpleConditionEvent.violated(clazz, violation.freezeKey()));
                }
            }
        };
    }

    /** 取込集合内の単一具象実装を一度だけ索引化し、interface呼び出しだけを補完する。 */
    private static final class SingleImplementationIndex {
        private final Map<String, JavaClass> singleImplementations = new LinkedHashMap<>();
        private final Map<String, Map<InvocationSite, EnumSet<InvocationKind>>> invocationSites =
            new LinkedHashMap<>();

        private SingleImplementationIndex(Iterable<JavaClass> importedClasses) {
            Map<String, List<JavaClass>> candidates = new LinkedHashMap<>();
            for (JavaClass candidate : importedClasses) {
                if (!isWithinApp(candidate) || candidate.isInterface()
                        || candidate.getModifiers().contains(JavaModifier.ABSTRACT)) {
                    continue;
                }
                for (JavaClass contract : candidate.getAllRawInterfaces()) {
                    candidates.computeIfAbsent(contract.getName(), ignored -> new ArrayList<>()).add(candidate);
                }
            }
            candidates.forEach((contract, implementations) -> {
                if (implementations.size() == 1) {
                    singleImplementations.put(contract, implementations.getFirst());
                }
            });
        }

        private List<? extends JavaCodeUnit> resolve(JavaCall<?> call) {
            Optional<? extends JavaCodeUnit> original = call.getTarget().resolveMember();
            JavaClass owner = call.getTarget().getOwner();
            if (!(call instanceof JavaMethodCall methodCall) || !owner.isInterface()) {
                return original.stream().toList();
            }
            // interfaceのstatic/private本体は実装クラスのoverride対象ではない。
            if (original.isPresent() && (original.get().getModifiers().contains(JavaModifier.STATIC)
                    || original.get().getModifiers().contains(JavaModifier.PRIVATE))) {
                return original.stream().toList();
            }
            JavaClass implementation = singleImplementations.get(owner.getName());
            if (implementation == null) {
                return original.stream().toList();
            }
            Optional<? extends JavaCodeUnit> dispatched = dispatch(methodCall, implementation, original);
            // defaultの明示superだけが通常の単一実装dispatchと異なる。必要なoriginだけ遅延解析する。
            if (original.isEmpty() || original.get().getModifiers().contains(JavaModifier.ABSTRACT)
                    || !call.getOriginOwner().isAssignableTo(owner.getName())) {
                return dispatched.stream().toList();
            }
            // lambdaのoriginはArchUnitが外側へ正規化するため、生の命令位置と照合せず従来解決を保持する。
            if (call.isDeclaredInLambda()) {
                return original.stream().toList();
            }
            JavaCodeUnit origin = call.getOrigin();
            InvocationSite site = new InvocationSite(origin.getName(), descriptor(origin.getRawParameterTypes(),
                origin.getRawReturnType()), owner.getName().replace('.', '/'), methodCall.getTarget().getName(),
                descriptor(methodCall.getTarget().getRawParameterTypes(), methodCall.getTarget().getRawReturnType()),
                call.getLineNumber());
            EnumSet<InvocationKind> kinds = invocationSites.computeIfAbsent(call.getOriginOwner().getName(),
                ignored -> readInvocationSites(call.getOriginOwner())).get(site);
            if (kinds == null) {
                throw new IllegalStateException("D-3Tのinterface呼び出し命令を特定できない: " + call);
            }
            List<JavaCodeUnit> bodies = new ArrayList<>();
            if (kinds.contains(InvocationKind.SPECIAL)) {
                original.ifPresent(bodies::add);
            }
            if (kinds.contains(InvocationKind.VIRTUAL)) {
                dispatched.filter(body -> !bodies.contains(body)).ifPresent(bodies::add);
            }
            return List.copyOf(bodies);
        }

        private Optional<? extends JavaCodeUnit> dispatch(JavaMethodCall methodCall, JavaClass implementation,
                Optional<? extends JavaCodeUnit> original) {
            String[] parameterTypes = methodCall.getTarget().getRawParameterTypes().stream()
                .map(JavaClass::getName).toArray(String[]::new);
            Optional<JavaClass> current = Optional.of(implementation);
            while (current.isPresent()) {
                Optional<JavaMethod> method = current.get()
                    .tryGetMethod(methodCall.getTarget().getName(), parameterTypes);
                if (method.isPresent()) {
                    // subclass側の宣言を先に採り、未呼出overloadや隠れた基底実装へ広げない。
                    return method;
                }
                current = current.get().getRawSuperclass();
            }
            // クラスに本体が無いときは、子interfaceの再宣言も含めて最具体の宣言を選ぶ。
            // 抽象宣言を先に除くと、子が再抽象化した親defaultを誤って採ってしまう。
            List<JavaMethod> declarations = implementation.getAllRawInterfaces().stream()
                .flatMap(contract -> contract.tryGetMethod(methodCall.getTarget().getName(), parameterTypes).stream())
                .filter(method -> !method.getModifiers().contains(JavaModifier.STATIC)
                    && !method.getModifiers().contains(JavaModifier.PRIVATE))
                .toList();
            List<JavaMethod> mostSpecific = declarations.stream()
                .filter(method -> declarations.stream().noneMatch(other ->
                    !other.getOwner().equals(method.getOwner())
                        && other.getOwner().isAssignableTo(method.getOwner().getName())))
                .toList();
            if (mostSpecific.size() == 1
                    && !mostSpecific.getFirst().getModifiers().contains(JavaModifier.ABSTRACT)) {
                return Optional.of(mostSpecific.getFirst());
            }
            // 解決不能・曖昧な枝を全defaultへ広げず、従来の静的解決だけを保持する。
            return original;
        }

        private static Map<InvocationSite, EnumSet<InvocationKind>> readInvocationSites(JavaClass originOwner) {
            Map<InvocationSite, EnumSet<InvocationKind>> sites = new LinkedHashMap<>();
            var source = originOwner.getSource().orElseThrow(() ->
                new IllegalStateException("D-3Tの命令解析元が無い: " + originOwner.getName()));
            try (InputStream input = source.getUri().toURL().openStream()) {
                new ClassReader(input).accept(new ClassVisitor(SpringAsmInfo.ASM_VERSION) {
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String methodDescriptor,
                            String signature, String[] exceptions) {
                        return new MethodVisitor(SpringAsmInfo.ASM_VERSION) {
                            private int line;

                            @Override
                            public void visitLineNumber(int number, org.springframework.asm.Label start) {
                                line = number;
                            }

                            @Override
                            public void visitMethodInsn(int opcode, String owner, String targetName,
                                    String targetDescriptor, boolean isInterface) {
                                if (isInterface && (opcode == Opcodes.INVOKESPECIAL
                                        || opcode == Opcodes.INVOKEINTERFACE)) {
                                    InvocationSite site = new InvocationSite(name, methodDescriptor, owner,
                                        targetName, targetDescriptor, line);
                                    sites.computeIfAbsent(site, ignored -> EnumSet.noneOf(InvocationKind.class))
                                        .add(opcode == Opcodes.INVOKESPECIAL
                                            ? InvocationKind.SPECIAL : InvocationKind.VIRTUAL);
                                }
                            }
                        };
                    }
                }, ClassReader.SKIP_FRAMES);
            } catch (IOException exception) {
                throw new IllegalStateException("D-3Tの命令解析に失敗: " + source.getUri(), exception);
            }
            return sites;
        }

        private static String descriptor(List<JavaClass> parameters, JavaClass returnType) {
            return "(" + parameters.stream().map(SingleImplementationIndex::descriptor)
                .collect(Collectors.joining()) + ")" + descriptor(returnType);
        }

        private static String descriptor(JavaClass type) {
            if (type.isArray()) {
                return "[" + descriptor(type.getComponentType());
            }
            return switch (type.getName()) {
                case "void" -> "V";
                case "boolean" -> "Z";
                case "byte" -> "B";
                case "char" -> "C";
                case "short" -> "S";
                case "int" -> "I";
                case "long" -> "J";
                case "float" -> "F";
                case "double" -> "D";
                default -> "L" + type.getName().replace('.', '/') + ";";
            };
        }

        private enum InvocationKind { SPECIAL, VIRTUAL }

        private record InvocationSite(String originName, String originDescriptor, String targetOwner,
            String targetName, String targetDescriptor, int line) { }
    }

    record TransitiveViolation(
        String entryFullName,
        String sourceDomain,
        String repositoryType,
        String targetDomain,
        String diagnosticPath
    ) {
        String freezeKey() {
            return String.format(
                "@Transactional entry %s (domain '%s') reaches other-domain repository %s (domain '%s') [D-3T]",
                entryFullName, sourceDomain, repositoryType, targetDomain);
        }
    }

    private record PathNode(JavaCodeUnit codeUnit, List<String> path, boolean billingAsyncAudit) { }

    private record TransactionalEntry(JavaMethod method, String logicalName) { }
}
