'use strict';
const element=id=>document.getElementById(id);
const token=document.querySelector('meta[name="guest-token"]').content;
const endpoint=`/api/public/devices/${encodeURIComponent(token)}`;
let state,csrf,connected=false,loading=false,starting=false,selectedPlan=null;
let ordering=false,checkout=null;
let paymentMessage=new URLSearchParams(window.location.search).get('wechat_error')==='oauth'?'微信授权未完成，请重新点击微信支付。':'';
const wechatBrowser=/micromessenger/i.test(navigator.userAgent);
const selectionKey=`rentgate:plan:${token}`;
let resyncCountdown=false;
const countdown=new GuestCountdown();
const escapeHtml=value=>String(value).replace(/[&<>"']/g,char=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[char]));
const formatTime=value=>[Math.floor(value/3600),Math.floor(value/60)%60,value%60].map(v=>String(v).padStart(2,'0')).join(':');
function render() {
  if (!state) return;
  const now=performance.now(),remaining=countdown.remaining(now),cooldown=countdown.cooldown(now);
  if (remaining===0) element('trial-result').hidden=true;
  element('site-name').textContent=state.site_name; element('device-name').textContent=state.name;
  element('owner-name').textContent=state.owner_name?'设备归属：'+state.owner_name:state.merchant_name;
  element('merchant-name').textContent='商户：'+state.merchant_name;
  element('merchant-name').hidden=!state.owner_name||state.merchant_name===state.owner_name;
  element('type-name').textContent=state.type_name;
  element('online-badge').textContent=connected?(state.online?'设备在线':'设备离线'):'连接中断';
  element('online-badge').className=`status-pill ${connected&&state.online?'online':''}`;
  element('lease-card').hidden=remaining===0;
  element('state-title').textContent=state.status==='trial'?'正在免费试用':'设备使用中';
  element('remaining').textContent=formatTime(remaining);
  const progress=element('lease-progress');
  progress.hidden=state.status!=='trial'||!state.trial_minutes;
  if (!progress.hidden) progress.value=Math.min(100,remaining/(state.trial_minutes*60)*100);
  const available=connected&&state.trial_available&&!starting&&remaining===0;
  element('trial-button').disabled=!available;
  element('trial-button').textContent=starting?'正在发送开机指令…':remaining>0?'设备使用中':cooldown>0?'冷却中，暂不可试用':!connected?'等待网络恢复':`免费试用 ${state.trial_minutes} 分钟`;
  element('trial-rule').textContent=state.trial_minutes>0?`每次试用 ${state.trial_minutes} 分钟，结束后冷却 ${state.cooldown_minutes} 分钟。`:'';
  const trialNote=element('trial-note');
  trialNote.textContent=cooldown>0?`${formatTime(cooldown)} 后可再次试用。`:state.trial_unavailable_reason;
  trialNote.hidden=!trialNote.textContent;
  element('guest-notice').textContent=state.guest_notice;
  renderPayment(remaining);
}
function renderPayment(remaining=countdown.remaining(performance.now())) {
  const enabled=state.payment_enabled;
  const running=remaining>0;
  const pending=checkout?.status==='pending';
  const paid=checkout?.status==='paid';
  const awaitingActivation=paid&&checkout.activated_ts==null;
  const canResume=pending&&checkout.expires_ts>state.server_ts+75;
  const selected=state.plans.find(plan=>plan.id===selectedPlan&&Number(plan.price)>0);
  const button=element('pay-button');
  button.disabled=!enabled||!connected||!wechatBrowser||ordering||running||awaitingActivation||(!canResume&&(!state.payment_available||!selected));
  button.textContent=!enabled?'支付暂未开通':running?'设备使用中':ordering?'正在确认微信支付…':canResume?'继续微信支付':selected?`微信支付 ¥${Number(selected.price).toFixed(2)}`:'选择套餐后支付';
  let note=paymentMessage;
  if (awaitingActivation) note=state.online?'已付款，等待设备启动。':'已付款，等待设备联机。';
  else if (checkout?.status==='refunded') note='本单已退款。';
  else if (pending&&!note) note=canResume?'你有一笔待支付订单。':'正在确认订单结果，请稍候。';
  if (!note&&enabled&&!running) note=wechatBrowser?state.payment_unavailable_reason:'请用微信扫一扫打开此页面付款。';
  element('payment-note').textContent=note;
}
function applyState(data) {
  countdown.update(data,performance.now(),resyncCountdown);resyncCountdown=false;state=data;connected=true;
  const previous=selectedPlan;
  if (!data.plans.some(plan=>plan.id===selectedPlan)) {
    let remembered=null;
    try { remembered=Number(sessionStorage.getItem(selectionKey)); } catch (_) { }
    selectedPlan=data.plans.find(plan=>plan.id===remembered)?.id??data.plans[0]?.id??null;
  }
  const signature=JSON.stringify(data.plans);
  if (element('plans').dataset.signature!==signature || previous!==selectedPlan) {
    element('plans').dataset.signature=signature;
    element('plans').innerHTML=data.plans.map(plan=>`<button class="plan" data-plan="${plan.id}" aria-pressed="${plan.id===selectedPlan}"><strong>${escapeHtml(plan.name)}</strong><small>${plan.duration_min} 分钟</small><span>${Number(plan.price).toFixed(2)}</span></button>`).join('');
  }
  element('plans-empty').hidden=data.plans.length!==0;
  render();
}
async function request(url,body) {
  const controller=new AbortController(),timeout=setTimeout(()=>controller.abort(),8000);
  try {
    const options={signal:controller.signal,headers:{Accept:'application/json'}};
    if (body!==undefined) {
      options.method='POST'; options.headers['Content-Type']='application/json';
      options.headers[csrf.header_name]=csrf.token; options.body=JSON.stringify(body);
    }
    let response;
    try {
      response=await fetch(url,options);
    } catch (_) {
      throw new Error(controller.signal.aborted?'请求超时，请稍后重试。':'网络连接不稳定，请稍后重试。');
    }
    if (response.status===204) return {};
    const data=await response.json().catch(()=>null);
    if (!response.ok) {
      const error=new Error(data?.message||(response.status===404?'此设备入口不可用，请联系老板':response.status===403?'页面验证已过期，请刷新后重试':'暂时无法连接，请稍后重试'));
      error.status=response.status;
      throw error;
    }
    if (!data) throw new Error('暂时无法读取服务器响应，请稍后重试。');
    return data;
  } finally { clearTimeout(timeout); }
}
async function refresh() {
  if (loading || starting || ordering || document.hidden) return;
  loading=true;
  try {
    applyState(await request(endpoint)); element('guest-error').hidden=true;
    if (state.payment_enabled&&wechatBrowser&&!ordering) {
      try { await refreshCheckout(); } catch (_) { }
    }
  }
  catch(error) {
    connected=false; render();
    if (!state) {
      element('device-name').textContent='暂时无法读取设备'; element('merchant-name').textContent='请确认二维码或联系老板';
      element('owner-name').textContent='请确认二维码或联系老板';
      element('online-badge').textContent='未连接';
      element('pay-button').textContent='等待连接'; element('trial-button').textContent='等待连接';
    }
    element('guest-error').textContent=error.message; element('guest-error').hidden=false;
  }
  finally { loading=false; }
}
async function refreshCheckout() {
  const previous=checkout;
  const current=await request(`${endpoint}/wechat/checkout`);
  if (ordering||checkout!==previous) return;
  checkout=current.order_no?current:null;
  if (checkout?.status==='closed') paymentMessage='订单已关闭，可重新选择套餐。';
  if (checkout?.status==='paid'&&previous?.order_no===checkout.order_no&&previous.status!=='paid') paymentMessage='';
  renderPayment();
}
function invokeWechat(parameters) {
  return new Promise((resolve,reject)=> {
    function invoke() {
      window.WeixinJSBridge.invoke('getBrandWCPayRequest',parameters,result=>resolve(result?.err_msg??''));
    }
    if (window.WeixinJSBridge) { invoke(); return; }
    const timer=setTimeout(()=> {
      document.removeEventListener('WeixinJSBridgeReady',ready);
      reject(new Error('微信收银台未就绪，请重试。'));
    },4000);
    function ready() { clearTimeout(timer); invoke(); }
    document.addEventListener('WeixinJSBridgeReady',ready,{once:true});
  });
}
element('pay-button').addEventListener('click',async()=> {
  if (ordering||element('pay-button').disabled) return;
  const planId=checkout?.status==='pending'?checkout.plan_id:selectedPlan;
  let redirecting=false;
  ordering=true; paymentMessage=''; renderPayment();
  try {
    csrf=await request('/api/public/csrf');
    checkout=await request(`${endpoint}/wechat/checkout`,{plan_id:planId});
    if (!checkout.invocation) {
      if (checkout.status==='pending') paymentMessage='正在确认订单结果，请稍候。';
      return;
    }
    const result=await invokeWechat(checkout.invocation);
    if (result.endsWith(':cancel')) {
      checkout=await request(`${endpoint}/wechat/cancel`,{order_no:checkout.order_no});
      paymentMessage=checkout.status==='closed'?'已取消付款。':'正在确认订单结果，请稍候。';
    } else {
      paymentMessage=result.endsWith(':ok')?'正在确认付款结果，请稍候。':'微信收银台未完成付款，可查询订单后重试。';
    }
  } catch(error) {
    if (error.status===401) {
      try { sessionStorage.setItem(selectionKey,String(planId)); } catch (_) { }
      window.location.assign(`${endpoint}/wechat/auth`);
      redirecting=true;
    } else paymentMessage=error.message;
  } finally {
    if (!redirecting) {
      ordering=false; renderPayment(); refresh();
    }
  }
});
element('trial-button').addEventListener('click',async()=> {
  if (starting || !state?.trial_available || !connected) return;
  starting=true; render(); element('trial-result').hidden=true;
  try {
    csrf=await request('/api/public/csrf');
    applyState(await request(`${endpoint}/trial`,{}));
    element('trial-result').textContent='开机指令已发送，设备收到后会自动启动。'; element('trial-result').hidden=false;
    element('guest-error').hidden=true;
  } catch(error) { element('guest-error').textContent=error.message; element('guest-error').hidden=false; }
  finally { starting=false; render(); refresh(); }
});
element('plans').addEventListener('click',event=> {
  const button=event.target.closest('[data-plan]'); if (!button) return;
  selectedPlan=Number(button.dataset.plan);
  element('plans').querySelectorAll('[data-plan]').forEach(plan=>plan.setAttribute('aria-pressed',String(Number(plan.dataset.plan)===selectedPlan)));
  renderPayment();
});
document.addEventListener('visibilitychange',()=>{if (!document.hidden){resyncCountdown=true;refresh();}});
refresh(); setInterval(refresh,3000); setInterval(render,250);
