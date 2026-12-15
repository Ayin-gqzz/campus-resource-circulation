'use strict';
const $ = selector => document.querySelector(selector);
const html = value => String(value ?? '').replace(/[&<>"']/g, char => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[char]));
const campuses = {NANHU:'南湖校区', GUIZISHAN:'桂子山校区'};
const statuses = {PENDING:'待处理',ACCEPTED:'已预定',REJECTED:'已拒绝',CANCELLED:'已取消',COMPLETED:'已完成',AVAILABLE:'在架',RESERVED:'预定中',WITHDRAWN:'已下架'};
const conditions = {NEW:'全新',GOOD:'良好',FAIR:'有使用痕迹'};
const proposalStates = {PENDING:'等待确认',AGREED:'双方已同意',DECLINED:'已拒绝',WITHDRAWN:'已撤回',EXPIRED:'已失效'};
const pageInfo = {
  market:['闲置集市','南湖校区 · 桂子山校区'],
  history:['我的流转','按物品查看意向、协商和交接记录。'],
  profile:['个人页面','查看信用评分、加入时间和发布记录。'],
  notices:['消息提醒','曾申请的物品再次有货时，在这里收到提醒。']
};
let state, actorId, page='market', side='BUY', selectedTrade=null, busy=false, revision=0;
let selectedItemId = null;
let authMode = 'account';
const expanded = new Set(), drafts = new Map();
const tradeFilters = {BUY:'all', SELL:'all'};
const historyMarkup = new WeakMap();
const unconfirmedActions = new Map();
let toastTimer;
const available = inventory => inventory.quantity-inventory.reserved-inventory.completed;
const money = cents => new Intl.NumberFormat('zh-CN',{style:'currency',currency:'CNY'}).format(cents/100);
const date = value => value ? new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false}).format(new Date(value)) : '待协商';
const locationText = location => location ? `${campuses[location.campus]} · ${location.place}` : '待补充地点';
const person = id => (state.people || state.profiles).find(profile => profile.id===id)?.label ?? `同学 ${id}`;
const isOpen = trade => ['PENDING','ACCEPTED'].includes(trade.status);
const isFuture = value => Boolean(value) && Date.parse(value) > Date.now();

function toast(message) {
  $('#toast').textContent=message; $('#toast').hidden=false;
  clearTimeout(toastTimer); toastTimer=setTimeout(()=>$('#toast').hidden=true,4500);
}
async function api(path, body) {
  let response;
  let data;
  const timeout = path === '/api/transcribe' ? 45000 : path === '/api/photo-action' ? 30000 : 15000;
  try {
    response=await fetch(path,{signal:AbortSignal.timeout(timeout),credentials:'same-origin',headers:body?{'Content-Type':'application/json','X-Demo-Request':'1'}:{},method:body?'POST':'GET',body:body?JSON.stringify(body):undefined});
    data=await response.json();
  } catch(error) {
    throw new Error(path==='/api/action'||path==='/api/photo-action'?'请求未得到确认。请使用顶部“刷新”检查结果，再决定是否原样重试。':'连接暂时中断，请检查网络后重试。');
  }
  if(!response.ok){
    const error = new Error(data.error||'连接暂时中断，请稍后重试。');
    error.status = response.status;
    throw error;
  }
  return data;
}
function showLogin(message = '', mode = state?.mode === 'demo' ? 'demo' : authMode) {
  revision++;
  state = undefined;
  actorId = undefined;
  selectedTrade = null;
  selectedItemId = null;
  side = 'BUY';
  tradeFilters.BUY = tradeFilters.SELL = 'all';
  expanded.clear();
  drafts.clear();
  for (const selector of ['#items', '#market-detail', '#trade-list', '#trade-detail', '#profile-content', '#notices-content']) {
    $(selector).replaceChildren();
    historyMarkup.delete($(selector));
  }
  for (const selector of ['#search', '#category', '#campus-filter']) $(selector).value = '';
  $('#workspace').hidden = true;
  $('#login-view').hidden = false;
  $('#session-mode').hidden = true;
  $('#logout').hidden = true;
  $('#manual-refresh').hidden = true;
  if ($('#modal').open) $('#modal').close();
  selectAuthMode(mode, false);
  if (message) showAuthError(message);
}
function lock(value) {
  busy = value;
  for (const control of document.querySelectorAll('button, #actor')) {
    if (control.id !== 'close-modal') control.disabled = value || control.hasAttribute('data-unavailable');
  }
}
async function refresh(quiet=false){
  if(quiet&&(busy||$('#modal').open||document.activeElement.matches('input,textarea,select')))return;
  const stamp=++revision;
  const params=new URLSearchParams();
  if(actorId)params.set('profile',actorId);
  if($('#search').value.trim())params.set('q',$('#search').value.trim());
  if($('#category').value)params.set('category',$('#category').value);
  try{
    const data=await api('/api/state?'+params);
    if(stamp!==revision)return;
    state=data;actorId=data.actor.id;
    $('#workspace').hidden=false;$('#login-view').hidden=true;$('#logout').hidden=false;$('#manual-refresh').hidden=false;
    $('#load-error').hidden=true;
    if (data.mode === 'account') authMode = 'account';
    $('#session-mode').textContent = data.mode === 'demo' ? '课堂演示' : '个人账号';
    $('#session-mode').hidden = false;
    render();$('#sync-state').textContent='已同步 · '+date(state.serverTime)+' 北京时间';
    return true;
  }catch(error){
    if(stamp!==revision)return;
    if (error.status === 401) showLogin(error.message);
    else if(state){$('#load-error').textContent=error.message;$('#load-error').hidden=false;$('#sync-state').textContent='连接暂时中断';}
    else showAuthError(error.message);
  }
}
async function mutate(payload,success='已保存', beforeRefresh = null){
  if(busy)return false;
  const request = {...payload,profileId:actorId};
  const key = JSON.stringify(request);
  const now = Date.now();
  for (const [value, pending] of unconfirmedActions) {
    if (pending.expiresAt <= now) unconfirmedActions.delete(value);
  }
  let pending = unconfirmedActions.get(key);
  if (!pending) {
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    pending = {id:Array.from(bytes, byte=>byte.toString(16).padStart(2,'0')).join(''),expiresAt:now+86_400_000};
    unconfirmedActions.set(key, pending);
  }
  lock(true);
  try {
    await api(payload.photos ? '/api/photo-action' : '/api/action',{...request,requestId:pending.id});
    unconfirmedActions.delete(key);
    if (beforeRefresh) beforeRefresh();
    await refresh();
    toast(success);
    return true;
  } catch(error) {
    if (error.status === 401) {
      showLogin(error.message);
      return false;
    }
    if (error.status >= 400 && error.status < 500 && error.status !== 429) unconfirmedActions.delete(key);
    const field=$('#modal-form-error');
    if($('#modal').open&&field)field.textContent=error.message;else toast(error.message);
    return false;
  }
  finally{lock(false);}
}
function showPage(next){
  page=next;
  $('.page-heading').dataset.section=page;
  document.querySelectorAll('.page').forEach(element=>element.hidden=element.id!=='page-'+page);
  document.querySelectorAll('.nav-button').forEach(button => {
    const current = button.dataset.page === page;
    button.classList.toggle('active', current);
    if (current) button.setAttribute('aria-current', 'page');
    else button.removeAttribute('aria-current');
  });
  const [title, description] = pageInfo[page];
  $('#page-title').textContent = title;
  $('#page-description').textContent = description;
  if(state)render();
}
function render(){
  const chosenCategory=$('#category').value;
  const demo = state.mode === 'demo';
  $('#actor-label').hidden = !demo;
  $('#actor').hidden = !demo;
  $('#identity-help').hidden = !demo;
  $('#account-name').hidden = demo;
  $('#account-name').textContent = demo ? '' : state.actor.label;
  $('#actor').innerHTML=state.profiles.map(profile=>`<option value="${profile.id}" ${profile.id===actorId?'selected':''}>${html(profile.label)}</option>`).join('');
  $('#category').innerHTML='<option value="">所有分类</option>'+state.categories.map(category=>`<option value="${category.id}" ${String(category.id)===chosenCategory?'selected':''}>${html(category.name)}</option>`).join('');
  $('#identity-credit').textContent=state.credit.count?`信用 ${state.credit.average.toFixed(1)} / 5 · ${state.credit.count} 条评价`:'暂无评分 · 等待第一次流转';
  const unread=state.notices.filter(notice=>!notice.readAt).length;
  $('#notice-count').textContent=unread;
  renderMarket();renderHistory();renderProfile();renderNotices();
}
function renderMarket(){
  const campus = $('#campus-filter').value;
  const visible = state.items.filter(item => !campus || item.location?.campus === campus);
  const selected = visible.find(item => item.id === selectedItemId);
  if (!selected) selectedItemId = null;
  $('#market-summary').textContent = `${visible.length} 条在架 · 共 ${visible.reduce((sum, item) => sum + available(item.inventory), 0)} 件可申请`;
  $('#items').innerHTML = visible.length ? visible.map(item => `
    <tr data-listing="${item.id}" class="${item.id === selectedItemId ? 'selected' : ''}">
      <td><button type="button" class="item-title-button" data-detail="${item.id}" aria-pressed="${item.id === selectedItemId}">${html(item.title)}</button>
        <span class="listing-caption">${html(item.category)} · 余 ${available(item.inventory)} 件 · ${item.pendingCount} 条待处理意向</span></td>
      <td><strong>${item.type === 'SALE' ? money(item.priceCents) + ' / 件' : '换物'}</strong>
        ${item.type === 'SWAP' ? '<span class="listing-caption">' + html(item.swapNote) + '</span>' : ''}</td>
      <td><strong>${html(locationText(item.location))}</strong><span class="listing-caption">${date(item.meetupAt)}${item.meetupAt && !isFuture(item.meetupAt) ? ' · 已过期' : ''}</span></td>
    </tr>`).join('') : '<tr><td colspan="3"><div class="empty">暂时没有符合条件的物品。<br>试试清除筛选，或发布你的第一件闲置。</div></td></tr>';
  renderMarketDetail(selected);
}

