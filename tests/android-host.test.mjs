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

async function memoryHost({newCallNote,memory={id:'abc',number:1,revision:2},session={history:{id:'abc',number:1},state_revision:2,window_index:0},
  commit=()=>{throw Error('unexpected write')}}={}) {
  const reasons=[],logs=[],sent=[],actions=[],starts=[];
  const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,activate:m=>starts.push(m),
    alarm:()=>{},cancelAlarm:()=>{},sendMessage:e=>sent.push(JSON.parse(e)),endCall:(_,__,reason)=>reasons.push(reason),
    contextTrace:(tag,n)=>logs.push([tag,n]),commitMemory:(data,id)=>{
      const value=commit(data);
      Promise.resolve(value).then(value=>host.receiveNative({type:'reply',id,value}));
      return true;
    },dispatch:(_,method)=>actions.push(method)});
  vm.runInContext(script,host);
  const event=async value=>{
    host.incoming=JSON.stringify(value);
    await vm.runInContext('receiveNative({type:"event",value:incoming}).catch(finish)',host);
  };
  await host.receiveNative({type:'start',value:{id:'test',task:'',ink:true,memory,newCallNote}});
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

async function startupTrace(probe=true,memory=undefined,trialChunks){
  const reasons=[],logs=[],sent=[],actions=[],starts=[];
  let input;
  const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,activate:m=>starts.push(m),
    alarm(){},cancelAlarm(){},sendMessage:e=>sent.push(JSON.parse(e)),endCall:(_,__,reason)=>reasons.push(reason),
    contextTrace:(tag,n)=>logs.push([tag,n]),takeMessage:()=>input,dispatch:(_,method)=>actions.push(method)});
  vm.runInContext(script,host);
  const post=async (type,value)=>{input=JSON.stringify({type,value});host.pump();await new Promise(r=>setImmediate(r));};
  const event=v=>post('event',JSON.stringify(v));
  await post('start',{id:'a',task:'',ink:true,probe,memory,trialChunks});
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

test('embedded voice host pairs overlapping clicks only with local opt-in and returns each result once', async()=>{
  for (const enabled of [false,true]) {
    const trace=[], actions=[], sent=[], alarms=new Map();
    let time=20000;
    const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,Date:{now:()=>time},activate(){},
      gestureTrace:line=>trace.push(line), alarm:(id,ms)=>alarms.set(id,ms), cancelAlarm:id=>alarms.delete(id),
      dispatch:(id,op,params)=>actions.push({id,op,params:JSON.parse(params)}),
      sendMessage:e=>sent.push(...JSON.parse(e).results),endCall(){assert.fail('unexpected end')}});
    vm.runInContext(script,host);
    const post=(type,value,id)=>host.receiveNative({type,value,id});
    const event=e=>post('event',JSON.stringify(e));
    const stamp=2208988800000+time-424;
    const send=(batch_seq,id,command)=>event({type:'computer.commands',batch_seq,updates:[
      {op:'ready',command_id:id,input_video_capture_ntp_ms:stamp,command}]});
    const tick=()=>new Promise(setImmediate);
    await post('start',{id:'trial',task:'',ink:true,pairTaps:enabled});
    await event({type:'session.created',session:{id:'trial'}});
    await post('frame',{width:736,height:540,input_window:7,frame_id:stamp,input_video_capture_ntp_ms:stamp});
    const aim=send(0,'aim',{type:'computer.move',x:{absolute:368},y:{absolute:270}});
    await tick();
    assert.equal(actions[0].op,'skydive_cursor');
    await post('reply',true,actions[0].id);
    await aim;
    const click={type:'computer.click',button:'left'};
    const one=send(1,'first',click);
    await tick();
    time=20013;
    const two=send(2,'second',click);
    await tick();
    assert.equal(actions.length,2);
    time=20047;
    await post('reply',true,actions[1].id);
    await tick();
    if(enabled) {
      assert.ok(trace.includes('split tap: queued +13ms'));
      assert.deepEqual([...alarms.values()],[60]);
      assert.deepEqual(sent.map(r=>r.command_id),['aim','first']);
      time+=60;
      await post('alarm',null,[...alarms.keys()][0]);
      await tick();
      assert.equal(actions[2].op,'click');
      assert.deepEqual(actions[2].params,actions[1].params);
      await post('reply',true,actions[2].id);
    }
    await Promise.all([one,two]);
    assert.ok(trace.includes(enabled?'split tap: succeeded':'skip: busy click'));
    assert.deepEqual(sent.map(r=>r.command_id),['aim','first','second']);
    assert.equal(sent[2].status,enabled?'succeeded':'skipped');
    assert.equal(actions.length,enabled?3:2);
  }
});

