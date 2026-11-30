import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'

import App from './App.vue'
import { router } from './router'
import { redirectToLogin } from './router/loginRedirect'
import { fetchCsrfToken, setHttpHooks } from './api/http'
import { handleApiError } from './utils/handleError'

const app = createApp(App).use(createPinia()).use(router).use(ElementPlus, { locale: zhCn })

// 401 → login page with redirect (架构 §3.3 step 6). #30 also clears the auth store here.
setHttpHooks({ onUnauthenticated: () => redirectToLogin(router) })
// Errors no caller handled still get the US-71 treatment.
app.config.errorHandler = (err) => handleApiError(err)

// ADR-004 §9: get a CSRF cookie at start-up. Not awaited: a write issued before it lands
// shares the same request, and a failure here resurfaces on that write.
fetchCsrfToken().catch(() => undefined)

app.mount('#app')
