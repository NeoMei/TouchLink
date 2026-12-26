import { sanitizeUserMessage } from './formatters'

export interface AuthConfig {
  unihub_enabled: boolean
  web_sso_enabled: boolean
  unihub_origin: string
  unihub_app_id: string
  dev_login_enabled: boolean
}

export interface UserInfo {
  id: string
  unihub_user_id: string | null
  unihub_account_id: string
  unihub_access_tier: string
  username: string
  display_name: string
  email: string
  phone: string
  role: string
  reputation_score: number
}

export interface WalletInfo {
  currency?: string
  available_cents: number
  frozen_escrow_cents: number
  pending_claim_cents: number
  total_earned_cents?: number
  total_spent_cents?: number
  token_credits?: number
}

export interface StoreCategory {
  id: 'service_sub' | 'bounty_fund' | 'ai_token' | 'hardware'
  name: string
  subtitle: string
}

export interface StoreSku {
  sku_id: string
  category: 'service_sub' | 'bounty_fund' | 'ai_token' | 'hardware'
  name: string
  badge: string
  price_cents: number
  original_price_cents: number
  grant_bounty_cents: number
  grant_tokens: number
  highlight: string
  description: string
  features: string[]
  requires_shipping: boolean
}

export interface StoreOrder {
  id: string
  order_no: string
  category: 'service_sub' | 'bounty_fund' | 'ai_token' | 'hardware'
  sku_id: string
  title: string
  quantity: number
  unit_price_cents: number
  total_cents: number
  provider: string
  unihub_topup_id: string
  code_url: string
  status: string
  fulfillment_status: string
  grant_tokens: number
  grant_bounty_cents: number
  shipping: { name?: string; phone?: string; address?: string; note?: string }
  paid_at: string | null
  created_at: string | null
}

export interface WeChatCsAgentEvent {
  at: string
  event: 'connected' | 'reconnected' | 'tool_call' | 'rejected' | 'disconnected' | 'token_rotated' | string
  tool: string
  status: 'ok' | 'error' | string
  duration_ms: number
  detail: string
}

export interface WeChatCsAgentRuntime {
  slot_limit: number
  slot_used: number
  bound: boolean
  connection_state: 'unconnected' | 'online' | 'running' | 'idle'
  session_id: string
  agent_name: string
  agent_version: string
  client_ip: string
  connected_at: string | null
  last_seen_at: string | null
  seconds_since_last_seen: number | null
  in_flight: number
  current_tool: string
  current_started_at: string | null
  last_method: string
  last_tool: string
  last_status: 'ok' | 'error' | 'running' | 'idle' | string
  last_error: string
  last_duration_ms: number
  session_call_count: number
  rejected_attempts: number
  recent_events: WeChatCsAgentEvent[]
}

export interface WeChatCsWorkingHours {
  enabled: boolean
  start: string
  end: string
  timezone?: string
  off_hours_reply: string
}

export interface WeChatCsGroupConfig {
  enabled: boolean
  whitelist_groups: string[]
  reply_on_mention_only: boolean
  bot_mention_names: string[]
}

export interface WeChatCsSubscription {
  id: string
  tenant_id?: string
  service_code: string
  account_label?: string
  channel_type?: string
  channel_capabilities?: Record<string, any>
  plan_id: string
  mode: 'official_agent' | 'external_mcp' | 'hybrid'
  external_reply_only?: boolean
  status: string
  is_active: boolean
  expires_at: string | null
  bound_device_id: string
  bound_device_online: boolean
  bound_device_model: string
  bound_device_esp32_ready: boolean
  wechat_account_name: string
  wechat_id: string
  wechat_clone_slot: 'primary' | 'clone'
  binding_version?: number
  event_seq?: number
  consumer_cursor_seq?: number
  needs_unread_reconcile?: boolean
  last_notification_at?: string | null
  last_device_disconnect_at?: string | null
  last_device_reconnect_at?: string | null
  mcp_token_prefix: string
  mcp_endpoint: string
  agent_persona: string
  greeting_text: string
  escalation_keywords: string[]
  escalation_notify_webhook?: string
  escalation_notify_email?: string
  poll_interval_sec: number
  auto_reply_enabled: boolean
  last_patrol_at?: string | null
  working_hours?: WeChatCsWorkingHours
  group_cs?: WeChatCsGroupConfig
  stats: { replies_sent?: number; rules_matched?: number; escalations?: number; mcp_calls?: number; rejected_agent_attempts?: number }
  agent_runtime?: WeChatCsAgentRuntime
  updated_at: string | null
}

