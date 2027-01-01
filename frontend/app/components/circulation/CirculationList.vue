<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type { CirculationDocumentListItem } from '~/types/circulation'

const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  scopeId: string
  canManage?: boolean
}>()

const emit = defineEmits<{
  select: [circulation: CirculationDocumentListItem]
  create: []
}>()

const { t, locale } = useI18n()
const { listScopedCirculations, activateCirculation, cancelScopedCirculation, deleteScopedCirculation } = useCirculationApi()
const confirm = useConfirm()
const { success } = useNotification()
const { handleApiError } = useErrorHandler()
const { markIfDenied } = useScopeNotFound()
const { relativeTime } = useRelativeTime()

const items = ref<CirculationDocumentListItem[]>([])
const loading = ref(false)
// 取得失敗フラグ。失敗時にスピナーを放置したり空状態（回覧がありません）で誤魔化さず、
// エラー面＋再試行を出して可視化する（症状を隠さない）。
const error = ref(false)
const statusFilter = ref<string | undefined>(undefined)
const activatingIds = ref(new Set<number>())
// 一覧を取得したスコープと現在の props が一致する間だけ配布開始を許す。
const loadedScope = ref<string | null>(null)
const currentScope = computed(() => `${props.scopeType}:${props.scopeId}`)
let active = true
onBeforeUnmount(() => { active = false })

const STATUSES = ['DRAFT', 'ACTIVE', 'COMPLETED', 'CANCELLED']
const statusOptions = computed(() => [
  { label: t('circulation.list.all'), value: undefined },
  ...STATUSES.map(value => ({ label: getStatusLabel(value), value })),
])

// 取得が重なることがあるので、最後に始めた取得だけが表示を更新する。
let latestLoad = 0

async function loadItems() {
  const load = ++latestLoad
  const scopeAtStart = currentScope.value
  loading.value = true
  error.value = false
  try {
    const res = await listScopedCirculations(
      props.scopeType === 'TEAM' ? 'team' : 'organization',
      props.scopeId,
      { status: statusFilter.value },
    )
    if (load !== latestLoad) return
    items.value = res.data
    loadedScope.value = scopeAtStart
  } catch (e) {
    if (load !== latestLoad) return
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ（CMP-261125-1108）
    if (markIfDenied(e)) return
    // 失敗はインラインのエラー面（＋再試行）で可視化する。トーストは重複通知になるため出さない。
    error.value = true
  } finally {
    if (load === latestLoad) loading.value = false
  }
}

/** 取消できる状態（BE 設計: DRAFT / ACTIVE → CANCELLED）。 */
function canCancel(item: CirculationDocumentListItem): boolean {
  return !!props.canManage && (item.status === 'DRAFT' || item.status === 'ACTIVE')
}

/** 削除できる状態（BE 設計: DRAFT / CANCELLED のみ）。 */
function canDelete(item: CirculationDocumentListItem): boolean {
  return !!props.canManage && (item.status === 'DRAFT' || item.status === 'CANCELLED')
}

const apiScope = computed(() => (props.scopeType === 'TEAM' ? 'team' : 'organization'))

/** 既存の管理操作と同じ権限で、下書きだけを配布開始できる。 */
function canActivate(item: CirculationDocumentListItem): boolean {
  return active && !!props.canManage && loadedScope.value === currentScope.value
    && item.status === 'DRAFT' && items.value.some(current => current.id === item.id && current.status === 'DRAFT')
}

/** 確認文に添付の件数を添える。件数が分からないときは出さない。 */
function activateMessage(item: CirculationDocumentListItem): string {
  const message = t('circulation.list.activate.confirm_message', { title: item.title })
  const count = item.attachmentCount
  if (count === undefined || count === null) return message
  if (count === 0) return t('circulation.list.activate.without_attachments', { message })
  return t('circulation.list.activate.with_attachments', { message, count })
}

