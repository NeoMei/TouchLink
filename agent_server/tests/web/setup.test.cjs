const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const vm = require('node:vm');
const {resolve} = require('node:path');
const site = resolve(__dirname, '../../../site');
const html = readFileSync(resolve(site,'setup/index.html'), 'utf8');
const script = new vm.Script(html.match(/<script>([\s\S]*?)<\/script>/)[1]);
const mac='A8:12:34:56:78:90';
const query='?ble=TouchLink&mac='+mac;
function setup(search, agent='Android', store=new Map(), type='navigate') {
  const els={};
  for(const [,id] of html.matchAll(/id="([^"]+)"/g)) {
    els[id] = {events:{}, clicks:0, addEventListener(k,fn){this.events[k]=fn},
      before(){}, click(){this.clicks++;this.events.click?.()}};
  }
  const location={search, origin:'https://touchlink.quukk.com'};
  script.runInNewContext({location,window:{location},navigator:{userAgent:agent},URLSearchParams,
    document:{getElementById:id=>els[id]},performance:{getEntriesByType:()=>[{type}]},
    sessionStorage:{getItem:k=>store.get(k),setItem:(k,v)=>store.set(k,v)}});
  return {open:els['open-app-btn'].href, downloads:els['download-app'].clicks, guide:els.guide.textContent};
}
test('valid device starts Android download once, with a device-specific route back',()=>{
  const store=new Map();
  const r=setup(query,'Android',store);
  assert.equal(r.downloads,1);
  assert.ok(r.open.includes('mac='+encodeURIComponent(mac)));
  assert.ok(r.open.includes('package=com.touchlink.android;'));
  assert.match(html,/download href="\/download\/android"/);
  assert.equal(setup(query,'Android',store).downloads,0);
  assert.equal(setup(query,'Android',new Map(),'reload').downloads,0);
});
test('ordinary web visits, embedded browsers and malformed codes never initiate downloads',()=>{
  for (const q of ['', '?mac=foo', '?mac=00:00:00:00:00:00',query+'&mac='+mac,query+'&ble=x',query+'&url=x']) {
    const r=setup(q);
    assert.equal(r.downloads,0);
    assert.ok(!r.open.includes('mac='));
  }
  assert.equal(setup(query,'Desktop').downloads,0);
  const embedded=setup(query,'Android MicroMessenger');
  assert.equal(embedded.downloads,0);
  assert.ok(embedded.guide.includes('浏览器'));
  assert.ok(embedded.open.startsWith('touchlink://setup?'));
});
test('Android application identity is declared',()=>{
  const [entry]=JSON.parse(readFileSync(resolve(site,'.well-known/assetlinks.json')));
  assert.equal(entry.target.package_name, 'com.touchlink.android');
  assert.ok(entry.relation.includes('delegate_permission/common.handle_all_urls'));
  assert.match(entry.target.sha256_cert_fingerprints[0],/^([A-F0-9]{2}:){31}[A-F0-9]{2}$/);
});
