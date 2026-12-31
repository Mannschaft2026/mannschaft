<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import dayjs from 'dayjs'
import type { MemberResponse } from '~/types/member'
import type { ServiceRecordResponse, ServiceRecordSettings, ServiceRecordStatus } from '~/types/service'
import { useTeamMembers } from '~/composables/team/useTeamMembers'
import { getApiErrorCode } from '~/utils/loadError'

definePageMeta({ layout: 'team', middleware: 'auth' })
const { t, locale } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { getRecords, createRecord, getSettings, isUpdatingSettings } = useServiceRecordApi()
const { getAllMembers } = useTeamMembers()
// 記録の作成は管理者（ADMIN / DEPUTY_ADMIN）だけができる（BE は他を 403 にする）
const { canManageScope, loadPermissions } = useRoleAccess('team', teamSlug)
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { userTimezone } = useDatetime()

const records = ref<ServiceRecordResponse[]>([])
const loading = ref(false)
const failed = ref(false)
const loadError = shallowRef<unknown>()

/** 権限の取得が終わったか（成否を問わない）と、取得できたか。 */
const accessSettled = ref(false)
const accessLoaded = ref(false)

/** 機能設定。未取得・取得失敗のあいだは null（「無効」とは区別する）。 */
const settings = ref<ServiceRecordSettings | null>(null)
const settingsFailed = ref(false)
const settingsError = shallowRef<unknown>()
const settingsSettled = computed(() => settings.value !== null || settingsFailed.value)

/** 管理者でないと分かっている人（権限の取得に失敗したときは断定しない）。 */
const isGeneralMember = computed(() => accessLoaded.value && !canManageScope.value)
/** 0 件の理由が決まるまで（一覧・権限・設定がそろうまで）一覧を出さない。管理者は設定を待たない。 */
const preparing = computed(() =>
  loading.value || !accessSettled.value || (isGeneralMember.value && !settingsSettled.value))
/** 共有が無効で見えないと断定できるとき。一覧と設定は並行に取るので、届いた記録があっても（有効だったときのもの）出さない。 */
const notShared = computed(() => isGeneralMember.value && settings.value?.isDashboardEnabled === false)

const showCreateDialog = ref(false)
const saving = ref(false)
/** 登録を一度押したか。押すまでは必須の表示を出さない */
const submitted = ref(false)
const newForm = () => ({
  memberUserId: null as number | null,
  serviceDate: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
  title: '',
  note: '',
  status: 'DRAFT' as ServiceRecordStatus,
})
const form = ref(newForm())
const statusOptions = computed(() => [
  { label: t('teamBusiness.service_record.draft'), value: 'DRAFT' },
  { label: t('teamBusiness.service_record.confirmed'), value: 'CONFIRMED' },
])
/** BE が「対象者にできない」と判定した利用者（在籍の無い管理者など）。候補からは見分けられない */
const ineligibleUserId = ref<number | null>(null)
const memberIneligible = computed(() => ineligibleUserId.value !== null && form.value.memberUserId === ineligibleUserId.value)
const missing = computed(() => ({
  member: submitted.value && form.value.memberUserId === null,
  title: submitted.value && !form.value.title.trim(),
  date: submitted.value && !form.value.serviceDate,
}))

const members = ref<MemberResponse[]>([])
const membersLoading = ref(false)
const membersFailed = ref(false)
const membersError = shallowRef<unknown>()

/** 後から始めた取得を優先する（遅れて届いた古い一覧で上書きしない）。 */
let loadSeq = 0
/** 今の一覧が、共有が有効だと分かってから取り始めたものか。そうでない 0 件は、無効だったときのものかもしれない。 */
const loadedAsShared = ref(false)

