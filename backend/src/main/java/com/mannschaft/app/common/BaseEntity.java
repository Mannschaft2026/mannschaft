package com.mannschaft.app.common;

import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.AccessLevel;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * 全エンティティの基底クラス。ID・作成日時・更新日時を共通管理する。
 */
@Getter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@MappedSuperclass
public abstract class BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /**
     * 更新日時をいったん null にして、エンティティを確実に dirty にする（{@code @Version} を加算させたいが、
     * 他に変更する列が無い更新で使う）。null のままには残らない：flush 時に {@link #onUpdate()} が現在時刻で埋める。
     * 時刻の取得（引数なしの now()）をここで増やさないための作り。flush 前に updatedAt を読まないこと。
     */
    protected void markUpdated() {
        this.updatedAt = null;
    }

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
