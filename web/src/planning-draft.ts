import './theme.css'
import { createApp, h } from 'vue'
import PlanningDraftPage from './PlanningDraftPage.vue'
import ToastHost from './ToastHost.vue'

createApp({
  render: () => h('div', [h(ToastHost), h(PlanningDraftPage)]),
}).mount('#app')