function confirmActivate(item: CirculationDocumentListItem) {
  if (!canActivate(item) || activatingIds.value.has(item.id)) return
  const scope = apiScope.value
  const scopeSlug = props.scopeId
  const isCurrent = () => active && scope === apiScope.value && scopeSlug === props.scopeId
  let accepted = false
  confirm.require({
    header: t('circulation.list.activate.confirm_title'),
    message: activateMessage(item),
    icon: 'pi pi-send',
    acceptLabel: t('circulation.list.activate.accept'),
    rejectLabel: t('circulation.list.back'),
    accept: async () => {
      if (accepted || !isCurrent() || !canActivate(item) || activatingIds.value.has(item.id)) return
      accepted = true
      activatingIds.value.add(item.id)
      try {
        try {
          // 一覧取得は slug、配布開始は詳細 API と同じ数値スコープ ID を使う。
          await activateCirculation(scope, String(item.scopeId), item.id)
        } catch (err) {
          if (isCurrent()) handleApiError(err, t('circulation.list.activate.failed'))
          return
        }
        if (!isCurrent()) return
        // 開始は確定済み。後続の一覧取得失敗は取得エラー面で扱い、開始を再送しない。
        item.status = 'ACTIVE'
        success(t('circulation.list.activate.success'))
        await loadItems()
      } finally {
        activatingIds.value.delete(item.id)
      }
    },
  })
}

/** 確認ダイアログ → API → 一覧再取得。失敗は握りつぶさず利用者へ表示する。 */
function confirmAndRun(
  item: CirculationDocumentListItem,
  kind: 'cancel' | 'delete',
) {
  confirm.require({
    header: t(`circulation.list.${kind}.confirm_title`),
    message: t(`circulation.list.${kind}.confirm_message`, { title: item.title }),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t(`circulation.list.${kind}.accept`),
    rejectLabel: t('circulation.list.back'),
    acceptProps: { severity: 'danger' },
    accept: async () => {
      try {
        // 詳細 EP と同様、パス変数は数値 ID（item.scopeId）。props.scopeId は slug。
        const scopeId = String(item.scopeId)
        if (kind === 'cancel') await cancelScopedCirculation(apiScope.value, scopeId, item.id)
        else await deleteScopedCirculation(apiScope.value, scopeId, item.id)
      } catch (err) {
        handleApiError(err, t(`circulation.list.${kind}.failed`))
        return
      }
      success(t(`circulation.list.${kind}.success`))
      await loadItems()
    },
  })
}

function getStatusClass(status: string): string {
  switch (status) {
    case 'DRAFT': return 'bg-surface-100 text-surface-600'
    case 'ACTIVE': return 'bg-blue-100 text-blue-700'
    case 'COMPLETED': return 'bg-green-100 text-green-700'
    case 'CANCELLED': return 'bg-red-100 text-red-600'
    default: return 'bg-surface-100 text-surface-600'
  }
}

function getStatusLabel(status: string): string {
  return STATUSES.includes(status) ? t(`circulation.status.${status}`) : status
}

watch(statusFilter, () => loadItems())
onMounted(() => loadItems())

/** 作成の途中で残った下書きが必ず見える絞り込みにして、取り直す。 */
function showDrafts() {
  if (statusFilter.value !== undefined && statusFilter.value !== 'DRAFT') {
    // 取り直しは絞り込みの watch が行う。
    statusFilter.value = undefined
    return
  }
  return loadItems()
}

