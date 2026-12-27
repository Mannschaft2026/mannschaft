<script setup lang="ts">
import type {
  Timetable,
  TimetableTerm,
  WeeklyView,
  TimetableChange,
  DayOfWeekKey,
  TimetableStatus,
  TimetableVisibility,
  ChangeType,
} from '~/types/timetable'
import { parseApiError } from '~/utils/apiError'
import { EFFECTIVE_DATE_OUT_OF_TERM_CODE, TERM_NOT_FOUND_CODE } from '~/utils/timetableTermError'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const timetableApi = useTimetableApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { confirmAction } = useConfirmDialog()
const { isAdmin, can, loadPermissions } = useRoleAccess('team', teamSlug)

const canManage = computed(() => isAdmin.value || can('MANAGE_TIMETABLE'))

const timetables = ref<Timetable[]>([])
const selectedTimetable = ref<Timetable | null>(null)
const weeklyView = ref<WeeklyView | null>(null)
const changes = ref<TimetableChange[]>([])
const terms = ref<TimetableTerm[]>([])
const loading = ref(true)
const activeTab = ref('0')

// 週ナビゲーション
const currentWeekOf = ref<string | undefined>(undefined)

// 時間割作成ダイアログ
const showCreateDialog = ref(false)
const createFieldErrors = ref<Record<string, string>>({})
const createFormError = ref('')
const createSubmitting = ref(false)

// 臨時変更ダイアログ
const showChangeDialog = ref(false)
const changeSubmitting = ref(false)

interface CreatePayload {
  name: string
  termId: number
  effectiveFrom: string
  effectiveUntil: string | null
  visibility: TimetableVisibility
  weekPatternEnabled: boolean
  weekPatternBaseDate: string | null
  notes: string | null
}

interface ChangePayload {
  targetDate: string
  periodNumber: number | null
  changeType: ChangeType
  subjectName: string | null
  teacherName: string | null
  roomName: string | null
  reason: string | null
  notifyMembers: boolean
}

const DAY_KEYS: DayOfWeekKey[] = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN']
const dayLabels = computed(() => Object.fromEntries(
  DAY_KEYS.map(key => [key, t(`personalTimetable.day_${key.toLowerCase()}`)]),
) as Record<DayOfWeekKey, string>)

function statusLabel(s: TimetableStatus | string) {
  return (
    {
      DRAFT: t('timetable.status_draft'),
      ACTIVE: t('timetable.status_active'),
      ARCHIVED: t('timetable.status_archived'),
    }[s] ?? s
  )
}
function statusSeverity(s: TimetableStatus | string) {
  return ({ DRAFT: 'warn', ACTIVE: 'success', ARCHIVED: 'secondary' }[s] ?? 'info') as
    | 'warn'
    | 'success'
    | 'secondary'
    | 'info'
}

/**
 * 学期一覧の取得状態。取得失敗を「学期がありません」の空状態と区別するために持つ
 * （FRONTEND_CODING_CONVENTION の「取得失敗を空状態へフォールバックさせてはならない」）。
 */
const termsLoadState = ref<'loading' | 'error' | 'loaded'>('loading')

/**
 * チーム固有の学期を取り直す。学期タブの初回表示・再試行・作成ダイアログを開くときの共通の取得処理。
 * 失敗は握りつぶさず通知し、学期タブには再試行できるエラー表示を出す。呼び出し側へ成否を返す。
 */
async function loadTerms(): Promise<boolean> {
  termsLoadState.value = 'loading'
  try {
    terms.value = await timetableApi.listTerms('team', teamSlug.value)
    termsLoadState.value = 'loaded'
    return true
  } catch {
    termsLoadState.value = 'error'
    notification.error(t('timetable.term_load_error'))
    return false
  }
}

async function loadData() {
  loading.value = true
  try {
    await loadPermissions()
    timetables.value = await timetableApi.list(teamSlug.value)
    const active = timetables.value.find((tt) => tt.status === 'ACTIVE')
    if (active) await selectTimetable(active)
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error(t('timetable.load_error'))
  } finally {
    loading.value = false
  }
}

async function selectTimetable(tt: Timetable) {
  selectedTimetable.value = tt
  currentWeekOf.value = undefined
  try {
    weeklyView.value = await timetableApi.getWeekly(teamSlug.value, tt.id)
  } catch {
    notification.error(t('timetable.weekly_error'))
  }
  if (activeTab.value === '2') {
    await loadChanges()
  }
}

