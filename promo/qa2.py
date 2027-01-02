from playwright.sync_api import sync_playwright
import pathlib
url = pathlib.Path('promo/index.html').resolve().as_uri()
CHROME="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=CHROME,args=['--hide-scrollbars'])
    pg=b.new_page(viewport={'width':1080,'height':1920})
    pg.goto(url, wait_until='networkidle'); pg.wait_for_timeout(400)
    data=pg.evaluate("""() => {
      const res=[];
      document.querySelectorAll('section.slide').forEach(s=>{
        const sr=s.getBoundingClientRect();
        const pad=s.querySelector('.pad');
        const kids=[...pad.children].map(el=>{
          const r=el.getBoundingClientRect();
          return {cls:el.className.toString().slice(0,26), t:Math.round(r.top-sr.top), b:Math.round(r.bottom-sr.top), h:Math.round(r.height)};
        });
        // overlaps
        let ov=[];
        for(let i=0;i<kids.length;i++)for(let j=i+1;j<kids.length;j++){
          const a=kids[i],c=kids[j];
          if(a.b>c.t+1 && c.b>a.t+1){ov.push([a.cls+'#'+a.t+'-'+a.b, c.cls+'#'+c.t+'-'+c.b]);}
        }
        const imgs=[...s.querySelectorAll('img')].map(im=>({w:im.naturalWidth,h:im.naturalHeight,cls:im.className}));
        res.push({name:s.getAttribute('data-name'),kids,ov,imgs,lastBottom:Math.max(...kids.map(k=>k.b))});
      });
      return res;
    }""")
    for d in data:
        print("=====",d['name'],"lastBottom",d['lastBottom'],"/1920")
        for k in d['kids']: print("   ",k['cls'],k['t'],"->",k['b'],"(h%d)"%k['h'])
        for o in d['ov']: print("   !!OVERLAP",o)
        for im in d['imgs']: print("   img",im['cls'],im['w'],im['h'])
    b.close()
