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
    for name,sel in [('cover','.cover .logo-big'),('closer','.closer-logo'),('mark','.cover .mark-sm')]:
        el=pg.query_selector(sel)
        boxes[name]=el.bounding_box()
    b.close()
print(boxes)
logo=np.asarray(Image.open('promo/assets/hplay_logo.png').convert('RGBA').resize((300,300))).astype(float)
# use alpha mask region where logo opaque
mask=logo[:,:,3]>200
logo_rgb=logo[:,:,:3][mask]
print('logo opaque px', mask.sum(), 'mean', logo_rgb.mean(0))

def check(png, box, label):
    im=np.asarray(Image.open(png).convert('RGB')).astype(float)
    # device scale 2
    x,y,w,h=[box[k]*2 for k in ('x','y','width','height')]
    crop=im[int(y):int(y+h), int(x):int(x+w)]
    # resize crop to 300x300 and compare in masked region
    ci=np.asarray(Image.fromarray(crop.astype('uint8')).resize((300,300))).astype(float)
    diff=np.abs(ci[mask]-logo_rgb).mean()
    print(label,'crop',crop.shape,'mean abs diff vs logo(300) = %.1f'%diff, 'crop mean', crop.reshape(-1,3).mean(0))
check('promo/out/01-cover.png', boxes['cover'], 'cover logo-big')
check('promo/out/08-closer.png', boxes['closer'], 'closer logo')
check('promo/out/01-cover.png', boxes['mark'], 'cover mark-sm')
