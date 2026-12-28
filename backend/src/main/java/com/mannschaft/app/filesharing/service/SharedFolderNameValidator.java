package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 共有フォルダ名の重複判定（CMP-261224-1829）。
 *
 * <p>通常の作成 API（チーム・組織・個人・大会／ディビジョン・汎用 {@code POST /api/v1/files/folders}）の重複判定を
 * ここに集約する。呼び出し側は「組み立て → 判定 → 保存」の順で、保存前のエンティティを渡す。認可と親フォルダの検証は
 * 呼び出し側で判定より先に済ませること（他スコープの名前を 409／201 の違いで確かめさせない）。</p>
 *
 * <ul>
 *   <li>配下（{@code parentId} あり）: 同じ親の中で判定する（親のスコープ整合は呼び出し側が検証済み）。</li>
 *   <li>ルート直下（{@code parentId} なし）: 作成先スコープの中だけで判定する。TEAM は {@code team_id}、ORGANIZATION は
 *       {@code organization_id} かつ {@code scope_ref_id IS NULL}、PERSONAL は {@code user_id}、大会系は
 *       {@code organization_id} と {@code scope_ref_id}。数値 ID が重なるので {@code scope_type} は必ず条件に入れる。</li>
 * </ul>
 *
 * <p>論理削除済みは {@code @SQLRestriction} により数えない。大文字小文字・アクセントの扱いは DB の照合順序に従う
 * （Java 側で正規化しない）。トランザクションは呼び出し側のものに乗る。</p>
 */
@Component
@RequiredArgsConstructor
public class SharedFolderNameValidator {

    private final SharedFolderRepository folderRepository;

    /**
     * 保存前のフォルダが、同じ親（ルート直下なら同じスコープのルート）の中で名前が重複しないことを確かめる。
     *
     * @param unsaved 保存前のフォルダ（scopeType とスコープ ID・parentId・name を組み立て済み）
     * @throws BusinessException     同名のフォルダが既にある（409 {@code FILE_SHARING_013}）
     * @throws IllegalStateException scopeType や必須のスコープ ID が欠けている（照会しない）
     */
    public void requireUniqueAmongSiblings(SharedFolderEntity unsaved) {
        String name = unsaved.getName();
        if (unsaved.getParentId() != null) {
            reject(folderRepository.existsByParentIdAndName(unsaved.getParentId(), name));
            return;
        }
        FileScopeType scopeType = require(unsaved.getScopeType(), "scopeType");
        boolean taken = switch (scopeType) {
            case TEAM -> folderRepository.existsByScopeTypeAndTeamIdAndParentIdIsNullAndName(
                    scopeType, require(unsaved.getTeamId(), "teamId"), name);
            case ORGANIZATION -> folderRepository.existsByScopeTypeAndOrganizationIdAndScopeRefIdIsNullAndParentIdIsNullAndName(
                    scopeType, require(unsaved.getOrganizationId(), "organizationId"), name);
            case PERSONAL -> folderRepository.existsByScopeTypeAndUserIdAndParentIdIsNullAndName(
                    scopeType, require(unsaved.getUserId(), "userId"), name);
            case TOURNAMENT, TOURNAMENT_DIVISION -> {
                Long organizationId = require(unsaved.getOrganizationId(), "organizationId");
                Long scopeRefId = require(unsaved.getScopeRefId(), "scopeRefId");
                yield folderRepository.existsByScopeTypeAndOrganizationIdAndScopeRefIdAndParentIdIsNullAndName(
                        scopeType, organizationId, scopeRefId, name);
            }
        };
        reject(taken);
    }

    private static void reject(boolean taken) {
        if (taken) {
            throw new BusinessException(FileSharingErrorCode.FOLDER_NAME_DUPLICATE);
        }
    }

    /**
     * Spring Data の派生クエリは null 引数を {@code IS NULL} にするため、欠落したスコープ ID で照会すると
     * 別スコープを横断してしまう。照会の前に落とす。
     */
    private static <T> T require(T value, String field) {
        if (value == null) {
            throw new IllegalStateException("フォルダ名の重複判定に必要な " + field + " がありません");
        }
        return value;
    }
}