export interface WeChatCsRule {
  id: string
  rule_type: 'faq_script' | 'action_rule' | 'quick_reply'
  name: string
  trigger_keywords: string[]
  match_mode: 'any_keyword' | 'all_keywords' | 'intent_llm'
  reply_template: string
  action_type: 'reply_text' | 'forward_to_group' | 'escalate_human' | 'run_blueprint' | 'tag_customer'
  action_params: Record<string, any>
  priority: number
  enabled: boolean
  hit_count: number
  updated_at: string | null
}

export interface WeChatCsLog {
  id: string
  subscription_id?: string
  device_id: string
  actor: string
  customer_name: string
  incoming_text: string
  reply_text: string
  matched_rule_name: string
  action_taken: string
  action_detail?: string
  msg_type?: string
  is_group?: boolean
  status: string
  client_request_id?: string
  outbound_id?: string
  binding_version?: number
  redacted?: boolean
  created_at: string | null
}

export interface WeChatCsCustomer {
  id: string
  subscription_id?: string
  customer_name: string
  customer_key?: string
  is_group: boolean
  tags: string[]
  human_takeover: boolean
  takeover_reason: string
  takeover_at: string | null
  takeover_version?: number
  assigned_owner?: string
  last_inbound_seq?: number
  last_inbound_at?: string | null
  last_incoming_text: string
  last_reply_text: string
  last_message_at: string | null
  message_count: number
  updated_at: string | null
}

export interface WeChatCsWorkspace {
  subscription: WeChatCsSubscription
  instances?: WeChatCsSubscription[]
  new_mcp_token: string | null
  rules: WeChatCsRule[]
  logs: WeChatCsLog[]
  customers?: WeChatCsCustomer[]
  blueprints?: Array<{ id: string; code: string; name: string; description: string }>
  devices: Array<{ id: string; device_type?: string; model_name: string; status: string; ws_connected: boolean; esp32_ready: boolean }>
  mcp_tools: Array<{ name: string; description: string }>
}

export interface SuperBotsConsentBlocker {
  code: string
  field: string
  message: string
}

export interface SuperBotsConsentInstance {
  id: string
  account_label: string
  wechat_account_name: string
  wechat_id: string
  wechat_clone_slot: 'primary' | 'clone'
  bound_device_id: string
  bound_device_model: string
  bound_device_online: boolean
  mode: 'official_agent' | 'external_mcp' | 'hybrid'
  external_reply_only: boolean
  status: string
  binding_version: number
  eligible: boolean
  blockers: SuperBotsConsentBlocker[]
  missing_fields: string[]
}

export interface SuperBotsConsentContext {
  found: boolean
  user_code: string
  status: string
  expires_at: string | null
  expires_in: number
  permissions: string[]
  excluded_permissions: string[]
  instances: SuperBotsConsentInstance[]
}

export interface SuperBotsGrantStatus {
  subscription_id: string
  authorized: boolean
  pending_claim?: boolean
  grant?: {
    id: string
    provider: string
    token_prefix: string
    binding_version: number
    bound_device_id: string
    wechat_account_name: string
    wechat_id: string
    wechat_clone_slot: string
    last_used_at: string | null
    created_at: string | null
  } | null
  eligible: boolean
  blockers: SuperBotsConsentBlocker[]
  missing_fields?: string[]
}

export interface OperatorRelayConfig {
  enabled: boolean
  operator_id: string
  operator_display_name: string
  operator_wechat_id: string
  binding_state: 'unbound' | 'bound' | 'revoked' | string
  identity_confidence: 'unverified' | 'simulated' | 'verified_device' | string
  stable_contact_id_verified: boolean
  allow_simulated_identity: boolean
  relay_binding_version: number
  default_handle_ttl_sec: number
  quote_routing_enabled: boolean
}

