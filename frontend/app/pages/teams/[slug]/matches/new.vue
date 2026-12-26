<script setup lang="ts">
// F08.10 試合作成（クイックスタート・04_frontend_and_ux.md §G.1b）。
// 必須は kind＋相手名のみ。venue/duration/日時/homeAway は任意「後で設定可」。
import { z } from 'zod'
import type { CreateMatchRequest, MatchKind, HomeAway } from '~/types/match'
import { MATCH_KINDS } from '~/types/match'
import { parseOrgQuery, type MatchOrgOption } from '~/composables/match/useMatchOrgContext'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const router = useRouter()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { t } = useI18n()
const { invalid: kickoffDateInvalid, listeners: kickoffDateListeners } = useDatePickerManualValidation('yy/mm/dd', { showTime: true })
const kickoffDatePt = { pcInputText: { root: { 'aria-describedby': 'match-kickoff-date-error' } } }

const { createMatch } = useMatchApi()
const { buildOffsetDateTimeStr } = useDatetime()
const notification = useNotification()

// === 組織／チーム 数値 ID の解決（slug→数値 orgId/teamId・useMatchOrgContext に集約）===
const { resolveContext } = useMatchOrgContext()
const orgId = ref<number | null>(null)
const teamId = ref<number | null>(null)
const organizations = ref<MatchOrgOption[]>([])
/** org クエリが無効（不正・親組織に無い）。true の間は作成を止める。 */
const orgInvalid = ref(false)
/** 遷移先へ選択中の組織（URL クエリ org）を引き継ぐ。 */
const orgQuery = computed<{ org?: string }>(() => (orgId.value !== null ? { org: String(orgId.value) } : {}))
/** 組織は URL クエリ `org` で選ぶ（F01.2.1 §9.2 F1）。未指定は代表親組織。 */
async function loadOrganizationId(): Promise<boolean> {
  const ctx = await resolveContext(teamSlug, { orgId: parseOrgQuery(route.query.org) })
  if (!ctx) {
    notification.warn(t('match.org_context.resolve_failed'))
    return false
  }
  orgId.value = ctx?.orgId ?? null
  teamId.value = ctx?.teamId ?? null
  organizations.value = ctx?.organizations ?? []
  orgInvalid.value = ctx.orgInvalid
  // 指定された組織が無効なら代表親組織へ落とさず作成を止める（セレクタと警告が出る）
  return !ctx.orgInvalid && ctx.orgId !== null
}

// === フォーム状態 ===
const form = reactive<{
  kind: MatchKind | null
  opponentName: string
  homeAway: HomeAway | null
  kickoffDate: Date | null
  venue: string
  durationMinutes: number | null
}>({
  kind: null,
  opponentName: '',
  homeAway: null,
  kickoffDate: null,
  venue: '',
  durationMinutes: null,
})

const errors = ref<Record<string, string>>({})
const submitting = ref(false)
const submitError = ref<string | null>(null)

const kindOptions = computed(() =>
  MATCH_KINDS.map((k) => ({ value: k, label: t(`match.kind.${k}`) })),
)
const homeAwayOptions = computed<{ value: HomeAway; label: string }[]>(() => [
  { value: 'HOME', label: t('match.create.home_away.HOME') },
  { value: 'AWAY', label: t('match.create.home_away.AWAY') },
  { value: 'NEUTRAL', label: t('match.create.home_away.NEUTRAL') },
])

// 必須は kind と opponentName のみ
const schema = z.object({
  kind: z.enum(['PRACTICE', 'FRIENDLY', 'TOURNAMENT', 'LEAGUE']),
  opponentName: z.string().trim().min(1),
})

function validate(): boolean {
  const result = schema.safeParse({ kind: form.kind, opponentName: form.opponentName })
  if (result.success) {
    errors.value = {}
    return true
  }
  const errs: Record<string, string> = {}
  for (const issue of result.error.issues) {
    const key = String(issue.path[0])
    if (key === 'kind') errs.kind = t('match.create.kind_required')
    if (key === 'opponentName') errs.opponentName = t('match.create.opponent_required')
  }
  errors.value = errs
  return false
}

function selectKind(kind: MatchKind): void {
  form.kind = kind
  if (errors.value.kind) delete errors.value.kind
}

async function submit(): Promise<void> {
  submitError.value = null
  if (kickoffDateInvalid.value || !validate()) return
  if (!await loadOrganizationId() || teamId.value === null || form.kind === null) {
    submitError.value = t('match.org_context.resolve_failed')
    return
  }
  if (kickoffDateInvalid.value) return

  submitting.value = true
  const body: CreateMatchRequest = {
    kind: form.kind,
    opponentName: form.opponentName.trim(),
  }
  if (form.homeAway) body.homeAway = form.homeAway
  if (form.venue.trim()) body.venue = form.venue.trim()
  if (form.durationMinutes != null) body.durationMinutes = form.durationMinutes
  if (form.kickoffDate) {
    const iso = buildOffsetDateTimeStr(form.kickoffDate)
    if (iso) body.kickoffAt = iso
  }

  try {
    const created = await createMatch(orgId.value, teamId.value, body)
    // 作成成功後は live.vue へ遷移する（§G.1a-2 = 即記録開始）。3-B で live.vue を実装済み。
    if (created.id) {
      await router.push({ path: `/teams/${teamSlug}/matches/${created.id}/live`, query: orgQuery.value })
    } else {
      await router.push({ path: `/teams/${teamSlug}/matches`, query: orgQuery.value })
    }
  } catch {
    submitError.value = t('match.create.error.create_failed')
    // エラーは composable 内で通知済み
  } finally {
    submitting.value = false
  }
}

