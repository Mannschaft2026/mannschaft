<script setup lang="ts">
import {
  MAINTENANCE_MODES,
  type MaintenanceMode,
  type MaintenanceScheduleResponse,
} from '~/types/system-admin'
import type { MaintenanceStatus } from '~/utils/maintenance'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t, te } = useI18n()
const systemAdminApi = useSystemAdminApi()
const confirm = useConfirm()
const { success, error: notifyError } = useNotification()
const { handleApiError } = useErrorHandler()
const { captureQuiet } = useErrorReport()
const { formatDateTime, toLocalInputValue, buildOffsetDateTimeFromLocalInput } = useDatetime()

const emptyForm = () => ({
  title: '',
  message: '',
  mode: 'MAINTENANCE' as MaintenanceMode,
  startsAt: '',
  endsAt: '',
})

const loading = ref(true)
const loadError = shallowRef<unknown>()
// 一度も取得できていない一覧を「予定がありません」と見せないため、取得できるまで undefined にする
const items = ref<MaintenanceScheduleResponse[]>()
type RowAction = 'activate' | 'complete' | 'delete'
const running = reactive(new Map<number, RowAction>())
const DOUBLE_CLICK_MS = 500
const showDialog = ref(false)
const editingItem = ref<MaintenanceScheduleResponse | null>(null)
const form = ref(emptyForm())
const saving = ref(false)
// 欄のエラーは、一度送ろうとしてから出す
const submitted = ref(false)

const modeOptions = computed(() => MAINTENANCE_MODES.map((value) => ({
  label: modeLabel(value),
  value,
  description: t(`admin_platform.maintenance.mode_${value.toLowerCase()}_description`),
})))
const selectedModeDescription = computed(
  () => modeOptions.value.find((option) => option.value === form.value.mode)?.description,
)
const modeOptionDescriptionId = (value: string) => `maintenance-mode-option-${value.toLowerCase()}-description`
// 選択肢の読み上げ名は PrimeVue が label で固定するので、説明は aria-describedby で結ぶ
const modeSelectPt = computed(() => ({
  label: { 'aria-describedby': selectedModeDescription.value ? 'maintenance-mode-description' : undefined },
  option: ({ context }: { context: { option: { value: string } } }) => ({
    'aria-describedby': modeOptionDescriptionId(context.option.value),
  }),
}))

// BE が知らない値を返したときは生の値を出す
function modeLabel(mode: string) {
  const key = `admin_platform.maintenance.mode_${mode.toLowerCase()}`
  return te(key) ? t(key) : mode
}

function statusLabel(status: string) {
  const key = `admin_platform.maintenance.status_${status.toLowerCase()}`
  return te(key) ? t(key) : status
}

/** 欄の日時を送る形にする。空なら ''、夏時間の開始で存在しない時刻なら null。 */
function toInstant(value: string, original?: string): string | null {
  if (!value) return ''
  // 直していない日時は元の値を返す（秒と、夏時間終了で重複する時刻のどちら側かは欄の値から戻せない）
  if (original && value === toLocalInputValue(original)) return original
  return buildOffsetDateTimeFromLocalInput(value)
}

const startsAt = computed(() => toInstant(form.value.startsAt, editingItem.value?.startsAt))
const endsAt = computed(() => toInstant(form.value.endsAt, editingItem.value?.endsAt))

const errors = computed(() => {
  const required = (field: string) =>
    t('admin_platform.maintenance.error_required', { field: t(`admin_platform.maintenance.${field}`) })
  const nonexistent = t('admin_platform.maintenance.error_nonexistent_time')
  const found: { title?: string; startsAt?: string; endsAt?: string } = {}
  if (!form.value.title.trim()) found.title = required('field_title')
  if (startsAt.value === null) found.startsAt = nonexistent
  else if (!startsAt.value) found.startsAt = required('field_starts_at')
  if (endsAt.value === null) found.endsAt = nonexistent
  else if (!endsAt.value) found.endsAt = required('field_ends_at')
  else if (startsAt.value && Date.parse(startsAt.value) >= Date.parse(endsAt.value)) {
    found.endsAt = t('admin_platform.maintenance.error_period')
  }
  return found
})
const shownErrors = computed(() => (submitted.value ? errors.value : {}))

