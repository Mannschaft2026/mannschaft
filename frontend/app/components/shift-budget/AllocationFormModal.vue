<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import { useForm } from 'vee-validate'
import { z } from 'zod'
import { parseApiError } from '~/utils/apiError'
import type {
  AllocationCreateRequest,
  AllocationOption,
  AllocationOptionStatus,
  AllocationProjectScope,
  AllocationResponse,
  AllocationUpdateRequest,
} from '~/types/shiftBudget'

/**
 * F08.7 シフト予算割当 作成・編集モーダル（Phase 10-γ）。
 *
 * <p>モード:</p>
 * <ul>
 *   <li>{@code allocation} 未指定 → 新規作成（POST /allocations）</li>
 *   <li>{@code allocation} 指定 → 編集（PUT /allocations/{id}、楽観ロック）</li>
 * </ul>
 *
 * <p>編集モードでは設計書 §6.2.1 に従い {@code allocated_amount} と {@code note} のみ更新可。
 * 期間・スコープ・費目の変更は不可（変更したい場合は新規作成を促す運用）。</p>
 */
interface Props {
  visible: boolean
  organizationId?: number | null
  saving?: boolean
  /** 編集対象（未指定=新規作成モード）*/
  allocation?: AllocationResponse | null
  /** 保存 API が返した項目別エラー（400 の fieldErrors。キーは BE の camelCase）。 */
  fieldErrors?: Record<string, string>
  /** 項目に紐づかない保存エラー（BE の message。重複作成 SHIFT_BUDGET_011 など）。 */
  formError?: string
}

interface Emits {
  (e: 'update:visible', value: boolean): void
  (e: 'submit-create', payload: AllocationCreateRequest): void
  (e: 'submit-update', payload: { id: number; request: AllocationUpdateRequest }): void
}

const props = withDefaults(defineProps<Props>(), {
  allocation: null,
  organizationId: null,
  saving: false,
  fieldErrors: () => ({}),
  formError: '',
})
const emit = defineEmits<Emits>()

const { t, locale } = useI18n()
const api = useShiftBudgetApi()

const isEdit = computed(() => props.allocation !== null && props.allocation !== undefined)

const amountSchema = z.number().finite().nonnegative()
const { errors, defineField, handleSubmit, resetForm } = useForm<{ allocated_amount: number | null }>({
  initialValues: { allocated_amount: 0 },
  validationSchema: {
    allocated_amount: (value: unknown) => amountSchema.safeParse(value).success
      || t('shiftBudget.allocation.form.amountHint'),
  },
})
const [allocatedAmount] = defineField('allocated_amount')

// 作成フォーム
const createForm = ref<Omit<AllocationCreateRequest, 'allocated_amount'>>({
  team_id: null,
  project_id: null,
  fiscal_year_id: 0,
  budget_category_id: 0,
  period_start: '',
  period_end: '',
  currency: 'JPY',
  note: '',
})
const fiscalYears = ref<AllocationOption[]>([])
const categories = ref<AllocationOption[]>([])
const teams = ref<AllocationOption[]>([])
const projects = ref<AllocationOption[]>([])
const projectTotal = ref(0)
const projectPage = ref(0)
const projectStatus = ref<AllocationOptionStatus>('ACTIVE')
const projectScope = ref<AllocationProjectScope>('organization')
const fiscalLoading = ref(false)
const fiscalError = ref(false)
const teamLoading = ref(false)
const teamError = ref(false)
const categoryLoading = ref(false)
const categoryError = ref(false)
const projectLoading = ref(false)
const projectError = ref(false)
const fiscalForbidden = ref(false)
const teamForbidden = ref(false)
const categoryForbidden = ref(false)
const projectForbidden = ref(false)
/** 送信前に検出した項目別エラー（キーは作成リクエストの項目名）。 */
const clientErrors = ref<Record<string, string>>({})
let fiscalRequest = 0
let teamRequest = 0
let categoryRequest = 0
let projectRequest = 0

function invalidateOptions() {
  fiscalRequest++
  teamRequest++
  categoryRequest++
  projectRequest++
}