function cancel(): void {
  void router.push({ path: `/teams/${teamSlug}/matches`, query: orgQuery.value })
}

onGateOk(() => loadOrganizationId())
watch(
  () => route.query.org,
  () => (gateState.value === 'ok' ? loadOrganizationId() : undefined),
)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div class="mx-auto max-w-xl">
    <div class="mb-1 flex items-center gap-3">
      <PageHeader :title="$t('match.create.title')" size="sm" :back-to="orgQuery.org ? `/teams/${teamSlug}/matches?org=${orgQuery.org}` : `/teams/${teamSlug}/matches`" />
    </div>
    <p class="mb-6 text-sm text-surface-500">{{ $t('match.create.subtitle') }}</p>

    <!-- 組織選択（親組織が複数のときだけ表示。作成先の組織になる） -->
    <MatchOrgSelect :organizations="organizations" :org-id="orgId" :invalid="orgInvalid" />

    <form @submit.prevent="submit">
      <!-- 種別（必須・タップ選択） -->
      <SectionCard :title="$t('match.create.kind_label')" class="mb-4">
        <p class="mb-2 text-xs text-surface-400">{{ $t('match.create.kind_hint') }}</p>
        <div class="grid grid-cols-2 gap-2 sm:grid-cols-4">
          <button
            v-for="opt in kindOptions"
            :key="opt.value"
            type="button"
            class="min-h-[2.75rem] rounded-lg border px-3 py-2 text-sm font-medium transition"
            :class="
              form.kind === opt.value
                ? 'border-primary bg-primary-50 text-primary'
                : 'border-surface-300 hover:border-primary-300'
            "
            @click="selectKind(opt.value)"
          >
            {{ opt.label }}
          </button>
        </div>
        <small v-if="errors.kind" class="mt-1 block text-red-500">{{ errors.kind }}</small>
      </SectionCard>

      <!-- 相手名（必須） -->
      <SectionCard :title="$t('match.create.opponent_label')" class="mb-4">
        <InputText
          v-model="form.opponentName"
          :placeholder="$t('match.create.opponent_placeholder')"
          class="w-full"
          :invalid="!!errors.opponentName"
        />
        <small v-if="errors.opponentName" class="mt-1 block text-red-500">
          {{ errors.opponentName }}
        </small>
      </SectionCard>

      <!-- 任意項目（後で設定可） -->
      <SectionCard :title="$t('match.create.optional_section')" class="mb-6">
        <p class="mb-3 text-xs text-surface-400">{{ $t('match.create.optional_hint') }}</p>
        <div class="flex flex-col gap-4">
          <div class="flex flex-col gap-1">
            <label class="text-sm text-surface-600">{{ $t('match.create.home_away_label') }}</label>
            <Select
              v-model="form.homeAway"
              :options="homeAwayOptions"
              option-label="label"
              option-value="value"
              show-clear
              :placeholder="$t('match.list.filter.all')"
              class="w-full"
            />
          </div>
          <div class="flex flex-col gap-1">
            <label for="match-kickoff-date" class="text-sm text-surface-600">{{ $t('match.create.kickoff_label') }}</label>
            <DatePicker
              v-model="form.kickoffDate"
              input-id="match-kickoff-date"
              show-time
              hour-format="24"
              date-format="yy/mm/dd"
              class="w-full"
              :invalid="kickoffDateInvalid"
              :pt="kickoffDatePt"
              v-on="kickoffDateListeners"
            />
            <small v-if="kickoffDateInvalid" id="match-kickoff-date-error" class="text-red-600" role="alert">
              {{ t('common.dateTimeInputInvalid') }}
            </small>
          </div>
          <div class="flex flex-col gap-1">
            <label class="text-sm text-surface-600">{{ $t('match.create.venue_label') }}</label>
            <InputText
              v-model="form.venue"
              :placeholder="$t('match.create.venue_placeholder')"
              class="w-full"
            />
          </div>
          <div class="flex flex-col gap-1">
            <label class="text-sm text-surface-600">{{ $t('match.create.duration_label') }}</label>
            <InputNumber
              v-model="form.durationMinutes"
              :min="1"
              :max="240"
              class="w-full"
            />
          </div>
        </div>
      </SectionCard>

      <div class="flex justify-end gap-2">
        <Button :label="$t('match.create.cancel')" text type="button" @click="cancel" />
        <Button
          :label="$t('match.create.submit')"
          icon="pi pi-play"
          type="submit"
          :loading="submitting"
        />
      </div>
      <p v-if="submitError" class="mt-3 text-right text-sm text-red-500" role="alert">
        {{ submitError }}
      </p>
    </form>
  </div>
    </template>
  </div>
</template>