async function load() {
  const seq = ++loadSeq
  loadedAsShared.value = settings.value?.isDashboardEnabled === true
  loading.value = true
  failed.value = false
  try {
    const res = await getRecords(teamSlug)
    if (seq === loadSeq) records.value = notShared.value ? [] : res.data
  } catch (e) {
    if (seq !== loadSeq) return
    failed.value = true
    loadError.value = e
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error(t('teamBusiness.service_record.load_failed'))
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

/** 共有が無効と分かったら、残っている記録と一覧の失敗を捨てる。有効に戻れば、下の監視が取り直す。 */
watch(notShared, (value) => {
  if (!value) return
  records.value = []
  failed.value = false
  loadedAsShared.value = false
})

/** 一般メンバーの一覧が、有効だと分かる前に取り始めた 0 件のとき、1 回だけ取り直す。 */
const emptyBeforeShared = computed(() =>
  isGeneralMember.value && settings.value?.isDashboardEnabled === true
  && !loading.value && !failed.value && records.value.length === 0 && !loadedAsShared.value)
watch(emptyBeforeShared, (value) => { if (value) void load() })

async function loadAccess() {
  const result = await loadPermissions()
  accessLoaded.value = result.ok
  accessSettled.value = true
  if (result.ok || markIfDenied(result.error)) return
  notification.error(t('teamBusiness.service_record.permission_load_failed'))
}

/** 設定の取得の世代。後から始めた取得・保存、画面の離脱で進み、それより前に始めた取得の結果は使わない。 */
let settingsSeq = 0

/**
 * 設定を取る。今の表示は応答が届くまで変えず、値を持っていれば失敗しても残す。値が無いときの失敗は、一覧は使えるので
 * この画面からは通知を出さず（5xx は useApi が共通で通知する）、管理者の共有設定の区画に失敗と再試行を出す。
 * 戻り値は、応答を反映したか。
 */
async function fetchSettings(): Promise<boolean> {
  const seq = ++settingsSeq
  try {
    const { data } = await getSettings(teamSlug)
    if (seq !== settingsSeq) return false
    settings.value = data
    settingsFailed.value = false
    return true
  } catch (e) {
    if (seq !== settingsSeq) return false
    if (settings.value === null) {
      settingsFailed.value = true
      settingsError.value = e
    }
    markIfDenied(e)
    return false
  }
}

async function loadSettings() {
  settings.value = null
  settingsFailed.value = false
  await fetchSettings()
}

/** 別のタブなどで変わっているかもしれないので、タブに戻ってきたら設定を取り直す。自分の保存中は、その応答が今の値を示す。 */
async function refreshSettingsOnVisible() {
  if (document.visibilityState !== 'visible' || gateState.value !== 'ok' || isUpdatingSettings(teamSlug)) return
  const before = settings.value?.isDashboardEnabled
  if (!(await fetchSettings())) return
  // 管理者の一覧は共有設定で変わらない。一般メンバーの一覧は上の監視が合わせる。どちらか分からない人は一覧の応答に任せる
  if (!accessLoaded.value && settings.value?.isDashboardEnabled !== before) await load()
}

onMounted(() => document.addEventListener('visibilitychange', refreshSettingsOnVisible))
onUnmounted(() => {
  settingsSeq++
  document.removeEventListener('visibilitychange', refreshSettingsOnVisible)
})

/** 対象者の候補。対象にできるのは正式メンバーだけなので、サポーターとゲストは除く（BE は 422 にする） */
async function loadMembers() {
  if (membersLoading.value) return
  membersLoading.value = true
  membersFailed.value = false
  try {
    const res = await getAllMembers(teamSlug)
    members.value = res.data.filter(m => m.roleName !== 'SUPPORTER' && m.roleName !== 'GUEST')
  } catch (e) {
    membersFailed.value = true
    membersError.value = e
  } finally {
    membersLoading.value = false
  }
}

function openCreateDialog() {
  form.value = newForm()
  submitted.value = false
  ineligibleUserId.value = null
  showCreateDialog.value = true
  void loadMembers()
}

/** 保存中は閉じない（閉じて次の入力を始めると、前の保存の完了で入力ごと閉じてしまう）。 */
function onCreateDialogVisibleChange(visible: boolean) {
  if (!saving.value) showCreateDialog.value = visible
}

async function handleCreate() {
  submitted.value = true
  const { memberUserId, serviceDate, status } = form.value
  const title = form.value.title.trim()
  if (memberUserId === null || !title || !serviceDate) return
  let created = false
  saving.value = true
  try {
    await createRecord(teamSlug, {
      memberUserId,
      serviceDate,
      title,
      note: form.value.note.trim() || undefined,
      status,
    })
    notification.success(t('teamBusiness.service_record.created'))
    showCreateDialog.value = false
    created = true
  } catch (e) {
    if (getApiErrorCode(e) === 'SERVICE_RECORD_024') {
      ineligibleUserId.value = memberUserId
      return
    }
    notification.error(t('teamBusiness.service_record.create_failed'))
  } finally {
    saving.value = false
  }
  if (created) await load()
}

onGateOk(() => Promise.all([loadAccess(), load(), loadSettings()]))
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('teamBusiness.service_record.title')" />
      <Button v-if="canManageScope" :label="$t('teamBusiness.service_record.add')" icon="pi pi-plus" size="small" class="shrink-0 whitespace-nowrap" @click="openCreateDialog" />
    </div>

    <ServiceRecordShareSettings
      v-if="canManageScope"
      :team-slug="teamSlug"
      :settings="settings"
      :failed="settingsFailed"
      :error="settingsError"
      class="mb-4"
      @reload="loadSettings"
      @refresh="fetchSettings"
      @saving="settingsSeq++"
      @updated="settings = $event"
    />

    <PageLoading v-if="preparing" size="40px" />
    <DashboardEmptyState
      v-else-if="notShared"
      icon="pi pi-lock"
      :message="$t('teamBusiness.service_record.share.not_shared')"
      data-testid="service-record-not-shared"
    />
    <DashboardErrorState v-else-if="failed" :error="loadError" @retry="load" />

    <div v-else class="flex flex-col gap-2">
      <SectionCard
        v-for="rec in records"
        :key="rec.id"
        class="flex items-center gap-4"
      >
        <Avatar :label="rec.memberName?.charAt(0) || '?'" shape="circle" />
        <div class="min-w-0 flex-1">
          <h3 class="text-sm font-semibold">{{ rec.title }}</h3>
          <div class="flex flex-wrap items-center gap-x-2 text-xs text-surface-400">
            <span>{{ rec.memberName ?? $t('teamBusiness.service_record.member_unknown') }}</span>
            <span>{{ formatNumericLocalDate(rec.serviceDate, locale) }}</span>
            <span
              class="rounded px-1.5 py-0.5"
              :class="
                rec.status === 'CONFIRMED'
                  ? 'bg-green-100 text-green-700'
                  : 'bg-surface-100 text-surface-600'
              "
              >{{ rec.status === 'CONFIRMED' ? $t('teamBusiness.service_record.confirmed') : $t('teamBusiness.service_record.draft') }}</span
            >
          </div>
        </div>
      </SectionCard>
      <DashboardEmptyState
        v-if="records.length === 0"
        icon="pi pi-list"
        :message="$t('teamBusiness.service_record.empty')"
      />
    </div>

    <Dialog
      :visible="showCreateDialog"
      modal
      :closable="!saving"
      :close-on-escape="!saving"
      :header="$t('teamBusiness.service_record.form.title')"
      :style="{ width: '28rem' }"
      @update:visible="onCreateDialogVisibleChange"
    >
      <div class="flex flex-col gap-4 py-2">
        <div class="flex flex-col gap-1">
          <label for="service-record-member" class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.member') }} <span class="text-red-500">*</span></label>
          <DashboardErrorState
            v-if="membersFailed"
            :error="membersError"
            :title="$t('teamBusiness.service_record.form.members_load_failed')"
            show-retry
            testid="service-record-members-error"
            @retry="loadMembers"
          />
          <Select
            v-else
            v-model="form.memberUserId"
            label-id="service-record-member"
            :options="members"
            option-label="displayName"
            option-value="userId"
            filter
            :loading="membersLoading"
            :invalid="missing.member || memberIneligible"
            :placeholder="$t('teamBusiness.service_record.form.member_placeholder')"
            class="w-full"
          />
          <p v-if="missing.member" role="alert" class="text-xs text-red-500">{{ $t('teamBusiness.service_record.form.member_required') }}</p>
          <p v-if="memberIneligible" role="alert" class="text-xs text-red-500">{{ $t('teamBusiness.service_record.form.member_ineligible') }}</p>
        </div>
        <div class="flex flex-col gap-1">
          <label for="service-record-title" class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.name') }} <span class="text-red-500">*</span></label>
          <InputText id="service-record-title" v-model="form.title" maxlength="200" :invalid="missing.title" :placeholder="$t('teamBusiness.service_record.form.name_placeholder')" class="w-full" />
          <p v-if="missing.title" role="alert" class="text-xs text-red-500">{{ $t('teamBusiness.service_record.form.name_required') }}</p>
        </div>
        <div class="flex flex-col gap-1">
          <label for="service-record-date" class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.date') }} <span class="text-red-500">*</span></label>
          <InputText id="service-record-date" v-model="form.serviceDate" type="date" :invalid="missing.date" class="w-full" />
          <p v-if="missing.date" role="alert" class="text-xs text-red-500">{{ $t('teamBusiness.service_record.form.date_required') }}</p>
        </div>
        <div class="flex flex-col gap-1">
          <label id="service-record-status" class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.status') }}</label>
          <SelectButton v-model="form.status" :options="statusOptions" option-label="label" option-value="value" :allow-empty="false" aria-labelledby="service-record-status" />
        </div>
        <div class="flex flex-col gap-1">
          <label for="service-record-note" class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.memo') }}</label>
          <Textarea id="service-record-note" v-model="form.note" rows="3" class="w-full" />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text :disabled="saving" @click="showCreateDialog = false" />
        <Button :label="$t('teamBusiness.common.register')" icon="pi pi-check" :loading="saving" @click="handleCreate" />
      </template>
    </Dialog>
  </div>
    </template>
  </div>
</template>
