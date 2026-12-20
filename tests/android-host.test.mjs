// Exercise the concatenated embedded host exactly as the Android loader builds it.
import {test} from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import {readFileSync} from 'node:fs';
import {randomUUID} from 'node:crypto';

const asset = name => readFileSync(new URL('../kernel/runtime/skydive/' + name, import.meta.url),'utf8');
const timing = JSON.parse(asset('timing.json'));
const script = ['commands','android','session','peer'].map(name => asset(name+'.mjs')
  .split('\n').filter(line=>!line.startsWith('import ')).map(line=>line.replace(/^export /,'')).join('\n')).join('\n');

async function boot() {
  const alarms = new Map(), ended = [], sent = [], actions = [], trace = [], reasons = [];
  const host = vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength, activate:()=>{},
    alarm:(id,ms)=>alarms.set(id,ms),cancelAlarm:id=>alarms.delete(id),
    sendMessage:event=>sent.push(JSON.parse(event)),endCall:(failed,denied,reason)=>{ended.push(failed); reasons.push(reason);},
    gestureTrace:line=>trace.push(line), dispatch:(_,method)=>actions.push(method)});
  vm.runInContext(script,host);
  const post = (type,value,id) => host.receiveNative({type,value,id});
  const event = data=>post('event',JSON.stringify(data));
  await post('start',{id:'test',task:'',ink:true});
  await event({type:'session.created',session:{id:'test'}});
  assert.equal(alarms.size,0);
  return {alarms,ended,sent,actions,trace,post,event,reasons,pump:data=>vm.runInContext('receiveNative('+JSON.stringify(data)+').catch(finish)',host)};
}

test('native voice host reconnects on the same peer, discards stale input and never submits a prompt',async()=>{
  const {post,event,alarms,ended,actions,sent}=await boot();
  const stamp=Date.now();
  await post('frame',{width:540,height:1212,input_window:1,frame_id:stamp,input_video_capture_ntp_ms:stamp});
  await post('link','disconnected');
  await post('link','disconnected');
  assert.deepEqual([...alarms.values()],[15000]);
  const click=n=>event({type:'computer.commands',batch_seq:n,updates:[{op:'ready',command_id:'c'+n,
    command:{type:'computer.click',button:'left'},input_video_capture_ntp_ms:stamp}]});
  await click(0);
  await post('link','connected');
  await click(1);
  assert.equal(alarms.size,0);
  assert.deepEqual(actions,[]);
  assert.deepEqual(ended,[]);
  assert.equal(sent.length,2);
  assert.ok(sent.every(e=>e.type==='computer.command.results' && e.results[0].status!=='succeeded'));
});

test('native recovery deadline closes once and never starts a new call',async()=>{
  const {post,alarms,ended,sent,trace,reasons}=await boot();
  await post('link','disconnected');
  await post('alarm',null,[...alarms.keys()][0]);
  await post('link','connected');
  assert.deepEqual(ended,[true]);
  assert.deepEqual(sent,[]);
  assert.ok(trace.includes('recovery timeout'));
  assert.deepEqual(reasons,['RECOVERY_TIMEOUT']);
});

test('voice stop leaves the call open, only a ready hangup records explicit hangup', async()=>{
  const {event,reasons,sent}=await boot();
  const command=(n,id,type)=>event({type:'computer.commands',batch_seq:n,
    updates:[{op:'ready',command_id:id,command:{type}}]});
  await command(0,'turn','computer.stop');
  assert.deepEqual(reasons,[]);
  await command(1,'final','computer.hangup');
  assert.deepEqual(reasons,['HANGUP']);
  assert.equal(sent.at(-1).type,'session.close');
  await event({type:'closed',reason:'server_closed'});
  assert.deepEqual(reasons,['HANGUP']);
});

test('server closure without a completed hangup records only server_closed',async()=>{
  const {event,reasons}=await boot();
  await event({type:'computer.commands',batch_seq:0,updates:[
    {op:'begin',command_id:'maybe',command_type:'computer.hangup'},
    {op:'cancelled',command_id:'maybe'}
  ]});
  await event({type:'closed',reason:'server_closed'});
  assert.deepEqual(reasons,['SERVER_CLOSED']);
});

