<script setup lang="ts">
import type { CityResponse, PrefectureResponse } from '~/types/matching'
import type { TeamResponse, TeamVisibility, TeamVisibilityChangePreviewResponse } from '~/types/team'
import { useDetailReloadLock } from '~/utils/detailReloadLock'
import type { DetailReloadLock, DetailReloadResult } from '~/utils/detailReloadLock'

interface Props {
  teamId: string
  name: string
  nameKana: string | null
  nickname1: string | null
  nickname2: string | null
  template: string
  templateLabel: string
  prefecture: string | null
  city: string | null
  // F22.1 Phase2 足場C 第三陣: 構造化地域コード（編集対象）
  prefectureCode: string | null
  cityCode: string | null
  visibility: string
  visibilityLabel: string
  memberCount: number
  teamFriendCount: number
  supporterCount: number
  supporterEnabled: boolean
  description: string | null
  isAdmin: boolean
  /** 公開範囲を変えてよいか（BE の PATCH /teams/{slug} の認可と同じ判定。ADMIN/DEPUTY_ADMIN）。 */
  canEditVisibility?: boolean
  // F15.4 Phase 5-β: Google Maps 埋め込み URL
  mapEmbedUrl: string | null
  /** 予約枠の基準タイムゾーン（IANA）。 */
  timezone: string
  /** 楽観ロックの版（`team.metadata.version`。supporterEnabled の保存で送る。0 は正しい版。無ければ送らない。CMP-261010-1127）。 */
  version: number | null
  /** シェルの詳細だけを取り直し、結果を返す（保存後・409 後に使う。応答でシェルを置き換えない）。 */
  reloadDetail: () => Promise<DetailReloadResult>
  /** 永続シェルが保持する編集禁止の状態。渡されればタブを往復しても保たれる（無ければ自前で持つ）。 */
  reloadLock?: DetailReloadLock
}

const props = defineProps<Props>()

const emit = defineEmits<{
  (e: 'updated:mapEmbedUrl', value: string | null): void
  // F22.1 Phase2 足場C 第三陣: 地域コード保存後に親へ反映通知
  (e: 'updated:regionCodes', prefectureCode: string | null, cityCode: string | null): void
  (e: 'updated:timezone', value: string): void
  /** 公開範囲の変更（PATCH）の応答。親シェルの team を差し替える。 */
  (e: 'updated:team', value: TeamResponse): void
  /**
   * reload-requested: 他者の更新と衝突した（楽観ロック 409）。親がチームを再取得する。
   * permissions-stale: supporterEnabled の保存が 403（画面を開いた後に権限を失った）。親が権限を取り直して編集欄を消す。
   */
  (e: 'reload-requested' | 'permissions-stale'): void
}>()

const { t } = useI18n()
const teamApi = useTeamApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { getPrefectures, getCities } = useMatchingApi()
/** 先行リリースのゲート。閉鎖・未取得・取得失敗は false（スイッチだけ隠し、表示行と注意文は残す）。 */
const extendedScopeOpen = useExtendedScopeOpen()

// =====================================================================
// CMP-261010-1127: サポーター受け入れ（supporterEnabled）の切替。保存後は詳細を GET で取り直す
// =====================================================================
const supporterModel = ref<boolean>(props.supporterEnabled)
watch(() => props.supporterEnabled, (v) => { supporterModel.value = v })
const supporterConfirmVisible = ref(false)
const supporterSaving = ref(false)
// 保存・409 の後の取り直しが ok と確認できるまで、スイッチと公開範囲の欄を止める（古い版で送らない）
const reloadLock = props.reloadLock ?? useDetailReloadLock(() => props.reloadDetail())
/** メンバー限定ではサポーターを受け付けない（0159）。操作不可にして注意文を残す。 */
const supporterToggleDisabled = computed(() =>
  supporterSaving.value || reloadLock.locked.value || props.visibility === 'MEMBERS_AND_ABOVE')

