<script setup lang="ts">
import { z } from 'zod'
import { useForm } from 'vee-validate'
import { toTypedSchema } from '~/utils/toTypedSchema'
import { reissueSignageToken } from '~/utils/signageTokenReissue'
import { isIpOrCidr, parseAllowedIps } from '~/utils/ipAllowList'
import { getApiErrorCode } from '~/utils/loadError'
import type {
  SignageScreen,
  SignageSlot,
  SignageToken,
  SignageLayout,
  SignageTransition,
  SignageSlotType,
} from '~/types/signage'

const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  scopeId: number
  /** 役割（/me/permissions）の解決に使う。BE は slug で受ける。 */
  scopeSlug: string
}>()

const {
  getScreens,
  createScreen,
  updateScreen,
  deleteScreen,
  getSlots,
  addSlot,
  deleteSlot,
  getTokens,
  issueToken,
  deleteToken,
  sendEmergency,
} = useSignageApi()
const { t } = useI18n()
const { success, error: showError } = useNotification()
const { formatDateTime } = useDatetime()

// --- 役割による出し分け（CMP-261127-1814 ALIC-4） ---
// 画面・スロットの更新系とトークン系は BE の checkAdminOrAbove（ADMIN/DEPUTY_ADMIN）。TEAM では一般メンバーも
// 画面一覧・スロットを閲覧できるため、管理操作だけを canManageScope（BE の isAdminOrAbove と同じ判定）で出し分ける。
// 役割が未確定・取得失敗の間は出さない（押すと 403 になる操作を見せない）。
const {
  canManageScope,
  roleResolved,
  roleLoadFailed,
  loadPermissions,
} = useRoleAccess(props.scopeType === 'TEAM' ? 'team' : 'organization', props.scopeSlug)
const canManage = computed(() => roleResolved.value && !roleLoadFailed.value && canManageScope.value)

// --- スコープごとの表示差分 ---
const screenNamePlaceholder = computed(() =>
  props.scopeType === 'TEAM'
    ? t('signage.screen_form.name_placeholder_team')
    : t('signage.screen_form.name_placeholder_org'),
)

// --- State ---
const screens = ref<SignageScreen[]>([])
const loadingScreens = ref(false)
const screensError = shallowRef<unknown>(null)
const selectedScreen = ref<SignageScreen | null>(null)
const slots = ref<SignageSlot[]>([])
const loadingSlots = ref(false)
const slotsError = shallowRef<unknown>(null)
const tokens = ref<SignageToken[]>([])
const loadingTokens = ref(false)
const tokensError = shallowRef<unknown>(null)
const newTokenName = ref('')
// 許可IP（改行・カンマ区切り）。未入力＝制限なし。
const newTokenAllowedIps = ref('')
const allowedIpsError = ref<string | null>(null)
const issuingToken = ref(false)
// 発行直後にだけ保持する平文トークン。画面のメモリ上だけで扱い、ダイアログを閉じたら破棄する（保存領域には書かない）。
const issuedPlaintext = ref<string | null>(null)
const showIssuedDialog = ref(false)
const showDetailPanel = ref(false)

// Dialog state
const showScreenDialog = ref(false)
const editingScreen = ref<SignageScreen | null>(null)
const savingScreen = ref(false)

const showSlotDialog = ref(false)
const savingSlot = ref(false)

const showEmergencyDialog = ref(false)
const emergencyMessage = ref('')
const sendingEmergency = ref(false)

// --- Constants ---
const LAYOUT_OPTIONS = computed<{ label: string; value: SignageLayout }[]>(() => [
  { label: t('signage.layout.landscape'), value: 'LANDSCAPE' },
  { label: t('signage.layout.portrait'), value: 'PORTRAIT' },
  { label: t('signage.layout.standard'), value: 'STANDARD' },
])

const TRANSITION_OPTIONS = computed<{ label: string; value: SignageTransition }[]>(() => [
  { label: t('signage.transition.none'), value: 'NONE' },
  { label: t('signage.transition.fade'), value: 'FADE' },
  { label: t('signage.transition.slide'), value: 'SLIDE' },
])

