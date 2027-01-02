from playwright.sync_api import sync_playwright
import pathlib
url = pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME)
    pg=b.new_page(viewport={'width':1080,'height':1920})
    errs=[]
    pg.on('console', lambda m: errs.append(m.type+':'+m.text) if m.type in ('error','warning') else None)
    pg.goto(url, wait_until='networkidle'); pg.wait_for_timeout(400)
    r=pg.evaluate("""() => {
      const g=(sel,prop)=>{const el=document.querySelector(sel);return el?getComputedStyle(el)[prop]:'NONE';}
      return {
        tico_bg: g('.tico','backgroundImage').slice(0,60),
        tico_bgcolor: g('.tico','backgroundColor'),
        dock_bg: g('.dock-ico','backgroundImage').slice(0,50),
        grad_color: g('.grad','webkitTextFillColor'),
        grad_bg: g('.grad','backgroundImage').slice(0,50),
        toggle_after: g('.toggle.on','backgroundColor'),
        switch_bg: g('.switch','backgroundImage').slice(0,60),
        device_badge: g('.device-badge','backgroundImage').slice(0,60),
        chip_svg: g('.chip svg','color'),
      };
    }""")
    print(r)
    print("console errors/warnings:", errs[:10])
    b.close()
