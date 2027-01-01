<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import type {
  RecruitmentDistributionTargetType,
  RecruitmentListingResponse,
  RecruitmentParticipantResponse,
} from '~/types/recruitment'
import { getLoadErrorHttpStatus, isScopeNotFound } from '~/utils/loadError'
import { canPublishToRecruitmentTargets, canSaveRecruitmentTargets, getRecruitmentVisibilityKey } from '~/utils/recruitmentDistribution'

definePageMeta({ key: route => route.path })

const route = useRoute()
const { t } = useI18n()
const { formatDateTime } = useDatetime()
const api = useRecruitmentApi()
const { success, error } = useNotification()
const authStore = useAuthStore()
const { handleApiError } = useErrorHandler()

const listingId = computed(() => Number(route.params.id))
const listing = ref<RecruitmentListingResponse | null>(null)
const loading = ref(false)
const myParticipation = ref<RecruitmentParticipantResponse | null>(null)
const cancelling = ref(false)
// 参加状況が取れていない間は「未申込」と区別できないため、申込・取消の操作を出さない。
const participationLoaded = ref(false)
const participationError = shallowRef<unknown>(null)
const loadError = shallowRef<unknown>(null)
const loadErrorNotFound = computed(() => getLoadErrorHttpStatus(loadError.value) === 404)

const scopedListing = computed(() => listing.value?.scopeType === 'TEAM' || listing.value?.scopeType === 'ORGANIZATION')
const scopedDraft = computed(() => listing.value?.status === 'DRAFT' && scopedListing.value)
/**
 * チーム・組織の募集を管理できるか（CMP-261217-1436）。BE の募集管理の門（在籍中の ADMIN か MANAGE_RECRUITMENTS を持つ
 * 在籍中の DEPUTY_ADMIN）と同じ判定の配信対象の取得が通ったときだけ true。詳細画面はスコープの slug を持たず
 * me/permissions を引けないため、門そのものの応答で判定する（在籍者で権限なし・公開中の募集の部外者は 403、
 * 非公開の募集の部外者は 404。いずれも管理操作を出さない）。
 */
const canManageTargets = ref(false)
const targetsError = shallowRef<unknown>(null)
const targetsLoading = ref(false)
const targetsSaving = ref(false)
const savedTargets = ref<RecruitmentDistributionTargetType[]>([])
const targets = ref<RecruitmentDistributionTargetType[]>([])
const hasTargetChanges = computed(() => targets.value.length !== savedTargets.value.length
  || targets.value.some(target => !savedTargets.value.includes(target)))
const canSaveTargets = computed(() => !!listing.value && hasTargetChanges.value
  && canSaveRecruitmentTargets(listing.value.visibility, targets.value))
const savedTargetsReady = computed(() => !!listing.value
  && canPublishToRecruitmentTargets(listing.value.visibility, savedTargets.value))
const draftCanPublish = computed(() => listing.value?.status === 'DRAFT'
  && (!scopedDraft.value || canManageTargets.value))

async function loadTargets() {
  if (!scopedListing.value || !isSignedIn.value || targetsLoading.value) return
  targetsLoading.value = true
  targetsError.value = null
  canManageTargets.value = false
  try {
    const result = await api.getDistributionTargets(listingId.value)
    savedTargets.value = result.data.map(target => target.targetType)
    targets.value = [...savedTargets.value]
    canManageTargets.value = true
  } catch (e) {
    if (!isScopeNotFound(e)) targetsError.value = e
  } finally {
    targetsLoading.value = false
  }
}

async function saveTargets() {
  if (!canManageTargets.value || !canSaveTargets.value || targetsSaving.value) return
  targetsSaving.value = true
  try {
    const result = await api.setDistributionTargets(listingId.value, { targetTypes: targets.value })
    savedTargets.value = result.data.map(target => target.targetType)
    targets.value = [...savedTargets.value]
    success(t('recruitment.management.targetsSaved'))
  } catch (e) {
    handleApiError(e)
    if (isScopeNotFound(e)) canManageTargets.value = false
  } finally {
    targetsSaving.value = false
  }
}

/**
 * 自分が札主（募集主）か。個人札（PERSONAL）の作成者本人を判定する。
 */
