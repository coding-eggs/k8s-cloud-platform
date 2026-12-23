async page => {
  // 本地构建后用 npm run preview -- --host 127.0.0.1 --port 41938 --strictPort
  // 运行 playwright-cli run-code --filename=e2e/component-notices.js，所有接口均使用本地样本。
  const origin = 'http://127.0.0.1:41938'
  const context = await page.context().browser().newContext({ serviceWorkers: 'block' })
  const tab = await context.newPage()
  tab.setDefaultTimeout(5000)
  const permissions = ['platform:page:cluster', 'platform:cluster:manage']
  const cluster = { clusterId: 'qa', clusterName: 'qa', profile: 'BUSINESS', enabled: 1 }
  const field = { key: 'platform.ingressPortPool', label: '应用端口池', type: 'portRange', defaultValue: { from: 32180, to: 32181 } }
  const istio = {
    code: 'istio', name: 'Istio', state: 'INSTALLED_HEALTHY', features: [], namespace: 'istio-system',
    version: '1.31.3', availableVersions: ['1.31.3'], installedChartVersion: '1.31.3', editableFields: [field],
  }
  const op = { id: 1, componentCode: 'istio', clusterId: 'qa', action: 'UPGRADE', status: 'SUCCESS' }
  let scenario, submits, polls
  const errors = []
  tab.on('pageerror', e => errors.push(e.message))
  try {
    await tab.addInitScript(() => localStorage.setItem('platform_access_token', 'local-ui-test'))
    await tab.route('**/*', route => {
      const { origin: host, pathname } = new URL(route.request().url())
      if (host !== origin) return route.abort()
      const reply = (data, code = 200, msg = '', status = 200) => route.fulfill({ status, json: { code, msg, data } })
      if (pathname.startsWith('/auth/')) return reply(null)
      if (!pathname.startsWith('/api/')) return route.continue()
      if (pathname === '/api/cluster/components/operations/1/abandon') {
        submits++
        return reply(null, 5000, '该操作已经结束')
      }
      if (pathname === '/api/cluster/components/apply') {
        submits++
        if (scenario === '冲突') return reply(null, 10054, 'NodePort 32182 已被占用或预留')
        if (scenario === '拒绝') return reply(null, 403, '无权管理集群组件', 403)
        return reply(2)
      }
      if (pathname === '/api/cluster/components/operations/get') {
        polls++
        if (scenario === '轮询') return reply(null, 5000, '读取操作记录失败')
        if (scenario === '成功') return reply({ ...op, id: 2, message: '升级完成' })
        return reply({ ...op, id: 2, status: 'FAILED', message: 'Helm 回滚失败' })
      }
      const data = {
        '/api/user/me': { username: 'qa', platformRoles: ['admin'], permissions },
        '/api/context': { tenants: [] },
        '/api/cluster/get': cluster,
        '/api/cluster/components': [istio],
        '/api/cluster/components/operations/list': [op],
      }
      return reply(pathname in data ? data[pathname] : [])
    })

    for (const [kind, message, applyCount, pollCount] of [
      ['表单', '起始端口不能大于结束端口', 0, 0],
      ['冲突', 'NodePort 32182 已被占用或预留', 1, 0],
      ['拒绝', '无权管理集群组件', 1, 0],
      ['轮询', '读取操作记录失败', 1, 1],
      ['执行', 'Helm 回滚失败（可在组件列表的「上次操作」查看详情）', 1, 1],
      ['成功', '操作完成。升级完成', 1, 1],
      ['中止', '该操作已经结束', 1, 0],
    ]) {
      scenario = kind
      op.status = kind === '中止' ? 'RUNNING' : 'SUCCESS'
      submits = polls = 0
      await tab.goto(origin + '/clusters/detail?clusterId=qa')
      await tab.getByRole('tab', { name: '集群组件' }).click()
      const row = tab.getByRole('row').filter({ has: tab.getByText('Istio', { exact: true }) })
      if (kind === '中止') {
        await row.locator('.cc-op-tag').click()
        await tab.getByRole('button', { name: '中止操作' }).click()
      } else {
        await row.getByRole('button', { name: '编辑' }).click()
        const port = tab.getByPlaceholder(kind === '表单' ? '起始端口' : '结束端口')
        await port.fill('32182')
        await port.press('Tab')
        await tab.locator('.el-dialog:visible').getByRole('button', { name: '确定', exact: true }).click()
      }
      if (applyCount) await tab.locator('.el-message-box:visible .el-button--primary').click()
      const notices = tab.locator('.el-message__content')
      await notices.filter({ hasText: message }).first().waitFor()
      const actual = await notices.allTextContents()
      if (actual.length !== 1 || submits !== applyCount || polls !== pollCount) {
        errors.push(kind + '：提交 ' + submits + ' 次，轮询 ' + polls + ' 次，提示 ' + actual.join(' / '))
      }
    }
    if (errors.length) throw Error(errors.join('\n'))
    return '表单校验、端口冲突、403、轮询失败、Helm 失败和成功、中止失败均只提示一次'
  } finally {
    await context.close()
  }
}