export interface OperatorRelayPairing {
  id: string
  subscription_id: string
  pairing_code_masked: string
  binding_version: number
  relay_binding_version: number
  expected_operator_display_name: string
  expected_operator_wechat_id: string
  status: 'pending' | 'device_verified' | 'blocked_unverified' | 'confirmed' | 'expired' | 'invalidated' | string
  observed_sender_name: string
  observed_sender_wechat_id: string
  observed_stable_contact_key: string
  observed_device_id: string
  observed_clone_slot: string
  observed_identity_confidence: string
  real_device_verified: boolean
  verification_gap: string
  test_notice_id: string
  test_notice_status: string
  expires_at: string | null
  verified_at: string | null
  confirmed_at: string | null
  created_at: string | null
  updated_at: string | null
}

export interface OperatorRelayConfigResponse {
  subscription_id: string
  binding_version: number
  relay_binding_version?: number
  operator_relay: OperatorRelayConfig
  latest_pairing: OperatorRelayPairing | null
}

export interface OperatorRelayLatestPairingResponse {
  subscription_id: string
  pairing: OperatorRelayPairing | null
}

export interface WeChatManagedDeviceAssignmentStatus {
  subscription_id: string
  enabled: boolean
  eligible: boolean
  blockers: SuperBotsConsentBlocker[]
  missing_fields?: string[]
  sync_notice: string
  assignment?: {
    id: string
    enabled: boolean
    device_id: string
    grant_id: string
    binding_version: number
    wechat_clone_slot: string
    wechat_id: string
    wechat_account_name: string
    confirmed_primary_only: boolean
    disabled_reason: string
    enabled_at: string | null
    disabled_at: string | null
    updated_at: string | null
  } | null
}

export interface Blueprint {
  id: string
  code: string
  name: string
  description: string
  category: string
  version: number
  source_type: string
  app_group_code: string
  target_packages: string[]
  required_capabilities: string[]
  dsl_json: Record<string, any>
  input_schema_json: Record<string, any>
  output_schema_json: Record<string, any>
  visibility: string
  royalty_bps: number
  review_status: string
  run_count: number
  success_count: number
  success_rate: number
  created_at: string
}

export interface Bounty {
  id: string
  blueprint_id: string
  blueprint_code: string
  blueprint_name: string
  blueprint_source_type: string
  publisher_name: string
  title: string
  description: string
  category: string
  visibility: string
  dispatch_mode: string
  input_payload: Record<string, any>
  required_capabilities: string[]
  required_packages: string[]
  quota_total: number
  quota_claimed: number
  quota_completed: number
  remaining_quota: number
  reward_cents: number
  hw_bonus_cents: number
  escrow_total_cents: number
  escrow_remaining_cents: number
  verify_mode: string
  status: string
  created_at: string
}

export interface ExecutionSummary {
  id: string
  bounty_id: string | null
  bounty_title: string
  blueprint_id: string | null
  blueprint_code: string
  assigned_device_id: string | null
  status: string
  step_count: number
  max_steps: number
  reward_cents: number
  output_result: Record<string, any>
  error_code: string
  error_message: string
  submission: Submission | null
  created_at: string
  started_at: string | null
  finished_at: string | null
}

export interface ExecutionStep {
  id: string
  step_no: number
  rpc_method: string
  executor_requested: string
  executor_actual: string
  fallback_reason: string
  status: string
  latency_ms: number
  observation_summary: Record<string, any>
  screenshot_ref: string
  analysis_decision: Record<string, any>
  created_at: string
}

export interface ExecutionDetail extends ExecutionSummary {
  input_payload: Record<string, any>
  attestation_hash: string
  steps: ExecutionStep[]
}

export interface Submission {
  id: string
  task_id: string
  bounty_id: string
  worker_user_id: string
  result_payload: Record<string, any>
  worker_note: string
  evidence_summary_json: Record<string, any>
  auto_verify_score: number
  auto_verify_detail: Record<string, any>
  review_status: string
  review_comment: string
  reward_status: string
  reward_amount_cents: number
  submitted_at: string
}