let loadSeq = 0

// 現在の稼働モード。取得できるまで undefined にする（分からないのに「通常」と見せない）
const currentMode = ref<string>()
const modeError = shallowRef<unknown>()
const switching = ref(false)
const SWITCH_TARGETS = ['NORMAL', 'READ_ONLY', 'MAINTENANCE'] as const
type SwitchTarget = (typeof SWITCH_TARGETS)[number]
let modeSeq = 0

async function loadMode() {
  const seq = ++modeSeq
  try {
    const res = await systemAdminApi.getMaintenanceMode()
    if (!res?.data?.mode) throw new Error('maintenance mode response is empty')
    if (seq !== modeSeq) return
    currentMode.value = res.data.mode
    modeError.value = undefined
  } catch (e) {
    captureQuiet(e, { context: 'admin-maintenance-mode-load' })
    if (seq === modeSeq) modeError.value = e
  }
}

function impactOf(mode: string) {
  return t(`admin_platform.maintenance.switch_confirm_${mode.toLowerCase()}`)
}

/** 即時切替は、通常へ戻すときも含めて必ず確認する。 */
function requestSwitch(mode: SwitchTarget) {
  let accepted = false
  confirm.require({
    header: t('dialog.confirm_title'),
    message: impactOf(mode),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t(`admin_platform.maintenance.switch_${mode.toLowerCase()}`),
    rejectLabel: t('button.cancel'),
    acceptProps: { severity: 'danger' },
    rejectProps: { severity: 'secondary', outlined: true },
    // Enter の連打で切り替わらないよう、初期フォーカスは取消側に置く
    defaultFocus: 'reject',
    accept: () => {
      if (accepted) return
      accepted = true
      void switchMode(mode)
    },
  })
}

async function switchMode(mode: SwitchTarget) {
  if (switching.value) return
  switching.value = true
  try {
    await systemAdminApi.updateMaintenanceMode({ mode })
    success(t('admin_platform.maintenance.switched'))
    requestMaintenanceStatusRefresh(mode)
  } catch (e) {
    handleApiError(e, 'admin-maintenance-switch', t('admin_platform.maintenance.switch_failed'))
  }
  // 通常へ戻すと実施中の予定も完了になるため、一覧も取り直す
  await Promise.all([loadMode(), load()])
  switching.value = false
}

/** 409 の理由は、画面の言語の文言で示す。 */
function conflictMessage(code: string | undefined) {
  if (code === 'ADMIN_012') return t('admin_platform.maintenance.error_overlap')
  if (code === 'ADMIN_013') return t('admin_platform.maintenance.error_start_conflict')
  return null
}
function showError(e: unknown, context: string, fallback: string) {
  const code = (e as { data?: { error?: { code?: string } } } | null)?.data?.error?.code
  const conflict = conflictMessage(code)
  if (conflict === null) {
    handleApiError(e, context, fallback)
    return
  }
  captureQuiet(e, { context })
  notifyError(t('dialog.error'), conflict)
}

