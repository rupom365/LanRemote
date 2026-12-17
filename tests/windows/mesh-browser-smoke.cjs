// Exercise the packaged viewer at an intercepted Mesh origin. No network or PC access.
const { chromium } = require('playwright-core');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const crypto = require('node:crypto');
const assert = require('node:assert/strict');

async function main() {
  const browser = await chromium.launch({channel:'chrome'});
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(8000);
    const origin = 'http://100.96.0.8:7575';
    const web = process.argv[2];
    let approved = false;
    let key;
    let nonce;
    const proofs = [];
    const failures = [];
    page.on('pageerror', e => failures.push(e.message));
    await page.route('**/*', async route => {
      const req = route.request();
      const url = new URL(req.url());
      if (url.origin !== origin) return route.abort();
      const path = url.pathname;
      if (path === '/api/hello') return route.fulfill({json:{deviceTrust:true, mesh:true, name:'Fixture'}});
      if (path === '/api/status') return route.fulfill({status:401,json:{authRequired:true}});
      if (path === '/api/trust') {
        const body = req.postDataJSON();
        if (!body.pair && (!approved || body.key !== key)) return route.fulfill({status:403,json:{error:'Not approved'}});
        if (body.action === 'challenge') {
          nonce = crypto.randomBytes(16).toString('hex');
          return route.fulfill({json:{nonce}});
        }
        const point = Buffer.from(body.key,'hex');
        const pub = crypto.createPublicKey({format:'jwk',key:{kty:'EC',crv:'P-256',
          x:point.subarray(0,32).toString('base64url'),y:point.subarray(32).toString('base64url')}});
        const purpose = body.pair ? 'mesh-pair' : 'mesh';
        const valid = body.nonce === nonce && crypto.verify('sha256',
          Buffer.from(['LanRemote-v1',purpose,nonce,body.key].join('|')),
          {key:pub,dsaEncoding:'ieee-p1363'},Buffer.from(body.signature,'hex'));
        if (!valid) return route.fulfill({status:401,json:{error:'Bad signature'}});
        proofs.push(purpose);
        key = body.key;
        return route.fulfill({json:body.pair ? {pending:true} : {ok:true}});
      }
      if (path.startsWith('/api/')) return route.fulfill({json:{}});
      const file = path === '/' ? 'index.html' : path.slice(1);
      if (!/^[a-zA-Z0-9_.-]+$/.test(file)) return route.abort();
      try { return route.fulfill({path:join(web,file)}); } catch { return route.abort(); }
    });
    await page.goto(origin);
    await page.waitForSelector('#pairDevice');
    assert.equal(await page.isVisible('#password'), false);
    await page.click('#pairDevice');
    await page.waitForSelector('#pairCode');
    const code = crypto.createHash('sha256').update(key).digest('hex').slice(0,12).toUpperCase().match(/..../g).join(' ');
    assert.ok((await page.textContent('#pairCode')).includes(code));
    approved = true;
    await page.reload();
    await page.waitForSelector('#pairDevice');
    assert.deepEqual(proofs,['mesh-pair','mesh']);
    assert.deepEqual(failures,[]);
    console.log('Browser Mesh enrollment, fingerprint and automatic login signatures verified.');
  } finally { await browser.close(); }
}
main().catch(e=>{console.error(e);process.exitCode=1});
