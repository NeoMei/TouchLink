import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { sanitizeUserMessage } from '../src/formatters.ts'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const srcDir = path.resolve(__dirname, '../src')

test('sanitizeUserMessage strips UniHub branding while preserving actionable error hints', () => {
  assert.equal(
    sanitizeUserMessage('请使用 TouchLink 重新登录 UniHub'),
    '请重新登录灵指账号',
  )
  assert.equal(
    sanitizeUserMessage('UNIHUB_ORIGIN / UNIHUB_APP_ID not configured'),
    '灵指账号服务暂未就绪，请稍后重试或联系管理员',
  )
  assert.equal(
    sanitizeUserMessage('UniHub token does not match current TouchLink user'),
    '当前账号会话已变更，请重新登录灵指账号',
  )
  assert.equal(
    sanitizeUserMessage('UniHub 密码错误，请重试'),
    '灵指账号 密码错误，请重试',
  )
  const upstreamErr = sanitizeUserMessage('请求 https://unihub.quukk.com/api 失败：验证码已过期')
  assert.ok(!/unihub|归一/i.test(upstreamErr))
  assert.ok(upstreamErr.includes('验证码已过期'))
})

test('web_console user-facing UI copy contains no UniHub or 归一 branding', () => {
  const appSource = fs.readFileSync(path.join(srcDir, 'App.tsx'), 'utf8')
  const storeSource = fs.readFileSync(path.join(srcDir, 'components/StorePanel.tsx'), 'utf8')
  const fmtSource = fs.readFileSync(path.join(srcDir, 'formatters.ts'), 'utf8')
  const htmlSource = fs.readFileSync(path.resolve(__dirname, '../index.html'), 'utf8')

  // No external UniHub SSO portal button or visible UniHub/归一 strings in UI copy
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

  // Ensure formatters only use UniHub/归一 inside sanitizer regexes, not display labels
  const labelsSection = fmtSource.split('export function sanitizeUserMessage')[0]
  assert.ok(!/unihub|归一/i.test(labelsSection.replace(/unihub_sync/g, '')))
})