function delayedStore() {
  const calls=[];
  const commit=raw=>new Promise(resolve=>calls.push({id:JSON.parse(raw).update.update_id,
    done:revision=>resolve(JSON.stringify({update_id:JSON.parse(raw).update.update_id,revision,outcome:'committed'})),
    fail:()=>resolve(JSON.stringify({update_id:'failed',revision:2,outcome:'rejected',reason:'storage_failure'}))}));
  return {calls,commit};
}
const edit = i => ({type:'memory.update',update:{update_id:String(i)}});
const flush = () => new Promise(resolve=>setImmediate(resolve));
test('suspended disk write leaves command and telemetry paths live, with FIFO durable replies',async()=>{
  const store=delayedStore(), h=await memoryHost(store);
  const first=h.event(edit(3)), second=h.event(edit(4));
  await flush();
  assert.deepEqual(store.calls.map(c=>c.id),['3']);
  await h.event({type:'telemetry.frame',window_index:3});
  await h.event({type:'computer.commands',batch_seq:0,updates:[{op:'ready',command_id:'a',command:{type:'computer.stop'}}]});
  assert.ok(h.logs.some(([tag])=>tag==='STOP_COMMAND'));
  assert.ok(h.logs.some(([tag,n])=>tag==='WINDOW_CHANGED'&&n===3));
  assert.ok(h.logs.some(([tag,n])=>tag==='SAVE_DEPTH'&&n===2));
  assert.ok(!h.sent.some(e=>e.type==='memory.updated'));
  store.calls[0].done(3);
  await first;await flush();
  assert.deepEqual(store.calls.map(c=>c.id),['3','4']);
  store.calls[1].done(4);
  await second;
  assert.deepEqual(h.sent.filter(e=>e.type==='memory.updated').map(r=>r.revision),[3,4]);
  assert.deepEqual(h.reasons,[]);
});
for(const how of ['closed','blocked','failed','overflow']) {
  test('suspended save and queue stop on '+how,async()=>{
    const store=delayedStore(), h=await memoryHost(store);
    const jobs=[h.event(edit(3)),h.event(edit(4))];
    await flush();
    if(how==='closed') await h.event({type:'closed',reason:'server_closed'});
    if(how==='blocked') {
      await h.event({type:'computer.safety.started',check_id:'a'});
      await h.event({type:'computer.safety.finished',check_id:'a',outcome:'blocked'});
    }
    if(how==='overflow') for(let i=0;i<159;i++) jobs.push(h.event(edit(5+i)));
    if(how==='failed') store.calls[0].fail(); else store.calls[0].done(3);
    await Promise.all(jobs);
    assert.equal(store.calls.length,1);
    assert.deepEqual(h.sent.map(e=>e.outcome),how==='failed'?['rejected']:[]);
    assert.deepEqual(h.reasons,[{closed:'SERVER_CLOSED',blocked:'SAFETY_BLOCKED',failed:'MEMORY_STORAGE',overflow:'MEMORY_BACKLOG'}[how]]);
  });
}

