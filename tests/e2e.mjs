// Two-client E2E with a local MQTT-over-WebSocket broker (test only).
// Bundle copy points BROKERS at the local broker; app logic untouched.
import http from 'http'; import fs from 'fs'; import crypto from 'crypto';
import { spawn } from 'child_process';
let bundle = fs.readFileSync(new URL('../app/src/main/assets/bundle.html',
  import.meta.url), 'utf8');
bundle = bundle.replace(/const BROKERS = \[[\s\S]*?\];/,
  'const BROKERS = ["ws://127.0.0.1:18713/mqtt"];');
const subs = new Map(); const retained = new Map();
function wsSend(sock, data){
  const len = data.length; let head;
  if (len < 126) head = Buffer.from([0x82, len]);
  else if (len < 65536){ head = Buffer.alloc(4);
    head[0]=0x82; head[1]=126; head.writeUInt16BE(len,2); }
  else { head = Buffer.alloc(10); head[0]=0x82; head[1]=127;
    head.writeBigUInt64BE(BigInt(len),2); }
  sock.write(Buffer.concat([head, data]));
}
function mqttPacket(type, body){
  const out=[type]; let n=body.length;
  do { let d=n%128; n=Math.floor(n/128); if(n>0)d|=0x80; out.push(d);} while(n>0);
  return Buffer.concat([Buffer.from(out), body]);
}
function readStr(buf, off){ const l=buf.readUInt16BE(off);
  return [buf.slice(off+2, off+2+l).toString(), off+2+l]; }
function encStr(s){ const b=Buffer.from(s); const h=Buffer.alloc(2);
  h.writeUInt16BE(b.length); return Buffer.concat([h,b]); }
let brokerPid = 1;
function deliver(topic, payload, retain){
  if (retain) retained.set(topic, payload);
  for (const [sock, topics] of subs){
    if (!topics.has(topic)) continue;
    const pid = brokerPid = brokerPid % 65000 + 1;
    wsSend(sock, mqttPacket(retain ? 0x33 : 0x32, Buffer.concat(
      [encStr(topic), Buffer.from([pid>>8, pid&255]), payload])));
  }
}
function handleMqtt(sock, buf){
  let off = 0;
  while (off < buf.length){
    const type = buf[off] >> 4, flags = buf[off] & 15;
    let len = 0, mult = 1, i = off + 1;
    while (true){ const d = buf[i++]; len += (d & 127) * mult;
      if (!(d & 128)) break; mult *= 128; }
    if (buf.length < i + len) break;
    const body = buf.slice(i, i + len); off = i + len;
    if (type === 1) wsSend(sock, mqttPacket(0x20, Buffer.from([0,0])));
    else if (type === 8){
      const pid = body.readUInt16BE(0); let o = 2;
      const topics = subs.get(sock) || new Set();
      while (o < body.length){ const [t, no] = readStr(body, o);
        topics.add(t); o = no + 1;
        if (retained.has(t)) setTimeout(() =>
          deliver(t, retained.get(t), true), 50); }
      subs.set(sock, topics);
      wsSend(sock, mqttPacket(0x90, Buffer.from([pid>>8, pid&255, 1])));
    } else if (type === 3){
      const [topic, o] = readStr(body, 0);
      const qos = (flags >> 1) & 3; let p = o;
      if (qos > 0){ const pid = body.readUInt16BE(p); p += 2;
        wsSend(sock, mqttPacket(0x40, Buffer.from([pid>>8, pid&255]))); }
      deliver(topic, body.slice(p), !!(flags & 1));
    } else if (type === 12) wsSend(sock, mqttPacket(0xD0, Buffer.alloc(0)));
  }
  return buf.slice(off);
}
const broker = http.createServer();
broker.on('upgrade', (req, sock) => {
  const accept = crypto.createHash('sha1').update(
    req.headers['sec-websocket-key'] +
    '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  sock.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n' +
    'Connection: Upgrade\r\nSec-WebSocket-Accept: ' + accept +
    '\r\nSec-WebSocket-Protocol: mqtt\r\n\r\n');
  let buf = Buffer.alloc(0), mqttBuf = Buffer.alloc(0);
  sock.on('data', chunk => {
    buf = Buffer.concat([buf, chunk]);
    while (buf.length >= 2){
      const op = buf[0] & 15, masked = buf[1] & 128;
      let len = buf[1] & 127, o = 2;
      if (len === 126){ if (buf.length < 4) return;
        len = buf.readUInt16BE(2); o = 4; }
      else if (len === 127){ if (buf.length < 10) return;
        len = Number(buf.readBigUInt64BE(2)); o = 10; }
      const maskLen = masked ? 4 : 0;
      if (buf.length < o + maskLen + len) return;
      let payload = buf.slice(o + maskLen, o + maskLen + len);
      if (masked){ const mask = buf.slice(o, o+4);
        payload = Buffer.from(payload.map((b,i)=>b^mask[i%4])); }
      buf = buf.slice(o + maskLen + len);
      if (op === 8){ sock.end(); return; }
      if (op === 2 || op === 1)
        mqttBuf = handleMqtt(sock, Buffer.concat([mqttBuf, payload]));
    }
  });
  sock.on('close', () => subs.delete(sock));
  sock.on('error', () => subs.delete(sock));
});
await new Promise(r => broker.listen(18713, r));
const srv = http.createServer((req,res)=>{
  res.writeHead(200,{'Content-Type':'text/html'}); res.end(bundle); });
