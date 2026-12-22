async page => {
  // 在 platform-web 运行 npm run build 和 npm run preview -- --host 127.0.0.1 --port 41938 --strictPort
  // 在独立的 playwright-cli 会话执行 run-code --filename=e2e/hpa-permissions.js
  const origin = 'http://127.0.0.1:41938'
  const context = await page.context().browser().newContext({ serviceWorkers: 'block' })
  const tab = await context.newPage()
  const tenant = { tenantId: 'qa', tenantName: 'qa', clusters: [{ clusterId: 'qa', clusterName: 'qa', namespaces: ['qa'] }] }
  const row = {
    name: 'qa-scale', namespace: 'qa', minReplicas: 1, maxReplicas: 3, metrics: [],
    scaleTargetRef: { kind: 'Deployment', name: 'demo', apiVersion: 'apps/v1' },
  }
  const editPage = 'tenant:page:hpa.edit'
  const create = 'tenant:hpa:create'
  const update = 'tenant:hpa:update'
  const remove = 'tenant:hpa:delete'
  const base = ['tenant:page:hpa.list', 'tenant:hpa:list', 'tenant:hpa:get', 'tenant:cluster:capability:view']
  const errors = []
  let grants = []
  let detailReads = 0
  tab.setDefaultTimeout(5000)
  tab.on('pageerror', e => errors.push(e.message))
  tab.on('console', m => { if (m.type() === 'error') errors.push(m.text()) })
  try {
    await tab.addInitScript(({ tenant, origin }) => {
      if (location.origin !== origin) return
      localStorage.setItem('platform_access_token', 'local-ui-test')
      localStorage.setItem('platform_current_tenant', JSON.stringify(tenant))
      localStorage.setItem('platform_resource_context', JSON.stringify({ tenantId: 'qa', clusterId: 'qa', namespace: 'qa' }))
    }, { tenant, origin })
    await tab.route('**/*', route => {
      const { origin: host, pathname } = new URL(route.request().url())
      if (host !== origin) return route.abort()
      if (pathname.startsWith('/auth/')) return route.fulfill({ json: { code: 200 } })
      if (!pathname.startsWith('/api/')) return route.continue()
      if (pathname === '/api/hpas/qa-scale') detailReads++
      const data = {
        '/api/user/me': { username: 'qa', permissions: [...base, ...grants], platformRoles: [] },
        '/api/user/my-tenants': [{ id: 'qa', name: 'qa', status: 1 }],
        '/api/context': { tenants: [tenant] },
        '/api/cluster/capability/get': { autoscaling: ['v2'], 'metrics.k8s.io': ['v1beta1'] },
        '/api/cluster/component-flags': { 'hpa-resource-metrics': { available: true, enabled: true } },
        '/api/hpas/list': [row],
        '/api/hpas/qa-scale': row,
        '/api/workloads/list': [{ name: 'demo', kind: 'deployment' }],
      }[pathname] ?? []
      return route.fulfill({ json: { code: 200, data } })
    })

    const cases = [
      ['只读', [], false, []],
      ['仅编辑页', [editPage], false, []],
      ['仅创建', [editPage, create], true, []],
      ['仅编辑', [editPage, update], false, ['编辑']],
      ['仅删除', [remove], false, ['删除']],
      ['全部', [editPage, create, update, remove], true, ['编辑', '删除']],
    ]
    for (const [role, permissions, showCreate, items] of cases) {
      grants = permissions
      await tab.goto(origin + '/resources/hpas')
      const target = tab.getByRole('row').filter({ hasText: 'qa-scale' })
      await target.waitFor()
      const button = tab.getByRole('button', { name: '创建 HPA', exact: true })
      if (await button.count() !== Number(showCreate)) throw Error(role + '的创建按钮显隐错误')
      await tab.keyboard.press('Control+k')
      const palette = tab.getByRole('dialog', { name: '页面搜索' })
      await palette.getByRole('textbox').fill('HPA')
      await palette.getByRole('button').first().waitFor()
      if (await palette.getByRole('button', { name: /创建 HPA/ }).count() !== Number(showCreate)) {
        throw Error(role + '的创建快捷入口显隐错误')
      }
      await tab.keyboard.press('Escape')
      await palette.waitFor({ state: 'hidden' })
      const menu = target.locator('button')
      if (!items.length) {
        if (await menu.count()) throw Error(role + '不应出现操作菜单')
        continue
      }
      await menu.click()
      const entries = tab.locator('.el-dropdown-menu:visible [role="menuitem"]')
      await entries.first().waitFor()
      const actual = (await entries.allInnerTexts()).map(x => x.trim())
      if (actual.join() !== items.join()) throw Error(role + '的菜单不符合预期 ' + actual.join())
    }

    for (const [permissions, query, expected] of [
      [[editPage, update], '', '没有创建 HPA 的权限'],
      [[editPage, create], '?name=qa-scale', '没有编辑 HPA 的权限'],
      [[editPage, update], '?name=qa-scale', '保存'],
    ]) {
      grants = permissions
      detailReads = 0
      await tab.goto(origin + '/resources/hpas/editor' + query)
      await tab.getByText(expected, { exact: true }).first().waitFor()
      if (detailReads !== Number(expected === '保存')) throw Error('编辑器详情读取次数异常')
    }
    if (errors.length) throw Error(errors.join('\n'))
    return 'HPA 列表与快捷入口 6 种权限组合、编辑器 3 条访问路径通过'
  } finally {
    await context.close()
  }
}