const sampleHistory={id:'trial',number:1,remaining_items:2,resume:false,retention_days:14};
async function sampleHost(change={}) {
  const h=await startupTrace(true,{...sampleHistory,revision:1},['W10=']);
  await h.event({type:'session.created',session:{id:'a',history:{...sampleHistory,...change},state_revision:1}});
  return h;
}
const page0={type:'memory.history.request',origin_revision:1,page_index:0};
test('sample probe serves only the frozen test page and never reaches media, disk or controls',async()=>{
  const h=await sampleHost();
  assert.deepEqual(h.sent,[]);
  await h.event(page0);await h.event(page0);
  assert.deepEqual(h.sent.map(e=>e.data),['W10=','W10=']);
  assert.ok(h.sent.every(e=>e.type==='memory.history.page' && e.origin_revision===1 &&
    e.page_index===0 && e.chunk_count===1 && e.chunk_index===0));
  await h.event({type:'computer.commands',batch_seq:0,updates:[]});
  await h.event(edit(2));
  assert.deepEqual(h.reasons,['PROBE_CREATED']);
  assert.deepEqual(h.starts,[]);assert.deepEqual(h.actions,[]);
  assert.ok(h.logs.some(([tag])=>tag==='PAGE_SENT'));
});
for(const [key,override] of Object.entries({origin:{origin_revision:2},gap:{page_index:1},
  stream:{stream:'gzip-binary-v1'},malformed:{page_index:'0'}})) {
  test('trial refuses '+key,async()=>{
    const h=await sampleHost();
    await h.event({...page0,...override});
    assert.deepEqual(h.sent,[]);assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
    assert.deepEqual(h.starts,[]);assert.deepEqual(h.actions,[]);
  });
}
test('trial requires an exact returned descriptor',async()=>{
  const h=await sampleHost({remaining_items:0});
  await h.event(page0);
  assert.deepEqual(h.sent.map(e=>e.type),['session.close']);
  assert.ok(h.logs.some(([tag])=>tag==='TEST_UNCONFIRMED'));
  assert.deepEqual(h.starts,[]);
});
test('regular calls cannot reach the synthetic history path',async()=>{
  const h=await memoryHost();
  await h.event(page0);
  assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
  assert.deepEqual(h.sent,[]);
});

async function historyHost({probe=true,change={},accept=true,newCallNote}={}) {
  const alarms=new Map(),modes=[];
  const history={id:'local-test',number:8,resume:false,remaining_items:27000,retention_days:14};
  const starts=[],actions=[],logs=[],pages=[],reasons=[],sent=[];
  const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,activate:()=>starts.push(true),
    alarm(){},cancelAlarm(){},sendMessage:e=>sent.push(JSON.parse(e)),endCall:(_,__,reason)=>reasons.push(reason),
    contextTrace:(tag,n)=>logs.push([tag,n]),dispatch:(_,method)=>actions.push(method),
    sendHistoryPage:(i,binary)=>{ pages.push(i); modes.push(binary); return accept; }});
  host.alarm=(id,ms)=>alarms.set(id,ms);
  host.cancelAlarm=id=>alarms.delete(id);
  vm.runInContext(script,host);
  const event=async data=>{
    host.input=JSON.stringify(data);
    await vm.runInContext('receiveNative({type:"event",value:input}).catch(finish)',host);
  };
  await host.receiveNative({type:'start',value:{id:'test',task:'',ink:true,probe,pageCount:33,newCallNote,
    memory:{...history,revision:25000}}});
  await event({type:'session.created',session:{id:'test',history:{...history,...change},state_revision:25000}});
  const request=(index,extra={})=>event({type:'memory.history.request',page_index:index,origin_revision:25000,...extra});
  return {event,request,starts,actions,pages,reasons,sent,logs,modes,alarms,
    drained:()=>host.receiveNative({type:'historyDrained'}),
    fire:id=>host.receiveNative({type:'alarm',id})};
}
test('real read-only probe never captures, dispatches, writes, or replies after exit',async()=>{
  const h=await historyHost();
  await h.request(0);await h.request(1);await h.request(0);
  await h.event(edit(25001));await h.request(2);
  await h.event({type:'computer.commands',batch_seq:0,updates:[]});
  assert.deepEqual(h.pages,[0,1,0]);assert.deepEqual(h.reasons,['PROBE_CREATED']);
  assert.deepEqual(h.starts,[]);assert.deepEqual(h.actions,[]);
  assert.deepEqual(h.sent.map(e=>e.type),['session.close']);
});
test('live paging binds the origin even if a later revision appears in telemetry',async()=>{
  const h=await historyHost({probe:false});
  await h.event({type:'telemetry.frame',state_revision:25001});
  for(let i=0;i<33;i++) await h.request(i);
  assert.deepEqual(h.pages,Array.from({length:33},(_,i)=>i));
  assert.equal(h.starts.length,1);assert.deepEqual(h.reasons,[]);
  await h.request(33);
  assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
});
for(const [key,extra] of Object.entries({revision:{origin_revision:25001},stream:{stream:'gzip-binary-v2'},
  negative:{page_index:-1},gap:{page_index:1},fraction:{page_index:0.25},string:{page_index:'0'}})){
  test('saved history rejects '+key+' before calling Android',async()=>{
    const h=await historyHost();
    await h.request(0,extra);
    assert.deepEqual(h.pages,[]);assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
  });
}
test('live memory mismatch blocks both media and pages',async()=>{
  const h=await historyHost({probe:false,change:{remaining_items:0}});
  await h.request(0);
  assert.deepEqual(h.reasons,['MEMORY_UNCONFIRMED']);assert.deepEqual(h.pages,[]);assert.deepEqual(h.starts,[]);
});
test('queue overflow or flooded replays stop paging',async()=>{
  const h=await historyHost({accept:false});await h.request(0);
  assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
  const other=await historyHost();
  for(let i=0;i<4;i++) await other.request(0);
  assert.deepEqual(other.pages,[0,0,0]);assert.deepEqual(other.reasons,['MEMORY_ARCHIVE']);
});
test('service item validation terms are categorized without quoting input or numeric identifiers',async()=>{
  const h=await startupTrace();
  await h.event({type:'error',error:{param:'session.state_snapshot.items[9876].expires_at',
    message:'invalid integer limit for PRIVATE_TEXT_AA'}});
  const log=JSON.stringify(h.logs);
  assert.ok(log.includes('FIELD_EXPIRES_AT')&&log.includes('ISSUE_INTEGER'));
  assert.ok(!log.includes('9876')&&!log.includes('PRIVATE'));
});