function renderMarketDetail(item) {
  const panel = $('#market-detail');
  if (!item) {
    panel.innerHTML = '<p class="detail-label">物品详情</p><h2>选择一件物品</h2><p class="full-description">点选物品，查看库存、交接地点和时间。</p>';
    return;
  }
  const mine = item.ownerId === actorId;
  const seller = state.sellers[item.ownerId];
  const key = item.id + '/' + (state.galleries?.[item.id] || '') + '/' + actorId;
  const previous = panel.querySelector('.item-gallery');
  panel.innerHTML = `<div class="row spread"><span class="detail-label">物品详情</span><button class="back-to-market secondary small-button" data-back-to-market>返回物品列表</button><span class="badge">${conditions[item.condition]}</span></div>
    <h2>${html(item.title)}</h2><p class="full-description">${html(item.description)}</p>
    <div class="terms"><span class="total">${item.type === 'SALE' ? money(item.priceCents) + ' / 件' : '换物'}</span>
      ${item.type === 'SWAP' ? '<span>期望交换：' + html(item.swapNote) + '</span>' : ''}
      <strong>${html(locationText(item.location))}</strong>
      ${item.building ? `<span>物品所在楼栋：${html(state.buildings[item.building].label)}（${html(item.building)}）</span>` : ''}
      <span>${date(item.meetupAt)} · 北京时间${item.meetupAt && !isFuture(item.meetupAt) ? ' · 已过期' : ''}</span>
      <span>共 ${item.inventory.quantity} 件 · 剩余 ${available(item.inventory)} 件 · 已预定 ${item.inventory.reserved} 件 · 已成交 ${item.inventory.completed} 件</span>
      <span>${item.pendingCount} 条待处理意向</span></div>
    <button class="seller-info" data-seller="${item.ownerId}" aria-haspopup="dialog">
      <span class="seller-avatar" aria-hidden="true">${html(Array.from(person(item.ownerId))[0] || '')}</span>
      <span class="seller-copy"><span class="detail-label">卖家</span><strong>${html(person(item.ownerId))}</strong>
      <small>${ratingText(seller.credit)} · 已加入 ${joinedDays(seller.joinedAt)} 天</small></span>
      <span aria-hidden="true">›</span>
    </button>
    <div class="detail-actions">
      ${mine && !item.location ? `<button class="primary" data-fill-location="${item.id}">补填交易地点</button>` : ''}
      ${mine ? `<button class="secondary" data-item="${item.id}">查看收到的意向</button>` :
        `<button class="primary" data-item="${item.id}" ${item.location ? '' : 'disabled data-unavailable'}>发起意向</button>`}
    </div>
    ${!mine && !item.location ? '<p class="caption">发布人补好地点后即可提交意向。</p>' : ''}`;
  if (previous?.dataset.key === key) panel.append(previous);
  else renderGallery(panel, item, key, mine);

}

const photoField = '<label>物品图片（最多 6 张）<input type="file" id="listing-photos" accept="image/jpeg,image/png,image/webp" multiple aria-describedby="photo-review-help"></label><p class="caption" id="photo-review-help">提交时会自动审核图片内容，请选择清晰的物品实拍图。</p>';

async function selectedPhotos() {
  const files = Array.from($('#listing-photos').files);
  if (files.length > 6) throw Error('最多可选 6 张图片');
  const photos = [];
  for (const file of files) {
    const url = URL.createObjectURL(file);
    try {
      const img = new Image();
      img.src = url;
      await img.decode();
      const scale = Math.min(1, 960 / Math.max(img.width,img.height));
      const canvas = document.createElement('canvas');
      canvas.width = Math.max(1,Math.round(img.width*scale));
      canvas.height = Math.max(1,Math.round(img.height*scale));
      const ctx = canvas.getContext('2d');
      ctx.fillStyle = '#fff'; ctx.fillRect(0,0,canvas.width,canvas.height);
      ctx.drawImage(img,0,0,canvas.width,canvas.height);
      const photo = canvas.toDataURL('image/jpeg',0.66);
      if (photo.length > 320000) throw Error('图片过大，请裁剪后重试');
      photos.push(photo);
    } finally { URL.revokeObjectURL(url); }
  }
  return photos;
}

async function renderGallery(panel,item,key,mine) {
  const gallery = document.createElement('section');
  gallery.className = 'item-gallery';
  gallery.dataset.key = key;
  gallery.innerHTML = '<div class="row spread"><h3>物品图片</h3>' +
    (mine ? '<button class="secondary small-button" type="button">编辑图片</button>' : '') +
    '</div><p class="caption" role="status"></p>';
  panel.append(gallery);
  const status = gallery.querySelector('[role=status]');
  gallery.querySelector('button')?.addEventListener('click', () => {
    formModal('更新物品图片', photoField + '<p class="caption">新选的图片将替换当前相册。</p>', '保存图片', async () => {
      const photos = await selectedPhotos();
      if (!photos.length) throw Error('请先选择图片');
      return mutate({action:'photos',itemId:item.id,photos},'图片已更新');
    });
  });
  if (!state.galleries?.[item.id]) { status.textContent='暂无实物图片'; return; }
  try {
    const photos = await api('/api/photos?item='+item.id);
    const strip = document.createElement('div');
    strip.className = 'photo-strip';
    photos.forEach((src,i) => {
      const img = document.createElement('img');
      img.src=src; img.alt=item.title+'，第 '+(i+1)+' 张';
      const zoom = document.createElement('button');
      zoom.type = 'button';
      zoom.className = 'photo-zoom';
      zoom.setAttribute('aria-label', '放大查看' + img.alt);
      zoom.append(img);
      zoom.onclick = () => openPhotoViewer(photos, item.title, i, strip);
      strip.append(zoom);
    });
    gallery.insertBefore(strip,status);
    if (photos.length < 2) return;
    const controls = document.createElement('div');
    controls.className='gallery-controls';
    controls.innerHTML='<button class="secondary small-button" aria-label="上一张图片">‹</button><span></span><button class="secondary small-button" aria-label="下一张图片">›</button>';
    gallery.append(controls);
    const [prev,next]=controls.querySelectorAll('button');
    const index=()=> Math.round(strip.scrollLeft / (strip.clientWidth || 1));
    const update=()=>{const i=index();controls.querySelector('span').textContent=(i+1)+' / '+photos.length;prev.disabled=i===0;next.disabled=i>=photos.length-1;};
    prev.onclick=()=>strip.scrollBy(-strip.clientWidth,0);
    next.onclick=()=>strip.scrollBy(strip.clientWidth,0);
    strip.addEventListener('scroll',update);
    update();
  } catch {
    status.textContent='图片加载失败。';
    const retry=document.createElement('button'); retry.className='secondary small-button'; retry.textContent='重新加载';
    retry.onclick=()=>{gallery.remove();renderGallery(panel,item,key,mine);}; gallery.append(retry);
  }
}

function openPhotoViewer(photos, title, start, preview) {
  const dialog = document.createElement('dialog');
  dialog.className = 'photo-viewer';
  dialog.setAttribute('aria-label', title + '图片全屏预览');
  dialog.innerHTML = '<header><strong></strong><button type="button" autofocus>关闭</button></header><div class="viewer-strip"></div><footer><button aria-label="上一张图片">‹</button><span role="status"></span><button aria-label="下一张图片">›</button></footer>';
  dialog.querySelector('strong').textContent = title;
  const strip = dialog.querySelector('.viewer-strip');
  photos.forEach((src, i) => {
    const img = new Image();
    img.src = src;
    img.alt = title + '，第 ' + (i + 1) + ' 张';
    strip.append(img);
  });
  const [close, prev, next] = dialog.querySelectorAll('button');
  const index = () => Math.round(strip.scrollLeft / Math.max(1, strip.clientWidth));
  const show = i => strip.scrollTo(i * strip.clientWidth, 0);
  const update = () => {
    const i = index();
    dialog.querySelector('[role=status]').textContent = (i + 1) + ' / ' + photos.length;
    prev.disabled = i === 0;
    next.disabled = i === photos.length - 1;
  };
  prev.onclick = () => show(index() - 1);
  next.onclick = () => show(index() + 1);
  close.onclick = () => dialog.close();
  let current = start;
  strip.onscroll = () => { current = index(); update(); };
  dialog.onkeydown = event => {
    if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
      event.preventDefault();
      show(index() + (event.key === 'ArrowLeft' ? -1 : 1));
    }
  };
  dialog.onclose = () => {
    dialog.remove();
    preview.scrollLeft = current * preview.clientWidth;
    preview.children[current]?.focus({preventScroll:true});
  };
  document.body.append(dialog);
  dialog.showModal();
  show(start);
  update();
}

