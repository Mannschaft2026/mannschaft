<script setup lang="ts">
import { useRecruitmentTemplatePage } from '~/composables/recruitment/useRecruitmentTemplatePage'
import type {
  CancellationPolicyResponse,
  RecruitmentCategoryResponse,
  RecruitmentManagementScope,
  RecruitmentTemplate,
  RecruitmentTemplateCreate,
  RecruitmentTemplateUpdate,
} from '~/types/recruitment'

const props = defineProps<{ scope: RecruitmentManagementScope; scopeId: string }>()
const api = useRecruitmentApi()
const { t } = useI18n()
const { handleApiError } = useErrorHandler()
const { success, error } = useNotification()
const confirm = useConfirm()
const { page, rows, totalRecords, templates, loading, loadError, load, changePage }
  = useRecruitmentTemplatePage(props.scope, props.scopeId)

const catalogLoading = ref(true)
const catalogError = shallowRef<unknown>(null)
const categories = shallowRef<RecruitmentCategoryResponse[]>([])
const policies = shallowRef<CancellationPolicyResponse[]>([])
const editing = ref(false)
const selected = shallowRef<RecruitmentTemplate | null>(null)
const saving = ref(false)

async function loadCatalog() {
  catalogLoading.value = true
  catalogError.value = null
  try {
    const [categoryResult, policyResult] = await Promise.all([
      api.listCategories(),
      props.scope === 'TEAM' ? api.listTeamCancellationPolicies(props.scopeId) : undefined,
    ])
    categories.value = categoryResult.data
    policies.value = policyResult?.data.filter(policy =>
      policy.isTemplatePolicy && policy.scopeType === 'TEAM' && String(policy.scopeId) === props.scopeId,
    ) ?? []
  } catch (e) {
    catalogError.value = e
  } finally {
    catalogLoading.value = false
  }
}

function open(row: RecruitmentTemplate | null) {
  selected.value = row
  editing.value = true
}

async function mutate(operation: () => Promise<unknown>, notice: string) {
  if (saving.value) return
  saving.value = true
  try {
    await operation()
    editing.value = false
    success(t(notice))
    await load()
  } catch (e) {
    const code = (e as { data?: { error?: { code?: string } } })?.data?.error?.code
    if (code === 'RECRUITMENT_302') {
      error(t('recruitment.management.invalidPolicy'))
      void loadCatalog()
    } else {
      handleApiError(e)
    }
  } finally {
    saving.value = false
  }
}

function create(body: RecruitmentTemplateCreate) {
  return mutate(() => api.createTemplate(props.scope, props.scopeId, body), 'recruitment.management.saved')
}

function update(id: number, body: RecruitmentTemplateUpdate) {
  return mutate(() => api.updateTemplate(id, body), 'recruitment.management.saved')
}

function askArchive(row: RecruitmentTemplate) {
  const id = row.id
  if (id == null) return
  confirm.require({
    message: t('recruitment.management.archiveTemplate'),
    acceptLabel: t('recruitment.action.archive'),
    rejectLabel: t('recruitment.action.cancel'),
    accept: () => mutate(() => api.archiveTemplate(id), 'recruitment.management.archived'),
  })
}

function loadPage() {
  void load()
  void loadCatalog()
}

onMounted(loadPage)
</script>

<template>
  <div class="space-y-4">
    <PageLoading v-if="loading || catalogLoading" />
    <DashboardErrorState v-else-if="loadError || catalogError" :error="loadError || catalogError" @retry="loadPage" />
    <template v-else>
      <Button :label="t('recruitment.management.newTemplate')" icon="pi pi-plus" :disabled="saving || editing" @click="open(null)" />
      <DashboardEmptyState v-if="!templates.length" icon="pi pi-list" :message="t('recruitment.management.noTemplates')" />
      <ul v-else class="space-y-2">
        <li v-for="row in templates" :key="row.id">
          <SectionCard>
            <div class="flex flex-wrap items-start justify-between gap-3">
              <div class="min-w-0">
                <p class="break-words font-semibold">{{ row.content?.templateName }}</p>
                <p class="break-words text-sm text-surface-600 dark:text-surface-300">{{ row.content?.title }}</p>
              </div>
              <div class="flex flex-wrap gap-2">
                <Button :label="t('recruitment.action.edit')" outlined :disabled="saving || editing" @click="open(row)" />
                <Button :label="t('recruitment.action.archive')" severity="danger" outlined :disabled="saving || editing" @click="askArchive(row)" />
              </div>
            </div>
          </SectionCard>
        </li>
      </ul>
      <Paginator v-if="totalRecords > rows" :first="page * rows" :rows="rows" :total-records="totalRecords" @page="changePage" />
    </template>

    <SectionCard v-if="editing">
      <RecruitmentTemplateEditor
        :row="selected"
        :categories="categories"
        :policies="policies"
        :scope="scope"
        :saving="saving"
        @create="create"
        @update="update"
        @cancel="editing = false"
      />
    </SectionCard>
  </div>
</template>