async function commitSupporterEnabled(next: boolean) {
  if (supporterSaving.value) return
  if (typeof props.version !== 'number') {
    notification.error(t('scope_settings.versionMissing'))
    supporterModel.value = props.supporterEnabled
    return
  }
  supporterSaving.value = true
  // この PATCH の保存中だけを解く（先発の取り直しの完了が、次の PATCH の保存中を解かないよう一度きり）
  let released = false
  const release = () => {
    if (released) return
    released = true
    supporterSaving.value = false
  }
  try {
    await teamApi.updateTeam(props.teamId, { supporterEnabled: next, version: props.version })
    notification.success(t('scope_settings.supporter.saved'))
    // 取り直しの完了を待たずに保存中を解く（編集の可否は reloadLock が決める）
    release()
    await reloadLock.reloadAfter('saved')
  } catch (error) {
    supporterModel.value = props.supporterEnabled
    const { status } = apiErrorInfo(error)
    if (status === 409) {
      notification.error(t('scope_settings.conflictReload'))
      release()
      await reloadLock.reloadAfter('conflict')
    } else if (status === 403) {
      notification.error(t('scope_settings.permissionLost'))
      emit('permissions-stale')
    } else {
      handleApiError(error, t('scope_settings.supporter.label'))
    }
  } finally {
    release()
  }
}

/** OFF にする前に「今いるサポーターと承認待ちは残ります」と確認する。ON は確認なし。 */
function onSupporterToggle(next: boolean) {
  if (supporterToggleDisabled.value || next === props.supporterEnabled) return
  supporterModel.value = next
  if (next) {
    void commitSupporterEnabled(true)
    return
  }
  supporterConfirmVisible.value = true
}

function onSupporterDisableCancel() {
  supporterConfirmVisible.value = false
  supporterModel.value = props.supporterEnabled
}

async function onSupporterDisableConfirm() {
  if (supporterSaving.value) return
  supporterConfirmVisible.value = false
  await commitSupporterEnabled(false)
}

// =====================================================================
// CMP-261124-0159: 公開範囲の変更（事前問い合わせ → 確認 → PATCH）
// =====================================================================
const visibilityOptions = computed(() => ([
  'PUBLIC',
  'GUESTS_AND_ABOVE',
  'SUPPORTERS_AND_ABOVE',
  'MEMBERS_AND_ABOVE',
] as TeamVisibility[]).map(value => ({ value, label: t(`team_visibility.${value}`) })))
const selectedVisibility = ref<string>(props.visibility)
watch(() => props.visibility, (v) => { selectedVisibility.value = v })
// 事前問い合わせ〜確認の間は対象を固定する。選択が問い合わせの対象と変わったら結果を破棄する（古い version・人数で送らない）。
watch(selectedVisibility, (v) => {
  if (visibilityPreview.value && visibilityPreview.value.targetVisibility !== v) resetVisibilityFlow()
})
const visibilityChanged = computed(() => selectedVisibility.value !== props.visibility)
const visibilitySaving = ref(false)
const visibilityPreview = ref<TeamVisibilityChangePreviewResponse | null>(null)
const visibilityConfirmVisible = ref(false)
const isMembersOnly = computed(() => props.visibility === 'MEMBERS_AND_ABOVE')
/** 限定公開（受け入れると閲覧できない人にも名前と申請の入口が出る。CMP-261010-1128）。 */
const isRestrictedVisibility = computed(() =>
  props.visibility === 'GUESTS_AND_ABOVE' || props.visibility === 'SUPPORTERS_AND_ABOVE')
const confirmIsEmpty = computed(() => {
  const p = visibilityPreview.value
  return !!p && p.supportersToRemove === 0 && p.guestsToRemove === 0
    && p.pendingApplicationsToReject === 0 && p.supporterInviteTokensToRevoke === 0
})

function resetVisibilityFlow() {
  visibilityConfirmVisible.value = false
  visibilityPreview.value = null
}

function apiErrorInfo(error: unknown): { status: number | undefined, code: string | undefined } {
  const e = error as {
    statusCode?: number
    status?: number
    response?: { status?: number }
    data?: { error?: { code?: string } }
  } | null
  return { status: e?.statusCode ?? e?.status ?? e?.response?.status, code: e?.data?.error?.code }
}

