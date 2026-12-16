package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.activity.service.ActivityScopeAccessGuard;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.acl.MultipartContentTargetResolver;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 陣 A3-5b で「対応不要」と判定した ID 指定経路の根拠を固める番人（戦役 CMP-261201-2347）。
 *
 * <p>ここで固めた前提が崩れる（範囲外のスコープを取り得るようになる）と赤になり、閉鎖の個別ゲートが要ることを知らせる。
 * 範囲内のスコープ種別の列挙（スケジュール・ファイル・ToDo 等）は {@code ExtendedScopeTypeGuardTest#列挙の取りこぼし検知}
 * で全定数が範囲内であることを固めている。</p>
 */
@DisplayName("範囲外スコープの ID 指定経路: 対応不要の根拠（陣 A3-5b）")
class ExtendedScopeByIdNotApplicableTest {

    @Test
    @DisplayName("スケジュール: 所属スコープはチーム・組織・個人の ID 列だけで、範囲外のスコープ種別の列を持たない")
    void スケジュールは範囲外スコープを持たない() {
        Set<String> scopeLikeFields = Arrays.stream(ScheduleEntity.class.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()))
                .map(Field::getName)
                .filter(name -> name.toLowerCase().contains("scope") || name.toLowerCase().contains("village")
                        || name.toLowerCase().contains("tournament") || name.toLowerCase().contains("committee"))
                .collect(Collectors.toSet());
        assertThat(scopeLikeFields).as("ScheduleEntity にスコープ種別・範囲外 ID の列が増えたら個別ゲートを検討する").isEmpty();
        assertThat(Arrays.stream(ScheduleEntity.class.getDeclaredFields()).map(Field::getName))
                .contains("teamId", "organizationId", "userId");
    }

    @Test
    @DisplayName("ファイル（分割アップロード）: セッションを作る宛先の解決はブログ・スケジュールの 2 つだけ（範囲外の ACL 境界を作らない）")
    void 分割アップロードの宛先はブログとスケジュールだけ() {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(MultipartContentTargetResolver.class));
        Set<String> resolvers = scanner.findCandidateComponents("com.mannschaft.app").stream()
                .map(BeanDefinition::getBeanClassName)
                .collect(Collectors.toSet());
        // 両者の宛先はチーム・組織・個人（StorageScopeType / スケジュールの 3 列）だけで、村・大会の ACL 境界を作らない
        assertThat(resolvers).containsExactlyInAnyOrder(
                "com.mannschaft.app.cms.service.BlogMediaAclService",
                "com.mannschaft.app.schedule.service.ScheduleMediaAclService");
    }

    @Test
    @DisplayName("コメント（活動記録）: 委員会スコープの活動記録は閉鎖と無関係に誰にも見せない（既存の 403 COMMON_002。閉鎖コードを返さない）")
    void 委員会の活動記録は既存の判定で常に拒否() {
        AccessControlService accessControlService = mock(AccessControlService.class);
        ScopeContentAccessGate gate = mock(ScopeContentAccessGate.class);
        ActivityScopeAccessGuard guard = new ActivityScopeAccessGuard(accessControlService, gate);

        assertThatThrownBy(() -> guard.checkScopeContentAccess(1L, ActivityScopeType.COMMITTEE, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        assertThatThrownBy(() -> guard.checkMembershipForWrite(1L, ActivityScopeType.COMMITTEE, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        assertThat(guard.canAccessScopeContent(1L, ActivityScopeType.COMMITTEE, 1L)).isFalse();
        verifyNoInteractions(accessControlService, gate);
    }
}
