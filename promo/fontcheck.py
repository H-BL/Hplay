from playwright.sync_api import sync_playwright
import pathlib
url = pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME)
    pg=b.new_page()
    pg.goto(url, wait_until='networkidle')
    r=pg.evaluate("""() => {
      const c=document.createElement('canvas').getContext('2d');
      function w(font){c.font='40px '+font; return c.measureText('车机投屏CarPlay').width;}
      const out={hiragino:w('"Hiragino Sans GB"'), sans:w('sans-serif'), bogus:w('"NoSuchFontXYZ"'),
        stheiti:w('"STHeiti Medium"'), pingfang:w('"PingFang SC"')};
      // computed font of h2
      const h2=document.querySelector('.head h2');
      out.h2font=getComputedStyle(h2).fontFamily;
      out.h2size=getComputedStyle(h2).fontSize;
      return out;
    }""")
    print(r)
    b.close()