const isOwner = computed(
  () => !!listing.value
    && authStore.currentUser?.id != null
    && listing.value.createdBy === authStore.currentUser.id,
)
const isSignedIn = computed(() => authStore.currentUser?.id != null)

/**
 * 取り下げ・参加者管理（申込の確定）を出すか。チーム・組織の募集は作成者かどうかではなく募集管理の門で判定する
 * （権限を持つ DEPUTY_ADMIN は他人の札も管理でき、権限を失った作成者は自分の札でも管理できない。CMP-261217-1436）。
 * 個人札は従来どおり作成者本人。
 */
const canManageListing = computed(() => scopedListing.value ? canManageTargets.value : isOwner.value)

/** 自分の参加状態を確認する。 */
async function loadParticipation() {
  try {
    const myList = await api.listMyActiveParticipations()
    myParticipation.value = myList.data.find((p) => p.listingId === listingId.value) ?? null
    participationError.value = null
    participationLoaded.value = true
  }
  catch (e) {
    participationLoaded.value = false
    participationError.value = e
  }
}

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const result = await api.getListing(listingId.value)
    listing.value = result.data
    void loadTargets()
    await loadParticipation()
  }
  catch (e) {
    // 初回の失敗と、再取得で見られなくなった場合（403/404）は画面の表示を置き換える。
    // それ以外の再取得の失敗は、表示中の内容を残して通知する。
    if (!listing.value || isScopeNotFound(e)) {
      listing.value = null
      loadError.value = e
    }
    else {
      handleApiError(e)
    }
  }
  finally {
    loading.value = false
  }
}

async function onPublish() {
  if (!draftCanPublish.value || loading.value || targetsSaving.value
    || (scopedDraft.value && (!savedTargetsReady.value || hasTargetChanges.value))) return
  loading.value = true
  try {
    const result = await api.publishListing(listingId.value)
    listing.value = result.data
    success(t('recruitment.action.publish'))
  }
  catch (e) {
    error(String(e))
  }
  finally {
    loading.value = false
  }
}

