package com.mannschaft.app.common;

import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1-A移設前の39メソッドと、Inbox最新ロール解決用の利用者活性照会1件、来場者予約の自己承認制限用の
 * 他の権限者照会1件（CMP-261209-0947）、予約枠テンプレの担当者の警告の宛先候補の照会1件
 * （{@code listTeamAdminAndPermittedDeputyIds}。CMP-261216-1048 PR-3）、
 * 副管理者の委任だけを見る判定2件（CMP-261224-1218）、管理系ロールの形と在籍中の所属ロール種別を
 * 1 回で読む照会2件（{@code resolveScopeManagerRole}・{@code findActiveMembershipRoleKinds}。CMP-261224-1608）を
 * 含む公開46契約と、その結果の nested enum {@code ScopeManagerRole} を固定する。
 * 既存契約を保持し、Inboxのfresh batchで利用者活性を一度だけ確認する追加読取も明示的に検証する。
 */
class AccessControlServiceInterfaceContractTest {

    @Test
    void 同じ完全修飾名を認可interfaceとして維持する() {
        assertThat(AccessControlService.class.getName())
                .isEqualTo("com.mannschaft.app.common.AccessControlService");
        assertThat(Modifier.isPublic(AccessControlService.class.getModifiers())).isTrue();
        assertThat(AccessControlService.class.isInterface()).isTrue();
    }

