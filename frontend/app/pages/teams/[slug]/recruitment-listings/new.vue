<script setup lang="ts">
import { ref } from 'vue'
import type {
  CreateRecruitmentListingRequest,
  RecruitmentCategoryResponse,
} from '~/types/recruitment'
import type { FriendTargetInput, RegionInput } from '~/types/market'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const router = useRouter()
const { t, te } = useI18n()
const api = useRecruitmentApi()
const { success, error } = useNotification()

const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { state: accessState, reload: reloadAccess } = useRecruitmentCreateAccess('team', teamSlug)
const templateMode = ref(false)
const templateOpened = ref(false)
const templateSaving = ref(false)
const categories = ref<RecruitmentCategoryResponse[]>([])
const loading = ref(false)

// F22.1 市（Market）拡張フィールド
const marketPrefectureCode = ref<string | null>(null)
const marketCityCode = ref<string | null>(null)
const marketRegions = ref<RegionInput[]>([])
const marketVisibility = ref<'PUBLIC' | 'FRIEND_TEAMS_ONLY'>('PUBLIC')
const marketFriendTargets = ref<FriendTargetInput[]>([])

/**
 * BE エラーレスポンスから payee 系エラーコードを取り出し i18n メッセージにマップする。
 * PAYMENT_C011/012/013 以外は null を返し、呼び出し側で汎用エラーにフォールバックさせる。
 */
function resolvePayeeErrorMessage(e: unknown): string | null {
  const code = (e as { data?: { error?: { code?: string } } })?.data?.error?.code
  if (!code) return null
  // PAYMENT_C011〜013 のみ payee 専用メッセージにマップ
  if (code === 'PAYMENT_C011' || code === 'PAYMENT_C012' || code === 'PAYMENT_C013') {
    return t(`recruitment.payee.${code}`)
  }
  return null
}

async function loadCategories() {
  try {
    const result = await api.listCategories()
    categories.value = result.data
  } catch {
    error(t('error.unknown'))
  }
}

async function onSubmit(body: CreateRecruitmentListingRequest) {
  if (loading.value || templateSaving.value) return
  loading.value = true
  try {
    // 市拡張フィールドをマージ（visibility は MarketListingFormExtension が管理）
    const fullBody: CreateRecruitmentListingRequest = {
      ...body,
      visibility: marketVisibility.value,
      prefectureCode: marketPrefectureCode.value,
      cityCode: marketCityCode.value,
      regions: marketRegions.value,
      friendTargets:
        marketVisibility.value === 'FRIEND_TEAMS_ONLY' ? marketFriendTargets.value : [],
    }
    const result = await api.createListing(teamSlug.value, fullBody)
    // F22.1 市: visibility=PUBLIC の札は publish 時に配信対象へ PUBLIC_FEED を含むことが必須（BE §5.1 RECRUITMENT_207）。
    //   BE の create は配信対象を保存しない設計のため、作成直後に PUBLIC_FEED を配信対象として登録しておく。
    //   これを怠ると publish が RECRUITMENT_204（配信対象 0 件）で失敗し、PUBLIC 札が市に出ない。
    //   FRIEND_TEAMS_ONLY は friendTargets で配信するため distribution-targets は設定しない（MARKET_005 併用不可）。
    if (marketVisibility.value === 'PUBLIC') {
      await api.setDistributionTargets(result.data.id, { targetTypes: ['PUBLIC_FEED'] })
    }
    success(t('recruitment.action.create'))
    router.push(`/recruitment-listings/${result.data.id}`)
  } catch (e) {
    // payee 系エラー（PAYMENT_C011/012/013）は専用 i18n メッセージで表示
    const payeeMsg = resolvePayeeErrorMessage(e)
    if (payeeMsg) {
      error(payeeMsg)
    } else {
      // その他のエラーは汎用ハンドラへ（エラーを握り潰さない）
      const code = (e as { data?: { error?: { code?: string } } })?.data?.error?.code
      const errKey = `recruitment.error.${code}`
      error(code && te(errKey) ? t(errKey) : t('error.unknown'))
    }
  } finally {
    loading.value = false
  }
}

onGateOk(() => {
  void loadCategories()
  void reloadAccess()
})
watch(teamSlug, () => {
  templateMode.value = false
  templateOpened.value = false
  templateSaving.value = false
})

function toggleTemplateMode() {
  templateOpened.value = true
  templateMode.value = !templateMode.value
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div class="container mx-auto max-w-2xl p-4">
    <PageHeader :title="t('market.page.newListing')" class="mb-4" />
    <!-- 作成権限（MANAGE_RECRUITMENTS）の確定前・取得失敗・権限不足ではフォームを描画しない -->
    <div v-if="accessState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="accessState === 'error'" @retry="reloadAccess" />
    <DashboardErrorState v-else-if="accessState === 'denied'" kind="forbidden" />
    <template v-else>
    <Button
      class="mb-4"
      type="button"
      outlined
      :disabled="loading || templateSaving"
      :label="t(templateMode ? 'recruitment.management.createManually' : 'recruitment.management.createFromTemplate')"
      @click="toggleTemplateMode"
    />
    <RecruitmentTemplateApply v-if="templateOpened" v-show="templateMode" :key="teamSlug" scope="TEAM" :slug="teamSlug" :categories="categories" @update:saving="templateSaving = $event" />
    <div v-show="!templateMode">

      <!-- 市拡張: 地域・公開範囲・フレンド宛先 -->
      <div class="mb-6 rounded-lg border border-surface-200 bg-white p-4">
        <MarketListingFormExtension
          :scope-type="'TEAM'"
          :scope-id="teamSlug"
          @update:prefecture-code="marketPrefectureCode = $event"
          @update:city-code="marketCityCode = $event"
          @update:regions="marketRegions = $event"
          @update:visibility="marketVisibility = $event"
          @update:friend-targets="marketFriendTargets = $event"
        />
      </div>
      <!-- 既存フォーム（visibility セレクタを非表示: 市拡張側で管理） -->
      <RecruitmentListingForm
        :categories="categories"
        :loading="loading"
        :hide-visibility="true"
        scope-type="TEAM"
        :scope-id="teamSlug"
        @submit="onSubmit"
      />
    </div>
    </template>
  </div>
    </template>
  </div>
</template>
