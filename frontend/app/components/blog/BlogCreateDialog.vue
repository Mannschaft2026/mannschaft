<script setup lang="ts">
const visible = defineModel<boolean>('visible', { default: false })

const { t } = useI18n()
const { createMyPost } = useBlogApi()
const { captureQuiet } = useErrorReport()
const teamStore = useTeamStore()
const orgStore = useOrganizationStore()
const notification = useNotification()

const creating = ref(false)
const form = ref({ title: '', scopeType: 'PERSONAL', scopeId: null as string | null })

/**
 * チーム・組織の記事を直接作れるのはスコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）だけ
 * （BE は MEMBER・MANAGE_CONTENT の無い DEPUTY_ADMIN を 403。掲載申請モデル CMP-261207-0832）。
 * ADMIN のスコープはそのまま並べ、DEPUTY_ADMIN のスコープは既存の /me/permissions で MANAGE_CONTENT を確かめてから並べる
 * （所属一覧には権限が無いため）。確かめられなかったスコープは出さない（出しても作成で 403 になるため）。
 * /me/permissions は `/{slug}/me/permissions` で slug でしか解決できない（数値 ID だと 404 TEAM_001 / ORG_001）ため、
 * 所属一覧の slug で問い合わせる（CMP-261210-2021）。選択肢・作成リクエストのスコープ ID は従来どおり数値 ID。
 */
const api = useApi()
const MANAGE_CONTENT = 'MANAGE_CONTENT'
/** MANAGE_CONTENT を確かめられた DEPUTY_ADMIN のスコープ（`TEAM:1`・`ORGANIZATION:2` の形）。 */
const deputyWritableKeys = ref<Set<string>>(new Set())
let permissionRequestSeq = 0

async function deputyCanWrite(base: 'teams' | 'organizations', slug: string | undefined): Promise<boolean> {
  // slug が無ければ権限 API を引けない。確かめられないスコープは出さない（fail closed）
  if (!slug) return false
  try {
    const res = await api<{ data: { permissions?: string[] } }>(
      `/api/v1/${base}/${encodeURIComponent(slug)}/me/permissions`,
    )
    return (res.data?.permissions ?? []).includes(MANAGE_CONTENT)
  } catch (error) {
    captureQuiet(error, { context: 'BlogCreateDialog: 投稿先の権限確認' })
    return false
  }
}

async function loadDeputyPermissions() {
  const seq = ++permissionRequestSeq
  const targets = [
    ...teamStore.myTeams.filter(team => team.role === 'DEPUTY_ADMIN')
      .map(team => ({ key: `TEAM:${team.id}`, base: 'teams' as const, slug: team.slug })),
    ...orgStore.myOrganizations.filter(org => org.role === 'DEPUTY_ADMIN')
      .map(org => ({ key: `ORGANIZATION:${org.id}`, base: 'organizations' as const, slug: org.slug })),
  ]
  const results = await Promise.all(targets.map(async t => (await deputyCanWrite(t.base, t.slug)) ? t.key : null))
  if (seq !== permissionRequestSeq) return
  deputyWritableKeys.value = new Set(results.filter((k): k is string => k !== null))
}

function canWriteScope(scopeType: 'TEAM' | 'ORGANIZATION', id: number | string, role: string | undefined): boolean {
  if (role === 'ADMIN') return true
  return role === 'DEPUTY_ADMIN' && deputyWritableKeys.value.has(`${scopeType}:${id}`)
}

const scopeOptions = computed(() => {
  const opts: Array<{ label: string; scopeType: string; scopeId: string | null }> = [
    { label: t('blog_pages.create.scope_personal'), scopeType: 'PERSONAL', scopeId: null },
  ]
  for (const team of teamStore.myTeams.filter(m => canWriteScope('TEAM', m.id, m.role)))
    opts.push({ label: t('blog_pages.create.scope_team', { name: team.nickname1 || team.name }), scopeType: 'TEAM', scopeId: String(team.id) })
  for (const o of orgStore.myOrganizations.filter(org => canWriteScope('ORGANIZATION', org.id, org.role)))
    opts.push({ label: t('blog_pages.create.scope_organization', { name: o.nickname1 || o.name }), scopeType: 'ORGANIZATION', scopeId: String(o.id) })
  return opts
})

const selectedScope = computed({
  get: () =>
    scopeOptions.value.find(
      (o) => o.scopeType === form.value.scopeType && o.scopeId === form.value.scopeId,
    ) ?? scopeOptions.value[0],
  set: (v) => {
    form.value.scopeType = v?.scopeType ?? 'PERSONAL'
    form.value.scopeId = v?.scopeId ?? null
  },
})

watch(visible, (v) => {
  if (!v) return
  form.value = { title: '', scopeType: 'PERSONAL', scopeId: null }
  void loadDeputyPermissions()
}, { immediate: true })

async function submit() {
  if (!form.value.title.trim()) return
  creating.value = true
  try {
    const res = await createMyPost({
      title: form.value.title.trim(),
      body: '.',
      scopeType: form.value.scopeType,
      scopeId: form.value.scopeId,
    })
    visible.value = false
    const q = new URLSearchParams({ title: res.data.content?.title ?? '' })
    if (res.data.scopeType) q.set('scopeType', res.data.scopeType)
    if (res.data.scopeId != null) q.set('scopeId', String(res.data.scopeId))
    navigateTo(`/blog/posts/${res.data.id}/edit?${q.toString()}`)
  } catch (error) {
    captureQuiet(error, { context: 'BlogCreateDialog: ブログ記事作成' })
    const msg = (
      error as { data?: { error?: { fieldErrors?: { field: string; message: string }[] } } }
    )?.data?.error?.fieldErrors
      ?.map((f) => `${f.field}: ${f.message}`)
      .join(', ')
    notification.error(t('blog.post.createFailed'), msg || t('blog_pages.create.retry_later'))
  } finally {
    creating.value = false
  }
}
</script>

<template>
  <Dialog v-model:visible="visible" :header="$t('blog_pages.create.title')" modal :style="{ width: '420px' }">
    <div class="space-y-4">
      <div>
        <label class="mb-1 block text-sm font-medium"
          >{{ $t('blog.post.titleLabel') }} <span class="text-red-500">*</span></label
        >
        <InputText
          v-model="form.title"
          class="w-full"
          :placeholder="$t('blog_pages.create.title_placeholder')"
          autofocus
          @keydown.enter="submit"
        />
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('blog_pages.create.scope') }}</label>
        <Select
          v-model="selectedScope"
          :options="scopeOptions"
          option-label="label"
          class="w-full"
        />
      </div>
      <p class="text-xs text-surface-500">
        {{ $t('blog_pages.create.draft_note') }}
      </p>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text @click="visible = false" />
      <Button
        :label="$t('blog_pages.create.submit')"
        icon="pi pi-arrow-right"
        :loading="creating"
        :disabled="!form.title.trim()"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