defineExpose({ refresh: loadItems, showDrafts })
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <Select v-model="statusFilter" :options="statusOptions" option-label="label" option-value="value" :placeholder="t('circulation.list.status')" class="w-48" />
      <Button v-if="canManage" :label="t('circulation.list.create')" icon="pi pi-plus" @click="emit('create')" />
    </div>

    <div v-if="loading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>

    <!-- 取得失敗のエラー面（空状態で誤魔化さず再試行を出す） -->
    <div v-else-if="error" class="py-12 text-center">
      <i class="pi pi-exclamation-triangle mb-3 text-4xl text-surface-400" aria-hidden="true" />
      <p class="text-surface-500 dark:text-surface-300">{{ t('common.scopeShell.load_error_title') }}</p>
      <Button
        class="mt-4"
        :label="t('common.scopeShell.retry')"
        icon="pi pi-refresh"
        size="small"
        outlined
        @click="loadItems"
      />
    </div>

    <div v-else class="flex flex-col gap-2">
      <div
        v-for="item in items"
        :key="item.id"
        :data-testid="`circulation-item-${item.id}`"
        class="flex flex-col rounded-xl border border-surface-300 bg-surface-0 transition-shadow hover:shadow-sm sm:flex-row sm:items-center sm:gap-2"
      >
      <button
        type="button"
        class="flex min-w-0 flex-1 flex-col gap-2 p-4 text-left sm:flex-row sm:items-center sm:gap-4"
        @click="emit('select', item)"
      >
        <div class="min-w-0 flex-1">
          <div class="mb-1 flex items-start gap-2">
            <span :class="getStatusClass(item.status)" class="shrink-0 whitespace-nowrap rounded px-2 py-0.5 text-xs font-medium">
              {{ getStatusLabel(item.status) }}
            </span>
            <h3 class="line-clamp-2 min-w-0 flex-1 break-words text-sm font-semibold [overflow-wrap:anywhere]">{{ item.title }}</h3>
          </div>
          <div data-testid="circulation-meta" class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-surface-400 [&>span]:whitespace-nowrap">
            <span v-if="item.createdByName">{{ item.createdByName }}</span>
            <span>{{ relativeTime(item.createdAt) }}</span>
            <span v-if="item.dueDate"><i class="pi pi-clock" /> {{ formatNumericLocalDate(item.dueDate, locale) }}</span>
          </div>
        </div>
        <div data-testid="circulation-stamp" class="flex shrink-0 items-baseline gap-1 whitespace-nowrap text-sm sm:block sm:text-right">
          <div class="font-medium">{{ item.stampedCount }}/{{ item.totalRecipientCount }}</div>
          <div class="text-xs text-surface-400">{{ t('circulation.detail.progress') }}</div>
        </div>
      </button>
        <div v-if="canActivate(item) || canCancel(item) || canDelete(item)" class="flex shrink-0 flex-wrap gap-2 px-4 pb-4 sm:gap-1 sm:px-0 sm:pb-0 sm:pr-3">
          <Button
            v-if="canActivate(item)"
            :data-testid="`circulation-activate-${item.id}`"
            :label="t('circulation.list.activate.button')"
            :loading="activatingIds.has(item.id)"
            :disabled="activatingIds.has(item.id)"
            icon="pi pi-send"
            class="min-h-11 whitespace-nowrap sm:min-h-0"
            size="small"
            outlined
            @click="confirmActivate(item)"
          />
          <Button
            v-if="canCancel(item)"
            :data-testid="`circulation-cancel-${item.id}`"
            :label="t('circulation.list.cancel.button')"
            icon="pi pi-ban"
            class="min-h-11 whitespace-nowrap sm:min-h-0"
            size="small"
            severity="secondary"
            outlined
            @click="confirmAndRun(item, 'cancel')"
          />
          <Button
            v-if="canDelete(item)"
            :data-testid="`circulation-delete-${item.id}`"
            :label="t('circulation.list.delete.button')"
            icon="pi pi-trash"
            class="min-h-11 whitespace-nowrap sm:min-h-0"
            size="small"
            severity="danger"
            outlined
            @click="confirmAndRun(item, 'delete')"
          />
        </div>
      </div>

      <div v-if="items.length === 0" class="py-12 text-center">
        <i class="pi pi-file mb-3 text-4xl text-surface-300" />
        <p class="text-surface-400">{{ t('circulation.list.empty') }}</p>
      </div>
    </div>
  </div>
</template>
