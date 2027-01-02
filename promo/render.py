from playwright.sync_api import sync_playwright
import os, pathlib
url = pathlib.Path('promo/index.html').resolve().as_uri()
os.makedirs('promo/out', exist_ok=True)
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b = p.chromium.launch(executable_path=CHROME, args=['--force-color-profile=srgb','--font-render-hinting=none','--hide-scrollbars'])
    pg = b.new_page(viewport={'width':1080,'height':1920}, device_scale_factor=2)
    pg.goto(url, wait_until='networkidle')
    pg.wait_for_timeout(800)
    slides = pg.query_selector_all('section.slide')
    print('slides:', len(slides))
    for s in slides:
        name = s.get_attribute('data-name')
        s.screenshot(path=f'promo/out/{name}.png')
        print('shot', name)
    b.close()
print('done')
