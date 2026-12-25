<script setup lang="ts">
import type { MemberSkillResponse, SkillCategoryResponse } from '~/types/skill'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const { t } = useI18n()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { roleName, isAdmin, isAdminOrDeputy, isMember, can, loadPermissions } = useRoleAccess('team', teamSlug)
const { getSkillCategories } = useSkillApi()
const notification = useNotification()
const { markIfDenied, markDenied } = useScopeNotFound()

const loading = ref(true)
/** 権限情報そのものの取得に失敗した（「権限なし」とは区別して表示する） */
const permissionFailed = ref(false)
const activeTab = ref('0')
const showFormDialog = ref(false)
const editingSkill = ref<MemberSkillResponse | null>(null)
const categories = ref<SkillCategoryResponse[]>([])

const listRef = ref<{ refresh: () => void; refreshCategories: () => Promise<void> } | null>(null)
const matrixRef = ref<{ refresh: () => void } | null>(null)

/** チームメンバー（MEMBER 以上）か。非メンバー・SUPPORTER・GUEST は資格系 API を一切呼ばない。 */
const canUse = computed(() => !permissionFailed.value && isMember.value)

/**
 * 全員の資格一覧・マトリクス・カテゴリ管理を使えるか。
 * BE（SkillViewerAccessGuard）は ADMIN・SYSTEM_ADMIN・MANAGE_MEMBER を持つ DEPUTY_ADMIN だけに許す。
 * それ以外へ出すと 403 のトーストが出るだけなので、画面にも出さない。
 */
const canViewAll = computed(
  () => canUse.value && (isAdmin.value || (roleName.value === 'DEPUTY_ADMIN' && can('MANAGE_MEMBER'))),
)

async function loadData() {
  loading.value = true
  permissionFailed.value = false
  try {
    const result = await loadPermissions()
    if (!result.ok) {
      // 取得失敗を「権限なし」に倒さない（BE 障害時に管理者を誤って弾く対処療法を避ける）
      // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
      if (markIfDenied(result.error)) return
      permissionFailed.value = true
      notification.error(t('skill.page.permissionLoadFailed'))
      return
    }
    if (!isMember.value) {
      // 非メンバー・SUPPORTER・GUEST。権限や所属を示唆せず共通の「見つかりません」へ
      markDenied()
      return
    }
    const res = await getSkillCategories(teamSlug.value)
    categories.value = res.data
  } catch (e) {
    if (markIfDenied(e)) return
    notification.error(t('teamBusiness.skill.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingSkill.value = null
  showFormDialog.value = true
}

function openEdit(skill: MemberSkillResponse) {
  editingSkill.value = skill
  showFormDialog.value = true
}

/** 登録フォームのカテゴリ選択肢を取り直す。失敗は握りつぶさず通知する。 */
async function reloadCategories() {
  try {
    const res = await getSkillCategories(teamSlug.value)
    categories.value = res.data
  } catch {
    notification.error(t('skill.page.categoriesReloadFailed'))
  }
}

async function onSaved() {
  listRef.value?.refresh()
  matrixRef.value?.refresh()
  await reloadCategories()
}

/** 一覧での承認・削除の成功後: マトリクスの表示（有効・期限切れ・未登録）を最新にする。 */
function onSkillChanged() {
  matrixRef.value?.refresh()
}

/** カテゴリの作成・改名・削除後: 登録フォーム・一覧（名前解決と絞り込み）・マトリクス列を最新にする。 */
async function onCategoriesChanged() {
  await Promise.all([reloadCategories(), listRef.value?.refreshCategories()])
  matrixRef.value?.refresh()
}

onGateOk(loadData)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-6xl">
        <PageHeader :title="t('teamBusiness.skill.title')" class="mb-6" />

        <PageLoading v-if="loading" />

        <!-- 権限情報の取得失敗（「権限なし」とは別物） -->
        <DashboardErrorState
          v-else-if="permissionFailed"
          :message="t('skill.page.permissionLoadFailed')"
          @retry="loadData"
        />

        <!-- 非メンバー・SUPPORTER・GUEST は loadData が notFound を立て、シェルが本文を置換する。ここには何も出さない -->
        <template v-else-if="!canUse" />

        <template v-else>
          <Tabs v-model:value="activeTab">
            <TabList>
              <Tab value="0">{{ canViewAll ? t('teamBusiness.skill.list_title') : t('skill.page.mineTab') }}</Tab>
              <Tab v-if="canViewAll" value="1">{{ t('teamBusiness.skill.matrix_title') }}</Tab>
              <Tab v-if="canViewAll" value="2">{{ t('teamBusiness.skill.category_title') }}</Tab>
            </TabList>
            <TabPanels>
              <TabPanel value="0">
                <SkillList
                  ref="listRef"
                  :team-id="teamSlug"
                  :can-manage="isAdminOrDeputy"
                  :scope="canViewAll ? 'all' : 'mine'"
                  @create="openCreate"
                  @edit="openEdit"
                  @changed="onSkillChanged"
                />
              </TabPanel>
              <TabPanel v-if="canViewAll" value="1">
                <SkillMatrix ref="matrixRef" :team-id="teamSlug" />
              </TabPanel>
              <TabPanel v-if="canViewAll" value="2">
                <SkillCategoryManager :team-id="teamSlug" @changed="onCategoriesChanged" />
              </TabPanel>
            </TabPanels>
          </Tabs>

          <SkillForm
            v-model:visible="showFormDialog"
            :team-id="teamSlug"
            :skill="editingSkill"
            :categories="categories"
            :can-manage-categories="canViewAll"
            @saved="onSaved"
          />
        </template>
      </div>
    </template>
  </div>
</template>