function selectMarketItem(itemId, focusDetail = false) {
  const item = state?.items.find(candidate => candidate.id === itemId);
  if (!item) return false;
  selectedItemId = itemId;
  for (const row of document.querySelectorAll('[data-listing]')) {
    const selected = Number(row.dataset.listing) === itemId;
    row.classList.toggle('selected', selected);
    row.querySelector('[data-detail]').setAttribute('aria-pressed', String(selected));
    if (selected && focusDetail) {
      const list = $('.market-table-wrap');
      const bounds = list.getBoundingClientRect();
      const top = bounds.top + list.querySelector('thead').offsetHeight;
      const rect = row.getBoundingClientRect();
      if (rect.top < top) list.scrollTop += rect.top - top;
      else if (rect.bottom > bounds.bottom) list.scrollTop += rect.bottom - bounds.bottom;
    }
  }
  renderMarketDetail(item);
  if (focusDetail && matchMedia('(max-width: 1060px)').matches) focusAndScroll($('#market-detail'));
  return true;
}

function resetMarketFilters() {
  for (const selector of ['#search', '#category', '#campus-filter']) $(selector).value = '';
}

function attentionFor(trade) {
  const mine = trade.ownerId === actorId;
  if (isOpen(trade) && trade.proposals.some(proposal => proposal.status === 'PENDING' && proposal.proposerId !== actorId)) {
    return '待确认新条件';
  }
  if (trade.proposals.some(proposal => proposal.status === 'PENDING')) return '';
  if (mine && trade.status === 'PENDING') return '待处理意向';
  if (mine && trade.status === 'ACCEPTED' && trade.location && trade.meetupAt && !isFuture(trade.meetupAt)) return '待确认交接';
  if (trade.status === 'COMPLETED' && trade.stars === null) return '待评价';
  return '';
}

function updateHistoryRegion(element, markup) {
  if (historyMarkup.get(element) === markup) return false;
  historyMarkup.set(element, markup);
  element.innerHTML = markup;
  return true;
}

function renderHistory() {
  const bySide = {BUY:[], SELL:[]};
  for (const trade of state.history) {
    const role = trade.ownerId === actorId ? 'SELL' : 'BUY';
    bySide[role].push({trade, attention:attentionFor(trade)});
  }
  for (const [role, entries] of Object.entries(bySide)) {
    const name = role.toLowerCase();
    const tab = $(`#${name}-tab`);
    tab.classList.toggle('selected', side === role);
    tab.setAttribute('aria-pressed', String(side === role));
    const count = entries.filter(entry => entry.attention).length;
    const badge = $(`#${name}-count`);
    badge.textContent = count;
    badge.setAttribute('aria-label', `${count} 条待我处理`);
    badge.hidden = count === 0;
  }
  const entries = bySide[side];
  const filtered = {
    all:entries,
    attention:entries.filter(entry => entry.attention),
    open:entries.filter(entry => isOpen(entry.trade)),
    closed:entries.filter(entry => !isOpen(entry.trade))
  };
  const filter = tradeFilters[side];
  for (const button of $('#trade-filters').querySelectorAll('button')) {
    button.setAttribute('aria-pressed', String(filter === button.dataset.tradeFilter));
    button.querySelector('span').textContent = filtered[button.dataset.tradeFilter].length;
  }
  const groups = new Map();
  const ranked = [...filtered[filter]].sort((left, right) =>
    Number(Boolean(right.attention)) - Number(Boolean(left.attention)) || Number(isOpen(right.trade)) - Number(isOpen(left.trade)));
  for (const entry of ranked) {
    const id = entry.trade.itemId;
    if (!groups.has(id)) groups.set(id, []);
    groups.get(id).push(entry);
  }
  const trade = filtered[filter].find(entry => entry.trade.id === selectedTrade)?.trade;
  if (!trade) selectedTrade = null;
  const groupMarkup = Array.from(groups, ([id, group]) => {
    const count = group.filter(entry => entry.attention).length;
    return `<details class="trade-group" data-group="${id}">
      <summary><span class="group-title">${html(group[0].trade.itemTitle)}<span class="group-caption">${group.length} 条意向${count ? ` · ${count} 条待我处理` : ''}</span></span><span class="group-arrow" aria-hidden="true">›</span></summary>
      ${group.map(({trade, attention}) => `<button class="trade-row ${selectedTrade === trade.id ? 'selected' : ''}" data-trade="${trade.id}" aria-pressed="${selectedTrade === trade.id}">
        <span><strong>${html(person(trade.ownerId === actorId ? trade.requesterId : trade.ownerId))}</strong><small>${trade.quantity} 件 · ${date(trade.createdAt)}</small></span>
        <span class="trade-row-state"><span class="status ${trade.status}">${statuses[trade.status]}</span>${attention ? `<span class="attention-label">${attention}</span>` : ''}</span></button>`).join('')}</details>`;
  }).join('');
  const empty = filter !== 'all' ? '当前筛选下没有意向。' : side === 'BUY' ? '你还没有提交购买或换物意向。' : '你发布的物品暂时还没有收到意向。';
  const list = $('#trade-list');
  const focused = document.activeElement;
  const focusedGroup = focused.closest('[data-group]')?.dataset.group;
  if (updateHistoryRegion(list, groupMarkup || `<div class="empty">${empty}</div>`)) {
    for (const group of list.querySelectorAll('[data-group]')) group.open = expanded.has(Number(group.dataset.group));
  }
  if (focusedGroup && !focused.isConnected) {
    const group = list.querySelector(`[data-group="${focusedGroup}"]`);
    const row = focused.dataset.trade && group?.querySelector(`[data-trade="${focused.dataset.trade}"]`);
    (row || group?.querySelector('summary') || list).focus({preventScroll:true});
  }
  const detail = $('#trade-detail');
  if (!trade) {
    updateHistoryRegion(detail, '<div class="empty">选择一条意向查看沟通与交接详情。</div>');
    return;
  }
  const mine=trade.ownerId===actorId,open=isOpen(trade),peer=trade.ownerId===actorId?trade.requesterId:trade.ownerId;
  const selectedProposal=trade.proposals.find(proposal=>proposal.status==='PENDING');
  const canAccept = !selectedProposal && trade.location && isFuture(trade.meetupAt) && trade.quantity <= available(trade.inventory);
  const canComplete = !selectedProposal && trade.location && trade.meetupAt;
  const missingConditions = !trade.location ? '请先补填交易地点。' : !trade.meetupAt ? '请先协商交易时间。' : '';
  const tradeHint = selectedProposal ? '' : mine && trade.status === 'PENDING' ? missingConditions ||
    (!isFuture(trade.meetupAt) ? '交易时间已过期，请协商新时间并由对方同意。' :
      trade.quantity > available(trade.inventory) ? '剩余库存不足，等待其他预定释放后再接受。' : '') :
    mine && trade.status === 'ACCEPTED' ? missingConditions : '';
  const previous = $('#conversation');
  const preserveScroll = previous?.dataset.exchange === String(trade.id) &&
    previous.scrollHeight - previous.scrollTop - previous.clientHeight > 24;
  const previousScroll = preserveScroll ? previous.scrollTop : 0;
  updateHistoryRegion(detail, `<div class="row spread"><span class="detail-label">交接详情</span><button class="back-to-trades secondary small-button" data-back-to-trades>返回意向</button><span class="badge">${statuses[trade.status]}</span></div><h2>${html(trade.itemTitle)}</h2><button class="peer-button" data-peer="${trade.id}">与${html(person(peer))}的流转 · 查看信用与加入时间</button>
    ${tradeProgress(trade, canAccept)}
    ${currentTerms(trade)}
    ${open && selectedProposal ? pendingProposalCard(trade, selectedProposal) : ''}
    ${tradeHint ? `<p class="trade-hint">${tradeHint}</p>` : ''}
    <div class="detail-actions">
      ${open && mine && !trade.location ? `<button class="primary" data-fill-location="${trade.itemId}">补填交易地点</button>` : ''}
      ${open && !selectedProposal ? `<button class="secondary" data-negotiate="${trade.id}">协商价格 / 地点 / 时间</button>` : ''}
      ${mine && trade.status === 'PENDING' ? `<button class="primary" data-transition="ACCEPT" ${canAccept ? '' : 'disabled data-unavailable'}>接受意向</button><button class="danger-button" data-transition="REJECT">拒绝意向</button>` : ''}
      ${mine && trade.status === 'ACCEPTED' ? `<button class="primary" data-transition="COMPLETE" ${canComplete ? '' : 'disabled data-unavailable'}>确认交接完成</button>` : ''}
      ${trade.status === 'ACCEPTED' ? '<button class="secondary" data-transition="CANCEL">取消预定</button>' : !mine && trade.status === 'PENDING' ? '<button class="secondary" data-transition="WITHDRAW">撤回意向</button>' : ''}
      ${trade.status === 'COMPLETED' && trade.stars === null ? `<button class="primary" data-review="${trade.id}">评价本次流转</button>` : ''}
      ${trade.stars !== null ? `<span class="caption">你已评价 ${trade.stars} / 5</span>` : ''}
    </div>
    <section class="trade-conversation" aria-label="沟通记录">
      <div class="row spread"><h3>沟通记录</h3><span class="caption">北京时间</span></div>
      <div class="conversation" id="conversation" data-exchange="${trade.id}">${conversationEvents(trade)}</div>
      ${open ? `<form class="message-form" id="message-form"><label class="sr-only" for="message">给对方留言</label>
          <textarea id="message" rows="2" maxlength="500" required placeholder="给对方留个言…">${html(drafts.get(trade.id) || '')}</textarea>
          <div class="row spread"><span class="caption">Ctrl+Enter 发送，Enter 换行</span><button class="primary small-button" type="submit" aria-keyshortcuts="Control+Enter">发送留言</button></div>
        </form>` : '<p class="caption">本次流转已结束，沟通记录仍可查看。</p>'}
    </section><div class="history-times">发起时间：${date(trade.createdAt)}${trade.completedAt ? '<br>实际交接完成：'+date(trade.completedAt) : ''}</div>`);
  const conversation = $('#conversation');
  conversation.scrollTop = preserveScroll ? previousScroll : conversation.scrollHeight;
}

