<script setup lang="ts">
/**
 * F22.1 チームパネル。
 *
 * 設計書: docs/features/F22.1_swipe_scope_dashboard/03_security_ux.md §2.7
 * - タグ行（チーム）+ 検索フォーム（チーム）+ 厳選 8 ウィジェット。
 * - store.selectedTeamId のダッシュボードを getTeamDashboard で取得し表示。
 */
import type { TeamDashboardResponse } from '~/types/dashboard-scope'
import { computed, ref, watch } from 'vue'
import { useScopeDashboardStore } from '~/stores/useScopeDashboardStore'
import { useDashboardApi } from '~/composables/useDashboardApi'
import { applyDashboardNoticeChange, type DashboardNoticeChange } from '~/utils/announcementAdapter'

const store = useScopeDashboardStore()
const { getTeamDashboard } = useDashboardApi()

const data = ref<TeamDashboardResponse | null>(null)
const loading = ref(false)
const errorKey = ref<string | null>(null)
// 親refreshで子Widgetが再生成されても、不可視と確定したfeedを復活させない。
const hiddenAnnouncementIds = ref(new Set<number>())
const visibleAnnouncements = computed(() => data.value?.teamNotices?.filter(item => !hiddenAnnouncementIds.value.has(Number(item.id))) ?? [])

function onAnnouncementChanged(change: DashboardNoticeChange) {
  if (data.value?.teamNotices) data.value.teamNotices = applyDashboardNoticeChange(data.value.teamNotices, change)
}

const selectedTeamId = computed(() => store.selectedTeamId)
const announcementScopeId = computed(() => store.tabPages.TEAM?.items.find(item => item.slug === selectedTeamId.value)?.scopeId)

/**
 * 選択中 ID が「まだ slug へ移行されていない内部 BIGINT」かどうかを判定する。
 *
 * <p>slug 移行（PR #1413〜）以降、ダッシュボード API の pathVariable は slug（例 `fc-u-18`）。
 * ただし localStorage 復元直後など、store.loadTabs が走る前は selectedTeamId に旧来の
 * 内部 BIGINT（scopeId）が残っていることがある。BIGINT を pathVariable に渡すと 400 になるため、
 * loadTabs が slug へ張り替えるまでスピナーで待機する必要がある。</p>
 *
 * <p>判定方式: ロード済みタグ一覧の scopeId（内部 BIGINT）に一致する値は「移行前」とみなす。
 * 純数値 slug（チーム名が "12345" 等）でも scopeId と値が異なるため誤判定しない。
 * UUID 正規表現に依存しないため、人間可読 slug（fc-u-18 等）が永久スピナーになる不具合を根治する。</p>
 */
function isUnmigratedScopeId(id: string): boolean {
  const items = store.tabPages.TEAM?.items
  if (!items) {
    // タグ未ロード（loadTabs 前）。BIGINT 文字列なら移行待ち、slug なら即ロード。
    return /^\d+$/.test(id)
  }
  // 正規の公開slugが別チームの内部IDと同値でも、公開slugの一致を優先する。
  if (items.some(item => item.slug === id)) return false
  return items.some(item => item.scopeId === id && item.slug !== id)
}

/**
 * 管理者レンズ（トグル / 管理者グリッド）を描画してよい「実 slug 確定」状態か（検分🟠）。
 *
 * <p>修正前は `v-if="selectedTeamId"`（非 null）だけで判定していたため、slug 未解決スコープ
 * （slug=null / 移行前 BIGINT）でも selectedTeamId に入った内部 BIGINT が
 * `DashboardScopeLensToggle` / `DashboardAdminWidgetGrid` の `:slug` prop に混入していた。
 * BIGINT を slug として渡すと getAdminActionRequired(404) / useRoleAccess(誤 ID) を招き、
 * さらに slug 解決後に adminLens の scopeKey が変わってレンズ状態が引き継がれない。</p>
 *
 * <p>そこで「実 slug が確定しているとき（= 移行前 BIGINT でない）」のみ管理者レンズを描画する。
 * 未確定の間はメンバー向け表示に留める（実害は slug 未確定スコープに限るが、命名と実体の不整合を断つ）。</p>
 */
const hasResolvedSlug = computed(() =>
  selectedTeamId.value !== null && !isUnmigratedScopeId(selectedTeamId.value),
)

/**
 * 直近に load() を発火した teamId（slug）。同一 slug の二重 fetch を防ぐガード。
 * tabPages.TEAM の張り替えで watcher が再評価されても、既にロード済みなら再 fetch しない。
 */
const lastLoadedId = ref<string | null>(null)

const loadedScopeId = ref<string | null>(null)
const auth = useAuthStore()
const featureVisibility = useScopeFeatureVisibility(
  "team", selectedTeamId,
  () => loadedScopeId.value === selectedTeamId.value ? data.value?.viewerRole : null,
  () => !store.isAdminLensOn("TEAM", selectedTeamId.value ?? ""),
)

let loadSequence = 0

async function load(teamId: string) {
  loadedScopeId.value = null
  data.value = null
  const request = ++loadSequence
  lastLoadedId.value = teamId
  loading.value = true
  errorKey.value = null
  try {
    const res = await getTeamDashboard(teamId)
    if (request !== loadSequence) return
    data.value = res.data
    loadedScopeId.value = teamId
  } catch (e) {
    if (request !== loadSequence) return
    // 握り潰さない。i18n キーを保持して UI に表示する。
    console.error('[DashboardTeamPanel] getTeamDashboard failed', e)
    errorKey.value = 'swipeWidgets.actionRequired.loadError'
    data.value = null
  } finally {
    if (request === loadSequence) loading.value = false
  }
}