/** 保存: まず事前問い合わせ。確認が要るなら確認ダイアログ、要らなければそのまま PATCH。 */
async function onVisibilitySave() {
  if (!visibilityChanged.value || visibilitySaving.value) return
  visibilitySaving.value = true
  try {
    const res = await teamApi.getVisibilityChangePreview(props.teamId, selectedVisibility.value as TeamVisibility)
    visibilityPreview.value = res.data
    if (res.data.requiresConfirmation) {
      visibilityConfirmVisible.value = true
      return
    }
    await commitVisibility(false)
  } catch (error) {
    handleApiError(error, t('team_visibility.label'))
  } finally {
    visibilitySaving.value = false
  }
}

async function onVisibilityConfirm() {
  if (visibilitySaving.value) return
  visibilitySaving.value = true
  try {
    await commitVisibility(true)
  } finally {
    visibilitySaving.value = false
  }
}

function onVisibilityCancel() {
  resetVisibilityFlow()
  // 保存していない選択は確定済みの値へ戻す（戻さないと選択欄だけが変わったままになる）。
  // resetVisibilityFlow() は選択が変わって流れを破棄するときにも呼ばれるため、ここでだけ戻す。
  selectedVisibility.value = props.visibility
}

/** PATCH。version は事前問い合わせの値をそのまま使う（古い version では再送しない）。 */
async function commitVisibility(confirmed: boolean) {
  const preview = visibilityPreview.value
  if (!preview) return
  try {
    // 送る対象は問い合わせの対象で固定する（Select の現在値ではない）。
    const body: Record<string, unknown> = { visibility: preview.targetVisibility, version: preview.version }
    if (confirmed) body.confirmSupporterRemoval = true
    const res = await teamApi.updateTeam(props.teamId, body)
    resetVisibilityFlow()
    emit('updated:team', res.data)
    const transition = res.data.visibilityTransition
    if (transition) {
      notification.success(t('team_visibility.transitionDone', {
        supporters: transition.removedSupporters,
        guests: transition.removedGuests,
      }))
    } else {
      notification.success(t('team_visibility.saved'))
    }
  } catch (error) {
    const { status, code } = apiErrorInfo(error)
    if (status === 409 && code === 'TEAM_074') {
      // 通常は起きない（確認なしの送信）。確認を出し直す。
      notification.error(t('team_visibility.confirmRequired'))
      resetVisibilityFlow()
    } else if (status === 409) {
      // 楽観ロック競合: 古い version で再送せず、最新を取り直して事前問い合わせからやり直す。
      notification.error(t('team_visibility.conflictReload'))
      resetVisibilityFlow()
      emit('reload-requested')
    } else {
      resetVisibilityFlow()
      handleApiError(error, t('team_visibility.label'))
    }
  }
}

// =====================================================================
// F22.1 Phase2 足場C 第三陣: 所在地（地域コード）編集
// =====================================================================
const prefectures = ref<PrefectureResponse[]>([])
const regionCities = ref<CityResponse[]>([])
const selectedPrefCode = ref<string | null>(props.prefectureCode)
const selectedCityCode = ref<string | null>(props.cityCode)
const regionCitiesLoading = ref(false)
const regionSaving = ref(false)

watch(() => props.prefectureCode, (v) => { selectedPrefCode.value = v })
watch(() => props.cityCode, (v) => { selectedCityCode.value = v })

async function loadRegionCities(prefCode: string | null) {
  regionCities.value = []
  if (!prefCode) return
  regionCitiesLoading.value = true
  try {
    const res = await getCities(prefCode)
    regionCities.value = res.data
  } catch {
    regionCities.value = []
  } finally {
    regionCitiesLoading.value = false
  }
}

async function onRegionPrefChange(code: string | null) {
  selectedPrefCode.value = code
  // 都道府県変更時は市区町村をリセット
  selectedCityCode.value = null
  await loadRegionCities(code)
}

async function saveRegionCodes() {
  regionSaving.value = true
  try {
    // 都道府県が空なら市区町村も空に正規化して送る。
    const prefCode = selectedPrefCode.value || undefined
    const cityCode = prefCode ? (selectedCityCode.value || undefined) : undefined
    await teamApi.updateTeam(props.teamId, {
      prefectureCode: prefCode,
      cityCode,
    })
    emit('updated:regionCodes', prefCode ?? null, cityCode ?? null)
    notification.success(t('team.regionCode.saved'))
  } catch (error) {
    handleApiError(error, t('team.regionCode.label'))
  } finally {
    regionSaving.value = false
  }
}