await new Promise(r => srv.listen(18711, r));
const chrome = spawn(process.env.HOME +
  '/.cache/ms-playwright/chromium-1248/chrome-linux64/chrome',
  ['--headless=new','--no-sandbox','--disable-gpu',
   '--remote-debugging-port=18712','--user-data-dir=/tmp/moku-e2e-profile2',
   'about:blank'], {stdio:'ignore'});
const sleep = ms => new Promise(r=>setTimeout(r,ms));
async function newPage(url){
  let t;
  for (let i=0;i<40;i++){ try {
    const r = await fetch('http://127.0.0.1:18712/json/new?' +
      encodeURIComponent(url), {method:'PUT'});
    if (r.ok){ t = await r.json(); break; }
  } catch(e){} await sleep(500); }
  const ws = new WebSocket(t.webSocketDebuggerUrl);
  await new Promise((res,rej)=>{ws.onopen=res; ws.onerror=rej;});
  let id=0; const pending={};
  ws.onmessage = ev => { const m=JSON.parse(ev.data);
    if (m.id && pending[m.id]){ pending[m.id](m); delete pending[m.id]; } };
  const call=(method,params={})=>new Promise(res=>{ const i=++id;
    pending[i]=res; ws.send(JSON.stringify({id:i,method,params})); });
  await call('Runtime.enable'); await call('Page.enable');
  const ev = async expr => {
    const m = await call('Runtime.evaluate',
      {expression:expr, awaitPromise:true, returnByValue:true});
    if (m.result?.exceptionDetails) throw new Error(
      m.result.exceptionDetails.exception?.description || 'eval error');
    return m.result?.result?.value;
  };
  const waitFor = async (expr,label,ms=30000)=>{
    const t0=Date.now();
    while (Date.now()-t0<ms){
      try{ if (await ev(expr)) return true; }catch(e){}
      await sleep(500);
    }
    console.log('TIMEOUT:',label); return false;
  };
  return {ev, waitFor, call};
}
const results=[];
const check=(n,ok)=>{results.push([n,!!ok]);console.log(ok?'PASS':'FAIL',n);};
try{
  const A = await newPage('http://127.0.0.1:18711/');
  const B = await newPage('http://localhost:18711/');
  await sleep(1200);
  for (const [P,name] of [[A,'Alice'],[B,'Bob']]){
    await P.waitFor(`!!document.getElementById('firstName')`,name+' setup',20000);
    await P.ev(`document.getElementById('firstName').value='${name}';
      document.getElementById('firstNameBtn').click(); true`);
  }
  check('A connected', await A.waitFor(
    `document.getElementById('connStatus').textContent.includes('Connected')`,'A conn'));
  check('B connected', await B.waitFor(
    `document.getElementById('connStatus').textContent.includes('Connected')`,'B conn'));
  const codeA = await A.ev(`document.getElementById('settingsBtn').click();
    document.getElementById('myCode').textContent.trim()`);
  check('code 6 chars', /^[A-Z0-9]{6}$/.test(codeA));
  await A.ev(`goHome(); true`);
  await B.ev(`document.getElementById('fabNew').click(); true`);
  await sleep(500);
  await B.ev(`document.getElementById('fabCodeInput').value='${codeA}';
    fabSendInvite(); true`);
  check('request reaches A', await A.waitFor(
    `document.getElementById('requestsBox').textContent.includes('Bob')`,'req'));
  await A.ev(`document.querySelector('#requestsBox .btn.mint').click(); true`);
  check('accept opens chat on B', await B.waitFor(
    `document.getElementById('chatList').textContent.includes('Alice') &&
     !document.getElementById('chatList').textContent.includes('Waiting')`,'accept'));
  await B.ev(`document.querySelector('#chatList .chatitem').click(); true`);
  await sleep(700);
  check('no back arrow in chat header', await B.ev(
    `!document.getElementById('backBtn')`));
  await B.ev(`const i=document.getElementById('msgInput');
    i.value='Hello Alice E2E'; i.dispatchEvent(new Event('input'));
    document.getElementById('sendBtn').click(); true`);
  check('message B->A', await A.waitFor(
    `document.body.textContent.includes('Hello Alice E2E')`,'msg BA'));
  await A.ev(`const i=document.getElementById('msgInput');
    i.value='Reply from Alice'; i.dispatchEvent(new Event('input'));
    document.getElementById('sendBtn').click(); true`);
  check('message A->B', await B.waitFor(
    `document.body.textContent.includes('Reply from Alice')`,'msg AB'));
  await A.ev(`localStorage.setItem('moku_dp',
    'data:image/jpeg;base64,/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAUAQEAAAAAAAAAAAAAAAAAAAAA/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AvwH/2Q==');
    Object.keys(peers).forEach(sendProfile); true`);
  check('DP reaches B', await B.waitFor(
    `!!document.querySelector('#chatAvatar img') ||
     !!document.querySelector('#chatList .avatar img')`,'dp'));
  // keyboard simulation: shrink viewport height, header must stay visible
  await B.call('Emulation.setDeviceMetricsOverride',
    {width:390,height:420,deviceScaleFactor:2,mobile:true});
  await sleep(700);
  check('header visible with keyboard-height viewport', await B.ev(
    `const r=document.getElementById('chatHead').getBoundingClientRect();
     r.top >= 0 && r.bottom <= innerHeight`));
  const shot = await B.call('Page.captureScreenshot',{format:'png'});
  fs.writeFileSync(new URL('../moku-chat-190.png', import.meta.url),
    Buffer.from(shot.result.data,'base64'));
  await B.call('Emulation.setDeviceMetricsOverride',
    {width:390,height:780,deviceScaleFactor:2,mobile:true});
  await sleep(500);
  check('back from chat goes home', await B.ev(
    `window.__mokuBack() === true &&
     document.getElementById('homeScreen').classList.contains('active')`));
  check('no green presence dots', await B.ev(
    `!document.querySelector('.presenceDot')`));
  const shot2 = await B.call('Page.captureScreenshot',{format:'png'});
  fs.writeFileSync(new URL('../moku-home-190.png', import.meta.url),
    Buffer.from(shot2.result.data,'base64'));
  console.log('screenshots saved');
}catch(e){ console.log('E2E ERROR', e.message); }
const failed=results.filter(r=>!r[1]);
console.log(results.length<12?'E2E INCOMPLETE':failed.length?
  `E2E FAILED: ${failed.map(f=>f[0]).join(', ')}`:'E2E ALL PASSED');
chrome.kill(); srv.close(); broker.close();
process.exit(failed.length||results.length<12?1:0);