test('service data never becomes a report label or a forged hangup',async()=>{
  for(const [message,label] of [
    [{type:'error',error:{message:'HANGUP private details'}},'SERVICE_ERROR'],
    [{type:'closed',reason:'HANGUP'},'UNEXPECTED_CLOSE'],
    [{type:'private_details'},'UNSUPPORTED_EVENT']]) {
    const {pump,reasons}=await boot();
    await pump({type:'event',value:JSON.stringify(message)});
    assert.deepEqual(reasons,[label]);
  }
});

test('only matching session.created reports a normalized model to the native client', async()=>{
  for (const [model,expected] of [[undefined,''],['sd-fast','sd-fast'],['sd-ultrafast','sd-ultrafast'],
    ['sd-ultrafast-unknown','other'],[{},'other'],['','other'],[null,'']]) {
    const seen=[];
    const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,activate:s=>seen.push(s),
      alarm(){},cancelAlarm(){},sendMessage(){},endCall(){},gestureTrace(){},dispatch(){}});
    vm.runInContext(script,host);
    await host.receiveNative({type:'start',value:{id:'local',task:'',ink:true}});
    assert.deepEqual(seen,[]);
    await host.receiveNative({type:'event',value:JSON.stringify({type:'session.created',model:'sd-ultrafast',
      session:{id:'local',model}})});
    assert.deepEqual(seen,[expected]);
  }
});

test('a model claim for a different session cannot start media',async()=>{
  const seen=[];
  const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,activate:s=>seen.push(s),
    alarm(){},cancelAlarm(){},sendMessage(){},endCall(){},gestureTrace(){},dispatch(){}});
  vm.runInContext(script,host);
  await host.receiveNative({type:'start',value:{id:'local',task:'',ink:true}});
  await assert.rejects(host.receiveNative({type:'event',value:JSON.stringify({type:'session.created',
    session:{id:'other',model:'sd-ultrafast'}})}),/mismatch/);
  assert.deepEqual(seen,[]);
});

