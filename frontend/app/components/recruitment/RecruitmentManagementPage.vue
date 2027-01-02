<script setup lang="ts">
import type { RecruitmentManagementScope } from '~/types/recruitment'
import { isScopeNotFound } from '~/utils/loadError'

const props = defineProps<{
  scope: RecruitmentManagementScope
  slug: string
  teamNumericId?: number
  kind: 'templates' | 'policies'
}>()
const { t } = useI18n()
const scopeType = props.scope === 'TEAM' ? 'team' : 'organization'
const { canManageScope, canManageRecruitments, roleName, loadPermissions } = useRoleAccess(scopeType, props.slug)
/**
 * 画面を使えるか。テンプレートの管理は募集の管理と同じ門（BE の canManageRecruitments。CMP-261217-1436）、
 * キャンセルポリシーの管理は引き続き ADMIN・DEPUTY_ADMIN のロール（F03.11 §13。別件で見直す）。
 */
const canUse = computed(() => props.kind === 'templates' ? canManageRecruitments.value : canManageScope.value)
const { resolveOrganizationNumericId } = useOrganizationNumericId()
const loading = ref(true)
/**
 * 使えない理由。forbidden は在籍者で権限なし（BE は 403 を返すので、権限がない旨を出す）、
 * notFound は在籍していない人（SYSTEM_ADMIN を含む。BE は部外者に不在と同じ応答を返すので、見つからない表示）。
 */
const denied = ref<'forbidden' | 'notFound' | null>(null)
const loadError = shallowRef<unknown>(null)
const numericId = ref<string>()
const title = computed(() => t(props.kind === 'templates' ? 'recruitment.management.templates' : 'recruitment.management.policies'))
const listPath = computed(() => `/${props.scope === 'TEAM' ? 'teams' : 'organizations'}/${props.slug}/recruitment-listings`)

async function load() {
  loading.value = true
  denied.value = null
  loadError.value = null
  numericId.value = undefined
  try {
    const permission = await loadPermissions()
    if (!permission.ok) throw permission.error
    if (!canUse.value) {
      // キャンセルポリシーは従来どおり見つからない表示（本件の範囲外）
      denied.value = props.kind === 'templates' && roleName.value ? 'forbidden' : 'notFound'
      return
    }
    if (props.scope === 'TEAM') {
      if (!props.teamNumericId) throw new Error('Team numericId missing')
      numericId.value = String(props.teamNumericId)
    } else {
      numericId.value = await resolveOrganizationNumericId(props.slug)
    }
  } catch (e) {
    if (isScopeNotFound(e)) denied.value = 'notFound'
    else loadError.value = e
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <ScopeNotFound v-if="denied === 'notFound'" />
  <div v-else class="mx-auto max-w-4xl space-y-4 p-4">
    <NuxtLink :to="listPath" class="inline-flex min-h-11 items-center gap-2 text-primary hover:underline">
      <i class="pi pi-arrow-left" aria-hidden="true" />
      {{ t('recruitment.page.teamRecruitmentListings') }}
    </NuxtLink>
    <PageHeader :title="title" />
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="denied === 'forbidden'" kind="forbidden" testid="recruitment-management-forbidden" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
    <template v-else-if="numericId && canUse">
      <RecruitmentTemplateManagement v-if="kind === 'templates'" :scope="scope" :scope-id="numericId" />
      <RecruitmentCancellationPolicyManagement v-else-if="scope === 'TEAM'" :scope-id="numericId" />
    </template>
  </div>
</template>
