// Isolated TypeScript B12 workbench against the loopback Python service. Synthetic identities only.
import assert from 'node:assert/strict';
import { createHmac, randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const source = pathToFileURL(process.env.SUPERBOTS_SOURCE + '/');
const load = (file) => import(new URL(file, source));
const { AppDatabase } = await load('src/server/db/database.ts');
const { IsolatedPostgresCluster } = await load('tests/pg-test-helper.ts');
const {
  bindHandoffManager,
  getHandoffGuard,
  handleHandoff,
  handoffSchema,
  readHandoffStep,
  recordHandoffEvidence
} = await load('src/server/workbench/handoff.ts');
const { digest } = await load('src/server/workbench/command.ts');
const { canonicalDigest } = await load('src/server/workbench/dispatch.ts');
const { phones, sourceDigest } = await load('src/server/workbench/login-channel.ts');
const { url, token, secret, stream, cmd } = JSON.parse(readFileSync(0, 'utf8'));
assert.ok(/^http:\/\/127\.0\.0\.1:\d+$/.test(url));
const pg = new IsolatedPostgresCluster();
const actor = { tenantId: 'team', userId: 'admin', role: 'admin' };
const scope = { tenantId: 'team', accountId: cmd.accountId, conversationId: 'thread' };
const binding = cmd.guard.bindingVersion;
const api = url + '/api/v1/services/wechat-cs/superbots';
const headers = { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' };

async function init(db) {
  await db.migrate();
  await db.query(handoffSchema);
  await db.query(`
    INSERT INTO tenants(tenant_id,name,created_at) VALUES('team','demo',now());
    INSERT INTO tenant_members(tenant_id,user_id,display_name,role,updated_at)
      VALUES('team','admin','same','admin',now()),('team','manager','same','admin',now());
    INSERT INTO runners(runner_id,tenant_id,name,kind,status,runtime_mode,runtime_version,last_seen_at,created_at,updated_at)
      VALUES('runner','team','local','local','online','mock','1',now(),now(),now());
    INSERT INTO business_agents(tenant_id,agent_id,rev,source) VALUES('team','agent',1,'local');
    INSERT INTO agent_revisions(tenant_id,agent_id,rev,author_id,config) VALUES('team','agent',1,'admin','{}');
  `);
  await db.query(
    `INSERT INTO service_accounts(account_id,tenant_id,name,wechat_nickname,wechat_id,phone_label,
    channel_type,subscription_id,agent_id,runner_id,binding_version,customer_channel_verified,mode,created_at,updated_at)
    VALUES('legacy','team','example','same','wx','phone','device_wechat',$1,'agent','runner',$2,true,'auto_reply',now(),now())`,
    [cmd.subscriptionId, binding]
  );
  await db.query(
    `INSERT INTO channel_binding_guards(account_id,tenant_id,subscription_id,token_kind,bound_device_id,wechat_id,
    binding_version,created_at,updated_at) VALUES('legacy','team',$1,'tl_sb',$2,'wx',$3,now(),now())`,
    [cmd.subscriptionId, cmd.deviceId, binding]
  );
  await db.query(
    `INSERT INTO account_secrets(account_id,tenant_id,channel_base_url,channel_token,updated_at)
    VALUES('legacy','team',$1,$2,now())`,
    [url, token]
  );
  await db.query(`INSERT INTO operator_bindings(binding_id,tenant_id,account_id,operator_ref,operator_display_name,operator_wechat_id,
    binding_state,identity_confidence,device_verified,receipt_confirmed,relay_binding_version,updated_at)
    VALUES('operator','team','legacy','manager','same','wxid_operator','bound','verified_device',true,true,2,now())`);
  await db.query(
    `INSERT INTO conversations(conversation_id,tenant_id,account_id,customer_ref,customer_name,
    last_inbound_seq,channel_inbound_seq,last_message_at,created_at,updated_at)
    VALUES('thread','team','legacy',$1,'same',1,$2,now(),now(),now())`,
    [cmd.customerRef, cmd.channelSeq]
  );
  const [phone] = await phones(db, 'team', 'legacy');
  await db.query(
    `INSERT INTO login_checks(tenant_id,check_id,actor_id,agent_id,agent_rev,legacy_id,source_digest,candidate_id,
    inventory_rev,device_ref,instance_ref,masked_identity,expected_grant_rev,state,subject_ref,proof_ref,app_account_id,remote_id)
    VALUES('team','login','admin','agent',1,'legacy',$1,'test',1,'phone','instance','x***y',0,'consumed','sample','proof',$2,'remote')`,
    [sourceDigest(phone), cmd.accountId]
  );
  await db.query(
    `INSERT INTO binding_accounts(tenant_id,account_id,legacy_id,agent_id,agent_rev,check_id,device_ref,instance_ref,epoch,
    auth_rev,source_digest,identity_digest,grant_rev,roster_rev,mode)
    VALUES('team',$1,'legacy','agent',1,'login','phone','instance',$2,$3,$4,$5,1,1,'active')`,
    [
      cmd.accountId,
      cmd.guard.epoch,
      binding,
      sourceDigest(phone),
      digest(JSON.stringify([cmd.deviceId, 'wx']))
    ]
  );
  await db.query(
    `INSERT INTO binding_activations(activation_id,tenant_id,account_id,actor_id,grant_rev,roster_rev,manager_id,manager_rev,
    selection,state,proof_ref,stream_id,start_seq) VALUES ('batch','team',$1,'admin',1,1,'operator',2,'[]','active','listener',$2,1)`,
    [cmd.accountId, stream]
  );
  await db.query(
    `INSERT INTO binding_targets(tenant_id,account_id,target_ref,conversation_id,grant_rev,assignment_rev,activation_id)
    VALUES('team',$1,$2,'thread',1,1,'batch')`,
    [
      cmd.accountId,
      'target_' +
        digest(JSON.stringify(['team', cmd.accountId, 'legacy', String(cmd.guard.epoch), cmd.customerRef]))
    ]
  );
  await bindHandoffManager(db, actor, {
    legacyAccountId: 'legacy',
    memberId: 'manager',
    bindingId: 'operator',
    operatorRef: 'manager',
    relayBindingVersion: 2,
    proofRef: 'link',
    backup: false
  });
}

async function command(db, command, handoffId) {
  return handleHandoff(
    db,
    { ...actor, userId: handoffId ? 'manager' : 'admin' },
    'POST',
    '/api/v1/conversations/thread/handoff-events',
    new URLSearchParams(),
    randomUUID(),
    {
      command,
      reason: 'synthetic',
      issueIds: [],
      guard: await getHandoffGuard(db, actor, 'thread'),
      ...(handoffId ? { handoffId } : { managerId: 'operator' })
    }
  );
}

async function execute(db, id, expected) {
  const step = await readHandoffStep(db, scope, id);
  assert.equal(step.lookupOnly, false);
  const request = { ...step, operatorRef: 'manager', relayBindingVersion: 2, channelSeq: cmd.channelSeq };
  const body = JSON.stringify(request);
  const stamp = String(Math.floor(Date.now() / 1000));
  const sig = createHmac('sha256', secret)
    .update(['POST /handoff/steps', stamp, digest(token), digest(body)].join('\n'))
    .digest('hex');
  const path = api + '/handoff/steps';
  const post = await fetch(path, {
    method: 'POST',
    redirect: 'error',
    headers: { ...headers, 'X-SB-Timestamp': stamp, 'X-SB-Signature': sig },
    body
  });
  assert.equal(post.status, 200);
  // Discard the original response. Recovery can only query that step.
  await post.body.cancel();
  const original = await fetch(path + '/' + step.stepId, { headers, redirect: 'error' });
  const evidence = await original.json();
  assert.equal(evidence.contextDigest, canonicalDigest(request));
  assert.equal(evidence.stepId, step.stepId);
  const state = await recordHandoffEvidence(db, {
    ...step,
    controller: evidence.controller,
    proofRef: evidence.proofRef
  });
  assert.equal(state, expected);
}

let db;
try {
  db = new AppDatabase(await pg.createIsolatedDatabase('handoff'));
  await init(db);
  const { recordId: id } = await command(db, 'transfer');
  await command(db, 'accept', id);
  await execute(db, id, 'human');
  const streamPost = async (path, params) =>
    fetch(api + '/event-streams/' + path, {
      headers,
      method: 'POST',
      redirect: 'error',
      body: JSON.stringify({ streamId: stream, ...params })
    });
  const page = await (await streamPost('pull', {})).json();
  assert.equal((await streamPost('ack', { ackSeq: page.nextSeq })).status, 200);
  await command(db, 'release', id);
  await execute(db, id, 'returned');
  assert.deepEqual(await db.query('SELECT owner_state,takeover_version FROM conversations'), [
    { owner_state: 'ai', takeover_version: 2 }
  ]);
} finally {
  await db?.close();
  await pg.stop();
}
