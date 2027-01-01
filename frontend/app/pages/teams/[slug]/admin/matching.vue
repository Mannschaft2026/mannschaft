<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type { MatchProposalResponse, MatchRequestResponse } from '~/types/matching'
import type { PageMeta } from '~/types/api'

definePageMeta({
  layout: 'team',
  middleware: ['auth', 'admin-console'],
})

const PAGE_SIZE = 20
const emptyMeta = (): PageMeta => ({ page: 0, size: PAGE_SIZE, total: 0, totalPages: 0 })
const route = useRoute()
const { t, locale } = useI18n()
const { getTeamRequests, getRequest, getProposals, acceptProposal, rejectProposal } = useMatchingApi()
const { success, error } = useNotification()

const teamSlug = computed(() => String(route.params.slug))
const { team, state: teamAccess, error: teamAccessError, load: loadTeam } = useTeamAccessGate(teamSlug)
/** 任意クエリは未指定・不正値を同じ null に正規化する。NaN の比較は常に false となり、後着防止ガードを永久に閉じてしまう。 */
function optionalPositiveInteger(value: unknown): number | null {
  const parsed = Number(value)
  return Number.isInteger(parsed) && parsed > 0 ? parsed : null
}
const requestId = computed(() => optionalPositiveInteger(route.query.requestId))
const proposalId = computed(() => optionalPositiveInteger(route.query.proposalId))
const requests = ref<MatchRequestResponse[]>([])
const requestsMeta = ref<PageMeta>(emptyMeta())
const selectedRequest = ref<MatchRequestResponse | null>(null)
const proposals = ref<MatchProposalResponse[]>([])
const proposalsMeta = ref<PageMeta>(emptyMeta())
const loading = ref(true)
const loadFailed = ref(false)
const notFound = ref(false)
const busyProposalId = ref<number | null>(null)
const acceptTarget = ref<MatchProposalResponse | null>(null)
const acceptDialogVisible = ref(false)
const mutationInFlight = ref(false)
let generation = 0
let proposalPageGeneration = 0
let mutationGeneration = 0

interface LoadContext {
  token: number
  slug: string
  requestId: number | null
  proposalId: number | null
}

function isCurrent(context: LoadContext): boolean {
  return context.token === generation
    && context.slug === teamSlug.value
    && teamAccess.value === 'ok'
    && context.requestId === requestId.value
    && context.proposalId === proposalId.value
}

function detailPath(id: number, proposal?: number): string {
  const query = new URLSearchParams({ tab: 'received', requestId: String(id) })
  if (proposal != null) query.set('proposalId', String(proposal))
  return `/teams/${teamSlug.value}/admin/matching?${query}`
}

async function loadRequestPage(page = 0): Promise<void> {
  if (teamAccess.value !== 'ok') return
  const context: LoadContext = {
    token: ++generation, slug: teamSlug.value, requestId: requestId.value, proposalId: proposalId.value,
  }
  // 募集を切り替えた後に、以前の募集のページ操作が描画を上書きしないよう無効化する。
  proposalPageGeneration += 1
  loading.value = true
  loadFailed.value = false
  notFound.value = false
  selectedRequest.value = null
  proposals.value = []
  try {
    const teamId = team.value?.numericId
    if (teamId == null) throw new Error('team numeric id is unavailable')
    const result = await getTeamRequests(teamId, { page, size: PAGE_SIZE })
    if (!isCurrent(context)) return
    requests.value = result.data
    requestsMeta.value = result.meta

    if (context.requestId == null) return
    const request = await getRequest(context.requestId)
    if (!isCurrent(context)) return
    // URL の requestId は、この管理チームの募集に限る。別スコープの応募一覧へ進ませない。
    if (request.data.team.id !== teamId) {
      notFound.value = true
      return
    }
    selectedRequest.value = request.data
    await loadProposalPage(0, context, request.data.id)
  } catch (cause) {
    if (!isCurrent(context)) return
    loadFailed.value = true
    error(t('matching.received.loadFailed'), String(cause))
  } finally {
    if (isCurrent(context)) loading.value = false
  }
}

