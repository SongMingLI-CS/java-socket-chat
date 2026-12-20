import test from 'node:test';
import assert from 'node:assert/strict';
import { Timeline, keyFor, frameFor, normalize, Wire, pendingKeys, confirmedReceipt } from '../web/js/model.js';

const item = (id,more={}) => ({msgId:id, msgType:'PRIVATE_CHAT', fromId:'2', toId:'1',
  clientMsgId:'k'+id, content:'消息'+id, timestamp:id, ...more});
const page = (messages,hasMore=false,other={}) => ({peerId:'2',group:false,hasMore,messages,...other});
const fresh = () => new Timeline('2',false,'1');

test('chat text is never encoded as a second JSON object',()=>{
  for (const body of ['{"k":"保留"}','第一行\n第二行','小小的纸飞机 ✈️','"带引号"']) {
    for (const type of ['GROUP_CHAT','PRIVATE_CHAT']) {
      assert.equal(JSON.parse(JSON.stringify(frameFor(type,body,'k','2'))).content,body);
    }
  }
  const data = {name:'三人行',members:['1','2']};
  assert.deepEqual(JSON.parse(frameFor('GROUP_CREATE_REQ',data,'k').content),data);
  assert.throws(()=>frameFor('PRIVATE_CHAT',data,'k','2'));
});
test('normalization uses UTF-16 boundaries shared with Java',()=>{
  for (const n of [3999,4000]) assert.equal(normalize('字'.repeat(n)).length,n);
  assert.equal(normalize('😂'.repeat(2000)).length,4000);
  assert.equal(normalize(' \tA\u0000B\nC  '),'AB\nC');
  for (const body of ['\t\n  ',' \u0001\u0002','\ud83e','字'.repeat(4001)]) assert.throws(()=>normalize(body));
});
test('author, key, destination and message type remain distinct under reordering',()=>{
  const r = fresh(), pending = r.submit('测试');
  r.merge(item(1,{clientMsgId:pending.clientMsgId}));
  assert.equal(r.entries.length,2);
  const saved = {...pending,msgId:2,timestamp:22};
  r.merge(saved);
  r.merge(saved);
  assert.equal(r.outgoing.size,0);
  assert.equal(r.acknowledge({...saved,group:false,peerId:'2'}),false);
  r.fail(pending.clientMsgId,'failed','late');
  assert.equal(r.entries[1].state,'saved');
  assert.equal(r.entries.length,2);
  assert.notEqual(keyFor('2',false),keyFor('2',true));
  assert.throws(()=>r.merge(item(3,{msgType:'GROUP_CHAT',toId:'2'})));
  assert.throws(()=>r.merge(item(4,{fromId:'9'})));
  assert.throws(()=>r.ingest(page([] ,false,{group:true}),'latest'));
});
test('ACK first, history second, then late error cannot undo success',()=>{
  const r=fresh(), pending=r.submit('你好');
  const ack={clientMsgId:pending.clientMsgId,group:false,peerId:'2',msgId:4,timestamp:77};
  assert.equal(r.acknowledge({...ack,group:true}),false);
  assert.equal(r.acknowledge(ack),true);
  r.merge({...pending,msgId:4,timestamp:77});
  r.fail(ack.clientMsgId,'unknown','old');
  assert.deepEqual(r.entries.map(m=>m.msgId),[4]);
  assert.equal(r.entries[0].state,'saved');
});
test('71 offline plus a live push during catch-up never mark past a gap',async()=>{
  const r=fresh(), original=Array.from({length:71},(_,i)=>item(i+1));
  const steps=[];
  await r.sync(async ({afterMsgId})=>{
    assert.equal(r.readCandidate,0);
    steps.push(afterMsgId);
    if (afterMsgId == null) return page(original.slice(31),true,{firstUnreadId:1});
    if (!afterMsgId) {
      r.merge(item(72));
      return page(original.slice(0,40),true);
    }
    return page([...original.slice(40),item(72)]);
  },0,()=>assert.equal(r.readCandidate,0));
  assert.deepEqual(steps,[undefined,0,40]);
  assert.equal(r.readCandidate,72);
  assert.deepEqual(r.entries.map(m=>m.msgId),Array.from({length:72},(_,i)=>i+1));
  r.read=71;
  assert.equal(r.readCandidate,72);
});
test('a failed history is retriable and cannot be mistaken for an empty page',async()=>{
  const r=fresh();
  await assert.rejects(r.sync(async()=>{throw Error('unavailable');}));
  assert.equal(r.readCandidate,0);
  assert.equal(r.started,false);
  await r.sync(async()=>page([]));
  assert.equal(r.started,true);
  assert.equal(r.gap,false);
  r.merge(item(51));
  await assert.rejects(r.sync(async()=>page([],true)));
  assert.equal(r.readCandidate,0);
  await r.sync(async()=>page([item(50),item(51)]));
  assert.deepEqual(r.entries.map(m=>m.msgId),[50,51]);
});
test('an account change discards an outstanding page',async()=>{
  const r=fresh();
  await r.sync(async()=>{r.aborted=true;return page([item(1)]);});
  assert.equal(r.entries.length,0);
  assert.equal(r.readCandidate,0);
});
test('request correlation excludes incoming peer-controlled send tags',()=>{
  let resolved=false, pushes=0;
  const wire = new Wire(()=>pushes++,()=>{});
  wire.requests.set('same',{response:'MSG_ACK',resolve:()=>{resolved=true;}});
  wire.process({type:'PRIVATE_CHAT',clientMsgId:'same',content:'hello'});
  assert.equal(resolved,false);
  wire.process({type:'MSG_ACK',clientMsgId:'same',content:'{}'});
  assert.equal(resolved,true);
  assert.equal(pushes,1);
  assert.equal(wire.requests.size,0);
});

