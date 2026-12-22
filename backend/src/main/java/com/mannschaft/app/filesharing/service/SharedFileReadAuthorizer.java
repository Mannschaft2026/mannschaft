package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ファイル ID 起点の読み取り・派生リソース操作（バージョン・コメント）の閲覧認可（CMP-261124-0159 PR-D1）。
 *
 * <p>ファイル → フォルダを解決し、{@link SharedFolderAccessGuard#authorizeFileView} を当てる
 * （スコープ所属・親チーム上限・実効最低可視ロール。大会系は連絡スペース認可）。ファイル本体の詳細
 * （{@code GET /api/v1/files/{fileId}}）と同じ認可を、バージョン一覧・コメントにも揃えるための入口。</p>
 *
 * <p>トランザクションを開かない Controller 前段の部品とする。{@code @Transactional} の Service 内から共通の門
 * （他ドメインの在籍照会）へ到達させると、番人 D-3T の新規違反になるため。</p>
 */
@Component
@RequiredArgsConstructor
public class SharedFileReadAuthorizer {

    private final SharedFileRepository fileRepository;
    private final SharedFolderRepository folderRepository;
    private final SharedFolderAccessGuard folderAccessGuard;

    /**
     * ファイルの閲覧認可を当てる。不在は {@code FILE_NOT_FOUND}（404）。
     *
     * @param fileId ファイル ID
     * @param userId 操作ユーザー ID（未認証は null）
     */
    public void authorizeFileView(Long fileId, Long userId) {
        SharedFileEntity file = fileRepository.findById(fileId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
        SharedFolderEntity folder = folderRepository.findById(file.getFolderId())
                // 親フォルダが論理削除済みでもファイル不在と同一の応答にする（存在の区別を作らない。認可基盤規約 §存在秘匿）。
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
        folderAccessGuard.authorizeFileView(folder, file, userId);
    }
}
