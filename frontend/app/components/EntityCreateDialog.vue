<script setup lang="ts">
import type { PrefectureResponse, CityResponse } from '~/types/matching'
import type { SlugAvailabilityResponse, SlugUnavailableReason } from '~/types/slug'
import type { components } from '~/types/generated'
import { generateSlug, isSlugFormatValid } from '~/utils/slug'

type DuplicateNameCandidateView = components['schemas']['DuplicateNameCandidateView']
type DuplicateNameConfirmationErrorResponse =
  components['schemas']['DuplicateNameConfirmationErrorResponse']

// Codex検分是正: Record<string, unknown> ではなく生成型（BE DTO と1:1）で送信ボディを構築する。
// BE の CreateTeamRequest/CreateOrganizationRequest には未定義だが、EntityCreateDialog が
// 従来から送っている nameKana/nickname1/description/supporterEnabled は BE 側で無視される
// 追加フィールド（本PRの変更範囲外の既存挙動）。生成型のみでは表現できないため
// Record<string, unknown> との交差型で許容する。
type TeamCreateBody = components['schemas']['CreateTeamRequest'] & Record<string, unknown>
type OrganizationCreateBody = components['schemas']['CreateOrganizationRequest'] &
  Record<string, unknown>
type EntityCreateBody = TeamCreateBody | OrganizationCreateBody

const props = defineProps<{
  entityType: 'team' | 'organization'
  visible: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  created: [entity: { id: string; name: string; slug: string }]
}>()

const api = useApi()
const notification = useNotification()
const { handleApiError, getFieldErrors } = useErrorHandler()
const { getPrefectures, getCities } = useMatchingApi()
const { checkTeamSlugAvailable } = useTeamApi()
const { checkOrganizationSlugAvailable } = useOrganizationApi()
const authStore = useAuthStore()
const submitting = ref(false)
const supporterHelpVisible = ref(false)
const fieldErrors = ref<Record<string, string>>({})

const prefectures = ref<PrefectureResponse[]>([])
const cities = ref<CityResponse[]>([])
const selectedPref = ref<PrefectureResponse | null>(null)
// F22.1 Phase2 足場C 第三陣: 市区町村は名称だけでなくコードも保持する。
const selectedCity = ref<CityResponse | null>(null)
const citiesLoading = ref(false)

onMounted(async () => {
  try {
    const res = await getPrefectures()
    prefectures.value = res.data
  } catch {
    /* マスターデータ取得失敗は無視 */
  }
})

watch(selectedPref, async (pref) => {
  form.value.prefecture = pref?.name ?? ''
  form.value.prefectureCode = pref?.code ?? ''
  // 都道府県変更時は市区町村選択をリセット
  form.value.city = ''
  form.value.cityCode = ''
  selectedCity.value = null
  cities.value = []
  if (!pref) return
  citiesLoading.value = true
  try {
    const res = await getCities(pref.code)
    cities.value = res.data
  } catch {
    cities.value = []
  } finally {
    citiesLoading.value = false
  }
})

// 市区町村選択時は名称・コードの両方を form に反映する。
watch(selectedCity, (city) => {
  form.value.city = city?.name ?? ''
  form.value.cityCode = city?.code ?? ''
})

const isTeam = computed(() => props.entityType === 'team')
const title = computed(() => t(isTeam.value ? 'entity_create.create_team' : 'entity_create.create_organization'))

const form = ref({
  name: '',
  nameKana: '',
  nickname1: '',
  description: '',
  prefecture: '',
  city: '',
  // F22.1 Phase2 足場C 第三陣: 構造化地域コード（BE prefectureCode/cityCode camelCase と 1:1）。
  prefectureCode: '',
  cityCode: '',
  visibility: 'PUBLIC',
  supporterEnabled: false,
  // Team only
  template: 'OTHER',
  // Org only
  orgType: 'OTHER',
})

const { t } = useI18n()

/** チームの値を保ち、旧組織下書きの非公開意図と有効な公開範囲を復元する。 */
function requestVisibility(value: string): string {
  if (isTeam.value) return value
  if (value === 'MEMBERS_AND_ABOVE') return 'PRIVATE'
  return ['PUBLIC', 'PRIVATE'].includes(value) ? value : 'PUBLIC'
}