test('a conflicting duplicate cannot replace saved content, and unchanged deliveries keep identity',()=>{
  const r=fresh();
  r.merge(item(10));
  const saved=r.entries[0];
  r.merge(item(10));
  assert.strictEqual(r.entries[0],saved);
  assert.throws(()=>r.merge(item(10,{content:'不一致'})));
  assert.equal(r.entries[0].content,'消息10');
});
test('unordered server page must not advance the contiguous read marker',async()=>{
  const r=fresh();
  let calls=0;
  await assert.rejects(r.sync(async()=>++calls===1?page([item(4)]):page([item(6),item(5)])));
  assert.equal(r.through,4);
  assert.equal(r.readCandidate,0);
  await r.sync(async()=>page([item(5),item(6)]));
  assert.equal(r.readCandidate,6);
});
test('malformed ACK cannot discard a pending message',()=>{
  const r=fresh(), pending=r.submit('还在发送');
  for (const msgId of [null,0,-1,Number.MAX_SAFE_INTEGER+1]) {
    assert.equal(r.acknowledge({clientMsgId:pending.clientMsgId,peerId:'2',group:false,msgId,timestamp:10}),false);
  }
  assert.equal(r.outgoing.size,1);
});

test('reload accepts only opaque tab keys and handles corrupt, duplicate and excessive entries',()=>{
  const examples=Array.from({length:102},()=>crypto.randomUUID());
  for (const raw of [null, 'broken','null','{}','"text"','[null,3,"text"]'])
    assert.equal(pendingKeys(raw).size,0);
  const key=examples[0];
  assert.deepEqual([...pendingKeys(JSON.stringify([key,'not a message ID',key]))],[key]);
  assert.deepEqual([...pendingKeys(JSON.stringify(examples))],examples.slice(-100));
});
test('a status miss, wrong author or unrelated result cannot discharge an outstanding receipt',()=>{
  const reply={found:true,clientMsgId:'id',message:item(5,{clientMsgId:'id'})};
  assert.ok(confirmedReceipt(reply,'id','2'));
  for (const other of [{found:false},{message:null},{clientMsgId:'no'},
      {message:item(5,{clientMsgId:'id',fromId:'1'})},{message:item(5)},{message:item(0,{clientMsgId:'id'})}])
    assert.ok(!confirmedReceipt({...reply,...other},'id','2'));
});

