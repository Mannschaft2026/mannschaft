<script setup lang="ts">
import { useForm } from 'vee-validate'
import { z } from 'zod'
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
  organizationId?: string | null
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

const { t } = useI18n()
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
const optionsLoading = ref(false)
const optionsError = ref(false)
let optionsRequest = 0

function resetDependentOptions() {
  createForm.value.budget_category_id = 0
  categories.value = []
}

async function loadOptions() {
  const organizationId = props.organizationId
  const request = ++optionsRequest
  if (!organizationId || isEdit.value) return
  optionsLoading.value = true
  optionsError.value = false
  try {
    const [years, availableTeams] = await Promise.all([
      api.getAllocationOptions(organizationId, 'fiscalYears'),
      api.getAllocationOptions(organizationId, 'teams'),
    ])
    if (request !== optionsRequest) return
    fiscalYears.value = years.items
    teams.value = availableTeams.items
    if (createForm.value.fiscal_year_id) await loadCategories(createForm.value.fiscal_year_id, request)
    await loadProjects(request)
  }
  catch {
    if (request === optionsRequest) optionsError.value = true
  }
  finally {
    if (request === optionsRequest) optionsLoading.value = false
  }
}

async function loadCategories(fiscalYearId: number, request = ++optionsRequest) {
  if (!props.organizationId || !fiscalYearId) return
  try {
    const response = await api.getAllocationOptions(props.organizationId, 'categories', { fiscalYearId })
    if (request === optionsRequest) categories.value = response.items
  }
  catch {
    if (request === optionsRequest) optionsError.value = true
  }
}

async function loadProjects(request = ++optionsRequest) {
  if (!props.organizationId) return
  const teamId = createForm.value.team_id
  const scope: AllocationProjectScope = projectScope.value === 'team' && teamId ? 'team' : 'organization'
  try {
    const response = await api.getAllocationOptions(props.organizationId, 'projects', {
      projectScope: scope,
      teamId: scope === 'team' ? teamId ?? undefined : undefined,
      status: projectStatus.value,
      page: projectPage.value,
      size: 20,
    })
    if (request === optionsRequest) {
      // ページ・状態を替えても、既に選んだプロジェクトを意図せず null にしない。
      const selected = projects.value.find(project => project.id === createForm.value.project_id)
      projects.value = selected && !response.items.some(project => project.id === selected.id)
        ? [selected, ...response.items]
        : response.items
      projectTotal.value = response.total
    }
  }
  catch {
    if (request === optionsRequest) optionsError.value = true
  }
}

function selectFiscalYear() {
  resetDependentOptions()
  const request = ++optionsRequest
  void loadCategories(createForm.value.fiscal_year_id, request)
  void loadProjects(request)
}

function selectTeam() {
  projectPage.value = 0
  createForm.value.project_id = null
  if (!createForm.value.team_id && projectScope.value === 'team') projectScope.value = 'organization'
  void loadProjects()
}

function changeProjectFilter() {
  projectPage.value = 0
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
      // リセット
      createForm.value = {
        team_id: null,
        project_id: null,
        fiscal_year_id: 0,
        budget_category_id: 0,
        period_start: '',
        period_end: '',
        currency: 'JPY',
        note: '',
      }
    }
  },
  { immediate: true },
)

watch(() => props.visible, (visible) => {
  if (visible) clientErrors.value = {}
  if (visible) resetForm({ values: { allocated_amount: props.allocation?.allocated_amount ?? 0 } })
  if (visible && !isEdit.value) void loadOptions()
  if (!visible && !isEdit.value) {
    ++optionsRequest
    createForm.value = { team_id: null, project_id: null, fiscal_year_id: 0, budget_category_id: 0, period_start: '', period_end: '', currency: 'JPY', note: '' }
    fiscalYears.value = []
    categories.value = []
    teams.value = []
    projects.value = []
  }
})

watch(() => props.organizationId, () => {
  ++optionsRequest
  if (!isEdit.value) {
    createForm.value = { team_id: null, project_id: null, fiscal_year_id: 0, budget_category_id: 0, period_start: '', period_end: '', currency: 'JPY', note: '' }
    fiscalYears.value = []
    categories.value = []
    teams.value = []
    projects.value = []
    projectTotal.value = 0
    if (props.visible) void loadOptions()
  }
})

/** 送信前に検出した項目別エラー（キーは作成リクエストの項目名）。 */
const clientErrors = ref<Record<string, string>>({})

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
  if (optionsLoading.value || optionsError.value || fiscalYears.value.length === 0 || categories.value.length === 0) errors.fiscal_year_id = t('shiftBudget.allocation.form.optionsRequired')
  if (!f.period_start) errors.period_start = t('shiftBudget.allocation.form.periodStartRequired')
  if (!f.period_end) errors.period_end = t('shiftBudget.allocation.form.periodEndRequired')
  else if (f.period_start && f.period_end < f.period_start) errors.period_end = t('shiftBudget.allocation.form.periodEndBeforeStart')
  clientErrors.value = errors
  return Object.keys(errors).length === 0
}