export interface DeviceItem {
  id: string
  device_type?: 'phone' | 'esp32' | string
  pool_name: string
  trust_tier: string
  model_name: string
  android_api: number
  capabilities: string[]
  status: string
  ws_connected: boolean
  foreground_pkg: string
  phone_battery: number
  esp32_battery: number
  esp32_ready: boolean
  esp32_touch_ready: boolean
  last_heartbeat_at: string | null
}

const TOKEN_KEY = 'touchlink_console_jwt'
const UNIHUB_TOKEN_KEY = 'touchlink_console_unihub_token'

export function getToken(): string {
  return localStorage.getItem(TOKEN_KEY) || ''
}

export function setToken(token: string) {
  if (token) {
    localStorage.setItem(TOKEN_KEY, token)
  } else {
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(UNIHUB_TOKEN_KEY)
  }
}

export function getUniHubToken(): string {
  return localStorage.getItem(UNIHUB_TOKEN_KEY) || ''
}

export function setUniHubToken(token: string) {
  if (token) localStorage.setItem(UNIHUB_TOKEN_KEY, token)
  else localStorage.removeItem(UNIHUB_TOKEN_KEY)
}

export function fmtYuan(cents: number | undefined | null): string {
  const v = Number(cents || 0) / 100
  return `¥${v.toFixed(2)}`
}

export function fmtTokens(tokens: number | undefined | null): string {
  const n = Number(tokens || 0)
  if (n >= 1000000) return `${(n / 1000000).toFixed(2)}M`
  if (n >= 10000) return `${(n / 10000).toFixed(1)} 万`
  return n.toLocaleString()
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const token = getToken()
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...(init.headers as Record<string, string> | undefined),
  }
  if (token) {
    headers['Authorization'] = `Bearer ${token}`
  }
  const resp = await fetch(path, { ...init, headers })
  const text = await resp.text()
  let data: any = {}
  try {
    data = text ? JSON.parse(text) : {}
  } catch {
    data = { detail: text }
  }
  if (!resp.ok) {
    if (resp.status === 401) {
      setToken('')
    }
    const rawMsg = data.detail ?? data.message ?? `HTTP ${resp.status}`
    throw new Error(sanitizeUserMessage(rawMsg) || `HTTP ${resp.status}`)
  }
  return data as T
}

