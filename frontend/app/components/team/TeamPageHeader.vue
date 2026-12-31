<script setup lang="ts">
import type { JoinRequestUiStatus } from '~/composables/useJoinRequestApi'
import type { FollowUiStatus } from '~/composables/useFollowSelfStatus'
import type { TeamResponse } from '~/types/team'
import FavoriteToggleButton from '~/components/favorites/FavoriteToggleButton.vue'
import JoinRequestSelfStatusControl from '~/components/joinRequest/JoinRequestSelfStatusControl.vue'

const emit = defineEmits<{
  back: []
  applySupporter: []
  cancelSupporter: []
  retryFollowStatus: []
  retryFollowPermissionSync: []
  applyJoinRequest: []
  retryJoinRequestStatus: []
  /** 自分の PENDING 参加申請の取消（CMP-260909-1033）。 */
  withdrawJoinRequest: []
  showCancelConfirm: []
  showLeaveConfirm: []
  iconUpdated: [url: string | null]
  bannerUpdated: [url: string | null]
}>()

const props = defineProps<{
  team: TeamResponse
  displayName: string
  roleName: string | null
  isAdmin: boolean
  isAdminOrDeputy: boolean
  /** 募集（札）を作成できるか（MANAGE_RECRUITMENTS 保有。CMP-261005-2105）。未指定・取得中は false。 */
  canCreateListing?: boolean
  /** ブログへ直接書けるスコープ管理者か（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN。お知らせ配信の BLOG_POST チャネル用。CMP-261207-0832）。 */
  canPostBlog?: boolean
  followStatus: FollowUiStatus
  followLoading: boolean
  /** AC-9: フォロー解除成功・権限再取得失敗の同期失敗フラグ（未所属確定として扱わない）。 */
  followPermissionSyncError: boolean
  joinRequestStatus: JoinRequestUiStatus
  joinRequestLoading: boolean
  /** 参加申請の取消の送信中か（CMP-260909-1033）。 */
  joinRequestWithdrawLoading?: boolean
  templateLabel: Record<string, string>
}>()

const { t } = useI18n()
const waiverSlug = computed(() => props.team.slug)
const waiver = useNoShowWaiverHeader('team', waiverSlug, computed(() => props.isAdminOrDeputy))

// 範囲外（先行リリースの閉鎖先）への導線は、閉鎖中・閉鎖状態が未取得のときは出さない（A4-2）
const { isRouteAvailable } = useRouteAvailability()
/** 免除申請ページへの導線。閉鎖中・閉鎖状態が未取得のときは null（出さない）。 */
const waiverPath = computed<string | null>(() => {
  if (isRouteAvailable(`/scopes/TEAM/${props.team.numericId}/no-show-waivers`)) {
    return `/scopes/TEAM/${props.team.numericId}/no-show-waivers`
  }
  return null
})
const canOpenMarket = computed(() => isRouteAvailable(`/teams/${props.team.slug}/market`))
const canOpenListingNew = computed(() => isRouteAvailable(`/teams/${props.team.slug}/recruitment-listings/new`))

const route = useRoute()
// slug 切替中に残る旧ヘッダーの操作を無効化する。
const archiveSlug = computed(() => route.params.slug === props.team.slug ? props.team.slug : '')
const archived = computed(() => !!props.team.timestamps?.archivedAt)
const { available: canArchive, busy: archiveBusy, syncError: archiveSyncError, request: requestArchive, retrySync: retryArchiveSync } = useTeamArchiveAction(
  archiveSlug, archived, async () => { await navigateTo('/teams') },
)
const archiveLabel = computed(() => t(archived.value ? 'teamShell.archive.unarchive' : 'teamShell.archive.archive'))

// F02.8 告知ウィザード（ローカル管理）
const showBroadcastWizard = ref(false)
const broadcastWizardMounted = ref(false)
function openBroadcastWizard() {
  broadcastWizardMounted.value = true
  showBroadcastWizard.value = true
}

