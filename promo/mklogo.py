from playwright.sync_api import sync_playwright
import pathlib
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
url=pathlib.Path('promo/assets/fruit.svg').resolve().as_uri()
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME)
    pg=b.new_page(viewport={'width':1000,'height':1000}, device_scale_factor=1)
    pg.goto(url, wait_until='networkidle')
    pg.wait_for_timeout(200)
    pg.screenshot(path='promo/assets/logo_fruit.png', omit_background=True)
    b.close()
from PIL import Image
im=Image.open('promo/assets/logo_fruit.png')
print('logo_fruit', im.size, im.mode)
# crop to content bbox
bbox=im.split()[-1].getbbox()
im=im.crop(bbox)
print('cropped', im.size, bbox)
# pad square
w,h=im.size; s=max(w,h)
canvas=Image.new('RGBA',(s,s),(0,0,0,0))
canvas.paste(im,((s-w)//2,(s-h)//2))
canvas.save('promo/assets/logo_fruit.png')
print('final', canvas.size)