/** 一覧を取り直す。失敗しても手元の一覧は消さず、取得失敗として示す。 */
async function load() {
  const seq = ++loadSeq
  loading.value = true
  try {
    const res = await systemAdminApi.getMaintenanceSchedules()
    // 続けて操作したとき、先に始めた取得の古い応答で上書きしない
    if (seq !== loadSeq) return
    items.value = res.data
    loadError.value = undefined
  } catch (e) {
    captureQuiet(e, { context: 'admin-maintenance-load' })
    if (seq === loadSeq) loadError.value = e
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = emptyForm()
  submitted.value = false
  showDialog.value = true
}

function openEdit(item: MaintenanceScheduleResponse) {
  editingItem.value = item
  form.value = {
    title: item.title,
    message: item.message,
    mode: item.mode,
    startsAt: toLocalInputValue(item.startsAt),
    endsAt: toLocalInputValue(item.endsAt),
  }
  submitted.value = false
  showDialog.value = true
}

async function save() {
  // 閉じる途中のダイアログでもう一度押されても送らない
  if (saving.value || !showDialog.value) return
  submitted.value = true
  if (Object.keys(errors.value).length > 0 || !startsAt.value || !endsAt.value) return
  const body = { ...form.value, startsAt: startsAt.value, endsAt: endsAt.value }
  saving.value = true
  try {
    if (editingItem.value) {
      await systemAdminApi.updateMaintenanceSchedule(editingItem.value.id, body)
      success(t('admin_platform.maintenance.updated'))
    } else {
      await systemAdminApi.createMaintenanceSchedule(body)
      success(t('admin_platform.maintenance.created'))
    }
    showDialog.value = false
  } catch (e) {
    showError(e, 'admin-maintenance-save', t('admin_platform.maintenance.save_failed'))
    // 新規作成が断られても一覧は古くならない
    if (!editingItem.value) return
  } finally {
    saving.value = false
  }
  await load()
}

/**
 * 一覧の行の操作。送信から一覧の取り直しまで、同じ予定への次の操作を受け付けない。
 * 断られたときも、他の画面で状態が変わっていることがあるため一覧を取り直す。
 */
async function runRowAction(
  id: number,
  action: RowAction,
  send: (id: number) => Promise<unknown>,
  messages: { done: string; failed: string },
) {
  if (running.has(id)) return
  running.set(id, action)
  try {
    await send(id)
    success(t(`admin_platform.maintenance.${messages.done}`))
  } catch (e) {
    showError(e, `admin-maintenance-${action}`, t(`admin_platform.maintenance.${messages.failed}`))
  }
  // 「開始」が済むと同じ位置に「完了」が出る。ダブルクリックの2回目で完了させないよう、少しのあいだ押せないままにする
  // 開始・完了は稼働モードを変えるため、表示とバナーも取り直す
  requestMaintenanceStatusRefresh()
  await Promise.all([load(), loadMode(), new Promise<void>((resolve) => setTimeout(resolve, DOUBLE_CLICK_MS))])
  running.delete(id)
}

const activate = (id: number) =>
  runRowAction(id, 'activate', systemAdminApi.activateMaintenanceSchedule, { done: 'started', failed: 'start_failed' })

function requestActivate(item: MaintenanceScheduleResponse) {
  confirm.require({
    header: t('dialog.confirm_title'),
    message: t('admin_platform.maintenance.start_confirm', {
      title: item.title,
      mode: modeLabel(item.mode),
      impact: impactOf(item.mode),
    }),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('admin_platform.maintenance.start'),
    rejectLabel: t('button.cancel'),
    acceptProps: { severity: 'danger' },
    rejectProps: { severity: 'secondary', outlined: true },
    defaultFocus: 'reject',
    accept: () => activate(item.id),
  })
}
const complete = (id: number) =>
  runRowAction(id, 'complete', systemAdminApi.completeMaintenanceSchedule, { done: 'completed', failed: 'complete_failed' })
const remove = (id: number) =>
  runRowAction(id, 'delete', systemAdminApi.deleteMaintenanceSchedule, { done: 'deleted', failed: 'delete_failed' })

/** 送信中の予定と、最新でないと分かっている一覧からは操作させない。 */
const isLocked = (id: number) => running.has(id) || loadError.value !== undefined

function requestRemove(item: MaintenanceScheduleResponse) {
  confirm.require({
    header: t('dialog.confirm_title'),
    message: t('admin_platform.maintenance.delete_confirm', { title: item.title }),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('button.delete'),
    rejectLabel: t('button.cancel'),
    acceptProps: { severity: 'danger' },
    rejectProps: { severity: 'secondary', outlined: true },
    accept: () => remove(item.id),
  })
}

function statusSeverity(status: string) {
  switch (status) {
    case 'SCHEDULED':
      return 'info'
    case 'ACTIVE':
      return 'warn'
    case 'COMPLETED':
      return 'success'
    case 'CANCELLED':
      return 'secondary'
    default:
      return 'secondary'
  }
}

onMounted(() => {
  void load()
  void loadMode()
})

// 予定の自動開始・自動終了や別の運営者の切替は、バナーの定期的な見直しで分かる。カードと一覧も合わせて取り直す
const publicStatus = useState<MaintenanceStatus | null>(MAINTENANCE_STATUS_STATE_KEY)
watch(() => publicStatus.value?.mode, (mode) => {
  if (!mode || mode === currentMode.value) return
  void load()
  void loadMode()
})
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between max-md:flex-wrap max-md:gap-x-3">
      <PageHeader :title="$t('admin_platform.maintenance.title')" />
      <Button :label="$t('admin_platform.maintenance.create_new')" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" @click="openCreate" />
    </div>

    <SectionCard class="mb-4" :title="$t('admin_platform.maintenance.current_mode')">
      <DashboardErrorState
        v-if="modeError"
        :error="modeError"
        :title="$t('admin_platform.maintenance.mode_load_failed')"
        :show-retry="true"
        testid="maintenance-mode-load-error"
        @retry="loadMode"
      />
      <p v-else-if="currentMode" class="mb-3">
        <Tag
          data-testid="maintenance-current-mode"
          :value="modeLabel(currentMode)"
          :severity="currentMode === 'NORMAL' ? 'success' : currentMode === 'READ_ONLY' ? 'warn' : 'danger'"
        />
      </p>
      <PageLoading v-else />
      <div class="flex flex-wrap gap-2">
        <Button
          v-for="target in SWITCH_TARGETS"
          :key="target"
          :data-testid="`maintenance-mode-switch-${target}`"
          :label="$t(`admin_platform.maintenance.switch_${target.toLowerCase()}`)"
          :severity="target === 'NORMAL' ? 'success' : target === 'READ_ONLY' ? 'warn' : 'danger'"
          :disabled="!currentMode || !!modeError || switching || currentMode === target"
          outlined
          class="min-h-11 max-sm:w-full"
          @click="requestSwitch(target)"
        />
      </div>
    </SectionCard>

    <PageLoading v-if="loading && !items" />
    <DashboardErrorState
      v-if="loadError && !(loading && !items)"
      :error="loadError"
      :title="$t('admin_platform.maintenance.load_failed')"
      :show-retry="true"
      testid="maintenance-load-error"
      @retry="load"
    />

    <!-- 狭い画面で横に送っても、どの予定か分かるようタイトル列を固定する。最小幅は、ほかの列に押されて潰れるのを防ぐ -->
    <DataTable v-if="items" :value="items" striped-rows data-key="id" scrollable>
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_platform.maintenance.empty') }}</div>
      </template>
      <Column
        field="title"
        :header="$t('admin_platform.maintenance.field_title')"
        frozen
        body-class="min-w-40 max-md:min-w-28 max-md:max-w-36 max-md:[overflow-wrap:anywhere]"
      />
      <Column :header="$t('admin_platform.maintenance.field_mode')" style="width: 140px" class="whitespace-nowrap">
        <template #body="{ data }">{{ modeLabel(data.mode) }}</template>
      </Column>
      <Column :header="$t('label.status')" style="width: 120px" class="whitespace-nowrap">
        <template #body="{ data }">
          <Tag :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column :header="$t('admin_platform.maintenance.field_starts_at')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.startsAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_platform.maintenance.field_ends_at')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.endsAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 184px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-if="data.status === 'SCHEDULED'"
              :label="$t('admin_platform.maintenance.start')"
              class="shrink-0 [&_.p-button-label]:!whitespace-nowrap"
              :loading="running.get(data.id) === 'activate'"
              :disabled="isLocked(data.id)"
              size="small"
              severity="warn"
              @click="requestActivate(data)"
            />
            <Button
              v-if="data.status === 'ACTIVE'"
              :label="$t('admin_platform.maintenance.complete')"
              class="shrink-0 [&_.p-button-label]:!whitespace-nowrap"
              :loading="running.get(data.id) === 'complete'"
              :disabled="isLocked(data.id)"
              size="small"
              severity="success"
              @click="complete(data.id)"
            />
            <Button
              v-if="data.status === 'SCHEDULED'"
              icon="pi pi-pencil"
              :aria-label="$t('button.edit')"
              class="shrink-0"
              :disabled="isLocked(data.id)"
              size="small"
              severity="secondary"
              text
              @click="openEdit(data)"
            />
            <Button
              v-if="data.status === 'SCHEDULED'"
              icon="pi pi-trash"
              :aria-label="$t('button.delete')"
              class="shrink-0"
              :loading="running.get(data.id) === 'delete'"
              :disabled="isLocked(data.id)"
              size="small"
              severity="danger"
              text
              @click="requestRemove(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="showDialog"
      :header="editingItem ? $t('admin_platform.maintenance.dialog_edit_title') : $t('admin_platform.maintenance.dialog_create_title')"
      :style="{ width: '600px', maxWidth: '95vw' }"
      :closable="!saving"
      :close-on-escape="!saving"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label for="maintenance-title" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_title') }}</label>
          <InputText
            id="maintenance-title"
            v-model="form.title"
            maxlength="200"
            class="w-full"
            :invalid="!!shownErrors.title"
            :aria-describedby="shownErrors.title ? 'maintenance-title-error' : undefined"
          />
          <p v-if="shownErrors.title" id="maintenance-title-error" class="mt-1 text-xs text-red-600 dark:text-red-400">{{ shownErrors.title }}</p>
        </div>
        <div>
          <label for="maintenance-message" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_message') }}</label>
          <Textarea id="maintenance-message" v-model="form.message" rows="3" class="w-full" />
        </div>
        <div>
          <label id="maintenance-mode-label" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_mode') }}</label>
          <Select
            v-model="form.mode"
            :options="modeOptions"
            aria-labelledby="maintenance-mode-label"
            option-label="label"
            option-value="value"
            class="w-full"
            :pt="modeSelectPt"
          >
            <template #option="{ option }">
              <!-- 説明の長さで選択肢の枠が欄より広がらないよう、幅の計算から外して折り返す -->
              <div class="flex w-full flex-col">
                <span>{{ option.label }}</span>
                <span :id="modeOptionDescriptionId(option.value)" class="w-0 min-w-full whitespace-normal text-xs">{{ option.description }}</span>
              </div>
            </template>
          </Select>
          <p v-if="selectedModeDescription" id="maintenance-mode-description" class="mt-1 text-xs text-surface-500 dark:text-surface-400">
            {{ selectedModeDescription }}
          </p>
        </div>
        <div class="grid grid-cols-1 gap-4 md:grid-cols-2">
          <div>
            <label for="maintenance-starts-at" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_starts_at') }}</label>
            <InputText
              id="maintenance-starts-at"
              v-model="form.startsAt"
              type="datetime-local"
              class="w-full"
              :invalid="!!shownErrors.startsAt"
              :aria-describedby="shownErrors.startsAt ? 'maintenance-starts-at-error' : undefined"
            />
            <p v-if="shownErrors.startsAt" id="maintenance-starts-at-error" class="mt-1 text-xs text-red-600 dark:text-red-400">{{ shownErrors.startsAt }}</p>
          </div>
          <div>
            <label for="maintenance-ends-at" class="mb-1 block text-sm font-medium">{{ $t('admin_platform.maintenance.field_ends_at') }}</label>
            <InputText
              id="maintenance-ends-at"
              v-model="form.endsAt"
              type="datetime-local"
              class="w-full"
              :invalid="!!shownErrors.endsAt"
              :aria-describedby="shownErrors.endsAt ? 'maintenance-ends-at-error' : undefined"
            />
            <p v-if="shownErrors.endsAt" id="maintenance-ends-at-error" class="mt-1 text-xs text-red-600 dark:text-red-400">{{ shownErrors.endsAt }}</p>
          </div>
        </div>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" :disabled="saving" @click="showDialog = false" />
          <Button :label="editingItem ? $t('button.update') : $t('button.create')" :loading="saving" @click="save" />
        </div>
      </template>
    </Dialog>
  </div>
</template>
