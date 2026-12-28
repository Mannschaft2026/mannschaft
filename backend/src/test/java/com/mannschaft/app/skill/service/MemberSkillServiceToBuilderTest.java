package com.mannschaft.app.skill.service;

import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.skill.entity.MemberSkillEntity;
import com.mannschaft.app.skill.repository.MemberSkillQueryRepository;
import com.mannschaft.app.skill.repository.MemberSkillRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * MemberSkillService の toBuilder 廃止・id 保持を固定する回帰テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MemberSkillService toBuilder廃止回帰テスト")
class MemberSkillServiceToBuilderTest {

    @Mock
    private MemberSkillRepository memberSkillRepository;

    @Mock
    private MemberSkillQueryRepository memberSkillQueryRepository;

    @Mock
    private SkillCategoryService skillCategoryService;

    @Mock
    private DomainEventPublisher eventPublisher;

    @Mock
    private ScopeLifecycleLockService scopeLifecycleLockService;

    @InjectMocks
    private MemberSkillService memberSkillService;

    private static final Long SKILL_ID = 1L;
    private static final Long USER_ID = 10L;

    @Test
    @DisplayName("updateSkill → save に渡るエンティティが findById の同一インスタンスで id を保持する")
    void updateSkill_savesOriginalInstanceWithIdPreserved() throws Exception {
        MemberSkillEntity entity = MemberSkillEntity.builder()
                .userId(USER_ID)
                .scopeType("TEAM")
                .scopeId(1L)
                .name("Java SE 17")
                .build();
        // id と version をリフレクションでセット
        setField(entity, "id", SKILL_ID);
        setField(entity, "version", 0L);

        given(memberSkillRepository.findByIdAndDeletedAtIsNull(SKILL_ID)).willReturn(Optional.of(entity));
        given(memberSkillRepository.save(any())).willReturn(entity);

        // シグネチャ: updateSkill(id, scopeType, scopeId, name, issuer, credentialNumber, acquiredOn, expiresAt, version)
        memberSkillService.updateSkill(SKILL_ID, "TEAM", 1L,
                "更新スキル", null, null, LocalDate.of(2020, 1, 1), null, 0L, 0L);

        ArgumentCaptor<MemberSkillEntity> captor = ArgumentCaptor.forClass(MemberSkillEntity.class);
        verify(memberSkillRepository).save(captor.capture());
        // save に渡るのが findById の同一インスタンスかつ id を保持していることを検証
        assertThat(captor.getValue()).isSameAs(entity);
        assertThat(captor.getValue().getId()).isEqualTo(SKILL_ID);
    }

    @Test
    @DisplayName("package-private更新もSpring CGLIBでwrite-TXに入り、共通ロックを経てcommitする")
    void packagePrivate更新はクラスProxyで書込トランザクションになる() throws Exception {
        MemberSkillEntity entity = MemberSkillEntity.builder().userId(USER_ID).scopeType("TEAM")
                .scopeId(1L).name("更新前").build();
        setField(entity, "id", SKILL_ID);
        setField(entity, "version", 0L);
        given(memberSkillRepository.findByIdAndDeletedAtIsNull(SKILL_ID)).willReturn(Optional.of(entity));
        given(memberSkillRepository.save(any())).willReturn(entity);
        PlatformTransactionManager manager = org.mockito.Mockito.mock(PlatformTransactionManager.class);
        SimpleTransactionStatus status = new SimpleTransactionStatus();
        given(manager.getTransaction(any())).willReturn(status);
        ProxyFactory factory = new ProxyFactory(memberSkillService);
        factory.setProxyTargetClass(true);
        // Spring6のProxyTransactionManagementConfigurationと同じ非public対応の属性sourceを使う。
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource(false)));
        MemberSkillService proxy = (MemberSkillService) factory.getProxy();

        proxy.updateSkill(SKILL_ID, "TEAM", 1L, "更新後", null, null, null, null, 0L, 7L);

        ArgumentCaptor<TransactionDefinition> definition = ArgumentCaptor.forClass(TransactionDefinition.class);
        var order = org.mockito.Mockito.inOrder(manager, scopeLifecycleLockService, memberSkillRepository);
        order.verify(manager).getTransaction(definition.capture());
        order.verify(scopeLifecycleLockService).lockAndCheckGeneration(
                com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind.TEAM, 1L, 7L,
                com.mannschaft.app.skill.SkillErrorCode.SKILL_002);
        order.verify(memberSkillRepository).findByIdAndDeletedAtIsNull(SKILL_ID);
        order.verify(memberSkillRepository).save(entity);
        order.verify(manager).commit(status);
        assertThat(definition.getValue().isReadOnly()).isFalse();
        assertThat(definition.getValue().getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    private void setField(Object target, String fieldName, Object value) throws Exception {
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                java.lang.reflect.Field f = clazz.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }
}
