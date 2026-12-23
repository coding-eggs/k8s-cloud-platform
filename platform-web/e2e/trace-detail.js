async page => {
  // 在 platform-web 构建后运行 npm run preview -- --host 127.0.0.1 --port 41938 --strictPort
  // 使用独立 playwright-cli 会话执行 run-code --filename=e2e/trace-detail.js
  const origin = 'http://127.0.0.1:41938'
  const context = await page.context().browser().newContext({ serviceWorkers: 'block' })
  const tab = await context.newPage()
  tab.setDefaultTimeout(5000)
  const traceId = '12345678123456781234567812345678'
  const hiddenId = 'abcdabcdabcdabcdabcdabcdabcdabcd'
  const list = origin + '/mesh/traces?service=demo'
  const tenant = { tenantId: 'qa', name: 'qa', clusters: [{ clusterId: 'qa', clusterName: 'qa', namespaces: ['qa', 'other'] }] }
  const permissions = ['tenant:page:mesh.trace', 'tenant:trace:search', 'tenant:trace:get']
  const startTimeUnixNano = '1798026140000000000'
  const row = { traceId, rootService: 'demo', rootName: 'GET /demo', startTimeUnixNano, durationMs: 10, spanCount: 1 }
  const span = {
    spanId: '0123456789abcdef', serviceName: 'demo', name: row.rootName, namespace: 'qa', clusterName: 'qa',
    startTimeUnixNano, endTimeUnixNano: '1798026140010000000', durationMs: 10, statusCode: 'STATUS_CODE_OK', attributes: {},
  }
  const denied = '链路不存在或无权查看'
  const errors = []
  let reads = 0
  let deniedReads = 0
  tab.on('pageerror', e => errors.push(e.message))
  try {
    await tab.addInitScript(({ origin, tenant }) => {
      if (location.origin !== origin) return
      localStorage.setItem('platform_access_token', 'local-ui-test')
      localStorage.setItem('platform_current_tenant', JSON.stringify(tenant))
      localStorage.setItem('platform_resource_context', JSON.stringify({ tenantId: 'qa', clusterId: 'qa', namespace: 'qa' }))
    }, { origin, tenant })
    await tab.route('**/*', route => {
      const { origin: host, pathname } = new URL(route.request().url())
      if (host !== origin) return route.abort()
      if (pathname.startsWith('/auth/')) return route.fulfill({ json: { code: 200 } })
      if (!pathname.startsWith('/api/')) return route.continue()
      if (pathname === '/api/traces/' + hiddenId) {
        deniedReads++
        return route.fulfill({ json: { code: 10051, msg: denied, data: null } })
      }
      if (pathname === '/api/traces/' + traceId) reads++
      const data = {
        '/api/user/me': { username: 'qa', permissions, platformRoles: [] },
        '/api/user/my-tenants': [{ id: 'qa', name: 'qa', status: 1 }],
        '/api/context': { tenants: [tenant] },
        '/api/traces/services': ['demo'],
        '/api/traces/search': [row],
        ['/api/traces/' + traceId]: { traceId, spans: [span] },
      }[pathname] ?? []
      return route.fulfill({ json: { code: 200, data } })
    })

    const drawer = tab.locator('.trace-drawer:visible')
    const service = tab.locator('.trace-table .trace-svc').filter({ hasText: /^demo$/ })
    const detail = drawer.getByText(traceId, { exact: true })
    await tab.goto(list)
    await service.click()
    await detail.waitFor()
    const link = list + '&trace=' + traceId
    await tab.waitForURL(link)
    for (const close of ['按钮', 'Esc']) {
      if (close === 'Esc') {
        await tab.goto(link)
        await detail.waitFor()
        await tab.keyboard.press('Escape')
      } else {
        await drawer.locator('.el-drawer__close-btn').click()
      }
      await drawer.waitFor({ state: 'hidden' })
      if (tab.url() !== list) errors.push(close + '关闭后未清除 Trace ID 或丢失服务筛选')
      const before = reads
      await tab.reload()
      await service.waitFor()
      if (reads !== before || await drawer.count()) errors.push(close + '关闭后刷新又打开详情')
    }

    await tab.goto(list + '&trace=' + hiddenId)
    const messages = tab.locator('.el-message__content').filter({ hasText: denied })
    await messages.first().waitFor()
    await drawer.waitFor({ state: 'hidden' })
    if (deniedReads !== 1 || await messages.count() !== 1) {
      errors.push('无权查看时请求 ' + deniedReads + ' 次，提示 ' + await messages.count() + ' 次')
    }
    if (tab.url() !== list) errors.push('无权查看时未清除失效的 Trace ID')
    await tab.reload()
    await service.waitFor()
    if (deniedReads !== 1) errors.push('刷新后再次请求无权查看的详情')

    await tab.locator('.ctx-cascader:visible .el-input__wrapper').click()
    await tab.locator('.el-cascader-panel:visible').getByText('other', { exact: true }).click()
    await tab.locator('.trace-result-scope').getByText('other', { exact: true }).waitFor()
    await tab.waitForURL(origin + '/mesh/traces')
    if (await tab.locator('.trace-direct-input input').inputValue()) errors.push('切换空间后残留 Trace ID')
    if (errors.length) throw Error(errors.join('\n'))
    return '列表打开、分享链接、按钮和 Esc 关闭、刷新、保留服务筛选、无权限单次提示及切换空间通过'
  } finally {
    await context.close()
  }
}
