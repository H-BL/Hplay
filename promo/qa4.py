from playwright.sync_api import sync_playwright
import pathlib
url=pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME)
    pg=b.new_page(viewport={'width':1080,'height':1920})
    pg.goto(url,wait_until='networkidle');pg.wait_for_timeout(300)
    r=pg.evaluate("""()=>{
      const res={};
      ['01-cover','02-carplay','08-closer'].forEach(n=>{
        const s=document.querySelector('[data-name="'+n+'"]');
        const sr=s.getBoundingClientRect();
        const ling=[...s.querySelectorAll('.lingos-badge,.osbar,.ct-lingos')].map(el=>{
          const b=el.getBoundingClientRect();
          return {txt:el.textContent.trim().slice(0,40), t:Math.round(b.top-sr.top), b:Math.round(b.bottom-sr.top), w:Math.round(b.width), inSlide:(b.top>=sr.top-1&&b.bottom<=sr.bottom+1)};
        });
        res[n]=ling;
      });
      return res;
    }""")
    for k,v in r.items():
        print("==",k)
        for x in v: print("   ",x)
    b.close()
