<script setup lang="ts">
import type { KbPageStatus, KbPageSummaryResponse } from '~/types/knowledgeBase'
import { buildKbTree } from '~/utils/kbTree'
import type { KbScopeType } from '~/composables/useKnowledgeBaseApi'

const props = defineProps<{
  scopeType: KbScopeType
  scopeId: string
  canManage?: boolean
}>()

const emit = defineEmits<{
  select: [page: KbPageSummaryResponse]
  create: []
}>()

const {
  getPages,
  searchPages,
  getRecentPages,
  getPinnedPages,
  getFavoritePages,
} = useKnowledgeBaseApi(props.scopeType)
const { t } = useI18n()
const { error: showError } = useNotification()
const { relativeTime } = useRelativeTime()
const { markIfDenied } = useScopeNotFound()

/** 検索語の入力が止まってから検索するまでの待ち時間（ミリ秒）。 */
const SEARCH_DEBOUNCE_MS = 300

const pages = ref<KbPageSummaryResponse[]>([])
const loading = ref(false)
/** 直近の取得の失敗。空の一覧と取り違えないよう、エラー表示に使う。 */
const loadError = shallowRef<unknown>(null)
const searchQuery = ref('')
/** いま表示している一覧の検索語（入力欄の値は、応答が届くまで表示と一致しない）。 */
const shownKeyword = ref('')
const activeTab = ref<'tree' | 'recent' | 'pinned' | 'favorites'>('tree')
const expandedNodes = ref<Set<number>>(new Set())

// 状態の絞り込み（管理者だけ。取得済みの一覧を画面で絞る）
const showFilter = ref(false)
const filterStatus = ref<KbPageStatus | null>(null)
/** 検索は公開ページだけが対象なので、検索中は絞り込まない。 */
const appliedStatus = computed(() => (props.canManage && !shownKeyword.value ? filterStatus.value : null))
const visiblePages = computed(() =>
  appliedStatus.value ? pages.value.filter(page => page.status === appliedStatus.value) : pages.value,
)
const isTreeView = computed(() => activeTab.value === 'tree' && !shownKeyword.value && !appliedStatus.value)

const statusOptions = computed(() => [
  { label: t('kb.tree.all'), value: null },
  { label: t('kb.common.status_draft'), value: 'DRAFT' },
  { label: t('kb.tree.status_public'), value: 'PUBLISHED' },
  { label: t('kb.common.status_archived'), value: 'ARCHIVED' },
])

const pageTree = computed(() => buildKbTree(pages.value))

