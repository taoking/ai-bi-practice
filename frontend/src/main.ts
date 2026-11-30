import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'

import App from './App.vue'
import { onUnauthenticated, router } from './router'
import { fetchCsrfToken, setHttpHooks } from './api/http'
import { installGlobalErrorHandlers } from './utils/globalErrors'

// Pinia before the router: the router's first navigation runs the auth guard, which uses the store.
const app = createApp(App).use(createPinia())

// 401 → clear the auth store, then /login?redirect=<path> (架构 §3.3 step 6; see router/guards.ts).
setHttpHooks({ onUnauthenticated })
// Errors no caller handled still get the US-71 treatment; Vue's `info` goes to the console log.
installGlobalErrorHandlers(app)

// ADR-004 §9: get a CSRF cookie at start-up. Not awaited: a write issued before it lands
// shares the same request, and a failure here resurfaces on that write.
// GET /api/auth/me follows from the router guard on the first navigation (US-03).
fetchCsrfToken().catch(() => undefined)

app.use(router).use(ElementPlus, { locale: zhCn })
app.mount('#app')
