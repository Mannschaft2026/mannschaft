<script setup lang="ts">
/**
 * チーム・組織で共通のナレッジベース画面の本体（一覧・詳細・作成と編集）。
 * URL の `?page={id}` でそのページを開き、`&mode=edit` なら管理者にだけ編集を開く
 * （お気に入りウィジェットのリンク先。CMP-261227-1423 AC-27）。
 */
import type { KbPageSummaryResponse, KbPageResponse } from '~/types/knowledgeBase'
import type { KbScopeType } from '~/composables/useKnowledgeBaseApi'
import KbPageDetail from './KbPageDetail.vue'
import KbPageForm from './KbPageForm.vue'
import KbPageTree from './KbPageTree.vue'

const props = defineProps<{
  scopeType: KbScopeType
  scopeId: string
  canManage?: boolean
}>()

const route = useRoute()
const router = useRouter()

/** query の page。正の整数だけを受け付ける。 */
function queryPageId(): number | null {
  const value = route.query.page
  if (typeof value !== 'string' || !/^[1-9]\d*$/.test(value)) return null
  const id = Number(value)
  return Number.isSafeInteger(id) ? id : null
}

const selectedPageId = ref<number | null>(queryPageId())
/** 開いたら編集する指定。権限と詳細の取得がそろうまで持っておく。 */
const pendingEdit = ref(selectedPageId.value !== null && route.query.mode === 'edit')
const loadedPage = shallowRef<KbPageResponse | null>(null)
const showFormDialog = ref(false)
const editPage = ref<KbPageResponse | null>(null)
const listRef = ref<InstanceType<typeof KbPageTree> | null>(null)
const detailRef = ref<InstanceType<typeof KbPageDetail> | null>(null)

/** 使い終えた指定を URL から消す（閉じた後や再読み込みで、また開かないようにする）。 */
function dropQuery(...keys: string[]) {
  if (!keys.some(key => key in route.query)) return
  const query = Object.fromEntries(Object.entries(route.query).filter(([key]) => !keys.includes(key)))
  void router.replace({ query, hash: route.hash })
}

function onSelectPage(page: KbPageSummaryResponse) {
  selectedPageId.value = page.id
}

function onCreatePage() {
  editPage.value = null
  showFormDialog.value = true
}

function onEditPage(page: KbPageResponse) {
  editPage.value = page
  showFormDialog.value = true
}

function onSaved() {
  void listRef.value?.refresh()
  void detailRef.value?.reload()
}

/** 詳細を閉じて一覧へ戻る（一覧は作り直されるので、削除の後も取り直される）。 */
function closeDetail() {
  selectedPageId.value = null
  loadedPage.value = null
  pendingEdit.value = false
  dropQuery('page', 'mode')
}

watch(() => [route.query.page, route.query.mode], () => {
  const id = queryPageId()
  if (id === null) return
  selectedPageId.value = id
  pendingEdit.value = route.query.mode === 'edit'
})

watch([loadedPage, () => props.canManage, pendingEdit], () => {
  const page = loadedPage.value
  if (!pendingEdit.value || !props.canManage || !page || page.id !== selectedPageId.value) return
  pendingEdit.value = false
  // フォームは visible の変化で入力欄を埋めるので、描画してから開く
  void nextTick(() => onEditPage(page))
  dropQuery('mode')
})
</script>

<template>
  <div>
    <div v-if="selectedPageId" class="mx-auto max-w-3xl">
      <KbPageDetail
        ref="detailRef"
        :scope-type="scopeType"
        :scope-id="scopeId"
        :page-id="selectedPageId"
        :can-manage="canManage"
        @loaded="loadedPage = $event"
        @back="closeDetail"
        @edit="onEditPage"
        @deleted="closeDetail"
      />
    </div>

    <div v-else>
      <KbPageTree
        ref="listRef"
        :scope-type="scopeType"
        :scope-id="scopeId"
        :can-manage="canManage"
        @select="onSelectPage"
        @create="onCreatePage"
      />
    </div>

    <KbPageForm
      v-model:visible="showFormDialog"
      :scope-type="scopeType"
      :scope-id="scopeId"
      :edit-page="editPage"
      @saved="onSaved"
      @stale="onSaved"
    />
  </div>
</template>