// === useFormDraft（ADHD配慮・チーム/組織作成フォームの自動保存）===
// entityTypeをキーに含めることでチーム・組織の下書きを分離する
const entityDraftKey = computed(
  () => `entity-create-draft-${authStore.currentUser?.id ?? 'guest'}-${props.entityType}`,
)

const slug = ref('')
const slugManuallyEdited = ref(false)

interface EntityDraftShape {
  name: string
  nameKana: string
  nickname1: string
  description: string
  visibility: string
  supporterEnabled: boolean
  template: string
  orgType: string
  slug?: string
  slugManuallyEdited?: boolean
}

const entityFormSnapshot = computed<EntityDraftShape>(() => ({
  name: form.value.name,
  nameKana: form.value.nameKana,
  nickname1: form.value.nickname1,
  description: form.value.description,
  visibility: form.value.visibility,
  supporterEnabled: form.value.supporterEnabled,
  template: form.value.template,
  orgType: form.value.orgType,
  slug: slug.value,
  slugManuallyEdited: slugManuallyEdited.value,
}))

const { clear: clearEntityDraft, restore: restoreEntityDraft } = useFormDraft<EntityDraftShape>(
  entityDraftKey.value,
  { source: entityFormSnapshot, debounceMs: 1000, autoRestore: false },
)

// === slug（村方式: ユーザーが任意入力。空欄なら BE が名前から自動生成） ===
type SlugStatus = 'idle' | 'checking' | 'available' | 'unavailable' | 'invalid'
const slugStatus = ref<SlugStatus>('idle')
// available=false のとき BE が返す理由コード。表示メッセージのマッピングに使う。
const slugReason = ref<SlugUnavailableReason | null>(null)
let slugCheckTimer: ReturnType<typeof setTimeout> | null = null
// 連打レースで古い応答が新しい結果を上書きしないようにする世代カウンタ。
let slugCheckSeq = 0

/** entityType に応じた可用性チェック EP を呼ぶ。 */
function checkSlugAvailable(target: string): Promise<SlugAvailabilityResponse> {
  return isTeam.value
    ? checkTeamSlugAvailable(target)
    : checkOrganizationSlugAvailable(target)
}

/** 名前入力に追従して slug を自動提案する（ユーザーが手動編集していない間のみ）。 */
watch(
  () => form.value.name,
  (name) => {
    if (slugManuallyEdited.value) return
    slug.value = generateSlug(name)
    scheduleSlugCheck()
  },
)

/** slug 入力欄の手動編集ハンドラ。以後は名前追従を停止し、可用性チェックを予約する。 */
function onSlugInput() {
  slugManuallyEdited.value = true
  slug.value = slug.value.trim()
  scheduleSlugCheck()
}

/** デバウンス（400ms）して可用性チェックを予約する。形式不正は即時表示し EP は叩かない。 */
function scheduleSlugCheck() {
  slugReason.value = null
  if (slugCheckTimer) {
    clearTimeout(slugCheckTimer)
    slugCheckTimer = null
  }
  const current = slug.value.trim()
  if (!current) {
    // 空欄は「BE が自動生成」なので未確認（idle）扱い。送信前ガードでも通す。
    slugStatus.value = 'idle'
    return
  }
  if (!isSlugFormatValid(current)) {
    slugStatus.value = 'invalid'
    return
  }
  slugStatus.value = 'checking'
  slugCheckTimer = setTimeout(() => {
    void runSlugCheck(current)
  }, 400)
}

/** 実際に可用性チェック EP を叩き、最新世代の応答だけを反映する。 */
async function runSlugCheck(target: string) {
  const seq = ++slugCheckSeq
  try {
    const res: SlugAvailabilityResponse = await checkSlugAvailable(target)
    if (seq !== slugCheckSeq) return // 古い応答は破棄
    if (res.available) {
      slugStatus.value = 'available'
      slugReason.value = null
    } else {
      slugStatus.value = 'unavailable'
      slugReason.value = res.reason ?? 'SLUG_ALREADY_TAKEN'
    }
  } catch {
    if (seq !== slugCheckSeq) return
    // 可用性チェック失敗は確定不能。送信は許容し、最終判定は BE 側エラーに委ねる。
    slugStatus.value = 'idle'
    slugReason.value = null
  }
}

