// Store screenshots: a headline over a real app screenshot in a phone frame. Usage: node make.js <shots dir> <out dir>
const { chromium } = require('playwright');
const fs = require('fs'), path = require('path');
const [shots, out] = process.argv.slice(2);
const slides = JSON.parse(fs.readFileSync(path.join(__dirname, 'slides.json'), 'utf8'));
(async () => {
  const b = await chromium.launch();
  const p = await b.newPage({ viewport: { width: 1080, height: 1920 }, deviceScaleFactor: 1 });
  fs.mkdirSync(out, { recursive: true });
  for (const [i, s] of slides.entries()) {
    const img = 'data:image/png;base64,' + fs.readFileSync(path.join(shots, s.shot + '.png')).toString('base64');
    await p.setContent(`<!doctype html><html dir="rtl"><head><meta charset="utf-8"><style>
@font-face{font-family:R;src:url(file://${__dirname}/rubik.ttf)}
body{margin:0;width:1080px;height:1920px;overflow:hidden;font-family:R,sans-serif;
 background:linear-gradient(170deg,${s.from} 0%,#1e1050 52%,#0d0824 100%);display:flex;flex-direction:column;align-items:center}
h1{margin:110px 60px 0;color:#fff;font-size:84px;font-weight:800;text-align:center;line-height:1.12}
p{margin:28px 80px 0;color:#e6defe;font-size:40px;text-align:center;line-height:1.35}
.phone{margin-top:70px;width:760px;flex:1;border-radius:70px 70px 0 0;border:14px solid #2a2050;border-bottom:0;overflow:hidden;background:#0d0824}
.phone img{width:100%;display:block}
</style></head><body><h1>${s.title}</h1><p>${s.sub}</p><div class="phone"><img src="${img}"></div></body></html>`,
      { waitUntil: 'load' });
    await p.evaluate(() => document.fonts.ready);
    await p.screenshot({ path: path.join(out, `store_${i + 1}.png`) });
  }
  await b.close();
})();