/**
 * ヘッダ人数表示（CMP-261004-1943）。
 * AC-13: 0 は「0」、欠落/null は「—」で表示する（`?? undefined` では 0 を拾えないため、
 * null/undefined の判定を明示する）。AC-14: i18n キーへ移行し直書きをやめる。
 */
const memberCountText = computed(() => {
  const count = props.team.metadata?.memberCount
  return count === null || count === undefined
    ? t('common.scopeShell.memberCount', { count: '—' }, 2)
    : t('common.scopeShell.memberCount', count)
})
/** フォロー（サポーター）は先行リリースの範囲外機能。閉鎖中はボタン・状態表示・サポーター数を出さない（陣 A4-2 T5）。 */
const extendedScopeOpen = useExtendedScopeOpen()
const supporterCountText = computed(() => {
  const count = props.team.social?.supporterCount
  return count === null || count === undefined
    ? t('common.scopeShell.supporterCount', { count: '—' }, 2)
    : t('common.scopeShell.supporterCount', count)
})

/**
 * モバイル(<sm)向け「⋯」オーバーフローメニュー。
 * 低頻度アクション（市場出品導線・チーム内告知・チームから退出）をここへ格納し、
 * デスクトップ(sm以上)は従来どおりインライン表示のまま維持する。
 */
const overflowMenu = ref()
function toggleOverflowMenu(event: Event) {
  overflowMenu.value.toggle(event)
}
const overflowMenuItems = computed(() => {
  const items: { key?: string, label: string, icon: string, command: () => void, disabled?: boolean }[] = []
  if (waiver.allowed.value && props.team.numericId != null && waiverPath.value) {
    items.push({ key: 'waiver', label: t('recruitment.waiver.title'), icon: 'pi pi-check-circle', command: () => navigateTo(waiverPath.value!) })
  }
  if (props.roleName && canOpenMarket.value) {
    items.push({
      key: 'market',
      label: t('market.management.title'),
      icon: 'pi pi-shopping-bag',
      command: () => navigateTo(`/teams/${props.team.slug}/market`),
    })
  }
  if (props.canCreateListing && canOpenListingNew.value) {
    items.push({
      key: 'listing-new',
      label: t('market.action.post'),
      icon: 'pi pi-tag',
      command: () => navigateTo(`/teams/${props.team.slug}/recruitment-listings/new`),
    })
  }
  if (props.roleName && props.roleName !== 'SUPPORTER') {
    items.push({
      label: t('announcement.broadcast_button_team'),
      icon: 'pi pi-megaphone',
      command: openBroadcastWizard,
    })
  }
  // AC-2/AC-3: 応援者(SUPPORTER)には退出を出さない（退出できるのは ADMIN・MEMBER 等の正規加入者のみ）。
  if (props.roleName && props.roleName !== 'SUPPORTER') {
    items.push({
      label: t('teamShell.action.leave_button'),
      icon: 'pi pi-sign-out',
      command: () => emit('showLeaveConfirm'),
    })
  }
  if (canArchive.value) {
    items.push({ label: archiveLabel.value, icon: 'pi pi-box', command: requestArchive, disabled: archiveBusy.value || archiveSyncError.value })
  }
  return items
})

const heading = ref<HTMLElement | null>(null)

/** 画面が入れ替わった後にフォーカスを引き継ぐ呼び出し側のためのもの（表示しただけでは奪わない）。 */
defineExpose({ focusHeading: () => heading.value?.focus() })
</script>

