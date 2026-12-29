<script setup lang="ts">
import type { ContentType, SearchResult, SearchResponse } from '~/types/search'
import { CONTENT_TYPES } from '~/types/search'

definePageMeta({ middleware: 'auth' })

const DETAIL_PAGE_SIZE = 20

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const searchApi = useSearchApi()
const notification = useNotification()
/** 出してよい種別。閉鎖中・未取得は範囲外の種別（ファイル）を含まない（陣 A4-7 T14） */
const { contentTypes, isAvailable } = useSearchContentTypes()

/**
 * URL の type（利用者が求めた種別）。閉鎖状態に関係なく、定義済みの種別ならそのまま受け取る。
 * 実際に検索・表示する種別は {@link activeType} で、閉鎖状態とこの値から常に導く（陣 A4-7 T14）。
 */
function typeFromRoute(): ContentType | 'ALL' {
  const raw = route.query.type
  return typeof raw === 'string' && (CONTENT_TYPES as readonly string[]).includes(raw)
    ? (raw as ContentType)
    : 'ALL'
}

const query = ref(typeof route.query.q === 'string' ? route.query.q : '')
/** 利用者が求めた種別（URL・タブ選択）。URL へはこの値を書き戻す（閉鎖状態では書き換えない） */
const requestedType = ref<ContentType | 'ALL'>(typeFromRoute())
/**
 * 実効の種別。求めた種別が出してよい種別でなければ全種別（閉鎖中・未取得の type=FILE は全種別で検索し、
 * 開放が確かめられたら FILE の詳細で検索し直す）。
 */
const activeType = computed<ContentType | 'ALL'>(() =>
  requestedType.value !== 'ALL' && !isAvailable(requestedType.value) ? 'ALL' : requestedType.value,
)
const results = ref<SearchResult[]>([])
/** 種別タブの件数。概要ビューの typeCounts を保持し、詳細ビューでは該当種別だけ更新する */
const typeCounts = ref<Partial<Record<ContentType, number>>>({})
/** typeCounts がどの検索語の概要件数か。検索語が変わったら概要を取り直し、別検索の件数を混在させない */
const countsQuery = ref('')
const timedOutTypes = ref<ContentType[]>([])
const zeroHelp = ref<SearchResponse['data']['zeroResultsHelp']>(null)
const viewMode = ref<SearchResponse['meta']['viewMode']>('OVERVIEW')
const total = ref(0)
const currentPage = ref(0)
const totalPages = ref(0)
const loading = ref(false)
const searched = ref(false)
/** 実際に検索した条件（URL 同期の二重検索抑止に使う。編集中の入力値とは別物） */
const searchedCondition = ref<{ q: string; type: ContentType | 'ALL' } | null>(null)
/** 最後に始めた検索の検索語と実効の種別（閉鎖状態が変わったとき、検索し直すかの判定に使う） */
let lastStarted: { q: string; type: ContentType | 'ALL' } | null = null
let searchSeq = 0
/** 画面自身の router.replace による URL 変化中か（ウォッチャが編集中の入力を上書きしないため） */
let selfNavigating = false

const trimmedQuery = computed(() => query.value.trim())
const showPaginator = computed(() => viewMode.value === 'DETAIL' && totalPages.value > 1)
/** 描画する結果とタイムアウト種別。範囲外の種別は開放が確かめられたときだけ出す（BE の応答の開閉を FE は確かめられない） */
const visibleResults = computed(() => results.value.filter(result => isAvailable(result.type)))
const visibleTimedOutTypes = computed(() => timedOutTypes.value.filter(type => isAvailable(type)))
const timedOutLabel = computed(() =>
  visibleTimedOutTypes.value.map(type => t(`globalSearch.types.${type}`)).join(', '),
)

