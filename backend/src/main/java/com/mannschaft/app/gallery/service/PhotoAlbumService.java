package com.mannschaft.app.gallery.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.gallery.AlbumVisibility;
import com.mannschaft.app.gallery.GalleryErrorCode;
import com.mannschaft.app.gallery.GalleryMapper;
import com.mannschaft.app.gallery.dto.AlbumResponse;
import com.mannschaft.app.gallery.dto.CreateAlbumRequest;
import com.mannschaft.app.gallery.dto.UpdateAlbumRequest;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 写真アルバムサービス。アルバムのCRUD・検索を担当する。
 *
 * <p><b>F00 Phase E-5</b>: アルバム一覧取得（{@link #listAlbums}）と詳細取得（{@link #getAlbum}）に
 * {@link ContentVisibilityChecker} を統合し、旧来の可視性未適用状態を根治した。
 * {@link PhotoAlbumVisibilityResolver}（Phase D-β 実装済み）が
 * {@link AlbumVisibility} → {@link com.mannschaft.app.common.visibility.StandardVisibility} を
 * 変換し、呼び出し元ユーザーのメンバーシップに基づいてフィルタリングする。</p>
 *
 * <p><b>CMP-261230-0622</b>: アルバム・写真の ID を受ける操作は、{@link #findViewableAlbum} / {@link #lockViewableAlbum}
 * で公開範囲を判定する。見られないアルバムは存在しないものと同じ 404。在籍・権限・DL可否・投稿可否の判定はその後に行う。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PhotoAlbumService {

    private final PhotoAlbumRepository albumRepository;
    private final GalleryMapper galleryMapper;
    /** F00 Phase E-5: 可視性判定ファサード。 */
    private final ContentVisibilityChecker contentVisibilityChecker;
    /** 認可根治戦役 Wave3-B5: 書込CRUD（作成/更新/削除）の scope 認可用。 */
    private final AccessControlService accessControlService;
    /** CMP-028 Phase B: 可視レベル解決に用いる F00 メンバーシップ照会サービス。 */
    private final com.mannschaft.app.common.visibility.MembershipBatchQueryService membershipBatchQueryService;
    /** 表紙に指定された写真がこのアルバムのものかを確かめる。 */
    private final PhotoRepository photoRepository;

    /**
     * アルバム一覧をページング取得する。
     *
     * <p><b>CMP-028 Phase B: 可視性の SQL 述語化（歯抜け根治）</b>: 旧実装は 1 ページ分を
     * 無条件取得してから {@link ContentVisibilityChecker#filterAccessible} でメモリ上
     * フィルタしており、非公開アルバムが混ざると要求件数より少ない件数しか返らない
     * 「ページング歯抜け」があった（AC-6）。総件数も上界近似だった（AC-7）。</p>
     *
     * <p>本メソッドは {@code MembershipBatchQueryService#resolveVisibleLevels} が返す
     * 可視 {@code StandardVisibility} 集合を
     * {@link com.mannschaft.app.common.visibility.mapping.AlbumVisibilityMapper#toFunctional}
     * で {@link AlbumVisibility} 集合へ逆写像し、SQL の {@code WHERE visibility IN (...)}
     * へ渡す（{@link AlbumVisibility} は 3 値のみで行依存値を持たないため歯抜けが
     * 数学的にゼロになる）。{@link AlbumVisibility} には {@code PUBLIC} 相当が無いため、
     * 逆写像結果が空集合になり得る（非所属・未認証）。その場合は SQL を発行せず
     * 空ページを返す（{@code IN ()} は不正 SQL のため）。</p>
     */
    public Page<AlbumResponse> listAlbums(Long teamId, Long organizationId, String query,
                                             LocalDate from, LocalDate to, String visibility,
                                             Pageable pageable) {
        if ((teamId == null) == (organizationId == null)) {
            // スコープ未指定は入力不備（以前は ScopeKey の NPE で 500 になっていた。陣 A3-0 の巡回で発見）。
            // 両方指定も曖昧（暗黙に teamId を優先すると、組織の ID を渡した利用者にチームの一覧が返る）ため同じく拒否する。
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        String scopeType = teamId != null ? "TEAM" : "ORGANIZATION";
        Long scopeId = teamId != null ? teamId : organizationId;
        com.mannschaft.app.common.visibility.ScopeKey scope =
                new com.mannschaft.app.common.visibility.ScopeKey(scopeType, scopeId);
        com.mannschaft.app.common.visibility.UserScopeRoleSnapshot snapshot =
                membershipBatchQueryService.snapshotForUser(viewerUserId, Set.of(scope), Set.of(scope));
        Set<com.mannschaft.app.common.visibility.StandardVisibility> visibleLevels =
                membershipBatchQueryService.resolveVisibleLevels(scope, snapshot);
        Set<AlbumVisibility> visibleVisibilities =
                com.mannschaft.app.common.visibility.mapping.AlbumVisibilityMapper.toFunctional(visibleLevels);

        if (visibleVisibilities.isEmpty()) {
            // 非所属・未認証: AlbumVisibility には PUBLIC 相当が無いため何も見えない（fail-closed）。
            // SQL の IN () は不正になるため発行せず空ページを返す。
            return Page.empty(pageable);
        }

        Page<PhotoAlbumEntity> page;
        if (query != null && !query.isBlank()) {
            if (teamId != null) {
                page = albumRepository.findByTeamIdAndTitleContainingAndVisibilityInOrderByEventDateDescIdDesc(
                        teamId, query, visibleVisibilities, pageable);
            } else {
                page = albumRepository.findByOrganizationIdAndTitleContainingAndVisibilityInOrderByEventDateDescIdDesc(
                        organizationId, query, visibleVisibilities, pageable);
            }
        } else {
            if (teamId != null) {
                page = albumRepository.findByTeamIdAndVisibilityInOrderByEventDateDescIdDesc(
                        teamId, visibleVisibilities, pageable);
            } else {
                page = albumRepository.findByOrganizationIdAndVisibilityInOrderByEventDateDescIdDesc(
                        organizationId, visibleVisibilities, pageable);
            }
        }

        // 第二の門（保険）: SQL 述語と F00 の判定が食い違った場合を検知する。通常は 1 件も落ちない。
        List<PhotoAlbumEntity> all = page.getContent();
        if (all.isEmpty()) {
            return page.map(galleryMapper::toAlbumResponse);
        }
        Set<Long> accessibleIds = contentVisibilityChecker.filterAccessible(
                ReferenceType.PHOTO_ALBUM,
                all.stream().map(PhotoAlbumEntity::getId).collect(Collectors.toSet()),
                viewerUserId);
        if (accessibleIds.size() == all.size()) {
            return page.map(galleryMapper::toAlbumResponse);
        }
        List<Long> divergentIds = all.stream()
                .map(PhotoAlbumEntity::getId)
                .filter(id -> !accessibleIds.contains(id))
                .toList();
        log.warn("アルバム一覧: SQL 述語と F00 可視性判定が乖離しました（fail-closed で除外）。"
                        + "teamId={}, organizationId={}, viewerUserId={}, divergentIds={}",
                teamId, organizationId, viewerUserId, divergentIds);
        List<PhotoAlbumEntity> filtered = all.stream()
                .filter(e -> accessibleIds.contains(e.getId()))
                .collect(Collectors.toList());
        return new PageImpl<>(
                filtered.stream().map(galleryMapper::toAlbumResponse).collect(Collectors.toList()),
                pageable,
                Math.max(0L, page.getTotalElements() - divergentIds.size()));
    }

    /**
     * アルバム詳細を取得する。
     *
     * <p>閲覧不可・不在はどちらも {@link GalleryErrorCode#ALBUM_NOT_FOUND}。{@link #requireViewable} を直接呼ぶのは、
     * 認可の番人（{@code AuthzControllerGuardArchTest}）が Controller から 2 ホップ以内の判定だけを辿るため。</p>
     */
    public AlbumResponse getAlbum(Long albumId) {
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        PhotoAlbumEntity entity = requireViewable(
                albumRepository.findById(albumId), albumId, viewerUserId, GalleryErrorCode.ALBUM_NOT_FOUND);
        return galleryMapper.toAlbumResponse(entity);
    }

    /**
     * アルバムを作成する。
     *
     * <p><b>認可根治戦役 Wave3-B5</b>: 作成先 scope（teamId/organizationId）の ADMIN/DEPUTY_ADMIN
     * のみ作成可（{@link AccessControlService#checkAdminOrAbove}）。従来は非会員でも
     * 任意チーム/組織にアルバムを作成できる無防備状態だった。</p>
     */
    @Transactional
    public AlbumResponse createAlbum(Long userId, CreateAlbumRequest request) {
        accessControlService.checkAdminOrAbove(userId,
                resolveScopeId(request.getTeamId(), request.getOrganizationId()),
                resolveScopeType(request.getTeamId()));

        AlbumVisibility visibility = request.getVisibility() != null
                ? EnumInputParser.parse(AlbumVisibility.class, request.getVisibility(), "visibility") : AlbumVisibility.ALL_MEMBERS;
        Boolean allowMemberUpload = request.getAllowMemberUpload() != null
                ? request.getAllowMemberUpload() : false;
        Boolean allowDownload = request.getAllowDownload() != null
                ? request.getAllowDownload() : true;

        PhotoAlbumEntity entity = PhotoAlbumEntity.builder()
                .teamId(request.getTeamId())
                .organizationId(request.getOrganizationId())
                .title(request.getTitle())
                .description(request.getDescription())
                .eventDate(request.getEventDate())
                .visibility(visibility)
                .allowMemberUpload(allowMemberUpload)
                .allowDownload(allowDownload)
                .createdBy(userId)
                .build();

        PhotoAlbumEntity saved = albumRepository.save(entity);
        log.info("アルバム作成: albumId={}", saved.getId());
        return galleryMapper.toAlbumResponse(saved);
    }

    /**
     * アルバムを更新する。
     *
     * <p><b>認可根治戦役 Wave3-B5</b>: entity 由来 scope（teamId/organizationId）の
     * ADMIN/DEPUTY_ADMIN のみ更新可。id 指定エンドポイント（scope が path に無い）のため、
     * scope は必ず entity 側から解決する（digest 等の既存 ID-only ドメインと同じ手本）。</p>
     *
     * <p>表紙（{@code coverPhotoId}）はこのアルバムの写真だけを受け付ける。null は表紙を外す。</p>
     */
    @Transactional
    public AlbumResponse updateAlbum(Long albumId, Long userId, UpdateAlbumRequest request) {
        PhotoAlbumEntity entity = lockViewableAlbum(albumId, userId, GalleryErrorCode.ALBUM_NOT_FOUND);
        accessControlService.checkAdminOrAbove(userId,
                resolveScopeId(entity.getTeamId(), entity.getOrganizationId()),
                resolveScopeType(entity.getTeamId()));
        requireCoverOfAlbum(albumId, request.getCoverPhotoId());

        AlbumVisibility visibility = request.getVisibility() != null
                ? EnumInputParser.parse(AlbumVisibility.class, request.getVisibility(), "visibility") : entity.getVisibility();
        Boolean allowMemberUpload = request.getAllowMemberUpload() != null
                ? request.getAllowMemberUpload() : entity.getAllowMemberUpload();
        Boolean allowDownload = request.getAllowDownload() != null
                ? request.getAllowDownload() : entity.getAllowDownload();

        entity.update(request.getTitle(), request.getDescription(), request.getEventDate(),
                visibility, allowMemberUpload, allowDownload, request.getCoverPhotoId());

        PhotoAlbumEntity saved = albumRepository.save(entity);
        log.info("アルバム更新: albumId={}", albumId);
        return galleryMapper.toAlbumResponse(saved);
    }

    /**
     * アルバムを論理削除する。
     *
     * <p><b>認可根治戦役 Wave3-B5</b>: entity 由来 scope の ADMIN/DEPUTY_ADMIN のみ削除可。</p>
     */
    @Transactional
    public void deleteAlbum(Long albumId, Long userId) {
        PhotoAlbumEntity entity = lockViewableAlbum(albumId, userId, GalleryErrorCode.ALBUM_NOT_FOUND);
        accessControlService.checkAdminOrAbove(userId,
                resolveScopeId(entity.getTeamId(), entity.getOrganizationId()),
                resolveScopeType(entity.getTeamId()));
        entity.softDelete();
        albumRepository.save(entity);
        log.info("アルバム削除: albumId={}", albumId);
    }

    /**
     * 見られるアルバムを取得する。存在しない場合と閲覧者が見られない場合は、同じ {@code notFound} を投げる。
     *
     * <p>拒否の監査は {@link ContentVisibilityChecker#decide} が拒否の時点で記録する。非同期の別取引なので業務の取引に
     * 入らず、ロールバックでも消えない。{@code assertCanView} は取引の中から監査の Repository へ届くため使わない
     * （番人 D-3T）。</p>
     *
     * @param notFound アルバム ID の入口は GALLERY_001、写真 ID の入口は GALLERY_002
     */
    PhotoAlbumEntity findViewableAlbum(Long albumId, Long userId, GalleryErrorCode notFound) {
        return requireViewable(albumRepository.findById(albumId), albumId, userId, notFound);
    }

    /**
     * {@link #findViewableAlbum} の行ロック版。枚数を変える処理と、行全体を書き戻す処理が使う。
     * 公開範囲はロックの後に判定し、待っている間に確定した変更を反映する。
     */
    PhotoAlbumEntity lockViewableAlbum(Long albumId, Long userId, GalleryErrorCode notFound) {
        return requireViewable(albumRepository.findByIdForUpdate(albumId), albumId, userId, notFound);
    }

    private PhotoAlbumEntity requireViewable(Optional<PhotoAlbumEntity> album, Long albumId, Long userId,
                                             GalleryErrorCode notFound) {
        return album
                .filter(found -> contentVisibilityChecker
                        .decide(ReferenceType.PHOTO_ALBUM, albumId, userId).allowed())
                .orElseThrow(() -> new BusinessException(notFound));
    }

    /** 表紙の写真がこのアルバムのものでなければ、存在しない写真と同じ 404。null は対象外。 */
    private void requireCoverOfAlbum(Long albumId, Long coverPhotoId) {
        if (coverPhotoId == null) {
            return;
        }
        if (!photoRepository.findAlbumIdById(coverPhotoId).filter(albumId::equals).isPresent()) {
            throw new BusinessException(GalleryErrorCode.PHOTO_NOT_FOUND);
        }
    }

    /**
     * teamId/organizationId（片方のみ設定される想定）から scopeType 文字列を解決する
     * （認可根治戦役 Wave3-B5: {@code AccessControlService} 呼び出し共通ヘルパー）。
     */
    static String resolveScopeType(Long teamId) {
        return teamId != null ? "TEAM" : "ORGANIZATION";
    }

    /**
     * teamId/organizationId（片方のみ設定される想定）から scopeId を解決する。
     */
    static Long resolveScopeId(Long teamId, Long organizationId) {
        return teamId != null ? teamId : organizationId;
    }
}
