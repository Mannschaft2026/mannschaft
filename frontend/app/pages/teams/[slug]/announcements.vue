<script setup lang="ts">
/**
 * F02.6 チームお知らせ一覧ページ。
 *
 * チームのお知らせを全件表示する。カーソルページング対応。
 * お知らせを管理できる者（ADMIN、または MANAGE_CONTENT を持つ DEPUTY_ADMIN）: ピン留め・解除を全項目に表示。
 * それ以外は、登録者本人の項目の解除(×)のみ表示（CMP-261224-0722）。
 *
 * F08.9 P4b: アイテムクリック時にペイウォール判定を行い、
 * ロックされている場合は PaywallLock UI を表示する（モーダル）。
 * CMP-261205-0005: 振り分けは ①本文プレビュー対象ならプレビュー（LOCKED はプレビューのモーダルにロック表示）
 * → ②LOCKED なら gate-check してロックのモーダル → ③sourceUrl が無ければ何もしない → ④既読にしてから遷移。
 * gate-check の失敗は遷移させない（fail-closed）。
 *
 * CMP-261206-1822: 一覧 API が 404（不在・準備中・アーカイブ・公開範囲外のチーム。不在 slug と同じ COMMON_005）を
 * 返したら「表示できません」を出す。再試行しても変わらないので、再試行つきのエラー表示・空状態・全件既読は出さない。
 *
 * 権限: チームメンバー以上（middleware: auth で保護）
 */
import { canManageAnnouncements, canUnflagAnnouncement } from '~/utils/announcementPermissions'
import { runKeepingPinFocus } from '~/utils/announcementFocus'
import type { SpotlightItem } from '~/composables/useSpotlightApi'
import {
  NO_PAYWALL_SCOPE_LINK,
  paywallScopeLinkFor,
  useAnnouncementPaywallGate,
  type AnnouncementGateTarget,
  type PaywallScopeLink,
} from '~/composables/useAnnouncementPaywallGate'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { handleApiError } = useErrorHandler()

const { isScopeAdmin, roleName, can, loadPermissions } = useRoleAccess('team', teamSlug)
const authStore = useAuthStore()

/** ピン留めと他人の項目の解除は管理できる者のみ。権限の読込前・読込失敗時は false。 */
const canManage = computed(() => canManageAnnouncements({
  isScopeAdmin: isScopeAdmin.value,
  roleName: roleName.value,
  hasManageContent: can('MANAGE_CONTENT'),
}))

/** 解除(×)は管理できる者、または登録者本人。 */
function canRemove(item: { mine?: boolean; author: { id: number } | null }): boolean {
  return canUnflagAnnouncement(item, canManage.value, authStore.user?.id)
}

const {
  feed,
  meta,
  loading,
  error,
  unavailable,
  fetchFeed,
  togglePin,
  deleteAnnouncement,
  markAsReadBeforeOpen,
  markAllAsRead,
  setReadLocally,
  removeFromFeedLocally,
} = useAnnouncementFeed('TEAM', teamSlug)
const preview = useAnnouncementPreview({
  onRead: item => setReadLocally(item.id),
  onUnavailable: item => removeFromFeedLocally(item.id),
})

const confirmDialog = useConfirm()

// ── F09.19.4 IN_FEED 掲載面（お知らせフィード内に 1 ページ 1 枠） ──────────────
// 非 pinned 3 件目の直後に 1 枠だけ差し込む。ANNOUNCEMENT 広告カード（isAdvertisement）の
// 直前直後は避け、該当時は次のアイテム後ろへ繰り下げる（設計 §8.3）。
const spotlightApi = useSpotlightApi()
// 広告枠は範囲外（先行リリース A4-5 T2）。閉鎖・未取得・取得失敗では描かず、取得もしない（fail-closed）。
const scopeOpen = useExtendedScopeOpen()
const spotlightItems = ref<SpotlightItem[]>([])
/** 掲載面の取得中フラグ（ロード中は差込位置に固定スケルトンを確保して CLS を防ぐ）。 */
const spotlightLoading = ref(true)
/** 差し込む IN_FEED 枠のアイテム（存在時のみ描画）。 */
const spotlightInfeedItem = computed(() => spotlightItems.value[0])