/**
 * 選択スコープ解決のメインロジック（不変条件）:
 *   - id===null            → data=null, loading=false（空状態）
 *   - 移行前 BIGINT（slug 未確定）→ loading=true（スピナー。load は呼ばない）
 *   - slug 確定           → load(id) を必ず 1 回呼ぶ（lastLoadedId で二重 fetch を防ぐ）
 *
 * selectedTeamId だけでなく store.tabPages.TEAM も監視するのが要点。
 * 旧実装は selectedTeamId のみ監視していたため、loadTabs が tabPages を埋めても
 * 値が変わらない（slug がそのまま BIGINT 文字列だった等）と watcher が再発火せず、
 * load() が永久に呼ばれず空白に落ちるレースがあった。tabPages の変化も監視することで、
 * slug が確定（isUnmigratedScopeId が false へ転じる）した時点で確実に load() が走る。
 */
function resolveSelectedTeam() {
  const id = selectedTeamId.value
  if (id === null) {
    ++loadSequence
    data.value = null
    loading.value = false
    lastLoadedId.value = null
    return
  }
  if (isUnmigratedScopeId(id)) {
    ++loadSequence
    // 内部 BIGINT（移行前）: loadTabs が slug に張り替えるまでスピナーを表示し、
    // 空白状態（loading=false/data=null/errorKey=null かつ非 null id）を防ぐ。
    loading.value = true
    return
  }
  // slug（fc-u-18 等）が確定。既に同一 slug をロード済みなら二重 fetch しない。
  if (lastLoadedId.value === id) return
  // 404 時は errorKey で顕在化させ握り潰さない。
  load(id)
}

watch(
  [selectedTeamId, () => store.tabPages.TEAM],
  () => resolveSelectedTeam(),
  { immediate: true, flush: 'sync' },
)
watch(() => auth.user?.id, () => {
  lastLoadedId.value = null
  resolveSelectedTeam()
}, { flush: 'sync' })
</script>

<template>
  <div class="flex flex-col gap-4">
    <ScopeSearchForm scope-type="TEAM" />

    <!-- タグ行右端に管理者レンズトグル（ADMIN/DEPUTY のみ描画・§1.2/§1.3）。 -->
    <div class="flex items-center justify-between gap-2">
      <ScopeTabBar scope-type="TEAM" class="min-w-0 flex-1" />
      <!-- 実 slug 確定時のみ描画（slug=null / 移行前 BIGINT を slug prop に混入させない・検分🟠）。 -->
      <DashboardScopeLensToggle
        v-if="hasResolvedSlug && selectedTeamId"
        scope-type="TEAM"
        :slug="selectedTeamId"
      />
    </div>

    <PageLoading v-if="loading" />

    <Message v-else-if="errorKey" severity="error" :closable="false">
      {{ $t(errorKey) }}
    </Message>

    <DashboardEmptyState
      v-else-if="selectedTeamId === null"
      icon="pi pi-users"
      :message="$t('scopeDashboard.tagBar.empty')"
    />

    <template v-else-if="data">
      <ShiftListShortcut v-if="hasResolvedSlug && loadedScopeId === selectedTeamId && ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'].includes(data.viewerRole ?? '')" :slug="selectedTeamId" :role="data.viewerRole" :visible="featureVisibility.ready.value && featureVisibility.isVisible('shifts')" />
      <DashboardAnnouncements
        v-if="featureVisibility.ready.value && featureVisibility.isVisible('announcements') && data.teamNotices != null && announcementScopeId && selectedTeamId"
        :key="selectedTeamId"
        scope-type="TEAM"
        :scope-id="announcementScopeId"
        :scope-slug="selectedTeamId"
        :items="visibleAnnouncements"
        @refresh="load(selectedTeamId)"
        @unavailable="hiddenAnnouncementIds.add($event)"
        @changed="onAnnouncementChanged"
      />
      <DashboardAdminWidgetGrid
        v-if="hasResolvedSlug && selectedTeamId && announcementScopeId && store.isAdminLensOn('TEAM', selectedTeamId)"
        scope-type="TEAM"
        :slug="selectedTeamId"
        :scope-id="Number(announcementScopeId)"
      />
      <DashboardErrorState v-else-if="featureVisibility.error.value" :error="featureVisibility.error.value" @retry="featureVisibility.refresh(true)" />
      <PageLoading v-else-if="!featureVisibility.ready.value" />
      <DashboardSwipeWidgetGrid v-else :is-feature-visible="featureVisibility.isVisible" scope-type="TEAM" :scope-id="selectedTeamId" :numeric-scope-id="announcementScopeId" :data="data" />
    </template>

    <!--
      最終フォールバック（解決待ち）。
      いずれの分岐にも当たらない状態（selectedTeamId 非 null / loading=false /
      errorKey=null / data=null＝slug 確定直前のレース等）でも完全空白に落ちないよう、
      解決待ちとして PageLoading を出す。新規 i18n キーは追加しない。
    -->
    <PageLoading v-else />
  </div>
</template>
