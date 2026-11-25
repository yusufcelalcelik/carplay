package com.andrerinas.openheadunit.utils.debug

/** The dashboard. Static: it holds no data, every number comes from the PIN protected endpoints. */
object DebugPage {
    const val HTML = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>Fiorino hata ayıklama</title>
<style>
body{margin:0;background:#111;color:#ddd;font:13px/1.4 system-ui,sans-serif}
header{padding:8px 12px;background:#222;position:sticky;top:0;display:flex;gap:8px;align-items:center;flex-wrap:wrap}
input{width:70px;padding:3px;background:#000;color:#fff;border:1px solid #555}
button,a.b{background:#2a5;color:#fff;border:0;padding:5px 10px;border-radius:3px;cursor:pointer;text-decoration:none;font-size:13px}
button.r{background:#a52}
main{display:grid;grid-template-columns:repeat(auto-fit,minmax(320px,1fr));gap:10px;padding:10px}
section{background:#1a1a1a;border:1px solid #333;padding:8px;border-radius:4px}
h2{margin:0 0 6px;font-size:14px;color:#8cf}
td{padding:1px 8px 1px 0;vertical-align:top}td:first-child{color:#999;white-space:nowrap}
pre{margin:0;white-space:pre-wrap;word-break:break-all;font:11px monospace}
#log{height:340px;overflow:auto;background:#000;padding:4px}
.ok{color:#6d6}.bad{color:#f66}
</style>
<header><b>Fiorino hata ayıklama</b> PIN <input id=pin maxlength=4 inputmode=numeric>
<button onclick="go()">Bağlan</button><span id=msg></span></header>
<main>
<section><h2>Durum</h2><table id=st></table></section>
<section><h2>İşlemler</h2>
<button onclick="act('reconnect')">Yeniden bağlan</button>
<button onclick="act('restart-wifi-direct')">Wi-Fi Direct yeniden başlat</button>
<button onclick="act('transfer-logs')">Logları flash belleğe aktar</button>
<button onclick="act('adb-probe')">adb TCP dene</button>
<p><b>Ses</b> <input id=vs maxlength=3 style="width:44px" placeholder="adım">
<button onclick="act('volume?step='+q('vs').value)">Ayarla</button>
<button onclick="act('volume-down')">−</button><button onclick="act('volume-up')">+</button>
<button onclick="act('mute?on=1')">Sessiz</button><button onclick="act('mute?on=0')">Sesi aç</button></p>
<p><b>Ekranda log</b> <button onclick="act('screen-log?on=1')">Aç</button><button onclick="act('screen-log?on=0')">Kapat</button>
<button onclick="act('screen-log-open')">Log ekranını aç</button><button onclick="act('overlay-permission')">Üstte gösterim izni</button></p>
<p><a class=b id=zip>Log ZIP indir</a> <a class=b id=lc target=_blank>logcat</a> <a class=b id=tail target=_blank>Son 500 satır</a></p>
<pre id=res></pre></section>
<section style="grid-column:1/-1"><h2>Canlı log <button class=r onclick="clr()">Temizle</button></h2><pre id=log></pre></section>
</main>
<script>
var pin=(location.hash.slice(1)||localStorage.getItem('pin')||''),es=null,timer=null;
var q=function(id){return document.getElementById(id)};
q('pin').value=pin;
function H(){return{'X-Pin':pin}}
function flat(o,p,rows){for(var k in o){var v=o[k],n=p?p+'.'+k:k;
 if(v&&typeof v==='object'&&!Array.isArray(v))flat(v,n,rows);else rows.push([n,Array.isArray(v)?JSON.stringify(v):String(v)])}return rows}
function status(){fetch('/status',{headers:H()}).then(function(r){if(r.status==403){q('msg').textContent='PIN yanlış veya kilitli';q('msg').className='bad';return null}
 q('msg').textContent='bağlı';q('msg').className='ok';return r.json()}).then(function(j){if(!j)return;
 q('st').innerHTML=flat(j,'',[]).map(function(r){return'<tr><td>'+esc(r[0])+'</td><td>'+esc(r[1])+'</td></tr>'}).join('')}).catch(function(){q('msg').textContent='bağlantı yok';q('msg').className='bad'})}
function esc(s){return s.replace(/[&<>]/g,function(c){return{'&':'&amp;','<':'&lt;','>':'&gt;'}[c]})}
function act(n){q('res').textContent=n+' ...';fetch('/action/'+n,{method:'POST',headers:H()}).then(function(r){return r.text()}).then(function(t){q('res').textContent=t;status()})}
function clr(){q('log').textContent=''}
function go(){pin=q('pin').value;localStorage.setItem('pin',pin);
 var e=encodeURIComponent(pin);q('zip').href='/logs/zip?pin='+e;q('lc').href='/logcat?pin='+e;q('tail').href='/logs/tail?n=500&pin='+e;
 if(es)es.close();clearInterval(timer);status();timer=setInterval(status,2000);
 es=new EventSource('/logs/stream?pin='+e);var box=q('log');
 es.onmessage=function(m){var b=box.scrollTop+box.clientHeight>=box.scrollHeight-30;box.appendChild(document.createTextNode(m.data+'\n'));
  while(box.childNodes.length>3000)box.removeChild(box.firstChild);if(b)box.scrollTop=box.scrollHeight}}
if(pin)go();
</script>"""
}