async function loadSpotlight() {
  if (!scopeOpen.value) {
    spotlightItems.value = []
    spotlightLoading.value = false
    return
  }
  spotlightLoading.value = true
  try {
    // scopeId には数値のチーム ID が必要。フィード項目の scopeId が数値のチーム ID（BE の Long）。
    const numericTeamId = feed.value[0]?.scopeId
    if (numericTeamId == null) {
      spotlightItems.value = []
      return
    }
    const n = Number(numericTeamId)
    if (!Number.isFinite(n)) {
      spotlightItems.value = []
      return
    }
    spotlightItems.value = await spotlightApi.fetchContent('IN_FEED', 1, {
      scopeType: 'TEAM',
      scopeId: n,
    })
  } finally {
    spotlightLoading.value = false
  }
}

/**
 * IN_FEED 枠を差し込むフラット配列インデックス（この位置のアイテムの「直前」に描画）。
 * 差し込まない場合は -1。
 *
 * <p>差込位置はフィード（非 pinned 3 件目 + 広告カード隣接回避）だけで一意に定まり、
 * 掲載面の取得結果には依存しない。これにより取得中も差込位置にスケルトンを予約でき、
 * item 解決後に差し替える（設計 §8.3 の CLS 防止）。</p>
 */
const spotlightInsertIndex = computed<number>(() => {
  const items = feed.value
  const pinnedCount = items.filter((i) => i.isPinned).length
  const nonPinnedCount = items.length - pinnedCount
  // 非 pinned が 3 件未満なら差し込まない
  if (nonPinnedCount < 3) return -1
  // 非 pinned 3 件目（0-based フラットインデックス）の直後を初期候補にする
  let pos = pinnedCount + 2 + 1
  // ANNOUNCEMENT 広告カードの直前直後を避けて繰り下げる
  while (pos <= items.length) {
    const before = items[pos - 1]
    const after = pos < items.length ? items[pos] : null
    const beforeIsAd = before?.isAdvertisement === true
    const afterIsAd = after?.isAdvertisement === true
    if (!beforeIsAd && !afterIsAd) return pos
    pos += 1
  }
  return -1
})

/** CLS 防止用の固定枠スタイル（既定 96px・応答に高さがあれば優先）。 */
const spotlightInfeedStyle = computed(() => {
  const item = spotlightItems.value[0]
  const h = item?.house?.height ?? item?.affiliate?.height
  return { minHeight: `${h && h > 0 ? h : 96}px` }
})

// ── ペイウォールモーダル状態 ──────────────────────────────────
/**
 * CMP-261203-1523: 購入できない閲覧者への案内に添えるリンク。ロック対象が当該チームのスコープのお知らせ
 * （scopeType=TEAM かつ scopeId がこのチームの数値 ID）なら このチームのページ、それ以外は null（案内文のみ）。
 */
const teamApi = useTeamApi()
/** このチームの数値 ID（ロック表示時に初めて解決し、以後は使い回す）。 */
let currentTeamNumericId: number | null = null

async function resolvePaywallScopeLink(item: Pick<AnnouncementGateTarget, 'scopeType' | 'scopeId'>): Promise<PaywallScopeLink> {
  if (item.scopeType !== 'TEAM') return NO_PAYWALL_SCOPE_LINK
  if (currentTeamNumericId == null) {
    currentTeamNumericId = (await teamApi.getTeam(teamSlug)).data.numericId ?? null
  }
  return paywallScopeLinkFor(item, { scopeType: 'TEAM', numericId: currentTeamNumericId, slug: teamSlug })
}

/** 一覧の LOCKED 項目（本文プレビュー対象外）のロック表示。gate-check の失敗は遷移させない（fail-closed）。 */
const paywallGate = useAnnouncementPaywallGate({
  resolveScopeLink: resolvePaywallScopeLink,
  onUnavailable: item => removeFromFeedLocally(item.id),
})
const paywallModalVisible = computed({
  get: () => paywallGate.visible.value,
  set: (value: boolean) => { if (!value) paywallGate.close() },
})