test('rejoining a group invalidates the old window even without intervening messages',()=>{
  const r = new Timeline('2',true,'1');
  r.membershipId='12';
  r.floor=88;
  const newest = {groupId:2,membershipId:'12',visibleAfterMsgId:88};
  assert.equal(r.belongsTo(newest),true);
  assert.equal(r.belongsTo({...newest,membershipId:'9'}),false);
  assert.equal(r.belongsTo({...newest,visibleAfterMsgId:77}),false);
  assert.throws(()=>r.merge(item(88,{msgType:'GROUP_CHAT',toId:'2'})));
  assert.throws(()=>r.ingest(page([item(80,{msgType:'GROUP_CHAT',toId:'2'})],false,{group:true}),'older'));
  r.merge(item(89,{msgType:'GROUP_CHAT',toId:'2'}));
  assert.deepEqual(r.entries.map(m=>m.msgId),[89]);
});

test('roster change pushes cannot discharge a member operation request',()=>{
  const events=[];
  const w = new Wire((kind,data)=>events.push([kind,data]),()=>{});
  const change={groupId:'2',revision:'52',membershipChanged:true};
  w.process({type:'GROUP_CHANGED',content:JSON.stringify(change)});
  assert.deepEqual(events,[['GROUP_CHANGED',change]]);
});

const backlog = n=>({afterMsgId,beforeMsgId})=>{
  const start = afterMsgId == null ? Math.max(0,(beforeMsgId ?? n+1)-41) : afterMsgId;
  const end = Math.min(n,start+40,(beforeMsgId ?? n+1)-1);
  const messages = Array.from({length:end-start},(_,i)=>item(start+i+1));
  return page(messages,afterMsgId==null ? start>0 : end<n,{firstUnreadId:1});
};
test('a long gap has bounded forward work and cannot advance a read without the tail',async()=>{
  const r=fresh();
  let queries=0;
  const fetchPage = cursor=>{ queries++; return backlog(517)(cursor); };
  await r.sync(fetchPage);
  assert.equal(queries,5);
  assert.equal(r.saved.size,160);
  assert.equal(r.through,160);
  assert.equal(r.readCandidate,0);
  assert.equal(r.newer,true);
  r.merge(item(518));
  assert.equal(r.saved.has(518),false);
  await r.sync(fetchPage);
  assert.equal(queries,5);
  for (const end of [320,480,518]) {
    await r.sync(backlog(518),0,()=>{},'next');
    assert.equal(r.readCandidate,end===518?518:0);
    assert.equal(r.entries.length,240);
    assert.deepEqual(r.entries.map(m=>m.msgId),Array.from({length:240},(_,i)=>end-239+i));
  }
  assert.equal(r.newer,false);
});
test('reverse pagination, an incoming ACK and explicit latest keep cursor and pending records separate',async()=>{
  const r=fresh();
  await r.sync(backlog(10000),0,()=>{},'latest');
  assert.equal(r.readCandidate,10000);
  for (let n=0;n<6;n++) r.ingest(backlog(10000)({beforeMsgId:r.oldest}),'older');
  assert.equal(r.oldest,9721);
  assert.equal(r.entries.at(-1).msgId,9960);
  assert.equal(r.newer,true);
  assert.equal(r.readCandidate,0);
  const send=r.submit('稍后见');
  assert(r.acknowledge({peerId:'2',group:false,clientMsgId:send.clientMsgId,msgId:10001,timestamp:1}));
  assert.equal(r.outgoing.size,0);
  assert.equal(r.saved.has(10001),false);
  await assert.rejects(r.sync(async()=>{ throw Error('offline'); },0,()=>{},'latest'));
  assert.equal(r.oldest,9721);
  assert.equal(r.readCandidate,0);
  await r.sync(backlog(10001),0,()=>{},'latest');
  assert.equal(r.newer,false);
  assert.equal(r.readCandidate,10001);
  assert.equal(r.saved.size,40);
  assert.throws(()=>r.ingest(backlog(10001)({beforeMsgId:10002}),'older'));
});
test('an account switch aborts a partially loaded long backlog at the next boundary',async()=>{
  const r=fresh();
  let count=0;
  await r.sync(cursor=>{
    if (++count===3) r.aborted=true;
    return backlog(501)(cursor);
  });
  assert.equal(count,3);
  assert.equal(r.readCandidate,0);
  assert.equal(r.saved.size,40);
});