/** 入力中の slug が「送信不可」状態か（形式不正・重複・予約語）。空欄/確認中/未確認は許容。 */
const slugBlocksSubmit = computed(
  () => slugStatus.value === 'invalid' || slugStatus.value === 'unavailable',
)

/** 可用性メッセージ。idle/checking では補助文言、それ以外は状態に応じた文言。 */
const slugMessage = computed<string | null>(() => {
  switch (slugStatus.value) {
    case 'checking':
      return t('slug.checking')
    case 'available':
      return t('slug.available')
    case 'invalid':
      return t('slug.format')
    case 'unavailable':
      return slugReason.value ? t(`slug.reason.${slugReason.value}`) : t('slug.unavailable')
    default:
      return null
  }
})

const visibilityOptions = computed(() => {
  if (isTeam.value) {
    return [
      { label: t('team_visibility.PUBLIC'), value: 'PUBLIC' },
      { label: t('team_visibility.GUESTS_AND_ABOVE'), value: 'GUESTS_AND_ABOVE' },
      { label: t('team_visibility.SUPPORTERS_AND_ABOVE'), value: 'SUPPORTERS_AND_ABOVE' },
      { label: t('team_visibility.MEMBERS_AND_ABOVE'), value: 'MEMBERS_AND_ABOVE' },
    ]
  }
  return [
    // BE OrganizationEntity.Visibility の実値（PUBLIC / PRIVATE）のみ。
    { label: t('organization_visibility.PUBLIC'), value: 'PUBLIC' },
    { label: t('organization_visibility.PRIVATE'), value: 'PRIVATE' },
  ]
})

// 対応する入力欄の近くに個別表示するフィールド。これ以外の fieldErrors は一覧で必ず表示する。
const INLINE_ERROR_FIELDS = ['name', 'slug', 'visibility']
const otherFieldErrors = computed(() =>
  Object.entries(fieldErrors.value).filter(([field]) => !INLINE_ERROR_FIELDS.includes(field)),
)

const { templateLabel } = useScopeLabels()
const templateOptions = computed(() => [
  { label: t('entity_create.team_types.CLUB'), value: 'CLUB' },
  { label: t('entity_create.team_types.CLINIC'), value: 'CLINIC' },
  { label: templateLabel.SCHOOL, value: 'SCHOOL' },
  { label: t('entity_create.team_types.CLASS'), value: 'CLASS' },
  { label: t('entity_create.team_types.COMMUNITY'), value: 'COMMUNITY' },
  { label: t('entity_create.team_types.COMPANY'), value: 'COMPANY' },
  { label: t('entity_create.team_types.FAMILY'), value: 'FAMILY' },
  { label: t('entity_create.team_types.RESTAURANT'), value: 'RESTAURANT' },
  { label: t('entity_create.team_types.BEAUTY'), value: 'BEAUTY' },
  { label: t('entity_create.team_types.STORE'), value: 'STORE' },
  { label: t('entity_create.team_types.VOLUNTEER'), value: 'VOLUNTEER' },
  { label: t('entity_create.team_types.NEIGHBORHOOD'), value: 'NEIGHBORHOOD' },
  { label: t('entity_create.team_types.CONDO'), value: 'CONDO' },
  { label: t('entity_create.team_types.OTHER'), value: 'OTHER' },
])

const orgTypeOptions = computed(() => [
  { label: t('entity_create.org_types.GOVERNMENT'), value: 'GOVERNMENT' },
  { label: t('entity_create.org_types.MUNICIPALITY'), value: 'MUNICIPALITY' },
  { label: t('entity_create.org_types.COMPANY'), value: 'COMPANY' },
  { label: t('entity_create.org_types.HOSPITAL'), value: 'HOSPITAL' },
  { label: t('entity_create.org_types.ASSOCIATION'), value: 'ASSOCIATION' },
  { label: t('entity_create.org_types.SCHOOL'), value: 'SCHOOL' },
  { label: t('entity_create.org_types.NPO'), value: 'NPO' },
  { label: t('entity_create.org_types.COMMUNITY'), value: 'COMMUNITY' },
  { label: t('entity_create.org_types.OTHER'), value: 'OTHER' },
])

