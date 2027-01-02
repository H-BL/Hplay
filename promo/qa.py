from playwright.sync_api import sync_playwright
import pathlib, json
url = pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME,args=['--hide-scrollbars'])
    pg=b.new_page(viewport={'width':1080,'height':1920})
    pg.goto(url, wait_until='networkidle'); pg.wait_for_timeout(400)
    data=pg.evaluate("""() => {
      const out=[];
      document.querySelectorAll('section.slide').forEach(s=>{
        const sr=s.getBoundingClientRect();
        const W=sr.width,H=sr.height;
        let over=[];
        s.querySelectorAll('*').forEach(el=>{
          const r=el.getBoundingClientRect();
          if(r.width===0&&r.height===0) return;
          // relative to slide
          const top=r.top-sr.top, left=r.left-sr.left, right=r.right-sr.left, bot=r.bottom-sr.top;
          if(right>W+1||bot>H+1||left<-1||top<-1){
            over.push({tag:el.tagName,cls:el.className.toString().slice(0,40),t:Math.round(top),l:Math.round(left),r:Math.round(right),b:Math.round(bot)});
          }
        });
        // text overflow
        let txt=[];
        s.querySelectorAll('h1,h2,p,b,small,span,.lead,.tlabel,.dual-txt').forEach(el=>{
          if(el.scrollWidth>el.clientWidth+2 && el.clientWidth>0){txt.push({cls:el.className.toString().slice(0,30),sw:el.scrollWidth,cw:el.clientWidth,txt:el.textContent.slice(0,20)})}
        });
        out.push({name:s.getAttribute('data-name'),over:over.slice(0,12),overCount:over.length,txt:txt.slice(0,8)});
      });
      return out;
    }""")
    for d in data:
        print("==",d['name'],"overflow:",d['overCount'])
        for o in d['over']: print("   OVER",o)
        for t in d['txt']: print("   TXT ",t)
    b.close()
