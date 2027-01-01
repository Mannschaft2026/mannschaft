<script setup lang="ts">
import type { AnnouncementFeedItem } from '~/types/announcement'

const props = defineProps<{
  item: AnnouncementFeedItem
  /** ピン留め操作を表示するか（ADMIN のみ） */
  showPinControl?: boolean
  /** 解除(×)操作を表示するか（ADMIN または著者本人）。showPinControl が true の場合も表示する */
  canRemove?: boolean
}>()

const emit = defineEmits<{
  click: [item: AnnouncementFeedItem, trigger: HTMLElement]
  pin: [id: number]
  delete: [id: number]
}>()

const { t } = useI18n()
const router = useRouter()
const { isRouteAvailable } = useRouteAvailability()
// 広告のメニュー（通報・広告設定）と通報モーダルは範囲外（先行リリース A4-5 T2 / Q4）。
// 配信済みの広告お知らせの本文と「広告」ラベルは閉鎖中も出し、メニューとモーダルだけ隠す（閉鎖・未取得・取得失敗も同じ）。
const scopeOpen = useExtendedScopeOpen()
const { formatDate, fromNow } = useDatetime()

/** ソース種別アイコン（PrimeIcons）のマップ */
const sourceTypeIconMap: Record<string, string> = {
  BLOG_POST: 'pi pi-book',
  BULLETIN_THREAD: 'pi pi-clipboard',
  TIMELINE_POST: 'pi pi-comments',
  CIRCULATION: 'pi pi-folder-open',
  SURVEY: 'pi pi-chart-bar',
}

/** 優先度バッジカラー */
const priorityColorMap: Record<string, string> = {
  URGENT: 'bg-red-100 text-red-700 dark:bg-red-900/30 dark:text-red-300',
  IMPORTANT: 'bg-orange-100 text-orange-700 dark:bg-orange-900/30 dark:text-orange-300',
  NORMAL: '',
}

const sourceIcon = computed(() => props.item.sourceType ? sourceTypeIconMap[props.item.sourceType] ?? 'pi pi-info-circle' : 'pi pi-lock')
const priorityClass = computed(() => priorityColorMap[props.item.priority] ?? '')
const showActions = computed(() => props.showPinControl === true || props.canRemove === true)
const itemTitle = computed(() => props.item.title?.trim() ?? '')
const pinLabel = computed(() => {
  const key = props.item.isPinned ? 'unpin' : 'pin'
  return itemTitle.value ? t(`announcement.${key}_titled`, { title: itemTitle.value }) : t(`announcement.${key}`)
})
const removeLabel = computed(() => itemTitle.value
  ? t('announcement.remove_titled', { title: itemTitle.value })
  : t('announcement.remove_from_announcements'))
const showPriorityBadge = computed(() => props.item.priority !== 'NORMAL')

/** メタ行（種別・作者・相対時刻）。空の要素は除き、区切りは残った要素の間にだけ入れる */
const metaParts = computed(() => [
  props.item.sourceType ? t(`announcement.source_type.${props.item.sourceType}`) : t('announcement.preview.locked'),
  props.item.author?.displayName?.trim() ?? '',
  relativeTime(props.item.createdAt),
].filter((part) => part !== ''))

/** F09.17: 広告フィードかどうか */
const isAd = computed(() => props.item.isAdvertisement === true)

/** F09.17: 広告アクション用メニュー */
const menuRef = ref()
const menuItems = computed(() => {
  if (!isAd.value) return []
  const items = [
    {
      label: t('advertising.actions.report'),
      icon: 'pi pi-flag',
      command: () => {
        reportModalVisible.value = true
      },
    },
  ]
  // 広告設定は範囲外（閉鎖中は閉鎖先）なので、遷移先が出せるときだけメニューに足す（A4-2）
  if (isRouteAvailable('/settings/ad-preferences')) {
    items.push({
      label: t('advertising.actions.stop_ads'),
      icon: 'pi pi-ban',
      command: () => {
        router.push('/settings/ad-preferences')
      },
    })
  }
  return items
})

function toggleMenu(event: MouseEvent) {
  menuRef.value?.toggle(event)
}

/** F09.17: 広告通報モーダル */
const reportModalVisible = ref(false)
const reportCampaignId = computed<string | null>(() => {
  if (!isAd.value || !props.item.messagingCampaignId) return null
  return props.item.messagingCampaignId
})

/** 相対時刻表示 */
function relativeTime(dateStr: string): string {
  return fromNow(dateStr) || formatDate(dateStr)
}

function handleClick(event: MouseEvent | KeyboardEvent) {
  if (event.target !== event.currentTarget && event instanceof KeyboardEvent) return
  emit('click', props.item, event.currentTarget as HTMLElement)
}
</script>

