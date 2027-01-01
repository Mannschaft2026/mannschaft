<script setup lang="ts">
definePageMeta({
  layout: 'auth',
  middleware: 'auth',
})
</script>

<template>
  <div class="flex flex-col items-center gap-6 text-center">
    <i class="pi pi-check-circle text-5xl text-green-500" />

    <div class="flex flex-col gap-2">
      <h2 class="text-xl font-bold">{{ $t('personal_pages.account_restore.title') }}</h2>
      <p class="text-surface-500">
        {{ $t('personal_pages.account_restore.reason') }}<br >
        {{ $t('personal_pages.account_restore.continue') }}
      </p>
    </div>

    <div class="flex w-full flex-col gap-3">
      <Button
        :label="$t('personal_pages.account_restore.home')"
        icon="pi pi-home"
        class="w-full"
        @click="navigateTo('/')"
      />
      <Button
        :label="$t('settings.account.page_title')"
        icon="pi pi-cog"
        severity="secondary"
        outlined
        class="w-full"
        @click="navigateTo('/settings/account')"
      />
    </div>

    <p class="text-xs text-surface-400">
      {{ $t('personal_pages.account_restore.again') }}
    </p>
  </div>
</template>