const SLOT_TYPE_OPTIONS = computed<{ label: string; value: SignageSlotType }[]>(() => [
  { label: t('signage.slotType.announcement'), value: 'ANNOUNCEMENT' },
  { label: t('signage.slotType.schedule'), value: 'SCHEDULE' },
  { label: t('signage.slotType.activityHighlight'), value: 'ACTIVITY_HIGHLIGHT' },
  { label: t('signage.slotType.ranking'), value: 'RANKING' },
  { label: t('signage.slotType.freeText'), value: 'FREE_TEXT' },
  { label: t('signage.slotType.freeImage'), value: 'FREE_IMAGE' },
  { label: t('signage.slotType.weather'), value: 'WEATHER' },
  { label: t('signage.slotType.clock'), value: 'CLOCK' },
])

// --- Zod schemas ---
// メッセージは検証時に解決する（表示言語の切替に追従させる）。
const durationSchema = () => z
  .number({ error: (issue) => issue.input === undefined ? undefined : t('signage.validation.number') })
  .int({ error: () => t('signage.validation.number') })
  .min(1, { error: () => t('signage.validation.duration_min') })
  .max(3600, { error: () => t('signage.validation.duration_max') })

const screenSchema = z.object({
  name: z.string()
    .min(1, { error: () => t('signage.validation.name_required') })
    .max(100, { error: () => t('signage.validation.name_max') }),
  description: z.string().max(500, { error: () => t('signage.validation.description_max') }).optional(),
  layout: z.enum(['LANDSCAPE', 'PORTRAIT', 'STANDARD']),
  defaultSlideDuration: durationSchema(),
  transitionEffect: z.enum(['NONE', 'FADE', 'SLIDE']),
})

type ScreenForm = z.infer<typeof screenSchema>

const {
  defineField: defineScreenField,
  handleSubmit: handleScreenSubmit,
  resetForm: resetScreenForm,
  errors: screenErrors,
  setValues: setScreenValues,
} = useForm<ScreenForm>({
  validationSchema: toTypedSchema(screenSchema),
  initialValues: {
    name: '',
    description: '',
    layout: 'LANDSCAPE',
    defaultSlideDuration: 10,
    transitionEffect: 'FADE',
  },
})

const [screenName, screenNameAttrs] = defineScreenField('name')
const [screenDescription, screenDescriptionAttrs] = defineScreenField('description')
const [screenLayout, screenLayoutAttrs] = defineScreenField('layout')
const [screenDuration, screenDurationAttrs] = defineScreenField('defaultSlideDuration')
const [screenTransition, screenTransitionAttrs] = defineScreenField('transitionEffect')

const slotSchema = z.object({
  slotType: z.enum([
    'ANNOUNCEMENT', 'SCHEDULE', 'ACTIVITY_HIGHLIGHT', 'RANKING',
    'FREE_TEXT', 'FREE_IMAGE', 'WEATHER', 'CLOCK',
  ]),
  contentSourceId: z.string().optional(),
  durationSeconds: durationSchema(),
  displayCondition: z.string().optional(),
})

type SlotForm = z.infer<typeof slotSchema>

const {
  defineField: defineSlotField,
  handleSubmit: handleSlotSubmit,
  resetForm: resetSlotForm,
  errors: slotErrors,
} = useForm<SlotForm>({
  validationSchema: toTypedSchema(slotSchema),
  initialValues: {
    slotType: 'ANNOUNCEMENT',
    contentSourceId: '',
    durationSeconds: 10,
    displayCondition: '',
  },
})

const [slotType, slotTypeAttrs] = defineSlotField('slotType')
const [slotContentSourceId, slotContentSourceIdAttrs] = defineSlotField('contentSourceId')
const [slotDuration, slotDurationAttrs] = defineSlotField('durationSeconds')
const [slotDisplayCondition, slotDisplayConditionAttrs] = defineSlotField('displayCondition')

// --- Data loading ---
async function loadScreens() {
  loadingScreens.value = true
  screensError.value = null
  try {
    const res = await getScreens(props.scopeType, props.scopeId)
    screens.value = res.data
  } catch (error) {
    screensError.value = error
    showError(t('signage.toast.load_screens_failed'))
  } finally {
    loadingScreens.value = false
  }
}