<template>
  <div
    role="listitem"
    class="group flex flex-wrap cursor-pointer items-start gap-3 sm:flex-nowrap rounded-lg p-3 transition-colors hover:bg-surface-50 dark:hover:bg-surface-800"
    :class="{ 'opacity-60': item.isRead }"
    tabindex="0"
    data-announcement-item
    :data-announcement-id="item.id"
    @click="handleClick"
    @keydown.enter.self.prevent="handleClick"
    @keydown.space.self.prevent="handleClick"
  >
    <!-- ピン留めインジケーター -->
    <div class="mt-0.5 flex-shrink-0">
      <template v-if="item.isPinned">
        <i class="pi pi-bookmark-fill text-sm text-primary" aria-hidden="true" />
        <span class="sr-only" data-testid="announcement-pinned-status">{{ t('announcement.pinned_status') }}</span>
      </template>
      <span v-else class="inline-block w-4" />
    </div>

    <!-- ソース種別アイコン -->
    <div class="mt-0.5 flex-shrink-0">
      <i :class="[sourceIcon, 'text-base text-surface-400']" />
    </div>

    <!-- メインコンテンツ -->
    <div class="min-w-0 flex-1">
      <!-- タイトル行 -->
      <div class="flex items-start justify-between gap-2">
        <div class="flex min-w-0 flex-1 items-start gap-2">
          <!-- F09.17: 広告ラベルバッジ（景品表示法対応） -->
          <AdLabelBadge v-if="isAd" size="sm" class="mt-0.5 flex-shrink-0" data-testid="ad-label-badge" />
          <p
            class="line-clamp-2 text-sm font-medium leading-snug"
            :class="item.isRead ? 'text-surface-500' : 'text-surface-900 dark:text-surface-0'"
          >
            {{ item.title }}
          </p>
        </div>
        <!-- 優先度バッジ -->
        <span
          v-if="showPriorityBadge"
          class="flex-shrink-0 rounded-full px-2 py-0.5 text-xs font-medium"
          :class="priorityClass"
        >
          {{ t(`announcement.priority.${item.priority}`) }}
        </span>
      </div>

      <!-- 抜粋 -->
      <p v-if="item.excerpt" class="mt-0.5 line-clamp-1 text-xs text-surface-400">
        {{ item.excerpt }}
      </p>

      <!-- 送信時の宛先（チームグループ宛ての告知のみ。F01.2.1 AC-H17） -->
      <BroadcastAudienceSummary v-if="item.targetAudience" class="mt-1" :audience="item.targetAudience" />

      <!-- メタ情報 -->
      <div data-testid="announcement-meta" class="mt-1 flex items-center gap-2 text-xs text-surface-400">
        <template v-for="(part, index) in metaParts" :key="index">
          <span>{{ index > 0 ? `• ${part}` : part }}</span>
        </template>
        <span v-if="item.expiresAt" class="text-orange-500">
          {{ t('announcement.expires_at') }}: {{ formatDate(item.expiresAt) }}
        </span>
      </div>
    </div>

    <!-- F09.17: 広告アクションメニュー -->
    <div v-if="isAd && scopeOpen" class="flex-shrink-0">
      <Button
        icon="pi pi-ellipsis-v"
        text
        rounded
        size="small"
        :aria-label="t('advertising.actions.report')"
        data-testid="ad-menu-trigger"
        @click.stop="toggleMenu"
      />
      <Menu ref="menuRef" :model="menuItems" :popup="true" />
    </div>

    <!-- 管理者・著者アクション（キーボードフォーカス時も表示する） -->
    <div
      v-if="showActions"
      data-testid="announcement-actions"
      class="order-last flex w-full flex-shrink-0 justify-end transition-opacity sm:order-none sm:w-auto [@media(hover:hover)]:opacity-0 group-hover:opacity-100 group-focus-within:opacity-100"
    >
      <Button
        v-if="showPinControl"
        data-testid="announcement-pin"
        :icon="item.isPinned ? 'pi pi-bookmark-fill' : 'pi pi-bookmark'"
        :title="pinLabel"
        :aria-label="pinLabel"
        :class="[item.isPinned ? 'text-primary' : 'text-surface-400', 'focus-visible:opacity-100']"
        text
        rounded
        size="small"
        @click.stop="emit('pin', item.id)"
        @keydown.stop
      />
      <Button
        data-testid="announcement-remove"
        icon="pi pi-times"
        :title="removeLabel"
        :aria-label="removeLabel"
        class="text-surface-400 hover:text-red-500 focus-visible:opacity-100"
        text
        rounded
        size="small"
        @click.stop="emit('delete', item.id)"
        @keydown.stop
      />
    </div>

    <!-- 未読インジケーター -->
    <div v-if="!item.isRead" class="mt-2 flex-shrink-0">
      <span class="inline-block h-2 w-2 rounded-full bg-primary" />
    </div>

    <!-- F09.17: 通報モーダル（広告フィードのみマウント） -->
    <AdReportModal
      v-if="isAd && scopeOpen && reportCampaignId"
      v-model:visible="reportModalVisible"
      :campaign-id="reportCampaignId"
      @click.stop
    />
  </div>
</template>