    @Test
    void 既存39件とInbox最新解決用活性照会と自己承認制限用の他権限者照会と担当者警告の宛先候補照会と委任判定2件と管理系ロールの形と在籍種別の照会2件を含む公開46メソッドの引数と戻り値の型を維持する() {
        assertThat(Arrays.stream(AccessControlService.class.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .filter(method -> !method.isSynthetic())
                .map(method -> typeName(method.getGenericReturnType()) + " " + method.getName() + "("
                        + Arrays.stream(method.getGenericParameterTypes())
                                .map(AccessControlServiceInterfaceContractTest::typeName)
                                .collect(Collectors.joining(",")) + ")"))
                .containsExactlyInAnyOrder(
                        "Map<TeamUserKey,TeamMembershipState> getTeamMembershipStates(Collection<TeamUserKey>)",
                        "void checkMembership(Long,Long,String)",
                        "boolean isMember(Long,Long,String)",
                        "List<Long> listActiveMemberIds(Long,String)",
                        "boolean isRegularMemberOrAbove(Long,Long,String)",
                        "void checkRegularMemberOrAbove(Long,Long,String)",
                        "List<Long> listActiveRegularMemberIds(Long,String)",
                        "boolean isMemberOrDescendant(Long,Long,String)",
                        "boolean isMemberOrDescendant(Long,Long,String,boolean)",
                        "void checkMembershipOrDescendant(Long,Long,String)",
                        "void checkMembershipOrDescendant(Long,Long,String,boolean)",
                        "String getRoleName(Long,Long,String)",
                        "String resolveEffectiveRoleName(Long,Long,String)",
                        "Map<Long,String> resolveEffectiveRoleNames(Collection<Long>,Long,String)",
                        "Map<Long,String> resolveEffectiveRoleNamesIncludingOrgDescendants(Collection<Long>,Long)",
                        "boolean isSupporter(Long,Long,String)",
                        "boolean isAdminOrAbove(Long,Long,String)",
                        "boolean isAdmin(Long,Long,String)",
                        "boolean hasRoleOrAbove(Long,Long,String,String)",
                        "void checkAdminOrAbove(Long,Long,String)",
                        "void checkScopeAdminOnly(Long,Long,String)",
                        "boolean canActAsScopeAdminOnly(Long,Long,String)",
                        "void checkAdminOrHasPermission(Long,Long,String,String)",
                        "boolean hasAdminOrPermissionInScope(Long,Long,String,String)",
                        "void checkAdminOrHasPermissionInScope(Long,Long,String,String)",
                        "boolean hasOtherAdminOrPermissionHolderInScope(Long,Long,String,String)",
                        "boolean hasAdminOrDelegatedPermissionInScope(Long,Long,String,String)",
                        "void checkAdminOrHasDelegatedPermissionInScope(Long,Long,String,String)",
                        "boolean isSystemAdmin(Long)",
                        "boolean isActiveUser(Long)",
                        "void checkSystemAdmin(Long)",
                        "void checkAdminOrAboveIncludingPlatform(Long,Long,String)",
                        "void checkNotLastSystemAdmin(Long)",
                        "void checkPermission(Long,Long,String,String)",
                        "boolean hasPermission(Long,Long,String,String)",
                        "void checkOwnerOrAdmin(Long,Long,Long,String)",
                        "void checkCareLink(Long,Long)",
                        "boolean hasActiveCareLink(Long,Long)",
                        "Map<Long,LocalDateTime> findActiveMembershipJoinedAtByScope(Long,String)",
                        "int countActiveDistinctMembers(String,Long)",
                        "Map<Long,Integer> countActiveDistinctMembersByScopes(String,Collection<Long>)",
                        "Set<Long> findAffiliatedScopeIds(Long,String)",
                        "Set<Long> findAdminOrAboveScopeIds(Long,String)",
                        // CMP-261216-1048 PR-3: 予約枠テンプレの担当者の警告の宛先候補（ADMIN と権限を持つ DEPUTY_ADMIN）
                        "List<Long> listTeamAdminAndPermittedDeputyIds(Long,String)",
                        // CMP-261224-1608: 管理系ロールの形と在籍中の所属ロール種別を 1 回の読み取りで返す
                        "ScopeManagerRole resolveScopeManagerRole(Long,Long,String,String)",
                        "Set<String> findActiveMembershipRoleKinds(Long,Long,String)");
    }

    @Test
    void 公開定数とnestedRecordの完全修飾名と構成を維持する() throws Exception {
        var constant = AccessControlService.class.getField("PLATFORM_SCOPE_TYPE");
        assertThat(Modifier.isStatic(constant.getModifiers())).isTrue();
        assertThat(Modifier.isFinal(constant.getModifiers())).isTrue();
        assertThat(constant.getType()).isEqualTo(String.class);
        assertThat(constant.get(null)).isEqualTo("PLATFORM");
        assertThat(Arrays.stream(AccessControlService.class.getFields()).map(field -> field.getName()))
                .containsExactly("PLATFORM_SCOPE_TYPE");
        assertRecord(AccessControlService.TeamUserKey.class, "TeamUserKey", "teamId:Long", "userId:Long");
        assertRecord(AccessControlService.TeamMembershipState.class, "TeamMembershipState",
                "active:boolean", "regularMemberOrAbove:boolean");
        assertThat(Arrays.stream(AccessControlService.class.getDeclaredClasses())
                .filter(type -> Modifier.isPublic(type.getModifiers())).map(Class::getSimpleName))
                .containsExactlyInAnyOrder("TeamUserKey", "TeamMembershipState", "ScopeManagerRole");
        // CMP-261224-1608: resolveScopeManagerRole の結果
        Class<?> role = AccessControlService.ScopeManagerRole.class;
        assertThat(role.getName()).isEqualTo("com.mannschaft.app.common.AccessControlService$ScopeManagerRole");
        assertThat(Modifier.isPublic(role.getModifiers())).isTrue();
        assertThat(role.isEnum()).isTrue();
        assertThat(Arrays.stream(AccessControlService.ScopeManagerRole.values()).map(Enum::name))
                .containsExactly("ADMIN", "PERMITTED_DEPUTY", "UNPERMITTED_DEPUTY", "NONE");
        assertThat(Arrays.stream(AccessControlService.ScopeManagerRole.values())
                .filter(AccessControlService.ScopeManagerRole::permitted).map(Enum::name))
                .containsExactly("ADMIN", "PERMITTED_DEPUTY");
    }

    private static void assertRecord(Class<?> type, String name, String... components) {
        assertThat(type.getName()).isEqualTo("com.mannschaft.app.common.AccessControlService$" + name);
        assertThat(Modifier.isPublic(type.getModifiers())).isTrue();
        assertThat(Modifier.isStatic(type.getModifiers())).isTrue();
        assertThat(type.isRecord()).isTrue();
        assertThat(Arrays.stream(type.getRecordComponents())
                .map(component -> component.getName() + ":" + typeName(component.getGenericType())))
                .containsExactly(components);
    }

    private static String typeName(Type type) {
        return type.getTypeName().replace("java.lang.", "").replace("java.util.", "")
                .replace("java.time.", "")
                .replace("com.mannschaft.app.common.AccessControlService$", "").replace(" ", "");
    }
}
