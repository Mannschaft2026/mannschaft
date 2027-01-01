<script setup lang="ts">
import type { FormSubmissionResponse, FormTemplateResponse } from '~/types/form'
import { isDeadlinePassed } from '~/utils/formDeadline'

/** フォーム回答画面の本文（チーム・組織で共通）。scopeId は解決済みの数値 ID。 */
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: number
  /** 管理画面への行き先。管理できない人には渡さない。 */
  manageTo?: string
}>()

const formApi = useFormApi()
const notification = useNotification()
const { t } = useI18n()
const { formatDateTime } = useDatetime()

const templates = ref<FormTemplateResponse[]>([])
const loading = ref(true)
/** 取得失敗は「フォームなし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadFailed = ref(false)
const loadError = shallowRef<unknown>(null)
const showDialog = ref(false)
const target = ref<{ templateId: number; submissionId?: number } | null>(null)
const searching = ref(false)
const submissionListRef = ref<{ refresh: () => Promise<void> } | null>(null)

let listRequest = 0
const fetchPublishedTemplates = () =>
  formApi.listTemplates(props.scopeType, props.scopeId, { status: 'PUBLISHED', size: 100 })

async function loadPublishedTemplates() {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await fetchPublishedTemplates()
    templates.value = res.data
  } catch (error) {
    templates.value = []
    loadError.value = error
    loadFailed.value = true
  } finally {
    loading.value = false
  }
}

/** カードの提出数の取り直し。表示中のカードは消さず、読み込み中の表示にも戻さない。 */
async function reloadCounts() {
  const request = ++listRequest
  try {
    const res = await fetchPublishedTemplates()
    if (request === listRequest) templates.value = res.data
  } catch {
    if (request === listRequest) notification.error(t('forms.load_template_failed'))
  }
}

/** 回答を開くたびに進める。遅れて終わったカードの検索に、画面を切り替えさせない。 */
let searchGeneration = 0

function openDialog(templateId: number, submissionId?: number) {
  searchGeneration++
  searching.value = false
  target.value = { templateId, submissionId }
  showDialog.value = true
}

/**
 * 自分の提出が上限（0 は無制限）に達しているか。BE の数え方（下書き以外。大会の提出は別スコープなのでここには出ない）の
 * うち、差戻しは続きとして先に開くので、提出済み・承認・却下を数える。最終判定は BE の 409。
 */
async function reachedSubmissionLimit(template: FormTemplateResponse): Promise<boolean> {
  const max = template.editPolicy?.maxSubmissionsPerUser ?? 0
  if (max <= 0) return false
  const res = await formApi.listMySubmissions(props.scopeType, props.scopeId, {
    templateId: template.id,
    status: ['SUBMITTED', 'APPROVED', 'REJECTED'],
    size: 1,
  })
  return res.meta.total >= max
}

/** 自分の下書き・差戻しがあれば続きを開く。確かめられないときは、下書きを増やさないよう開かない。 */
async function openTemplate(template: FormTemplateResponse) {
  if (searching.value) return
  searching.value = true
  const request = ++searchGeneration
  try {
    const res = await formApi.listMySubmissions(props.scopeType, props.scopeId, {
      templateId: template.id,
      status: ['DRAFT', 'RETURNED'],
      size: 1,
    })
    if (request !== searchGeneration) return
    const draft = res.data[0]
    let latest = template
    if (!draft && isDeadlinePassed(template)) {
      // 一覧を開いた後に延長・解除されていることがあるので、断る前に取り直す。
      try {
        latest = (await formApi.getTemplate(props.scopeType, props.scopeId, template.id)).data
      } catch {
        if (request === searchGeneration) notification.error(t('forms.load_template_failed'))
        return
      }
      if (request !== searchGeneration) return
      templates.value = templates.value.map(item => item.id === latest.id ? latest : item)
      if (isDeadlinePassed(latest)) {
        notification.warn(t('forms.answer.deadline_passed_new'))
        return
      }
    }
    const reached = !draft && await reachedSubmissionLimit(latest)
    if (request !== searchGeneration) return
    if (reached) {
      notification.warn(t('forms.answer.submission_limit_reached'))
      return
    }
    openDialog(template.id, draft?.id)
    if (draft) notification.info(t('forms.answer.draft_resumed'))
  } catch {
    if (request === searchGeneration) notification.error(t('forms.answer.draft_search_failed'))
  } finally {
    if (request === searchGeneration) searching.value = false
  }
}

function openSubmission(submission: FormSubmissionResponse) {
  openDialog(submission.meta.templateId, submission.id)
}

function onSaved() {
  void submissionListRef.value?.refresh()
  void reloadCounts()
}

onMounted(loadPublishedTemplates)
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('forms.title')" />
      <NuxtLink v-if="manageTo" :to="manageTo">
        <Button :label="$t('forms.manage_templates')" icon="pi pi-cog" outlined />
      </NuxtLink>
    </div>

    <!-- 公開中フォーム一覧 -->
    <PageLoading v-if="loading" size="40px" />

    <div
      v-else-if="templates.length > 0"
      class="mb-6 grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3"
    >
      <Card
        v-for="tpl in templates"
        :key="tpl.id"
        class="min-w-0 cursor-pointer hover:shadow-lg [overflow-wrap:anywhere]"
        role="button"
        tabindex="0"
        :data-testid="`form-card-${tpl.id}`"
        @click="openTemplate(tpl)"
        @keydown.enter="openTemplate(tpl)"
        @keydown.space.prevent="openTemplate(tpl)"
      >
        <template #title>
          <div class="flex min-w-0 items-center gap-2">
            <i v-if="tpl.content?.icon" :class="tpl.content.icon" :style="tpl.content?.color ? { color: tpl.content.color } : {}" />
            <span class="min-w-0">{{ tpl.content?.name }}</span>
          </div>
        </template>
        <template #content>
          <p v-if="tpl.content?.description" class="mb-2 text-sm text-surface-500">{{ tpl.content.description }}</p>
          <div class="flex flex-wrap items-center justify-between gap-x-2 text-xs text-surface-400">
            <span>{{ tpl.stats?.targetCount ? $t('forms.submission_count_target', { count: tpl.stats.submissionCount, target: tpl.stats.targetCount }) : $t('forms.submission_count', { count: tpl.stats?.submissionCount }) }}</span>
            <span v-if="tpl.timeline?.deadline">{{ $t('forms.deadline_value', { date: formatDateTime(tpl.timeline.deadline) }) }}</span>
            <Tag v-if="isDeadlinePassed(tpl)" data-testid="form-card-closed" severity="warn" :value="$t('forms.deadline_passed')" />
          </div>
        </template>
      </Card>
    </div>

    <DashboardErrorState
      v-else-if="loadFailed"
      testid="forms-list-error-state"
      :error="loadError"
      :show-retry="true"
      @retry="loadPublishedTemplates"
    />

    <DashboardEmptyState v-else icon="pi pi-file-edit" :message="$t('forms.empty')" />

    <!-- 自分の提出一覧 -->
    <h2 class="mb-3 text-lg font-bold">{{ $t('forms.my_submissions') }}</h2>
    <FormSubmissionList
      ref="submissionListRef"
      :scope-type="scopeType"
      :scope-id="scopeId"
      @open="openSubmission"
    />

    <!-- 回答ダイアログ -->
    <FormSubmissionForm
      v-if="target"
      v-model:visible="showDialog"
      :scope-type="scopeType"
      :scope-id="scopeId"
      :template-id="target.templateId"
      :submission-id="target.submissionId"
      @saved="onSaved"
    />
  </div>
</template>