onMounted(async () => {
  if (!props.isAdmin) return
  try {
    const res = await getPrefectures()
    prefectures.value = res.data
  } catch {
    /* マスターデータ取得失敗は無視（編集セレクタが空になるだけ） */
  }
  if (selectedPrefCode.value) await loadRegionCities(selectedPrefCode.value)
})

// F15.4 Phase 5-β: 地図 URL 編集状態
const mapEmbedUrlInput = ref<string>(props.mapEmbedUrl ?? '')
const mapEmbedUrlSaving = ref(false)

// 親から渡される props.mapEmbedUrl の変化に追従
watch(
  () => props.mapEmbedUrl,
  (val) => {
    mapEmbedUrlInput.value = val ?? ''
  },
)

// バリデーション: 空文字は OK（null として送信）、それ以外は Google Maps embed 形式必須
const mapEmbedUrlPattern = /^https:\/\/www\.google\.com\/maps\/embed\?.*$/
const mapEmbedUrlError = computed<string | null>(() => {
  const v = mapEmbedUrlInput.value.trim()
  if (!v) return null
  if (!mapEmbedUrlPattern.test(v)) {
    return t('team.mapEmbedUrlInvalidFormat')
  }
  return null
})

async function saveMapEmbedUrl() {
  if (mapEmbedUrlError.value) return
  mapEmbedUrlSaving.value = true
  try {
    const trimmed = mapEmbedUrlInput.value.trim()
    const payload = { mapEmbedUrl: trimmed === '' ? null : trimmed }
    const res = await teamApi.updateTeam(props.teamId, payload)
    const newUrl = res.data?.metadata?.mapEmbedUrl ?? null
    emit('updated:mapEmbedUrl', newUrl)
    notification.success(t('team.mapEmbedUrlSaved'))
  } catch (error) {
    handleApiError(error, t('team.mapEmbedUrlLabel'))
  } finally {
    mapEmbedUrlSaving.value = false
  }
}

// 予約枠の基準タイムゾーン編集
const timezoneInput = ref(props.timezone || 'Asia/Tokyo')
const timezoneSaving = ref(false)
const timezoneError = ref<string | null>(null)
watch(() => props.timezone, (value) => {
  timezoneInput.value = value || 'Asia/Tokyo'
})

function validateTimezone(value: string): boolean {
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: value }).format()
    return true
  } catch {
    return false
  }
}

async function saveTimezone() {
  const value = timezoneInput.value.trim() || 'Asia/Tokyo'
  if (!validateTimezone(value)) {
    timezoneError.value = t('team.timezone.invalid')
    return
  }
  timezoneError.value = null
  timezoneSaving.value = true
  try {
    const res = await teamApi.updateTeam(props.teamId, { timezone: value })
    const saved = res.data?.timezone ?? value
    timezoneInput.value = saved
    emit('updated:timezone', saved)
    notification.success(t('team.timezone.saved'))
  } catch (error) {
    handleApiError(error, t('team.timezone.label'))
  } finally {
    timezoneSaving.value = false
  }
}
</script>