function tradeProgress(trade, readyToReserve) {
  if (['REJECTED','CANCELLED'].includes(trade.status)) return '';
  const current = trade.status === 'PENDING' ? Number(Boolean(readyToReserve)) : trade.status === 'ACCEPTED' ? 2 : trade.stars === null ? 3 : 4;
  const steps = ['沟通意向','确认预定','线下交接','评价'];
  return `<ol class="trade-progress" aria-label="交易进度">${steps.map((step, index) =>
    `<li class="${index < current ? 'done' : ''}" ${index === current ? 'aria-current="step"' : ''}><span aria-hidden="true">${index < current ? '✓' : index + 1}</span>${step}${index < current ? '<span class="sr-only">已完成</span>' : ''}</li>`).join('')}</ol>`;
}

function currentTerms(trade) {
  const amount = trade.priceCents === null ? `换物 · ${trade.quantity} 件` : money(trade.priceCents * trade.quantity);
  const units = trade.priceCents === null ? '换物内容见留言' : `${money(trade.priceCents)} / 件 × ${trade.quantity} 件`;
  return `<section class="trade-terms" aria-label="当前约定">
    <div class="trade-amount"><span>当前约定</span><strong>${amount}</strong><small>${units}</small></div>
    <dl class="trade-where"><div><dt>交接地点</dt><dd>${html(locationText(trade.location))}</dd></div><div><dt>约定时间</dt><dd>${date(trade.meetupAt)} · 北京时间</dd></div></dl>
    <p class="trade-stock">库存剩余 ${available(trade.inventory)} 件 <span>·</span> 已预定 ${trade.inventory.reserved} 件 <span>·</span> 已成交 ${trade.inventory.completed} 件</p>
  </section>`;
}

function focusTradeDetail() {
  if (matchMedia('(max-width: 1150px)').matches) focusAndScroll($('#trade-detail'));
}

function focusAndScroll(element) {
  element.focus({preventScroll:true});
  window.scrollTo({top:window.scrollY + element.getBoundingClientRect().top - $('.topbar').offsetHeight - 14});
}

function openItemTrades(itemId) {
  side = 'SELL';
  tradeFilters.SELL = 'all';
  selectedTrade = null;
  expanded.add(itemId);
  showPage('history');
  const group = $(`#trade-list [data-group="${itemId}"]`);
  if (group) {
    group.open = true;
    focusAndScroll(group.querySelector('summary'));
  } else toast('这件物品还没有收到意向。');
}

function conversationEvents(trade) {
  const events = trade.messages.map(message => ({
    at:message.sentAt,
    content:`<div class="message ${message.senderId === actorId ? 'mine' : ''}"><span class="message-time">${html(person(message.senderId))} · ${chatTime(message.sentAt)}</span>${html(message.body)}</div>`
  }));
  for (const proposal of trade.proposals) {
    events.push({at:proposal.createdAt, content:`<div class="conversation-event">
      <span class="message-time">${chatTime(proposal.createdAt)}</span><strong>${html(person(proposal.proposerId))}提出新条件</strong>
      <p>${proposal.priceCents === null ? '换物' : money(proposal.priceCents) + ' / 件'} · ${html(locationText(proposal.location))}<br>${date(proposal.meetupAt)}</p></div>`});
    if (proposal.resolvedAt) events.push({at:proposal.resolvedAt, content:`<div class="conversation-event">
      <span class="message-time">${chatTime(proposal.resolvedAt)}</span>${proposalStates[proposal.status]}</div>`});
  }
  return events.sort((left, right) => Date.parse(left.at) - Date.parse(right.at))
    .map(event => event.content).join('') || '<p class="caption">暂无沟通记录。</p>';
}

function chatTime(value) {
  return date(value) + ':' + String(new Date(value).getUTCSeconds()).padStart(2, '0');
}

function proposalComparison(trade, proposal) {
  const rows = [
    ['每件单价', trade.priceCents, proposal.priceCents, cents => cents === null ? '换物' : money(cents)],
    ['交接地点', locationText(trade.location), locationText(proposal.location), value => value],
    ['交接时间', trade.meetupAt ? Date.parse(trade.meetupAt) : null, proposal.meetupAt ? Date.parse(proposal.meetupAt) : null, value => date(value)]
  ];
  return `<table class="proposal-comparison" aria-label="交易条件对比">
    <thead><tr><th scope="col">项目</th><th scope="col">当前约定</th><th scope="col">新提案</th></tr></thead>
    <tbody>${rows.map(([label, current, proposed, format]) =>
      `<tr${current === proposed ? '' : ' class="changed"'}><th scope="row">${label}</th><td>${html(format(current))}</td><td>${html(format(proposed))}${current === proposed ? '' : '<span class="sr-only">有变更</span>'}</td></tr>`).join('')}</tbody>
  </table>`;
}

function pendingProposalCard(trade, proposal) {
  const own = proposal.proposerId === actorId;
  const valid = isFuture(proposal.meetupAt);
  const title = !valid ? '提案时间已过期' : own ? '等待对方确认新条件' : '新条件待你确认';
  const price = proposal.priceCents === null ? '' : ` · 提案金额 ${money(proposal.priceCents * trade.quantity)}`;
  const actions = own ? `<button class="secondary" data-proposal="${proposal.id}" data-response="withdraw">撤回提案</button>` : `
    <button class="primary" data-proposal="${proposal.id}" data-response="agree" ${valid ? '' : 'disabled data-unavailable'}>同意新条件</button>
    <button class="secondary" data-proposal="${proposal.id}" data-response="counter">还价或调整</button>
    <button class="secondary" data-proposal="${proposal.id}" data-response="decline">拒绝提案</button>`;
  return `<section class="proposal-card" aria-label="协商提案"><div class="row spread"><h3>${title}</h3><span class="attention-label">待处理提案</span></div>
    <p class="caption">${html(person(proposal.proposerId))} · ${date(proposal.createdAt)}${price}</p>
    ${proposalComparison(trade, proposal)}
    <p class="caption">${valid ? '另一方同意后，新条件才生效。' : '请拒绝、撤回或提出新的交接时间。'} 请先处理提案，再确认预定或交接。</p>
    <div class="proposal-actions">${actions}</div></section>`;
}
function renderProfile(){
  const received = new Map();
  for (const trade of state.history) {
    if (trade.ownerId === actorId) received.set(trade.itemId, (received.get(trade.itemId) || 0) + 1);
  }
  const items = state.ownedItems.map(item => `<article class="owned-row">
    <div><h3>${html(item.title)}</h3><p>${html(locationText(item.location))} · ${date(item.meetupAt)}</p>
      <p>剩余 ${available(item.inventory)} 件 · 已预定 ${item.inventory.reserved} 件 · 已成交 ${item.inventory.completed} 件</p></div>
    <div class="owned-actions"><span class="badge">${statuses[item.status] || html(item.status)}</span>
      ${received.has(item.id) ? `<button class="secondary small-button" data-item-trades="${item.id}">查看意向 · ${received.get(item.id)}</button>` : ''}</div>
  </article>`).join('');
  $('#profile-content').innerHTML=`<section class="profile-hero"><div class="avatar" aria-hidden="true">${html(state.actor.label.slice(0,1))}</div><div><h2>${html(state.actor.label)}</h2><p>华中师范大学 · ${state.mode === 'demo' ? '演示学生身份' : '个人账号'}</p><p>${date(state.joinedAt)} 加入 · 已加入 ${joinedDays(state.joinedAt)} 天</p></div></section><div class="profile-metrics"><div class="metric"><strong>${state.credit.count?state.credit.average.toFixed(1):'—'}</strong><span>${state.credit.count?'个人评分 / 5':'暂无评分'}</span></div><div class="metric"><strong>${state.credit.count}</strong><span>收到的评价</span></div><div class="metric"><strong>${state.ownedItems.length}</strong><span>发布的物品</span></div></div><div class="row spread"><h3>我发布的闲置</h3><button class="secondary small-button" data-page="history">查看我的流转</button></div><div class="owned-list">${items || '<div class="empty">还没有发布闲置，点击右上角开始发布。</div>'}</div>`;
}