const gzipV1={stream:'gzip-binary-v1'};
test('saved archive starts one binary stream, waits for drain and remains read-only',async()=>{
  const h=await historyHost();
  const first=[...h.alarms.keys()][0];
  await h.request(0,gzipV1);
  await h.fire(first);
  await h.event(edit(25001));
  assert.deepEqual(h.pages,[0]);assert.deepEqual(h.modes,[true]);
  assert.deepEqual(h.reasons,[]);assert.deepEqual(h.sent,[]);
  assert.deepEqual([...h.alarms.values()],[26000]);
  await h.drained();await h.drained();
  assert.deepEqual([...h.alarms.values()],[2500]);
  await h.fire([...h.alarms.keys()][0]);
  assert.deepEqual(h.reasons,['PROBE_CREATED']);
  assert.deepEqual(h.starts,[]);assert.deepEqual(h.actions,[]);
  assert.deepEqual(h.sent.map(e=>e.type),['session.close']);
  assert.equal(h.logs.filter(([k])=>k==='BINARY_DRAIN').length,1);
});
test('live stream accepts no replay, preserves live activation and has no probe timer',async()=>{
  const h=await historyHost({probe:false});
  await h.request(0,gzipV1);await h.drained();
  assert.deepEqual(h.starts,[true]);assert.equal(h.alarms.size,0);
  assert.deepEqual(h.reasons,[]);
  await h.request(0,gzipV1);
  assert.deepEqual(h.pages,[0]);assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
});
test('timeout never labels an incomplete transfer drained',async()=>{
  const h=await historyHost();
  await h.request(0,gzipV1);
  await h.fire([...h.alarms.keys()][0]);await h.drained();
  assert.deepEqual(h.reasons,['MEMORY_TIMEOUT']);
  assert.ok(!h.logs.some(([k])=>k==='BINARY_DRAIN'));
});
test('binary stream cannot replace plain pages or start at a later page',async()=>{
  for(const i of [0,1]){
    const h=await historyHost();
    await h.request(0);await h.request(i,gzipV1);
    assert.deepEqual(h.modes,[false]);assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
  }
});
test('no raw stream strings, nested objects, arrays or flags reach diagnostics',async()=>{
  for(const [i,stream] of ['private-value',{label:'private-value'},['private-value'],true].entries()) {
    const h=await historyHost();await h.request(0,{stream});
    assert.ok(h.logs.some(([k,n])=>k==='STREAM_OTHER'&&n===i));
    assert.ok(!JSON.stringify(h.logs).includes('private'));
    assert.deepEqual(h.pages,[]);assert.deepEqual(h.reasons,['MEMORY_ARCHIVE']);
  }
});
test('late service error is reported after local drain',async()=>{
  const h=await historyHost();await h.request(0,gzipV1);await h.drained();
  await h.event({type:'error',error:{message:'invalid history page index'}});
  assert.deepEqual(h.reasons,['SERVICE_ERROR']);assert.equal(h.alarms.size,0);
  assert.deepEqual(h.actions,[]);
});