async function performSearch(page = 0, queryText = trimmedQuery.value) {
  if (queryText.length < 2) {
    notification.warn(t('globalSearch.tooShort'))
    return
  }
  loading.value = true
  // 世代番号。新しい検索を始めると、進行中の検索の応答は捨てる（閉鎖状態が変わった後の古い FILE の応答を含む）
  const seq = ++searchSeq
  try {
    const detailType = activeType.value === 'ALL' ? null : activeType.value
    // URL へ書き戻すのは利用者が求めた種別（閉鎖中・未取得の type=FILE を消さない）
    const requested = requestedType.value
    const q = queryText
    lastStarted = { q, type: detailType ?? 'ALL' }
    // 詳細ビューで検索語が変わった場合は、他種別の件数が前の検索語のまま残らないよう概要も取り直す。
    // 詳細ビューの応答は選択種別の件数しか持たないため、他タブの件数には概要の 2 本目が設計上必要
    // （同じ q の 2 本同時送信になる）。BE は検索履歴を (user_id, query) の原子的 UPSERT で記録するため、
    // 並行でも履歴は 1 行に保たれ 500 にならない（F04.6 §5 search_histories）。
    const needsOverview = detailType !== null && countsQuery.value !== q
    const [res, overview] = await Promise.all([
      searchApi.search({
        q,
        types: detailType ? [detailType] : undefined,
        page: detailType ? page : undefined,
        size: detailType ? DETAIL_PAGE_SIZE : undefined,
      }),
      needsOverview ? searchApi.search({ q }) : Promise.resolve(null),
    ])
    if (seq !== searchSeq) return
    results.value = res.data.results
    timedOutTypes.value = res.data.timedOutTypes
    zeroHelp.value = res.data.zeroResultsHelp ?? null
    viewMode.value = res.meta.viewMode
    total.value = res.meta.total
    currentPage.value = res.meta.page
    totalPages.value = res.meta.totalPages
    if (detailType) {
      const base = overview ? overview.data.typeCounts : typeCounts.value
      typeCounts.value = { ...base, [detailType]: res.data.typeCounts[detailType] ?? 0 }
    } else {
      typeCounts.value = { ...res.data.typeCounts }
    }
    countsQuery.value = q
    searched.value = true
    // URL へ書き戻すのは検索開始時に確定した条件（応答待ち中に編集された入力値ではない）
    searchedCondition.value = { q, type: requested }
    selfNavigating = true
    try {
      await router.replace({ query: requested !== 'ALL' ? { q, type: requested } : { q } })
      await nextTick()
    } finally {
      selfNavigating = false
    }
  } catch (error: unknown) {
    // 失敗は利用者へ通知し、結果表示は前回のまま残す（握りつぶさない）
    console.error('[globalSearch] 検索に失敗', error)
    notification.error(t('globalSearch.failed'))
  } finally {
    if (seq === searchSeq) loading.value = false
  }
}

/** 空の /search へ戻ったときに、前回の検索結果・件数・ページ送り・検索済み状態を初期状態へ戻す */
function resetSearchState() {
  searchSeq++
  results.value = []
  typeCounts.value = {}
  countsQuery.value = ''
  timedOutTypes.value = []
  zeroHelp.value = null
  viewMode.value = 'OVERVIEW'
  total.value = 0
  currentPage.value = 0
  totalPages.value = 0
  loading.value = false
  searched.value = false
  searchedCondition.value = null
  lastStarted = null
}

/** 表示中の結果・件数・ページ送りを捨てる（実効の種別が変わり、前の種別の表示を残さないため） */
function clearShownResults() {
  results.value = []
  timedOutTypes.value = []
  zeroHelp.value = null
  viewMode.value = 'OVERVIEW'
  total.value = 0
  currentPage.value = 0
  totalPages.value = 0
}

function runSearch(page = 0) {
  performSearch(page)
}

function submit() {
  runSearch(0)
}

function handleTypeSelect(type: ContentType | 'ALL') {
  requestedType.value = type
  runSearch(0)
}

function handlePageChange(event: { page: number }) {
  runSearch(event.page)
}

function useSuggestion(text: string) {
  query.value = text
  requestedType.value = 'ALL'
  runSearch(0)
}

onMounted(() => {
  if (trimmedQuery.value.length >= 2) runSearch(0)
})

// 閉鎖状態が変わって実効の種別が変わったら（未取得→開放で type=FILE が使える、開放→閉鎖で使えなくなる等）、
// 最後に始めた検索と同じ検索語で検索し直す。進行中の検索の応答は世代番号で捨て、前の種別の結果・件数・
// ページ送りは残さない。実効の種別が変わらない遷移では検索し直さない（表示は contentTypes で出し分ける）。
watch(contentTypes, () => {
  const started = lastStarted
  if (!started || started.type === activeType.value) return
  clearShownResults()
  performSearch(0, started.q)
})

