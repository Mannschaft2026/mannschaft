import { defineNuxtPlugin, useNuxtApp } from '#app'
import {
  optimizeInitialLocaleMessages,
  restoreInitialLocaleMessages,
} from '~/utils/initialLocaleMessages'

export default defineNuxtPlugin({
  name: 'i18n-initial-messages',
  hooks: {
    'i18n:beforeLocaleSwitch': optimizeInitialLocaleMessages,
    'app:created'() {
      restoreInitialLocaleMessages(useNuxtApp())
    },
    'app:error'() {
      restoreInitialLocaleMessages(useNuxtApp())
    },
  },
})