const recoverCall={probe:false,newCallNote:'A user-approved new call message'};
function noteAck(h) {
  return {type:'input.accepted',delivery:'inference_transport',client_event_id:h.sent[0].event_id,
    submission_id:h.sent[0].submission_id};
}
test('one session note coexists with live paging and gates activation',async()=>{
  const h=await historyHost(recoverCall);
  assert.equal(h.sent.length,1);
  assert.equal(h.sent[0].type,'input.text.append');
  assert.equal(h.sent[0].source,'typed');
  assert.equal(h.sent[0].text,recoverCall.newCallNote);
  assert.deepEqual(h.starts,[]);
  await h.request(0,gzipV1);
  await h.drained();
  assert.deepEqual(h.pages,[0]);
  assert.deepEqual(h.starts,[]);
  await h.event(noteAck(h));await h.event(noteAck(h));
  assert.deepEqual(h.starts,[true]);
  assert.deepEqual(h.reasons,[]);
  assert.equal(h.sent.length,1);
  assert.deepEqual(h.logs.filter(([k])=>k.startsWith('NOTE_')).map(([k])=>k),['NOTE_SENT','NOTE_ACCEPTED']);
  assert.ok(!JSON.stringify(h.logs).includes(recoverCall.newCallNote));
});
test('history mismatch never sends a recovery message',async()=>{
  const h=await historyHost({...recoverCall,change:{id:'other'}});
  assert.deepEqual(h.sent,[]);assert.deepEqual(h.starts,[]);
  assert.deepEqual(h.reasons,['MEMORY_UNCONFIRMED']);
});
test('no retry or capture on a bad recovery receipt or service rejection',async()=>{
  for(const rejected of [true,false]) {
    const h=await historyHost(recoverCall);
    await h.event(rejected?{type:'error',error:{message:'invalid input'}}:{...noteAck(h),client_event_id:'other'});
    await h.event(noteAck(h));
    assert.deepEqual(h.starts,[]);assert.equal(h.sent.length,1);
    assert.deepEqual(h.reasons,[rejected?'SERVICE_ERROR':'FAILED']);
  }
});
test('missing recovery receipt times out and never resends',async()=>{
  const h=await historyHost(recoverCall);
  await h.fire([...h.alarms.keys()][0]);
  await h.event(noteAck(h));
  assert.deepEqual(h.reasons,['HANDSHAKE_TIMEOUT']);
  assert.deepEqual(h.starts,[]);assert.equal(h.sent.length,1);
});
test('a pending recovery message cannot suppress hangup or allow ordinary clicks',async()=>{
  const h=await historyHost(recoverCall);
  await h.event({type:'computer.commands',batch_seq:0,updates:[
    {op:'ready',command_id:'tap',command:{type:'computer.click',button:'left'}},
    {op:'ready',command_id:'end',command:{type:'computer.hangup'}}]});
  await h.event(noteAck(h));
  assert.deepEqual(h.actions,[]);assert.deepEqual(h.starts,[]);
  assert.deepEqual(h.reasons,['HANGUP']);
  assert.equal(h.sent.filter(e=>e.type==='input.text.append').length,1);
});
test('skipping the note still activates live paged memory',async()=>{
  const h=await historyHost({probe:false});
  assert.deepEqual(h.sent,[]);assert.deepEqual(h.starts,[true]);
});
test('an inline memory restore accepts the session note once and continues saving',async()=>{
  const h=await memoryHost({
    memory:{id:'abc',number:1,revision:2,resume:false,remaining_items:0},
    newCallNote:recoverCall.newCallNote,
    commit:()=>JSON.stringify({update_id:'next',outcome:'committed',revision:3})
  });
  assert.deepEqual(h.starts,[]);
  assert.equal(h.sent[0].type,'input.text.append');
  assert.equal(h.sent[0].text,recoverCall.newCallNote);
  await h.event(noteAck(h));
  assert.equal(h.starts.length,1);
  await h.event({type:'memory.update',update:{update_id:'next'}});
  assert.deepEqual(h.sent.map(s=>s.type),['input.text.append','memory.updated']);
  assert.equal(h.sent[1].revision,3);
  assert.deepEqual(h.reasons,[]);
  assert.deepEqual(h.actions,[]);
});
test('a mismatched saved revision prevents an inline session note',async()=>{
  const h=await memoryHost({
    memory:{id:'abc',number:1,revision:3,resume:false,remaining_items:0},
    newCallNote:recoverCall.newCallNote
  });
  assert.deepEqual(h.starts,[]);assert.deepEqual(h.sent,[]);
  assert.deepEqual(h.reasons,['MEMORY_UNCONFIRMED']);
});