function resetCreateState() {
  invalidateOptions()
  createForm.value = { team_id: null, project_id: null, fiscal_year_id: 0, budget_category_id: 0, period_start: '', period_end: '', currency: 'JPY', note: '' }
  fiscalYears.value = []
  categories.value = []
  teams.value = []
  projects.value = []
  projectPage.value = 0
  projectStatus.value = 'ACTIVE'
  projectScope.value = 'organization'
  projectTotal.value = 0
  fiscalLoading.value = false
  teamLoading.value = false
  categoryLoading.value = false
  projectLoading.value = false
  fiscalError.value = false
  teamError.value = false
  categoryError.value = false
  projectError.value = false
  fiscalForbidden.value = false
  teamForbidden.value = false
  categoryForbidden.value = false
  projectForbidden.value = false
  clientErrors.value = {}
  resetForm({ values: { allocated_amount: 0 } })
}

function resetDependentOptions() {
  categoryRequest++
  createForm.value.budget_category_id = 0
  categories.value = []
  categoryLoading.value = false
  categoryError.value = false
}

function categoryLabel(category: AllocationOption): string {
  const byId = new Map(categories.value.map(item => [item.id, item]))
  const names: string[] = []
  const seen = new Set<number>()
  let current: AllocationOption | undefined = category
  while (current && !seen.has(current.id)) {
    seen.add(current.id)
    names.unshift(current.name)
    current = current.parentId == null ? undefined : byId.get(current.parentId)
  }
  const type = category.categoryType ? ` (${t(`shiftBudget.allocation.categoryType.${category.categoryType}`)})` : ''
  return `${names.join(' / ')}${type}`
}

async function loadFiscalYears() {
  const organizationId = props.organizationId
  const request = ++fiscalRequest
  if (!organizationId || isEdit.value) return
  fiscalLoading.value = true
  fiscalError.value = false
  fiscalForbidden.value = false
  try {
    const years = await api.getAllocationOptions(organizationId, 'fiscalYears')
    if (request !== fiscalRequest) return
    fiscalYears.value = years.items
  }
  catch (error) {
    if (request === fiscalRequest) {
      fiscalForbidden.value = parseApiError(error).status === 403
      fiscalError.value = !fiscalForbidden.value
      if (fiscalForbidden.value) {
        fiscalYears.value = []
        createForm.value.fiscal_year_id = 0
        resetDependentOptions()
      }
    }
  }
  finally {
    if (request === fiscalRequest) fiscalLoading.value = false
  }
}

async function loadTeams() {
  const organizationId = props.organizationId
  const request = ++teamRequest
  if (!organizationId || isEdit.value) return
  teamLoading.value = true
  teamError.value = false
  teamForbidden.value = false
  try {
    const response = await api.getAllocationOptions(organizationId, 'teams')
    if (request === teamRequest) teams.value = response.items
  }
  catch (error) {
    if (request === teamRequest) {
      teamForbidden.value = parseApiError(error).status === 403
      teamError.value = !teamForbidden.value
      if (teamForbidden.value) {
        teams.value = []
        createForm.value.team_id = null
        createForm.value.project_id = null
        projectScope.value = 'organization'
      }
    }
  }
  finally { if (request === teamRequest) teamLoading.value = false }
}

async function loadCategories(fiscalYearId: number) {
  const organizationId = props.organizationId
  const request = ++categoryRequest
  if (!organizationId || !fiscalYearId) return
  categoryLoading.value = true
  categoryError.value = false
  categoryForbidden.value = false
  try {
    const response = await api.getAllocationOptions(organizationId, 'categories', { fiscalYearId })
    if (request === categoryRequest) categories.value = response.items
  }
  catch (error) {
    if (request === categoryRequest) {
      categoryForbidden.value = parseApiError(error).status === 403
      categoryError.value = !categoryForbidden.value
      if (categoryForbidden.value) {
        categories.value = []
        createForm.value.budget_category_id = 0
      }
    }
  }
  finally { if (request === categoryRequest) categoryLoading.value = false }
}