// CMP-260901-1538 柱③-A: BE の同名確認フロー（409 DUPNAME_001）に対応するダイアログの状態。
const duplicateConfirmVisible = ref(false)
const duplicateCandidates = ref<DuplicateNameCandidateView[]>([])
const duplicateHiddenCount = ref(0)
const duplicateFingerprint = ref<string | null>(null)
// 確認ダイアログ表示中に再送信するための、直前に組み立てたリクエストボディを保持する。
let pendingSubmitBody: EntityCreateBody | null = null

watch(() => props.entityType, () => {
  form.value.visibility = 'PUBLIC'
  // 同名確認は元の作成対象・送信本文に属するため、種類の切替時に破棄する。
  duplicateConfirmVisible.value = false
  duplicateCandidates.value = []
  duplicateHiddenCount.value = 0
  duplicateFingerprint.value = null
  pendingSubmitBody = null
}, { flush: 'sync' })

function buildRequestBody(): EntityCreateBody {
  const trimmedSlug = slug.value.trim()
  const common = {
    name: form.value.name,
    // 村方式: 空欄なら slug を送らず BE の自動生成に委ねる。
    slug: trimmedSlug || undefined,
    nameKana: form.value.nameKana || undefined,
    nickname1: form.value.nickname1 || undefined,
    description: form.value.description || undefined,
    prefecture: form.value.prefecture || undefined,
    city: form.value.city || undefined,
    visibility: form.value.visibility,
    supporterEnabled: form.value.supporterEnabled,
  }
  if (isTeam.value) {
    const body: TeamCreateBody = {
      ...common,
      template: form.value.template,
      // F22.1 Phase2 足場C 第三陣: チーム作成時のみ構造化地域コードを送る
      // （BE CreateTeamRequest.prefectureCode/cityCode。組織作成 API は未対応のため送らない）。
      prefectureCode: form.value.prefectureCode || undefined,
      cityCode: form.value.cityCode || undefined,
    }
    return body
  }
  const body: OrganizationCreateBody = {
    ...common,
    orgType: form.value.orgType,
  }
  return body
}

/** 同名確認済み（confirmDuplicate=true + fingerprint）を付けて再送信するための共通ボディ加工。 */
function withDuplicateConfirmation(body: EntityCreateBody): EntityCreateBody {
  if (!duplicateFingerprint.value) return body
  return {
    ...body,
    confirmDuplicate: true,
    duplicateNameFingerprint: duplicateFingerprint.value,
  }
}

async function submit() {
  // 送信前ガード: 形式不正・重複・予約語の slug は送らない（空欄は BE 自動生成に委ねる）。
  if (slugBlocksSubmit.value) {
    fieldErrors.value = { slug: slugMessage.value ?? t('slug.format') }
    return
  }
  await performSubmit(buildRequestBody())
}

async function performSubmit(body: EntityCreateBody) {
  submitting.value = true
  fieldErrors.value = {}
  try {
    const endpoint = isTeam.value ? '/api/v1/teams' : '/api/v1/organizations'
    const response = await api<{ data: { id: string; name: string; slug: string } }>(endpoint, {
      method: 'POST',
      body,
    })
    clearEntityDraft()
    notification.success(t(isTeam.value ? 'entity_create.team_created' : 'entity_create.organization_created'))
    emit('created', response.data)
    emit('update:visible', false)
    resetForm()
  } catch (error) {
    const apiError = error as { data?: DuplicateNameConfirmationErrorResponse }
    // CMP-260901-1538 柱③-A: 409 DUPNAME_001 は確認ダイアログへ分岐する（フィールドエラー扱いにしない）。
    if (apiError?.data?.error?.code === 'DUPNAME_001' && apiError.data.error.details) {
      const details = apiError.data.error.details
      duplicateCandidates.value = details.visibleCandidates ?? []
      duplicateHiddenCount.value = details.hiddenCandidateCount ?? 0
      duplicateFingerprint.value = details.fingerprint ?? null
      pendingSubmitBody = body
      duplicateConfirmVisible.value = true
      return
    }
    // DUPNAME_002（ロック競合）はメッセージがそのまま「再試行してください」を含むため、
    // handleApiError の通常経路（BE message をそのまま通知）に委ねる。
    fieldErrors.value = getFieldErrors(error)
    if (Object.keys(fieldErrors.value).length === 0) {
      handleApiError(error, title.value)
    }
  } finally {
    submitting.value = false
  }
}