function close() {
  emit('update:visible', false)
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
    @update:visible="(v) => emit('update:visible', v)"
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
      <div v-if="optionsLoading" class="text-sm text-surface-500" data-testid="allocation-options-loading">{{ t('shiftBudget.allocation.form.optionsLoading') }}</div>
      <div v-else-if="optionsError" class="flex items-center gap-2 text-sm text-red-600" data-testid="allocation-options-error">
        {{ t('shiftBudget.allocation.form.optionsError') }}
        <Button :label="t('shiftBudget.allocation.form.retryOptions')" size="small" @click="loadOptions" />
      </div>
      <div class="grid grid-cols-2 gap-4">
        <div>
          <label for="allocation-team" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.team') }}</label>
          <select id="allocation-team" v-model="createForm.team_id" class="w-full rounded border p-2" data-testid="allocation-team" @change="selectTeam">
            <option :value="null">{{ t('shiftBudget.allocation.form.organizationScope') }}</option>
            <option v-for="team in teams" :key="team.id" :value="team.id">{{ team.name }}</option>
          </select>
          <p class="mt-1 text-xs text-surface-500">{{ t('shiftBudget.allocation.form.teamIdHint') }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.form.projectScope') }}</label>
          <select v-model="projectScope" class="w-full rounded border p-2" :disabled="!createForm.team_id" @change="changeProjectFilter">
            <option value="organization">{{ t('shiftBudget.allocation.form.organizationProjects') }}</option>
            <option value="team">{{ t('shiftBudget.allocation.form.teamProjects') }}</option>
          </select>
        </div>
      </div>

      <div class="grid grid-cols-2 gap-4">
        <div>
          <label for="allocation-fiscal-year" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.fiscalYear') }} *</label>
          <select id="allocation-fiscal-year" v-model="createForm.fiscal_year_id" class="w-full rounded border p-2" :disabled="optionsLoading" :aria-invalid="!!errorOf('fiscal_year_id')" data-testid="allocation-fiscal-year" @change="selectFiscalYear">
            <option :value="0">{{ t('shiftBudget.allocation.form.selectPlaceholder') }}</option>
            <option v-for="year in fiscalYears" :key="year.id" :value="year.id">{{ year.name }} ({{ year.startDate }} - {{ year.endDate }}){{ year.status ? ` ${year.status}` : '' }}</option>
          </select>
          <p v-if="errorOf('fiscal_year_id')" role="alert" class="mt-1 text-sm text-red-600" data-testid="allocation-error-fiscal_year_id">{{ errorOf('fiscal_year_id') }}</p>
        </div>
        <div>
          <label for="allocation-category" class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.category') }} *</label>
          <select id="allocation-category" v-model="createForm.budget_category_id" class="w-full rounded border p-2" :disabled="!createForm.fiscal_year_id || optionsLoading" :aria-invalid="!!errorOf('budget_category_id')" data-testid="allocation-category">
            <option :value="0">{{ t('shiftBudget.allocation.form.selectPlaceholder') }}</option>
            <option v-for="category in categories" :key="category.id" :value="category.id">{{ category.name }}{{ category.categoryType ? ` (${category.categoryType})` : '' }}</option>
          </select>
          <p v-if="errorOf('budget_category_id')" role="alert" class="mt-1 text-sm text-red-600" data-testid="allocation-error-budget_category_id">{{ errorOf('budget_category_id') }}</p>
        </div>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.allocation.project') }}</label>
        <div class="mb-1 flex gap-2">
          <select v-model="projectStatus" class="rounded border p-2" @change="changeProjectFilter"><option value="ACTIVE">ACTIVE</option><option value="COMPLETED">COMPLETED</option><option value="ARCHIVED">ARCHIVED</option></select>
          <Button :label="t('shiftBudget.allocation.form.previousPage')" size="small" :disabled="projectPage === 0" @click="projectPage--; loadProjects()" />
          <Button :label="t('shiftBudget.allocation.form.nextPage')" size="small" :disabled="(projectPage + 1) * 20 >= projectTotal" @click="projectPage++; loadProjects()" />
        </div>
        <select v-model="createForm.project_id" class="w-full rounded border p-2" data-testid="allocation-project">
          <option :value="null">{{ t('shiftBudget.allocation.form.noProject') }}</option>
          <option v-for="project in projects" :key="project.id" :value="project.id">{{ project.name }}{{ project.status ? ` (${project.status})` : '' }}</option>
        </select>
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
        <Button :label="t('shiftBudget.allocation.form.cancel')" severity="secondary" @click="close" />
        <Button :label="t('shiftBudget.allocation.form.save')" :disabled="saving || optionsLoading || optionsError" @click="onSubmit" />
      </div>
    </template>
  </Dialog>
</template>