async function rapidHost(rapidInput=true) {
  const actions=[], sent=[], alarms=new Map(), trace=[];
  let time=20000, seq=0, serial=0;
  const host=vm.createContext({timing,randomUUID,utf8Size:Buffer.byteLength,Date:{now:()=>time},activate(){},
    gestureTrace:line=>trace.push(line),alarm:(id,ms)=>alarms.set(id,ms),cancelAlarm:id=>alarms.delete(id),
    dispatch:(id,op,params)=>actions.push({id,op,...JSON.parse(params)}),
    sendMessage:e=>sent.push(...JSON.parse(e).results),endCall(){assert.fail('unexpected end')}});
  vm.runInContext(script,host);
  const post=(type,value,id)=>host.receiveNative({type,value,id});
  const event=e=>post('event',JSON.stringify(e));
  const stamp=2208988800000+time-424;
  const tick=()=>new Promise(setImmediate);
  const frame=w=>post('frame',{width:736,height:540,input_window:w,frame_id:stamp+w,input_video_capture_ntp_ms:stamp+w-7});
  const send=(...commands)=>event({type:'computer.commands',batch_seq:seq++,updates:commands.map(command=>({
    op:'ready',command_id:String(++serial),input_video_capture_ntp_ms:stamp,command}))});
  const tap=(n=1)=>send(...Array(n).fill({type:'computer.click',button:'left'}));
  async function reply(ok=true) {
    await tick();
    const last=actions.at(-1);
    time+=last.mouse_button==='right'?600:45;
    await post('reply',ok,last.id);
    await tick();
  }
  async function gap(ms=40) {
    assert.deepEqual([...alarms.values()],[40]);
    time+=ms;
    const id=[...alarms.keys()][0];
    alarms.delete(id);
    await post("alarm",null,id);
    await tick();
  }
  await post('start',{id:'practice',task:'',rapidInput,pairTaps:true});
  await event({type:'session.created',session:{id:'practice'}});
  await frame(7);
  const aim=send({type:'computer.move',x:{absolute:368},y:{absolute:270}});
  await reply();
  await aim;
  return {actions,sent,tap,advance:ms=>{time+=ms},reply,gap,post,event,frame,send,alarms,trace};
}

