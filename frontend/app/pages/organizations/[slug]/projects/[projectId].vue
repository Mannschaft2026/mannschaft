<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import { parseApiError } from '~/utils/apiError'
import { normalizeProjectDetail, toProgressPercent } from '~/utils/projectDetail'
import type {
  ProjectResponse,
  UpdateProjectRequest,
  MilestoneResponse,
  CreateMilestoneRequest,
} from '~/types/project'

definePageMeta({ middleware: 'auth' })

const route = useRoute()
const orgSlug = String(route.params.slug)
const projectId = Number(route.params.projectId)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('organization', orgSlug)
const projectApi = useProjectApi()
const notification = useNotification()
const { error: showError } = notification
const { t, locale } = useI18n()
const confirmDialog = useConfirm()

const project = ref<ProjectResponse | null>(null)
const milestones = ref<MilestoneResponse[]>([])
const {
  todos,
  loading: todosLoading,
  error: todosError,
  denied: todosDenied,
  load: loadTodos,
} = useProjectRelatedTodos(() => projectApi.getOrgProjectTodos(orgSlug, projectId))
const loading = ref(true)
const showEditDialog = ref(false)
const showMilestoneDialog = ref(false)
const milestoneFieldErrors = ref<Record<string, string>>({})
const editingMilestone = ref<MilestoneResponse | null>(null)

const editForm = reactive<UpdateProjectRequest>({
  title: '',
  description: '',
  emoji: '',
  color: '',
  dueDate: '',
})

const milestoneForm = reactive<CreateMilestoneRequest>({
  title: '',
  dueDate: '',
  sortOrder: 0,
})

async function load() {
  loading.value = true
  try {
    const [pRes, mRes] = await Promise.all([
      projectApi.getOrgProject(orgSlug, projectId),
      projectApi.listOrgMilestones(orgSlug, projectId),
      loadTodos(),
    ])
    project.value = normalizeProjectDetail(pRes.data)
    milestones.value = mRes.data
  } catch {
    showError(t('project.error.fetch_failed'))
  } finally {
    loading.value = false
  }
}

function openEdit() {
  if (!project.value) return
  Object.assign(editForm, {
    title: project.value.title,
    emoji: project.value.emoji ?? '',
    color: project.value.color ?? '#3B82F6',
    dueDate: project.value.dueDate ?? '',
  })
  showEditDialog.value = true
}

async function saveProject(form: UpdateProjectRequest) {
  try {
    await projectApi.updateOrgProject(orgSlug, projectId, form)
    showEditDialog.value = false
    await load()
  } catch {
    showError(t('project.error.update_failed'))
  }
}

async function toggleComplete() {
  if (!project.value) return
  try {
    if (project.value.status === 'COMPLETED') {
      await projectApi.reopenOrgProject(orgSlug, projectId)
    } else {
      await projectApi.completeOrgProject(orgSlug, projectId)
    }
    await load()
  } catch {
    showError(t('project.error.status_change_failed'))
  }
}

function openCreateMilestone() {
  editingMilestone.value = null
  milestoneFieldErrors.value = {}
  Object.assign(milestoneForm, { title: '', dueDate: '', sortOrder: milestones.value.length })
  showMilestoneDialog.value = true
}

function openEditMilestone(ms: MilestoneResponse) {
  editingMilestone.value = ms
  milestoneFieldErrors.value = {}
  Object.assign(milestoneForm, {
    title: ms.title,
    dueDate: ms.dueDate ?? '',
    sortOrder: ms.sortOrder,
  })
  showMilestoneDialog.value = true
}

async function saveMilestone(form: CreateMilestoneRequest) {
  try {
    if (editingMilestone.value) {
      await projectApi.updateOrgMilestone(orgSlug, projectId, editingMilestone.value.id, form)
    } else {
      await projectApi.createOrgMilestone(orgSlug, projectId, form)
    }
    showMilestoneDialog.value = false
    await load()
  } catch (error) {
    // 400 の fieldErrors は該当欄に出す。理由が分からないときだけ汎用のトーストを出す。
    milestoneFieldErrors.value = parseApiError(error).fieldErrors
    if (Object.keys(milestoneFieldErrors.value).length === 0) {
      showError(t('project.error.milestone_save_failed'))
    }
  }
}

async function toggleMilestoneComplete(ms: MilestoneResponse) {
  try {
    await projectApi.completeOrgMilestone(orgSlug, projectId, ms.id)
    await load()
  } catch {
    showError(t('project.error.update_failed'))
  }
}