async function loadSlots(screenId: number) {
  loadingSlots.value = true
  slotsError.value = null
  try {
    const res = await getSlots(screenId)
    slots.value = res.data
  } catch (error) {
    slotsError.value = error
    showError(t('signage.toast.load_slots_failed'))
  } finally {
    loadingSlots.value = false
  }
}

async function loadTokens(screenId: number) {
  loadingTokens.value = true
  tokensError.value = null
  try {
    const res = await getTokens(screenId)
    tokens.value = res.data
  } catch (error) {
    tokensError.value = error
    showError(t('signage.toast.load_tokens_failed'))
  } finally {
    loadingTokens.value = false
  }
}

// --- Screen actions ---
function openCreateScreen() {
  editingScreen.value = null
  resetScreenForm()
  showScreenDialog.value = true
}

function openEditScreen(screen: SignageScreen) {
  editingScreen.value = screen
  setScreenValues({
    name: screen.name,
    description: screen.description ?? '',
    layout: screen.layout,
    defaultSlideDuration: screen.defaultSlideDuration,
    transitionEffect: screen.transitionEffect,
  })
  showScreenDialog.value = true
}

async function openDetailPanel(screen: SignageScreen) {
  selectedScreen.value = screen
  newTokenName.value = ''
  newTokenAllowedIps.value = ''
  allowedIpsError.value = null
  showDetailPanel.value = true
  // トークン一覧は管理者だけが取得できる（BE は非管理者に 403）。閲覧者には出さないので取得もしない。
  await Promise.all([loadSlots(screen.id), canManage.value ? loadTokens(screen.id) : Promise.resolve()])
}

function closeDetailPanel() {
  showDetailPanel.value = false
  selectedScreen.value = null
  slots.value = []
  tokens.value = []
}

const onSubmitScreen = handleScreenSubmit(async (values) => {
  savingScreen.value = true
  try {
    if (editingScreen.value) {
      await updateScreen(editingScreen.value.id, values)
      success(t('signage.toast.screen_updated'))
    } else {
      await createScreen({
        scopeType: props.scopeType,
        scopeId: props.scopeId,
        ...values,
      })
      success(t('signage.toast.screen_created'))
    }
    showScreenDialog.value = false
    await loadScreens()
  } catch {
    showError(editingScreen.value ? t('signage.toast.screen_update_failed') : t('signage.toast.screen_create_failed'))
  } finally {
    savingScreen.value = false
  }
})

async function handleDeleteScreen(screen: SignageScreen) {
  if (!confirm(t('signage.confirm.delete_screen', { name: screen.name }))) return
  try {
    await deleteScreen(screen.id)
    success(t('signage.toast.screen_deleted'))
    if (selectedScreen.value?.id === screen.id) closeDetailPanel()
    await loadScreens()
  } catch {
    showError(t('signage.toast.screen_delete_failed'))
  }
}

async function handleToggleActive(screen: SignageScreen) {
  try {
    await updateScreen(screen.id, { isActive: !screen.isActive })
    success(screen.isActive ? t('signage.toast.screen_deactivated') : t('signage.toast.screen_activated'))
    await loadScreens()
    if (selectedScreen.value?.id === screen.id) {
      selectedScreen.value = { ...screen, isActive: !screen.isActive }
    }
  } catch {
    showError(t('signage.toast.status_failed'))
  }
}

// --- Slot actions ---
function openAddSlot() {
  resetSlotForm()
  showSlotDialog.value = true
}

const onSubmitSlot = handleSlotSubmit(async (values) => {
  if (!selectedScreen.value) return
  savingSlot.value = true
  try {
    await addSlot(selectedScreen.value.id, {
      slotType: values.slotType,
      contentSourceId: values.contentSourceId || undefined,
      durationSeconds: values.durationSeconds,
      displayCondition: values.displayCondition || undefined,
    })
    success(t('signage.toast.slot_added'))
    showSlotDialog.value = false
    await loadSlots(selectedScreen.value.id)
  } catch {
    showError(t('signage.toast.slot_add_failed'))
  } finally {
    savingSlot.value = false
  }
})

