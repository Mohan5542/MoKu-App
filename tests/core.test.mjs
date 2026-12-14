// Unit tests for MoKu bundle core: code format, chunking, version compare,
// MQTT packet codec, and the ECDH + AES-GCM encryption roundtrip.
import { readFileSync } from "node:fs";
import assert from "node:assert";

const html = readFileSync(new URL("../app/src/main/assets/bundle.html", import.meta.url), "utf8");
const core = html.split("/*CORE-START*/")[1].split("/*CORE-END*/")[0];
const fn = new Function(core + `
  return { bytesToCode, normalizeCode, b64encode, b64decode, splitChunks,
           compareVersion, mqttPacket, mqttParse, mqttParsePublish,
           mqttEncStr, mqttEncLen, shouldSendSeen, tickState };`);
const C = fn();

// code format
const code = C.bytesToCode(new Uint8Array([1,2,3,4,5,6,7,8,9,10]));
assert.match(code, /^[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}$/, code);
assert.equal(C.normalizeCode(code.toLowerCase().replace(/-/g, "")), code);
assert.equal(C.normalizeCode("short"), null);
assert.equal(C.normalizeCode("!!!!-!!!!-!!!!-!!!!"), null);
console.log("code ok:", code);

// base64 roundtrip incl. large
const big = new Uint8Array(100000).map((_, i) => i % 251);
assert.deepEqual(C.b64decode(C.b64encode(big)), big);
console.log("base64 ok");

// chunking reassembles exactly
const s = "x".repeat(50000) + "END";
assert.equal(C.splitChunks(s, 15000).join(""), s);
assert.equal(C.splitChunks("", 15000).length, 1);
console.log("chunks ok");

// version compare
assert.equal(C.compareVersion("1.0.1", "1.0.0"), 1);
assert.equal(C.compareVersion("1.0.0", "1.0.0"), 0);
assert.equal(C.compareVersion("1.9.9", "2.0.0"), -1);
assert.equal(C.compareVersion("1.10.0", "1.9.0"), 1);
console.log("version ok");

// MQTT publish packet roundtrip (QoS1)
const topic = "moku1/abc123/in";
const payload = JSON.stringify({ t: "msg", ct: "aGVsbG8=" });
const body = [...C.mqttEncStr(topic), 0, 7, ...new TextEncoder().encode(payload)];
const pkt = C.mqttPacket(0x32, body);
const parsed = C.mqttParse(pkt);
assert.equal(parsed.type, 3);
assert.equal(parsed.total, pkt.length);
const pub = C.mqttParsePublish(parsed.flags, parsed.body);
assert.equal(pub.topic, topic);
assert.equal(pub.pid, 7);
assert.equal(new TextDecoder().decode(pub.payload), payload);
// incomplete packet -> null
assert.equal(C.mqttParse(pkt.slice(0, 5)), null);
// two packets back-to-back parse sequentially
const two = new Uint8Array([...pkt, ...pkt]);
const first = C.mqttParse(two);
const second = C.mqttParse(two.slice(first.total));
assert.equal(second.type, 3);
console.log("mqtt codec ok");

// ECDH P-256 + AES-GCM roundtrip (same as bundle identity flow)
const subtle = globalThis.crypto.subtle;
async function identity(){
  const kp = await subtle.generateKey({ name: "ECDH", namedCurve: "P-256" },
    true, ["deriveKey", "deriveBits"]);
  return {
    pubJwk: await subtle.exportKey("jwk", kp.publicKey),
    privJwk: await subtle.exportKey("jwk", kp.privateKey)
  };
}
async function shared(me, peerPubJwk){
  const priv = await subtle.importKey("jwk", me.privJwk,
    { name: "ECDH", namedCurve: "P-256" }, false, ["deriveKey"]);
  const pub = await subtle.importKey("jwk", peerPubJwk,
    { name: "ECDH", namedCurve: "P-256" }, false, []);
  return subtle.deriveKey({ name: "ECDH", public: pub }, priv,
    { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
}
const A = await identity(), B = await identity();
const keyAB = await shared(A, B.pubJwk);
const keyBA = await shared(B, A.pubJwk);
const iv = globalThis.crypto.getRandomValues(new Uint8Array(12));
const ct = await subtle.encrypt({ name: "AES-GCM", iv }, keyAB,
  new TextEncoder().encode(JSON.stringify({ kind: "text", text: "hello MoKu" })));
const pt = await subtle.decrypt({ name: "AES-GCM", iv }, keyBA, ct);
assert.equal(JSON.parse(new TextDecoder().decode(pt)).text, "hello MoKu");
// wrong third party cannot decrypt
const Eve = await identity();
const keyEve = await shared(Eve, A.pubJwk);
await assert.rejects(subtle.decrypt({ name: "AES-GCM", iv }, keyEve, ct));
console.log("e2e encryption ok");

// blue ticks only when actually viewing the chat
assert.equal(C.shouldSendSeen(true, true, true, true, false), true);
assert.equal(C.shouldSendSeen(true, false, true, true, false), false); // app background
assert.equal(C.shouldSendSeen(true, true, false, true, false), false); // chat not open
assert.equal(C.shouldSendSeen(true, true, true, false, false), false); // other chat
assert.equal(C.shouldSendSeen(false, true, true, true, false), false); // receipts off
assert.equal(C.shouldSendSeen(true, true, true, true, true), false);   // lock screen
assert.equal(C.tickState("queued"), "clock");
assert.equal(C.tickState("sent"), "grey-single");
assert.equal(C.tickState("delivered"), "grey-double");
assert.equal(C.tickState("seen"), "blue-double");
console.log("tick logic ok");

console.log("ALL CORE TESTS PASSED");