async function loadChanges() {
  if (!selectedTimetable.value) return
  try {
    changes.value = await timetableApi.listChanges(selectedTimetable.value.id)
  } catch {
    // サイレント失敗
  }
}

async function navigateWeek(direction: 'prev' | 'next' | 'current') {
  if (!selectedTimetable.value) return
  let date: Date
  if (direction === 'current') {
    date = new Date()
    currentWeekOf.value = undefined
  } else {
    const base = currentWeekOf.value ? new Date(currentWeekOf.value) : new Date()
    date = new Date(base)
    date.setDate(date.getDate() + (direction === 'next' ? 7 : -7))
    currentWeekOf.value = toLocalDateString(date)
  }
  try {
    weeklyView.value = await timetableApi.getWeekly(
      teamSlug.value,
      selectedTimetable.value.id,
      currentWeekOf.value,
    )
  } catch {
    notification.error(t('timetable.weekly_error'))
  }
}

async function handleActivate(id: number) {
  try {
    await timetableApi.activate(teamSlug.value, id)
    notification.success(t('timetable.activate_success'))
    await loadData()
  } catch {
    notification.error(t('timetable.activate_error'))
  }
}

async function handleArchive(id: number) {
  try {
    await timetableApi.archive(teamSlug.value, id)
    notification.success(t('timetable.archive_success'))
    await loadData()
  } catch {
    notification.error(t('timetable.archive_error'))
  }
}

async function handleRevertToDraft(id: number) {
  try {
    await timetableApi.revertToDraft(teamSlug.value, id)
    notification.success(t('timetable.revert_success'))
    await loadData()
  } catch {
    notification.error(t('timetable.revert_error'))
  }
}

async function handleDuplicate(id: number) {
  try {
    await timetableApi.duplicate(teamSlug.value, id)
    notification.success(t('timetable.duplicate_success'))
    await loadData()
  } catch {
    notification.error(t('timetable.duplicate_error'))
  }
}

async function handleExportPdf() {
  if (!selectedTimetable.value) return
  try {
    const res = await timetableApi.exportPdf(teamSlug.value, selectedTimetable.value.id)
    window.open(res.url, '_blank')
  } catch {
    notification.error(t('timetable.pdf_error'))
  }
}

async function openCreateDialog() {
  // 学期が取れないまま開くと「学期を選べない」理由が利用者に分からないため、失敗時は開かずに通知する。
  if (!(await loadTerms())) return
  createFieldErrors.value = {}
  createFormError.value = ''
  showCreateDialog.value = true
}

function handleDelete(id: number) {
  const target = timetables.value.find((tt) => tt.id === id)
  confirmAction({
    header: t('dialog.confirm_title'),
    message: t('timetable.delete_timetable_confirm', { name: target?.name ?? '' }),
    onAccept: async () => {
      try {
        await timetableApi.remove(teamSlug.value, id)
        notification.success(t('timetable.delete_timetable_success'))
        if (selectedTimetable.value?.id === id) {
          selectedTimetable.value = null
          weeklyView.value = null
        }
        await loadData()
      } catch {
        notification.error(t('timetable.delete_timetable_error'))
      }
    },
  })
}

async function submitCreate(payload: CreatePayload) {
  createSubmitting.value = true
  createFieldErrors.value = {}
  createFormError.value = ''
  try {
    await timetableApi.create(teamSlug.value, payload)
    notification.success(t('timetable.create_success'))
    showCreateDialog.value = false
    await loadData()
  } catch (error) {
    // BE が返した理由（fieldErrors / errorCode）を画面に出す。汎用文言は理由が分からないときだけ。
    const parsed = parseApiError(error)
    createFieldErrors.value = parsed.fieldErrors
    if (parsed.code === EFFECTIVE_DATE_OUT_OF_TERM_CODE) {
      createFormError.value = t('timetable.create_error_out_of_term')
    } else if (parsed.code === TERM_NOT_FOUND_CODE) {
      createFormError.value = t('timetable.create_error_term_not_found')
    }
    notification.error(createFormError.value || Object.values(parsed.fieldErrors)[0] || t('timetable.create_error'))
  } finally {
    createSubmitting.value = false
  }
}

