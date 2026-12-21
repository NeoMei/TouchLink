import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { formatLedgerMemo, sanitizeUserMessage } from '../src/formatters.ts'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const srcDir = path.resolve(__dirname, '../src')

test('sanitizeUserMessage handles strings, arrays, objects, codes, and URLs cleanly', () => {
  const cases: Array<[unknown, RegExp]> = [
    ['UniHub 登录失败，请检查密码', /密码/],
    ['UniHub token does not match current TouchLink user', /重新登录/],
    ['https://unihub.example.invalid/v1/account：验证码已过期', /验证码.*过期/],
    ['UNIHUB_AUTH_EXPIRED: 请重新登录', /重新登录|登录.{0,4}过期/],
    ['UNIHUB_INSUFFICIENT_CREDITS: 账户余额不足', /额度不足|余额不足/],
    ['UNIHUB_CONFIG_MISSING: not configured', /管理员/],
    ['授权失败，错误来自 https://unihub.quukk.com/callback ，请重试', /重试/],
    ['操作失败，请保留原有配对', /保留原有配对/],
    [[{ loc: ['body', 'email'], msg: '邮箱格式错误' }], /邮箱|输入|参数|请求/],
    [{ message: 'UniHub 登录失败，验证码错误' }, /登录|验证|请求|失败/],
    ['UNIHUB_AUTH_EXPIRED', /重新登录/],
    ['UNIHUB_INSUFFICIENT_CREDITS', /余额不足/],
  ]

  for (const [raw, desired] of cases) {
    const out = sanitizeUserMessage(raw)
    assert.match(out, desired)
    assert.doesNotMatch(out, /uni[ ._-]*hub|归一|_[A-Z]/i)
  }

  // Ensure sensitive object fields are never leaked
  const sensitiveOut = sanitizeUserMessage({
    token: 'secret_tok_12345',
    input: 'my_secret_password',
    message: '验证码错误',
  })
  assert.equal(sensitiveOut, '验证码错误')
})

test('formatLedgerMemo rewrites only known legacy system templates and preserves customer memos', () => {
  assert.equal(formatLedgerMemo('UniHub 扫码充值同步入账 (wechat)'), '灵指站内充值同步入账 (wechat)')
  assert.equal(formatLedgerMemo('UniHub 扫码充值同步入账 (unihub)'), '灵指站内充值同步入账 (TouchLink)')
  assert.equal(formatLedgerMemo('UniHub 悬赏预算包订单同步 (QT301)'), '悬赏预算包订单同步 (QT301)')
  assert.equal(
    formatLedgerMemo('初始化演示管理员余额（接入 UniHub 后由真实充值同步）'),
    '初始化演示管理员余额（后续由站内充值同步）',
  )
  assert.equal(formatLedgerMemo('开发环境模拟 UniHub 充值'), '开发环境模拟充值')
  // Unrelated customer/user memos must stay untouched
  assert.equal(formatLedgerMemo('客户备注：UniHub 对接测试 123'), '客户备注：UniHub 对接测试 123')
  assert.equal(formatLedgerMemo('发布悬赏《视频号归档》(10 份)'), '发布悬赏《视频号归档》(10 份)')
})

test('web_console user-facing UI copy contains no UniHub or 归一 branding and uses formatLedgerMemo', () => {
  const appSource = fs.readFileSync(path.join(srcDir, 'App.tsx'), 'utf8')
  const storeSource = fs.readFileSync(path.join(srcDir, 'components/StorePanel.tsx'), 'utf8')
  const fmtSource = fs.readFileSync(path.join(srcDir, 'formatters.ts'), 'utf8')
  const htmlSource = fs.readFileSync(path.resolve(__dirname, '../index.html'), 'utf8')

  assert.ok(appSource.includes('{formatLedgerMemo(e.memo)}'))
  assert.ok(!appSource.includes('前往 UniHub'))
  assert.ok(!appSource.includes('UniHub 邮箱'))
  assert.ok(!appSource.includes('UniHub 手机号'))
  assert.ok(!appSource.includes('UniHub 登录'))
  assert.ok(!appSource.includes('UniHub 账号'))
  assert.ok(!appSource.includes('UniHub 托管'))
  assert.ok(!appSource.includes('同步 UniHub'))
  assert.ok(!appSource.includes('归一'))
  assert.ok(!storeSource.replace(/getUniHubToken|unihub_access_token/g, '').match(/unihub|归一/i))
  assert.ok(!htmlSource.includes('UniHub'))
  assert.ok(!htmlSource.includes('归一'))

  const labelsSection = fmtSource.split('const SENSITIVE_ERROR_KEYS')[0]
  assert.ok(!/unihub|归一/i.test(labelsSection.replace(/unihub_sync/g, '')))
})