async function onCancel() {
  if (!listing.value || !window.confirm(t('recruitment.confirmModal.cancel.message'))) return
  cancelling.value = true
  try {
    const result = listing.value.scopeType === 'PERSONAL'
      ? await api.cancelMyMarketListing(listingId.value, { reason: t('recruitment.action.cancelListing') })
      : await api.cancelListing(listingId.value, { reason: t('recruitment.action.cancelListing') })
    listing.value = result.data
    success(t('recruitment.action.cancelledListing'))
  }
  catch (e) {
    error(String(e))
  }
  finally {
    cancelling.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div v-if="loading && !listing" class="flex justify-center p-8">
    <LoadingBounce />
  </div>

  <div v-else-if="listing" class="container mx-auto max-w-3xl p-4">
    <div class="mb-4">
      <h1 class="text-2xl font-bold">
        {{ listing.title }}
      </h1>
      <div class="mt-1 flex gap-2">
        <Tag :value="t(`recruitment.status.${listing.status.toLowerCase()}`)" />
        <Tag :value="t(`recruitment.participationType.${listing.participationType.toLowerCase()}`)" severity="info" />
      </div>
    </div>

    <div v-if="listing.description" class="mb-4 whitespace-pre-wrap text-gray-700">
      {{ listing.description }}
    </div>

    <div class="mb-4 grid grid-cols-2 gap-3 rounded border border-gray-200 p-4">
      <div>
        <div class="text-xs text-gray-500">
          {{ t('recruitment.field.startAt') }}
        </div>
        <div>{{ formatDateTime(listing.startAt) || '—' }}</div>
      </div>
      <div>
        <div class="text-xs text-gray-500">
          {{ t('recruitment.field.endAt') }}
        </div>
        <div>{{ formatDateTime(listing.endAt) || '—' }}</div>
      </div>
      <div>
        <div class="text-xs text-gray-500">
          {{ t('recruitment.field.applicationDeadline') }}
        </div>
        <div>{{ formatDateTime(listing.applicationDeadline) || '—' }}</div>
      </div>
      <div>
        <div class="text-xs text-gray-500">
          {{ t('recruitment.field.capacity') }}
        </div>
        <div>{{ listing.confirmedCount }} / {{ listing.capacity }}</div>
      </div>
      <div v-if="listing.location" class="col-span-2">
        <div class="text-xs text-gray-500">
          {{ t('recruitment.field.location') }}
        </div>
        <div>{{ listing.location }}</div>
      </div>
      <div v-if="listing.paymentEnabled && listing.price != null" class="col-span-2">
        <div class="text-xs text-gray-500">
          {{ t('recruitment.field.price') }}
        </div>
        <div class="text-lg font-semibold">
          ¥{{ listing.price.toLocaleString() }}
        </div>
      </div>
    </div>

    <p v-if="scopedDraft && canManageTargets" class="mb-2">
      {{ t('recruitment.field.visibility') }} · {{ t(getRecruitmentVisibilityKey(listing.visibility)) }}
    </p>
    <SectionCard v-if="scopedDraft && (targetsError || (canManageTargets && listing.visibility !== 'FRIEND_TEAMS_ONLY'))" class="mb-4">
      <DashboardErrorState v-if="targetsError" :error="targetsError" @retry="loadTargets" />
      <template v-else-if="listing.visibility !== 'FRIEND_TEAMS_ONLY'">
        <RecruitmentDistributionTargetSelector v-model="targets" :visibility="listing.visibility" :disabled="targetsSaving || loading" />
        <Button
          class="mt-3"
          :label="t('recruitment.management.saveTargets')"
          :loading="targetsSaving"
          :disabled="!canSaveTargets || loading"
          @click="saveTargets"
        />
      </template>
    </SectionCard>

    <div class="flex flex-wrap gap-2">
      <Button
        v-if="draftCanPublish"
        :disabled="loading || targetsSaving || (scopedDraft && (!savedTargetsReady || hasTargetChanges))"
        :label="t('recruitment.action.publish')"
        icon="pi pi-send"
        @click="onPublish"
      />
      <Button
        v-if="canManageListing && !['CANCELLED', 'AUTO_CANCELLED', 'COMPLETED'].includes(listing.status)"
        :label="t('recruitment.action.cancelListing')"
        icon="pi pi-times"
        severity="danger"
        outlined
        :loading="cancelling"
        data-testid="recruitment-listing-cancel"
        @click="onCancel"
      />
      <RecruitmentApplicationButton
        v-if="participationLoaded"
        :listing="listing"
        :my-participant-id="myParticipation?.id"
        :my-participant-status="myParticipation?.status"
        @applied="load"
        @cancelled="load"
      />
    </div>

    <DashboardErrorState
      v-if="participationError"
      :error="participationError"
      :title="t('recruitment.detail.participationError.title')"
      :message="t('recruitment.detail.participationError.message')"
      :show-retry="true"
      testid="recruitment-participation-load-error"
      @retry="loadParticipation"
    />

    <!-- 管理できないまま判定の取得に失敗したとき（下書き以外。下書きは配信対象の枠に出す）。 -->
    <DashboardErrorState
      v-if="!scopedDraft && scopedListing && targetsError"
      :error="targetsError"
      :title="t('recruitment.detail.manageAccessError.title')"
      :message="t('recruitment.detail.manageAccessError.message')"
      :show-retry="true"
      testid="recruitment-manage-access-error"
      @retry="loadTargets"
    />

    <!-- 募集の管理者（個人札は札主）の応募者管理。謝礼の決済確認は支払者本人の申込導線に置く。 -->
    <RecruitmentParticipantManager
      v-if="canManageListing"
      class="mt-6 border-t border-gray-200 pt-6"
      :listing-id="listingId"
    />
  </div>

  <div v-else-if="loadError" class="container mx-auto max-w-3xl p-4">
    <BackButton to="/recruitment-listings" :label="t('recruitment.detail.backToList')" />
    <DashboardErrorState
      :error="loadError"
      :title="loadErrorNotFound ? t('recruitment.detail.notFound.title') : undefined"
      :message="loadErrorNotFound ? t('recruitment.detail.notFound.message') : undefined"
      testid="recruitment-detail-load-error"
      @retry="load"
    />
  </div>
</template>
