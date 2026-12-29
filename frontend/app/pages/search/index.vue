<script setup lang="ts">
import type { ContentType, SearchResult, SearchResponse } from '~/types/search'
import { CONTENT_TYPES } from '~/types/search'
import type { ExtendedScopeView } from '~/composables/useExtendedScopeView'

definePageMeta({ middleware: 'auth' })

const DETAIL_PAGE_SIZE = 20
/** 検索語の最小文字数（BE の `GlobalSearchRequest.MIN_QUERY_LENGTH` と同じ。コードポイントで数える） */
const MIN_QUERY_LENGTH = 2
/** 表示版の食い違いで検索し直す回数の上限（公開フラグを取り直しても食い違いが続くときは失敗として知らせる） */
const MAX_VIEW_RETRIES = 1

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const searchApi = useSearchApi()
const notification = useNotification()
/** 出してよい種別。閉鎖中・未取得は範囲外の種別（ファイル）を含まない（陣 A4-7 T14） */
const { isAvailable } = useSearchContentTypes()
const extendedScopeOpen = useExtendedScopeOpen()
const { syncClosure } = useExtendedScopeView()

type RequestedType = ContentType | 'ALL'

/**
 * 利用者の要求（URL・送信・タブ・ページ送り・候補選択）。`requested` は求めた種別で、URL へはこの値を書き戻す。
 * 検索語が未入力・短すぎるときも求めた種別は保つ（検索できるかは {@link searchableQuery} で別に判定する）。
 */
interface SearchRequest {
  q: string
  requested: RequestedType
  page: number
}

/**
 * 検索の鍵（陣 A4-7 T14。Codex 検分 3 回目）。画面が今ほしい検索を表す。実効の種別は、求めた種別が出してよい種別で
 * なければ全種別（閉鎖中・未取得の type=FILE は全種別）。概要ビューはページを持たない。
 */
interface SearchKey {
  q: string
  type: RequestedType
  page: number
  id: string
}

function keyOf(request: SearchRequest, available: (type: ContentType) => boolean): SearchKey {
  const type = request.requested !== 'ALL' && !available(request.requested) ? 'ALL' : request.requested
  const page = type === 'ALL' ? 0 : request.page
  return { q: request.q, type, page, id: `${request.q}|${type}|${page}` }
}

/** 表示中の検索の結果。`key` の検索の応答で、表示してよいのは今の鍵と一致するときだけ。 */
interface SearchView {
  key: SearchKey
  results: SearchResult[]
  /** 種別タブの件数。概要ビューの typeCounts を保持し、詳細ビューでは該当種別だけ更新する */
  typeCounts: Partial<Record<ContentType, number>>
  /** typeCounts を取った概要の条件（検索語と開閉）。違えば詳細ビューでも概要を取り直す */
  countsKey: string
  timedOutTypes: ContentType[]
  zeroHelp: SearchResponse['data']['zeroResultsHelp']
  viewMode: SearchResponse['meta']['viewMode']
  total: number
  currentPage: number
  totalPages: number
}

/**
 * URL の type（利用者が求めた種別）。閉鎖状態に関係なく、定義済みの種別ならそのまま受け取る。
 */
function typeFromRoute(): RequestedType {
  const raw = route.query.type
  return typeof raw === 'string' && (CONTENT_TYPES as readonly string[]).includes(raw)
    ? (raw as ContentType)
    : 'ALL'
}

/**
 * 検索を実行できる語か（唯一の検証。URL 直打ち・送信・タブ・候補選択・候補一覧の表示のすべてがこれを通す）。
 *
 * 文字数は BE（`codePointCount`）と同じくコードポイントで数える（UTF-16 の長さでは絵文字 1 字が 2 字になる）。
 *
 * @returns 前後の空白を除いた語。未入力・最小文字数未満は null
 */
function searchableQuery(text: string | null | undefined): string | null {
  const q = (text ?? '').trim()
  return Array.from(q).length >= MIN_QUERY_LENGTH ? q : null
}

function requestFromRoute(): SearchRequest {
  const q = typeof route.query.q === 'string' ? route.query.q.trim() : ''
  return { q, requested: typeFromRoute(), page: 0 }
}