function removeMilestone(ms: MilestoneResponse) {
  confirmDialog.require({
    message: t('project.delete_confirm', { title: ms.title }),
    header: t('project.delete_confirm_header'),
    icon: 'pi pi-exclamation-triangle',
    acceptClass: 'p-button-danger',
    acceptLabel: t('button.delete'),
    rejectLabel: t('button.cancel'),
    accept: async () => {
      try {
        await projectApi.deleteOrgMilestone(orgSlug, projectId, ms.id)
        await load()
      } catch {
        showError(t('project.error.delete_failed'))
      }
    },
  })
}

onMounted(async () => {
  await loadPermissions()
  await load()
})
</script>

<template>
  <div>
    <PageLoading v-if="loading" size="40px" />

    <div v-else-if="project">
      <div class="mb-6">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex items-center gap-3">
            <span v-if="project.emoji" class="text-3xl">{{ project.emoji }}</span>
            <PageHeader
              :title="project.title"
              :back-to="`/organizations/${orgSlug}/projects`"
              :back-label="$t('project.org_page.back_label')"
            />
            <Tag
              :value="project.status === 'COMPLETED' ? $t('project.status.completed') : $t('project.status.active')"
              :severity="project.status === 'COMPLETED' ? 'success' : 'info'"
            />
          </div>
          <div v-if="isAdminOrDeputy" class="flex gap-2">
            <Button icon="pi pi-pencil" :label="$t('project.action.edit')" text @click="openEdit" />
            <Button
              :icon="project.status === 'COMPLETED' ? 'pi pi-refresh' : 'pi pi-check'"
              :label="project.status === 'COMPLETED' ? $t('project.action.reopen') : $t('project.action.complete')"
              :severity="project.status === 'COMPLETED' ? 'info' : 'success'"
              text
              @click="toggleComplete"
            />
          </div>
        </div>
      </div>

      <SectionCard class="mb-6">
        <div class="mb-2 grid gap-4 sm:grid-cols-4">
          <div>
            <p class="text-xs text-surface-400">{{ $t('project.stats.progress') }}</p>
            <p class="text-2xl font-bold">{{ toProgressPercent(project.progressRate) }}%</p>
          </div>
          <div>
            <p class="text-xs text-surface-400">{{ $t('project.stats.tasks') }}</p>
            <p class="text-2xl font-bold">{{ project.completedTodos }}/{{ project.totalTodos }}</p>
          </div>
          <div>
            <p class="text-xs text-surface-400">{{ $t('project.stats.milestones') }}</p>
            <p class="text-2xl font-bold">
              {{ project.milestones.completed }}/{{ project.milestones.total }}
            </p>
          </div>
          <div>
            <p class="text-xs text-surface-400">{{ $t('project.stats.due_date') }}</p>
            <p
              class="text-2xl font-bold"
              :class="(project.daysRemaining ?? 0) < 0 ? 'text-red-500' : ''"
            >
              {{ formatNumericLocalDate(project.dueDate, locale) || $t('project.stats.no_due_date') }}
            </p>
          </div>
        </div>
        <ProgressBar
          :value="toProgressPercent(project.progressRate)"
          :show-value="false"
          style="height: 8px"
        />
      </SectionCard>

      <ProjectMilestoneList
        :milestones="milestones"
        :todos="todos"
        :team-id="orgSlug"
        :project-id="projectId"
        :can-edit="isAdminOrDeputy"
        :can-force-unlock="false"
        @create="openCreateMilestone"
        @edit="openEditMilestone"
        @toggle-complete="toggleMilestoneComplete"
        @remove="removeMilestone"
        @todos-reordered="load"
      />

      <ProjectRelatedTodos
        :todos="todos"
        :loading="todosLoading"
        :error="todosError"
        :denied="todosDenied"
        :todos-path="`/organizations/${orgSlug}/todos`"
        @retry="loadTodos"
      />
    </div>

    <ProjectEditDialog
      v-model:visible="showEditDialog"
      :form="editForm"
      @save="saveProject"
    />

    <ProjectMilestoneDialog
      v-model:visible="showMilestoneDialog"
      :form="milestoneForm"
      :field-errors="milestoneFieldErrors"
      :editing="editingMilestone"
      @save="saveMilestone"
    />
  </div>
</template>
