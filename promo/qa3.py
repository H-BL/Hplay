from playwright.sync_api import sync_playwright
import pathlib
url = pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME)
    pg=b.new_page(viewport={'width':1080,'height':1920})
    pg.goto(url, wait_until='networkidle'); pg.wait_for_timeout(300)
    r=pg.evaluate("""() => {
      const out=[];
      document.querySelectorAll('section.slide').forEach(s=>{
        const sr=s.getBoundingClientRect();
        const issues=[];
        // container clipping
        s.querySelectorAll('.device-screen,.mirror-stage,.video-stage,.vs-player,.dual-card,.tcard,.set-panel,.cp-grid,.cp-dock').forEach(el=>{
          if(el.scrollHeight>el.clientHeight+2){issues.push({type:'vclip',cls:el.className.toString().slice(0,30),sh:el.scrollHeight,ch:el.clientHeight});}
          if(el.scrollWidth>el.clientWidth+2){issues.push({type:'hclip',cls:el.className.toString().slice(0,30),sw:el.scrollWidth,cw:el.clientWidth});}
        });
        // children beyond slide bounds (excluding blobs)
        s.querySelectorAll('.pad *').forEach(el=>{
          const b=el.getBoundingClientRect();
          if(b.width===0&&b.height===0)return;
          if(b.bottom-sr.top>1920+1||b.right-sr.left>1080+1||b.left-sr.left<-1||b.top-sr.top<-1){
            if(!/blob/.test(el.className)) issues.push({type:'outside',cls:el.className.toString().slice(0,30),t:Math.round(b.top-sr.top),b:Math.round(b.bottom-sr.top),l:Math.round(b.left-sr.left),r:Math.round(b.right-sr.left)});
          }
        });
        out.push({name:s.getAttribute('data-name'),issues});
      });
      return out;
    }""")
    for d in r:
        print("==",d['name'],len(d['issues']))
        for i in d['issues']: print("   ",i)
    b.close()