const query = ref(typeof route.query.q === 'string' ? route.query.q : '')
/** 画面が今ほしい検索の要求（語が検索できないときも、求めた種別は保つ） */
const request = ref<SearchRequest>(requestFromRoute())
/** 今の鍵。要求と開閉から常に導く（URL・開閉・「戻る」・失敗後の遷移は、すべてこの値の変化として扱う）。語が検索できなければ null */
const currentKey = computed<SearchKey | null>(() =>
  searchableQuery(request.value.q) !== null ? keyOf(request.value, isAvailable) : null,
)
/** 最後に成功した検索の結果。今の鍵と一致するときだけ表示する */
const lastView = ref<SearchView | null>(null)
/** 進行中の検索（世代番号と鍵）。応答は、世代と鍵がともに今のものと一致するときだけ受け取る */
const pending = ref<{ seq: number; key: SearchKey } | null>(null)
let searchSeq = 0
/** 画面自身の router.replace による URL 変化の数（0 でなければ、ウォッチャは編集中の入力を上書きしない） */
let selfNavigations = 0

/** 表示する結果。今の鍵の結果でなければ表示しない（前の検索の結果・件数・ページ送りを出さない） */
const view = computed<SearchView | null>(() =>
  lastView.value && currentKey.value && lastView.value.key.id === currentKey.value.id ? lastView.value : null,
)
const loading = computed(() => pending.value !== null)
const searched = computed(() => view.value !== null)
const activeType = computed<RequestedType>(() => currentKey.value?.type ?? 'ALL')
const typeCounts = computed(() => view.value?.typeCounts ?? {})
/** 0 件のときの候補。検索できない語（BE の broaderQuery が 1 文字になる等）は候補に出さない */
const zeroHelp = computed(() => {
  const help = view.value?.zeroHelp
  if (!help) return null
  const didYouMean = searchableQuery(help.didYouMean)
  const broaderQuery = searchableQuery(help.broaderQuery)
  return didYouMean === null && broaderQuery === null ? null : { didYouMean, broaderQuery }
})
const total = computed(() => view.value?.total ?? 0)
const currentPage = computed(() => view.value?.currentPage ?? 0)
const showPaginator = computed(() => view.value?.viewMode === 'DETAIL' && view.value.totalPages > 1)
/** 描画する結果とタイムアウト種別。範囲外の種別は開放が確かめられたときだけ出す（BE の応答の開閉を FE は確かめられない） */
const visibleResults = computed(() => (view.value?.results ?? []).filter(result => isAvailable(result.type)))
const visibleTimedOutTypes = computed(() => (view.value?.timedOutTypes ?? []).filter(type => isAvailable(type)))
const timedOutLabel = computed(() =>
  visibleTimedOutTypes.value.map(type => t(`globalSearch.types.${type}`)).join(', '),
)

/** 件数を取った概要の条件（検索語と開閉。開閉で BE の件数の種別が変わるため）。 */
function countsKeyOf(q: string): string {
  return `${q}|${extendedScopeOpen.value ? 'open' : 'closed'}`
}

function urlQueryOf(target: SearchRequest): Record<string, string> {
  return target.requested !== 'ALL' ? { q: target.q, type: target.requested } : { q: target.q }
}

/** URL を要求に書き換える。求めた種別は閉鎖中・未取得でも書き戻す（type=FILE を消さない）。編集中の入力値は使わない */
async function writeUrl(target: SearchRequest) {
  selfNavigations++
  try {
    await router.replace({ query: urlQueryOf(target) })
    await nextTick()
  } finally {
    selfNavigations--
  }
}

/**
 * 利用者の操作（送信・タブ・候補選択・ページ送り）の後に、URL を最新の要求へ同期する（Codex 検分 5 回目 P2-1）。
 * 鍵が変わったか・表示中の結果をそのまま使うか・検索が進行中かにかかわらず呼ぶ（例: A 表示中にヘッダーから B へ移って
 * B が失敗した後、入力欄で A を再送信すると、表示中の A の結果を使うので検索は走らないが、URL は B から A へ戻す）。
 */