/** 確認ダイアログで「それでも作成する」を選んだ場合。fingerprint を付けて同じボディを再送する。 */
async function confirmDuplicateAndSubmit() {
  duplicateConfirmVisible.value = false
  if (!pendingSubmitBody) return
  const body = withDuplicateConfirmation(pendingSubmitBody)
  pendingSubmitBody = null
  await performSubmit(body)
}

function cancelDuplicateConfirm() {
  duplicateConfirmVisible.value = false
  pendingSubmitBody = null
  duplicateFingerprint.value = null
}

function resetForm() {
  form.value = {
    name: '',
    nameKana: '',
    nickname1: '',
    description: '',
    prefecture: '',
    city: '',
    prefectureCode: '',
    cityCode: '',
    visibility: 'PUBLIC',
    supporterEnabled: false,
    template: 'OTHER',
    orgType: 'OTHER',
  }
  selectedPref.value = null
  selectedCity.value = null
  cities.value = []
  fieldErrors.value = {}
  // slug 状態もリセット
  slug.value = ''
  slugManuallyEdited.value = false
  slugStatus.value = 'idle'
  slugReason.value = null
  if (slugCheckTimer) {
    clearTimeout(slugCheckTimer)
    slugCheckTimer = null
  }
  slugCheckSeq++
  // 同名確認フローの状態もリセットする。
  duplicateConfirmVisible.value = false
  duplicateCandidates.value = []
  duplicateHiddenCount.value = 0
  duplicateFingerprint.value = null
  pendingSubmitBody = null
}

function close() {
  emit('update:visible', false)
  resetForm()
}
// 初回の遅延mountでも開く処理を実行する。状態・watchの定義後に登録する。
// ダイアログが開いたときに下書きを復元する
watch(
  () => props.visible,
  (nowVisible) => {
    if (!nowVisible) {
      supporterHelpVisible.value = false
      return
    }
    const saved = restoreEntityDraft()
    if (saved) {
      // 旧下書きには手入力の印がないため、名前から候補を生成する。
      slugManuallyEdited.value = saved.slugManuallyEdited === true && typeof saved.slug === 'string'
      if (slugManuallyEdited.value && typeof saved.slug === 'string') {
        slug.value = saved.slug
        scheduleSlugCheck()
      }
      form.value.name = saved.name ?? ''
      form.value.nameKana = saved.nameKana ?? ''
      form.value.nickname1 = saved.nickname1 ?? ''
      form.value.description = saved.description ?? ''
      form.value.visibility = requestVisibility(saved.visibility ?? 'PUBLIC')
      form.value.supporterEnabled = saved.supporterEnabled ?? false
      form.value.template = saved.template ?? 'OTHER'
      form.value.orgType = saved.orgType ?? 'OTHER'
    }
  },
  { immediate: true },
)
</script>