async function loadProposalPage(page: number, context: LoadContext = {
  token: generation, slug: teamSlug.value, requestId: requestId.value, proposalId: proposalId.value,
}, parentId = selectedRequest.value?.id): Promise<void> {
  if (parentId == null) return
  const pageToken = ++proposalPageGeneration
  const isCurrentProposal = () => isCurrent(context) && pageToken === proposalPageGeneration
  try {
    const result = await getProposals(parentId, { page, size: PAGE_SIZE })
    if (!isCurrentProposal()) return
    proposals.value = result.data
    proposalsMeta.value = result.meta
    // コンテキストリンクは応募が初期ページ外でも開ける。全ページを既存ページング API で探索し、
    // 見つかったページだけ表示する（応募を単独取得する新 API は増やさない）。
    if (page === 0 && context.proposalId != null
      && !result.data.some((proposal) => proposal.id === context.proposalId && proposal.requestId === parentId)) {
      for (let candidate = 1; candidate < result.meta.totalPages; candidate += 1) {
        const next = await getProposals(parentId, { page: candidate, size: PAGE_SIZE })
        if (!isCurrentProposal()) return
        if (next.data.some((proposal) => proposal.id === context.proposalId && proposal.requestId === parentId)) {
          proposals.value = next.data
          proposalsMeta.value = next.meta
          return
        }
      }
      notFound.value = true
    }
  } catch (cause) {
    if (!isCurrentProposal()) return
    loadFailed.value = true
    error(t('matching.received.loadFailed'), String(cause))
  }
}

async function updateProposal(id: number, action: 'accept' | 'reject'): Promise<void> {
  if (!selectedRequest.value || mutationInFlight.value) return
  const token = ++mutationGeneration
  mutationInFlight.value = true
  busyProposalId.value = id
  try {
    if (action === 'accept') await acceptProposal(id)
    else await rejectProposal(id)
    success(t(action === 'accept' ? 'matching.received.accepted' : 'matching.received.rejected'))
    // 承諾は他応募を自動拒否し得るため、必ず同じ募集・一覧を再取得する。
    // 409 等の競合失敗時も、他管理者による更新結果を表示へ反映する。
    await loadRequestPage(requestsMeta.value.page)
  } catch (cause) {
    error(t('matching.received.updateFailed'), String(cause))
    // 競合（409）を含む失敗でも、相手の確定結果を古い表示のままにしない。
    await loadRequestPage(requestsMeta.value.page)
  } finally {
    // 旧リクエストの finally が次の操作の busy 状態を消さない。
    if (token === mutationGeneration) {
      busyProposalId.value = null
      mutationInFlight.value = false
    }
  }
}

function openAccept(proposal: MatchProposalResponse): void {
  acceptTarget.value = proposal
  acceptDialogVisible.value = true
}

async function confirmAccept(): Promise<void> {
  const target = acceptTarget.value
  if (!target) return
  acceptDialogVisible.value = false
  acceptTarget.value = null
  await updateProposal(target.id, 'accept')
}

function loadRequestPageFromPaginator(page: number): void {
  if (!loading.value && !mutationInFlight.value) void loadRequestPage(page)
}

function loadProposalPageFromPaginator(page: number): void {
  if (!loading.value && !mutationInFlight.value) void loadProposalPage(page)
}

watch(() => [teamSlug.value, teamAccess.value, requestId.value, proposalId.value], () => {
  // 戻る／URL直接変更で、前の募集に対する承諾確認を残さない。
  acceptDialogVisible.value = false
  acceptTarget.value = null
  if (teamAccess.value === 'ok') void loadRequestPage()
}, { immediate: true })
</script>