test('rapid input is off by default, ordinary double tap cannot authorize a third',async()=>{
  const h=await rapidHost(false);
  const three=h.tap(3);
  await h.reply();
  const [id]=h.alarms.keys();
  h.advance(60);
  await h.post('alarm',null,id);
  await h.reply();
  await three;
  assert.equal(h.actions.length,3);
  assert.equal(h.sent.at(-1).code,'stale_context');
});

for(const grouped of [false,true]) test('rapid delivers eight taps in order, grouped='+grouped,async()=>{
  const h=await rapidHost();
  const pending=grouped?[h.tap(8)]:Array.from({length:8},()=>h.tap());
  for(let i=0;i<8;i++) {
    if (i) await h.gap();
    await h.reply();
    assert.equal(h.actions.length,i+2);
  }
  await Promise.all(pending);
  assert.deepEqual(h.sent.map(r=>r.command_id),Array.from({length:9},(_,i)=>String(i+1)));
  assert.ok(h.sent.every(r=>r.status==='succeeded'));
  await h.tap();
  assert.equal(h.sent.at(-1).code,'stale_context');
  assert.equal(h.actions.length,9);
});

test('rapid follows a move to a second target and preserves right click and immediate post-receipt tap',async()=>{
  const h=await rapidHost();
  const one=h.tap();
  const next=h.send({type:'computer.move',x:{absolute:12},y:{absolute:44}},{type:'computer.click',button:'right'});
  await h.reply();
  await h.reply();
  await h.reply();
  await Promise.all([one,next]);
  const third=h.tap();
  await h.gap();
  await h.reply();
  await third;
  assert.deepEqual(h.actions.map(a=>[a.op,a.x,a.y,a.mouse_button]),[
    ['skydive_cursor',368,270,undefined],['click',368,270,'left'],
    ['skydive_cursor',12,44,undefined],['click',12,44,'right'],['click',12,44,'left']]);
  assert.equal(h.sent.length,5);
  assert.ok(h.sent.every(r=>r.status==='succeeded'));
});

for(const reason of ['steering','window','safety','late','rejected','typing','stop','bad move','other frame','overflow'])
  test('rapid stops queued input on '+reason,async()=>{
    const h=await rapidHost();
    const pending=[h.tap(),h.tap(),h.tap()];
    await h.reply(reason!=='rejected');
    if (reason==='steering') await h.post('interrupt');
    if (reason==='window') await h.frame(8);
    if (reason==='safety') await h.event({type:'computer.safety.started',check_id:'z'});
    if (reason==='late') await h.gap(400);
    if (reason==='typing') await h.send({type:'computer.text',text:'unrelated'});
    if (reason==='stop') await h.send({type:'computer.stop'});
    if (reason==='bad move') await h.send({type:'computer.click',button:'left',x:3,y:5});
    if (reason==='other frame') await h.event({type:'computer.commands',batch_seq:4,updates:[
      {op:'ready',command_id:'alt',input_video_capture_ntp_ms:2208988800123,command:{type:'computer.click',button:'left'}}]});
    if (reason==='overflow') await h.tap(6);
    await Promise.all(pending);
    assert.equal(h.actions.length,2);
    assert.equal(h.alarms.size,0);
    for(const id of ['3','4']) assert.equal(h.sent.find(r=>r.command_id===id)?.code,'stale_context');
  });

test('rapid deadline cannot be extended by completed long presses',async()=>{
  const h=await rapidHost();
  const long={type:'computer.click',button:'right'};
  const batch=h.send(long,long,long);
  await h.reply();
  await h.gap();
  await h.reply();
  await batch;
  assert.equal(h.actions.length,3);
  assert.equal(h.sent.at(-1).code,'stale_context');
});

test('rapid expires on idle and does not transfer permission to typing',async()=>{
  for(const kind of ['pause','text']) {
    const h=await rapidHost();
    const call=h.tap();
    await h.reply();
    await call;
    if(kind==='pause') { h.advance(230); await h.tap(); }
    else await h.send({type:'computer.text',text:'unrelated'});
    assert.equal(h.sent.at(-1).code,'stale_context');
    assert.equal(h.actions.length,2);
  }
});
