<script setup lang="ts">
import type { FormSubmissionResponse, FormTemplateResponse } from '~/types/form'

/** 1つのテンプレートの提出一覧と詳細。呼ぶ側で管理者だと確かめてから描く。 */
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: number
  /** URL の値。正の整数でなければ「見つからない」を出す。 */
  templateParam: string
}>()

const formApi = useFormApi()
const { handleApiError } = useErrorHandler()

const templateId = computed(() => {
  const id = /^\d+$/.test(props.templateParam) ? Number(props.templateParam) : 0
  return Number.isSafeInteger(id) && id > 0 ? id : null
})
const template = shallowRef<FormTemplateResponse | null>(null)
const loadError = shallowRef<unknown>(null)
const listRef = ref<{ refresh: () => Promise<void> } | null>(null)
const detailId = ref<number | null>(null)
const detailVisible = ref(false)
let generation = 0

async function load() {
  const id = templateId.value
  const request = ++generation
  template.value = null
  loadError.value = null
  detailVisible.value = false
  if (id === null) return
  try {
    const res = await formApi.getTemplate(props.scopeType, props.scopeId, id)
    if (request === generation) template.value = res.data
  } catch (error) {
    if (request !== generation) return
    loadError.value = error
    handleApiError(error, 'form-submission-template')
  }
}

function onView(submission: FormSubmissionResponse) {
  detailId.value = submission.id
  detailVisible.value = true
}

watch(templateId, load, { immediate: true })
</script>

<template>
  <DashboardErrorState v-if="templateId === null" kind="notFoundOrForbidden" />
  <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
  <PageLoading v-else-if="!template" />
  <div v-else>
    <h2 class="mb-3 break-words text-lg font-semibold">
      {{ $t('forms.submission.list_title', { name: template.content?.name ?? '' }) }}
    </h2>
    <FormSubmissionList
      ref="listRef"
      :scope-type="scopeType"
      :scope-id="scopeId"
      :template-id="templateId"
      @view="onView"
    />
    <FormSubmissionDetailDialog
      v-if="detailVisible"
      v-model:visible="detailVisible"
      :scope-type="scopeType"
      :scope-id="scopeId"
      :template="template"
      :submission-id="detailId"
      @changed="listRef?.refresh()"
    />
  </div>
</template>
