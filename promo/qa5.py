from playwright.sync_api import sync_playwright
import pathlib
url=pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME)
    pg=b.new_page(viewport={'width':1080,'height':1920})
    pg.goto(url,wait_until='networkidle');pg.wait_for_timeout(300)
    r=pg.evaluate("""()=>{
      const s=document.querySelector('[data-name="02-carplay"]');
      const sr=s.getBoundingClientRect();
      const out={};
      const body=s.querySelector('.cpr-body'); const apps=s.querySelector('.cpr-apps');
      const scr=s.querySelector('.device-screen');
      out.scr={h:Math.round(scr.getBoundingClientRect().height), sh:scr.scrollHeight, ch:scr.clientHeight};
      out.body={h:Math.round(body.getBoundingClientRect().height)};
      out.apps={h:Math.round(apps.getBoundingClientRect().height), sh:apps.scrollHeight, ch:apps.clientHeight};
      out.appsBottom=Math.round(apps.getBoundingClientRect().bottom - scr.getBoundingClientRect().top);
      out.dots=Math.round(s.querySelector('.cpr-dots').getBoundingClientRect().bottom - scr.getBoundingClientRect().top);
      // icon fill colors sanity: check a few computed backgrounds not needed
      out.icons=s.querySelectorAll('.cpapp').length;
      return out;
    }""")
    print(r)
    b.close()
