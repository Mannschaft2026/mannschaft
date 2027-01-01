<script setup lang="ts">
import { getLoadErrorHttpStatus, isScopeNotFound } from '~/utils/loadError'
import { resolveSlugRedirectPath } from '~/utils/slugRedirect'

definePageMeta({ layout: 'organization', middleware: 'auth' })

const route = useRoute()
const orgSlug = String(route.params.slug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('organization', orgSlug)
const { getOrganization } = useOrganizationApi()
const { handleApiError } = useErrorHandler()
const { resolveSlug } = useSlugRedirect()
const { markIfDenied } = useScopeNotFound()

// 入場判定（チームの useTeamAccessGate と同じ。判定が通るまで本文の API は呼ばない）。
// 403/404 は親シェルへ伝え、「見つかりません」（またはサポーターの入口）は親が描く。
const gateState = ref<'loading' | 'ok' | 'denied' | 'error'>('loading')
const gateError = shallowRef<unknown>(null)

async function loadGate() {
  gateState.value = 'loading'
  try {
    await getOrganization(orgSlug)
    gateState.value = 'ok'
    void loadPermissions()
  } catch (e) {
    if (!isScopeNotFound(e)) {
      gateError.value = e
      gateState.value = 'error'
      handleApiError(e)
      return
    }
    if (getLoadErrorHttpStatus(e) === 404) {
      const target = await resolveSlugRedirectPath(route.path, resolveSlug)
      if (target) {
        await navigateTo({ path: target, query: route.query, hash: route.hash }, { redirectCode: 301, replace: true })
        return
      }
    }
    gateState.value = 'denied'
    markIfDenied(e)
  }
}

onMounted(() => loadGate())
</script>

<template>
  <div>
    <div v-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="loadGate" />
    <template v-else-if="gateState === 'ok'">
      <PageHeader :title="$t('kb.common.title')" />
      <KbWorkspace scope-type="organizations" :scope-id="orgSlug" :can-manage="isAdminOrDeputy" />
    </template>
  </div>
</template>