/** 本文プレビューの LOCKED に添える案内リンク（解決の失敗はロック表示を保ったまま通知する）。 */
const previewScopeLink = ref<PaywallScopeLink>(NO_PAYWALL_SCOPE_LINK)
watch(() => [preview.state.value, preview.item.value] as const, async ([state, target]) => {
  previewScopeLink.value = NO_PAYWALL_SCOPE_LINK
  if (state !== 'LOCKED' || !target || !preview.paywall.value) return
  try {
    const resolved = await resolvePaywallScopeLink(target)
    if (preview.state.value === 'LOCKED' && preview.item.value === target) previewScopeLink.value = resolved
  }
  catch (reason) {
    handleApiError(reason)
  }
})

// 閉鎖状態が後から開放と確定したとき（未取得→開）に、フィード取得済みなら広告枠を取りに行く
watch(scopeOpen, (open) => {
  if (open && feed.value.length > 0) void loadSpotlight()
})

async function loadPage(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    await loadPermissions()
    await fetchFeed({ limit: 20 })
    void loadSpotlight()
  }
  catch (reason) {
    error.value = t('announcement.preview.load_failed')
    handleApiError(reason)
  }
  finally {
    loading.value = false
  }
}
onGateOk(loadPage)

/** 次のページを読み込む */
async function loadMore() {
  if (!meta.value?.hasNext || !meta.value?.nextCursor) return
  await fetchFeed({
    cursor: meta.value.nextCursor,
    limit: 20,
  })
}

/**
 * 項目のクリック（CMP-261205-0005 で順序を固定）:
 * ① 本文プレビュー対象（ブログ型・掲示板型）ならプレビューを開く（LOCKED もプレビューのモーダルでロック表示）
 * ② LOCKED なら gate-check してロックのモーダルを出す（タイムライン型など sourceUrl の無い項目もここで止まる）
 * ③ sourceUrl が無ければ何もしない
 * ④ それ以外は既読にしてから元ページへ遷移する
 */
async function onItemClick(item: (typeof feed.value)[number], trigger: HTMLElement) {
  if (item.contentPreviewAvailable) {
    await preview.open(item, trigger)
    return
  }
  if (item.accessState === 'LOCKED') {
    // F08.9 P4b: お知らせコンテンツ（ANNOUNCEMENT）のペイウォール判定。失敗は遷移させない（fail-closed）。
    const outcome = await paywallGate.check(item)
    if (outcome !== 'ACCESSIBLE') return
  }
  if (!item.sourceUrl) return

  // アクセス可能: 既読マーク → 遷移
  // #2495: 一覧を開いたまま放置した間に元コンテンツが期限切れ・削除になっていると
  // 既読 API が ANNOUNCE_001 を返す。従来はここで例外が抜けて navigateTo に到達せず
  // 「クリックしても何も起きない」状態だった。判定は composable 側に一元化してある。
  const canOpen = await markAsReadBeforeOpen(item)
  if (!canOpen) return
  navigateTo(item.sourceUrl)
}

/** 全件既読 */
async function onMarkAllRead() {
  await markAllAsRead()
}

/** ピン留め切り替え */
async function onTogglePin(id: number) {
  await runKeepingPinFocus(id, () => togglePin(id))
}