async function memoryHost({memory={id:'abc',number:1,revision:2},session={history:{id:'abc',number:1},state_revision:2,window_index:0},
  commit=()=>{throw Error('unexpected write')}}={}) {
  const reasons=[],logs=[],sent=[],actions=[],starts=[];
  const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,activate:m=>starts.push(m),
    alarm:()=>{},cancelAlarm:()=>{},sendMessage:e=>sent.push(JSON.parse(e)),endCall:(_,__,reason)=>reasons.push(reason),
    contextTrace:(tag,n)=>logs.push([tag,n]),commitMemory:commit,dispatch:(_,method)=>actions.push(method)});
  vm.runInContext(script,host);
  const event=async value=>{
    host.incoming=JSON.stringify(value);
    await vm.runInContext('receiveNative({type:"event",value:incoming}).catch(finish)',host);
  };
  await host.receiveNative({type:'start',value:{id:'test',task:'',ink:true,memory}});
  await event({type:'session.created',session:{id:'test',...session}});
  return {event,reasons,logs,sent,actions,starts};
}
for(const [name,session] of Object.entries({
  absent:{}, revision:{history:{id:'abc',number:1},state_revision:4},
  wrongId:{history:{id:'other',number:1},state_revision:2},
  wrongNumber:{history:{id:'abc',number:2},state_revision:2}
})) test('memory handshake prevents capture when '+name,async()=>{
  const h=await memoryHost({session});assert.deepEqual(h.starts,[]);
  assert.deepEqual(h.reasons,['MEMORY_UNCONFIRMED']);assert.deepEqual(h.sent,[]);
});
test('only committed memory gets a success reply and stays out of the context log',async()=>{
  const h=await memoryHost({commit:()=>JSON.stringify({update_id:'private',outcome:'committed',revision:3})});
  assert.equal(h.starts.length,1);assert.deepEqual(h.logs.at(-1),['RESTORED',2]);
  await h.event({type:'memory.update',update:{update_id:'private'}});
  assert.equal(h.sent[0].type,'memory.updated');assert.equal(h.sent[0].outcome,'committed');
  assert.deepEqual(h.logs.at(-1),['SAVED',3]);assert.ok(!JSON.stringify(h.logs).includes('private'));
  assert.deepEqual(h.actions,[]);assert.deepEqual(h.reasons,[]);
});
test('normal sessions never save unsolicited updates',async()=>{
  const h=await memoryHost({memory:null});
  await h.event({type:'memory.update',update:{}});assert.deepEqual(h.reasons,['UNSUPPORTED_EVENT']);
  assert.deepEqual(h.sent,[]);
});
test('incomplete chunk transfer does not acknowledge success or allow commands',async()=>{
  const h=await memoryHost({commit:()=>'{"partial":true}'});
  await h.event({type:'memory.update',chunk:{}});
  await h.event({type:'computer.commands',batch_seq:0,updates:[]});
  assert.deepEqual(h.reasons,['MEMORY_INVALID']);assert.deepEqual(h.sent,[]);assert.deepEqual(h.actions,[]);
});
test('memory conflict does not claim success or replay',async()=>{
  const h=await memoryHost({commit:()=>JSON.stringify({update_id:'demo',outcome:'rejected',revision:2,reason:'revision_conflict'})});
  await h.event({type:'memory.update',update:{}});
  assert.equal(h.sent[0].outcome,'rejected');assert.deepEqual(h.reasons,['MEMORY_CONFLICT']);assert.deepEqual(h.actions,[]);
});
test('telemetry and turn events do not forward raw strings',async()=>{
  const h=await memoryHost();
  await h.event({type:'telemetry.frame',window_index:1,state_revision:3,metrics:{engine:{window_index:'secret'}}});
  await h.event({type:'computer.commands',batch_seq:0,updates:[{op:'ready',command_id:'secret',command:{type:'computer.stop'}}]});
  assert.ok(h.logs.some(([tag,n])=>tag==='WINDOW_CHANGED'&&n===1));assert.equal(h.logs.at(-1)[0],'STOP_COMMAND');
  assert.ok(!JSON.stringify(h.logs).includes('secret'));assert.deepEqual(h.reasons,[]);
});
for (const [outcome,id,code] of [['blocked','z','BLOCKED'],['cancelled','z','CANCELLED'],['unavailable','z','UNAVAILABLE'],
  ['secret','z','INVALID'],['allowed','wrong','MISMATCH'],['allowed',null,'MISSING']]) {
  test('safety stop '+code+' retains enforcement and hides server text',async()=>{
    const h=await memoryHost();
    if (id) await h.event({type:'computer.safety.started',check_id:'z'});
    await h.event({type:'computer.safety.finished',check_id:id,outcome,explanation:'secret'});
    assert.deepEqual(h.reasons,['SAFETY_'+code]);assert.deepEqual(h.actions,[]);
    assert.ok(!JSON.stringify(h.logs).includes('secret'));
  });
}

