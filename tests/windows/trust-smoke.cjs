/** Optional Chrome smoke test. Pass the loopback test executable and packaged Web directory. */
const { chromium } = require('playwright-core');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { randomBytes } = require('node:crypto');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join, resolve } = require('node:path');
const assert = require('node:assert/strict');
const net = require('node:net');

async function test() {
  const [, , host, web] = process.argv;
  const listener = net.createServer();
  listener.listen(0, '127.0.0.1');
  await once(listener, 'listening');
  const port = listener.address().port;
  listener.close();
  const dir = mkdtempSync(join(tmpdir(), 'lanremote-smoke-'));
  const fixture = spawn(host, [resolve(web), dir], { stdio: ['pipe', 'pipe', 'inherit'] });
  let browser;
  try {
    const [line] = await once(fixture.stdout, 'data');
    const origin = 'http://127.0.0.1:' + String(line).trim();
    const post = async (path, body) => {
      const res = await fetch(origin + path, { method:'POST', headers:{Origin:origin}, body:JSON.stringify(body) });
      assert.equal(res.status, 200);
    };
    const password = randomBytes(16).toString('hex');
    await post('/api/direct', { enabled:true, requirePassword:true, password, allowInput:false, port });
    browser = await chromium.launch({channel:'chrome'});
    const page = await browser.newPage({viewport:{width:360,height:740},hasTouch:true,isMobile:true});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.setDefaultTimeout(18000);
    const address = 'http://127.0.0.1:' + port;
    const manage = (action, id) => post('/api/trust/manage', {action, id});
    const trust = async () => (await (await fetch(origin+'/api/status')).json()).direct.trust;
    const status = async client => (await client.request.get(address + '/api/status')).status();
    const crypto = require('node:crypto');
    const {publicKey,privateKey} = crypto.generateKeyPairSync('ec',{namedCurve:'prime256v1'});
    const key = publicKey.export({type:'spki',format:'der'}).subarray(-64).toString('hex');
    const request = data => fetch(address+'/api/trust', {
      method:'POST',headers:{Origin:address},body:JSON.stringify({key,...data})
    });
    async function proof(pair) {
      const challenge = await request({action:'challenge',pair});
      assert.equal(challenge.status,200);
      const {nonce} = await challenge.json();
      const input = Buffer.from('LanRemote-v1|' + (pair?'pair':'login') + '|' + nonce + '|' + key);
      const signature = crypto.sign('sha256',input,{key:privateKey,dsaEncoding:'ieee-p1363'}).toString('hex');
      return {action:'prove',pair,nonce,signature};
    }
    assert.equal((await request({action:'challenge',pair:true})).status,403);
    await manage('begin');
    const pending = await proof(true);
    assert.equal((await request(pending)).status,200);
    assert.equal((await request({action:'challenge'})).status,401);
    const testId = (await trust()).pending.id;
    await manage('approve',testId);
    const forged = await proof(false);
    assert.equal((await request({...forged,signature:'00'.repeat(64)})).status,401);
    assert.equal((await request(forged)).status,401);
    const valid = await proof(false);
    assert.equal((await request(valid)).status,200);
    assert.equal((await request(valid)).status,401);
    const outstanding = await proof(false);
    await manage('revoke',testId);
    assert.equal((await request(outstanding)).status,401);
    await manage('begin');
    await page.goto(address);
    await page.click('#pairDevice');
    await page.waitForSelector('#pairCode');
    const {id} = (await trust()).pending;
    assert.ok((await page.textContent('#pairCode')).includes(id.slice(0,12).toUpperCase().match(/..../g).join(' ')));
    assert.equal(await status(page),401);
    assert.equal((await page.request.post(address+'/api/trust/manage', {
      headers:{Origin:address}, data:{action:'approve',id}
    })).status(),403);
    await manage('approve',id);
    await page.click('#pairDevice');
    const playing = () => page.waitForFunction(() => document.querySelector('video').currentTime > 0.2);
    await playing();
    const other = await browser.newPage();
    await other.goto(address);
    await other.waitForSelector('#password');
    assert.equal(await status(other),401);
    await page.context().clearCookies();
    await page.reload();
    await playing();
    assert.equal(await status(page),200);
    const auth = await other.request.post(address + '/api/auth', {headers:{Origin:address},data:{password}});
    assert.equal(auth.status(),200);
    assert.equal(await status(other),200);
    await manage('revoke',id);
    await page.getByText('Disconnected by the host PC').waitFor();
    assert.equal(await status(page),401);
    assert.equal(await status(other),200);
    await page.reload();
    await page.waitForSelector('#password');
    assert.equal((await trust()).devices.length,0);
    assert.deepEqual(errors, []);
    console.log('Approval, same-IP isolation, cookie-free reconnect, revoke and password fallback passed.');
  } finally {
    await browser?.close();
    fixture.stdin.end('stop\n');
    if (fixture.exitCode === null) await once(fixture, 'exit');
    rmSync(dir, {recursive:true,force:true});
  }
}
test().catch(error => {console.error(error); process.exitCode=1;});