function escapeHtml(text: string): string {
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

/** v-html へ渡すので、検索語の有無によらず必ずエスケープしてから <mark> だけを足す。 */
function highlightText(text: string, query: string): string {
  if (!query) return escapeHtml(text)
  const escapedQuery = query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  // 捕捉つきの split は、一致した部分が奇数番目に入る
  return text
    .split(new RegExp(`(${escapedQuery})`, 'gi'))
    .map((part, i) => (i % 2 ? `<mark>${escapeHtml(part)}</mark>` : escapeHtml(part)))
    .join('')
}

/** 後から出した要求があるとき、古い応答を捨てるための番号。 */
let latestRequest = 0

function requestPages(keyword: string) {
  if (keyword) return searchPages(props.scopeId, keyword)
  if (activeTab.value === 'recent') return getRecentPages(props.scopeId)
  if (activeTab.value === 'pinned') return getPinnedPages(props.scopeId)
  if (activeTab.value === 'favorites') return getFavoritePages(props.scopeId)
  return getPages(props.scopeId)
}

async function loadPages() {
  const request = ++latestRequest
  const keyword = searchQuery.value.trim()
  loading.value = true
  let loaded: KbPageSummaryResponse[] = []
  let failure: unknown = null
  try {
    loaded = (await requestPages(keyword)).data
  } catch (error) {
    if (request !== latestRequest) return
    // スコープの拒否は親シェルが「見つかりません」に置き換える。それまで空表示を出さないよう読み込み中のままにする
    if (markIfDenied(error)) return
    failure = error
    showError(t('kb.tree.load_failed'))
  }
  if (request !== latestRequest) return
  loadError.value = failure
  pages.value = loaded
  shownKeyword.value = keyword
  loading.value = false
}

let searchTimer: ReturnType<typeof setTimeout> | undefined

function toggleNode(nodeId: number) {
  if (expandedNodes.value.has(nodeId)) {
    expandedNodes.value.delete(nodeId)
  } else {
    expandedNodes.value.add(nodeId)
  }
}

function getStatusClass(status: string): string {
  switch (status) {
    case 'PUBLISHED': return 'bg-green-100 text-green-700 dark:bg-green-900 dark:text-green-300'
    case 'DRAFT': return 'bg-surface-100 text-surface-500 dark:bg-surface-700 dark:text-surface-300'
    case 'ARCHIVED': return 'bg-yellow-100 text-yellow-700 dark:bg-yellow-900 dark:text-yellow-300'
    default: return 'bg-surface-100 text-surface-500'
  }
}

function getStatusLabel(status: string): string {
  const labels: Record<string, string> = { DRAFT: t('kb.common.status_draft'), PUBLISHED: t('kb.common.status_published'), ARCHIVED: t('kb.common.status_archived') }
  return labels[status] || status
}

function getAccessLabel(level: string): string {
  const labels: Record<string, string> = { ALL_MEMBERS: t('kb.tree.access_everyone'), ADMIN_ONLY: t('kb.common.access_admin_only'), CUSTOM: t('kb.common.access_custom') }
  return labels[level] || level
}

watch(() => searchQuery.value.trim(), () => {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(loadPages, SEARCH_DEBOUNCE_MS)
})
watch(activeTab, () => {
  clearTimeout(searchTimer)
  void loadPages()
})
onMounted(() => loadPages())
onBeforeUnmount(() => {
  clearTimeout(searchTimer)
  latestRequest++
})

defineExpose({ refresh: () => loadPages() })
</script>

<template>
  <div>
    <!-- Header -->
    <div class="mb-2 flex flex-wrap items-center gap-3">
      <InputText v-model="searchQuery" :placeholder="$t('kb.tree.search_placeholder')" class="w-48" />
      <Button
        v-if="canManage"
        :label="showFilter ? $t('kb.tree.filter_open') : $t('kb.tree.filter_closed')"
        text
        size="small"
        @click="showFilter = !showFilter"
      />
      <div class="ml-auto flex items-center gap-2">
        <Button
          v-if="canManage"
          :label="$t('kb.common.new_page')"
          icon="pi pi-plus"
          @click="emit('create')"
        />
      </div>
    </div>

    <!-- Filter Panel -->
    <div v-if="canManage && showFilter" class="mb-4 rounded-xl border border-surface-300 bg-surface-50 p-4 dark:border-surface-600 dark:bg-surface-800">
      <div class="max-w-60">
        <label class="mb-1 block text-xs font-medium text-surface-500">{{ $t('label.status') }}</label>
        <Select
          v-model="filterStatus"
          :options="statusOptions"
          option-label="label"
          option-value="value"
          :placeholder="$t('kb.tree.all')"
          :disabled="!!searchQuery.trim()"
          class="w-full"
        />
      </div>
      <div class="mt-3 flex justify-end">
        <Button
          :label="$t('kb.tree.clear_filter')"
          text
          size="small"
          icon="pi pi-times"
          @click="filterStatus = null"
        />
      </div>
    </div>

    <!-- Tabs -->
    <div class="mb-4 flex gap-1 rounded-lg bg-surface-100 p-1 dark:bg-surface-800">
      <button
        v-for="tab in ([
          { key: 'tree', label: $t('kb.tree.tab_tree'), icon: 'pi pi-sitemap' },
          { key: 'recent', label: $t('kb.tree.tab_recent'), icon: 'pi pi-clock' },
          { key: 'pinned', label: $t('kb.tree.tab_pinned'), icon: 'pi pi-thumbtack' },
          { key: 'favorites', label: $t('kb.tree.tab_favorites'), icon: 'pi pi-star' },
        ] as const)"
        :key="tab.key"
        class="flex-1 rounded-md px-3 py-1.5 text-sm font-medium transition-colors"
        :class="activeTab === tab.key
          ? 'bg-surface-0 shadow-sm dark:bg-surface-700'
          : 'text-surface-500 hover:text-surface-700 dark:text-surface-400 dark:hover:text-surface-200'"
        @click="activeTab = tab.key"
      >
        <i :class="tab.icon" class="mr-1" />
        {{ tab.label }}
      </button>
    </div>

    <!-- Loading -->
    <div v-if="loading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>

    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="loadPages" />

    <!-- Tree View -->
    <div v-else-if="isTreeView" class="flex flex-col gap-1">
      <template v-if="pageTree.length > 0">
        <KbPageTreeNode
          v-for="node in pageTree"
          :key="node.page.id"
          :node="node"
          :expanded-nodes="expandedNodes"
          @select="(p: KbPageSummaryResponse) => emit('select', p)"
          @toggle="toggleNode"
        />
      </template>
      <div v-else class="py-12 text-center">
        <i class="pi pi-book mb-3 text-4xl text-surface-300" />
        <p class="text-surface-400">{{ $t('kb.tree.empty') }}</p>
      </div>
    </div>

    <!-- Flat list (search results, recent, pinned, favorites, status filter) -->
    <div v-else class="flex flex-col gap-2">
      <button
        v-for="page in visiblePages"
        :key="page.id"
        class="flex items-start gap-3 rounded-xl border border-surface-300 bg-surface-0 p-4 text-left transition-shadow hover:shadow-sm dark:border-surface-600 dark:bg-surface-800"
        @click="emit('select', page)"
      >
        <span v-if="page.icon" class="mt-0.5 max-w-[30%] shrink-0 text-lg [overflow-wrap:anywhere]">{{ page.icon }}</span>
        <i v-else class="pi pi-file mt-1 text-surface-400" />

        <div class="min-w-0 flex-1">
          <div class="mb-1 flex flex-wrap items-center gap-2">
            <span
              :class="getStatusClass(page.status)"
              class="rounded px-1.5 py-0.5 text-xs font-medium"
            >
              {{ getStatusLabel(page.status) }}
            </span>
            <span class="text-xs text-surface-400 dark:text-surface-500">
              {{ getAccessLabel(page.accessLevel) }}
            </span>
          </div>

          <!-- eslint-disable-next-line vue/no-v-html -->
          <h3 class="text-sm font-semibold [overflow-wrap:anywhere]" v-html="highlightText(page.title, shownKeyword)" />

          <div class="mt-1 flex items-center gap-3 text-xs text-surface-400">
            <span>{{ relativeTime(page.updatedAt) }}</span>
            <span v-if="page.viewCount"><i class="pi pi-eye" /> {{ page.viewCount }}</span>
          </div>
        </div>
      </button>

      <div v-if="visiblePages.length === 0" class="py-12 text-center">
        <i class="pi pi-book mb-3 text-4xl text-surface-300" />
        <p class="text-surface-400">{{ $t('kb.tree.empty') }}</p>
      </div>
    </div>
  </div>
</template>
