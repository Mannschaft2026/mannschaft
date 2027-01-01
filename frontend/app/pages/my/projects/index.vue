<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import { toProgressPercent } from '~/utils/projectDetail'
import type { ProjectResponse, TeamProjectResponse, OrgProjectResponse, CreateProjectRequest } from '~/types/project'

definePageMeta({ middleware: 'auth' })

const router = useRouter()
const projectApi = useProjectApi()
const { showError } = useNotification()
const { t, locale } = useI18n()
const confirmDialog = useConfirm()

// 個人プロジェクト
const projects = ref<ProjectResponse[]>([])
// チームプロジェクト
const teamProjects = ref<TeamProjectResponse[]>([])
// 組織プロジェクト
const orgProjects = ref<OrgProjectResponse[]>([])

const loading = ref(true)
const showDialog = ref(false)
const showGuide = ref(false)

const form = reactive<CreateProjectRequest>({
  title: '',
  description: '',
  emoji: '',
  color: '#3B82F6',
  dueDate: '',
})

async function load() {
  loading.value = true
  try {
    const [personalRes, teamRes, orgRes] = await Promise.all([
      // teamId = null で個人スコープ (`/api/v1/users/me/projects`) を取得
      projectApi.listProjects(null),
      // 所属チームのプロジェクトを集約取得 (`/api/v1/me/team-projects`)
      projectApi.listMyTeamProjects(),
      // 所属組織のプロジェクトを集約取得 (`/api/v1/me/org-projects`)
      projectApi.listMyOrgProjects(),
    ])
    projects.value = personalRes.data
    teamProjects.value = teamRes.data
    orgProjects.value = orgRes.data
  } catch {
    showError(t('project.error.fetch_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  Object.assign(form, { title: '', description: '', emoji: '', color: '#3B82F6', dueDate: '' })
  showDialog.value = true
}

async function createProject() {
  try {
    await projectApi.createProject(null, form)
    showDialog.value = false
    await load()
  } catch {
    showError(t('project.error.create_failed'))
  }
}

function openProject(project: ProjectResponse) {
  router.push(`/my/projects/${project.id}`)
}

function openTeamProject(project: TeamProjectResponse) {
  router.push(`/teams/${project.teamSlug}/projects/${project.id}`)
}

function openOrgProject(project: OrgProjectResponse) {
  router.push(`/organizations/${project.orgSlug}/projects/${project.id}`)
}

function remove(project: ProjectResponse) {
  confirmDialog.require({
    message: t('project.delete_confirm', { title: project.title }),
    header: t('project.delete_confirm_header'),
    icon: 'pi pi-exclamation-triangle',
    acceptClass: 'p-button-danger',
    acceptLabel: t('button.delete'),
    rejectLabel: t('button.cancel'),
    accept: async () => {
      try {
        await projectApi.deleteProject(null, project.id)
        await load()
      } catch {
        showError(t('project.error.delete_failed'))
      }
    },
  })
}

function statusSeverity(status: string) {
  switch (status) {
    case 'ACTIVE':
      return 'info'
    case 'COMPLETED':
      return 'success'
    case 'ARCHIVED':
      return 'secondary'
    default:
      return 'info'
  }
}

function statusLabel(status: string) {
  switch (status) {
    case 'ACTIVE':
      return t('project.status.active')
    case 'COMPLETED':
      return t('project.status.completed')
    case 'ARCHIVED':
      return t('project.status.archived')
    default:
      return status
  }
}

onMounted(async () => {
  await load()
})
</script>

<template>
  <div>
    <PageHeader :title="$t('project.my_projects')" back-to="/my" help @help="showGuide = true">
      <template #actions>
        <Button :label="$t('project.create_button')" icon="pi pi-plus" @click="openCreate" />
      </template>
    </PageHeader>
    <p class="mb-4 text-sm text-surface-500">{{ $t('project.my_projects_description') }}</p>

    <PageLoading v-if="loading" size="40px" />

    <template v-else>
      <!-- ========================================
           個人プロジェクト セクション
           ======================================== -->
      <section class="mb-8">
        <h2 class="mb-3 text-base font-semibold text-surface-700">
          {{ $t('project.my_projects') }}
        </h2>
        <div class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
          <SectionCard
            v-for="project in projects"
            :key="project.id"
            class="cursor-pointer transition-shadow hover:shadow-md"
            :data-testid="`my-project-card-${project.id}`"
            @click="openProject(project)"
          >
            <div class="mb-2 flex items-center justify-between">
              <div class="flex items-center gap-2">
                <span v-if="project.emoji" class="text-xl">{{ project.emoji }}</span>
                <h3 class="font-semibold">{{ project.title }}</h3>
              </div>
              <Tag :value="statusLabel(project.status)" :severity="statusSeverity(project.status)" />
            </div>

            <!-- 進捗バー -->
            <div class="mb-2">
              <div class="mb-1 flex justify-between text-xs text-surface-500">
                <span>{{ project.completedTodos }}/{{ project.totalTodos }} {{ $t('project.task_unit') }}</span>
                <span>{{ toProgressPercent(project.progressRate) }}%</span>
              </div>
              <ProgressBar
                :value="toProgressPercent(project.progressRate)"
                :show-value="false"
                style="height: 6px"
              />
            </div>

            <div class="flex items-center justify-between text-sm text-surface-500">
              <div class="flex items-center gap-2">
                <span v-if="project.dueDate">
                  <i class="pi pi-calendar mr-1" />{{ formatNumericLocalDate(project.dueDate, locale) }}
                </span>
                <span
                  v-if="project.daysRemaining !== null && project.daysRemaining >= 0"
                  class="text-xs"
                >
                  ({{ $t('project.days_remaining', { n: project.daysRemaining }) }})
                </span>
                <span
                  v-else-if="project.daysRemaining !== null && project.daysRemaining < 0"
                  class="text-xs text-red-500"
                >
                  ({{ $t('project.days_overdue', { n: Math.abs(project.daysRemaining) }) }})
                </span>
              </div>
              <Button
                icon="pi pi-trash"
                text
                rounded
                size="small"
                severity="danger"
                :data-testid="`my-project-remove-${project.id}`"
                @click.stop="remove(project)"
              />
            </div>
          </SectionCard>

          <DashboardEmptyState
            v-if="projects.length === 0"
            icon="pi pi-briefcase"
            :message="$t('project.no_my_projects')"
            class="col-span-full"
          />
        </div>
      </section>

      <!-- ========================================
           チームのプロジェクト セクション
           ======================================== -->
      <section class="mb-8">
        <h2 class="mb-3 text-base font-semibold text-surface-700">
          {{ $t('project.team_projects_section') }}
        </h2>
        <div class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
          <SectionCard
            v-for="project in teamProjects"
            :key="project.id"
            class="cursor-pointer transition-shadow hover:shadow-md"
            :data-testid="`team-project-card-${project.id}`"
            @click="openTeamProject(project)"
          >
            <div class="mb-2 flex items-center justify-between">
              <div class="flex items-center gap-2">
                <span v-if="project.emoji" class="text-xl">{{ project.emoji }}</span>
                <h3 class="font-semibold">{{ project.title }}</h3>
              </div>
              <Tag :value="statusLabel(project.status)" :severity="statusSeverity(project.status)" />
            </div>

            <!-- チーム名バッジ -->
            <div class="mb-2">
              <span class="inline-flex items-center gap-1 rounded-full bg-surface-100 px-2 py-0.5 text-xs text-surface-600">
                <i class="pi pi-users text-[10px]" />
                {{ project.teamName }}
              </span>
            </div>

            <!-- 進捗バー -->
            <div class="mb-2">
              <div class="mb-1 flex justify-between text-xs text-surface-500">
                <span>{{ project.completedTodos }}/{{ project.totalTodos }} {{ $t('project.task_unit') }}</span>
                <span>{{ toProgressPercent(project.progressRate) }}%</span>
              </div>
              <ProgressBar
                :value="toProgressPercent(project.progressRate)"
                :show-value="false"
                style="height: 6px"
              />
            </div>

            <div class="flex items-center text-sm text-surface-500">
              <div class="flex items-center gap-2">
                <span v-if="project.dueDate">
                  <i class="pi pi-calendar mr-1" />{{ formatNumericLocalDate(project.dueDate, locale) }}
                </span>
                <span
                  v-if="project.daysRemaining !== null && project.daysRemaining >= 0"
                  class="text-xs"
                >
                  ({{ $t('project.days_remaining', { n: project.daysRemaining }) }})
                </span>
                <span
                  v-else-if="project.daysRemaining !== null && project.daysRemaining < 0"
                  class="text-xs text-red-500"
                >
                  ({{ $t('project.days_overdue', { n: Math.abs(project.daysRemaining) }) }})
                </span>
              </div>
            </div>
          </SectionCard>

          <DashboardEmptyState
            v-if="teamProjects.length === 0"
            icon="pi pi-users"
            :message="$t('project.no_team_projects')"
            class="col-span-full"
          />
        </div>
      </section>

      <!-- ========================================
           組織のプロジェクト セクション
           ======================================== -->
      <section>
        <h2 class="mb-3 text-base font-semibold text-surface-700">
          {{ $t('project.org_projects_section') }}
        </h2>
        <div class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
          <SectionCard
            v-for="project in orgProjects"
            :key="project.id"
            class="cursor-pointer transition-shadow hover:shadow-md"
            :data-testid="`org-project-card-${project.id}`"
            @click="openOrgProject(project)"
          >
            <div class="mb-2 flex items-center justify-between">
              <div class="flex items-center gap-2">
                <span v-if="project.emoji" class="text-xl">{{ project.emoji }}</span>
                <h3 class="font-semibold">{{ project.title }}</h3>
              </div>
              <Tag :value="statusLabel(project.status)" :severity="statusSeverity(project.status)" />
            </div>

            <!-- 組織名バッジ -->
            <div class="mb-2">
              <span class="inline-flex items-center gap-1 rounded-full bg-blue-50 px-2 py-0.5 text-xs text-blue-600">
                <i class="pi pi-building text-[10px]" />
                {{ project.orgName }}
              </span>
            </div>

            <!-- 進捗バー -->
            <div class="mb-2">
              <div class="mb-1 flex justify-between text-xs text-surface-500">
                <span>{{ project.completedTodos }}/{{ project.totalTodos }} {{ $t('project.task_unit') }}</span>
                <span>{{ toProgressPercent(project.progressRate) }}%</span>
              </div>
              <ProgressBar
                :value="toProgressPercent(project.progressRate)"
                :show-value="false"
                style="height: 6px"
              />
            </div>

            <div class="flex items-center text-sm text-surface-500">
              <div class="flex items-center gap-2">
                <span v-if="project.dueDate">
                  <i class="pi pi-calendar mr-1" />{{ formatNumericLocalDate(project.dueDate, locale) }}
                </span>
                <span
                  v-if="project.daysRemaining !== null && project.daysRemaining >= 0"
                  class="text-xs"
                >
                  ({{ $t('project.days_remaining', { n: project.daysRemaining }) }})
                </span>
                <span
                  v-else-if="project.daysRemaining !== null && project.daysRemaining < 0"
                  class="text-xs text-red-500"
                >
                  ({{ $t('project.days_overdue', { n: Math.abs(project.daysRemaining) }) }})
                </span>
              </div>
            </div>
          </SectionCard>

          <DashboardEmptyState
            v-if="orgProjects.length === 0"
            icon="pi pi-building"
            :message="$t('project.no_org_projects')"
            class="col-span-full"
          />
        </div>
      </section>
    </template>

    <!-- 作成ダイアログ -->
    <Dialog v-model:visible="showDialog" :header="$t('project.dialog.create_title')" modal class="w-full max-w-lg">
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('project.dialog.title_label') }}</label>
          <InputText
            v-model="form.title"
            class="w-full"
            :placeholder="$t('project.dialog.title_placeholder')"
            data-testid="my-project-create-title"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('project.dialog.description_label') }}</label>
          <Textarea v-model="form.description" class="w-full" rows="3" />
        </div>
        <ProjectAppearanceFields
          v-model:emoji="form.emoji"
          v-model:color="form.color"
        />
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('project.dialog.due_date_label') }}</label>
          <InputText v-model="form.dueDate" type="date" class="w-full" />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('project.dialog.cancel')" text @click="showDialog = false" />
        <Button
          :label="$t('project.dialog.create')"
          data-testid="my-project-create-submit"
          @click="createProject"
        />
      </template>
    </Dialog>

    <!-- 使い方説明モーダル -->
    <ProjectGuideModal v-model:visible="showGuide" />
  </div>
</template>
