// The page's maths (docs/sweep/sweep-core.js) on its own: a simulated sweep must be found
// within 5 cm.  Run: node tests/sweep_core_test.js  (pytest runs it when node is installed)
const K = require('../docs/sweep/sweep-core.js');
let worst = 0;
for (const seed of [1, 2, 3]) {
  const d = K.demoSweep({ seed }), r = K.solve(d.meas, d.spacing);
  const e = K.norm(K.sub(r.point, d.src)); worst = Math.max(worst, e);
  console.log(`seed ${seed}: error ${(e * 100).toFixed(1)} cm, uncertainty ${(r.spread * 100).toFixed(0)} cm`);
}
if (!(worst < 0.05)) { console.error('FAIL: worst error ' + worst); process.exit(1); }
