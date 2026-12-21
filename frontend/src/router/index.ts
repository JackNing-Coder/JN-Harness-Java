/**
 * 控制台路由：概览与八大能力面板全部按需懒加载，
 * 导航项元数据集中导出供 AppShell 渲染侧栏。
 */
import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

export interface ConsoleNavItem {
  name: string
  path: string
  title: string
  /** 侧栏折叠时显示的短标签（单字/字母徽标）。 */
  shortLabel: string
}

const consoleRouteConfigs = [
  {
    name: 'overview',
    path: '/',
    title: '概览',
    shortLabel: '览',
    component: () => import('../views/OverviewView.vue'),
  },
  {
    name: 'agents',
    path: '/agents',
    title: 'Agent 执行',
    shortLabel: 'A',
    component: () => import('../views/AgentPanelView.vue'),
  },
  {
    name: 'governance',
    path: '/governance',
    title: '工具治理',
    shortLabel: '治',
    component: () => import('../views/GovernancePanelView.vue'),
  },
  {
    name: 'llm',
    path: '/llm',
    title: 'LLM 网关',
    shortLabel: 'L',
    component: () => import('../views/LlmPanelView.vue'),
  },
  {
    name: 'models',
    path: '/models',
    title: '大模型配置',
    shortLabel: '模',
    component: () => import('../views/ModelConfigView.vue'),
  },
  {
    name: 'memory',
    path: '/memory',
    title: '记忆与知识',
    shortLabel: '知',
    component: () => import('../views/MemoryKnowledgePanelView.vue'),
  },
  {
    name: 'sessions',
    path: '/sessions',
    title: '会话调度',
    shortLabel: '会',
    component: () => import('../views/SessionPanelView.vue'),
  },
  {
    name: 'evaluation',
    path: '/evaluation',
    title: '质量评测',
    shortLabel: '评',
    component: () => import('../views/EvaluationPanelView.vue'),
  },
  {
    name: 'observability',
    path: '/observability',
    title: '可观测',
    shortLabel: '观',
    component: () => import('../views/ObservabilityPanelView.vue'),
  },
  {
    name: 'protocol',
    path: '/protocol',
    title: '协议适配',
    shortLabel: '协',
    component: () => import('../views/ProtocolPanelView.vue'),
  },
]

export const CONSOLE_NAV_ITEMS: ConsoleNavItem[] = consoleRouteConfigs.map(
  ({ name, path, title, shortLabel }) => ({ name, path, title, shortLabel }),
)

const routes: RouteRecordRaw[] = [
  ...consoleRouteConfigs.map((item) => ({
    path: item.path,
    name: item.name,
    component: item.component,
    meta: { title: item.title, shortLabel: item.shortLabel },
  })),
  { path: '/:pathMatch(.*)*', redirect: '/' },
]

export const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

router.afterEach((to) => {
  if (typeof document === 'undefined') {
    return
  }
  const title = typeof to.meta.title === 'string' ? to.meta.title : ''
  document.title = title ? `${title} - JN Harness 控制台` : 'JN Harness 控制台'
})

export default router