<template>
  <ProfileHeader
    :icon-url="team.metadata?.iconUrl"
    :banner-url="team.metadata?.bannerUrl"
    :name="displayName"
    scope="team"
    :scope-id="String(team.id)"
    :editable="isAdminOrDeputy"
    @icon-updated="(url) => emit('iconUpdated', url)"
    @banner-updated="(url) => emit('bannerUpdated', url)"
  >
    <!-- 名前行 + アクション群 -->
    <div class="flex flex-col md:flex-row md:items-start gap-1 sm:gap-2 pt-1 [&_button]:min-h-11 [&_button]:min-w-11">
      <!-- 左: 戻る + 名前 + メタ情報 -->
      <div class="flex flex-col gap-1 min-w-0 md:flex-1">
        <div class="flex items-center gap-2 flex-wrap tag-on-light-band">
          <Button icon="pi pi-arrow-left" text rounded size="small" :aria-label="$t('button.back')" @click="emit('back')" />
          <h1 ref="heading" tabindex="-1" class="min-w-0 max-w-full text-xl sm:text-2xl font-bold truncate text-surface-900">
            {{ displayName }}
          </h1>
          <Tag :value="templateLabel[team.location?.template ?? ''] ?? team.location?.template ?? ''" severity="info" />
          <RoleBadge v-if="roleName" :role="roleName" class="shrink-0 whitespace-nowrap" />
        </div>
        <div class="flex items-center gap-3 text-xs sm:text-sm text-surface-500 flex-wrap pl-8">
          <span class="flex items-center gap-1 whitespace-nowrap" data-testid="scope-header-member-count">
            <i class="pi pi-users text-xs" />
            {{ memberCountText }}
          </span>
          <span
            v-if="extendedScopeOpen && team.visibility?.supporterEnabled"
            class="flex items-center gap-1 whitespace-nowrap"
            data-testid="scope-header-supporter-count"
          >
            <i class="pi pi-heart text-xs" />
            {{ supporterCountText }}
          </span>
        </div>
      </div>

      <!-- 右: アクションボタン群 -->
      <div class="flex items-center gap-2 flex-wrap min-w-0 md:flex-1">
        <FavoriteToggleButton
          v-if="team.numericId != null"
          entity-type="TEAM"
          :entity-id="String(team.numericId)"
          :entity-name="displayName"
        />
        <NuxtLink v-if="waiver.allowed.value && team.numericId != null && waiverPath" :to="waiverPath" class="hidden md:inline-flex rounded border px-3 py-2 text-sm" data-testid="team-waiver-link">
          {{ $t('recruitment.waiver.title') }}
        </NuxtLink>
        <div v-if="waiver.moduleState.value === 'error'" data-testid="waiver-module-error" role="alert">
          {{ $t('recruitment.waiver.loadError') }}
          <button type="button" class="min-h-11 min-w-11" data-testid="waiver-module-retry" @click="waiver.retry">{{ $t('recruitment.waiver.retry') }}</button>
        </div>
        <Button
          v-if="roleName && canOpenMarket"
          :label="$t('market.management.title')"
          icon="pi pi-shopping-bag"
          severity="secondary"
          outlined
          size="small"
          class="hidden md:inline-flex"
          data-testid="team-market-link"
          @click="navigateTo(`/teams/${team.slug}/market`)"
        />
        <!--
          フォロー（サポーター）状態の表示（CMP-261001-0835）。
          AC-1: APPROVED は roleName・supporterEnabled に関係なく「フォロー解除」導線を出す
          （SUPPORTER ロール自身も含む。フォロー承認で SUPPORTER ロールが付与されるため）。
          AC-4: 「フォローする」(NONE) は supporterEnabled=true かつ未所属（roleName なし）
          かつ同期エラーが無いときだけ出す。
          AC-6: UNKNOWN/LOADING の間は押せる状態を一切出さない（fail-close）。
        -->
        <!-- フォロー（サポーター）は先行リリースの範囲外機能。閉鎖中（未取得・取得失敗を含む）は出さない（陣 A4-2 T5・CMP-261201-2347）。 -->
        <template v-if="extendedScopeOpen">
          <!-- AC-9: 登録・解除は成功済みだが権限再取得が未同期。フォロー系操作は出さず再試行のみ出す。シェルはこの間、枠のエラーを隠すので、
               followStatus より先に判定して必ず出す（登録後は APPROVED。CMP-261226-0029 A-13）。 -->
          <span
            v-if="followPermissionSyncError"
            class="flex items-center gap-2 text-sm text-red-500"
            data-testid="follow-permission-sync-error"
          >
            <i class="pi pi-exclamation-triangle" />{{ $t('common.scopeShell.follow_permission_sync_error_body') }}
            <Button
              :label="$t('common.scopeShell.retry')"
              text
              size="small"
              class="min-h-11 min-w-11 shrink-0 whitespace-nowrap"
              data-testid="follow-permission-sync-retry-button"
              :loading="followLoading"
              @click="emit('retryFollowPermissionSync')"
            />
          </span>
          <template v-else-if="followStatus === 'APPROVED'">
            <Button
              icon="pi pi-heart-fill"
              :label="$t('common.scopeShell.follow_approved_badge')"
              :aria-label="$t('common.scopeShell.follow_unfollow_aria')"
              size="small"
              data-testid="follow-unfollow-button"
              :loading="followLoading"
              class="border-red-400 bg-red-50 text-red-500 hover:bg-red-100"
              outlined
              @click="emit('showCancelConfirm')"
            />
          </template>
          <!--
            検分修繕: PENDING の「取消」は SUPPORTER 以外の正規所属ロールを持つ人には出さない
            （MEMBER/ADMIN 等の正規所属に PENDING 申請が併存していても、BE はそれを解除対象として
            扱わないため、取消ボタンを出すと誤操作導線になる）。
          -->
          <span
            v-else-if="followStatus === 'PENDING' && (!roleName || roleName === 'SUPPORTER')"
            class="flex items-center gap-2 text-sm text-orange-500"
          >
            <i class="pi pi-clock" />{{ $t('common.scopeShell.follow_pending_label') }}
            <Button
              :label="$t('common.scopeShell.follow_pending_cancel_button')"
              size="small"
              severity="secondary"
              text
              data-testid="follow-pending-cancel-button"
              :loading="followLoading"
              @click="emit('cancelSupporter')"
            />
          </span>
          <span
            v-else-if="followStatus === 'ERROR'"
            class="flex items-center gap-2 text-sm text-red-500"
            data-testid="follow-fetch-error"
          >
            <i class="pi pi-exclamation-triangle" />{{ $t('common.scopeShell.follow_fetch_error') }}
            <Button
              :label="$t('common.scopeShell.retry')"
              text
              size="small"
              class="min-h-11 min-w-11 shrink-0 whitespace-nowrap"
              data-testid="follow-retry-button"
              @click="emit('retryFollowStatus')"
            />
          </span>
          <Button
            v-else-if="followStatus === 'NONE' && team.visibility?.supporterEnabled && !roleName"
            :label="$t('common.scopeShell.follow_apply_button')"
            icon="pi pi-heart"
            severity="secondary"
            outlined
            size="small"
            data-testid="follow-apply-button"
            :loading="followLoading"
            @click="emit('applySupporter')"
          />
        </template>
        <template v-if="team.visibility?.visibility === 'PUBLIC' && !roleName">
          <JoinRequestSelfStatusControl
            :status="joinRequestStatus"
            :loading="joinRequestLoading"
            :withdraw-loading="joinRequestWithdrawLoading"
            @apply="emit('applyJoinRequest')"
            @retry="emit('retryJoinRequestStatus')"
            @withdraw="emit('withdrawJoinRequest')"
          />
        </template>
        <!-- 低頻度アクション（市場出品導線・チーム内告知・チームから退出）:
             デスクトップ(sm以上)は従来どおりインライン表示 -->
        <Button
          v-if="canCreateListing && canOpenListingNew"
          :label="$t('market.action.post')"
          icon="pi pi-tag"
          severity="secondary"
          outlined
          size="small"
          class="hidden md:inline-flex"
          data-testid="team-listing-new-link"
          @click="navigateTo(`/teams/${team.slug}/recruitment-listings/new`)"
        />
        <Button
          v-if="roleName && roleName !== 'SUPPORTER'"
          :label="$t('announcement.broadcast_button_team')"
          icon="pi pi-megaphone"
          severity="secondary"
          size="small"
          class="hidden md:inline-flex"
          @click="openBroadcastWizard"
        />
        <!-- AC-2/AC-3: 応援者(SUPPORTER)には退出を出さない（退出できるのは ADMIN・MEMBER 等の正規加入者のみ）。 -->
        <Button
          v-if="roleName && roleName !== 'SUPPORTER'"
          :label="$t('teamShell.action.leave_button')"
          icon="pi pi-sign-out"
          severity="danger"
          outlined
          size="small"
          class="hidden md:inline-flex"
          data-testid="team-leave-button"
          @click="emit('showLeaveConfirm')"
        />

        <Button
          v-if="canArchive"
          :label="archiveLabel"
          icon="pi pi-box"
          severity="secondary"
          outlined
          size="small"
          class="hidden md:inline-flex min-h-11"
          data-testid="team-archive-button"
          :loading="archiveBusy"
          :disabled="archiveBusy || archiveSyncError"
          @click="requestArchive"
        />
        <span v-if="archiveSyncError" role="alert" class="text-sm text-red-500">
          {{ $t('teamShell.archive.syncError') }}
          <Button :label="$t('common.scopeShell.retry')" text :disabled="archiveBusy" @click="retryArchiveSync" />
        </span>

        <!-- モバイル(<sm): 低頻度アクションを「⋯」オーバーフローメニューへ格納 -->
        <div v-if="overflowMenuItems.length > 0" class="md:hidden">
          <Button
            icon="pi pi-ellipsis-v"
            text
            rounded
            severity="secondary"
            size="small"
            class="min-h-11 min-w-11"
            :aria-label="$t('common.moreActions')"
            @click="toggleOverflowMenu"
          />
          <Menu
            ref="overflowMenu"
            :model="overflowMenuItems"
            :pt="{ itemLink: { class: 'min-h-11 min-w-11' } }"
            popup
          />
        </div>
      </div>
    </div>
  </ProfileHeader>

  <LazyBroadcastWizard
    v-if="broadcastWizardMounted"
    v-model:visible="showBroadcastWizard"
    scope-type="TEAM"
    :scope-id="String(team.id)"
    :is-admin="isAdmin"
    :can-post-blog="canPostBlog"
  />
