package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * ファイル共有ドメインの認可判定を一元化するガード。
 *
 * <p>判定はすべて<b>取得済みのフォルダ／ファイルエンティティ</b>を入力に取り、そのエンティティが保持する
 * スコープ（{@code scope_type} / {@code team_id} / {@code organization_id} / {@code user_id}）に基づく。
 * リクエストが申告したスコープ種別・スコープ ID は判定材料に用いない。エンティティの解決は呼び出し側
 * （{@link SharedFolderQueryService} / {@link SharedFolderService}）が行い、本クラスは判定のみを担う。</p>
 *
 * <p>適用する階層は 3 段である。</p>
 * <ol>
 *   <li><b>基本認可</b> — スコープ所属（PERSONAL は所有者本人 / TEAM・ORGANIZATION はメンバー /
 *       大会系は {@link FolderScopeAccessGuard} へ委譲）</li>
 *   <li><b>B: 最低可視ロール</b> — {@code min_visible_role}（ファイル値優先・フォルダ継承）</li>
 *   <li><b>C: ダウンロード禁止フラグ</b> — フォルダ OR ファイルの {@code download_disabled}</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class SharedFolderAccessGuard {

    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final FolderScopeAccessGuard folderScopeAccessGuard;

    /**
     * フォルダ実体のスコープに応じて閲覧認可を当てる（基本認可 ＋ B: フォルダ最低可視ロール）。
     */
    public void authorizeView(SharedFolderEntity folder, Long userId) {
        authorizeBaseView(folder, userId);
        applyMinVisibleRole(folder, folder.getMinVisibleRole(), userId);
    }

    /**
     * ファイル単位の閲覧認可を当てる（基本認可 ＋ B: 実効最低可視ロール）。
     *
     * <p>実効最低可視ロールはファイル個別値を優先し、{@code null} ならフォルダ値を継承する。</p>
     */
    public void authorizeFileView(SharedFolderEntity folder, SharedFileEntity file, Long userId) {
        authorizeBaseViewForFile(folder, file, userId);
        applyMinVisibleRole(folder, effectiveMinRole(file, folder), userId);
    }

    /**
     * ファイル単位のダウンロード認可を当てる（閲覧認可 ＋ C: ダウンロード禁止フラグ）。
     *
     * <p>実効禁止 = フォルダ.{@code downloadDisabled} OR ファイル.{@code downloadDisabled}
     * （禁止は単調であり、ファイル側で解除できない）。運営アカウント（SYSTEM_ADMIN）も例外ではない（Z-C1 で素通しを除去）。</p>
     */
    public void authorizeDownload(SharedFolderEntity folder, SharedFileEntity file, Long userId) {
        authorizeFileView(folder, file, userId);
        requireDownloadEnabled(folder, file);
    }

    /**
     * C: ダウンロード禁止フラグのみを評価する（公開リンク経由の貫通防御）。
     *
     * <p>公開リンクはトークンが capability であるためスコープ認可は通さないが、
     * 本フラグは公開リンクでも必ず評価し、「リンク側で DL 許可にしても、ファイル／フォルダが
     * DL 禁止なら DL 不可」という AND 評価を保証する。</p>
     */
    public void requireDownloadEnabled(SharedFolderEntity folder, SharedFileEntity file) {
        if (isDownloadDisabled(folder, file)) {
            throw new BusinessException(FileSharingErrorCode.DOWNLOAD_DISABLED);
        }
    }

    /**
     * C: 実効ダウンロード禁止（フォルダ OR ファイル。禁止は単調・ファイルで解除不可）を判定する。
     *
     * <p>{@link #requireDownloadEnabled} の判定本体。公開リンクの access 応答で「ダウンロード不可」を
     * 先に知らせるため、例外を投げない形でも使う（判定を一か所に保ち、表示と実判定をずらさない）。
     * Entity を引数に取るため同一パッケージ内（{@link SharedFolderQueryService}）からのみ使う（D-1 API 境界）。</p>
     */
    boolean isDownloadDisabled(SharedFolderEntity folder, SharedFileEntity file) {
        return Boolean.TRUE.equals(folder.getDownloadDisabled())
                || Boolean.TRUE.equals(file.getDownloadDisabled());
    }

    /**
     * フォルダ実体のスコープに応じて<b>削除・公開リンク管理</b>の認可を当てる（閲覧より強い権限）。
     *
     * <ul>
     *   <li>PERSONAL: 所有者本人のみ。他人は {@code concealCode}（不在 ID と同一の 404・存在秘匿）。</li>
     *   <li>TEAM / ORGANIZATION: ADMIN / DEPUTY_ADMIN で、かつ非公開チームでは親チーム上限の内側
     *       （{@link ScopeContentAccessGate#isScopeAdminOrAboveWithoutExemption}。区分 (b): SYSTEM_ADMIN の免除を要求の種類によらず
     *       効かせない）なら許可する。そうでなく、そのスコープの中身を見られる在籍者
     *       （{@link ScopeContentAccessGate#canAccessScopeContentWithoutExemption}。免除なし）は権限不足として
     *       403 {@code COMMON_002}。中身を見られない者（非所属者・他チーム／他組織の利用者・チームロールの無い SYSTEM_ADMIN・
     *       在籍を失ってロールだけ残った非公開チームの元管理者）は {@code concealCode}（不在 ID と同一の 404。CMP-261222-1959。
     *       {@link #authorizeFileWrite} と同形）。公開側のチーム・組織では在籍行を持たない管理者も従来どおり通す
     *       （F00 §20.2 規則 9・CMP-261224-2206 マスター裁定 Q1／Q3）。</li>
     *   <li>TOURNAMENT / TOURNAMENT_DIVISION: {@link FolderScopeAccessGuard#checkFolderPostByFolderId} へ委譲（不変）。</li>
     * </ul>
     *
     * <p>配下ごとの削除（{@code SharedFolderQueryService#deleteFolder}）は部分木の収集・ロックの前に、公開リンク管理
     * （{@code SharedFolderQueryService#authorizeLinkManageByFileId}・{@code SharedFileLinkService#deleteLink}）は一覧の取得・
     * 非公開チームの発行制限の前に本判定を当てる。拒否の照会は許可判定の後に在籍判定が 1 段増えるだけで、配下の件数に依存しない。</p>
     *
     * <p>この 2 引数版はフォルダ ID 起点（配下ごとの削除）の入口で、見られない者への応答は不在フォルダと同一の
     * {@code FOLDER_NOT_FOUND}。ファイル ID・リンク ID 起点の公開リンク管理は、応答を指定する同一パッケージ内の
     * {@link #authorizeDelete(SharedFolderEntity, Long, FileSharingErrorCode)} を使う。</p>
     *
     * @param folder 対象フォルダ
     * @param userId 操作者（未認証は {@code null}）
     */
    public void authorizeDelete(SharedFolderEntity folder, Long userId) {
        authorizeDelete(folder, userId, FileSharingErrorCode.FOLDER_NOT_FOUND);
    }

    /**
     * {@link #authorizeDelete(SharedFolderEntity, Long)} と同じ判定で、中身を見られない者・他人の個人フォルダへの応答を
     * {@code concealCode} にする（CMP-261222-1959）。Entity を引数に取るため同一パッケージ内からのみ使う（D-1 API 境界）。
     *
     * @param folder      対象フォルダ（公開リンク管理ではファイルの属するフォルダ）
     * @param userId      操作者（未認証は {@code null}）
     * @param concealCode 中身を見られない者への応答。フォルダ ID 起点は {@code FOLDER_NOT_FOUND}、ファイル ID 起点は
     *                    {@code FILE_NOT_FOUND}、リンク ID 起点は {@code LINK_NOT_FOUND}（それぞれ不在 ID への応答と同一）
     */
    void authorizeDelete(SharedFolderEntity folder, Long userId, FileSharingErrorCode concealCode) {
        switch (folder.getScopeType()) {
            case PERSONAL -> {
                if (folder.getUserId() == null || !folder.getUserId().equals(userId)) {
                    throw new BusinessException(concealCode);
                }
            }
            case TEAM, ORGANIZATION -> {
                Long scopeId = writeScopeId(folder);
                String scopeType = folder.getScopeType().name();
                if (scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, scopeId, scopeType)) {
                    return;
                }
                // 中身を見られる在籍者の権限不足は同一スコープ内の拒否として 403、見られない者は不在と同一の 404
                // （docs/security/01_authorization_baseline.md §3.3.2。CMP-261222-1959）
                if (scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)) {
                    throw new BusinessException(CommonErrorCode.COMMON_002);
                }
                throw new BusinessException(concealCode);
            }
            case TOURNAMENT, TOURNAMENT_DIVISION ->
                    folderScopeAccessGuard.checkFolderPostByFolderId(folder.getId(), userId);
        }
    }

    /**
     * フォルダの<b>管理</b>（更新・単体の論理削除）の認可（CMP-261224-2206）。判定は {@link #authorizeDelete} と同一で、
     * 中身を見られない者は不在フォルダと同一の {@code FOLDER_NOT_FOUND}（CMP-261222-1959）。
     *
     * <p>{@code SharedFolderService} のフォルダ管理（{@code PATCH} / {@code DELETE /teams/{teamId}/folders/{folderId}}）の
     * TEAM / ORGANIZATION 分岐が同じ判定の写しを持たないよう、ここへ委ねる（呼び出し箇所の意図を明示する別名）。
     * Entity を引数に取るため同一パッケージ内からのみ使う（D-1 API 境界）。</p>
     */
    void authorizeFolderManage(SharedFolderEntity folder, Long userId) {
        authorizeDelete(folder, userId, FileSharingErrorCode.FOLDER_NOT_FOUND);
    }

    /**
     * 共有ファイルの書き込み（アップロード URL 発行・作成・版の追加・名前変更・移動・削除）の認可（CMP-261222-1336）。
     *
     * <p>判定はフォルダ実体のスコープで行う（リクエストが申告したスコープは使わない）。</p>
     * <ul>
     *   <li>TEAM / ORGANIZATION: ADMIN・DEPUTY_ADMIN は許可（docs/security/01_authorization_baseline.md §3.3.2 の判定順どおり、
     *       user_roles のみの管理者を越境と誤判定しないよう在籍判定より先に見る。ただし非公開チームの元管理者〔在籍を失いロールだけ
     *       残った者〕は管理者扱いしない。F00 §20.2 規則 9・CMP-261224-2206）。それ以外は、そのスコープの中身を見られるか
     *       （{@link ScopeContentAccessGate#canAccessScopeContentWithoutExemption}。書き込みなので SYSTEM_ADMIN の免除なし）を確かめ、
     *       見られない者（非所属者・他チーム／他組織の利用者・チームロールの無い SYSTEM_ADMIN・在籍の無いゲスト・
     *       非公開チームのサポーター）は {@code concealCode}（不在 ID と同一の 404。閲覧の {@link #authorizeFileView} の秘匿と同じ）。
     *       見られる者は MANAGE_FILES を持つ MEMBER だけ許可し、それ以外（MANAGE_FILES の無い MEMBER・サポーター）は
     *       既存の {@link FileSharingErrorCode#INSUFFICIENT_PERMISSION}。</li>
     *   <li>PERSONAL: 所有者本人だけ。他人は {@code concealCode}（他人の個人フォルダ・ファイルは存在を漏らさない）。</li>
     *   <li>TOURNAMENT / TOURNAMENT_DIVISION: 呼び出し側が {@link FolderScopeAccessGuard} の投稿認可を通しているため何もしない。</li>
     * </ul>
     *
     * <p>以前は {@code SharedFileService} と {@code SharedFileVersionService} に同じ判定の写しがあり、実効ロールが MEMBER のときだけ
     * MANAGE_FILES を確かめ、ロールが無い・SUPPORTER・GUEST を素通しさせ、PERSONAL は無条件に通していた
     * （CMP-261217-0206 の試練 AC-28a/b で発見）。判定は本メソッドの 1 か所に置く。{@code @Transactional} を持たない本クラスに
     * 置くのは、取引の入口（作成・削除などの public メソッド）の到達範囲を変えずに判定を一本化するため（番人 D-3T）。
     * Entity を引数に取るため同一パッケージ内からのみ使う（D-1 API 境界）。</p>
     *
     * @param folder      書き込み先（ファイル起点の操作ではファイルの属するフォルダ）
     * @param userId      操作者
     * @param concealCode 中身を見られない者への応答。フォルダ ID 起点は {@code FOLDER_NOT_FOUND}、ファイル ID 起点は
     *                    {@code FILE_NOT_FOUND}（それぞれ不在 ID への応答と同一）
     */
    void authorizeFileWrite(SharedFolderEntity folder, Long userId, FileSharingErrorCode concealCode) {
        if (isTournamentScope(folder)) {
            return;
        }
        if (canWriteFiles(folder, userId)) {
            return;
        }
        if (folder.getScopeType() == FileScopeType.PERSONAL || userId == null
                || !scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, writeScopeId(folder),
                        folder.getScopeType().name())) {
            throw new BusinessException(concealCode);
        }
        throw new BusinessException(FileSharingErrorCode.INSUFFICIENT_PERMISSION);
    }

    /**
     * <b>既存ファイル起点</b>の書き込み（更新・移動・版の追加・削除）の認可（CMP-261226-1810）。
     *
     * <p>{@link #authorizeFileWrite} の判定（中身を見られない者は {@code FILE_NOT_FOUND}、権限の無い在籍者は
     * {@code INSUFFICIENT_PERMISSION}）に加え、MANAGE_FILES で通る MEMBER には実効最低可視ロール
     * （{@link #effectiveMinRole}。ファイル優先・フォルダ継承）も求め、満たさなければ 403 {@code COMMON_002}。
     * これが無いと、自分に見えないファイルの最低可視ロールを引き下げて読める。ADMIN・DEPUTY_ADMIN は最低可視ロールに
     * よらず従来どおり通す（DEPUTY_ADMIN は {@code ADMINS_AND_ABOVE} の段に届かないため、段の判定より先に見る）。
     * PERSONAL・大会系は {@link #authorizeFileWrite} と同じ。</p>
     *
     * <p>フォルダ起点の作成・アップロードと、移動先フォルダの判定には {@link #authorizeFileWrite} を使う。
     * Entity を引数に取るため同一パッケージ内からのみ使う（D-1 API 境界）。</p>
     *
     * @param folder ファイルの属するフォルダ
     * @param file   書き込む対象のファイル
     * @param userId 操作者
     */
    void authorizeExistingFileWrite(SharedFolderEntity folder, SharedFileEntity file, Long userId) {
        authorizeFileWrite(folder, userId, FileSharingErrorCode.FILE_NOT_FOUND);
        FileVisibilityRole minRole = effectiveMinRole(file, folder);
        if (minRole == null || folder.getScopeType() == FileScopeType.PERSONAL || isTournamentScope(folder)
                || scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, writeScopeId(folder),
                        folder.getScopeType().name())) {
            return;
        }
        applyMinVisibleRole(folder, minRole, userId);
    }

    /**
     * 共有ファイルを書ける人（管理者）か（CMP-261222-1602。{@link #authorizeFileWrite} の判定本体）。
     *
     * <ul>
     *   <li>TEAM / ORGANIZATION: ADMIN・DEPUTY_ADMIN（非公開チームでは在籍が要る。
     *       {@link ScopeContentAccessGate#isScopeAdminOrAboveWithoutExemption}。CMP-261224-2206）、または中身を見られる
     *       （SYSTEM_ADMIN の免除なし）MANAGE_FILES を持つ MEMBER。</li>
     *   <li>PERSONAL: 所有者本人。</li>
     *   <li>TOURNAMENT / TOURNAMENT_DIVISION: 偽（大会は {@link FolderScopeAccessGuard} の投稿認可で判定する）。</li>
     * </ul>
     *
     * <p>付帯機能（他人のタグ・コメントの削除、ファイル権限の管理）の「管理者」も同じ範囲とする（マスター裁定 Q3）。
     * Entity を引数に取るため同一パッケージ内からのみ使う（D-1 API 境界）。</p>
     */
    boolean canWriteFiles(SharedFolderEntity folder, Long userId) {
        if (userId == null) {
            return false;
        }
        return switch (folder.getScopeType()) {
            case PERSONAL -> userId.equals(folder.getUserId());
            case TEAM, ORGANIZATION -> {
                Long scopeId = writeScopeId(folder);
                String scopeType = folder.getScopeType().name();
                // docs/security/01_authorization_baseline.md §3.3.2 の判定順どおり、user_roles のみの管理者を越境と誤判定しないよう
                // 在籍判定より先に管理者を見る。非公開チームの元管理者（在籍を失いロールだけ残った者）は管理者扱いせず、
                // 後段の判定で部外者と同じ秘匿 404 になる（F00 §20.2 規則 9・CMP-261224-2206）。
                // 区分 (b)（免除なし）を使う: HTTP の書き込みでは区分 (a) の isScopeAdminOrAbove も免除が効かず結果は同じだが、
                // 付帯機能の管理者判定（SharedFileAuxAuthorizer）など GET からも呼ばれ得る判定本体で免除の有無を要求の種類に
                // 委ねず、フォルダ管理・リンク管理（authorizeDelete）と判定を揃えるため（マスター裁定 Q3 の推奨）
                if (scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, scopeId, scopeType)) {
                    yield true;
                }
                yield scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)
                        && "MEMBER".equals(accessControlService.resolveEffectiveRoleName(userId, scopeId, scopeType))
                        && accessControlService.hasPermission(userId, scopeId, scopeType, "MANAGE_FILES");
            }
            case TOURNAMENT, TOURNAMENT_DIVISION -> false;
        };
    }

    /**
     * ファイル単位の閲覧認可を、見られない者への応答を指定して当てる（CMP-261222-1602。付帯機能の前段）。
     *
     * <p>{@link #authorizeFileView} と同じ判定（基本認可 ＋ B: 実効最低可視ロール）で、見られない者（非所属者・他チーム／他組織の
     * 利用者・チームロールの無い SYSTEM_ADMIN・他人の個人フォルダ）への応答だけを {@code concealCode} にする
     * （権限 ID 起点の操作では、権限の不在と同一の {@code PERMISSION_NOT_FOUND} にするため）。最低可視ロール未満の所属者は
     * 従来どおり 403 {@code COMMON_002}。大会系は呼ばない（呼び出し側が {@link FolderScopeAccessGuard} で判定する）。</p>
     */
    void authorizeFileViewConcealed(SharedFolderEntity folder, SharedFileEntity file, Long userId,
                                    FileSharingErrorCode concealCode) {
        concealUnlessBaseView(folder, userId, concealCode);
        applyMinVisibleRole(folder, effectiveMinRole(file, folder), userId);
    }

    /**
     * フォルダ単位の閲覧認可を、見られない者への応答を指定して当てる（CMP-261222-1602。フォルダのファイル権限の前段）。
     *
     * <p>{@link #authorizeView} は非所属者に 403 を返すが、ファイル権限の対象フォルダは不在と同一の 404 で秘匿する。
     * 最低可視ロール未満の所属者は 403 {@code COMMON_002}。大会系は呼ばない。</p>
     */
    void authorizeFolderViewConcealed(SharedFolderEntity folder, Long userId, FileSharingErrorCode concealCode) {
        concealUnlessBaseView(folder, userId, concealCode);
        applyMinVisibleRole(folder, folder.getMinVisibleRole(), userId);
    }

    private void concealUnlessBaseView(SharedFolderEntity folder, Long userId, FileSharingErrorCode concealCode) {
        switch (folder.getScopeType()) {
            case PERSONAL -> {
                if (folder.getUserId() == null || !folder.getUserId().equals(userId)) {
                    throw new BusinessException(concealCode);
                }
            }
            case TEAM, ORGANIZATION -> {
                Long scopeId = writeScopeId(folder);
                String scopeType = folder.getScopeType().name();
                // docs/security/01_authorization_baseline.md §3.3.2 の判定順どおり、管理者（ADMIN・DEPUTY_ADMIN）を在籍判定より先に見る。
                // 在籍行を持たず user_roles だけに管理ロールがある管理者を、越境と誤判定して秘匿しないため（CMP-261222-1602 検分 P1）。
                // 非公開チームの元管理者（在籍を失いロールだけ残った者）は管理者扱いしない（F00 §20.2 規則 9。CMP-261223-1725 Q2）。
                // 付帯機能は読み書きともこの前段を通るため、元管理者は書き込み系の付帯操作もここで部外者と同じ秘匿になる。
                // 最低可視ロールの検査は呼び出し側が続けて当てる。
                if (isScopeAdminWithinContentCap(userId, scopeId, scopeType)) {
                    return;
                }
                if (!scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType)) {
                    throw new BusinessException(concealCode);
                }
            }
            case TOURNAMENT, TOURNAMENT_DIVISION -> throw new IllegalStateException(
                    "大会系のフォルダは FolderScopeAccessGuard で判定する: folderId=" + folder.getId());
        }
    }

    /** 大会系（連絡スペース認可へ委譲する）スコープか。 */
    static boolean isTournamentScope(SharedFolderEntity folder) {
        return folder.getScopeType() == FileScopeType.TOURNAMENT
                || folder.getScopeType() == FileScopeType.TOURNAMENT_DIVISION;
    }

    /** TEAM / ORGANIZATION のスコープ ID。 */
    private static Long writeScopeId(SharedFolderEntity folder) {
        return folder.getScopeType() == FileScopeType.TEAM ? folder.getTeamId() : folder.getOrganizationId();
    }

    /**
     * ファイル ID 経路の基本認可。大会系は {@link FolderScopeAccessGuard#checkFolderViewByFileId} に寄せ、
     * 閲覧権なしがファイル不在と同一の {@code FILE_SHARING_002} になるようにする
     * （フォルダ ID 経路の {@code FILE_SHARING_001} を返すとファイル ID の存在オラクルになる）。
     * 大会系以外は {@link #authorizeBaseView} と同じ。
     */
    private void authorizeBaseViewForFile(SharedFolderEntity folder, SharedFileEntity file, Long userId) {
        switch (folder.getScopeType()) {
            case TOURNAMENT, TOURNAMENT_DIVISION ->
                    folderScopeAccessGuard.checkFolderViewByFileId(file.getId(), userId);
            // 越境（所属なし）・親チーム上限を越える在籍者は、ファイル不在と完全同一の FILE_SHARING_002（404）にする
            // （403 COMMON_002 や FOLDER_NOT_FOUND を返すとファイル ID の存在オラクルになる。認可基盤規約 §3.3.2）。
            // 所属はあるが最低可視ロールが足りない場合は後段の applyMinVisibleRole が従来どおり 403 を返す。
            case PERSONAL -> {
                if (folder.getUserId() == null || !folder.getUserId().equals(userId)) {
                    throw new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND);
                }
            }
            case TEAM -> concealUnlessScopeContentAccess(userId, folder.getTeamId(), "TEAM");
            case ORGANIZATION -> concealUnlessScopeContentAccess(userId, folder.getOrganizationId(), "ORGANIZATION");
        }
    }

    private void concealUnlessScopeContentAccess(Long userId, Long scopeId, String scopeType) {
        // 管理者（user_roles だけの管理者を含む）を在籍判定より先に見る（§3.3.2。CMP-261223-1725）
        if (isScopeAdminWithinContentCap(userId, scopeId, scopeType)) {
            return;
        }
        if (!scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType)) {
            throw new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND);
        }
    }

    /**
     * 閲覧の基本認可で、在籍判定より先に許可する管理者か（CMP-261223-1725。親チーム上限つき）。
     *
     * <p>docs/security/01_authorization_baseline.md §3.3.2 の判定順どおり、ADMIN・DEPUTY_ADMIN を在籍判定より先に見て、
     * 在籍行を持たず user_roles だけに管理ロールがある管理者を越境と誤判定しない。判定は
     * {@link ScopeContentAccessGate#isScopeAdminOrAbove}（親チーム上限つき）で、非公開チームでは在籍を失って
     * ロールだけ残った元管理者を管理者扱いしない（F00 §20.2 規則 9）。スコープ付きの user_roles だけを見るので、
     * チームロールの無い SYSTEM_ADMIN を素通しさせない。閲覧者本人の読み取りなので区分 (a)（在籍確認を通過した SYSTEM_ADMIN の
     * 免除つき。書き込みの要求では免除しない）。書き込み・管理操作（{@link #canWriteFiles}・{@link #authorizeDelete}）は
     * 区分 (b) の {@link ScopeContentAccessGate#isScopeAdminOrAboveWithoutExemption} を使う（CMP-261224-2206）。</p>
     */
    private boolean isScopeAdminWithinContentCap(Long userId, Long scopeId, String scopeType) {
        return userId != null && scopeContentAccessGate.isScopeAdminOrAbove(userId, scopeId, scopeType);
    }

    /**
     * 大会／ディビジョンスコープのファイルに対する<b>投稿権限（公開リンク管理など）</b>の認可を、
     * ファイル ID 経路（{@link FolderScopeAccessGuard#checkFolderPostByFileId}）で当てる。
     *
     * <p>フォルダ ID 経路を使うと、ファイル ID 起点の操作が {@code FILE_SHARING_001} を返し得るため、
     * ファイル ID 起点の入口（公開リンク管理）はこちらを用いる（CMP-261116-0726）。
     * シグネチャは ID のみ（ArchUnit D-1 API 境界: Entity を公開しない）。</p>
     */
    public void authorizeTournamentFilePost(Long fileId, Long userId) {
        folderScopeAccessGuard.checkFolderPostByFileId(fileId, userId);
    }

    /**
     * スコープ別の<b>基本認可</b>（個人所有 / メンバーシップ / 大会連絡スペース認可）を当てる。
     * B: 最低可視ロールは含まない。
     *
     * <p>フォルダ ID 起点の読み取り（フォルダ詳細・子フォルダ一覧・フォルダ内ファイル一覧）の前段。中身を見られない者
     * （他人の個人フォルダ・非所属者・他チーム／他組織の利用者・チームロールの無い SYSTEM_ADMIN・親チーム上限を越える在籍者・
     * 非公開チームの元管理者）は不在フォルダと同一の 404 {@code FOLDER_NOT_FOUND}（CMP-261222-1959。判定は
     * {@link #authorizeFolderViewConcealed} の前段と同一で、変わるのは拒否の例外の種類だけ）。大会系は {@link FolderScopeAccessGuard}。</p>
     */
    public void authorizeBaseView(SharedFolderEntity folder, Long userId) {
        switch (folder.getScopeType()) {
            // 管理者（user_roles だけの管理者を含む。非公開チームの元管理者は除く）は在籍判定より先に許可する（CMP-261223-1725）。
            // 親チーム上限（CMP-261124-0159）を越える者・越境者は不在と同一の 404（CMP-261222-1959）。
            case PERSONAL, TEAM, ORGANIZATION -> concealUnlessBaseView(folder, userId, FileSharingErrorCode.FOLDER_NOT_FOUND);
            case TOURNAMENT, TOURNAMENT_DIVISION ->
                    folderScopeAccessGuard.checkFolderViewByFolderId(folder.getId(), userId);
        }
    }

    /**
     * B: 最低可視ロール判定を当てる。{@code role} が {@code null} なら判定スキップ（所属者全員可視）。
     *
     * <p>運営アカウントも貫通しない（Z-C1。ロールの無い閲覧者として扱い COMMON_002）。PERSONAL は所有者のみ（基本認可で担保済み）ゆえ最低可視ロールを無視する。
     * TEAM / ORGANIZATION は当該スコープ、大会系は主催組織の ORGANIZATION ロールで判定する。</p>
     */
    public void applyMinVisibleRole(SharedFolderEntity folder, FileVisibilityRole role, Long userId) {
        if (!satisfiesMinVisibleRole(folder, role, userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * {@link #applyMinVisibleRole} の真偽版（判定を一か所に保つ）。Entity を引数に取るため同一パッケージ内
     * （{@link SharedFileScopedAccess}）からのみ使う（D-1 API 境界）。
     */
    boolean satisfiesMinVisibleRole(SharedFolderEntity folder, FileVisibilityRole role, Long userId) {
        if (role == null) {
            return true;
        }
        RoleScope scope = resolveRoleScope(folder);
        if (scope == null) {
            return true;
        }
        return accessControlService.hasRoleOrAbove(
                userId, scope.scopeId(), scope.scopeType(), role.toRequiredRoleName());
    }

    /**
     * TEAM / ORGANIZATION フォルダの<b>基本認可</b>の真偽版（{@link #authorizeBaseView} の TEAM・ORGANIZATION 分岐と同一判定:
     * 親チーム上限つきのスコープ在籍）。それ以外のスコープ種別は呼び出し側の誤りとして例外にする。
     * Entity を引数に取るため同一パッケージ内（{@link SharedFileScopedAccess}）からのみ使う（D-1 API 境界）。
     */
    boolean canViewTeamOrOrganizationBase(SharedFolderEntity folder, Long userId) {
        return switch (folder.getScopeType()) {
            case TEAM -> isScopeAdminWithinContentCap(userId, folder.getTeamId(), "TEAM")
                    || scopeContentAccessGate.canAccessScopeContent(userId, folder.getTeamId(), "TEAM");
            case ORGANIZATION -> isScopeAdminWithinContentCap(userId, folder.getOrganizationId(), "ORGANIZATION")
                    || scopeContentAccessGate.canAccessScopeContent(userId, folder.getOrganizationId(), "ORGANIZATION");
            default -> throw new IllegalArgumentException("TEAM / ORGANIZATION 以外のフォルダ: " + folder.getScopeType());
        };
    }

    /**
     * B: 一覧経路向けに、ユーザーが満たすファイル最低可視ロールのレベル集合を解決する。
     *
     * <p>返り値をリポジトリのクエリ段階の絞り込みに用いることで、フォルダより厳しいファイル個別の
     * 最低可視ロールを持つファイルのメタ情報（ファイル名等）が下位ロールの一覧へ載らないようにする。</p>
     *
     * <ul>
     *   <li>{@code null} … 全許可（フィルタ不要）。PERSONAL スコープ。</li>
     *   <li>空集合 … 非 NULL レベルを 1 つも満たさない。{@code min_visible_role IS NULL} のみ可視。</li>
     *   <li>非空集合 … 満たすレベル群。{@code IS NULL} ＋ この集合で絞る。</li>
     * </ul>
     */
    public Set<FileVisibilityRole> resolveVisibleFileLevels(SharedFolderEntity folder, Long userId) {
        RoleScope scope = resolveRoleScope(folder);
        if (scope == null) {
            return null;
        }
        Set<FileVisibilityRole> allowed = EnumSet.noneOf(FileVisibilityRole.class);
        for (FileVisibilityRole level : FileVisibilityRole.values()) {
            if (accessControlService.hasRoleOrAbove(
                    userId, scope.scopeId(), scope.scopeType(), level.toRequiredRoleName())) {
                allowed.add(level);
            }
        }
        return allowed;
    }

    /**
     * 取得済みの親フォルダが、作成先スコープと同一のスコープに属することを保証する（接ぎ木の封鎖）。
     *
     * <p>スコープ種別が違う／同種でもスコープ ID が違う場合は {@code FOLDER_NOT_FOUND}（404）とし、
     * 他スコープの folderId の存在有無を漏らさない。PERSONAL は操作者本人の所有であることを要求する。</p>
     *
     * @param parent          取得済みの親フォルダ
     * @param type            作成先スコープ種別
     * @param expectedScopeId 作成先スコープ ID（TEAM は teamId / ORGANIZATION は organizationId /
     *                        PERSONAL は所有者の userId / 大会系は scopeRefId）
     */
    public void requireParentWithinScope(SharedFolderEntity parent, FileScopeType type, Long expectedScopeId) {
        if (parent.getScopeType() != type) {
            throw new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND);
        }
        Long actual = switch (type) {
            case TEAM -> parent.getTeamId();
            case ORGANIZATION -> parent.getOrganizationId();
            case PERSONAL -> parent.getUserId();
            case TOURNAMENT, TOURNAMENT_DIVISION -> parent.getScopeRefId();
        };
        if (!Objects.equals(expectedScopeId, actual)) {
            throw new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND);
        }
    }

    /**
     * 実効最低可視ロールを解決する（ファイル値優先 → フォルダ継承）。
     */
    public FileVisibilityRole effectiveMinRole(SharedFileEntity file, SharedFolderEntity folder) {
        return file.getMinVisibleRole() != null ? file.getMinVisibleRole() : folder.getMinVisibleRole();
    }

    /**
     * 最低可視ロール判定に使うスコープを解決する。
     * TEAM→(teamId,"TEAM") / ORGANIZATION・大会系→(organizationId,"ORGANIZATION") /
     * PERSONAL→{@code null}（所有者のみ・最低可視ロールは無視）。
     */
    private RoleScope resolveRoleScope(SharedFolderEntity folder) {
        return switch (folder.getScopeType()) {
            case TEAM -> new RoleScope(folder.getTeamId(), "TEAM");
            case ORGANIZATION, TOURNAMENT, TOURNAMENT_DIVISION ->
                    new RoleScope(folder.getOrganizationId(), "ORGANIZATION");
            case PERSONAL -> null;
        };
    }

    /** 最低可視ロール判定に使う (scopeId, scopeType) の組。PERSONAL では {@code null}。 */
    private record RoleScope(Long scopeId, String scopeType) {
    }
}
