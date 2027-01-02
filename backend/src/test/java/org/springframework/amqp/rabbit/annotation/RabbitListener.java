package org.springframework.amqp.rabbit.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 試験専用の代役: spring-rabbit は依存に無いので、金銭系の番人（{@code MoneyServiceAuthzEntryArchTest}）の自己試験で
 * 起動注釈 {@code @RabbitListener} を FQN で照合できることを確かめるため、同名の FQN の注釈を試験のソースにだけ置く
 * （検分 中-3）。本物の属性は持たない。本番のクラスパスには入らない。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RabbitListener {
}