function syncUrlToRequest() {
  const latest = request.value
  if (searchableQuery(latest.q) === null) return
  const wanted = urlQueryOf(latest)
  if (route.query.q === wanted.q && (route.query.type ?? undefined) === wanted.type) return
  writeUrl(latest).catch((error: unknown) => {
    // URL の更新の失敗は検索の結果に影響しないが、握りつぶさずに残す
    console.error('[globalSearch] URL の更新に失敗', error)
  })
}

/** 表示版の食い違い（BE が絞り込みに使った開閉と、検索を始めたときの画面の開閉）。一致すれば null */
function viewMismatch(expected: ExtendedScopeView, views: Array<ExtendedScopeView | null>): ExtendedScopeView | 'missing' | null {
  for (const view of views) {
    if (view === null) return 'missing'
    if (view !== expected) return view
  }
  return null
}

/**
 * 鍵の検索を始める。進行中の別の検索の応答は世代番号で捨てる。
 *
 * 応答の表示版（`X-Extended-Scope-View`）が検索を始めたときの画面の開閉と食い違えば、その応答は表示せずに捨て、
 * 公開フラグを取り直して（`syncClosure`）検索し直す（陣 A4-7 T14。Codex 検分 5 回目 P2-2）。取り直しで鍵が変われば
 * 監視が新しい鍵で検索し、鍵が同じ（全種別・範囲内の種別）なら取り直した開閉でここから検索し直す。
 *
 * @param retries 表示版の食い違いで検索し直した回数
 */
async function startSearch(key: SearchKey, retries = 0) {
  const seq = ++searchSeq
  pending.value = { seq, key }
  const detailType = key.type === 'ALL' ? null : key.type
  const base = lastView.value
  const countsKey = countsKeyOf(key.q)
  const expectedView: ExtendedScopeView = extendedScopeOpen.value ? 'OPEN' : 'CLOSED'
  try {
    // 詳細ビューで件数を取った概要の条件が違う場合は、他種別の件数が別の検索のまま残らないよう概要も取り直す。
    // 詳細ビューの応答は選択種別の件数しか持たないため、他タブの件数には概要の 2 本目が設計上必要
    // （同じ q の 2 本同時送信になる）。BE は検索履歴を (user_id, query) の原子的 UPSERT で記録するため、
    // 並行でも履歴は 1 行に保たれ 500 にならない（F04.6 §5 search_histories）。
    const needsOverview = detailType !== null && base?.countsKey !== countsKey
    const [main, overviewViewed] = await Promise.all([
      searchApi.searchWithView({
        q: key.q,
        types: detailType ? [detailType] : undefined,
        page: detailType ? key.page : undefined,
        size: detailType ? DETAIL_PAGE_SIZE : undefined,
      }),
      needsOverview ? searchApi.searchWithView({ q: key.q }) : Promise.resolve(null),
    ])
    if (seq !== searchSeq || currentKey.value?.id !== key.id) return
    const mismatch = viewMismatch(expectedView, overviewViewed ? [main.view, overviewViewed.view] : [main.view])
    if (mismatch !== null) {
      await handleViewMismatch(seq, key, mismatch, retries)
      return
    }
    const res = main.data
    const overview = overviewViewed?.data ?? null
    const counts = detailType
      ? { ...(overview ? overview.data.typeCounts : base?.typeCounts), [detailType]: res.data.typeCounts[detailType] ?? 0 }
      : { ...res.data.typeCounts }
    lastView.value = {
      key,
      results: res.data.results,
      typeCounts: counts,
      countsKey,
      timedOutTypes: res.data.timedOutTypes,
      zeroHelp: res.data.zeroResultsHelp ?? null,
      viewMode: res.meta.viewMode,
      total: res.meta.total,
      currentPage: res.meta.page,
      totalPages: res.meta.totalPages,
    }
    pending.value = null
    // URL へ書き戻すのは、応答の到着時点で最新の利用者の要求（応答の鍵と今の鍵の一致は上で確かめた）。検索を始めたときの
    // 要求は使わない（応答待ちに同じ語で種別だけ外した URL へ移っても、外した type を戻さない）
    await writeUrl(request.value)
  } catch (error: unknown) {
    if (seq !== searchSeq) return
    // 失敗は利用者へ通知する（握りつぶさない）。この鍵の結果は無いので何も表示しない。鍵が変われば検索し直す
    pending.value = null
    console.error('[globalSearch] 検索に失敗', error)
    notification.error(t('globalSearch.failed'))
  }
}