</template>

<style scoped>
/*
 * ProfileHeader の情報バンドはダークモードでも bg-surface-0（白）固定。
 * PrimeVue Tag のダークモード配色は淡色テキスト前提のため、白地では
 * 「家族」「管理者」等のタグが薄れて読みにくい。バンドが白である以上、
 * ダークモードでもライトモード相当の濃色トークンへ上書きする
 * （CSS 変数は子孫の Tag へ継承される）。
 */
:global(.p-dark) .tag-on-light-band {
  --p-tag-primary-background: var(--p-primary-100);
  --p-tag-primary-color: var(--p-primary-700);
  --p-tag-secondary-background: var(--p-surface-100);
  --p-tag-secondary-color: var(--p-surface-600);
  --p-tag-success-background: var(--p-green-100);
  --p-tag-success-color: var(--p-green-700);
  --p-tag-info-background: var(--p-sky-100);
  --p-tag-info-color: var(--p-sky-700);
  --p-tag-warn-background: var(--p-orange-100);
  --p-tag-warn-color: var(--p-orange-700);
  --p-tag-danger-background: var(--p-red-100);
  --p-tag-danger-color: var(--p-red-700);
  --p-tag-contrast-background: var(--p-surface-950);
  --p-tag-contrast-color: var(--p-surface-0);
}
</style>
