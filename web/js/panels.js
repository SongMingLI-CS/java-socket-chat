import {el,button,icon,iconButton,avatar,avatarCount,time} from './view.js';
import {keyFor,unique} from './model.js';

export function installPanels(ctx) {
  const {$,state,api,toast,openRoom,renderList,refresh,logout,changePreference,saved,loadOlder,renderThread} = ctx;
  const dialog = $('modal'), floating = $('floating'), drawer = $('drawer');
  const closeFloat = () => { floating.hidden = true; floating.replaceChildren(); };
  function hideDrawer() {
    if (drawer.hidden) return;
    const pin = ctx.nearBottom();
    // The same live region is used inside an open drawer, then restored.
    if (drawer.contains($('toast'))) document.body.append($('toast'));
    drawer.hidden = true;
    drawer.replaceChildren();
    if (pin) ctx.bottom();
  }
  function close() {
    closeFloat();
    hideDrawer();
    drawer.replaceChildren();
    if (dialog.open) dialog.close();
    dialog.replaceChildren();
  }
  function modal(title) {
    close();
    const top = el('div','modalTop');
    top.append(el('h2','',title),iconButton('关闭',close,'close'));
    top.firstChild.id = 'modalTitle';
    const body = el('div','modalBody');
    dialog.append(top,body);
    dialog.showModal();
    return body;
  }
  function aside(title) {
    close();
    const top = el('div','modalTop');
    top.append(el('h2','',title),iconButton('收起',close,'close'));
    const body = el('div','modalBody scroll');
    drawer.replaceChildren(top,body,$('toast'));
    const pin = ctx.nearBottom();
    drawer.hidden = false;
    if (pin) ctx.bottom();
    return body;
  }
  function pop(at,children,cls = '') {
    closeFloat();
    floating.className = cls;
    floating.replaceChildren(...children);
    floating.hidden = false;
    const ref = at.currentTarget?.getBoundingClientRect() || at.getBoundingClientRect();
    const x = at.type==='contextmenu' ? at.clientX : ref.left;
    const y = at.type==='contextmenu' ? at.clientY : ref.bottom+6;
    floating.style.left = Math.max(8,Math.min(innerWidth-floating.offsetWidth-8,x))+'px';
    floating.style.top = Math.max(8, y+floating.offsetHeight < innerHeight-8 ? y :
      Math.min(innerHeight-floating.offsetHeight-8,(at.type==='contextmenu'?y:ref.top)-floating.offsetHeight-6))+'px';
  }
  function field(label, value, placeholder, max) {
    const box = el('label','field',label);
    const input = el('input');
    input.value = value || '';
    input.placeholder = placeholder;
    input.maxLength = max;
    box.append(input);
    return box;
  }
  function task(label, action, cls = 'primary', symbol) {
    const b = button(label,async event => {
      event.preventDefault();
      b.disabled = true;
      const account = state();
      try { await action(); }
      catch (error) {
        if (account !== state()) return;
        if (dialog.open) {
          let warning = dialog.querySelector('.dialogError');
          if (!warning) { warning = el('p','dialogError'); dialog.append(warning); }
          warning.textContent = error.message;
        } else toast(error.message);
      } finally { b.disabled = false; }
    },symbol,cls);
    return b;
  }
  function choice(text,enabled,callback) {
    const box = el('label','choice');
    const toggle = el('input');
    toggle.type = 'checkbox';
    toggle.checked = !!enabled;
    toggle.onchange = async () => {
      toggle.disabled = true;
      try { await callback(toggle.checked); }
      catch (e) { toggle.checked = !toggle.checked; toast(e.message); }
      finally { toggle.disabled = false; }
    };
    box.append(el('span','',text),toggle);
    return box;
  }
  function confirm(title,explanation,label,action) {
    const body = modal(title);
    body.append(el('p','explain',explanation),task(label,action,'primary danger full'));
  }
  function summaryRow(person, detail, group = false) {
    const row = el('div','person');
    const text = el('div','personLabel');
    text.append(el('strong','cut',person.nickname || person.name || person.peerName || person.qqId),
      el('span','cut',detail || ''));
    row.append(avatar(person,'',group),text);
    return row;
  }
  const all = () => refresh('friends','requests','groups','conversations');

  function card(person,id) {
    if (id === state().me.qqId) return profile();
    const contact = state().friends.find(u=>u.qqId === id);
    const details = contact || person;
    const name = details.nickname || details.peerName || id;
    const body = modal('个人资料');
    const heading = el('div','preview');
    heading.append(avatar(details,'large'),el('h2','cardName',name),el('span','','账号  '+id));
    if (details.signature) heading.append(el('p','cardSignature',details.signature));
    body.append(heading);
    if (contact || !state().friendsOnly) body.append(button('发消息',()=>openRoom(id),'chat','primary full'));
    if (!contact) body.append(button('添加好友',()=>apply({qqId:id,nickname:name,avatarUrl:details.avatarUrl}),'add','light full'));
  }
  function profile() {
    const me = state().me;
    const body = modal('编辑个人资料');
    const grid = el('div','picker');
    const nickname = field('昵称',me.nickname,'昵称',50);
    const signature = field('个性签名',me.signature,'写下此刻的心情',255);
    const face = el('div','preview');
    let avatarUrl = me.avatarUrl;
    function update() {
      face.replaceChildren(avatar({...me,avatarUrl},'large'),el('span','', '账号  '+me.qqId));
      [...grid.children].forEach((node,i)=>node.classList.toggle('chosen',avatarUrl==='preset:'+i));
    }
    for (let i=0; i<avatarCount; i++) {
      const b = button('',()=>{avatarUrl='preset:'+i; update();});
      b.title = '头像 '+(i+1);
      b.setAttribute('aria-label',b.title);
      b.append(avatar({avatarUrl:'preset:'+i},'tiny'));
      grid.append(b);
    }
    update();
    body.append(face,grid,nickname,signature,task('保存',async()=>{
      const name = nickname.lastChild.value.trim();
      if (!name) throw Error('请输入昵称');
      const data = await api('PROFILE_UPDATE_REQ',{nickname:name,signature:signature.lastChild.value.trim(),avatarUrl});
      if (state().me !== me || !body.isConnected) return;
      Object.assign(me,{nickname:data.nickname,signature:data.signature,avatarUrl:data.avatarUrl});
      $('self').replaceChildren(avatar(me,'me'));
      close();
      renderThread(false);
      toast('个人资料已更新');
    },'primary full'));
  }
  function pending() {
    const s = state(), body = modal('核实发送结果');
    if (s.unverified.size) {
      if (s.restrictedReceipts.size) body.append(el('p','explain',
        '其中 '+s.restrictedReceipts.size+' 条因群权限变化无法查询。请勿重复发送，确认后可手动清除提醒。'));
      body.append(el('p','explain','有 '+s.unverified.size+' 条消息尚未核实。页面只保留发送编号，核实过程不会重发正文。'),
        task('再次核实',async()=>{
          await ctx.checkReceipts();
          if (!body.isConnected) return;
          if (!s.unverified.size && !s.creation && !s.change) return close();
          pending();
          if (s.unverified.size) dialog.append(el('p','dialogError','仍有记录未能确认，请稍后再试或核对聊天记录。'));
        },'light full'),
        button('我已核对聊天记录',()=>confirm('清除待核实提醒','仅清除本页的发送编号，已保存的聊天记录不受影响。','清除提醒',()=>{
          s.unverified.clear();
          s.restrictedReceipts.clear();
          ctx.saveReceiptKeys();
          close();
        }),null,'action'));
    }
    if (s.change && !s.change.sending) {
      body.append(el('p','explain','有一次群成员操作尚未确认。可以查询原编号，不会重复邀请或移除。'),
        task('核实成员操作',ctx.verifyChange,'primary full'),
        button('我已核对群成员',()=>confirm('清除成员操作提醒','请确认已核对群聊和成员名单。','清除提醒',()=>{
          ctx.rememberChange(null);
          close();
        }),null,'action'));
    }
    if (s.creation && !s.creation.sending) {
      body.append(el('p','explain','上次建群没有收到确认。先查询群列表，避免重复邀请。'),
        task('核实建群结果',ctx.verifyGroup,'primary full'),
        button('重新填写原名单',createGroup,null,'action'),
        button('我已核对群列表',()=>confirm('清除建群提醒','清除后再次创建将使用新编号。请先在群列表中确认结果。','清除提醒',()=>{
          ctx.rememberGroup(null);
          close();
        }),null,'action'));
    }
  }
  $('pendingNotice').onclick = pending;
  function settings() {
    const body = modal('设置');
    const s = state();
    const profileLink = summaryRow(s.me,'账号  '+s.me.qqId);
    profileLink.append(iconButton('编辑资料',profile,'write'));
    body.append(profileLink,
      choice('按 Enter 发送消息',s.enter,value=>{
        s.enter = value;
        saved.set('send',value?'enter':'ctrl');
        $('editor').dispatchEvent(new Event('input'));
      }),
      button('已隐藏的会话（'+s.hidden.length+'）',hidden,'hide','action'),
      button('重新同步',()=>{ close(); if(s.ready) all(); else ctx.reconnect(); },'history','action'),
      button('退出登录',()=>confirm('退出登录','将清除本页草稿和登录状态，并请求撤销这个账号的全部记住登录。','确认退出',logout),'logout','action dangerText'));
  }
  function hidden() {
    const body = modal('已隐藏的会话');
    if (!state().hidden.length) body.append(el('p','explain','没有已隐藏的会话'));
    for (const v of state().hidden) {
      const row = summaryRow(v,v.group?'群聊':'私聊',v.group);
      row.append(task('恢复',async()=>{
        await changePreference(v,'unhide');
        row.remove();
        if (!body.children.length) close();
        toast('已恢复到消息列表');
      },'light'));
      body.append(row);
    }
  }

  function search(query = '') {
    const body = modal('添加好友');
    const input = el('input');
    input.type = 'search';
    input.maxLength = 50;
    input.placeholder = '搜索账号或昵称';
    input.setAttribute('aria-label','搜索账号或昵称');
    input.value = typeof query === 'string' ? query : '';
    const bar = el('div','searchPeople');
    const results = el('div','results');
    let ticket = 0;
    async function go() {
      const keyword = input.value.trim();
      if (!keyword) throw Error('请输入账号或昵称');
      const serial = ++ticket;
      const response = await api('USER_SEARCH_REQ',{keyword,limit:40});
      if (serial !== ticket || !body.isConnected) return;
      results.replaceChildren();
      for (const person of response.users) {
        const row = summaryRow(person,person.qqId+'  '+(person.signature || ''));
        const waiting = state().sent.some(x=>x.status===0 && x.toId===person.qqId);
        if (person.isSelf || waiting) row.append(el('small','',person.isSelf?'我':'已申请'));
        else if (person.isFriend) row.append(button('发消息',()=>openRoom(person.qqId),null,'light'));
        else row.append(button('添加',()=>apply(person),null,'light'));
        results.append(row);
      }
      if (!results.children.length) results.append(el('p','explain','没有找到匹配的用户'));
      dialog.querySelector('.dialogError')?.remove();
    }
    const searchBtn = task('搜索',go);
    input.onkeydown = e => { if (e.key==='Enter' && !e.isComposing) searchBtn.click(); };
    bar.append(input,searchBtn);
    body.append(bar,results);
    input.focus();
    if (input.value) searchBtn.click();
  }
  function apply(user) {
    const body = modal('发送好友申请');
    const note = field('验证消息','你好，我是'+state().me.nickname,'给对方留句话',120);
    body.append(summaryRow(user,user.qqId),note,task('发送申请',async()=>{
      await api('FRIEND_ADD_REQ',{qqId:user.qqId,message:note.lastChild.value});
      if (!body.isConnected) return;
      all();
      close();
      toast('申请已发送');
    },'primary full'));
  }

  async function requests() {
    const body = modal('新的朋友');
    body.append(el('p','explain','正在加载…'));
    try {
      const data = await api('FRIEND_REQ_LIST');
      if (!body.isConnected) return;
      body.replaceChildren();
      for (const [name,items] of [['收到的申请',data.received],['发出的申请',data.sent]]) {
        body.append(el('h3','category',name));
        if (!items.length) body.append(el('p','muted','暂无申请'));
        if (items.length >= 100) body.append(el('p','muted','显示最近 100 条，待处理申请优先'));
        for (const v of items) {
          const row = summaryRow({qqId:v.peerId,nickname:v.peerNickname},v.note || v.peerId);
          row.title = v.peerId+' · '+(v.note||'');
          const decide = async accept => {
            const result = await api('FRIEND_REQ_HANDLE',{requestId:v.id,accept});
            if (!body.isConnected) return;
            all();
            close();
            toast(accept && result.friends ? '已成为好友' : '申请已处理');
          };
          if (v.status===0 && v.inbound) row.append(task('拒绝',()=>decide(false),'plain'),task('同意',()=>decide(true),'light'));
          else row.append(el('small','',v.statusText));
          body.append(row);
        }
      }
    } catch (e) { if (body.isConnected) body.replaceChildren(el('p','explain',e.message),button('重试',requests,null,'light')); }
  }
  function createGroup() {
    const body = modal('创建群聊');
    const name = field('群名称','','给群聊取个名字',50);
    const heading = el('h3','category','选择好友  0 / 50');
    const selected = new Set();
    const list = el('div','members'), chips = el('div','inviteSummary');
    const filter = el('input','inviteSearch');
    filter.type = 'search';
    filter.placeholder = '搜索好友昵称或账号';
    filter.setAttribute('aria-label',filter.placeholder);
    const invites = new Map();
    const empty = el('p','explain','没有匹配的好友');
    empty.hidden = true;
    filter.oninput = () => {
      const q = filter.value.trim().toLowerCase();
      for (const {label,user} of invites.values())
        label.hidden = ![user.nickname,user.qqId].some(v=>v.toLowerCase().includes(q));
      empty.hidden = !!list.querySelector('.memberCheck:not([hidden])');
    };
    function selection() {
      heading.textContent = '选择好友  '+selected.size+' / 50';
      chips.replaceChildren();
      for (const id of selected) {
        const {check,user} = invites.get(id);
        const remove = button('',()=>check.click());
        remove.setAttribute('aria-label','移除'+user.nickname);
        remove.append(el('span','cut',user.nickname),icon('close'));
        chips.append(remove);
      }
    }
    const owner = state();
    if (owner.creation) body.append(el('p','explain','本次沿用上次的建群编号。请填入原群名和名单，或先返回列表核实建群结果。'));
    let tag = owner.creation?.key || unique();
    for (const user of state().friends) {
      const label = el('label','memberCheck');
      const check = el('input');
      check.type='checkbox';
      check.onchange = () => {
        if (check.checked && selected.size === 50) { check.checked = false; return; }
        if (check.checked) selected.add(user.qqId);
        else selected.delete(user.qqId);
        selection();
      };
      label.append(check,avatar(user,'tiny'),el('span','cut',user.nickname),el('small','',user.qqId));
      list.append(label);
      invites.set(user.qqId,{label,check,user});
    }
    filter.hidden = !invites.size;
    if (!list.children.length) list.append(el('p','explain','先添加一位好友，再一起建群吧'),button('添加好友',()=>search(),null,'light'));
    body.append(name,filter,heading,chips,list,empty,task('创建',async()=>{
      const title = name.lastChild.value.trim();
      if (!title || !selected.size) throw Error('填写群名称，并选择至少一位好友');
      const proposal = {name:title,members:[...selected].sort()};
      if (owner.creation?.sending) throw Error('正在等待上次建群的结果');
      const retained = !!owner.creation;
      const operation = {key:tag,sending:true};
      ctx.rememberGroup(operation);
      let data;
      try { data = await api('GROUP_CREATE_REQ',proposal,tag); }
      catch (error) {
        if (state() === owner && owner.creation === operation) {
          const uncertain = ['UNKNOWN','SERVICE_UNAVAILABLE','INTERNAL_ERROR','CONFLICT'].includes(error.code);
          ctx.rememberGroup(uncertain || retained ? {key:tag} : null);
          if (!owner.creation) tag = unique();
        }
        throw error;
      }
      if (state() !== owner || owner.creation !== operation) return;
      ctx.rememberGroup({key:tag});
      const expected = [...proposal.members,state().me.qqId].sort();
      if (!data.replayed && JSON.stringify(data.members.sort())!==JSON.stringify(expected)) throw Error('成员名单不一致，请刷新群列表核对');
      ctx.rememberGroup(null);
      if (!body.isConnected) { all(); toast('群聊已创建，可在联系人中查看'); return; }
      state().membership++;
      state().failed.delete('groups');
      state().groups = state().groups.filter(g=>String(g.groupId)!==String(data.groupId));
      state().groups.push({...data,ownerId:state().me.qqId,isOwner:true});
      refresh('groups');
      openRoom(data.groupId,true);
    },'primary full'));
    name.lastChild.focus();
  }
  const actions = v => [
    [v.pinned?'取消置顶':'置顶聊天',v.pinned?'unpin':'pin','pin'],
    [v.muted?'取消免打扰':'消息免打扰',v.muted?'unmute':'mute',v.muted?'bell':'mute'],
    ['隐藏会话','hide','hide']
  ];
  function menu(v,event) {
    pop(event,actions(v).map(([label,action,symbol])=>task(label,async()=>{
      closeFloat();
      await changePreference(v,action);
    },'action',symbol)));
  }
  function detail() {
    const s = state(), r = s.room;
    if (!r) return;
    const item = s.conversations.find(v=>keyFor(v.peerId,v.group)===r.key);
    const person = r.group ? s.groups.find(g=>String(g.groupId)===r.id) :
      s.friends.find(f=>f.qqId===r.id);
    const data = person || item || {peerId:r.id,peerName:r.id};
    const body = aside(r.group?'群聊资料':'聊天设置');
    body.append(summaryRow(data,(r.group?'群号  ':'账号  ')+r.id,r.group));
    if (person?.signature) body.append(el('p','explain',person.signature));
    if (r.group) body.append(button('群成员  '+(person?.memberCount || r.members.size),members,'users','action'));
    if (item) {
      body.append(choice('置顶聊天',item.pinned,value=>changePreference(item,value?'pin':'unpin')),
        choice('消息免打扰',item.muted,value=>changePreference(item,value?'mute':'unmute')),
        task('隐藏会话',async()=>{await changePreference(item,'hide');close();},'action','hide'));
    }
    body.append(button('聊天记录',history,'history','action'));
    if (!r.group && person) body.append(button('删除好友',()=>confirm('删除好友','将从双方的联系人中移除，聊天记录会保留。','确认删除',async()=>{
      await api('FRIEND_REMOVE_REQ',{qqId:r.id});
      if (state()!==s) return;
      s.friends = s.friends.filter(v=>v.qqId!==r.id);
      ctx.updateComposer();
      all();
      close();
      toast('已删除好友');
    }),null,'action dangerText'));
    if (!r.group && !person) body.append(button('添加好友',()=>apply({qqId:r.id,nickname:data.peerName}),'add','action'));
  }
  function requestChange(r, roster, action, target) {
    const account = state(), me = account.me.qqId;
    const team = account.groups.find(v=>String(v.groupId)===r.id);
    if (!team || r.aborted || account.room!==r) return;
    if (account.change) return account.change.sending ? toast('正在确认成员变更') : pending();
    const adding = action==='invite', leaving = action==='leave';
    const title = adding ? '邀请好友进群' : leaving ? '退出群聊' : '移出群聊';
    const body = modal(title);
    const who = target.nickname || target.qqId;
    const text = adding ? '邀请 '+who+' 加入「'+team.name+'」？对方只能查看本次加入后的消息。' :
      leaving ? '退出「'+team.name+'」后将无法查看聊天记录。再次加入时，只能查看新消息。' :
        '将 '+who+' 移出「'+team.name+'」？对方将无法继续访问这个群的聊天记录。';
    body.append(summaryRow(target,target.qqId),el('p','explain',text));
    const actions = el('div','changeActions');
    actions.append(button('取消',members,null,'plain'),task(adding?'确认邀请':leaving?'确认退群':'确认移出',async()=>{
      if (state()!==account || r.aborted || account.room!==r || account.change) return;
      const key = unique();
      ctx.rememberChange({key,sending:true});
      let result;
      try {
        result = await api('GROUP_CHANGE_REQ',{groupId:r.id,revision:roster.revision,action,qqId:target.qqId},key);
        if (result.groupId!==r.id || !result.revision) throw Error('成员操作需要核实');
      } catch (error) {
        if (state()!==account) return;
        const uncertain = !error.code || ['UNKNOWN','SERVICE_UNAVAILABLE','INTERNAL_ERROR'].includes(error.code);
        ctx.rememberChange(uncertain ? {key} : null);
        all();
        if (!body.isConnected) return;
        if (uncertain) return pending();
        if (error.code==='FORBIDDEN') return ctx.roomError(r,error);
        if (error.code==='CONFLICT' || error.code==='FRIEND_REQUIRED') {
          await members();
          toast(error.message);
          return;
        }
        throw error;
      }
      if (state()!==account) return;
      ctx.rememberChange(null);
      const current = body.isConnected && state().room===r && !r.aborted;
      if (current) close();
      ctx.memberChanged(r.id,leaving);
      if (current && !leaving) await members();
      toast(adding ? '已邀请 '+who+' 加入群聊' : leaving ? '已退出群聊' : '已将 '+who+' 移出群聊');
    },adding?'primary':'primary danger'));
    body.append(actions);
  }

  function invite(r,roster) {
    const body = modal('邀请好友');
    const filter = el('input');
    filter.type = 'search';
    filter.placeholder = '搜索好友昵称或账号';
    filter.setAttribute('aria-label',filter.placeholder);
    const list = el('div','inviteList scroll');
    const present = new Set(roster.members.map(v=>v.qqId));
    const candidates = state().friends.filter(v=>!present.has(v.qqId));
    function render() {
      const key = filter.value.trim().toLowerCase();
      list.replaceChildren();
      for (const user of candidates) {
        if (![user.qqId,user.nickname].some(v=>String(v).toLowerCase().includes(key))) continue;
        const row = summaryRow(user,user.qqId);
        row.append(button('邀请',()=>requestChange(r,roster,'invite',user),null,'light'));
        list.append(row);
      }
      if (!list.children.length) list.append(el('p','blank',key?'没有匹配的好友':'当前没有可邀请的好友'));
    }
    filter.oninput = render;
    body.append(el('p','explain','新成员只能看到本次入群后的消息。'),filter,list);
    render();
    if (matchMedia('(min-width:761px)').matches) filter.focus();
  }

  async function members() {
    const r = state().room;
    if (!r?.group || r.aborted) return;
    const body = aside('群成员');
    body.classList.add('roster');
    const loading = el('p','explain','正在同步成员…');
    body.append(loading);
    try {
      const data = await api('GROUP_MEMBERS_REQ',{groupId:r.id});
      if (!body.isConnected || state().room!==r || r.aborted) return;
      if (data.membershipId!==r.membershipId) return ctx.memberChanged(r.id,true);
      const s = state(), me = s.me.qqId, owner = me===data.ownerId;
      r.members = new Map(data.members.map(v=>[v.qqId,v]));
      const heading = el('div','rosterHead');
      heading.append(el('span','',data.members.length+' 位成员 · '+data.members.filter(v=>v.online).length+' 人在线'));
      if (owner) {
        const full = data.members.length>=data.capacity;
        const add = button(full?'群已满':'邀请好友',()=>invite(r,data),full?null:'plus','light');
        add.disabled = full;
        heading.append(add);
      }
      body.replaceChildren(heading);
      const team = s.groups.find(v=>String(v.groupId)===r.id);
      if (team) team.memberCount = data.members.length;
      if (r.membershipId!=='0') body.append(el('p','rosterHint','你可以查看本次入群后的消息'));
      const filter = el('input');
      if (data.members.length>6) {
        filter.type = 'search';
        filter.placeholder = '搜索群成员';
        filter.setAttribute('aria-label',filter.placeholder);
        body.append(filter);
      }
      const list = el('div','rosterList');
      body.append(list);
      const rows = [];
      for (const v of data.members) {
        const row = summaryRow(v,v.qqId+' · '+(v.online?'在线':'离线'));
        row.dataset.person = v.qqId;
        const profile = button('',()=>card(v,v.qqId),null,'rosterIdentity');
        profile.append(...row.childNodes);
        row.append(profile);
        if (v.qqId===data.ownerId) row.append(el('small','roleBadge','群主'));
        else if (v.qqId===me) row.append(el('small','','我'));
        if (v.qqId!==me) {
          const allow = !s.friendsOnly || s.friends.some(u=>u.qqId===v.qqId);
          row.append(allow ? iconButton('给'+v.nickname+'发消息',()=>openRoom(v.qqId),'chat') :
            iconButton('添加'+v.nickname+'为好友',()=>apply(v),'add'));
          if (owner) {
            const remove = button('移出',()=>requestChange(r,data,'remove',v),null,'removePerson');
            remove.setAttribute('aria-label','将'+v.nickname+'移出群聊');
            row.append(remove);
          }
        }
        rows.push([row,(v.nickname+' '+v.qqId).toLowerCase()]);
        list.append(row);
      }
      const none = el('p','blank','没有匹配的成员');
      none.hidden = true;
      list.append(none);
      filter.oninput = () => {
        for (const [row,label] of rows) row.hidden = !label.includes(filter.value.trim().toLowerCase());
        none.hidden = rows.some(([row])=>!row.hidden);
      };
      if (!owner) body.append(button('退出群聊',()=>requestChange(r,data,'leave',s.me),'logout','action dangerText leave'));
    } catch (e) {
      if (!r.aborted && state().rooms.get(r.key) === r) ctx.roomError(r,e);
    }
  }
  function history() {
    const r = state().room;
    const body = aside('聊天记录');
    const query = el('input');
    query.type = 'search';
    query.placeholder = '搜索已加载的消息';
    query.setAttribute('aria-label','搜索聊天记录');
    const results = el('div','results');
    const older = task('载入更早记录',async()=>{await loadOlder(); filter();},'light full');
    function filter() {
      if (r !== state().room) return;
      results.replaceChildren();
      older.hidden = !r.older;
      for (const m of r.entries.reverse()) {
        if (!m.msgId || !m.content.toLowerCase().includes(query.value.trim().toLowerCase())) continue;
        const row = button('',()=>{
          close();
          const target = $('messages').querySelector('[data-id="'+m.msgId+'"]');
          if (target) {
            target.scrollIntoView({block:'center'});
            target.classList.add('flash');
            setTimeout(()=>target.classList.remove('flash'),1800);
          }
        },null,'match');
        const u = r.members.get(m.fromId) || state().friends.find(f=>f.qqId===m.fromId);
        row.append(el('small','', (m.fromId===state().me.qqId?'我':u?.nickname||m.fromId)+'  '+time(m.timestamp,true)),el('p','',m.content));
        results.append(row);
      }
      if (!results.children.length) results.append(el('p','explain','已加载的消息中没有匹配项'));
    }
    query.oninput = filter;
    body.append(query,results,older);
    filter();
    query.focus();
  }
  function quote(msg) {
    const r = state().room;
    if (!r) return;
    const sender = r.members.get(msg.fromId) || state().friends.find(v=>v.qqId===msg.fromId);
    const name = msg.fromId === state().me.qqId ? state().me.nickname : sender?.nickname || msg.fromId;
    r.quote = '「'+name+'：'+[...msg.content].slice(0,80).join('').replace(/\s+/g,' ')+'」\n';
    $('editor').dispatchEvent(new Event('input'));
    $('editor').focus();
    closeFloat();
  }
  function messageMenu(msg,e) {
    pop(e,[task('复制',async()=>{ await navigator.clipboard.writeText(msg.content); closeFloat(); toast('已复制'); },'action','copy'),
      button('引用',()=>quote(msg),'quote','action')]);
  }
  $('emoji').onclick = e => {
    if (!floating.hidden && floating.className==='emojiGrid') return closeFloat();
    const emojis = '😀 😁 😂 🤣 😊 😇 🙂 🙃 😉 😍 🥰 😘 😎 🥳 😏 🫡 🤔 🧐 😴 😭 🥺 😤 😅 😮 👍 👏 🙌 🤝 🫶 👋 💪 🙏 ❤️ 💙 ✨ 🎉 🎁 🌷 ☀️ 🌙 🐱 🐶 🐼 🐳 ☕ 🍕 🍰 🍉';
    pop(e,emojis.split(' ').map(value=>button(value,()=>{
      const edit = $('editor');
      edit.setRangeText(value,edit.selectionStart,edit.selectionEnd,'end');
      edit.dispatchEvent(new Event('input'));
      edit.focus();
      closeFloat();
    })), 'emojiGrid');
  };
  $('plus').onclick = event => pop(event,[
    button('添加好友',()=>search(),'add','action'),button('创建群聊',createGroup,'users','action'),
    button('新的朋友',requests,'bell','action')
  ]);
  $('first').onclick = () => search();
  $('self').onclick = profile;
  $('settings').onclick = settings;
  $('people').onclick = members;
  $('title').onclick = $('detail').onclick = detail;
  $('find').onclick = $('history').onclick = history;
  document.addEventListener('pointerdown',e=>{
    if (!floating.contains(e.target) && !$('emoji').contains(e.target)) closeFloat();
    if (!drawer.hidden && !drawer.contains(e.target) && !$('room').querySelector('.top').contains(e.target) &&
        !(matchMedia('(min-width:1140px)').matches && $('room').contains(e.target)))
      hideDrawer();
  });
  window.addEventListener('resize',closeFloat);
  document.addEventListener('keydown',e=>{ if (e.key==='Escape') close(); });
  dialog.addEventListener('click',e=>{ if (e.target===dialog) close(); });
  function jumpLatest(r, go) {
    confirm('回到最新消息','中间还有未展示的聊天记录。跳到最新后，本会话之前的消息将标为已读。','跳到最新并标为已读',async()=>{
      if (r !== state().room || r.aborted) return;
      close();
      await go();
    });
  }
  return {close,closeFloat,jumpLatest,menu,search,requests,hidden,quote,messageMenu,card,apply,
    reloadMembers() { if (drawer.querySelector('.roster')) members(); }};

}