function joinedDays(instant) {
  const campusDay = value => Date.parse(localInput(value).slice(0, 10) + 'T00:00:00Z');
  return Math.max(0, (campusDay(state.serverTime) - campusDay(instant)) / 86400000);
}
function renderNotices() {
  const inbox = $('#notices-content');
  if (!state.notices.length) {
    inbox.innerHTML = '<div class="inbox-empty"><span class="envelope" aria-hidden="true"></span><h2>暂无消息</h2><p>物品重新有货时，你会在这里收到提醒。</p></div>';
    return;
  }
  inbox.innerHTML = [false, true].map(read => {
    const notices = state.notices.filter(notice => Boolean(notice.readAt) === read);
    if (!notices.length) return '';
    const cards = notices.map(notice => `<article class="notice ${read ? '' : 'unread'}">
      <div class="notice-title"><h3>${html(notice.itemTitle)}</h3><time>${date(notice.createdAt)}</time></div>
      <p>${html(notice.body)}</p><div class="row spread"><span class="badge">${notice.available ? '目前有库存' : '目前无可申请库存'}</span>
      <div class="row">${read ? '' : `<button class="secondary small-button" data-read="${notice.id}">标为已读</button>`}
      ${notice.available ? `<button class="primary small-button" data-view-notice="${notice.id}">查看物品</button>` : ''}</div></div></article>`).join('');
    return `<section class="inbox-group"><h2>${read ? '已读' : '未读'} <span>${notices.length}</span></h2>${cards}</section>`;
  }).join('');
}
function localInput(value){
  const parts=new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).formatToParts(new Date(value||Date.now()+86400000));
  const values=Object.fromEntries(parts.map(part=>[part.type,part.value]));return `${values.year}-${values.month}-${values.day}T${values.hour}:${values.minute}`;
}
function termsFields(value={}){
  const location=value.location||{campus:'NANHU',place:''};
  return `<div class="form-pair"><label>交易校区<select name="campus"><option value="NANHU" ${location.campus==='NANHU'?'selected':''}>南湖校区</option><option value="GUIZISHAN" ${location.campus==='GUIZISHAN'?'selected':''}>桂子山校区</option></select></label><label>具体交易地点<input name="place" maxlength="100" required value="${html(location.place)}" placeholder="例如：图书馆入口"></label></div><label>约定交易时间（北京时间）<input type="datetime-local" name="meetupAt" required value="${localInput(value.meetupAt)}"></label>`;
}
function openModal(title,content){$('#modal-title').textContent=title;$('#modal-content').innerHTML=content;$('#modal').showModal();}
function ratingText(credit) {
  return credit.count ? `信用 ${credit.average.toFixed(1)} / 5 · ${credit.count} 条评价` : '暂无评分';
}
function openPersonProfile(title, peer) {
  const name = html(person(peer.id));
  openModal(title, `<div class="profile-hero"><div class="avatar" aria-hidden="true">${html(person(peer.id).slice(0,1))}</div>
    <div><h2>${name}</h2><p>华中师范大学 · ${state.mode === 'demo' ? '演示学生身份' : '个人账号'}</p></div></div>
    <div class="terms"><strong>${ratingText(peer.credit)}</strong><span>加入时间：${date(peer.joinedAt)}（北京时间）</span>
    <span>已加入 ${joinedDays(peer.joinedAt)} 天</span></div>`);
}
function formModal(title,fields,submit,handler){
  openModal(title,`<form class="modal-form" id="modal-form">${fields}<p id="modal-form-error" class="form-error" role="alert"></p><div class="modal-actions"><button class="secondary" type="button" data-cancel-modal>取消</button><button class="primary" type="submit">${html(submit)}</button></div></form>`);
  $('#modal-form').addEventListener('submit',async event=>{event.preventDefault();if(busy)return;$('#modal-form-error').textContent='';try{const values=Object.fromEntries(new FormData(event.currentTarget));if(await handler(values))$('#modal').close();}catch(error){$('#modal-form-error').textContent=error.message;}});
}
function parsePrice(value){
  if(!/^(?:0|[1-9]\d{0,8})(?:\.\d{1,2})?$/.test(value))throw new Error('单价最多保留两位小数。');
  const [whole,fraction='']=value.split('.');const cents=Number(whole)*100+Number(fraction.padEnd(2,'0'));
  if(cents<=0)throw new Error('单价须大于零。');return cents;
}
function parseTime(value){const instant=new Date(value+'+08:00');if(!Number.isFinite(instant.getTime())||instant.getTime()<=Date.now())throw new Error('请选择未来的交易时间，按北京时间填写。');return instant.toISOString();}
function publish(){
  formModal('发布一件闲置',`<fieldset class="book-cover"><legend>一句话填写</legend>
    <label>说说你的闲置<textarea id="draft-sentence" rows="2" maxlength="1000" placeholder="两支羽毛球拍，每支三十六元，明天下午六点半在桂子山校区体育场入口自提"></textarea></label>
    <div class="row"><button type="button" id="draft-record" class="secondary">开始录音</button><button type="button" id="draft-split" class="secondary">切分文字</button><button type="button" id="draft-apply" class="secondary">填入表单</button></div>
    <label id="draft-parts-label" hidden>切分结果（可编辑，每行一段）<textarea id="draft-parts" rows="4" maxlength="1000"></textarea></label>
    <label>选择短录音（最多 30 秒）<input id="draft-audio" type="file" accept="audio/*"></label>
    <p id="draft-feedback" class="caption" role="status"></p></fieldset>
    <div>${photoField}
      <div class="book-preview" id="book-suggestion" hidden><img id="book-preview" alt="书籍封面预览"><div>
      <p id="book-result" role="status" class="form-help"></p><button type="button" id="apply-book" class="secondary small-button">填入书名和科目</button></div></div>
    </div><label>物品名称<input name="title" maxlength="80" required placeholder="物品名称"></label>
    <label>物品描述<textarea name="description" maxlength="1000" rows="3" required placeholder="说明使用情况、规格与交接注意事项"></textarea></label>
    <div class="form-pair"><label>分类<select name="categoryId">${state.categories.map(category=>`<option value="${category.id}">${html(category.name)}</option>`).join('')}</select></label><label>成色<select name="condition"><option value="GOOD">良好</option><option value="NEW">全新</option><option value="FAIR">有使用痕迹</option></select></label></div>
    <div class="form-pair"><label>流转方式<select name="type" id="publish-type"><option value="SALE">售卖</option><option value="SWAP">换物</option></select></label><label>同款库存数量<input name="quantity" type="number" min="1" max="9999" step="1" value="1" required></label></div>
    <label id="sale-field">每件单价（元）<input name="price" type="number" min="0.01" max="999999999.99" step="0.01" required placeholder="0.00"></label><label id="swap-field" hidden>希望换到什么<input name="swapNote" maxlength="200" disabled placeholder="例如：换一本同价教材"></label>${termsFields()}
    <details id="listing-map"><summary>地图选楼栋（选填）</summary>
      <label>物品所在校区<select id="map-campus"><option value="NANHU">南湖校区</option><option value="GUIZISHAN">桂子山校区</option></select></label>
      <label>物品所在楼栋<select name="building"></select></label>
      <svg viewBox="0 0 850 650" role="img" aria-label="可点选楼栋的校园地图"></svg>
      <p class="caption" role="status"></p>
      <small>地图数据 © <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener">OpenStreetMap 贡献者</a> · ODbL 1.0</small>
    </details>
    <p class="form-help">接受意向后才会锁定对应库存。</p>`, '发布闲置', async values => {
      const photos = await selectedPhotos();
      const ok = await mutate({action:'publish',...(photos.length ? {photos} : {}),...values,categoryId:Number(values.categoryId),quantity:Number(values.quantity),
        priceCents:values.type==='SALE'?parsePrice(values.price):null,meetupAt:parseTime(values.meetupAt)}, '闲置已发布', resetMarketFilters);
      if (ok && state) showPage('market');
      return ok;
    });
  $('#publish-type').addEventListener('change',event=>{const sale=event.target.value==='SALE';$('#sale-field').hidden=!sale;$('#swap-field').hidden=sale;$('#sale-field input').disabled=!sale;$('#sale-field input').required=sale;$('#swap-field input').disabled=sale;$('#swap-field input').required=!sale;});
  setupListingAssistant();
  setupCampusMap($('#listing-map'), state.buildings);
  setupBookCover();
}

