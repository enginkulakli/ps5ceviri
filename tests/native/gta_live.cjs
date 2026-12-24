// Exercise the Kotlin server and the unmodified companion handlers over two live
// loopback connections. After initial render, observe actual DOM mutations.
const { chromium } = require("playwright-core");
const { spawn, execFileSync } = require("node:child_process");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const { once } = require("node:events");
const delay = ms => new Promise(resolve => setTimeout(resolve,ms));
const root = "companion-tv/Ps5AltyaziTV/";
const app = fs.readFileSync(root+"js/app.js","utf8");
const handlers = app.slice(app.indexOf("function clearSubtitle()"), app.indexOf("function retryConnection()"));
const reply = app.slice(app.indexOf("var data = JSON.parse(event.data);",app.indexOf("current.onmessage")),app.indexOf("handleSubtitle(data);",app.indexOf("current.onmessage"))+"handleSubtitle(data);".length);
assert.ok(handlers.includes("handleSubtitle") && reply.includes("renewPhone"));

async function scenario(browser, mode, port) {
  const proc = spawn("java",["-cp",process.env.LIVE_CP,"Gta29ChecksKt",String(port),mode],{stdio:["pipe","pipe","inherit"]});
  let ws, timer, ping;
  try {
    const started = await Promise.race([once(proc.stdout,"data"),once(proc,"exit").then(()=>["exit"])]);
    assert.match(String(started[0]),/READY/);
    const page = await browser.newPage({viewport:{width:1280,height:720}});
    await page.setContent('<div id="subtitle"></div><div id="textOverlay"></div>');
    await page.addStyleTag({path:root+"css/style.css"});
    await page.addScriptTag({path:root+"js/text-overlay.js"});
    await page.addScriptTag({content:`
      var byId = id=>document.getElementById(id), subtitleTimer=null, heartbeatSupported=false, lastReply=0;
      var overlay = new window.Ps5TextOverlay(byId("textOverlay"),window);
      var current = {send(){throw Error("unexpected phoneSync")}};
      ${handlers}
      window.receive = function(event){${reply}};
    `});
    let error, queue=Promise.resolve(), snapshots=0, leases=0;
    ws = new WebSocket("ws://127.0.0.1:"+port);
    ws.onmessage = event => {
      const m = JSON.parse(event.data);
      if (m.type==="overlay" || m.text) snapshots++;
      if (m.type==="refresh" || m.phoneTtl) leases++;
      queue=queue.then(()=>page.evaluate(data=>window.receive({data}),event.data)).catch(e=>{error=e});
    };
    await once(ws,"open");
    for (const msg of [{type:"hello",subtitleVersion:2},{type:"hello",subtitleVersion:3},{type:"phoneLease"}])
      ws.send(JSON.stringify(msg));
    const beat=()=>ws.send('{"type":"ping"}');
    const tick=()=>proc.stdin.write("tick\n");
    const pong=once(ws,"message");
    beat();
    await pong;
    tick();
    await page.waitForFunction(chat=>chat ? document.querySelectorAll("#textOverlay > div").length===5 :
      document.getElementById("subtitle").textContent==="Dışarıda buluşalım.",mode==="chat",{timeout:5000});
    await page.evaluate(()=>{
      window.changes=0;
      window.rows=Array.from(document.querySelectorAll("#textOverlay > div"));
      window.watch=new MutationObserver(records=>window.changes+=records.length);
      for(const id of ["subtitle","textOverlay"])
        watch.observe(document.getElementById(id),{attributes:true,subtree:true,childList:true,characterData:true});
    });
    const start=Date.now();
    timer=setInterval(tick,mode==="chat"?10500:150);
    ping=setInterval(beat,3000);
    await delay(60050);
    clearInterval(timer); clearInterval(ping);
    await queue;
    if(error) throw error;
    const mutations = await page.evaluate(()=>{watch.disconnect();return changes});
    console.log("29 WebSocket",mode,Date.now()-start,"ms",{snapshots,leases,mutations});
    assert.equal(mutations,0);
    assert.equal(snapshots,1);
    assert.ok(leases>5);
    proc.stdin.write("change\n");
    await page.waitForFunction(chat=>chat ?
      document.querySelectorAll("#textOverlay > div")[2]?.textContent==="Anahtarı al." :
      document.getElementById("subtitle").textContent==="Montunu getir.",mode==="chat",{timeout:3000});
    if(mode==="chat") assert.ok(await page.evaluate(()=>rows.every((el,i)=>el===document.querySelectorAll("#textOverlay > div")[i])));
    proc.stdin.write("clear\n");
    await page.waitForFunction(()=>!document.getElementById("subtitle").textContent && !document.getElementById("textOverlay").children.length,null,{timeout:3000});
    if(error) throw error;
    console.log("29 WebSocket",mode,"replacement and removal passed");
  } finally {
    clearInterval(timer); clearInterval(ping);
    ws?.close();
    proc.kill();
  }
}

(async()=>{
  const browser = await chromium.launch({executablePath:execFileSync("which",["google-chrome"],{encoding:"utf8"}).trim()});
  try { await Promise.all([scenario(browser,"caption",18871),scenario(browser,"chat",18872)]); }
  finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1;});
