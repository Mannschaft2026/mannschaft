package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;

/**
 * 他機能がシステムで作る「管理者だけに見せる共有ファイル」の組み立て（CMP-261226-1810）。
 *
 * <p>最低可視ロール {@link FileVisibilityRole#ADMINS_AND_ABOVE} をファイルに必ず付ける。フォルダは会員が先に同名で
 * 作っていることがあるため、フォルダの値には頼らない。見せる範囲の決め方をファイル共有の側に置き、呼び出し側の機能が
 * Entity の組み立てに依存しないようにする（D-1 ドメイン境界）。保存と版の登録は呼び出し側が行う。</p>
 */
public final class AdminOnlySharedFileFactory {

    private AdminOnlySharedFileFactory() {
    }

    /** 最低可視ロールを付けた未保存の共有ファイルを組み立てる。 */
    public static SharedFileEntity create(Long folderId, String name, String fileKey, long fileSize,
                                          String contentType, String description, Long createdBy) {
        return SharedFileEntity.builder()
                .folderId(folderId)
                .name(name)
                .fileKey(fileKey)
                .fileSize(fileSize)
                .contentType(contentType)
                .description(description)
                .createdBy(createdBy)
                .minVisibleRole(FileVisibilityRole.ADMINS_AND_ABOVE)
                .build();
    }
}
