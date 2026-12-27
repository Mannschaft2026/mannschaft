<script setup lang="ts">
import type { AnnouncementFeedItem, AnnouncementScopeType } from '~/types/announcement'
import { computed, onMounted, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { useConfirm } from 'primevue/useconfirm'
import { captureRemoveFocus, runKeepingPinFocus } from '~/utils/announcementFocus'
import { useApi } from '~/composables/useApi'
import { useErrorHandler } from '~/composables/useErrorHandler'
import { useAnnouncementFeed } from '~/composables/useAnnouncementFeed'
import { useAnnouncementPreview } from '~/composables/useAnnouncementPreview'
import { useRoleAccess } from '~/composables/useRoleAccess'
import { useAuthStore } from '~/stores/useAuthStore'
import type { DashboardNoticeChange } from '~/utils/announcementAdapter'
import { canManageAnnouncements, canUnflagAnnouncement } from '~/utils/announcementPermissions'
import {
  NO_PAYWALL_SCOPE_LINK,
  paywallScopeLinkFor,
  useAnnouncementPaywallGate,
  type AnnouncementGateTarget,
  type PaywallScopeLink,
} from '~/composables/useAnnouncementPaywallGate'

const props = defineProps<{
  scopeType: AnnouncementScopeType
  scopeId: string
  /** 表示件数（デフォルト 5） */
  limit?: number
  initialItems?: AnnouncementFeedItem[]
  scopeSlug?: string
}>()
// initialItems は親のデータなので、ここで成功した操作は親にも返す（返さないと親の再計算で操作前に戻る）。
const emit = defineEmits<{ refresh: []; unavailable: [id: number]; changed: [change: DashboardNoticeChange] }>()

const { t } = useI18n()
const router = useRouter()
const confirmDialog = useConfirm()
const api = useApi()
const { handleApiError } = useErrorHandler()

const {
  feed,
  meta,
  loading,
  error,
  fetchFeed,
  togglePin,
  deleteAnnouncement,
  markAsReadBeforeOpen,
  markAllAsRead,
  markOrganizationItemsRead,
  setReadLocally,
  removeFromFeedLocally,
  setFeedItemsLocally,
} = useAnnouncementFeed(props.scopeType, props.scopeId)
const preview = useAnnouncementPreview({
  onRead: item => {
    setReadLocally(item.id)
    emit('changed', { id: item.id, isRead: true })
  },
  onUnavailable: item => {
    removeFromFeedLocally(item.id)
    emit('unavailable', item.id)
  },
})

const { isScopeAdmin, roleName, can, loadPermissions } = useRoleAccess(
  props.scopeType === 'TEAM' ? 'team' : 'organization',
  props.scopeSlug ?? props.scopeId,
)
const authStore = useAuthStore()

/** ピン留めと他人の項目の解除は管理できる者のみ。権限の読込前・読込失敗時は false。 */
const canManage = computed(() => canManageAnnouncements({
  isScopeAdmin: isScopeAdmin.value,
  roleName: roleName.value,
  hasManageContent: can('MANAGE_CONTENT'),
}))

/** 操作対象のスコープ（このウィジェットのチーム/組織）の項目か */
function isInScope(item: AnnouncementFeedItem): boolean {
  return item.scopeType === props.scopeType && String(item.scopeId) === props.scopeId
}

/** 解除(×)は、このウィジェットのスコープの項目で、管理できる者か登録者本人。 */
function canRemove(item: AnnouncementFeedItem): boolean {
  return isInScope(item) && canUnflagAnnouncement(item, canManage.value, authStore.user?.id)
}

/**
 * CMP-261205-0005: ロック表示の案内リンク。このウィジェットのスコープのお知らせで slug が分かるときだけ、
 * そのチーム/組織のページを案内する（他スコープ・slug 不明は案内文のみ）。
 */
function resolvePaywallScopeLink(item: Pick<AnnouncementGateTarget, 'scopeType' | 'scopeId'>): PaywallScopeLink {
  const numericId = Number(props.scopeId)
  return paywallScopeLinkFor(item, {
    scopeType: props.scopeType,
    numericId: Number.isSafeInteger(numericId) && numericId > 0 ? numericId : null,
    slug: props.scopeSlug,
  })
}

/** 一覧の LOCKED 項目（本文プレビュー対象外）のロック表示。gate-check の失敗は遷移させない（fail-closed）。 */
const paywallGate = useAnnouncementPaywallGate({
  resolveScopeLink: resolvePaywallScopeLink,
  onUnavailable: item => {
    removeFromFeedLocally(item.id)
    emit('unavailable', item.id)
  },
  // チームのダッシュボードに出る組織の告知は、宛先チームの役割（委任資格）だけで出ていることがあり、gate-check は
  // その資格を見ないので 404 でも実在しうる。一覧から外さない（ロック中で開けないことだけを知らせる）。
  keepOnNotFound: item => props.scopeType === 'TEAM' && item.scopeType === 'ORGANIZATION',
})
const paywallModalVisible = computed({
  get: () => paywallGate.visible.value,
  set: (value: boolean) => { if (!value) paywallGate.close() },
})
/** 本文プレビューの LOCKED に添える案内リンク。 */
const previewScopeLink = computed<PaywallScopeLink>(() => {
  const target = preview.item.value
  if (preview.state.value !== 'LOCKED' || !target || !preview.paywall.value) return NO_PAYWALL_SCOPE_LINK
  return resolvePaywallScopeLink(target)
})

const displayLimit = computed(() => props.limit ?? 5)

/** 全件ページへの遷移パス */
const allAnnouncementsPath = computed(() => {
  if (props.scopeType === 'TEAM' && props.scopeSlug) return `/teams/${props.scopeSlug}/announcements`
  return null
})

/**
 * ピン留め枠の件数。全件ページがあれば 3 件（残りは全件ページで操作する）。
 * 無い場合（組織）は解除の手段がここだけなので、ピン留め上限の 5 件まで出す。
 */
const pinnedLimit = computed(() => allAnnouncementsPath.value ? 3 : 5)

/** ピン留めアイテムを先頭 + 残りを最大 displayLimit 件表示 */
const pinnedItems = computed(() => feed.value.filter(item => item.isPinned).slice(0, pinnedLimit.value))
const normalItems = computed(() =>
  feed.value.filter(item => !item.isPinned).slice(0, displayLimit.value),
)
const displayItems = computed(() => [...pinnedItems.value, ...normalItems.value])

const unreadCount = computed(() => props.initialItems !== undefined
  ? feed.value.filter(item => !item.isRead).length
  : meta.value?.unreadCount ?? 0)

watch(() => props.initialItems, value => {
  if (value !== undefined) setFeedItemsLocally(value.map(item => ({ ...item })))
}, { immediate: true })

function refresh(): void {
  if (props.initialItems !== undefined) emit('refresh')
  else void fetchFeed({ limit: displayLimit.value + 3 })
}

onMounted(() => {
  // 自動読込は認証ユーザー・スコープの変化時だけなので、初期表示で権限を取得する（項目数に依らず1回）
  void loadPermissions()
  if (props.initialItems === undefined) refresh()
})

/**
 * アイテムクリック（CMP-261205-0005 で順序を固定。チームのお知らせページと同じ）:
 * ① 本文プレビュー対象ならプレビュー ② LOCKED なら gate-check してロックのモーダル
 * ③ sourceUrl が無ければ何もしない ④ 既読にしてから元コンテンツへ遷移
 */
async function onItemClick(item: (typeof feed.value)[number], trigger: HTMLElement) {
  if (item.contentPreviewAvailable) {
    await preview.open(item, trigger)
    return
  }
  if (item.accessState === 'LOCKED') {
    const outcome = await paywallGate.check(item)
    if (outcome !== 'ACCESSIBLE') return
  }
  if (!item.sourceUrl) return
  // #2495: 期限切れ・削除で既読 API が ANNOUNCE_001 を返した場合は遷移せず、
  // 一覧から取り除いてトーストで知らせる（判定は composable 側に一元化）。
  const canOpen = await markAsReadBeforeOpen(item)
  if (!canOpen) {
    if (!feed.value.some(entry => entry.id === item.id)) emit('unavailable', item.id)
    return
  }
  // 既読化できた場合だけ親へ返す（通信失敗でも遷移はするが、そのときは未読のまま）
  if (feed.value.some(entry => entry.id === item.id && entry.isRead)) emit('changed', { id: item.id, isRead: true })
  router.push(item.sourceUrl)
}

async function onTogglePin(id: number) {
  try {
    await runKeepingPinFocus(id, async () => {
      await togglePin(id)
      const item = feed.value.find(entry => entry.id === id)
      if (item) emit('changed', { id, isPinned: item.isPinned })
    })
  } catch (error) { handleApiError(error) }
}

/** 解除は他の閲覧者の一覧からも消える操作なので、確認が承認された場合だけ実行する。 */
function onDelete(id: number) {
  const runKeepingRemoveFocus = captureRemoveFocus(id)
  confirmDialog.require({
    message: t('announcement.remove_from_announcements'),
    header: t('dialog.confirm_title'),
    icon: 'pi pi-exclamation-triangle',
    acceptClass: 'p-button-danger',
    accept: async () => {
      try {
        await runKeepingRemoveFocus(async () => {
          await deleteAnnouncement(id)
          // 親から見ても「もう一覧に出さない項目」。閲覧不能と同じ経路で除外する
          emit('unavailable', id)
        })
      } catch (error) { handleApiError(error) }
    },
  })
}

async function onMarkAllRead() {
  try {
    if (props.initialItems === undefined) await markAllAsRead()
    else {
      // チーム項目は従来どおり team read-all。組織項目は取得済み一覧の未読だけを組織ごとに read-batch へ送る
      // （組織の read-all は表示していない告知まで既読にしてしまうため呼ばない）。
      const teamScopes = new Set(feed.value.filter(item => item.scopeType === 'TEAM').map(item => item.scopeId))
      const unreadByOrganization = new Map<string, number[]>()
      for (const item of feed.value) {
        if (item.scopeType !== 'ORGANIZATION' || item.isRead) continue
        const key = String(item.scopeId)
        unreadByOrganization.set(key, [...(unreadByOrganization.get(key) ?? []), item.id])
      }
      await Promise.all([
        ...[...teamScopes].map(teamId => api(`/api/v1/teams/${teamId}/announcements/read-all`, { method: 'POST' })),
        ...[...unreadByOrganization].map(([organizationId, ids]) => markOrganizationItemsRead(organizationId, ids)),
      ])
      emit('refresh')
    }
  } catch (error) { handleApiError(error) }
}
</script>

<template>
  <!-- 高さ上限（既定 15rem）はインライン style のためスマホ幅だけ !important で外す。
       スマホ幅は見出しが2段になり、上限のままだと一覧が1件ぶんに潰れる -->
  <DashboardWidgetCard data-announcement-list class="max-sm:!max-h-none">
    <!-- ヘッダー -->
    <template #header>
      <!-- 狭い幅（スマホ等）では見出し群とボタン群が2段に折り返す。各ラベルは語の途中で折らない -->
      <div data-announcement-header-row class="flex flex-wrap items-center justify-between gap-x-2 gap-y-1">
        <div data-announcement-title-group class="flex flex-wrap items-center gap-2">
          <h3 tabindex="-1" data-announcement-heading class="whitespace-nowrap font-semibold text-surface-700 dark:text-surface-200">
            {{ t('announcement.widget_title') }}
          </h3>
          <span
            v-if="unreadCount > 0"
            data-announcement-unread-badge
            class="whitespace-nowrap rounded-full bg-primary px-2 py-0.5 text-xs font-bold text-white"
          >
            {{ t('announcement.unread_count', { count: unreadCount }) }}
          </span>
        </div>
        <div data-announcement-actions class="flex flex-wrap items-center gap-1">
          <Button
            v-if="unreadCount > 0"
            :label="t('announcement.mark_all_read')"
            size="small"
            text
            class="min-h-11 whitespace-nowrap text-xs sm:min-h-0"
            @click="onMarkAllRead"
          />
          <Button
            icon="pi pi-refresh"
            text
            rounded
            size="small"
            class="text-surface-400"
            :title="t('button.loading')"
            @click="refresh"
          />
          <NuxtLink v-if="allAnnouncementsPath" :to="allAnnouncementsPath" class="whitespace-nowrap max-sm:hidden">
            <Button
              :label="t('announcement.all_announcements')"
              icon="pi pi-arrow-right"
              icon-pos="right"
              size="small"
              text
              class="min-h-11 whitespace-nowrap text-xs sm:min-h-0"
            />
          </NuxtLink>
        </div>
      </div>
    </template>

    <!-- ローディング -->
    <PageLoading v-if="loading" />

    <!-- エラー -->
    <DashboardErrorState v-else-if="error" :message="error" @retry="refresh" />

    <!-- 空状態 -->
    <DashboardEmptyState
      v-else-if="displayItems.length === 0"
      icon="pi pi-bell"
      :message="t('announcement.empty')"
    />

    <!-- お知らせ一覧 -->
    <div v-else role="list" class="divide-y divide-surface-100 dark:divide-surface-700">
      <AnnouncementItem
        v-for="item in displayItems"
        :key="item.id"
        :item="item"
        :show-pin-control="canManage && isInScope(item)"
        :can-remove="canRemove(item)"
        @click="onItemClick"
        @pin="onTogglePin"
        @delete="onDelete"
      />
    </div>

    <!-- スマホ幅では「すべてのお知らせ」を一覧の後ろへ移し、見出しを2段に抑える -->
    <div v-if="allAnnouncementsPath" data-announcement-footer-link class="mt-2 flex justify-end sm:hidden">
      <NuxtLink :to="allAnnouncementsPath" class="whitespace-nowrap">
        <Button
          :label="t('announcement.all_announcements')"
          icon="pi pi-arrow-right"
          icon-pos="right"
          size="small"
          text
          class="min-h-11 whitespace-nowrap text-xs"
        />
      </NuxtLink>
    </div>
  </DashboardWidgetCard>
  <!-- CMP-261205-0005: 本文プレビュー対象外の LOCKED 項目のロック表示 -->
  <Dialog
    v-model:visible="paywallModalVisible"
    :header="t('payment.paywall.locked')"
    :modal="true"
    :closable="true"
    :draggable="false"
    class="w-full max-w-md"
    data-testid="announcement-widget-paywall"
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
</template>
