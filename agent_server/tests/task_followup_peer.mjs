// Run against the actual SB factory and B09/B24/B04 using only a fresh local DB.
import {createHmac,randomUUID} from 'node:crypto';
import {createInterface} from 'node:readline';
import {pathToFileURL} from 'node:url';
import assert from 'node:assert/strict';

const input=createInterface({input:process.stdin})[Symbol.asyncIterator]();
const {url,route,token,secret,cmd}=JSON.parse((await input.next()).value);
for(const path of [url,route])assert.equal(new URL(path).hostname,'127.0.0.1');
const root=pathToFileURL(process.env.SUPERBOTS_SOURCE+'/src/server/');
const load=(file)=>import(new URL(file+'.ts',root));
const {AppDatabase}=await load('db/database');
const {createTaskServices,taskServiceSchemas}=await load('workbench/task-services');
const {dispatchSchema,digest}=await load('workbench/dispatch');
const {bindingSchema}=await load('workbench/binding-schema');
const {taskDispatch}=await load('workbench/tasks');
const {replaceTaskChannel}=await load('workbench/task-platform');
const {phones,sourceDigest}=await load('workbench/login-channel');
const {channelScope,current,directory}=await load('workbench/binding-store');
const db=new AppDatabase(url);
const {tenantId,accountId,deviceId,subscriptionId,customerRef,bindingVersion,manual}=cmd;
const {instanceRef,epoch,authRev,executionEpoch,action}=cmd.delivery;
const device={type:'device',tenantId,accountId,deviceId,instanceRef,epoch,authRev,executionEpoch};
const actor={tenantId,userId:'owner',role:'owner'};
const iso=n=>new Date(Date.now()+n).toISOString();
try{
 await db.migrate();
 const hasTasks=(await db.queryOne("SELECT to_regclass('task_drafts') AS ok"))?.ok;
 if(!hasTasks){
  for(const schema of [dispatchSchema,bindingSchema,...taskServiceSchemas])await db.query(schema);
 }
 await db.transaction(async()=>{
  await db.query(`INSERT INTO tenants(tenant_id,name,created_at) VALUES ('team','fixture',now());
   INSERT INTO tenant_members(tenant_id,user_id,display_name,role,updated_at,auth_status)
       VALUES('team','owner','Sample','owner',now(),'authorized');
   INSERT INTO runners(runner_id,tenant_id,name,kind,status,runtime_mode,runtime_version,last_seen_at,created_at,updated_at)
       VALUES('runner','team','local','local','online','mock','1',now(),now(),now());
   INSERT INTO business_agents(tenant_id,agent_id,rev,source) VALUES('team','agent',1,'local');
   INSERT INTO agent_revisions(tenant_id,agent_id,rev,author_id,config) VALUES('team','agent',1,'owner','{}')`);
  await db.query(`INSERT INTO service_accounts(account_id,tenant_id,name,wechat_nickname,wechat_id,phone_label,channel_type,
     subscription_id,agent_id,runner_id,customer_channel_verified,binding_version,created_at,updated_at)
     VALUES('legacy','team','demo','sample','original','phone','device_wechat',$1,'agent','runner',true,$2,now(),now())`,
     [subscriptionId,bindingVersion]);
  await db.query(`INSERT INTO channel_binding_guards(account_id,tenant_id,subscription_id,token_kind,bound_device_id,wechat_id,created_at,updated_at)
    VALUES('legacy','team',$1,'tl_sb',$2,'original',now(),now())`,[subscriptionId,deviceId]);
  await db.query(`INSERT INTO account_secrets(account_id,tenant_id,channel_base_url,channel_token,updated_at)
    VALUES('legacy','team','http://127.0.0.1:1',$1,now())`,['tl_sb_'+randomUUID()]);
  await db.query(`INSERT INTO conversations(conversation_id,tenant_id,account_id,customer_ref,customer_name,customer_identity_verified,
    is_group,last_message_at,created_at,updated_at) VALUES('thread','team','legacy',$1,'Sample',true,false,now(),now(),now())`,[customerRef]);
  await db.query(`INSERT INTO login_checks(tenant_id,check_id,actor_id,agent_id,agent_rev,legacy_id,source_digest,candidate_id,
     inventory_rev,device_ref,instance_ref,masked_identity,expected_grant_rev,remote_id,epoch,auth_rev,state,subject_ref,proof_ref,app_account_id)
     VALUES('team','check','owner','agent',1,'legacy','fixture','candidate',1,$1,$2,'x',0,'remote',$3,$4,'consumed','stable','verified',$5)`,
     [deviceId,instanceRef,epoch,authRev,accountId]);
  const source=sourceDigest((await phones(db,'team','legacy'))[0]);
  const scope=await channelScope(db,'team','legacy');
  await db.query(`INSERT INTO binding_accounts(tenant_id,account_id,legacy_id,agent_id,agent_rev,check_id,device_ref,
     instance_ref,epoch,auth_rev,source_digest,identity_digest,grant_rev,roster_rev,mode,execution_epoch)
    VALUES('team',$1,'legacy','agent',1,'check',$2,$3,$4,$5,$6,$7,1,1,'active',$8)`,
     [accountId,deviceId,instanceRef,epoch,authRev,source,scope.identity,executionEpoch]);
  await db.query(`INSERT INTO binding_activations(activation_id,tenant_id,account_id,actor_id,grant_rev,roster_rev,
    manager_id,manager_rev,selection,state,proof_ref,stream_id,start_seq)
    VALUES('activation','team',$1,'owner',1,1,'manager',1,'{}','active','active','stream',0)`,[accountId]);
 });
 const [ref]=(await directory(db,await current(db,tenantId,accountId))).keys();
 assert.equal(ref,cmd.delivery.targetRef);
 await db.query(`INSERT INTO binding_targets(tenant_id,account_id,target_ref,conversation_id,grant_rev,assignment_rev,activation_id)
 VALUES('team',$1,$2,'thread',1,1,'activation')`,[accountId,ref]);
 const thread={conversationId:'thread',assignmentRev:1,ownerRev:1,takeoverVersion:0,backfillRev:0,lastInboundSeq:0};
 await replaceTaskChannel(db,{tenantId,accountId,deviceId,instanceRef,epoch,authRev,executionEpoch,bindingVersion,
 app:'wechat',agentId:'agent',agentRev:1,grantRev:1,rosterRev:1,legacyAccountId:'legacy',active:true,
 validUntil:iso(600000),capabilities:{[action]:{rev:1,available:true}},targets:[{...thread,ref,kind:'private',action,
 rev:1,subjectRef:cmd.subjectRef,displayName:'Sample',from:iso(-60000),until:iso(600000),available:true,
 facts:{...thread,subjectRef:cmd.subjectRef,accountId,instance:'primary',channel:'wechat.private',verifiedFriend:true,
 assigned:true,allowed:true,optedOut:false,owner:'ai',handoff:false,canSend:true,canReadOriginal:true}}]},0);
 let receipt;
 const svc=createTaskServices(db,{enabled:true,allowActions:[action],readReceipt:async()=>receipt,
 readContact:async()=>({conversationId:'thread',accountId,targetRef:ref,action,decision:'allow',epoch,grantRev:1,validUntil:iso(600000)})});
 const post=async(path,body)=>(await svc.handle(actor,'POST','/api/v1/'+path,new URLSearchParams(),randomUUID(),body)).body;
 const permission=await post('conversations/thread/contact-permissions',{decision:'allow',expectedRev:0,proofRef:'allowed',validUntil:iso(450000)});
 manual.consentRef=permission.recordId;
 // The synthetic issuer registers the SB consent handle independently of HTTP.
 console.log(permission.recordId);
 assert.equal((await input.next()).value,'ready');
 const preview=await post('action-previews',{source:manual,dueAt:'now',timeZone:'UTC'});
 assert.deepEqual(preview.blockers,[]);
 const {approvalId}=await post('action-previews/'+preview.previewId+'/approvals',{snapshotDigest:preview.snapshotDigest});
 await post('action-tasks',{approvalId});
 const [{operationId}]=await svc.reserveDue(tenantId);
 assert.ok(operationId);
 const service=taskDispatch(svc.tasks);
 const {challengeRef,requestId}=await service.submit(await service.leaseNext(tenantId,'worker'));
 const claim=await service.claimDelivery(device,operationId,'claim',{challengeRef,instanceRef,executionEpoch});
 const {send_id:sendId}=await db.queryOne('SELECT send_id FROM outbound_sends WHERE dispatch_operation_id=$1',[operationId]);
 const body=JSON.stringify({tenantId,accountId,deviceId,approvalId,approvalDigest:preview.snapshotDigest,
 challengeRef,requestId,part:claim.part,delivery:claim.delivery,manual,targetRev:preview.targetRev,subjectRef:cmd.subjectRef,sendId});
 async function request(method,path,data){
  const stamp=String(Math.floor(Date.now()/1000));
  const signature=createHmac('sha256',secret).update([method+' '+new URL(path).pathname,stamp,digest(token),digest(data||'')].join('\n')).digest('hex');
  const r=await fetch(path,{method,body:data,redirect:'error',headers:{Authorization:'Bearer '+token,
   'Content-Type':'application/json','X-SB-Timestamp':stamp,'X-SB-Signature':signature}});
  assert.equal(r.status,200);
  return r.json();
 }
 receipt=await request('POST',route,body);
 assert.equal(receipt.proof.kind,'observed');
 assert.deepEqual(await request('POST',route,body),receipt);
 assert.deepEqual(await request('GET',route+'/'+operationId),receipt);
 await svc.registerReceipt(device,operationId,receipt.proof.proofRef);
 const op=await service.getOperation(actor,operationId);
 await post('operations/'+operationId+'/reconciliation',{proofRef:receipt.proof.proofRef,expectedRev:op.rev,reason:'fixture'});
 assert.equal((await db.queryOne('SELECT status FROM action_tasks')).status,'verified');
 assert.equal((await db.queryOne('SELECT status FROM outbound_sends')).status,'ui_displayed');
 console.log('verified');
}finally{await db.close()}