async function handleDeleteSlot(slot: SignageSlot) {
  if (!selectedScreen.value) return
  if (!confirm(t('signage.confirm.delete_slot'))) return
  try {
    await deleteSlot(selectedScreen.value.id, slot.id)
    success(t('signage.toast.slot_deleted'))
    await loadSlots(selectedScreen.value.id)
  } catch {
    showError(t('signage.toast.slot_delete_failed'))
  }
}

// --- Token actions ---
/** 発行応答の平文から表示用 URL を組み立ててダイアログへ渡す（以後サーバーからは取得できない）。 */
function showIssued(plaintext: string) {
  issuedPlaintext.value = plaintext
  showIssuedDialog.value = true
}

/** ダイアログを閉じたら平文を破棄する（二度と表示できない）。 */
function onIssuedVisibleChange(open: boolean) {
  showIssuedDialog.value = open
  if (!open) issuedPlaintext.value = null
}

async function handleIssueToken() {
  if (!selectedScreen.value) return
  const name = newTokenName.value.trim()
  if (!name) {
    showError(t('secret_token.signage.name_required'))
    return
  }
  // 許可IP: 未入力なら送らない（制限なし）。書式の正は BE（SIGNAGE_010）で、ここは明らかな誤りを手元で止める。
  const allowedIps = parseAllowedIps(newTokenAllowedIps.value)
  if (allowedIps.some(ip => !isIpOrCidr(ip))) {
    allowedIpsError.value = t('secret_token.signage.allowed_ips_invalid')
    return
  }
  allowedIpsError.value = null
  issuingToken.value = true
  try {
    const res = await issueToken(selectedScreen.value.id, allowedIps.length > 0 ? { name, allowedIps } : { name })
    newTokenName.value = ''
    newTokenAllowedIps.value = ''
    success(t('secret_token.signage.issue_success'))
    showIssued(res.data.token)
    await loadTokens(selectedScreen.value.id)
  } catch (error) {
    if (getApiErrorCode(error) === 'SIGNAGE_010') allowedIpsError.value = t('secret_token.signage.allowed_ips_invalid')
    else showError(t('secret_token.signage.issue_failed'))
  } finally {
    issuingToken.value = false
  }
}

/** 再発行: 同じ端末名で新規発行し、旧トークンを無効化する。無効化に失敗したら新規は発行済みと明示する。 */
async function handleReissueToken(token: SignageToken) {
  if (!selectedScreen.value) return
  if (!confirm(t('secret_token.signage.reissue_confirm'))) return
  const screenId = selectedScreen.value.id
  try {
    const result = await reissueSignageToken(token, body => issueToken(screenId, body), deleteToken)
    showIssued(result.plaintext)
    if (result.revokeFailed) showError(t('secret_token.signage.reissue_revoke_failed'))
    else success(t('secret_token.signage.reissue_success'))
    await loadTokens(screenId)
  } catch {
    showError(t('secret_token.signage.reissue_failed'))
  }
}

async function handleDeleteToken(token: SignageToken) {
  if (!confirm(t('secret_token.signage.revoke_confirm'))) return
  try {
    await deleteToken(token.id)
    success(t('secret_token.signage.revoke_success'))
    if (selectedScreen.value) await loadTokens(selectedScreen.value.id)
  } catch {
    showError(t('secret_token.signage.revoke_failed'))
  }
}

// --- Emergency ---
function openEmergency(screen: SignageScreen) {
  selectedScreen.value = screen
  emergencyMessage.value = ''
  showEmergencyDialog.value = true
}

async function handleSendEmergency() {
  if (!selectedScreen.value || !emergencyMessage.value.trim()) return
  sendingEmergency.value = true
  try {
    await sendEmergency(selectedScreen.value.id, emergencyMessage.value.trim())
    success(t('signage.toast.emergency_sent'))
    showEmergencyDialog.value = false
    emergencyMessage.value = ''
  } catch {
    showError(t('signage.toast.emergency_failed'))
  } finally {
    sendingEmergency.value = false
  }
}

// --- Helpers ---
function getLayoutLabel(layout: string): string {
  return LAYOUT_OPTIONS.value.find((o) => o.value === layout)?.label ?? layout
}