async function startupTrace(probe=true,memory=undefined){
  const reasons=[],logs=[],sent=[],actions=[],starts=[];
  let input;
  const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,activate:m=>starts.push(m),
    alarm(){},cancelAlarm(){},sendMessage:e=>sent.push(JSON.parse(e)),endCall:(_,__,reason)=>reasons.push(reason),
    contextTrace:(tag,n)=>logs.push([tag,n]),takeMessage:()=>input,dispatch:(_,method)=>actions.push(method)});
  vm.runInContext(script,host);
  const post=async (type,value)=>{input=JSON.stringify({type,value});host.pump();await new Promise(r=>setImmediate(r));};
  const event=v=>post('event',JSON.stringify(v));
  await post('start',{id:'a',task:'',ink:true,probe,memory});
  return {event,post,reasons,logs,sent,actions,starts};
}
test('one-shot test ends on matching creation, never activates media or runs commands',async()=>{
  const h=await startupTrace();
  await h.event({type:'session.created',session:{id:'a'}});
  await h.event({type:'computer.commands',batch_seq:0,updates:[{op:'ready',command_id:'x',command:{type:'computer.hangup'}}]});
  assert.deepEqual(h.reasons,['PROBE_CREATED']);
  assert.deepEqual(h.starts,[]);assert.deepEqual(h.actions,[]);
  assert.deepEqual(h.sent.map(s=>s.type),['session.close']);
});
test('one-shot test rejects mismatched creation',async()=>{
  const h=await startupTrace();
  await h.event({type:'session.created',session:{id:'mismatch'}});
  assert.deepEqual(h.reasons,['FAILED']);assert.deepEqual(h.starts,[]);
  assert.ok(h.logs.some(([tag,n])=>tag==='FAULT'&&n===22));
});
test('service diagnostics keep known codes and fields only',async()=>{
  const h=await startupTrace();
  await h.event({type:'error',error:{param:'session.state_snapshot.next_task_id',code:'invalid_request_error',message:'unknown field PRIVATE_VALUE'}});
  assert.deepEqual(h.reasons,['SERVICE_ERROR']);assert.deepEqual(h.starts,[]);
  const tags=h.logs.map(([t])=>t);
  for(const t of ['FIELD_STATE_SNAPSHOT','FIELD_NEXT_TASK_ID','ISSUE_INVALID','ISSUE_UNKNOWN']) assert.ok(tags.includes(t));
  assert.ok(!JSON.stringify(h.logs).includes('PRIVATE'));
});
for(const [kind,expected] of [['json',1],['receipt',3],['frame',4]])test('after activation detects '+kind,async()=>{
  const h=await startupTrace(false);
  await h.post('interrupt');
  await h.event({type:'session.created',session:{id:'a'}});
  const frame={width:736,height:540,input_window:1,frame_id:250,input_video_capture_ntp_ms:250};
  await h.post('frame',frame);
  assert.equal(h.starts.length,1);assert.deepEqual(h.reasons,[]);
  assert.ok(h.logs.some(([t])=>t==='FRAME_OK'));
  if(kind==='json') await h.post('event','{');
  if(kind==='receipt') await h.event({type:'input.accepted',delivery:'other'});
  if(kind==='frame') await h.post('frame',frame);
  assert.equal(h.reasons[0],'FAILED');
  assert.ok(h.logs.some(([tag,n])=>tag==='FAULT'&&n===expected));
});

test('snapshot phrases are distinct, with no synthetic tasks or snapshot error', async()=>{
  const h=await startupTrace();
  await h.event({type:'error',error:{code:'invalid_request_error',message:'session.state_snapshot.deferred_tasks.visible_count must be positive PRIVATE'}});
  assert.deepEqual(h.logs.map(([k])=>k),['RX','FIELD_STATE_SNAPSHOT','FIELD_DEFERRED_TASKS','FIELD_VISIBLE_COUNT','ISSUE_INVALID','ISSUE_POSITIVE']);
  assert.deepEqual(h.reasons,['SERVICE_ERROR']);
});
test('standalone tasks still reported when present alongside deferred_tasks', async()=>{
  const h=await startupTrace();
  await h.event({type:'error',error:{param:'session.state_snapshot.deferred_tasks',message:'invalid tasks'}});
  assert.deepEqual(h.logs.map(([k])=>k),['RX','FIELD_STATE_SNAPSHOT','FIELD_DEFERRED_TASKS','FIELD_TASKS','ISSUE_INVALID']);
});
for(const [name,extra,status] of [
  ['match',{history:{id:'testID',number:1},state_revision:0},'TEST_MATCH'],
  ['missing',{},'TEST_UNCONFIRMED'],
  ['revision differs',{history:{id:'testID',number:1},state_revision:1},'TEST_UNCONFIRMED'],
  ['identity differs',{history:{id:'other',number:1},state_revision:0},'TEST_UNCONFIRMED']
]) test('combined probe never activates or stores on '+name, async()=>{
  const h=await startupTrace(true,{id:'testID',number:1,revision:0});
  await h.event({type:'session.created',session:{id:'a',...extra}});
  await h.event({type:'memory.update',update:{}});
  assert.ok(h.logs.some(([tag,n])=>tag===status&&n===0));assert.equal(h.logs.some(([tag])=>tag==='SAVED'),false);
  assert.deepEqual(h.starts,[]);assert.deepEqual(h.actions,[]);
  assert.deepEqual(h.reasons,['PROBE_CREATED']);assert.deepEqual(h.sent.map(s=>s.type),['session.close']);
  assert.ok(!JSON.stringify(h.logs).includes('testID'));
});

