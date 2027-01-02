from playwright.sync_api import sync_playwright
from PIL import Image
import pathlib, numpy as np
url = pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
boxes={}
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME)
    pg=b.new_page(viewport={'width':1080,'height':1920})
    pg.goto(url, wait_until='networkidle'); pg.wait_for_timeout(300)
    for name,sel in [('cover','.cover .logo-big'),('mark','.cover .mark-sm'),('closer','.closer-logo')]:
        boxes[name]=pg.query_selector(sel).bounding_box()
    b.close()
print(boxes)
src=Image.open('promo/assets/logo_fruit.png').convert('RGBA').resize((300,300))
src_a=np.asarray(src)[:,:,3]
mask=src_a>60
src_rgb=np.asarray(src)[:,:,:3][mask].astype(float)
def check(png,box,label):
    im=np.asarray(Image.open(png).convert('RGB')).astype(float)
    x,y,w,h=[box[k]*2 for k in ('x','y','width','height')]
    crop=im[int(y):int(y+h),int(x):int(x+w)]
    ci=np.asarray(Image.fromarray(crop.astype('uint8')).resize((300,300))).astype(float)
    # only compare where source is opaque
    diff=np.abs(ci[mask]-src_rgb).mean()
    print(f"{label}: crop{crop.shape} diff={diff:.1f}")
check('promo/out/01-cover.png',boxes['cover'],'cover logo-big')
check('promo/out/01-cover.png',boxes['mark'],'cover mark-sm')
check('promo/out/08-closer.png',boxes['closer'],'closer logo')