function getSlotTypeLabel(type: string): string {
  return SLOT_TYPE_OPTIONS.value.find((o) => o.value === type)?.label ?? type
}

function formatAllowedIps(token: SignageToken): string {
  return token.allowedIps.length > 0 ? token.allowedIps.join(', ') : t('secret_token.signage.allowed_ips_none')
}

onMounted(() => {
  void loadPermissions()
  void loadScreens()
})
</script>

<template>
  <div>
    <PageHeader :title="t('signage.title')" class="mb-4" />

    <DashboardErrorState
      v-if="roleLoadFailed"
      class="mb-4"
      :message="t('signage.role_load_failed')"
      :show-retry="true"
      @retry="loadPermissions"
    />

    <!-- Screen list -->
    <div v-if="loadingScreens" class="flex justify-center py-10">
      <LoadingBounce />
    </div>

    <DashboardErrorState
      v-else-if="screensError"
      :error="screensError"
      :show-retry="true"
      @retry="loadScreens"
    />

    <div v-else>
      <div v-if="canManage" class="mb-4 flex justify-end">
        <Button :label="t('signage.add_screen')" icon="pi pi-plus" @click="openCreateScreen" />
      </div>

      <DashboardEmptyState
        v-if="screens.length === 0"
        icon="pi pi-desktop"
        :message="t('signage.empty')"
      />

      <div v-else class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
        <SectionCard
          v-for="screen in screens"
          :key="screen.id"
          class="flex flex-col"
        >
          <div class="mb-3 flex items-start justify-between gap-2">
            <div class="min-w-0">
              <h3 class="truncate font-semibold">{{ screen.name }}</h3>
              <p v-if="screen.description" class="mt-0.5 truncate text-sm text-surface-500">
                {{ screen.description }}
              </p>
            </div>
            <Tag
              :value="screen.isActive ? t('signage.status.active') : t('signage.status.inactive')"
              :severity="screen.isActive ? 'success' : 'secondary'"
              class="shrink-0"
            />
          </div>

          <div class="mb-4 flex flex-wrap gap-2 text-xs text-surface-500">
            <span class="rounded bg-surface-100 px-2 py-0.5 dark:bg-surface-800">
              {{ getLayoutLabel(screen.layout) }}
            </span>
            <span class="rounded bg-surface-100 px-2 py-0.5 dark:bg-surface-800">
              {{ t('signage.seconds', { n: screen.defaultSlideDuration }) }}
            </span>
          </div>

          <div class="mt-auto flex flex-wrap gap-1">
            <Button
              :label="canManage ? t('signage.action.manage') : t('signage.action.detail')"
              :icon="canManage ? 'pi pi-cog' : 'pi pi-eye'"
              size="small"
              severity="info"
              @click="openDetailPanel(screen)"
            />
            <template v-if="canManage">
              <Button
                :label="screen.isActive ? t('signage.action.deactivate') : t('signage.action.activate')"
                size="small"
                :severity="screen.isActive ? 'secondary' : 'success'"
                text
                @click="handleToggleActive(screen)"
              />
              <Button
                :label="t('signage.action.emergency')"
                icon="pi pi-exclamation-triangle"
                size="small"
                severity="warn"
                text
                @click="openEmergency(screen)"
              />
              <Button
                :label="t('signage.action.edit')"
                size="small"
                severity="secondary"
                text
                @click="openEditScreen(screen)"
              />
              <Button
                :label="t('signage.action.delete')"
                size="small"
                severity="danger"
                text
                @click="handleDeleteScreen(screen)"
              />
            </template>
          </div>
        </SectionCard>
      </div>
    </div>

    <!-- Detail panel (sidebar) -->
    <!-- 長い端末名・画面名でもモバイル幅（390px）を超えない（ALIC-9）。 -->
    <Dialog
      v-model:visible="showDetailPanel"
      :header="canManage ? t('signage.detail.title') : t('signage.detail.view_title')"
      :style="{ width: '640px', maxWidth: '95vw' }"
      modal
      @hide="closeDetailPanel"
    >
      <div v-if="selectedScreen" class="min-w-0">
        <div class="mb-4 flex items-center gap-3">
          <i class="pi pi-desktop text-2xl text-primary-500" />
          <div class="min-w-0">
            <h2 class="break-all font-bold">{{ selectedScreen.name }}</h2>
            <p class="text-sm text-surface-500">{{ getLayoutLabel(selectedScreen.layout) }}</p>
          </div>
        </div>

        <!-- Slots section -->
        <section class="mb-6">
          <div class="mb-2 flex items-center justify-between">
            <h3 class="font-semibold">{{ t('signage.slots.title') }}</h3>
            <Button
              v-if="canManage"
              :label="t('signage.slots.add')"
              icon="pi pi-plus"
              size="small"
              @click="openAddSlot"
            />
          </div>

          <div v-if="loadingSlots" class="flex justify-center py-4">
            <LoadingBounce />
          </div>

          <DashboardErrorState
            v-else-if="slotsError"
            :error="slotsError"
            :show-retry="true"
            @retry="loadSlots(selectedScreen.id)"
          />

          <DataTable
            v-else
            :value="slots"
            data-key="id"
            size="small"
            striped-rows
          >
            <template #empty>
              <p class="py-4 text-center text-sm text-surface-400">{{ t('signage.slots.empty') }}</p>
            </template>
            <Column :header="t('signage.slots.col_type')" style="width: 120px">
              <template #body="{ data }">
                <Tag :value="getSlotTypeLabel(data.slotType)" severity="info" />
              </template>
            </Column>
            <Column :header="t('signage.slots.col_duration')" style="width: 90px">
              <template #body="{ data }">
                {{ t('signage.seconds', { n: data.durationSeconds }) }}
              </template>
            </Column>
            <Column :header="t('signage.slots.col_content_id')">
              <template #body="{ data }">
                <span class="truncate text-sm text-surface-500">
                  {{ data.contentSourceId ?? '—' }}
                </span>
              </template>
            </Column>
            <Column v-if="canManage" style="width: 60px">
              <template #body="{ data }">
                <Button
                  icon="pi pi-trash"
                  text
                  rounded
                  severity="danger"
                  size="small"
                  :aria-label="t('signage.slots.delete_action')"
                  @click="handleDeleteSlot(data)"
                />
              </template>
            </Column>
          </DataTable>
        </section>

        <!-- Token section（管理者のみ。BE はトークンの一覧・発行・無効化を ADMIN/DEPUTY_ADMIN に限る） -->
        <section v-if="canManage">
          <h3 class="mb-2 font-semibold">{{ t('secret_token.signage.section') }}</h3>
          <div class="mb-3 flex flex-col gap-2 rounded-lg border border-surface-200 p-3 dark:border-surface-700">
            <label class="flex flex-col gap-1 text-sm">
              <span class="font-medium">{{ t('secret_token.signage.device_name') }}</span>
              <InputText
                v-model="newTokenName"
                :placeholder="t('secret_token.signage.device_placeholder')"
                :aria-label="t('secret_token.signage.device_name')"
                size="small"
                maxlength="100"
                class="w-full"
              />
            </label>
            <label class="flex flex-col gap-1 text-sm">
              <span class="font-medium">{{ t('secret_token.signage.allowed_ips_label') }}</span>
              <Textarea
                v-model="newTokenAllowedIps"
                :placeholder="t('secret_token.signage.allowed_ips_placeholder')"
                :aria-label="t('secret_token.signage.allowed_ips_label')"
                :aria-invalid="allowedIpsError ? 'true' : undefined"
                aria-describedby="signage-token-allowed-ips-error"
                :invalid="!!allowedIpsError"
                rows="3"
                class="w-full font-mono text-sm"
                @update:model-value="allowedIpsError = null"
              />
            </label>
            <p class="text-xs text-surface-500">{{ t('secret_token.signage.allowed_ips_hint') }}</p>
            <p
              v-if="allowedIpsError"
              id="signage-token-allowed-ips-error"
              role="alert"
              class="text-xs text-red-500"
            >
              {{ allowedIpsError }}
            </p>
            <div class="flex justify-end">
              <Button
                :label="t('secret_token.signage.issue')"
                icon="pi pi-key"
                size="small"
                severity="secondary"
                :loading="issuingToken"
                @click="handleIssueToken"
              />
            </div>
          </div>
          <p class="mb-2 text-xs text-surface-500">{{ t('secret_token.list.not_shown_hint') }}</p>

          <div v-if="loadingTokens" class="flex justify-center py-4">
            <LoadingBounce />
          </div>

          <DashboardErrorState
            v-else-if="tokensError"
            :error="tokensError"
            :show-retry="true"
            @retry="loadTokens(selectedScreen.id)"
          />

          <div v-else-if="tokens.length === 0" class="py-4 text-center text-sm text-surface-400">
            {{ t('secret_token.signage.empty') }}
          </div>

          <div v-else class="flex flex-col gap-2">
            <div
              v-for="token in tokens"
              :key="token.id"
              data-testid="signage-token-row"
              class="flex flex-wrap items-center gap-2 rounded-lg border border-surface-200 p-3 dark:border-surface-700"
            >
              <div class="min-w-0 flex-1 basis-48">
                <!-- 空白の無い長い端末名でも折り返す（ALIC-9） -->
                <p data-testid="signage-token-name" class="break-all text-sm font-medium">
                  {{ token.name }}
                  <span v-if="!token.isActive" class="ml-1 text-xs text-surface-400">
                    ({{ t('secret_token.signage.inactive') }})
                  </span>
                </p>
                <p class="mt-0.5 text-xs text-surface-400">
                  {{ t('secret_token.list.created_at') }}: {{ formatDateTime(token.createdAt) }}
                  / {{ t('secret_token.list.expires_at') }}:
                  {{ token.expiredAt ? formatDateTime(token.expiredAt) : t('secret_token.signage.no_expiry') }}
                </p>
                <p class="mt-0.5 break-all text-xs text-surface-400">
                  {{ t('secret_token.signage.allowed_ips_list') }}: {{ formatAllowedIps(token) }}
                </p>
              </div>
              <!-- 再発行＝有効なトークンの置き換え（新規発行＋旧の無効化）。失効済みには置き換える対象が無いので出さない。 -->
              <template v-if="token.isActive">
                <Button
                  :label="t('secret_token.list.reissue')"
                  icon="pi pi-refresh"
                  text
                  size="small"
                  severity="secondary"
                  @click="handleReissueToken(token)"
                />
                <Button
                  icon="pi pi-trash"
                  text
                  rounded
                  size="small"
                  severity="danger"
                  :aria-label="t('secret_token.signage.revoke_action')"
                  @click="handleDeleteToken(token)"
                />
              </template>
            </div>
          </div>
        </section>
      </div>
    </Dialog>

    <!-- 発行直後にだけ平文の表示用リンクを見せる -->
    <SecretIssuedDialog
      v-if="issuedPlaintext"
      :visible="showIssuedDialog"
      :url="issuedPlaintext"
      :value-label="t('secret_token.signage.token_label')"
      :title="t('secret_token.signage.issued_title')"
      @update:visible="onIssuedVisibleChange"
    />

    <!-- Create / Edit screen dialog -->
    <Dialog
      v-model:visible="showScreenDialog"
      :header="editingScreen ? t('signage.screen_form.edit_title') : t('signage.screen_form.create_title')"
      :style="{ width: '520px', maxWidth: '95vw' }"
      modal
    >
      <form class="flex flex-col gap-4" @submit.prevent="onSubmitScreen">
        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ t('signage.screen_form.name') }} <span class="text-red-500">*</span>
          </label>
          <InputText
            v-model="screenName"
            v-bind="screenNameAttrs"
            class="w-full"
            :placeholder="screenNamePlaceholder"
          />
          <p v-if="screenErrors.name" class="mt-1 text-xs text-red-500">
            {{ screenErrors.name }}
          </p>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('signage.screen_form.description') }}</label>
          <Textarea
            v-model="screenDescription"
            v-bind="screenDescriptionAttrs"
            class="w-full"
            rows="2"
            :placeholder="t('signage.screen_form.description_placeholder')"
          />
          <p v-if="screenErrors.description" class="mt-1 text-xs text-red-500">
            {{ screenErrors.description }}
          </p>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('signage.screen_form.layout') }}</label>
          <Select
            v-model="screenLayout"
            v-bind="screenLayoutAttrs"
            :options="LAYOUT_OPTIONS"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ t('signage.screen_form.duration') }} <span class="text-red-500">*</span>
          </label>
          <InputNumber
            v-model="screenDuration"
            v-bind="screenDurationAttrs"
            :min="1"
            :max="3600"
            class="w-full"
          />
          <p v-if="screenErrors.defaultSlideDuration" class="mt-1 text-xs text-red-500">
            {{ screenErrors.defaultSlideDuration }}
          </p>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('signage.screen_form.transition') }}</label>
          <Select
            v-model="screenTransition"
            v-bind="screenTransitionAttrs"
            :options="TRANSITION_OPTIONS"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>

        <div class="flex justify-end gap-2">
          <Button
            :label="t('signage.screen_form.cancel')"
            severity="secondary"
            text
            @click="showScreenDialog = false"
          />
          <Button
            :label="editingScreen ? t('signage.screen_form.update') : t('signage.screen_form.create')"
            type="submit"
            :loading="savingScreen"
          />
        </div>
      </form>
    </Dialog>

    <!-- Add slot dialog -->
    <Dialog
      v-model:visible="showSlotDialog"
      :header="t('signage.slot_form.title')"
      :style="{ width: '480px', maxWidth: '95vw' }"
      modal
    >
      <form class="flex flex-col gap-4" @submit.prevent="onSubmitSlot">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('signage.slot_form.type') }}</label>
          <Select
            v-model="slotType"
            v-bind="slotTypeAttrs"
            :options="SLOT_TYPE_OPTIONS"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('signage.slot_form.content_source_id') }}</label>
          <InputText
            v-model="slotContentSourceId"
            v-bind="slotContentSourceIdAttrs"
            class="w-full"
            :placeholder="t('signage.slot_form.optional_placeholder')"
          />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ t('signage.slot_form.duration') }} <span class="text-red-500">*</span>
          </label>
          <InputNumber
            v-model="slotDuration"
            v-bind="slotDurationAttrs"
            :min="1"
            :max="3600"
            class="w-full"
          />
          <p v-if="slotErrors.durationSeconds" class="mt-1 text-xs text-red-500">
            {{ slotErrors.durationSeconds }}
          </p>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('signage.slot_form.display_condition') }}</label>
          <InputText
            v-model="slotDisplayCondition"
            v-bind="slotDisplayConditionAttrs"
            class="w-full"
            :placeholder="t('signage.slot_form.optional_placeholder')"
          />
        </div>

        <div class="flex justify-end gap-2">
          <Button
            :label="t('signage.screen_form.cancel')"
            severity="secondary"
            text
            @click="showSlotDialog = false"
          />
          <Button :label="t('signage.slot_form.submit')" type="submit" :loading="savingSlot" />
        </div>
      </form>
    </Dialog>

    <!-- Emergency dialog -->
    <Dialog
      v-model:visible="showEmergencyDialog"
      :header="t('signage.emergency.title')"
      :style="{ width: '480px', maxWidth: '95vw' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div class="flex items-center gap-2 rounded-lg bg-orange-50 p-3 dark:bg-orange-900/20">
          <i class="pi pi-exclamation-triangle text-lg text-orange-500" />
          <p class="text-sm text-orange-700 dark:text-orange-400">
            {{ t('signage.emergency.warning') }}
          </p>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ t('signage.emergency.message') }} <span class="text-red-500">*</span>
          </label>
          <Textarea
            v-model="emergencyMessage"
            class="w-full"
            rows="3"
            :placeholder="t('signage.emergency.placeholder')"
          />
        </div>

        <div class="flex justify-end gap-2">
          <Button
            :label="t('signage.screen_form.cancel')"
            severity="secondary"
            text
            @click="showEmergencyDialog = false"
          />
          <Button
            :label="t('signage.emergency.send')"
            severity="warn"
            icon="pi pi-send"
            :loading="sendingEmergency"
            :disabled="!emergencyMessage.trim()"
            @click="handleSendEmergency"
          />
        </div>
      </div>
    </Dialog>
  </div>
</template>