/** 削除確認ダイアログ表示 */
function onDeleteConfirm(id: number) {
  confirmDialog.require({
    message: t('announcement.remove_from_announcements'),
    header: t('dialog.confirm_title'),
    icon: 'pi pi-exclamation-triangle',
    acceptClass: 'p-button-danger',
    accept: async () => {
      await deleteAnnouncement(id)
    },
  })
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div data-announcement-list class="mx-auto max-w-3xl p-4">
        <span tabindex="-1" data-announcement-heading class="sr-only">{{ t('announcement.widget_title') }}</span>
        <!-- ヘッダー -->
        <div class="mb-4 flex items-center gap-3">
          <PageHeader :title="t('announcement.widget_title')">
            <template #subtitle>
              <span class="text-sm text-surface-400">{{ t('announcement.all_announcements') }}</span>
            </template>
          </PageHeader>
        </div>

        <!-- アクションバー -->
        <div class="mb-4 flex items-center justify-between">
          <span v-if="meta && !unavailable" class="text-sm text-surface-500">
            {{ t('announcement.unread_count', { count: meta.unreadCount }) }}
          </span>
          <Button
            v-if="meta && meta.unreadCount > 0 && !unavailable"
            :label="t('announcement.mark_all_read')"
            icon="pi pi-check-circle"
            size="small"
            outlined
            @click="onMarkAllRead"
          />
        </div>

        <!-- ローディング -->
        <PageLoading v-if="loading && feed.length === 0" />

        <!-- 見えないチーム（404。CMP-261206-1822）: 再試行しても変わらないので再試行は出さない -->
        <div
          v-else-if="unavailable"
          class="rounded-xl border border-surface-200 p-6 text-center text-sm text-surface-500 dark:border-surface-700"
          role="status"
          data-testid="announcement-feed-unavailable"
        >
          <i class="pi pi-eye-slash mb-2 text-2xl" aria-hidden="true" />
          <p>{{ t('announcement.feed.unavailable') }}</p>
        </div>

        <!-- エラー -->
        <DashboardErrorState v-else-if="error" :message="error" @retry="loadPage" />

        <!-- 空状態 -->
        <DashboardEmptyState
          v-else-if="feed.length === 0"
          icon="pi pi-bell"
          :message="t('announcement.empty')"
        />

        <!-- 一覧 -->
        <div v-else>
          <SectionCard>
            <div role="list" class="divide-y divide-surface-100 dark:divide-surface-700">
              <template v-for="(item, idx) in feed" :key="item.id">
                <AnnouncementItem
                  :item="item"
                  :show-pin-control="canManage"
                  :can-remove="canRemove(item)"
                  @click="onItemClick"
                  @pin="onTogglePin"
                  @delete="onDeleteConfirm"
                />
                <!-- IN_FEED 掲載面（非 pinned 3 件目直後・1 ページ 1 枠） -->
                <!-- CLS 防止: 取得中は 96px 固定スケルトンで枠を確保し、解決後に slot へ差し替える。 -->
                <!-- 取得完了かつ候補なし（item 無し）のときのみ枠を畳む。 -->
                <div
                  v-if="scopeOpen && idx === spotlightInsertIndex - 1 && (spotlightLoading || spotlightInfeedItem)"
                  class="spotlight-infeed py-2"
                  data-testid="spotlight-infeed"
                  :style="spotlightInfeedStyle"
                >
                  <div
                    v-if="spotlightLoading"
                    class="spotlight-infeed-skeleton w-full animate-pulse rounded-xl bg-surface-100 dark:bg-surface-700"
                    style="min-height: 96px"
                    data-testid="spotlight-infeed-skeleton"
                  />
                  <SpotlightSlot
                    v-else-if="spotlightInfeedItem"
                    :item="spotlightInfeedItem"
                    placement="IN_FEED"
                  />
                </div>
              </template>
            </div>
          </SectionCard>

          <!-- もっと見るボタン -->
          <div v-if="meta?.hasNext" class="mt-4 flex justify-center">
            <Button
              :label="t('button.next')"
              icon="pi pi-chevron-down"
              outlined
              :loading="loading"
              @click="loadMore"
            />
          </div>
        </div>

        <!-- F08.9 P4b: ペイウォールモーダル -->
        <Dialog
          v-model:visible="paywallModalVisible"
          :header="$t('payment.paywall.locked')"
          :modal="true"
          :closable="true"
          :draggable="false"
          class="w-full max-w-md"
        >
          <PaywallLock
            :loading="paywallGate.loading.value"
            :gate-result="paywallGate.result.value"
            :scope-link="paywallGate.scopeLink.value.link"
            :scope-kind="paywallGate.scopeLink.value.kind"
          />
        </Dialog>
        <AnnouncementDetailModal
          :state="preview.state.value"
          :preview="preview.preview.value"
          :paywall="preview.paywall.value"
          :scope-link="previewScopeLink.link"
          :scope-kind="previewScopeLink.kind"
          :item-title="preview.item.value?.title ?? ''"
          :error="preview.error.value"
          :trigger="preview.trigger.value"
          @close="preview.close"
          @retry="preview.retry"
          @displayed="preview.markDisplayed"
        />
      </div>
    </template>
  </div>
</template>