<template>
  <div class="space-y-6 p-4 md:p-6" data-testid="team-admin-matching-received">
    <PageHeader :title="t('matching.received.title')" :back-to="`/teams/${teamSlug}/admin`" :back-label="t('adminConsole.team.title')" />
    <ScopeDeniedEntry v-if="teamAccess === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <DashboardErrorState v-else-if="teamAccess === 'error'" :error="teamAccessError" @retry="loadTeam" />
    <PageLoading v-else-if="teamAccess === 'loading' || loading" />
    <DashboardErrorState v-else-if="loadFailed" @retry="loadRequestPage(requestsMeta.page)" />
    <template v-else-if="notFound">
      <DashboardEmptyState :message="t('matching.received.notFound')" />
    </template>
    <template v-else>
      <section>
        <h2 class="mb-3 text-lg font-semibold">{{ t('matching.received.requests') }}</h2>
        <DashboardEmptyState v-if="requests.length === 0" :message="t('matching.received.empty')" />
        <div v-else class="space-y-2">
          <NuxtLink v-for="request in requests" :key="request.id" :to="detailPath(request.id)" class="block rounded border p-3 hover:bg-surface-50">
            <div class="font-medium">{{ request.content.title }}</div>
            <div class="text-sm text-surface-500">{{ t('matching.received.proposalCount', { count: request.status.proposalCount }) }}</div>
          </NuxtLink>
        </div>
        <Paginator v-if="requestsMeta.totalPages > 1" :disabled="loading || mutationInFlight" :rows="requestsMeta.size" :first="requestsMeta.page * requestsMeta.size" :total-records="requestsMeta.total" @page="(event: { page: number }) => loadRequestPageFromPaginator(event.page)" />
      </section>
      <section v-if="selectedRequest" class="space-y-3">
        <h2 class="text-lg font-semibold">{{ selectedRequest.content.title }}</h2>
        <DashboardEmptyState v-if="proposals.length === 0" :message="t('matching.received.emptyProposals')" />
        <article v-for="proposal in proposals" :key="proposal.id" class="rounded border p-3" :class="{ 'ring-2 ring-primary': proposal.id === proposalId }">
          <div class="font-medium">{{ proposal.proposingTeamName ?? proposal.proposingTeamId }}</div>
          <div class="text-sm text-surface-500">{{ t(`matching.received.status.${proposal.status.status}`) }}</div>
          <p v-if="proposal.content.message" class="mt-1 whitespace-pre-wrap">{{ proposal.content.message }}</p>
          <p v-if="proposal.content.proposedVenue" class="mt-1 text-sm">{{ t('matching.received.venue') }}: {{ proposal.content.proposedVenue }}</p>
          <ul v-if="proposal.proposedDates.length" class="mt-1 list-disc pl-5 text-sm">
            <li v-for="date in proposal.proposedDates" :key="date.id">
              {{ formatNumericLocalDate(date.proposedDate, locale) }} {{ date.proposedTimeFrom ?? '' }}{{ date.proposedTimeTo ? ` - ${date.proposedTimeTo}` : '' }}
            </li>
          </ul>
          <div v-if="proposal.status.status === 'PENDING'" class="mt-3 flex gap-2">
            <Button data-testid="matching-received-accept" :label="t('matching.received.accept')" :disabled="mutationInFlight" :loading="busyProposalId === proposal.id" @click="openAccept(proposal)" />
            <Button :label="t('matching.received.reject')" severity="secondary" :disabled="mutationInFlight" :loading="busyProposalId === proposal.id" @click="updateProposal(proposal.id, 'reject')" />
          </div>
        </article>
        <Paginator v-if="proposalsMeta.totalPages > 1" :disabled="loading || mutationInFlight" :rows="proposalsMeta.size" :first="proposalsMeta.page * proposalsMeta.size" :total-records="proposalsMeta.total" @page="(event: { page: number }) => loadProposalPageFromPaginator(event.page)" />
      </section>
    </template>
    <Dialog v-model:visible="acceptDialogVisible" modal :header="t('matching.received.acceptConfirmTitle')" :style="{ width: '30rem' }">
      <p>{{ t('matching.received.acceptConfirmBody') }}</p>
      <template #footer>
        <Button :label="t('matching.received.cancel')" text @click="acceptDialogVisible = false; acceptTarget = null" />
        <Button data-testid="matching-received-accept-confirm" :label="t('matching.received.accept')" :disabled="mutationInFlight" :loading="busyProposalId === acceptTarget?.id" @click="confirmAccept" />
      </template>
    </Dialog>
  </div>
</template>
