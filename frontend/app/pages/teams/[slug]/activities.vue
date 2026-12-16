<script setup lang="ts">
definePageMeta({ middleware: 'auth' })
const route = useRoute()
const teamSlug = String(route.params.slug)
const { isMember, isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)

const showGuide = ref(false)
onMounted(loadPermissions)
</script>

<template>
  <div>
    <PageHeader :title="$t('activity.pageTitle')" help @help="showGuide = true">
      <!-- 所属者向けの導線（F06.4.1 §2.2。頑張りの共有履歴）。ADMIN/DEPUTY 専用のテンプレートリンク（#actions・AC-76）とは分ける -->
      <template v-if="isMember" #subtitle>
        <NuxtLink
          :to="`/teams/${teamSlug}/effort-records`"
          class="inline-flex min-h-11 items-center gap-1 text-sm font-medium text-primary hover:underline"
          data-testid="activities-effort-link"
        >
          <i class="pi pi-chart-line" aria-hidden="true" />
          {{ $t('effort.teamHistory.link') }}
        </NuxtLink>
      </template>
      <template v-if="isAdminOrDeputy" #actions>
        <NuxtLink :to="`/teams/${teamSlug}/activity-templates`">
          <Button :label="$t('activity.templateLink')" icon="pi pi-file-edit" outlined size="small" />
        </NuxtLink>
      </template>
    </PageHeader>

    <ActivityRecordList scope-type="TEAM" :scope-id="teamSlug" :is-member="isMember" />

    <ActivityGuideModal v-model:visible="showGuide" />
  </div>
</template>
