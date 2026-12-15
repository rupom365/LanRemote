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
    await page.goto(address);
    await page.fill('#password',password);
    await page.click('#authSubmit');
    await page.waitForFunction(() => document.querySelector('video').currentTime > 0.2);
    await page.waitForSelector('#viewOnly');
    const focusPath = await page.evaluate(async () => {
      const { current } = await import('/session.js');
      return '/api/sessions/' + encodeURIComponent(current.id) + '/text-focus';
    });
    assert.equal((await page.request.get(address + focusPath)).status(), 403);
    console.log('Received video width',await page.locator('video').evaluate(v => v.videoWidth));
    if (process.env.LANREMOTE_TEST_AUDIO === '1') {
      const stats = () => page.evaluate(async () => {
        const {current} = await import('/session.js');
        const audio = document.querySelector('#remoteAudio');
        const report = [...(await current.pc.getStats()).values()].find(
          r => r.type === 'inbound-rtp' && r.kind === 'audio');
        return { muted:audio.muted, paused:audio.paused, tracks:audio.srcObject?.getAudioTracks().length, time:audio.currentTime,
          received:report?.packetsReceived || 0, energy:report?.totalAudioEnergy || 0,
          samples:report?.totalSamplesReceived || 0 };
      });
      await page.waitForTimeout(600);
      const before = await stats();
      console.log('Before tone', before);
      const tone = spawn('python',['-c',`
import io, math, struct, wave, winsound
buf=io.BytesIO()
with wave.open(buf,'wb') as wav:
    wav.setparams((1,2,48000,0,'NONE',''))
    wav.writeframes(b''.join(struct.pack('<h',int(950*math.sin(2*math.pi*520*i/48000)*min(1,i/720,(48000-i)/720))) for i in range(48000)))
winsound.PlaySound(buf.getvalue(), winsound.SND_MEMORY)
`],{stdio:'inherit'});
      assert.equal((await once(tone,'exit'))[0],0);
      await page.waitForTimeout(650);
      const after = await stats();
      console.log('After tone', after);
      assert.ok(after.energy > before.energy && after.samples > before.samples, 'No decoded system audio');
      assert.equal(after.tracks,1);
      assert.ok(after.time > before.time);
      assert.equal(after.paused,false);
      assert.equal(after.muted,false);
      await page.evaluate(()=>document.querySelector('#sound').click());
      assert.equal((await stats()).muted,true);
      await page.evaluate(()=>document.querySelector('#sound').click());
      assert.equal((await stats()).muted,false);
    }
    await post('/api/direct', {allowInput:true,allowFiles:false,allowClipboard:false});
    await page.waitForSelector('body.no-files.no-clipboard', {state:'attached'});
    const focus = await page.request.get(address + focusPath);
    assert.equal(focus.status(), 200);
    assert.equal(typeof (await focus.json()).editable, 'boolean');
    await post('/api/direct', {allowInput:false});
    await page.waitForSelector('#viewOnly');
    await post('/api/kick', {all:true});
    await page.getByText('Disconnected by the host PC').waitFor();
    await page.waitForTimeout(1500);
    await page.getByText('Disconnected by the host PC').waitFor();
    await page.click('#reconnect');
    await page.waitForFunction(() => document.querySelector('video').currentTime > 0.2);
    await page.evaluate(() => document.querySelector('#logout').click());
    await page.getByText('Signed out').waitFor();
    assert.equal((await page.request.get(address + '/api/status')).status(),401);
    assert.deepEqual(errors, []);
    console.log('Sign-in, playback, permissions, kick, manual reconnect and logout passed.');
  } finally {
    await browser?.close();
    fixture.stdin.end('stop\n');
    if (fixture.exitCode === null) await once(fixture, 'exit');
    rmSync(dir, {recursive:true,force:true});
  }
}
test().catch(error => {console.error(error); process.exitCode=1;});