async function submitChange(payload: ChangePayload) {
  if (!selectedTimetable.value) return
  changeSubmitting.value = true
  try {
    await timetableApi.createChange(selectedTimetable.value.id, payload)
    notification.success(t('timetable.change_success'))
    showChangeDialog.value = false
    await loadChanges()
    // 週間ビューも再取得
    if (selectedTimetable.value) {
      weeklyView.value = await timetableApi.getWeekly(
        teamSlug.value,
        selectedTimetable.value.id,
        currentWeekOf.value,
      )
    }
  } catch {
    notification.error(t('timetable.change_error'))
  } finally {
    changeSubmitting.value = false
  }
}

async function handleDeleteChange(changeId: number) {
  if (!selectedTimetable.value) return
  try {
    await timetableApi.deleteChange(selectedTimetable.value.id, changeId)
    notification.success(t('timetable.delete_change_success'))
    await loadChanges()
  } catch {
    notification.error(t('timetable.delete_change_error'))
  }
}

onGateOk(loadData)

watch(activeTab, (tab) => {
  if (tab === '2') loadChanges()
  if (tab === '3') loadTerms()
})
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-6xl">
        <div class="mb-6 flex flex-wrap items-center justify-between gap-2">
          <PageHeader :title="$t('timetable.title')" />
          <div class="flex flex-wrap gap-2">
            <Button
              v-if="canManage"
              :label="$t('timetable.create_timetable')"
              icon="pi pi-plus"
              size="small"
              data-testid="timetable-create-button"
              @click="openCreateDialog"
            />
            <Button
              v-if="selectedTimetable"
              :label="$t('timetable.export_pdf')"
              icon="pi pi-file-pdf"
              severity="secondary"
              size="small"
              @click="handleExportPdf"
            />
          </div>
        </div>

        <PageLoading v-if="loading" />

        <template v-else>
          <Tabs v-model:value="activeTab">
            <TabList>
              <Tab value="0">{{ $t('timetable.tab_weekly') }}</Tab>
              <Tab value="1" data-testid="timetable-tab-list">{{ $t('timetable.tab_list') }}</Tab>
              <Tab value="2" :disabled="!selectedTimetable">{{ $t('timetable.tab_changes') }}</Tab>
              <Tab value="3" data-testid="timetable-tab-term">{{ $t('timetable.term') }}</Tab>
            </TabList>
            <TabPanels>
              <!-- 週間ビュー -->
              <TabPanel value="0">
                <TimetableWeeklyView
                  :timetables="timetables"
                  :selected-timetable="selectedTimetable"
                  :weekly-view="weeklyView"
                  :can-manage="canManage"
                  :day-keys="DAY_KEYS"
                  :day-labels="dayLabels"
                  @select="selectTimetable"
                  @navigate="navigateWeek"
                  @open-change-dialog="showChangeDialog = true"
                />
              </TabPanel>

              <!-- 時間割一覧 -->
              <TabPanel value="1">
                <TimetableList
                  :timetables="timetables"
                  :can-manage="canManage"
                  :status-label="statusLabel"
                  :status-severity="statusSeverity"
                  @select="selectTimetable"
                  @activate="handleActivate"
                  @archive="handleArchive"
                  @revert-to-draft="handleRevertToDraft"
                  @duplicate="handleDuplicate"
                  @delete="handleDelete"
                />
              </TabPanel>

              <!-- 臨時変更一覧 -->
              <TabPanel value="2">
                <TimetableChangeList
                  :selected-timetable="selectedTimetable"
                  :changes="changes"
                  :can-manage="canManage"
                  @open-change-dialog="showChangeDialog = true"
                  @delete-change="handleDeleteChange"
                />
              </TabPanel>

              <!-- 学期（チーム固有）。チームが自分で学期を作り、時間割の作成で選ぶ -->
              <TabPanel value="3">
                <TimetableTermManager
                  scope-type="team"
                  :scope-slug="teamSlug"
                  :terms="terms"
                  :can-manage="canManage"
                  :hint="$t('timetable.team_term_hint')"
                  :load-state="termsLoadState"
                  @changed="loadTerms"
                  @retry="loadTerms"
                />
              </TabPanel>
            </TabPanels>
          </Tabs>
        </template>

        <!-- 時間割作成ダイアログ -->
        <TimetableCreateDialog
          v-model:visible="showCreateDialog"
          :terms="terms"
          :submitting="createSubmitting"
          :field-errors="createFieldErrors"
          :form-error="createFormError"
          @submit="submitCreate"
        />

        <!-- 臨時変更登録ダイアログ -->
        <TimetableChangeDialog
          v-model:visible="showChangeDialog"
          :submitting="changeSubmitting"
          @submit="submitChange"
        />
      </div>
    </template>
  </div>
</template>
