<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { AtRiskStudentResponse, EvaluationStatus, ResolveEvaluationRequest, DisclosureRequest, WithholdRequest } from '~/types/school'

definePageMeta({
  layout: 'team',
  middleware: 'auth',
})

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { t } = useI18n()

const {
  atRiskStudents,
  loading,
  listPhase,
  resolving,
  statusFilter,
  loadAtRiskStudents,
  resolveViolation,
} = useAttendanceEvaluation(teamSlug)

const evaluationApi = useAttendanceEvaluationApi()
const { executeDisclose, executeWithhold } = useAttendanceDisclosure()

const showResolveModal = ref(false)
const selectedEvaluationId = ref<number | undefined>(undefined)
const resolvingStudent = ref(false)

// 開示モーダル
const showDisclosureModal = ref(false)
const selectedDisclosureEvaluationId = ref<number | undefined>(undefined)
const disclosingStudent = ref(false)

// フィルター選択値（null = 全件）
const selectedStatus = ref<EvaluationStatus | null>(null)

const filterOptions = computed(() => [
  { label: t('school.requirements.filterAll'), value: null },
  { label: 'VIOLATION', value: 'VIOLATION' as EvaluationStatus },
  { label: 'RISK', value: 'RISK' as EvaluationStatus },
  { label: 'WARNING', value: 'WARNING' as EvaluationStatus },
])

async function reloadList(): Promise<void> {
  if (gateState.value !== 'ok') return
  await loadAtRiskStudents(teamSlug.value)
}

watch(selectedStatus, (status) => {
  statusFilter.value = status ? [status] : []
  void reloadList()
})

watch(teamSlug, () => {
  showResolveModal.value = false
  selectedEvaluationId.value = undefined
  showDisclosureModal.value = false
  selectedDisclosureEvaluationId.value = undefined
})

async function onResolve(student: AtRiskStudentResponse): Promise<void> {
  const team = teamSlug.value
  resolvingStudent.value = true
  try {
    const evaluations = await evaluationApi.getStudentEvaluations(student.studentUserId)
    if (team !== teamSlug.value || listPhase.value !== 'ready') return
    const target = evaluations.find(
      e => e.status === 'VIOLATION' && !e.resolvedAt,
    )
    if (target) {
      selectedEvaluationId.value = target.id
      showResolveModal.value = true
    }
  } finally {
    resolvingStudent.value = false
  }
}

async function onResolveSubmit(evaluationId: number, req: ResolveEvaluationRequest): Promise<void> {
  await resolveViolation(evaluationId, req.resolutionNote, teamSlug.value)
  showResolveModal.value = false
  selectedEvaluationId.value = undefined
}

async function onDisclose(student: AtRiskStudentResponse): Promise<void> {
  const team = teamSlug.value
  disclosingStudent.value = true
  try {
    const evaluations = await evaluationApi.getStudentEvaluations(student.studentUserId)
    if (team !== teamSlug.value || listPhase.value !== 'ready') return
    const target = evaluations.find(e => !e.resolvedAt)
    if (target) {
      selectedDisclosureEvaluationId.value = target.id
      showDisclosureModal.value = true
    }
  } finally {
    disclosingStudent.value = false
  }
}

async function onDisclosed(evaluationId: number, req: DisclosureRequest): Promise<void> {
  const team = teamSlug.value
  await executeDisclose(team, evaluationId, req, () => {
    void loadAtRiskStudents(team)
  })
  showDisclosureModal.value = false
  selectedDisclosureEvaluationId.value = undefined
}

async function onWithheld(evaluationId: number, req: WithholdRequest): Promise<void> {
  const team = teamSlug.value
  await executeWithhold(team, evaluationId, req, () => {
    void loadAtRiskStudents(team)
  })
  showDisclosureModal.value = false
  selectedDisclosureEvaluationId.value = undefined
}

onGateOk(reloadList)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div class="flex flex-col min-h-screen" data-testid="requirements-page">
    <header class="flex items-center gap-3 px-4 py-3 border-b border-surface-200 dark:border-surface-700 bg-surface-0 dark:bg-surface-900">
      <BackButton :to="`/teams/${teamSlug}`" :label="$t('common.back')" />
      <h1 class="text-lg font-bold m-0">
        {{ $t('school.requirements.title') }}
      </h1>
    </header>

    <main class="flex-1 p-4 max-w-4xl mx-auto w-full">
      <!-- フィルター行 -->
      <div class="mb-4" data-testid="requirements-filter">
        <SelectButton
          v-model="selectedStatus"
          :options="filterOptions"
          option-label="label"
          option-value="value"
          :allow-empty="false"
        />
      </div>

      <!-- ローディング中 -->
      <PageLoading v-if="loading || resolvingStudent || disclosingStudent" />

      <SchoolAttendanceForbidden v-else-if="listPhase === 'forbidden'" />

      <DashboardErrorState
        v-else-if="listPhase === 'error'"
        :title="$t('school.requirements.loadError')"
        testid="requirements-list-error"
        @retry="reloadList"
      />

      <!-- リスト -->
      <template v-else>
        <AtRiskStudentList
          :students="atRiskStudents"
          :loading="resolving"
          @resolve="onResolve"
        >
          <template #actions="{ student }">
            <Button
              :label="$t('school.disclosure.decide')"
              size="small"
              severity="secondary"
              outlined
              data-testid="disclosure-decide-btn"
              @click="onDisclose(student)"
            />
          </template>
        </AtRiskStudentList>
      </template>

      <!-- 解消モーダル -->
      <RequirementResolutionModal
        v-if="listPhase === 'ready'"
        v-model:visible="showResolveModal"
        :evaluation-id="selectedEvaluationId"
        @resolve="onResolveSubmit"
      />

      <!-- 開示判断モーダル -->
      <RequirementDisclosureDecisionModal
        v-if="listPhase === 'ready'"
        v-model:visible="showDisclosureModal"
        :evaluation-id="selectedDisclosureEvaluationId"
        :team-id="teamSlug"
        @disclosed="onDisclosed"
        @withheld="onWithheld"
      />
    </main>
  </div>
    </template>
  </div>
</template>