<template>
  <div class="mt-4 grid grid-cols-1 gap-6 md:grid-cols-2">
    <div class="space-y-4">
      <div v-if="isAdmin" class="rounded-lg border border-surface-200 p-4 dark:border-surface-700">
        <label for="team-timezone" class="text-sm font-medium text-gray-500">
          {{ $t('team.timezone.label') }}
        </label>
        <p class="mt-1 text-xs text-gray-500 dark:text-gray-400">
          {{ $t('team.timezone.help') }}
          <span v-if="extendedScopeOpen" data-testid="team-timezone-help-reservation">
            {{ $t('team.timezone.helpReservation') }}
          </span>
        </p>
        <InputText
          id="team-timezone"
          v-model="timezoneInput"
          list="team-timezone-options"
          class="mt-2 w-full"
          :placeholder="$t('team.timezone.placeholder')"
          :invalid="!!timezoneError"
          data-testid="team-timezone-input"
        />
        <datalist id="team-timezone-options">
          <option value="Asia/Tokyo" />
          <option value="Asia/Seoul" />
          <option value="Asia/Shanghai" />
          <option value="America/Los_Angeles" />
          <option value="America/New_York" />
          <option value="Europe/London" />
          <option value="UTC" />
        </datalist>
        <p v-if="timezoneError" class="mt-1 text-sm text-red-600 dark:text-red-400">
          {{ timezoneError }}
        </p>
        <Button
          class="mt-2"
          size="small"
          :label="$t('common.save')"
          :loading="timezoneSaving"
          :disabled="timezoneSaving"
          data-testid="team-timezone-save"
          @click="saveTimezone"
        />
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.name') }}</label>
        <p class="mt-1">
          {{ name }}
        </p>
      </div>
      <div v-if="nameKana">
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.nameKana') }}</label>
        <p class="mt-1">
          {{ nameKana }}
        </p>
      </div>
      <div v-if="nickname1">
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.nickname1') }}</label>
        <p class="mt-1">
          {{ nickname1 }}
        </p>
      </div>
      <div v-if="nickname2">
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.nickname2') }}</label>
        <p class="mt-1">
          {{ nickname2 }}
        </p>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.genre') }}</label>
        <p class="mt-1">
          {{ templateLabel }}
        </p>
      </div>
    </div>
    <div class="space-y-4">
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.location') }}</label>
        <p class="mt-1">
          {{ [prefecture, city].filter(Boolean).join(' ') || $t('teamDetail.unset') }}
        </p>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.visibility') }}</label>
        <p class="mt-1" data-testid="team-visibility-current">
          {{ visibilityLabel }}
        </p>
      </div>
      <div
        v-if="canEditVisibility"
        class="rounded-lg border border-surface-200 p-4 dark:border-surface-700"
        data-testid="team-visibility-section"
      >
        <label for="team-visibility-select" class="text-sm font-medium text-gray-500">
          {{ $t('team_visibility.label') }}
        </label>
        <Select
          v-model="selectedVisibility"
          input-id="team-visibility-select"
          :options="visibilityOptions"
          option-label="label"
          option-value="value"
          class="mt-2 w-full"
          :disabled="visibilitySaving || !!visibilityPreview || reloadLock.locked.value"
          data-testid="team-visibility-select"
        />
        <Button
          class="mt-2"
          size="small"
          :label="$t('team_visibility.save')"
          :loading="visibilitySaving"
          :disabled="!visibilityChanged || visibilitySaving || reloadLock.locked.value"
          data-testid="team-visibility-save"
          @click="onVisibilitySave"
        />
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.memberCount') }}</label>
        <p class="mt-1" data-testid="team-member-count">{{ $t('teamDetail.peopleCount', { count: memberCount }, memberCount) }}</p>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('label.teamFriendCount') }}</label>
        <p class="mt-1">{{ $t('teamDetail.teamsCount', { count: teamFriendCount }, teamFriendCount) }}</p>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('label.supporterCount') }}</label>
        <p class="mt-1" data-testid="team-supporter-count">{{ $t('teamDetail.peopleCount', { count: supporterCount }, supporterCount) }}</p>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ $t('scope_settings.supporter.label') }}</label>
        <p class="mt-1" data-testid="team-supporter-enabled-current">
          {{ supporterEnabled ? $t('scope_settings.supporter.enabled') : $t('scope_settings.supporter.disabled') }}
        </p>
        <!-- 先行リリースの範囲外（閉鎖・未取得・取得失敗）では操作欄を出さない。表示行と注意文は残す -->
        <ToggleSwitch
          v-if="canEditVisibility && extendedScopeOpen"
          class="mt-2"
          :model-value="supporterModel"
          :disabled="supporterToggleDisabled"
          :aria-label="$t('scope_settings.supporter.label')"
          data-testid="team-supporter-enabled-toggle"
          @update:model-value="onSupporterToggle"
        />
        <p
          v-if="isRestrictedVisibility"
          class="mt-1 text-xs text-gray-500 dark:text-gray-400"
          data-testid="team-supporter-restricted-entry-notice"
        >
          {{ $t('scope_settings.supporter.restrictedEntryNoticeTeam') }}
        </p>
        <p
          v-if="isMembersOnly"
          class="mt-1 text-xs text-gray-500 dark:text-gray-400"
          data-testid="team-supporter-setting-inactive"
        >
          {{ $t('team_visibility.supporterSettingInactive') }}
        </p>
      </div>
      <div
        v-if="reloadLock.showFailure.value"
        class="rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-800 dark:border-amber-700 dark:bg-amber-900/30 dark:text-amber-200"
        role="alert"
        data-testid="team-detail-reload-failed"
      >
        <p>
          {{ reloadLock.reason.value === 'conflict' ? $t('scope_settings.reloadFailedAfterConflict') : $t('scope_settings.savedButReloadFailed') }}
        </p>
        <Button
          class="mt-2"
          size="small"
          outlined
          :label="$t('scope_settings.reloadRetry')"
          data-testid="team-detail-reload-retry"
          @click="reloadLock.retry()"
        />
      </div>
      <div v-if="description">
        <label class="text-sm font-medium text-gray-500">{{ $t('teamDetail.description') }}</label>
        <p class="mt-1 whitespace-pre-wrap">
          {{ description }}
        </p>
      </div>
    </div>
  </div>

  <!-- F15.4 Phase 5-β: 店舗地図埋め込み URL（管理者のみ編集可能） -->
  <section
    v-if="isAdmin"
    class="mt-6 rounded-xl border border-surface-200 bg-white p-6 shadow-sm dark:border-surface-700 dark:bg-surface-900"
    data-testid="team-map-embed-url-section"
  >
    <h3 class="mb-2 text-base font-semibold text-surface-700 dark:text-surface-200">
      {{ $t('team.mapEmbedUrlLabel') }}
    </h3>
    <p
      class="mb-3 rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-sm text-amber-800 dark:border-amber-700 dark:bg-amber-900/30 dark:text-amber-200"
    >
      {{ $t('team.mapEmbedUrlWarning') }}
    </p>
    <InputText
      v-model="mapEmbedUrlInput"
      class="w-full"
      :placeholder="$t('team.mapEmbedUrlPlaceholder')"
      :invalid="!!mapEmbedUrlError"
      data-testid="team-map-embed-url-input"
    />
    <p v-if="mapEmbedUrlError" class="mt-1 text-sm text-red-600 dark:text-red-400">
      {{ mapEmbedUrlError }}
    </p>
    <p class="mt-2 text-xs text-surface-500 dark:text-surface-400">
      {{ $t('team.mapEmbedUrlHelp') }}
    </p>
    <div class="mt-3 flex justify-end">
      <Button
        :label="$t('button.save')"
        icon="pi pi-check"
        :loading="mapEmbedUrlSaving"
        :disabled="!!mapEmbedUrlError"
        data-testid="team-map-embed-url-save"
        @click="saveMapEmbedUrl"
      />
    </div>
  </section>

  <!-- F22.1 Phase2 足場C 第三陣: 所在地（地域コード）編集（管理者のみ） -->
  <section
    v-if="isAdmin"
    class="mt-6 rounded-xl border border-surface-200 bg-white p-6 shadow-sm dark:border-surface-700 dark:bg-surface-900"
    data-testid="team-region-code-section"
  >
    <h3 class="mb-2 text-base font-semibold text-surface-700 dark:text-surface-200">
      {{ $t('team.regionCode.label') }}
    </h3>
    <!-- 「札立て」は範囲外の募集（recruitment）の言葉。閉鎖中・未取得・取得失敗は触れない文言にする（陣 A4-7 T15） -->
    <p class="mb-3 text-sm text-surface-500 dark:text-surface-400">
      {{ extendedScopeOpen ? $t('team.regionCode.help') : $t('team.regionCode.help_closed') }}
    </p>
    <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
      <div>
        <label class="mb-1 block text-sm font-medium text-surface-600 dark:text-surface-300">
          {{ $t('team.regionCode.prefecture') }}
        </label>
        <Select
          :model-value="selectedPrefCode"
          :options="prefectures"
          option-label="name"
          option-value="code"
          :placeholder="$t('team.regionCode.prefecturePlaceholder')"
          filter
          show-clear
          class="w-full"
          data-testid="team-region-code-prefecture"
          @update:model-value="onRegionPrefChange"
        />
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium text-surface-600 dark:text-surface-300">
          {{ $t('team.regionCode.city') }}
        </label>
        <Select
          v-model="selectedCityCode"
          :options="regionCities"
          option-label="name"
          option-value="code"
          :placeholder="$t('team.regionCode.cityPlaceholder')"
          filter
          show-clear
          :disabled="!selectedPrefCode || regionCitiesLoading"
          :loading="regionCitiesLoading"
          class="w-full"
          data-testid="team-region-code-city"
        />
      </div>
    </div>
    <div class="mt-3 flex justify-end">
      <Button
        :label="$t('button.save')"
        icon="pi pi-check"
        :loading="regionSaving"
        data-testid="team-region-code-save"
        @click="saveRegionCodes"
      />
    </div>
  </section>

  <Dialog
    v-model:visible="visibilityConfirmVisible"
    modal
    :header="$t('team_visibility.confirmMembersOnly.title')"
    :style="{ width: 'min(32rem, calc(100vw - 2rem))' }"
    data-testid="team-visibility-confirm-dialog"
    @update:visible="(v: boolean) => { if (!v) onVisibilityCancel() }"
  >
    <p class="text-sm" data-testid="team-visibility-confirm-counts">
      <template v-if="confirmIsEmpty">
        {{ $t('team_visibility.confirmMembersOnly.bodyNone') }}
      </template>
      <template v-else-if="visibilityPreview">
        {{ $t('team_visibility.confirmMembersOnly.body', {
          supporters: visibilityPreview.supportersToRemove,
          guests: visibilityPreview.guestsToRemove,
          applications: visibilityPreview.pendingApplicationsToReject,
          tokens: visibilityPreview.supporterInviteTokensToRevoke,
        }) }}
      </template>
    </p>
    <!-- 範囲外（ファイル共有・サイネージ）だけの注意書きなので、閉鎖中・未取得・取得失敗では出さない（陣 A4-7 T12） -->
    <p
      v-if="extendedScopeOpen"
      class="mt-3 text-sm text-amber-700 dark:text-amber-300"
      data-testid="team-visibility-confirm-tokens-notice"
    >
      {{ $t('team_visibility.confirmMembersOnly.tokensNotice') }}
    </p>
    <template #footer>
      <Button
        :label="$t('team_visibility.confirmMembersOnly.cancel')"
        text
        :disabled="visibilitySaving"
        data-testid="team-visibility-confirm-cancel"
        @click="onVisibilityCancel"
      />
      <Button
        :label="$t('team_visibility.confirmMembersOnly.confirm')"
        severity="danger"
        :loading="visibilitySaving"
        data-testid="team-visibility-confirm-ok"
        @click="onVisibilityConfirm"
      />
    </template>
  </Dialog>

  <Dialog
    v-model:visible="supporterConfirmVisible"
    modal
    :header="$t('scope_settings.supporter.disableConfirm.title')"
    :style="{ width: 'min(32rem, calc(100vw - 2rem))' }"
    data-testid="team-supporter-disable-confirm-dialog"
    @update:visible="(v: boolean) => { if (!v) onSupporterDisableCancel() }"
  >
    <p class="text-sm">
      {{ $t('scope_settings.supporter.disableConfirm.body') }}
    </p>
    <template #footer>
      <Button
        :label="$t('button.cancel')"
        text
        :disabled="supporterSaving"
        data-testid="team-supporter-disable-cancel"
        @click="onSupporterDisableCancel"
      />
      <Button
        :label="$t('scope_settings.supporter.disableConfirm.title')"
        severity="danger"
        :loading="supporterSaving"
        :disabled="supporterSaving"
        data-testid="team-supporter-disable-confirm"
        @click="onSupporterDisableConfirm"
      />
    </template>
  </Dialog>

  <TeamExtendedProfileDisplay
    :team-id="teamId"
    :is-admin-or-deputy="isAdmin"
  />
</template>