/**
 * 表示版が食い違った応答の後始末。応答は表示しない。公開フラグを取り直し、鍵が変わらなければ回数を限って検索し直す。
 * 表示版が無い応答（契約違反）と、取り直しても食い違いが続く場合は失敗として知らせる（何も表示しない）。
 */
async function handleViewMismatch(seq: number, key: SearchKey, mismatch: ExtendedScopeView | 'missing', retries: number) {
  if (mismatch === 'missing') {
    console.error('[globalSearch] 検索の応答に表示版（X-Extended-Scope-View）がありません')
  } else if (retries < MAX_VIEW_RETRIES) {
    await syncClosure(mismatch)
    // 取り直した開閉による鍵の変化を監視に反映させてから確かめる（鍵が変われば監視が新しい鍵で検索を始めている）
    await nextTick()
    if (seq !== searchSeq || currentKey.value?.id !== key.id) return
    startSearch(key, retries + 1)
    return
  } else {
    console.error('[globalSearch] 公開フラグを取り直しても検索の表示版が食い違います', mismatch)
  }
  if (seq !== searchSeq) return
  pending.value = null
  notification.error(t('globalSearch.failed'))
}

/** 進行中の検索を捨てる（応答は世代番号で無視）。 */
function discardPending() {
  searchSeq++
  pending.value = null
}

/**
 * 今の鍵に表示を合わせる（唯一の入口）。表示中の結果が今の鍵のものなら進行中の別の検索を捨てるだけ、
 * 今の鍵の検索が進行中なら待つ、どちらでもなければ今の鍵で検索する。`force` は送信による取り直し。
 */
function reconcile(force = false) {
  const key = currentKey.value
  if (!key) {
    discardPending()
    lastView.value = null
    return
  }
  if (!force && lastView.value?.key.id === key.id) {
    if (pending.value) discardPending()
    return
  }
  if (!force && pending.value?.key.id === key.id) return
  startSearch(key)
}

function setRequest(next: SearchRequest, force = false) {
  const before = currentKey.value?.id
  request.value = next
  // 鍵が変われば監視が合わせる。鍵が同じ送信は取り直す
  if (force && currentKey.value?.id === before) reconcile(true)
}

/** 語を検証してから要求にする（送信・タブ・候補選択の共通の入口）。検索できない語は警告して要求を変えない */
function requestWith(text: string, requested: RequestedType, force: boolean) {
  const q = searchableQuery(text)
  if (q === null) {
    notification.warn(t('globalSearch.tooShort'))
    return
  }
  setRequest({ q, requested, page: 0 }, force)
  syncUrlToRequest()
}

/** 送信。求めた種別は保つ（q 無しの `?type=FILE` で語を入れて送信しても FILE で検索する）。1 ページ目から取り直す */
function submit() {
  requestWith(query.value, request.value.requested, true)
}

function handleTypeSelect(type: RequestedType) {
  requestWith(query.value, type, true)
}

function handlePageChange(event: { page: number }) {
  setRequest({ ...request.value, page: event.page })
  syncUrlToRequest()
}

function useSuggestion(text: string) {
  query.value = text
  requestWith(text, 'ALL', true)
}

onMounted(() => {
  reconcile()
})

// 今の鍵が変わったら（URL・送信・タブ・ページ送り・開閉・「戻る」のいずれでも）表示を合わせる
watch(() => currentKey.value?.id ?? null, () => reconcile())

// ヘッダー検索欄・サジェスト・戻る操作で URL の q / type が変わったら、要求を URL に合わせる（入力欄も復元）。
// 画面自身が router.replace で書き戻した URL では何もしない（応答待ち中に編集した入力を守る）。
watch(
  () => [route.query.q, route.query.type] as const,
  () => {
    if (selfNavigations > 0) return
    query.value = typeof route.query.q === 'string' ? route.query.q : ''
    const next = requestFromRoute()
    const current = request.value
    // URL の要求が今の要求と同じ（検索語と求めた種別）ならページは保つ
    if (next.q === current.q && next.requested === current.requested) return
    request.value = next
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
