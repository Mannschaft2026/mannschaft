<script setup lang="ts">
import type { CorkboardResponse } from '~/types/corkboard'
import { resolveApiErrorMessage } from '~/utils/resolveApiErrorMessage'

definePageMeta({ middleware: 'auth' })
const { t, te } = useI18n()
const { getMyBoards, getSharedTeamBoards, createMyBoard } = useCorkboardApi()
const boards = ref<CorkboardResponse[]>([])
const shared = ref<Array<{ board: CorkboardResponse; teamName: string }>>([])
const personalLoading = ref(false)
const sharedLoading = ref(false)
const personalError = ref(false)
const sharedError = ref(false)
const page = ref(0)
const hasNext = ref(false)
const requestedPage = ref(0)
const createdId = ref<number | null>(null)
const name = ref('')
const saving = ref(false)
const createError = ref('')

async function loadPersonal() {
  personalLoading.value = true
  personalError.value = false
  try {
    boards.value = (await getMyBoards()).data
  } catch {
    personalError.value = true
  } finally {
    personalLoading.value = false
  }
}
async function loadShared(nextPage = 0) {
  if (sharedLoading.value) return
  requestedPage.value = nextPage
  sharedLoading.value = true
  sharedError.value = false
  try {
    const data = (await getSharedTeamBoards(nextPage)).data
    shared.value = data.content
    page.value = data.page
    hasNext.value = data.hasNext
  } catch {
    sharedError.value = true
  } finally {
    sharedLoading.value = false
  }
}
async function create() {
  if (saving.value || createdId.value !== null || !name.value.trim() || name.value.length > 100)
    return
  saving.value = true
  createError.value = ''
  try {
    const result = await createMyBoard({ name: name.value.trim() })
    createdId.value = result.data.id
  } catch (e) {
    const error = (e as { data?: { error?: { code?: string; message?: string } } })?.data?.error
    createError.value = error?.code
      ? resolveApiErrorMessage({ t, te }, error.code, error.message)
      : t('corkboard.createError')
  } finally {
    saving.value = false
  }
  if (createdId.value !== null) {
    try {
      await navigateTo(`/corkboard/${createdId.value}`)
    } catch {
      /* The created-board link remains available. */
    }
  }
}
onMounted(() => {
  void loadPersonal()
  void loadShared()
})
</script>
<template>
  <div>
    <h1 class="mb-4 text-2xl font-bold">{{ t('corkboard.listTitle') }}</h1>
    <NuxtLink to="/my/corkboard">{{ t('corkboard.pageTitle') }}</NuxtLink>
    <form class="my-4 flex flex-wrap gap-2" @submit.prevent="create">
      <label for="board-name">{{ t('corkboard.boardName') }}</label>
      <InputText
        id="board-name"
        v-model="name"
        maxlength="101"
        :disabled="saving || createdId !== null"
      />
      <Button
        type="submit"
        :label="t('corkboard.createBoard')"
        :loading="saving"
        :disabled="saving || createdId !== null || !name.trim() || name.length > 100"
      />
      <NuxtLink v-if="createdId !== null" :to="`/corkboard/${createdId}`">{{
        t('corkboard.openCreated')
      }}</NuxtLink>
    </form>
    <p v-if="name.length > 100" role="alert">{{ t('corkboard.nameTooLong') }}</p>
    <p v-if="createError" role="alert">{{ createError }}</p>
    <section class="my-6">
      <h2 class="text-xl font-semibold">{{ t('corkboard.personalBoards') }}</h2>
      <PageLoading v-if="personalLoading" />
      <div v-else-if="personalError" role="alert">
        {{ t('corkboard.loadError') }}
        <button @click="loadPersonal">{{ t('corkboard.retryList') }}</button>
      </div>
      <p v-else-if="!boards.length">{{ t('corkboard.emptyBoards') }}</p>
      <div v-else class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
        <NuxtLink
          v-for="board in boards"
          :key="board.id"
          :to="`/corkboard/${board.id}`"
          class="block rounded-xl border border-surface-300 bg-surface-0 p-4 transition hover:border-primary-400 hover:shadow-sm"
        >
          <div class="flex items-start justify-between gap-2">
            <h3 class="text-sm font-semibold">{{ board.name }}</h3>
            <span
              v-if="board.scope.scopeType === 'PERSONAL'"
              class="inline-flex items-center gap-0.5 text-[10px] text-surface-400"
              :title="t('corkboard.addNewPinHint')"
              :aria-label="t('corkboard.addNewPinHint')"
              ><i class="pi pi-bookmark text-[10px]" />{{ t('corkboard.pin') }}</span
            >
          </div>
          <p v-if="board.settings.backgroundStyle" class="mt-2 text-xs text-surface-400">
            {{ board.settings.backgroundStyle }}
          </p>
        </NuxtLink>
      </div>
    </section>
    <section class="my-6">
      <h2 class="text-xl font-semibold">{{ t('corkboard.sharedTeams') }}</h2>
      <PageLoading v-if="sharedLoading" />
      <div v-if="sharedError" role="alert">
        {{ t('corkboard.loadError') }}
        <button @click="loadShared(requestedPage)">{{ t('corkboard.retryList') }}</button>
      </div>
      <template v-if="!sharedLoading">
        <p v-if="!sharedError && !shared.length">{{ t('corkboard.emptyBoards') }}</p>
        <ul v-if="shared.length">
          <li v-for="item in shared" :key="item.board.id">
            <NuxtLink :to="`/corkboard/${item.board.id}`">{{ item.board.name }}</NuxtLink> —
            {{ item.teamName }}
          </li>
        </ul>
        <div class="flex gap-4">
          <button v-if="page > 0" @click="loadShared(page - 1)">
            {{ t('corkboard.previousPage') }}</button
          ><button v-if="hasNext" data-testid="corkboard-next-page" @click="loadShared(page + 1)">
            {{ t('corkboard.nextPage') }}</button
          ><button v-if="page > 0" @click="loadShared(0)">{{ t('corkboard.refreshList') }}</button>
        </div>
      </template>
    </section>
  </div>
</template>
