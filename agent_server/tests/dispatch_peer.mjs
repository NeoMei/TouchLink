// Optional integration peer. Import the actual SuperBots worker from a read-only checkout.
import { readFileSync } from 'node:fs';
import { createHmac } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';

const root = pathToFileURL(process.env.SUPERBOTS_SOURCE + '/src/server/');
const { AppDatabase } = await import(new URL('db/database.ts', root));
const { DispatchService, dispatchSchema, digest } = await import(new URL('workbench/dispatch.ts', root));
const { url, route, token, secret, cmd } = JSON.parse(readFileSync(0, 'utf8'));
assert.equal(new URL(url).hostname, '127.0.0.1');
assert.equal(new URL(route).hostname, '127.0.0.1');
const db = new AppDatabase(url);
const { tenantId, accountId, deviceId, subscriptionId, customerRef, bindingVersion, text } = cmd;
const { instanceRef, epoch, executionEpoch, authRev, action, targetRef, expiresAt } = cmd.delivery;
const order = { tenantId, accountId, taskId: 'fixture', legacyAccountId: 'v14' };
const device = { type: 'device', tenantId, accountId, deviceId, instanceRef, epoch, authRev, executionEpoch };
const part = { requestId: 'request', sendId: 'send', snapshotRef: 'snapshot', snapshotDigest: digest(text) };
const plan = {
  approvalId: 'approval', conversationId: 'thread', deviceId, instanceRef, epoch, authRev, executionEpoch, action,
  targetRef, expiresAt, dueAt: new Date(Date.now() - 5000).toISOString(), bindingVersion, grantRev: 1, rosterRev: 1,
  assignmentRev: 1, agentRev: 1, ownerRev: 1, takeoverVersion: 0, lastInboundSeq: 1, backfillRev: 0, contentRev: 1,
  auto: false, approvalDigest: digest('fixture'), parts: [part],
  wechat: { agentId: 'agent', customerRef, subscriptionId, ruleRev: 1, channelSeq: 1, maxUtf16: 239 }
};
try {
  await db.migrate();
  await db.query(dispatchSchema);
  await db.query(`
    INSERT INTO tenants(tenant_id,name,created_at) VALUES ('team','fixture',now());
    INSERT INTO runners(runner_id,tenant_id,name,kind,status,runtime_mode,runtime_version,last_seen_at,created_at,updated_at)
      VALUES('runner','team','local','local','online','mock','1',now(),now(),now());
  `);
  await db.query(`INSERT INTO service_accounts(account_id,tenant_id,name,wechat_nickname,wechat_id,phone_label,channel_type,
    subscription_id,agent_id,runner_id,created_at,updated_at,customer_channel_verified,binding_version)
    VALUES('v14','team','fixture','nick','id','local','device_wechat',$1,'agent','runner',now(),now(),true,$2)`,
    [subscriptionId, bindingVersion]);
  await db.query(`INSERT INTO conversations(conversation_id,tenant_id,account_id,customer_ref,customer_name,
      last_inbound_seq,last_message_at,created_at,updated_at)
    VALUES('thread','team','v14',$1,'fixture',1,now(),now(),now())`, [customerRef]);
  await db.query(`INSERT INTO outbound_sends(send_id,tenant_id,account_id,conversation_id,client_request_id,actor_kind,
    body,expected_binding_version,expected_takeover_version,expected_last_inbound_seq,expected_backfill_rev,
    status,delivery_confidence,created_at,updated_at)
    VALUES('send','team','v14','thread','request','admin_approve',$1,$2,0,1,0,'queued','pending',now(),now())`,
    [text, bindingVersion]);
  const service = new DispatchService(db, { enabled: true, lockPlan: async () => plan });
  const { operationId } = await service.reserve(order);
  const lease = await service.leaseNext(tenantId, 'worker');
  const { challengeRef, requestId } = await service.submit(lease);
  const challenge = { instanceRef, executionEpoch, challengeRef };
  const claim = await service.claimDelivery(device, operationId, 'claim', challenge);
  assert.equal(claim.replay, false);
  const replay = await service.claimDelivery(device, operationId, 'claim', challenge);
  assert.equal(replay.replay, true);
  assert.equal(replay.delivery, undefined);

  const body = JSON.stringify({ tenantId, accountId, deviceId, subscriptionId, bindingVersion,
    customerRef, takeoverVersion: plan.takeoverVersion, lastInboundSeq: plan.wechat.channelSeq,
    requestId, challengeRef, sendId: part.sendId, part: claim.part, partCount: plan.parts.length,
    delivery: claim.delivery, text });
  const stamp = String(Math.floor(Date.now() / 1000));
  const signature = createHmac('sha256', secret)
    .update(['POST /deliveries', stamp, digest(token), digest(body)].join('\n')).digest('hex');
  const headers = { Authorization: 'Bearer ' + token };
  const res = await fetch(route, { method: 'POST', body, redirect: 'error', headers: {
    ...headers, 'Content-Type': 'application/json', 'X-SB-Timestamp': stamp, 'X-SB-Signature': signature
  }});
  assert.equal(res.status, 200);
  const { proof } = await res.json();
  assert.equal(proof.kind, 'observed');
  const again = await fetch(route + '/' + operationId + '/0', { headers, redirect: 'error' });
  assert.deepEqual((await again.json()).proof, proof);
  await service.registerProof(device, operationId, proof);
  const { requestId: request, sendId, nativeRef, basis, observedAt, ...evidence } = proof;
  await service.reportDelivery(device, operationId, 'report', evidence);
  assert.equal((await db.queryOne('SELECT phase FROM dispatch_operations')).phase, 'verified');
  assert.equal((await db.queryOne('SELECT status FROM outbound_sends')).status, 'ui_displayed');
  console.log('verified');
} finally {
  await db.close();
}