async function loadProjects() {
  const organizationId = props.organizationId
  const request = ++projectRequest
  if (!organizationId) return
  const teamId = createForm.value.team_id
  const scope: AllocationProjectScope = projectScope.value === 'team' && teamId ? 'team' : 'organization'
  projectLoading.value = true
  projectError.value = false
  projectForbidden.value = false
  try {
    const response = await api.getAllocationOptions(organizationId, 'projects', {
      projectScope: scope,
      teamId: scope === 'team' ? teamId ?? undefined : undefined,
      status: projectStatus.value,
      page: projectPage.value,
      size: 20,
    })
    if (request === projectRequest) {
      // ページ・状態を替えても、既に選んだプロジェクトを意図せず null にしない。
      const selected = projects.value.find(project => project.id === createForm.value.project_id)
      projects.value = selected && !response.items.some(project => project.id === selected.id)
        ? [selected, ...response.items]
        : response.items
      projectTotal.value = response.total
    }
  }
  catch (error) {
    if (request === projectRequest) {
      projectForbidden.value = parseApiError(error).status === 403
      projectError.value = !projectForbidden.value
      if (projectForbidden.value) {
        projects.value = []
        projectTotal.value = 0
        createForm.value.project_id = null
      }
    }
  }
  finally { if (request === projectRequest) projectLoading.value = false }
}

function loadOptions() {
  void loadFiscalYears()
  void loadTeams()
  void loadProjects()
}

function selectFiscalYear() {
  resetDependentOptions()
  void loadCategories(createForm.value.fiscal_year_id)
}

function selectTeam() {
  projectPage.value = 0
  createForm.value.project_id = null
  if (!createForm.value.team_id && projectScope.value === 'team') projectScope.value = 'organization'
  void loadProjects()
}

function changeProjectFilter() {
  projectPage.value = 0
  createForm.value.project_id = null
  void loadProjects()
}

// 更新フォーム
const updateForm = ref<Omit<AllocationUpdateRequest, 'allocated_amount'>>({
  note: '',
  version: 0,
})

watch(
  () => props.allocation,
  (a) => {
    resetForm({ values: { allocated_amount: a?.allocated_amount ?? 0 } })
    if (a) {
      updateForm.value = {
        note: a.note ?? '',
        version: a.version,
      }
    }
    else {
      resetCreateState()
    }
  },
  { immediate: true },
)

watch(() => props.visible, (visible) => {
  if (visible) clientErrors.value = {}
  if (visible) resetForm({ values: { allocated_amount: props.allocation?.allocated_amount ?? 0 } })
  if (visible && !isEdit.value) loadOptions()
  if (!visible && !isEdit.value) resetCreateState()
}, { immediate: true })

watch(() => props.organizationId, () => {
  if (!isEdit.value) {
    resetCreateState()
    if (props.visible) loadOptions()
  }
})

/** BE の fieldErrors は camelCase。リクエスト項目名(snake_case)へ対応づける。 */
const serverFieldKey: Record<string, string> = {
  team_id: 'teamId',
  project_id: 'projectId',
  fiscal_year_id: 'fiscalYearId',
  budget_category_id: 'budgetCategoryId',
  period_start: 'periodStart',
  period_end: 'periodEnd',
}

function errorOf(field: string): string | undefined {
  return clientErrors.value[field]
    ?? props.fieldErrors?.[serverFieldKey[field] ?? field]
    ?? props.fieldErrors?.[field]
}

/** 作成モードの必須項目検証。BE が 400 を返す前に弾く。 */
function validateCreate(): boolean {
  const f = createForm.value
  const errors: Record<string, string> = {}
  if (!f.fiscal_year_id || f.fiscal_year_id < 1) errors.fiscal_year_id = t('shiftBudget.allocation.form.fiscalYearRequired')
  if (!f.budget_category_id || f.budget_category_id < 1) errors.budget_category_id = t('shiftBudget.allocation.form.categoryRequired')
  if (f.fiscal_year_id && !fiscalYears.value.some(year => year.id === f.fiscal_year_id)) errors.fiscal_year_id = t('shiftBudget.allocation.form.optionsRequired')
  if (f.budget_category_id && !categories.value.some(category => category.id === f.budget_category_id)) errors.budget_category_id = t('shiftBudget.allocation.form.optionsRequired')
  if (f.team_id && !teams.value.some(team => team.id === f.team_id)) errors.team_id = t('shiftBudget.allocation.form.optionsRequired')
  if (f.project_id && !projects.value.some(project => project.id === f.project_id)) errors.project_id = t('shiftBudget.allocation.form.optionsRequired')
  if (fiscalLoading.value || fiscalError.value || categoryLoading.value || categoryError.value || fiscalYears.value.length === 0 || categories.value.length === 0) errors.fiscal_year_id = t('shiftBudget.allocation.form.optionsRequired')
  if (!f.period_start) errors.period_start = t('shiftBudget.allocation.form.periodStartRequired')
  if (!f.period_end) errors.period_end = t('shiftBudget.allocation.form.periodEndRequired')
  else if (f.period_start && f.period_end < f.period_start) errors.period_end = t('shiftBudget.allocation.form.periodEndBeforeStart')
  clientErrors.value = errors
  return Object.keys(errors).length === 0
}