function setupBookCover() {
  const examples = [
    ['高等数学（上册）', '数学', ['高等数学','高数','calculus']],
    ['大学英语综合教程', '英语', ['大学英语','英语','english']],
    ['Java 程序设计', '计算机', ['java']],
    ['线性代数', '数学', ['线性代数','线代']],
    ['大学物理', '物理', ['大学物理','物理','physics']]
  ];
  const form = $('#modal-form');
  const input = $('#listing-photos');
  const suggestion = $('#book-suggestion');
  const preview = $('#book-preview');
  const result = $('#book-result');
  const apply = $('#apply-book');
  let url, match, revision = 0;
  function clearPreview() {
    if (url) URL.revokeObjectURL(url);
    url = undefined;
    match = undefined;
    preview.removeAttribute('src');
    suggestion.hidden = true;
  }
  $('#modal').addEventListener('close', () => { revision++; clearPreview(); }, {once: true});
  input.addEventListener('change', async () => {
    const stamp = ++revision;
    clearPreview();
    result.textContent = '';
    let candidate;
    const file = Array.from(input.files).find(photo => {
      candidate = examples.find(example => example[2].some(word => photo.name.toLowerCase().includes(word)));
      return Boolean(candidate);
    });
    if (!file) return;
    url = URL.createObjectURL(file);
    preview.src = url;
    try { await preview.decode(); }
    catch {
      if (stamp === revision) clearPreview();
      return;
    }
    if (stamp !== revision) return;
    match = candidate;
    suggestion.hidden = false;
    result.textContent = `根据文件名匹配到 ${match[0]} · ${match[1]}`;
  });
  apply.addEventListener('click', () => {
    if (!match || busy) return;
    form.elements.title.value = match[0];
    form.elements.description.value = '科目：' + match[1];
    const books = state.categories.find(category => /教材|书/.test(category.name));
    if (books) form.elements.categoryId.value = String(books.id);
    result.textContent = `已填入 ${match[0]} · ${match[1]}`;
  });
}
function requestItem(item){
  if (item.ownerId === actorId) {
    openItemTrades(item.id);
    return;
  }
  const expired = item.meetupAt && !isFuture(item.meetupAt);
  formModal('向发布人表达意向',`<h3>${html(item.title)}</h3><div class="terms"><strong>${item.type==='SALE'?money(item.priceCents)+' / 件':'换物 · '+html(item.swapNote)}</strong><span>${html(locationText(item.location))}</span><span>${date(item.meetupAt)} · 北京时间</span></div><label>申请数量（剩余 ${available(item.inventory)} 件）<input id="request-quantity" name="quantity" type="number" min="1" max="${available(item.inventory)}" step="1" value="1" required></label><p id="request-total" class="form-help"></p><label>给发布人留言<textarea name="message" rows="3" maxlength="500" required>你好，我想要这件物品，方便沟通一下吗？</textarea></label>${expired ? '<p class="trade-hint">原交易时间已过期。提交意向后可以和对方协商新时间。</p>' : ''}<p class="form-help">待处理意向不会占用库存。</p>`,'提交意向',async values => {
    const ok = await mutate({action:'request',itemId:item.id,quantity:Number(values.quantity),message:values.message}, '意向已提交，发布人接受前可撤回');
    if (ok && state) {
      side = 'BUY';
      tradeFilters.BUY = 'all';
      const matching = state.history.filter(trade => trade.itemId === item.id && trade.requesterId === actorId)
        .sort((left, right) => right.id - left.id);
      selectedTrade = (matching.find(trade => trade.status === 'PENDING') || matching[0])?.id ?? null;
      expanded.add(item.id);
      showPage('history');
      if (selectedTrade !== null) $('#modal').addEventListener('close', focusTradeDetail, {once:true});
    }
    return ok;
  });
  const total=()=>{$('#request-total').textContent=item.type==='SALE'?`本次合计：${money(item.priceCents*Number($('#request-quantity').value||0))}`:'换物内容通过留言与对方确认。';};$('#request-quantity').addEventListener('input',total);total();
}
function fillLocation(itemId) {
  formModal('补填交易地点', termsFields(), '保存地点', values => mutate({action:'fillLocation',
    itemId, campus:values.campus, place:values.place, meetupAt:parseTime(values.meetupAt)}, '交易地点和时间已保存'));
}
function negotiate(trade, proposal = null) {
  const base = proposal || trade;
  const terms = isFuture(base.meetupAt) ? base : {...base, meetupAt:null};
  const sale = trade.priceCents !== null;
  const explanation = proposal ? '提交后，原提案关闭，新提案交由对方确认。' : '新条件经对方同意后生效，仅影响本次流转。';
  formModal(proposal ? '还价或调整条件' : '协商本次交易条件', `<p class="form-help">${html(trade.itemTitle)} · ${trade.quantity} 件。${explanation}</p>
    ${sale ? `<label>每件单价（元）<input name="price" type="number" min="0.01" max="999999999.99" step="0.01" value="${(terms.priceCents/100).toFixed(2)}" required></label>` : '<p class="form-help">换物的具体内容可在留言里确认。</p>'}${termsFields(terms)}`,
    proposal ? '提交新提案' : '发送协商提案', values => mutate({action:proposal ? 'counter' : 'propose', exchangeId:trade.id,
      ...(proposal ? {proposalId:proposal.id} : {}), campus:values.campus, place:values.place,
      priceCents:sale ? parsePrice(values.price) : null, meetupAt:parseTime(values.meetupAt)}, '提案已发出，等待对方确认'));
}
function transition(trade,action){
  let explanation='';
  if(action==='ACCEPT'){const remaining=available(trade.inventory)-trade.quantity;explanation=`接受${person(trade.requesterId)}对“${trade.itemTitle}”的 ${trade.quantity} 件申请。${remaining===0?'接受后库存用尽，其余待处理意向将结束。':`接受后还有 ${remaining} 件可申请，其他意向保留。`}`;}
  if(action==='REJECT')explanation='拒绝这条意向后，沟通记录仍会保留。';
  if(action==='WITHDRAW')explanation='撤回这条尚未被接受的意向，沟通记录会保留。';
  if(action==='CANCEL')explanation=`取消本次 ${trade.quantity} 件预定，将释放对应库存。`;
  if(action==='COMPLETE')explanation=`确认已经线下交接 ${trade.quantity} 件物品？完成后双方可以评价。`;
  const feedback = {WITHDRAW:'意向已撤回，沟通记录已保留', CANCEL:`预定已取消，已释放 ${trade.quantity} 件库存`};
  formModal({ACCEPT:'接受意向',REJECT:'拒绝意向',WITHDRAW:'撤回意向',CANCEL:'取消预定',COMPLETE:'确认交接完成'}[action],`<p class="form-help">${html(explanation)}</p><div class="terms"><strong>${html(locationText(trade.location))}</strong><span>${date(trade.meetupAt)} · 北京时间</span><span>${trade.priceCents===null?'换物':money(trade.priceCents*trade.quantity)}</span></div>`,'确认',()=>mutate({action:'transition',exchangeId:trade.id,transition:action,termsVersion:trade.termsVersion},feedback[action] ?? '流转状态已更新'));
}
function review(trade){formModal('评价本次流转',`<p class="form-help">与${html(person(trade.ownerId===actorId?trade.requesterId:trade.ownerId))}的“${html(trade.itemTitle)}”流转</p><label>评分<select name="stars"><option value="5">5 分 · 非常满意</option><option value="4">4 分 · 满意</option><option value="3">3 分 · 一般</option><option value="2">2 分 · 不太满意</option><option value="1">1 分 · 不满意</option></select></label><label>评价内容<textarea name="comment" maxlength="500" rows="3" placeholder="分享交接体验，也给对方一些鼓励"></textarea></label>`,'提交评价',values=>mutate({action:'review',exchangeId:trade.id,stars:Number(values.stars),comment:values.comment},'评价已提交'));}

function showAuthError(message) {
  const error = $('#login-error');
  error.textContent = message;
  if (message) error.focus({preventScroll:true});
}

function selectAuthMode(mode, focus = true) {
  authMode = mode;
  for (const button of document.querySelectorAll('[data-auth]')) {
    const selected = button.dataset.auth === mode;
    button.setAttribute('aria-pressed', String(selected));
    const form = document.getElementById(button.getAttribute('aria-controls'));
    form.hidden = !selected;
    if (!selected) {
      for (const input of form.querySelectorAll('input[autocomplete="current-password"], input[autocomplete="new-password"], input[name="accessCode"]')) input.value = '';
      for (const toggle of form.querySelectorAll('[data-password]')) setPasswordVisible(toggle, false);
    }
    if (selected && focus) form.querySelector('input').focus();
  }
  $('#auth-notice').hidden = true;
  $('#login-error').textContent = '';
}