// ヘッダー検索欄・サジェスト・戻る操作で URL の q / type が変わったら画面へ反映して再検索する。
// 画面自身が router.replace で書き戻した URL（実際に検索した条件と同じ）では再検索しない。
watch(
  () => [route.query.q, route.query.type] as const,
  () => {
    const q = typeof route.query.q === 'string' ? route.query.q : ''
    const type = typeFromRoute()
    // 画面自身が書き戻した URL は入力欄・進行中検索に触れない（応答待ち中に編集した入力を守る）
    if (selfNavigating) return
    const done = searchedCondition.value
    if (done && q.trim() === done.q && type === done.type) {
      // 検索済み条件へ戻った（ブラウザの「戻る」等）。再検索はしないが、入力欄は URL に復元し、
      // 進行中の別条件の検索は無効化する（完了後に結果と URL が書き換わるのを防ぐ）
      query.value = q
      requestedType.value = type
      if (loading.value) {
        searchSeq++
        loading.value = false
      }
      return
    }
    query.value = q
    requestedType.value = type
    // 空・最小長未満の URL は検索できない。進行中の検索を無効化し、結果・件数・ページングを初期化する
    if (q.trim().length < 2) {
      resetSearchState()
      return
    }
    runSearch(0)
  },
)
</script>

<template>
  <div class="mx-auto max-w-4xl">
    <PageHeader :title="t('globalSearch.title')" :back="false" />

    <form class="mb-6 flex gap-2" role="search" @submit.prevent="submit">
      <InputText
        v-model="query"
        class="flex-1"
        :placeholder="t('globalSearch.placeholder')"
        :aria-label="t('globalSearch.placeholder')"
        data-testid="global-search-input"
      />
      <Button
        type="submit"
        :label="t('globalSearch.submit')"
        icon="pi pi-search"
        :loading="loading"
        data-testid="global-search-submit"
      />
    </form>

    <div v-if="searched" class="mb-4">
      <SearchFilterTabs
        :type-counts="typeCounts"
        :active-type="activeType"
        @select="handleTypeSelect"
      />
    </div>

    <div
      v-if="visibleTimedOutTypes.length > 0"
      class="mb-4 rounded-lg border border-yellow-300 bg-yellow-50 p-3 text-sm text-yellow-800 dark:border-yellow-700 dark:bg-yellow-950 dark:text-yellow-200"
      data-testid="global-search-timeout"
    >
      <i class="pi pi-exclamation-triangle mr-1" />
      {{ t('globalSearch.timedOut', { types: timedOutLabel }) }}
    </div>

    <PageLoading v-if="loading" />

    <div
      v-else-if="searched && visibleResults.length === 0"
      class="py-12 text-center"
      data-testid="global-search-empty"
    >
      <i class="pi pi-search mb-2 text-4xl text-surface-400" />
      <p class="text-surface-500">{{ t('globalSearch.empty') }}</p>
      <div v-if="zeroHelp" class="mt-4 space-y-2">
        <p v-if="zeroHelp.didYouMean" class="text-sm">
          {{ t('globalSearch.didYouMean') }}
          <button
            type="button"
            class="text-primary hover:underline"
            @click="useSuggestion(zeroHelp.didYouMean)"
          >
            {{ zeroHelp.didYouMean }}
          </button>
        </p>
        <p v-if="zeroHelp.broaderQuery" class="text-sm">
          {{ t('globalSearch.broaderQuery') }}
          <button
            type="button"
            class="text-primary hover:underline"
            @click="useSuggestion(zeroHelp.broaderQuery)"
          >
            {{ zeroHelp.broaderQuery }}
          </button>
        </p>
      </div>
    </div>

    <div v-else class="space-y-3" data-testid="global-search-results">
      <SearchResultCard
        v-for="result in visibleResults"
        :key="`${result.type}-${result.id}`"
        :result="result"
      />
    </div>

    <div v-if="showPaginator" class="mt-6 flex justify-center" data-testid="global-search-paginator">
      <Paginator
        :rows="DETAIL_PAGE_SIZE"
        :total-records="total"
        :first="currentPage * DETAIL_PAGE_SIZE"
        @page="handlePageChange"
      />
    </div>
  </div>
</template>