function close() {
  if (props.saving) return
  emit('update:visible', false)
}

function onDialogVisible(value: boolean) {
  if (!value && props.saving) return
  emit('update:visible', value)
}

const onSubmit = handleSubmit((values) => {
  if (props.saving) return
  // Zodで負数・空・非有限値を拒否した値だけをAPIのnumber契約へ戻す。
  const amount = values.allocated_amount
  if (typeof amount !== 'number') return
  if (isEdit.value && props.allocation) {
    emit('submit-update', { id: props.allocation.id, request: { ...updateForm.value, allocated_amount: amount } })
  }
  else {
    if (!validateCreate()) return
    emit('submit-create', { ...createForm.value, allocated_amount: amount })
  }
})
</script>

<template>
  <Dialog
    :visible="visible"
    :header="isEdit ? t('shiftBudget.allocation.edit') : t('shiftBudget.allocation.create')"
    :style="{ width: '600px' }"
    modal
    @update:visible="onDialogVisible"
  >
    <!-- 編集モード -->
    <div v-if="isEdit && allocation" class="flex flex-col gap-4">
      <div class="rounded border border-surface-300 bg-surface-50 p-3 text-sm dark:border-surface-700 dark:bg-surface-800">
        <p>
          <span class="font-medium">{{ t('shiftBudget.allocation.id') }}:</span>
          {{ allocation.id }}
        </p>
        <p>
          <span class="font-medium">{{ t('shiftBudget.allocation.period') }}:</span>
          {{ allocation.period_start }} 〜 {{ allocation.period_end }}
        </p>
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.amount') }}</label>
        <!-- min=0はPrimeVueが打鍵した負号だけを黙殺するため使わず、検証で保存を拒否する。 -->
        <InputNumber v-model="allocatedAmount" mode="decimal" :invalid="!!errors.allocated_amount" class="w-full" />
        <p v-if="errors.allocated_amount" role="alert" class="mt-1 text-sm text-red-600">{{ errors.allocated_amount }}</p>
        <p class="mt-1 text-xs text-surface-500">{{ t('shiftBudget.allocation.form.amountHint') }}</p>
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.note') }}</label>
        <Textarea v-model="updateForm.note" rows="3" class="w-full" :maxlength="500" />
      </div>
    </div>

    <!-- 新規作成モード -->
    <div v-else class="flex flex-col gap-4">
      <div v-if="fiscalLoading || teamLoading" class="text-sm text-surface-500" data-testid="allocation-options-loading">{{ t('shiftBudget.allocation.form.optionsLoading') }}</div>
      <div class="grid grid-cols-2 gap-4">
        <div>
          <label for="allocation-team" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.team') }}</label>
          <select id="allocation-team" v-model="createForm.team_id" class="w-full rounded border p-2" :disabled="teamLoading || teamError || teamForbidden" :aria-invalid="!!errorOf('team_id')" data-testid="allocation-team" @change="selectTeam">
            <option :value="null">{{ t('shiftBudget.allocation.form.organizationScope') }}</option>
            <option v-for="team in teams" :key="team.id" :value="team.id">{{ team.name }}</option>
          </select>
          <p v-if="teamForbidden" class="mt-1 text-sm text-red-600">{{ t('loadErrorState.states.forbidden.message') }}</p>
          <p v-else-if="teamError" class="mt-1 text-sm text-red-600">{{ t('shiftBudget.allocation.form.optionsError') }} <button type="button" class="underline" @click="loadTeams">{{ t('shiftBudget.allocation.form.retryOptions') }}</button></p>
          <p class="mt-1 text-xs text-surface-500">{{ t('shiftBudget.allocation.form.teamIdHint') }}</p>
        </div>
        <div>
          <label for="allocation-project-scope" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.form.projectScope') }}</label>
          <select id="allocation-project-scope" v-model="projectScope" class="w-full rounded border p-2" :disabled="!createForm.team_id" @change="changeProjectFilter">
            <option value="organization">{{ t('shiftBudget.allocation.form.organizationProjects') }}</option>
            <option value="team">{{ t('shiftBudget.allocation.form.teamProjects') }}</option>
          </select>
        </div>
      </div>

      <div class="grid grid-cols-2 gap-4">
        <div>
          <label for="allocation-fiscal-year" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.fiscalYear') }} *</label>
          <select id="allocation-fiscal-year" v-model="createForm.fiscal_year_id" class="w-full rounded border p-2" :disabled="fiscalLoading || fiscalError || fiscalForbidden" :aria-invalid="!!errorOf('fiscal_year_id')" data-testid="allocation-fiscal-year" @change="selectFiscalYear">
            <option :value="0">{{ t('shiftBudget.allocation.form.selectPlaceholder') }}</option>
            <option v-for="year in fiscalYears" :key="year.id" :value="year.id">{{ year.name }} ({{ formatNumericLocalDate(year.startDate, locale) }} - {{ formatNumericLocalDate(year.endDate, locale) }}){{ year.status ? ` ${t(`shiftBudget.allocation.fiscalYearStatus.${year.status}`)}` : '' }}</option>
          </select>
          <p v-if="fiscalForbidden" class="mt-1 text-sm text-red-600">{{ t('loadErrorState.states.forbidden.message') }}</p>
          <p v-else-if="fiscalError" class="mt-1 text-sm text-red-600">{{ t('shiftBudget.allocation.form.optionsError') }} <button type="button" class="underline" @click="loadFiscalYears">{{ t('shiftBudget.allocation.form.retryOptions') }}</button></p>
          <p v-else-if="!fiscalLoading && fiscalYears.length === 0" class="mt-1 text-sm text-surface-500">{{ t('shiftBudget.allocation.form.noFiscalYears') }}</p>
          <p v-if="errorOf('fiscal_year_id')" role="alert" class="mt-1 text-sm text-red-600" data-testid="allocation-error-fiscal_year_id">{{ errorOf('fiscal_year_id') }}</p>
        </div>
        <div>
          <label for="allocation-category" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.category') }} *</label>
          <select id="allocation-category" v-model="createForm.budget_category_id" class="w-full rounded border p-2" :disabled="!createForm.fiscal_year_id || categoryLoading || categoryError || categoryForbidden" :aria-invalid="!!errorOf('budget_category_id')" data-testid="allocation-category">
            <option :value="0">{{ t('shiftBudget.allocation.form.selectPlaceholder') }}</option>
            <option v-for="category in categories" :key="category.id" :value="category.id">{{ categoryLabel(category) }}</option>
          </select>
          <p v-if="categoryForbidden" class="mt-1 text-sm text-red-600">{{ t('loadErrorState.states.forbidden.message') }}</p>
          <p v-else-if="categoryError" class="mt-1 text-sm text-red-600">{{ t('shiftBudget.allocation.form.optionsError') }} <button type="button" class="underline" @click="loadCategories(createForm.fiscal_year_id)">{{ t('shiftBudget.allocation.form.retryOptions') }}</button></p>
          <p v-else-if="createForm.fiscal_year_id && !categoryLoading && categories.length === 0" class="mt-1 text-sm text-surface-500">{{ t('shiftBudget.allocation.form.noCategories') }}</p>
          <p v-if="errorOf('budget_category_id')" role="alert" class="mt-1 text-sm text-red-600" data-testid="allocation-error-budget_category_id">{{ errorOf('budget_category_id') }}</p>
        </div>
      </div>

      <div>
        <label for="allocation-project" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.project') }}</label>
        <div class="mb-1 flex gap-2">
          <label for="allocation-project-status" class="sr-only">{{ t('shiftBudget.allocation.status') }}</label>
          <select id="allocation-project-status" v-model="projectStatus" class="rounded border p-2" @change="changeProjectFilter"><option value="ACTIVE">{{ t('shiftBudget.allocation.optionStatus.ACTIVE') }}</option><option value="COMPLETED">{{ t('shiftBudget.allocation.optionStatus.COMPLETED') }}</option><option value="ARCHIVED">{{ t('shiftBudget.allocation.optionStatus.ARCHIVED') }}</option></select>
          <Button :label="t('shiftBudget.allocation.form.previousPage')" size="small" :disabled="projectPage === 0" @click="projectPage--; loadProjects()" />
          <Button :label="t('shiftBudget.allocation.form.nextPage')" size="small" :disabled="(projectPage + 1) * 20 >= projectTotal" @click="projectPage++; loadProjects()" />
        </div>
        <select id="allocation-project" v-model="createForm.project_id" class="w-full rounded border p-2" :disabled="projectLoading || projectError || projectForbidden" :aria-invalid="!!errorOf('project_id')" data-testid="allocation-project">
          <option :value="null">{{ t('shiftBudget.allocation.form.noProject') }}</option>
          <option v-for="project in projects" :key="project.id" :value="project.id">{{ project.name }}{{ project.status ? ` (${t(`shiftBudget.allocation.optionStatus.${project.status}`)})` : '' }}</option>
        </select>
        <p v-if="projectForbidden" class="mt-1 text-sm text-red-600">{{ t('loadErrorState.states.forbidden.message') }}</p>
        <p v-else-if="projectError" class="mt-1 text-sm text-red-600">{{ t('shiftBudget.allocation.form.optionsError') }} <button type="button" class="underline" @click="loadProjects">{{ t('shiftBudget.allocation.form.retryOptions') }}</button></p>
        <p v-else-if="!projectLoading && projects.length === 0" class="mt-1 text-sm text-surface-500">{{ t('shiftBudget.allocation.form.noProjects') }}</p>
      </div>

      <div class="grid grid-cols-2 gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.form.periodStart') }} *</label>
          <InputText v-model="createForm.period_start" type="date" class="w-full" :invalid="!!errorOf('period_start')" />
          <p v-if="errorOf('period_start')" role="alert" class="mt-1 text-sm text-red-600" data-testid="allocation-error-period_start">{{ errorOf('period_start') }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.form.periodEnd') }} *</label>
          <InputText v-model="createForm.period_end" type="date" class="w-full" :invalid="!!errorOf('period_end')" />
          <p v-if="errorOf('period_end')" role="alert" class="mt-1 text-sm text-red-600" data-testid="allocation-error-period_end">{{ errorOf('period_end') }}</p>
        </div>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.amount') }} *</label>
        <InputNumber v-model="allocatedAmount" mode="decimal" :invalid="!!errors.allocated_amount" class="w-full" />
        <p v-if="errors.allocated_amount" role="alert" class="mt-1 text-sm text-red-600">{{ errors.allocated_amount }}</p>
        <p class="mt-1 text-xs text-surface-500">{{ t('shiftBudget.allocation.form.amountHint') }}</p>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.currency') }}</label>
        <InputText v-model="createForm.currency" maxlength="3" class="w-full" />
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.note') }}</label>
        <Textarea v-model="createForm.note" rows="3" class="w-full" :maxlength="500" />
      </div>
    </div>

    <p v-if="formError" role="alert" class="mt-4 text-sm text-red-600" data-testid="allocation-form-error">{{ formError }}</p>

    <template #footer>
      <div class="flex justify-end gap-2">
        <Button :label="t('shiftBudget.allocation.form.cancel')" severity="secondary" :disabled="saving" @click="close" />
        <Button :label="t('shiftBudget.allocation.form.save')" :disabled="saving || (!isEdit && (fiscalLoading || fiscalError || fiscalForbidden || categoryLoading || categoryError || categoryForbidden || fiscalYears.length === 0 || categories.length === 0))" @click="onSubmit" />
      </div>
    </template>
  </Dialog>
</template>
