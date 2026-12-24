// Render Kotlin wire fixtures with the actual companion JS and CSS, not a mock DOM.
const { chromium } = require("playwright-core");
const fs = require("node:fs");
const { execFileSync } = require("node:child_process");
const assert = require("node:assert/strict");

(async () => {
  const messages = JSON.parse(fs.readFileSync(process.env.GTA_FIXTURE, "utf8"));
  const browser = await chromium.launch({executablePath:execFileSync("which", ["google-chrome"], {encoding:"utf8"}).trim()});
  try {
    const page = await browser.newPage({viewport:{width:1280,height:720}});
    await page.setContent('<div id="textOverlay"></div>');
    const root = "companion-tv/Ps5AltyaziTV/";
    await page.addStyleTag({path:root + "css/style.css"});
    await page.addScriptTag({path:root + "js/text-overlay.js"});
    const paragraph = process.env.GTA_FIXTURE + ".long";
    if (fs.existsSync(paragraph)) {
      const data = JSON.parse(fs.readFileSync(paragraph,"utf8"));
      for (const width of [1920,1280]) {
        await page.setViewportSize({width,height:width*9/16});
        const font = await page.evaluate(message => {
          const layer = document.getElementById("textOverlay");
          const overlay = new window.Ps5TextOverlay(layer,window);
          if (!overlay.update(message) || layer.children.length!==4) throw Error("paragraph missing");
          let last = 0;
          for (const [i,b] of message.blocks.entries()) {
            const el = layer.children[i], r = el.getBoundingClientRect();
            if (r.right > b.x*innerWidth || Math.abs(r.y-b.y*innerHeight)>1 || r.top<last ||
                r.bottom>innerHeight || el.scrollHeight>el.clientHeight || el.scrollWidth>el.clientWidth ||
                el.textContent!==b.text) throw Error(JSON.stringify({i,b,rect:r.toJSON()}));
            last = r.bottom;
          }
          const size = parseFloat(getComputedStyle(layer.children[2]).fontSize);
          overlay.clear();
          return size;
        },data);
        console.log("Long message, width and font px",width,font);
        assert.ok(font>=width*9/16*.018);
      }
    }
    const mixed = process.env.GTA_FIXTURE + ".mixed";
    if (fs.existsSync(mixed)) {
      const data = JSON.parse(fs.readFileSync(mixed,"utf8"));
      for (const width of [1920,1280]) {
        await page.setViewportSize({width,height:width*9/16});
        await page.evaluate(message => {
          const layer=document.getElementById("textOverlay");
          const overlay=new window.Ps5TextOverlay(layer,window);
          if (!overlay.update(message) || layer.children.length!==4) throw Error("mixed overlay");
          for (const [i,b] of message.blocks.slice(0,3).entries()) {
            const el=layer.children[i], r=el.getBoundingClientRect();
            const gap=Math.max(.47414*innerWidth-r.right,r.left-.64440*innerWidth);
            if (gap<0 || gap>innerWidth*.1 || Math.abs(r.top-b.y*innerHeight)>1 ||
                el.textContent!==b.text || el.scrollHeight>el.clientHeight || el.scrollWidth>el.clientWidth)
              throw Error(JSON.stringify({i,gap,rect:r.toJSON(),b}));
          }
          overlay.clear();
        }, data);
        console.log("GTA mixed chat + HUD aligned at width",width);
      }
    }
    const result = await page.evaluate(async ([first,moved]) => {
      const layer = document.getElementById("textOverlay");
      const overlay = new window.Ps5TextOverlay(layer, window);
      function check(message, left) {
        if (!overlay.update(message) || layer.children.length !== 5) throw Error("missing chat");
        let prev = 0;
        for (const [i,b] of message.blocks.entries()) {
          const el = layer.children[i], r = el.getBoundingClientRect();
          const gap = left ? b.x*1280-r.right : r.left-(b.x+b.w)*1280;
          if (gap < 0 || gap > 128 || Math.abs(r.top-b.y*720)>1 || r.top<prev ||
              r.left<0 || r.right>1280 || r.bottom>720 || el.scrollWidth>el.clientWidth ||
              el.scrollHeight>el.clientHeight || el.textContent!==b.text || !r.width)
            throw Error(JSON.stringify({i,gap,rect:r.toJSON(),b}));
          prev = r.bottom;
        }
      }
      check(first,true);
      let changes = 0;
      const observer = new MutationObserver(records=>{changes+=records.length;});
      observer.observe(layer,{attributes:true,subtree:true,childList:true,characterData:true});
      const start = performance.now();
      for (let i=0; i<12; ++i) {
        await new Promise(resolve=>setTimeout(resolve,5000));
        if (!overlay.renewPhone(14000,5)) throw Error("lease lost");
        check(first,true);
      }
      changes+=observer.takeRecords().length;
      observer.disconnect();
      check(moved,false);
      return {elapsed:Math.round(performance.now()-start), changes};
    }, messages);
    assert.equal(result.changes,0);
    assert.ok(result.elapsed>=59950);
    console.log("GTA real-time Chromium: five rows aligned beside phone, movement to opposite side, DOM", result);
  } finally { await browser.close(); }
})().catch(error=>{console.error(error);process.exitCode=1;});