<template>
  <Dialog
    :visible="visible"
    :header="title"
    :style="{ width: '500px' }"
    :pt="{ pcCloseButton: { root: { class: 'min-h-11 min-w-11' } } }"
    modal
    @update:visible="close"
  >
    <div class="flex flex-col gap-4">
      <!-- 名前 -->
      <div>
        <label class="mb-1 block text-sm font-medium"
          >{{ t('entity_create.name') }} <span class="text-red-500">*</span></label
        >
        <InputText v-model="form.name" class="min-h-11 w-full" :class="{ 'p-invalid': fieldErrors.name }" />
        <small v-if="fieldErrors.name" class="text-red-500">{{ fieldErrors.name }}</small>
      </div>

      <!-- URL（slug） -->
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('slug.label') }}</label>
        <InputText
          v-model="slug"
          class="min-h-11 w-full"
          :placeholder="t('slug.placeholder')"
          :class="{ 'p-invalid': slugBlocksSubmit || !!fieldErrors.slug }"
          data-testid="entity-create-slug"
          @input="onSlugInput"
        />
        <small class="mt-1 block text-gray-500">{{ t('slug.hint') }}</small>
        <small
          v-if="slugMessage"
          class="mt-1 block"
          :class="{
            'text-green-600': slugStatus === 'available',
            'text-red-500': slugStatus === 'invalid' || slugStatus === 'unavailable',
            'text-gray-500': slugStatus === 'checking',
          }"
          data-testid="entity-create-slug-message"
        >
          <i
            v-if="slugStatus === 'available'"
            class="pi pi-check mr-1"
          />
          <i
            v-else-if="slugStatus === 'invalid' || slugStatus === 'unavailable'"
            class="pi pi-times mr-1"
          />
          {{ slugMessage }}
        </small>
        <small v-if="fieldErrors.slug" class="mt-1 block text-red-500">{{ fieldErrors.slug }}</small>
      </div>

      <!-- 名前（カナ） -->
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('entity_create.name_kana') }}</label>
        <InputText v-model="form.nameKana" class="min-h-11 w-full" />
      </div>

      <!-- ニックネーム -->
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('entity_create.nickname') }}</label>
        <InputText v-model="form.nickname1" class="min-h-11 w-full" />
      </div>

      <!-- ジャンル（チームのみ） -->
      <div v-if="isTeam">
        <label class="mb-1 block text-sm font-medium">{{ t('entity_create.genre') }}</label>
        <Select
          v-model="form.template"
          :options="templateOptions"
          option-label="label"
          option-value="value"
          class="min-h-11 w-full"
        />
      </div>

      <!-- ジャンル（組織のみ） -->
      <div v-if="!isTeam">
        <label class="mb-1 block text-sm font-medium">{{ t('entity_create.genre') }}</label>
        <Select
          v-model="form.orgType"
          :options="orgTypeOptions"
          option-label="label"
          option-value="value"
          class="min-h-11 w-full"
        />
      </div>

      <!-- 公開設定 -->
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('entity_create.visibility') }}</label>
        <Select
          v-model="form.visibility"
          :options="visibilityOptions"
          option-label="label"
          option-value="value"
          class="min-h-11 w-full"
          :class="{ 'p-invalid': fieldErrors.visibility }"
          data-testid="entity-create-visibility"
        />
        <small v-if="fieldErrors.visibility" class="text-red-500">{{
          fieldErrors.visibility
        }}</small>
      </div>

      <!-- 都道府県 + 市区町村 -->
      <div class="grid grid-cols-2 gap-3">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('entity_create.prefecture') }}</label>
          <Select
            v-model="selectedPref"
            :options="prefectures"
            option-label="name"
            :placeholder="t('entity_create.select')"
            filter
            :filter-placeholder="t('entity_create.search_prefecture')"
            show-clear
            class="min-h-11 w-full"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('entity_create.city') }}</label>
          <Select
            v-model="selectedCity"
            :options="cities"
            option-label="name"
            :placeholder="t('entity_create.select_prefecture_first')"
            filter
            :filter-placeholder="t('entity_create.search_city')"
            show-clear
            :disabled="!selectedPref || citiesLoading"
            :loading="citiesLoading"
            class="min-h-11 w-full"
          />
        </div>
      </div>

      <!-- 説明 -->
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('entity_create.description') }}</label>
        <Textarea v-model="form.description" rows="3" class="w-full" />
      </div>

      <!-- サポーター有効 -->
      <div class="flex items-center gap-2">
        <ToggleSwitch v-model="form.supporterEnabled" input-id="entity-create-supporter" />
        <label
          for="entity-create-supporter"
          class="inline-flex min-h-11 min-w-11 items-center text-sm"
          data-testid="entity-create-supporter-label"
          >{{ t('entity_create.supporter_label') }}</label
        >
        <Button
          v-if="isTeam"
          type="button"
          icon="pi pi-question-circle"
          :aria-label="t('entity_create.supporter_help_title')"
          aria-haspopup="dialog"
          :aria-expanded="supporterHelpVisible"
          class="min-h-11 min-w-11 shrink-0"
          text
          rounded
          data-testid="entity-create-supporter-help"
          @click="supporterHelpVisible = true"
        />
      </div>

      <!-- 対応する入力欄が無い項目のエラーも取りこぼさず表示する -->
      <div
        v-if="otherFieldErrors.length"
        class="rounded border border-red-300 p-2 text-sm text-red-500"
        data-testid="entity-create-other-errors"
      >
        <p class="font-medium">{{ t('entity_create.error_heading') }}</p>
        <ul class="list-disc pl-5">
          <li v-for="[field, message] in otherFieldErrors" :key="field">
            {{ field }}: {{ message }}
          </li>
        </ul>
      </div>
    </div>

    <template #footer>
      <Button :label="t('button.cancel')" class="min-h-11 min-w-11" text @click="close" />
      <Button
        class="min-h-11 min-w-11"
        :label="title"
        icon="pi pi-check"
        :loading="submitting"
        :disabled="slugBlocksSubmit"
        data-testid="entity-create-submit"
        @click="submit"
      />
    </template>
  </Dialog>

  <Dialog
    v-if="isTeam"
    v-model:visible="supporterHelpVisible"
    modal
    :header="t('entity_create.supporter_help_title')"
    class="mx-4 w-full max-w-md"
    data-testid="entity-create-supporter-help-dialog"
  >
    <p class="text-sm">{{ t('entity_create.supporter_help_description') }}</p>
    <p class="mt-3 text-sm text-surface-600 dark:text-surface-300">
      {{ t('entity_create.supporter_help_creation') }}
    </p>
    <template #footer>
      <Button
        type="button"
        :label="t('button.close')"
        class="min-h-11"
        text
        @click="supporterHelpVisible = false"
      />
    </template>
  </Dialog>

  <!-- CMP-260901-1538 柱③-A: 同名確認ダイアログ（409 DUPNAME_001） -->
  <Dialog
    :visible="duplicateConfirmVisible"
    :header="t('duplicate_name.title', { entity: t(isTeam ? 'entity_create.team' : 'entity_create.organization') })"
    :style="{ width: '480px' }"
    :pt="{ pcCloseButton: { root: { class: 'min-h-11 min-w-11' } } }"
    modal
    data-testid="duplicate-name-confirm-dialog"
    @update:visible="cancelDuplicateConfirm"
  >
    <p class="mb-3 text-sm">
      {{ t('duplicate_name.description', { entity: t(isTeam ? 'entity_create.team' : 'entity_create.organization') }) }}
    </p>
    <ul v-if="duplicateCandidates.length" class="mb-3 list-disc pl-5 text-sm">
      <li v-for="candidate in duplicateCandidates" :key="candidate.id">
        {{ candidate.name }}
      </li>
    </ul>
    <p v-if="duplicateHiddenCount > 0" class="text-sm text-gray-500">
      {{
        t('duplicate_name.hidden_note', {
          entity: t(isTeam ? 'entity_create.team' : 'entity_create.organization'),
          count: duplicateHiddenCount,
        })
      }}
    </p>

    <template #footer>
      <Button
        class="min-h-11 min-w-11"
        :label="t('duplicate_name.cancel')"
        text
        data-testid="duplicate-name-cancel"
        @click="cancelDuplicateConfirm"
      />
      <Button
        class="min-h-11 min-w-11"
        :label="t('duplicate_name.confirm')"
        icon="pi pi-check"
        severity="warn"
        :loading="submitting"
        data-testid="duplicate-name-confirm"
        @click="confirmDuplicateAndSubmit"
      />
    </template>
  </Dialog>
</template>
