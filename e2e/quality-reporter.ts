import type { FullResult, Reporter, TestCase, TestResult } from '@playwright/test/reporter'
import { existsSync, mkdirSync, writeFileSync } from 'node:fs'
import { join, relative } from 'node:path'
import type { PerformanceReport } from './quality-performance'

export default class QualityReporter implements Reporter {
  private readonly cases: object[] = []
  private findings = 0

  constructor(private options: { scope: string }) {}

  onTestEnd(test: TestCase, result: TestResult) {
    if (result.status === 'skipped') return
    const body = (name: string) => result.attachments.find(entry => entry.name === name)?.body?.toString()
    const data = body('quality-performance')
    const performance: PerformanceReport | undefined = data ? JSON.parse(data) : undefined
    const android = body('android-metrics')
    const failed = result.status !== test.expectedStatus
    const run = body('fixture-evidence') ?? result.annotations.find(item => item.type === '_fixture-evidence')?.description
    const evidence = result.attachments.flatMap(entry => entry.path ? [relative(process.cwd(), entry.path)] : [])
    if (failed && run) evidence.push(relative(process.cwd(), run))
    if (failed || performance?.issues.length) this.findings++
    const record = {
      project: test.parent.project()?.name, title: test.title, status: result.status, repeat: test.repeatEachIndex, retry: result.retry,
      location: relative(process.cwd(), test.location.file) + ':' + test.location.line,
      durationMs: result.duration, performance, android: android ? JSON.parse(android) : undefined,
      errors: result.errors.map(error => error.message),
      evidence,
    }
    this.cases.push(record)
    // Playwright replaces the project report on the next run, including a successful retry.
    if (failed && run && existsSync(join(run, '.panda-temp.json'))) {
      writeFileSync(join(run, 'failure.json'), JSON.stringify(record, null, 2) + '\n')
    }
  }

  onEnd(result: FullResult) {
    const dir = '.tmp/e2e-reports'
    mkdirSync(dir, { recursive: true })
    const path = join(dir, this.options.scope + '-quality.json')
    writeFileSync(path, JSON.stringify({ status: result.status, findings: this.findings, cases: this.cases }, null, 2) + '\n')
    console.log(`[quality] ${this.findings} 个测试尝试有失败或性能提示，报告见 ${path}`)
  }
}