function setPasswordVisible(button, visible) {
  const input = document.getElementById(button.dataset.password);
  input.type = visible ? 'text' : 'password';
  button.textContent = visible ? '隐藏' : '显示';
  const label = input.id === 'login-password' ? '登录密码' : '注册密码';
  button.setAttribute('aria-label', (visible ? '隐藏' : '显示') + label);
  button.setAttribute('aria-pressed', String(visible));
}

for (const button of document.querySelectorAll('[data-auth]')) {
  button.addEventListener('click', () => selectAuthMode(button.dataset.auth));
}
for (const button of document.querySelectorAll('[data-password]')) {
  button.addEventListener('click', () => setPasswordVisible(button, button.getAttribute('aria-pressed') === 'false'));
}

async function submitAuth(event) {
  event.preventDefault();
  if (busy) return;
  const form = event.currentTarget;
  const register = form.id === 'register-form';
  const values = Object.fromEntries(new FormData(form));
  $('#auth-notice').hidden = true;
  $('#login-error').textContent = '';
  if (register && values.password !== $('#confirm-password').value) {
    showAuthError('两次输入的密码不一致，请检查后再提交。');
    $('#confirm-password').focus();
    return;
  }
  const button = form.querySelector('button[type="submit"]');
  const label = button.textContent;
  lock(true);
  form.setAttribute('aria-busy', 'true');
  button.textContent = register ? '正在创建…' : '正在登录…';
  try {
    const result = await api(register ? '/api/register' : '/api/login', values);
    form.reset();
    for (const toggle of form.querySelectorAll('[data-password]')) setPasswordVisible(toggle, false);
    if (register) {
      selectAuthMode('account', false);
      $('#login-name').value = result.username;
      $('#auth-notice').textContent = '账号已创建，请输入密码登录。';
      $('#auth-notice').hidden = false;
      $('#login-password').focus();
    } else {
      await refresh();
      if (state) {
        showPage('market');
        $('#page-title').setAttribute('tabindex', '-1');
        $('#page-title').focus();
      }
    }
  } catch (error) {
    showAuthError(error.message);
  } finally {
    button.textContent = label;
    form.removeAttribute('aria-busy');
    lock(false);
  }
}

for (const form of document.querySelectorAll('.auth-fields')) form.addEventListener('submit', submitAuth);
$('#logout').addEventListener('click', async () => {
  if (busy) return;
  lock(true);
  try {
    await api('/api/logout', {});
    unconfirmedActions.clear();
    showLogin();
    toast('已退出登录');
  } catch (error) {
    if (error.status === 401) showLogin(error.message);
    else toast(error.message);
  } finally {
    lock(false);
  }
});
$('#actor').addEventListener('change',async event=>{if(busy)return;actorId=Number(event.target.value);selectedTrade=null;tradeFilters.BUY=tradeFilters.SELL='all';expanded.clear();drafts.clear();lock(true);try{await refresh();if(state){actorId=state.actor.id;render();}}finally{lock(false);}});
$('#manual-refresh').addEventListener('click',async()=>{if(busy)return;lock(true);try{await refresh();}finally{lock(false);}});
$('#search-form').addEventListener('submit',event=>{event.preventDefault();if(!busy)refresh();});
$('#clear-filters').addEventListener('click', () => {
  if (busy || !state) return;
  resetMarketFilters();
  refresh();
});
$('#category').addEventListener('change',()=>{if(!busy)refresh();});
$('#campus-filter').addEventListener('change',()=>{if(state)renderMarket();});
$('#publish').addEventListener('click',()=>{if(state&&!busy)publish();});
for (const role of ['BUY', 'SELL']) {
  $(`#${role.toLowerCase()}-tab`).addEventListener('click', () => {
    if (busy || side === role) return;
    side = role;
    selectedTrade = null;
    renderHistory();
  });
}
$('#trade-filters').addEventListener('click', event => {
  const filter = event.target.closest('[data-trade-filter]')?.dataset.tradeFilter;
  if (busy || !filter) return;
  tradeFilters[side] = filter;
  renderHistory();
});
$('#trade-list').addEventListener('toggle', event => {
  const group = event.target;
  if (!group.isConnected || !group.dataset.group) return;
  const id = Number(group.dataset.group);
  if (group.open) expanded.add(id); else expanded.delete(id);
}, true);
$('#close-modal').addEventListener('click',()=>{if(!busy)$('#modal').close();});
$('#modal').addEventListener('cancel',event=>{if(busy)event.preventDefault();});
document.addEventListener('input',event=>{if(event.target.id==='message'&&selectedTrade)drafts.set(selectedTrade,event.target.value);});
document.addEventListener('keydown', event => {
  if (event.target.id === 'message' && event.key === 'Enter' && event.ctrlKey && !event.isComposing) {
    event.preventDefault();
    if (!busy) $('#message-form').requestSubmit();
  }
});
document.addEventListener('submit',async event=>{if(event.target.id!=='message-form')return;event.preventDefault();if(busy)return;const id=selectedTrade,text=$('#message').value;if(await mutate({action:'message',exchangeId:id,message:text},'留言已发送')){drafts.delete(id);renderHistory();}});
document.addEventListener('click',async event=>{
  if (busy) return;
  const button = event.target.closest('button');
  const listing = event.target.closest('[data-listing]');
  if (listing) { selectMarketItem(Number(listing.dataset.listing), true); return; }
  if (!button) return;
  if(button.dataset.page){showPage(button.dataset.page);return;}
  if(button.hasAttribute('data-cancel-modal')){$('#modal').close();return;}
  if(!state)return;
  if (button.dataset.itemTrades) { openItemTrades(Number(button.dataset.itemTrades)); return; }
  if (button.hasAttribute('data-back-to-market')) {
    const selected = document.querySelector('#items [aria-pressed="true"]');
    if (selected) focusAndScroll(selected);
    return;
  }
  if (button.hasAttribute('data-back-to-trades')) {
    const current = $(`#trade-list [data-trade="${selectedTrade}"]`);
    focusAndScroll(current?.closest('details').open ? current : $('#trade-list'));
    return;
  }
  if (button.dataset.fillLocation) { fillLocation(Number(button.dataset.fillLocation)); return; }
  if(button.dataset.item){const item=state.items.find(item=>item.id===Number(button.dataset.item));if(item)requestItem(item);return;}
  if(button.dataset.trade){selectedTrade=Number(button.dataset.trade);renderHistory();focusTradeDetail();return;}
  const trade=state.history.find(trade=>trade.id===selectedTrade);
  if(button.dataset.transition&&trade){transition(trade,button.dataset.transition);return;}
  if(button.dataset.negotiate&&trade){negotiate(trade);return;}
  if(button.dataset.review&&trade){review(trade);return;}
  if (button.dataset.seller) { openPersonProfile('卖家资料', state.sellers[button.dataset.seller]); return; }
  if (button.dataset.peer) { openPersonProfile('对方的个人信息', state.peers[button.dataset.peer]); return; }
  if (button.dataset.proposal && trade) {
    const response = button.dataset.response;
    const proposal = trade.proposals.find(entry => entry.id === Number(button.dataset.proposal));
    if (!proposal) return;
    if (response === 'counter') { negotiate(trade, proposal); return; }
    const proposedTerms = `${proposalComparison(trade, proposal)}${proposal.priceCents === null ? '' : `<p class="form-help">本次 ${trade.quantity} 件，确认后的合计金额为 ${money(proposal.priceCents * trade.quantity)}。</p>`}`;
    formModal(response === 'agree' ? '确认同意新条件' : response === 'withdraw' ? '撤回协商提案' : '拒绝协商提案',
      response === 'agree' ? proposedTerms : '<p class="form-help">本次交易继续使用原先约定的条件。</p>', '确认',
      () => mutate({action:response === 'withdraw' ? 'withdraw' : 'respond', exchangeId:trade.id, proposalId:proposal.id, agree:response === 'agree'}, '协商提案已处理'));
    return;
  }
  if(button.dataset.read){await mutate({action:'readNotice',noticeId:Number(button.dataset.read)},'消息已标为已读');return;}
  if (button.dataset.viewNotice) {
    const notice = state.notices.find(item => item.id === Number(button.dataset.viewNotice));
    if (!notice) return;
    resetMarketFilters();
    const refreshed = notice.readAt ? await refresh() : await mutate({action:'readNotice', noticeId:notice.id}, '消息已读');
    if (!refreshed || !state) return;
    if (!state.items.some(item => item.id === notice.itemId)) {
      toast('物品目前暂无可申请库存。');
      return;
    }
    showPage('market');
    selectMarketItem(notice.itemId, true);
  }
});
async function restoreSession() {
  lock(true);
  try {
    const session = await api('/api/session');
    if (location.protocol === 'http:') {
      $('#auth-transport').textContent = session.accountLoginAvailable
        ? '当前通过 HTTP 访问，请使用专门为本项目设置的临时密码。'
        : '个人账号需要通过 HTTPS 登录。课堂演示仍可使用访问码。';
      $('#auth-transport').hidden = false;
    }
    if (!session.accountLoginAvailable) {
      for (const button of document.querySelectorAll('[data-auth]')) {
        if (button.dataset.auth !== 'demo') button.hidden = true;
      }
      selectAuthMode('demo', false);
    }
    if (session.authenticated) {
      selectAuthMode(session.mode, false);
      await refresh();
    }
  } catch (error) {
    showAuthError(error.message);
  } finally {
    lock(false);
  }
}
restoreSession();
setInterval(()=>{if(state&&document.visibilityState==='visible')refresh(true);},5000);