for(const [name,changes,reason] of [
  ['bad ID',{frame_id:1.2},1],['backwards',{frame_id:590},2],
  ['duplicate',{frame_id:591},3],['dimensions',{width:0},4]
]) test('Android host rejects and identifies frame issue '+name,async()=>{
  const host=await startupTrace(false);
  await host.event({type:'session.created',session:{id:'a'}});
  const first={width:736,height:540,input_window:1,frame_id:591,input_video_capture_ntp_ms:591};
  await host.post('frame',first);
  assert.equal(host.reasons.length,0);
  await host.post('frame',{...first,frame_id:592,input_video_capture_ntp_ms:592,...changes});
  assert.equal(host.reasons[0],'FAILED');
  assert.ok(host.logs.some(([t,n])=>t==='FRAME_INVALID'&&n===reason));
  assert.equal(host.actions.length,0);
});
test('unique timestamps on a startup burst pass through without invented turns',async()=>{
  const h=await startupTrace(false);
  await h.event({type:'session.created',session:{id:'a'}});
  for(const t of [591,592,593,625,660,705])
    await h.post('frame',{width:736,height:540,input_window:1,frame_id:t,input_video_capture_ntp_ms:t});
  assert.ok(h.logs.some(([t])=>t==='FRAME_OK'));
  assert.ok(!h.logs.some(([t])=>['STOP_COMMAND','FRAME_INVALID','TURN'].includes(t)));
  assert.deepEqual(h.reasons,[]);
});

const resumedHistory={id:'abc',number:1,resume:true,remaining_items:0,retention_days:14};
const resumedMemory={...resumedHistory,revision:17};
test('checkpoint needs an exact descriptor before activation and the next save', async()=>{
  const h=await memoryHost({memory:resumedMemory,session:{history:resumedHistory,state_revision:17},
    commit:()=>JSON.stringify({update_id:'redacted',outcome:'committed',revision:18})});
  assert.equal(h.starts.length,1);
  assert.deepEqual(h.logs.at(-1),['CHECKPOINT_MATCH',17]);
  await h.event({type:'memory.update',update:{}});
  assert.equal(h.sent[0].revision,18);
  assert.ok(!JSON.stringify(h.logs).includes('redacted'));
});
for(const [name,change] of Object.entries({
  flag:{resume:false}, count:{remaining_items:1}, retention:{retention_days:30},
  omitted:{resume:undefined}, sequence:{last_item_sequence:3}, identity:{id:'def'}, number:{number:2},
  revision:{}, nullSequence:{last_item_sequence:null}
})) test('checkpoint stops before activation on mismatch in '+name,async()=>{
  const h=await memoryHost({memory:resumedMemory,
    session:{history:{...resumedHistory,...change},state_revision:name==='revision'?18:17}});
  assert.deepEqual(h.starts,[]);
  assert.deepEqual(h.reasons,['MEMORY_UNCONFIRMED']);
  assert.deepEqual(h.sent,[]);
  assert.deepEqual(h.actions,[]);
});
test('full snapshot still allows a partial history echo',async()=>{
  const h=await memoryHost({memory:{...resumedMemory,resume:false},
    session:{history:{id:'abc',number:1},state_revision:17}});
  assert.equal(h.starts.length,1);
  assert.deepEqual(h.logs.at(-1),['RESTORED',17]);
});
