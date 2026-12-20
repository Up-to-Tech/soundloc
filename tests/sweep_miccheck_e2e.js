// Mic check on a phone whose default mic gives one channel and whose second input gives
// two: the page must block the sweep, then find the second input and go on to calibration.
// Run:  (cd docs && python3 -m http.server 8811) &  node tests/sweep_miccheck_e2e.js
const { chromium } = require('playwright');
const URL = process.env.SWEEP_URL || 'http://localhost:8811/sweep/';
const mock = () => {
  const ac = new AudioContext();
  const make = stereo => {
    const buf = ac.createBuffer(1, ac.sampleRate * 2, ac.sampleRate), d = buf.getChannelData(0);
    for (let i = 0; i < d.length; i++) d[i] = Math.random() * 2 - 1;
    const src = ac.createBufferSource(); src.buffer = buf; src.loop = true;
    const dl = ac.createDelay(0.01); dl.delayTime.value = stereo ? 0.0002 : 0;
    const mg = ac.createChannelMerger(2), dest = ac.createMediaStreamDestination(); dest.channelCount = 2;
    src.connect(mg, 0, 0); src.connect(dl); dl.connect(mg, 0, 1); mg.connect(dest); src.start();
    return dest.stream;
  };
  navigator.mediaDevices.enumerateDevices = async () => [
    { kind: 'audioinput', deviceId: 'default', label: 'Default' },
    { kind: 'audioinput', deviceId: 'cam', label: 'Camcorder' }];
  navigator.mediaDevices.getUserMedia = async c => {
    await ac.resume();
    const id = c.audio.deviceId && c.audio.deviceId.exact;
    if (id === 'cam' && c.audio.channelCount && c.audio.channelCount.exact) throw Object.assign(new Error('x'), { name: 'OverconstrainedError' });
    return make(id === 'cam');
  };
  Object.defineProperty(navigator, 'xr', { configurable: true, value: { isSessionSupported: async () => true } });
  localStorage.setItem('soundloc-phone-cal', JSON.stringify({ spacing: 0.15, offset: 0 }));
};
(async () => {
  const b = await chromium.launch({ args: ['--autoplay-policy=no-user-gesture-required'] });
  const p = await (await b.newContext({ viewport: { width: 412, height: 915 } })).newPage();
  const errs = []; p.on('pageerror', e => errs.push(e.message));
  await p.addInitScript(mock);
  await p.goto(URL);
  await p.click('#start');
  await p.waitForSelector('#mic:not([hidden])', { timeout: 10000 });
  const blocked = await p.evaluate(() => document.getElementById('arstart').disabled);
  if (process.env.SHOT) await p.screenshot({ path: process.env.SHOT + '-1.png' });
  await p.click('#miccheck');
  await p.waitForSelector('#cal:not([hidden])', { timeout: 30000 });
  const rows = await p.$$eval('#microws li', l => l.map(x => x.textContent));
  const saved = await p.evaluate(() => localStorage.getItem('soundloc-sweep-mic'));
  await p.click('#calskip'); await p.waitForTimeout(2500);
  const ok = await p.evaluate(() => ({ stereo: window.__sweep.stereo, enabled: !document.getElementById('arstart').disabled }));
  if (process.env.SHOT) await p.screenshot({ path: process.env.SHOT + '-2.png' });
  console.log(JSON.stringify({ blocked, rows, saved, ok }), 'errors:', errs);
  await b.close();
  if (errs.length || !blocked || !ok.stereo || !ok.enabled || !/cam/.test(saved)) process.exit(1);
})();