function listingDraft(raw) {
  const digits = '零一二三四五六七八九';
  function number(part) {
    const normalized = part.replaceAll('两','二').replaceAll('〇','零');
    if (!/[十百千万]/.test(normalized)) return normalized.replace(/[零一二三四五六七八九]/g,c=>digits.indexOf(c));
    let total=0, unitValue=0, current=0;
    for(const c of normalized) {
      if(digits.includes(c)) current=digits.indexOf(c);
      else if(c==='万'){total+=(unitValue+current || 1)*10000;unitValue=current=0;}
      else {unitValue+=(current || 1)*({十:10,百:100,千:1000}[c]);current=0;}
    }
    return String(total+unitValue+current);
  }
  const text=raw.replace(/[零〇一二两三四五六七八九十百千万]+(?=点[零一二三四五六七八九]+[元块]|[元块支本件个张台只套副把点时分成]|[，。,.\s]|$)/g,number)
    .replace(/(\d+)点([零一二三四五六七八九]+)(?=[元块])/g,(_,a,b)=>a+'.'+number(b));
  const fields={description:raw};
  const quantity=text.match(/(\d+)\s*([支本件个张台只套副把])/);
  if(quantity && +quantity[1]>0 && +quantity[1]<=9999) fields.quantity=quantity[1];
  const name=text.split(/[，,。；;]/)[0].replace(/^(?:我想卖|我想出|我有|我卖|出售|出手|出售闲置|卖|出)\s*/,'').replace(/^\d+\s*[支本件个张台只套副把]/,'').split(/每[支本件个张台只套副把]|单价|一共|总价|共计/)[0].trim();
  if(name && name.length<=80) fields.title=name;
  const each=text.match(/(?:每[支本件个张台只套副把]|单价|售价)\s*(\d+(?:\.\d+)?)/);
  const total=text.match(/(?:一共|总价|共计|合计|打包)\s*(\d+(?:\.\d+)?)/);
  const price=each || text.match(/(\d+(?:\.\d+)?)\s*[元块]/);
  if(total && !each && fields.quantity) {
    const cents=Math.round(Number(total[1])*100);
    if(cents % Number(fields.quantity)===0) fields.price=String(cents/Number(fields.quantity)/100);
  } else if(price && !total || each) fields.price=price[1];
  if(fields.price) fields.type='SALE';
  const swap=text.match(/(?:想换|希望换到|换成)([^，,。；;]+)/);
  if(swap){fields.type='SWAP';fields.swapNote=swap[1];delete fields.price;}
  const campus=text.match(/(南湖|桂子山)(?:校区)?/);
  if(campus) {
    fields.campus=campus[1]==='南湖'?'NANHU':'GUIZISHAN';
    const place=text.slice(campus.index+campus[0].length).match(/^\s*(?:的)?([^，,。；;]{1,50}?)(?:自提|碰面|交接|见面|[，,。；;]|$)/);
    if(place && place[1].trim())fields.place=place[1].trim();
  }
  if(/全新/.test(text))fields.condition='NEW';
  else if(/磨损|使用痕迹/.test(text)) fields.condition='FAIR';
  const time=text.match(/(今天|明天|后天)\s*(上午|早上|中午|下午|晚上)?\s*(\d{1,2})(?:点|时|[:：])(半|\d{1,2})?/);
  if(time){
    let hour=Number(time[3]);const minute=time[4]==='半'?30:Number(time[4]||0);
    if(['中午','下午','晚上'].includes(time[2]) && hour<12)hour+=12;
    const day=localInput(Date.now()+['今天','明天','后天'].indexOf(time[1])*86400000).slice(0,10);
    if(hour<24 && minute<60)fields.meetupAt=day+'T'+String(hour).padStart(2,'0')+':'+String(minute).padStart(2,'0');
  }
  return fields;
}

function splitListingText(raw) {
  const clauses = raw.trim().split(/[，,、；;。！？!?\r\n]+|(?<!\d)\.|\.(?!\d)/);
  return clauses.flatMap(clause => clause.split(
    /(?<=\S)(?=每[支本件个张台只套副把]|单价|总价|一共|共计|合计|今天|明天|后天)/
  )).map(part => part.trim()).filter(Boolean);
}

function setupListingAssistant(){
  const form=$('#modal-form'), text=$('#draft-sentence'), feedback=$('#draft-feedback');
  const record=$('#draft-record'), file=$('#draft-audio'), apply=$('#draft-apply');
  const splitButton = $('#draft-split'), parts = $('#draft-parts'), partsLabel = $('#draft-parts-label');
  let recorder, timer, closed=false;
  const canRecord=Boolean(navigator.mediaDevices?.getUserMedia && window.MediaRecorder);
  record.hidden=!canRecord;
  if(!canRecord)feedback.textContent='可上传录音或用输入法听写。网页直接录音需要 HTTPS。';
  function split() {
    parts.value = splitListingText(text.value).join('\n');
    partsLabel.hidden = !parts.value;
    return parts.value;
  }
  text.addEventListener('input', () => { partsLabel.hidden = true; });
  splitButton.onclick = () => {
    feedback.textContent = split() ? '已切分，可以逐行修改。' : '请先输入文字或上传录音。';
  };
  function fill(){
    const raw = (partsLabel.hidden ? split() : parts.value).trim();
    if(!raw){feedback.textContent='先输入一句描述，或选择一段录音。';return;}
    const fields=listingDraft(raw.split(/\n+/).join('，'));
    for(const [key,value] of Object.entries(fields)){
      const input=form.elements.namedItem(key);
      input.value=value;
      if(key==='type')input.dispatchEvent(new Event('change'));
    }
    feedback.textContent='已填入草稿，请核对物品名称、单价、数量和交接时间。';
  }
  apply.onclick=fill;
  async function transcribe(blob){
    if(closed)return;
    let ctx;
    file.disabled=record.disabled=apply.disabled=splitButton.disabled=true;
    feedback.textContent='正在识别录音…';
    try {
      if(blob.size>12*1024*1024)throw Error('录音文件过大，请选择 30 秒以内的片段。');
      ctx=new AudioContext();
      const audio=await ctx.decodeAudioData(await blob.arrayBuffer());
      if(audio.duration>30 || !audio.duration)throw Error('请选择 30 秒以内的录音。');
      const offline=new OfflineAudioContext(1,Math.ceil(audio.duration*16000),16000);
      const source=offline.createBufferSource();source.buffer=audio;source.connect(offline.destination);source.start();
      const samples=(await offline.startRendering()).getChannelData(0);
      const pcm=new Uint8Array(samples.length*2),view=new DataView(pcm.buffer);
      samples.forEach((v,i)=>view.setInt16(i*2,Math.round(Math.max(-1,Math.min(1,v))*32767),true));
      let binary='';for(let i=0;i<pcm.length;i+=8192)binary+=String.fromCharCode(...pcm.subarray(i,i+8192));
      const result=await api('/api/transcribe',{pcm:btoa(binary)});
      if(closed)return;
      if(!result.text)throw Error('没有听清，请重试或直接输入文字。');
      text.value=result.text;
      split();
      fill();
    }catch(e){feedback.textContent=e.message || '识别失败，可输入文字。';}
    finally{if(ctx)await ctx.close();record.disabled=file.disabled=apply.disabled=splitButton.disabled=false;}
  }
  file.onchange=()=>{if(file.files.length)transcribe(file.files[0]);};
  record.onclick=async()=>{
    if(recorder?.state==='recording'){recorder.stop();return;}
    let stream;
    record.disabled=true;
    try {
      stream=await navigator.mediaDevices.getUserMedia({audio:true});
      if(closed){stream.getTracks().forEach(t=>t.stop());return;}
      recorder=new MediaRecorder(stream);
      const parts=[];
      recorder.ondataavailable=e=>parts.push(e.data);
      recorder.onstop=()=>{clearTimeout(timer);stream.getTracks().forEach(t=>t.stop());record.textContent='开始录音';transcribe(new Blob(parts,{type:recorder.mimeType}));};
      recorder.start();file.disabled=apply.disabled=splitButton.disabled=true;record.textContent='结束并填入';feedback.textContent='正在录音…';
      timer=setTimeout(()=>{if(recorder.state==='recording')recorder.stop();},29000);
    }catch{stream?.getTracks().forEach(t=>t.stop());feedback.textContent='无法打开麦克风，可上传录音或直接输入。';}
    finally{record.disabled=false;}
  };
  $('#modal').addEventListener('close',()=>{closed=true;clearTimeout(timer);if(recorder?.state==='recording')recorder.stop();},{once:true});
}