export const api = {
  authConfig: () => request<AuthConfig>('/api/v1/auth/unihub/config'),
  unihubLoginUrl: (intent = 'login', returnTo = '/console') =>
    request<{ login_url: string; state: string }>(
      `/api/v1/auth/unihub/login-url?intent=${encodeURIComponent(intent)}&return_to=${encodeURIComponent(returnTo)}`,
    ),
  unihubNativeMethods: () =>
    request<{
      signIn?: { methods?: Array<{ identifier: string; password: boolean; verificationCode: boolean }> }
      signUp?: { enabled?: boolean; identifiers?: string[]; password?: boolean; verify?: boolean }
      passwordPolicy?: { minLength?: number }
    }>('/api/v1/auth/unihub/native-methods'),
  unihubNativeLogin: (identifier_type: string, identifier: string, password: string) =>
    request<{ access_token: string; unihub_access_token: string; user: UserInfo; wallet: WalletInfo }>(
      '/api/v1/auth/unihub/native-login',
      { method: 'POST', body: JSON.stringify({ identifier_type, identifier, password }) },
    ),
  unihubSendCode: (identifier_type: string, identifier: string, intent: 'login' | 'register' = 'login') =>
    request<{ verificationId: string; resendAfter?: number; requirePassword?: boolean }>('/api/v1/auth/unihub/native-code/send', {
      method: 'POST',
      body: JSON.stringify({ intent, identifier_type, identifier }),
    }),
  unihubResendCode: (verification_id: string) =>
    request<{ verificationId?: string; resendAfter?: number }>('/api/v1/auth/unihub/native-code/resend', {
      method: 'POST',
      body: JSON.stringify({ verification_id }),
    }),
  unihubVerifyCode: (verification_id: string, code: string, password = '') =>
    request<{ access_token: string; unihub_access_token: string; user: UserInfo; wallet: WalletInfo }>(
      '/api/v1/auth/unihub/native-code/verify',
      { method: 'POST', body: JSON.stringify(password ? { verification_id, code, password } : { verification_id, code }) },
    ),
  devLogin: (username = 'demo_admin', role = 'admin') =>
    request<{ access_token: string; user: UserInfo; wallet: WalletInfo }>('/api/v1/auth/dev-login', {
      method: 'POST',
      body: JSON.stringify({ username, role }),
    }),
  me: () => request<{ user: UserInfo; wallet: WalletInfo; devices: DeviceItem[] }>('/api/v1/auth/me'),

  overview: () =>
    request<{
      metrics: Record<string, number>
      recent_executions: Array<{
        id: string
        title: string
        status: string
        assigned_device_id: string | null
        step_count: number
        bounty_id: string | null
        created_at: string
      }>
    }>('/api/v1/dashboard/overview'),

  listBlueprints: () => request<Blueprint[]>('/api/v1/blueprints'),
  uploadBlueprint: (payload: Record<string, any>) =>
    request<Blueprint>('/api/v1/blueprints/upload', { method: 'POST', body: JSON.stringify(payload) }),
  dryRunBlueprint: (id: string, input_payload: Record<string, any>, device_id = '') =>
    request<{ task_id: string; message: string }>(`/api/v1/blueprints/${id}/dry-run`, {
      method: 'POST',
      body: JSON.stringify({ input_payload, device_id }),
    }),

  listBounties: (scope = 'all') => request<Bounty[]>(`/api/v1/bounties?scope=${scope}`),
  createBounty: (payload: Record<string, any>) =>
    request<Bounty>('/api/v1/bounties', { method: 'POST', body: JSON.stringify(payload) }),
  pauseBounty: (id: string) => request<Bounty>(`/api/v1/bounties/${id}/pause`, { method: 'POST' }),
  publishBounty: (id: string) => request<Bounty>(`/api/v1/bounties/${id}/publish`, { method: 'POST' }),
  cancelBounty: (id: string) => request<Bounty>(`/api/v1/bounties/${id}/cancel`, { method: 'POST' }),
  claimBounty: (id: string, start_immediately = true) =>
    request<{ task_id: string; status: string }>(`/api/v1/bounties/${id}/claim`, {
      method: 'POST',
      body: JSON.stringify({ start_immediately }),
    }),

  listExecutions: () => request<ExecutionSummary[]>('/api/v1/executions?limit=80'),
  getExecution: (id: string) => request<ExecutionDetail>(`/api/v1/executions/${id}`),
  cancelExecution: (id: string) => request<{ ok: boolean }>(`/api/v1/executions/${id}/cancel`, { method: 'POST' }),
  resumeExecution: (id: string) => request<{ ok: boolean }>(`/api/v1/executions/${id}/resume`, { method: 'POST' }),

  listSubmissions: () => request<Submission[]>('/api/v1/submissions'),
  reviewSubmission: (id: string, decision: 'approve' | 'reject', comment: string) =>
    request<Submission>(`/api/v1/submissions/${id}/review`, {
      method: 'POST',
      body: JSON.stringify({ decision, comment }),
    }),

  listDevices: () => request<DeviceItem[]>('/api/v1/console/devices'),

  wallet: () =>
    request<{
      wallet: WalletInfo
      claimable_submissions: Array<{ submission_id: string; bounty_id: string; reward_amount_cents: number }>
      ledger: Array<{
        id: string
        entry_type: string
        amount_cents: number
        balance_bucket: string
        ref_id: string
        memo: string
        created_at: string
      }>
    }>('/api/v1/wallet'),
  unihubHandoffUrl: (action: 'recharge' | 'checkout' | 'issue_key') =>
    request<{ handoff_url: string }>('/api/v1/wallet/unihub/handoff-url', {
      method: 'POST',
      body: JSON.stringify({ action }),
    }),
  unihubDeviceTopup: (unihub_access_token: string, provider: 'wechat' | 'alipay', amount_cents: number) =>
    request<any>('/api/v1/wallet/unihub/device-topup', {
      method: 'POST',
      body: JSON.stringify({ unihub_access_token, provider, amount_cents }),
    }),
  unihubSyncWallet: (unihub_access_token: string) =>
    request<{ synced_count: number; synced_total_cents: number; wallet: WalletInfo }>('/api/v1/wallet/unihub/sync', {
      method: 'POST',
      body: JSON.stringify({ unihub_access_token }),
    }),
  claimRewards: () =>
    request<{ claimed_count: number; claimed_total_cents: number; wallet: WalletInfo }>('/api/v1/wallet/claim-rewards', {
      method: 'POST',
      body: JSON.stringify({}),
    }),
  devTopup: (amount_cents: number) =>
    request<{ ok: boolean; wallet: WalletInfo }>('/api/v1/wallet/dev-topup', {
      method: 'POST',
      body: JSON.stringify({ amount_cents }),
    }),

  storeCatalog: () =>
    request<{
      currency: string
      categories: StoreCategory[]
      items: StoreSku[]
      providers: string[]
    }>('/api/v1/store/catalog'),
  listStoreOrders: () => request<{ items: StoreOrder[] }>('/api/v1/store/orders'),
  createStoreOrder: (payload: {
    sku_id: string
    quantity?: number
    provider: 'wechat' | 'alipay'
    custom_amount_cents?: number
    shipping?: { name: string; phone: string; address: string; note?: string }
    unihub_access_token?: string
  }) =>
    request<{
      order: StoreOrder
      payment: {
        mode: string
        provider: string
        code_url: string
        topup_id: string
        expires_at: string
        can_dev_complete: boolean
      }
    }>('/api/v1/store/orders', { method: 'POST', body: JSON.stringify(payload) }),
  pollStoreOrder: (order_id: string, unihub_access_token = '') =>
    request<{ order: StoreOrder; paid: boolean; wallet: WalletInfo }>(`/api/v1/store/orders/${order_id}/poll`, {
      method: 'POST',
      body: JSON.stringify({ unihub_access_token }),
    }),
  devCompleteStoreOrder: (order_id: string) =>
    request<{ order: StoreOrder; paid: boolean; wallet: WalletInfo }>(`/api/v1/store/orders/${order_id}/dev-complete`, {
      method: 'POST',
      body: JSON.stringify({}),
    }),

  // Official Managed Services (WeChat Customer Service)
  listWeChatCsInstances: () => request<{ items: WeChatCsSubscription[] }>('/api/v1/services/wechat-cs/instances'),
  createWeChatCsInstance: (payload: {
    account_label?: string
    wechat_account_name?: string
    wechat_id?: string
    wechat_clone_slot?: 'primary' | 'clone'
    bound_device_id?: string
    mode?: 'official_agent' | 'external_mcp' | 'hybrid'
    external_reply_only?: boolean
  }) =>
    request<{ subscription: WeChatCsSubscription; new_mcp_token: string | null }>('/api/v1/services/wechat-cs/instances', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  getWeChatCs: (subscriptionId = '') =>
    request<WeChatCsWorkspace>(
      `/api/v1/services/wechat-cs${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
    ),
  updateWeChatCsConfig: (payload: Record<string, any>, subscriptionId = '') =>
    request<{ subscription: WeChatCsSubscription }>(
      `/api/v1/services/wechat-cs/config${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
      {
        method: 'PUT',
        body: JSON.stringify({ ...payload, subscription_id: subscriptionId || payload.subscription_id }),
      },
    ),
  rotateWeChatCsMcpToken: (subscriptionId = '') =>
    request<{ subscription_id?: string; mcp_token: string; mcp_token_prefix: string; mcp_endpoint: string }>(
      `/api/v1/services/wechat-cs/mcp-token/rotate${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
      { method: 'POST', body: JSON.stringify({}) },
    ),
  disconnectWeChatCsAgent: (subscriptionId = '') =>
    request<{ ok: boolean; message: string; subscription: WeChatCsSubscription }>(
      `/api/v1/services/wechat-cs/agent/disconnect${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
      { method: 'POST', body: JSON.stringify({}) },
    ),
  createWeChatCsRule: (payload: Record<string, any>, subscriptionId = '') =>
    request<WeChatCsRule>(
      `/api/v1/services/wechat-cs/rules${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
      {
        method: 'POST',
        body: JSON.stringify({ ...payload, subscription_id: subscriptionId || payload.subscription_id }),
      },
    ),
  updateWeChatCsRule: (id: string, payload: Record<string, any>) =>
    request<WeChatCsRule>(`/api/v1/services/wechat-cs/rules/${id}`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  deleteWeChatCsRule: (id: string) =>
    request<{ ok: boolean }>(`/api/v1/services/wechat-cs/rules/${id}`, { method: 'DELETE' }),
  exportWeChatCsRules: (subscriptionId = '') =>
    request<{ version: number; exported_at: string; rules: Array<Record<string, any>> }>(
      `/api/v1/services/wechat-cs/rules/export${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
    ),
  importWeChatCsRules: (rules: Array<Record<string, any>>, replace_existing = false, subscriptionId = '') =>
    request<{ ok: boolean; imported_count: number; rules: WeChatCsRule[] }>(
      `/api/v1/services/wechat-cs/rules/import${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
      {
        method: 'POST',
        body: JSON.stringify({ rules, replace_existing, subscription_id: subscriptionId || undefined }),
      },
    ),
  listWeChatCsCustomers: (only_takeover = false, q = '', subscriptionId = '') => {
    const sp = new URLSearchParams()
    if (only_takeover) sp.set('only_takeover', 'true')
    if (q.trim()) sp.set('q', q.trim())
    if (subscriptionId) sp.set('subscription_id', subscriptionId)
    const qs = sp.toString()
    return request<{ items: WeChatCsCustomer[] }>(`/api/v1/services/wechat-cs/customers${qs ? `?${qs}` : ''}`)
  },
  upsertWeChatCsCustomer: (payload: {
    subscription_id?: string
    customer_name: string
    is_group?: boolean
    human_takeover?: boolean
    takeover_reason?: string
    tags?: string[]
  }) =>
    request<WeChatCsCustomer>('/api/v1/services/wechat-cs/customers', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  updateWeChatCsCustomer: (
    id: string,
    payload: { human_takeover?: boolean; takeover_reason?: string; tags?: string[] },
  ) =>
    request<WeChatCsCustomer>(`/api/v1/services/wechat-cs/customers/${id}`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  listWeChatCsLogs: (params: {
    subscription_id?: string
    page?: number
    page_size?: number
    status?: string
    actor?: string
    customer_name?: string
    q?: string
  }) => {
    const sp = new URLSearchParams()
    if (params.subscription_id) sp.set('subscription_id', params.subscription_id)
    if (params.page) sp.set('page', String(params.page))
    if (params.page_size) sp.set('page_size', String(params.page_size))
    if (params.status) sp.set('status', params.status)
    if (params.actor) sp.set('actor', params.actor)
    if (params.customer_name) sp.set('customer_name', params.customer_name)
    if (params.q) sp.set('q', params.q)
    const qs = sp.toString()
    return request<{ items: WeChatCsLog[]; total: number; page: number; page_size: number }>(
      `/api/v1/services/wechat-cs/logs${qs ? `?${qs}` : ''}`,
    )
  },
  downloadWeChatCsLogsCsv: async (params: { subscription_id?: string; status?: string; actor?: string; q?: string }) => {
    const sp = new URLSearchParams()
    if (params.subscription_id) sp.set('subscription_id', params.subscription_id)
    if (params.status) sp.set('status', params.status)
    if (params.actor) sp.set('actor', params.actor)
    if (params.q) sp.set('q', params.q)
    const qs = sp.toString()
    const headers: Record<string, string> = {}
    const token = getToken()
    if (token) headers.Authorization = `Bearer ${token}`
    const resp = await fetch(`/api/v1/services/wechat-cs/logs/export${qs ? `?${qs}` : ''}`, { headers })
    if (!resp.ok) throw new Error(`导出失败 (${resp.status})`)
    return resp.blob()
  },
  simulateWeChatCs: (
    customer_name: string,
    message: string,
    opts?: { subscription_id?: string; is_group?: boolean; msg_type?: string },
  ) =>
    request<{
      reply_text: string
      matched_rule_name: string
      action_type: string
      escalate: boolean
      source: string
      reason: string
    }>('/api/v1/services/wechat-cs/simulate', {
      method: 'POST',
      body: JSON.stringify({
        subscription_id: opts?.subscription_id || undefined,
        customer_name,
        message,
        is_group: Boolean(opts?.is_group),
        msg_type: opts?.msg_type || 'text',
      }),
    }),
  runWeChatCsNow: (dry_run = false, max_replies = 3, subscriptionId = '') =>
    request<{ task_id: string; device_id: string; message: string }>('/api/v1/services/wechat-cs/run-now', {
      method: 'POST',
      body: JSON.stringify({ dry_run, max_replies, subscription_id: subscriptionId || undefined }),
    }),
  getSuperBotsConsent: (userCode: string) =>
    request<SuperBotsConsentContext>(
      `/api/v1/services/wechat-cs/superbots/consent?user_code=${encodeURIComponent(userCode)}`,
    ),
  approveSuperBotsConsent: (userCode: string, subscriptionId: string) =>
    request<{
      ok: boolean
      status: string
      user_code: string
      subscription_id: string
      account_label?: string
      wechat_account_name: string
    }>(
      '/api/v1/services/wechat-cs/superbots/consent/approve',
      {
        method: 'POST',
        body: JSON.stringify({ user_code: userCode, subscription_id: subscriptionId }),
      },
    ),
  denySuperBotsConsent: (userCode: string) =>
    request<{ ok: boolean; status: string; user_code: string }>(
      '/api/v1/services/wechat-cs/superbots/consent/deny',
      {
        method: 'POST',
        body: JSON.stringify({ user_code: userCode }),
      },
    ),
  getSuperBotsStatus: (subscriptionId = '') =>
    request<SuperBotsGrantStatus>(
      `/api/v1/services/wechat-cs/superbots/status${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
    ),
  revokeSuperBotsGrant: (subscriptionId: string) =>
    request<{ ok: boolean; subscription_id: string; revoked_count: number }>(
      '/api/v1/services/wechat-cs/superbots/revoke',
      {
        method: 'POST',
        body: JSON.stringify({ subscription_id: subscriptionId }),
      },
    ),
  getOperatorRelayConfig: (subscriptionId: string) =>
    request<OperatorRelayConfigResponse>(
      `/api/v1/services/wechat-cs/operator-relay/config?subscription_id=${encodeURIComponent(subscriptionId)}`,
    ),
  updateOperatorRelayConfig: (payload: { subscription_id: string; enabled?: boolean }) =>
    request<{
      ok: boolean
      subscription_id: string
      binding_version: number
      relay_binding_version?: number
      operator_relay: OperatorRelayConfig
    }>('/api/v1/services/wechat-cs/operator-relay/config', {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  getLatestOperatorPairing: (subscriptionId: string) =>
    request<OperatorRelayLatestPairingResponse>(
      `/api/v1/services/wechat-cs/operator-relay/pairings/latest?subscription_id=${encodeURIComponent(subscriptionId)}`,
    ),
  confirmOperatorPairing: (
    pairingId: string,
    payload: { subscription_id: string; admin_confirmed_receipt: boolean },
  ) =>
    request<{
      ok: boolean
      subscription_id: string
      binding_version: number
      relay_binding_version?: number
      pairing: OperatorRelayPairing
      operator_relay: OperatorRelayConfig
    }>(`/api/v1/services/wechat-cs/operator-relay/pairings/${encodeURIComponent(pairingId)}/confirm`, {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  getManagedDeviceAssignmentStatus: (subscriptionId = '') =>
    request<WeChatManagedDeviceAssignmentStatus>(
      `/api/v1/services/wechat-cs/managed-device/status${subscriptionId ? `?subscription_id=${encodeURIComponent(subscriptionId)}` : ''}`,
    ),
  enableManagedDeviceAssignment: (subscriptionId: string, confirmPrimaryOnly: boolean) =>
    request<WeChatManagedDeviceAssignmentStatus>(
      '/api/v1/services/wechat-cs/managed-device/enable',
      {
        method: 'POST',
        body: JSON.stringify({ subscription_id: subscriptionId, confirm_primary_only: confirmPrimaryOnly }),
      },
    ),
  disableManagedDeviceAssignment: (subscriptionId: string) =>
    request<WeChatManagedDeviceAssignmentStatus>(
      '/api/v1/services/wechat-cs/managed-device/disable',
      {
        method: 'POST',
        body: JSON.stringify({ subscription_id: subscriptionId }),
      },
    ),
}
