# -*- coding: utf-8 -*-
import base64
LOGO = 'data:image/png;base64,' + base64.b64encode(open('promo/assets/logo_fruit.png','rb').read()).decode()

def ic(paths, vb=24, w=2):
    return f'<svg viewBox="0 0 {vb} {vb}" fill="none" stroke="currentColor" stroke-width="{w}" stroke-linecap="round" stroke-linejoin="round">{paths}</svg>'

ICONS = {
 'wifi': ic('<path d="M2 8.5a15 15 0 0 1 20 0"/><path d="M5 12a10 10 0 0 1 14 0"/><path d="M8.5 15.5a5 5 0 0 1 7 0"/><circle cx="12" cy="19" r="1.4" fill="currentColor" stroke="none"/>'),
 'usb': ic('<path d="M12 21V7"/><circle cx="12" cy="21" r="1" fill="currentColor" stroke="none"/><path d="M12 7 8.5 11"/><path d="M12 7l3.5 4"/><rect x="10.5" y="3" width="3" height="4" rx="1"/><circle cx="8.5" cy="12" r="1.2" fill="currentColor" stroke="none"/><rect x="14" y="11" width="2.6" height="2.6" rx=".6" fill="currentColor" stroke="none"/>'),
 'phone': ic('<rect x="7" y="2.5" width="10" height="19" rx="2.4"/><path d="M10.5 5.2h3"/><circle cx="12" cy="18" r="1" fill="currentColor" stroke="none"/>'),
 'mirror': ic('<rect x="3" y="4" width="12" height="16" rx="2"/><rect x="14" y="8" width="7" height="12" rx="1.4"/><path d="M6.5 8h5"/>'),
 'play': ic('<rect x="2.5" y="4.5" width="19" height="15" rx="2.4"/><path d="M10 9.2l5 2.8-5 2.8z" fill="currentColor" stroke="none"/>'),
 'audio': ic('<path d="M4 9v6h3l4 3.5v-13L7 9z"/><path d="M15.5 8.5a5 5 0 0 1 0 7"/><path d="M18 6a8.5 8.5 0 0 1 0 12"/>'),
 'locate': ic('<path d="M12 21s6.5-5.7 6.5-11a6.5 6.5 0 1 0-13 0C5.5 15.3 12 21 12 21z"/><circle cx="12" cy="10" r="2.4"/>'),
 'power': ic('<path d="M12 3v8"/><path d="M6.5 6.2a8 8 0 1 0 11 0"/>'),
 'sliders': ic('<path d="M4 7h10"/><path d="M18 7h2"/><circle cx="16" cy="7" r="2"/><path d="M4 17h4"/><path d="M12 17h8"/><circle cx="10" cy="17" r="2"/>'),
 'gauge': ic('<path d="M4.5 17a8 8 0 1 1 15 0"/><path d="M12 13l3.5-3"/><circle cx="12" cy="17" r="1.3" fill="currentColor" stroke="none"/>'),
 'shield': ic('<path d="M12 3l7 3v5.5c0 4.2-3 7.4-7 8.5-4-1.1-7-4.3-7-8.5V6z"/><path d="M9 12l2 2 4-4.2"/>'),
 'bolt': ic('<path d="M13 2 4 14h7l-1 8 9-12h-7z" fill="currentColor" stroke="none"/>'),
 'cast': ic('<path d="M3 5h18v10h-7"/><path d="M3 9a6 6 0 0 1 6 6"/><path d="M3 13a2 2 0 0 1 2 2"/><rect x="3" y="19" width="2" height="2" rx="1" fill="currentColor" stroke="none"/>'),
 'grid': ic('<rect x="3.5" y="3.5" width="7" height="7" rx="1.6"/><rect x="13.5" y="3.5" width="7" height="7" rx="1.6"/><rect x="3.5" y="13.5" width="7" height="7" rx="1.6"/><rect x="13.5" y="13.5" width="7" height="7" rx="1.6"/>'),
 'check': ic('<path d="M5 12.5l4.2 4.2L19 7"/>'),
 'globe': ic('<circle cx="12" cy="12" r="8.5"/><path d="M3.5 12h17"/><path d="M12 3.5a13 13 0 0 1 0 17a13 13 0 0 1 0-17z"/>'),
}


def _tile(inner, grad, radius=22, uid=""):
    gid=f"__g{uid}"
    grad=grad.replace('id="__g"', f'id="{gid}"')
    return (f'<svg viewBox="0 0 100 100" class="apico"><defs>{grad}</defs>'
            f'<rect width="100" height="100" rx="{radius}" fill="url(#{gid})"/>{inner}</svg>')

def apple_icon(kind, uid=""):
    gid=f"__g{uid}"
    if kind=='phone':
        g=f'<linearGradient id="{gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#5BE07A"/><stop offset="1" stop-color="#2FBF52"/></linearGradient>'
        inner='<path d="M31 26c-3 0-7 4-7 10 0 20 20 40 40 40 6 0 10-4 10-7 0-3-9-11-12-11-2 0-4 4-6 4-5 0-14-9-14-14 0-2 4-4 4-6 0-3-8-12-11-12-1 0-2 0-4 0z" fill="#fff" transform="translate(2,-1)"/>'
        return _tile(inner,g,uid=uid)
    if kind=='messages':
        g=f'<linearGradient id="{gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#5BE07A"/><stop offset="1" stop-color="#2FBF52"/></linearGradient>'
        inner='<path d="M50 24c-15 0-27 10-27 23 0 8 5 15 12 19-1 5-4 9-8 12 6 0 12-3 16-7 2 0 5 1 7 1 15 0 27-10 27-23S65 24 50 24z" fill="#fff"/>'
        return _tile(inner,g,uid=uid)
    if kind=='maps':
        cid=f"__c{uid}"
        inner=('<rect width="100" height="100" rx="22" fill="#EDE7D8"/>'
               '<path d="M0 66 L34 52 L66 60 L100 44 L100 100 L0 100Z" fill="#CFE6C0"/>'
               '<path d="M22 100 L30 52 L52 30" stroke="#fff" stroke-width="6" fill="none"/>'
               '<path d="M52 30 L64 20" stroke="#fff" stroke-width="6" fill="none"/>'
               '<path d="M0 40 L100 24" stroke="#fff" stroke-width="5" fill="none" opacity=".8"/>'
               '<path d="M52 30 C64 44 66 58 60 76" stroke="#2F8BFF" stroke-width="6" fill="none" stroke-linecap="round"/>'
               '<circle cx="60" cy="78" r="9" fill="#FF3B30"/><circle cx="60" cy="78" r="3.5" fill="#fff"/>'
               '<circle cx="52" cy="30" r="7" fill="#2F8BFF"/><circle cx="52" cy="30" r="2.6" fill="#fff"/>')
        return ('<svg viewBox="0 0 100 100" class="apico">'
                f'<defs><clipPath id="{cid}"><rect width="100" height="100" rx="22"/></clipPath></defs>'
                f'<g clip-path="url(#{cid})">{inner}</g></svg>')
    if kind=='music':
        g=f'<linearGradient id="{gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#FB5C74"/><stop offset="1" stop-color="#FA2D48"/></linearGradient>'
        inner=('<path d="M64 24 L64 62" stroke="#fff" stroke-width="6" stroke-linecap="round"/>'
               '<path d="M42 34 L42 66" stroke="#fff" stroke-width="6" stroke-linecap="round"/>'
               '<path d="M42 34 L64 24" stroke="#fff" stroke-width="6" stroke-linecap="round"/>'
               '<circle cx="36" cy="68" r="8" fill="#fff"/><circle cx="58" cy="64" r="8" fill="#fff"/>')
        return _tile(inner,g,uid=uid)
    if kind=='podcasts':
        g=f'<linearGradient id="{gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#C07CFF"/><stop offset="1" stop-color="#8E44E8"/></linearGradient>'
        inner=('<circle cx="50" cy="42" r="10" fill="#fff"/>'
               '<path d="M50 54 L50 70" stroke="#fff" stroke-width="7" stroke-linecap="round"/>'
               '<path d="M36 40a14 14 0 0 0 28 0" stroke="#fff" stroke-width="4" fill="none" opacity=".85"/>'
               '<path d="M30 42a20 20 0 0 0 40 0" stroke="#fff" stroke-width="4" fill="none" opacity=".55"/>')
        return _tile(inner,g,uid=uid)
    if kind=='calendar':
        cid=f"__c{uid}"
        inner=('<rect x="0" y="0" width="100" height="26" fill="#FF3B30"/>'
               '<text x="50" y="74" font-size="44" font-weight="700" text-anchor="middle" fill="#1c1c1e" font-family="Arial">20</text>')
        return ('<svg viewBox="0 0 100 100" class="apico">'
                f'<defs><clipPath id="{cid}"><rect width="100" height="100" rx="22"/></clipPath></defs>'
                '<rect width="100" height="100" rx="22" fill="#fff"/>'
                f'<g clip-path="url(#{cid})">{inner}</g></svg>')
    if kind=='news':
        g=f'<linearGradient id="{gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#F2F2F2"/></linearGradient>'
        inner='<text x="50" y="70" font-size="52" font-weight="800" text-anchor="middle" fill="#FF3B30" font-family="Georgia,serif">N</text>'
        return _tile(inner,g,uid=uid)
    if kind=='settings':
        g=f'<linearGradient id="{gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#B9BCC4"/><stop offset="1" stop-color="#8A8E97"/></linearGradient>'
        inner=('<g fill="#fff"><circle cx="50" cy="50" r="10" fill="#8A8E97"/>'
               '<rect x="46" y="20" width="8" height="12" rx="2"/><rect x="46" y="68" width="8" height="12" rx="2"/>'
               '<rect x="20" y="46" width="12" height="8" rx="2"/><rect x="68" y="46" width="12" height="8" rx="2"/>'
               '<rect x="46" y="20" width="8" height="12" rx="2" transform="rotate(45 50 50)"/>'
               '<rect x="46" y="68" width="8" height="12" rx="2" transform="rotate(45 50 50)"/>'
               '<rect x="20" y="46" width="12" height="8" rx="2" transform="rotate(45 50 50)"/>'
               '<rect x="68" y="46" width="12" height="8" rx="2" transform="rotate(45 50 50)"/></g>')
        return _tile(inner,g,uid=uid)
    return ''

def cp_app(kind,label,uid):
    return f'<div class="cpapp"><div class="cpapp-ico">{apple_icon(kind,uid)}</div><div class="cpapp-lb">{label}</div></div>'

def apptile(glyph, label, color):
    return f'<div class="tile"><div class="tico" style="--c:{color}">{glyph}</div><div class="tlabel">{label}</div></div>'

def topbar(kicker, right_is_ver=False):
    if right_is_ver:
        right = f'<div class="ver">{kicker}</div>'
    else:
        right = f'<div class="kicker">{kicker}</div>'
    return f'''<div class="topbar"><div class="brand"><img src="{LOGO}" class="mark-sm"><span class="word-sm">Hplay</span></div>{right}</div>'''

def build():
    slides = []

    # 1 COVER
    slides.append(f'''
    <section class="slide cover" data-name="01-cover">
      <div class="bg"><div class="blob b1"></div><div class="blob b2"></div><div class="blob b3"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("v1.8.1 · 功能宣传", True)}
        <div class="stage-wrap">
          <div class="cover-hero">
            <div class="logo-halo"><img src="{LOGO}" class="logo-big"></div>
            <h1 class="cover-title">Hplay</h1>
            <div class="cover-sub">CARPLAY 接收端 &nbsp;·&nbsp; CARPLAY RECEIVER</div>
            <div class="lingos-badge"><span class="lq">适配</span><b>五菱 LingOS</b><span class="ldot">·</span><span class="len">Wuling LingOS</span></div>
            <p class="cover-tag">把 iPhone 的 CarPlay，<br>装进你的五菱车机</p>
          </div>
        </div>
        <div class="cover-pills">
          <span class="pill">{ICONS['wifi']}有线 / 无线</span>
          <span class="pill">{ICONS['grid']}CarPlay + CarLife</span>
          <span class="pill">{ICONS['mirror']}AirPlay 镜像</span>
          <span class="pill">{ICONS['play']}车内视频</span>
        </div>
        <div class="cover-foot">主要适配五菱 LingOS 车机 · Android 9 (API 28)+ · 开箱即用</div>
      </div>
    </section>''')

    # 2 CARPLAY
    tiles = ''.join([
        apptile(ICONS['locate'],'地图','#2f6bff'), apptile(ICONS['phone'],'电话','#25c55a'),
        apptile(ICONS['audio'],'音乐','#ff3b57'), apptile(ICONS['grid'],'信息','#25c55a'),
        apptile(ICONS['play'],'播客','#9b5cff'), apptile(ICONS['gauge'],'仪表','#ff9f0a')])
    slides.append(f'''
    <section class="slide" data-name="02-carplay">
      <div class="bg"><div class="blob b1"></div><div class="blob b3"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("01 · 核心")}
        <div class="head"><h2>iPhone 上车<br><span class="grad">秒变 CarPlay</span></h2>
          <p class="lead">有线 / 无线双通道，蓝牙配对即连。<br>原生 CarPlay 界面，语音、导航、音乐全都在。</p>
          <div class="cp-status"><span class="live"></span>CarPlay 已连接 · 无线</div></div>
        <div class="stage-wrap">
          <div class="device">
            <div class="device-screen cpr">
              <div class="cpr-status">
                <div class="cpr-time">9:41</div>
                <div class="cpr-sig">
                  <span class="bars"><i></i><i></i><i></i><i></i></span>
                  <span class="cpr-5g">5G</span>
                  <svg viewBox="0 0 24 24" class="cpr-wifi"><path d="M2 8.5a15 15 0 0 1 20 0" fill="none" stroke="#fff" stroke-width="2" stroke-linecap="round"/><path d="M5 12a10 10 0 0 1 14 0" fill="none" stroke="#fff" stroke-width="2" stroke-linecap="round"/><path d="M8.5 15.5a5 5 0 0 1 7 0" fill="none" stroke="#fff" stroke-width="2" stroke-linecap="round"/><circle cx="12" cy="19" r="1.6" fill="#fff"/></svg>
                  <span class="batt"><i></i></span>
                </div>
              </div>
              <div class="cpr-body">
                <div class="cpr-apps">
                  {cp_app('phone','电话',0)}
                  {cp_app('messages','信息',1)}
                  {cp_app('maps','地图',2)}
                  {cp_app('music','音乐',3)}
                  {cp_app('podcasts','播客',4)}
                  {cp_app('calendar','日历',5)}
                  {cp_app('news','新闻',6)}
                  {cp_app('settings','设置',7)}
                </div>
              </div>
              <div class="cpr-dots"><i class="on"></i><i></i></div>
            </div>
          </div>
        </div>
        <div class="feat-row">
          <div class="feat">{ICONS['wifi']}<b>无线热点直连</b><small>上车即连，无需插线</small></div>
          <div class="feat">{ICONS['usb']}<b>有线 USB</b><small>即插即用，稳定低延迟</small></div>
          <div class="feat">{ICONS['gauge']}<b>分辨率自适应</b><small>动态重握手到最佳画质</small></div>
        </div>
        <div class="osbar">{ICONS['check']}<span>主要适配 <b>五菱 LingOS</b> 车机系统 · 开箱即用</span></div>
      </div>
    </section>''')

    # 3 DUAL
    slides.append(f'''
    <section class="slide" data-name="03-dual">
      <div class="bg"><div class="blob b2"></div><div class="blob b4"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("02 · 双生态")}
        <div class="head"><h2>CarPlay 与 CarLife<br><span class="grad">一台车机全都要</span></h2>
          <p class="lead">内置 CarLife 引擎，协议一键热切换。<br>iPhone、安卓手机都能连，同一个入口随心切。</p></div>
        <div class="stage-wrap">
          <div class="dual">
            <div class="dual-card cp">
              <div class="dual-top"><span class="dot" style="--c:#6B3DF5"></span>CarPlay</div>
              <div class="dual-ico" style="--c:#6B3DF5">{ICONS['grid']}</div>
              <div class="dual-txt">Apple 原生车机体验<br>无线 / 有线</div>
            </div>
            <div class="switch-wrap"><div class="switch"><div class="knob"></div></div><span>一键切换</span></div>
            <div class="dual-card cl">
              <div class="dual-top"><span class="dot" style="--c:#2f8fff"></span>CarLife</div>
              <div class="dual-ico" style="--c:#2f8fff">{ICONS['cast']}</div>
              <div class="dual-txt">百度 CarLife 车机端<br>内置引擎免装</div>
            </div>
          </div>
        </div>
        <div class="feat-row">
          <div class="feat">{ICONS['bolt']}<b>协议热切换</b><small>无需重装，一键来回切</small></div>
          <div class="feat">{ICONS['shield']}<b>内置引擎</b><small>免额外安装 CarLife</small></div>
          <div class="feat">{ICONS['grid']}<b>双生态同入口</b><small>iPhone / 安卓都能连</small></div>
        </div>
      </div>
    </section>''')

    # 4 AIRPLAY
    slides.append(f'''
    <section class="slide" data-name="04-airplay">
      <div class="bg"><div class="blob b3"></div><div class="blob b1"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("03 · 同屏")}
        <div class="head"><h2>iPhone 屏幕<br><span class="grad">直接投上车机</span></h2>
          <p class="lead">AirPlay 镜像接收，悬浮窗叠加在 CarPlay 之上。<br>拖动、缩放、最小化，画面随手掌控。</p></div>
        <div class="stage-wrap">
          <div class="mirror-stage">
            <div class="carplay-under"></div>
            <div class="mirror-win">
              <div class="mw-bar"><span class="mw-dot"></span><span class="mw-dot"></span><span class="mw-dot"></span><span class="mw-title">iPhone 镜像</span><span class="mw-ctrls"><i></i><i></i></span></div>
              <div class="mw-body"><div class="mw-photo"></div><div class="mw-lines"><span></span><span></span><span class="short"></span></div></div>
            </div>
            <div class="mirror-badge">{ICONS['mirror']}<span>AirPlay 镜像中</span></div>
          </div>
        </div>
        <div class="feat-row">
          <div class="feat">{ICONS['mirror']}<b>悬浮窗叠加</b><small>不打断 CarPlay，随时看手机</small></div>
          <div class="feat">{ICONS['sliders']}<b>拖动 / 缩放</b><small>双指缩放，随手挪动</small></div>
          <div class="feat">{ICONS['cast']}<b>同机共存</b><small>与 CarPlay 并行运行</small></div>
        </div>
      </div>
    </section>''')

    # 5 VIDEO
    slides.append(f'''
    <section class="slide" data-name="05-video">
      <div class="bg"><div class="blob b4"></div><div class="blob b2"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("04 · 影音")}
        <div class="head"><h2>车内也能<br><span class="grad">看视频</span></h2>
          <p class="lead">VideoInCar：在同一 CarPlay 会话里播放网页视频。<br>半屏 / 全屏随心切，音频与 CarPlay 并存。</p></div>
        <div class="stage-wrap">
          <div class="video-stage">
            <div class="vs-under"></div>
            <div class="vs-player">
              <div class="vs-thumb"><div class="vs-playbtn">{ICONS['play']}</div><div class="vs-bar"><div class="vs-prog"></div></div></div>
              <div class="vs-meta"><b>视频播放</b><span>http(s) · 全屏</span></div>
            </div>
            <div class="video-badge">{ICONS['play']}<span>VideoInCar</span></div>
          </div>
        </div>
        <div class="feat-row">
          <div class="feat">{ICONS['play']}<b>半屏 / 全屏</b><small>画面大小随心切换</small></div>
          <div class="feat">{ICONS['audio']}<b>画面音频并存</b><small>看视频不打断 CarPlay 音频</small></div>
          <div class="feat">{ICONS['globe']}<b>网页视频</b><small>支持 http(s) 链接播放</small></div>
        </div>
      </div>
    </section>''')

    # 6 STABLE
    slides.append(f'''
    <section class="slide" data-name="06-stable">
      <div class="bg"><div class="blob b1"></div><div class="blob b3"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("05 · 稳定好用")}
        <div class="head"><h2>声音各归其位<br><span class="grad">上车即就绪</span></h2>
          <p class="lead">多通道音频、位置回传、开机自启保活，<br>每一处都替车机想好了。</p></div>
        <div class="stage-wrap">
          <div class="triple">
            <div class="tcard">
              <div class="tcard-ico" style="--c:#9b8cff">{ICONS['audio']}</div>
              <b>多通道音频</b><p>导航 / 音乐 / 通话分别路由到对应声道，互不打断。</p>
              <div class="chans"><span>导航</span><span>媒体</span><span>通话</span></div>
            </div>
            <div class="tcard">
              <div class="tcard-ico" style="--c:#38E1D0">{ICONS['locate']}</div>
              <b>位置回传</b><p>把车机 GPS 精确上报给 iPhone，导航定位更准。</p>
              <div class="chans"><span>GPS</span><span>精确定位</span></div>
            </div>
            <div class="tcard">
              <div class="tcard-ico" style="--c:#ffb35c">{ICONS['power']}</div>
              <b>开机自启 · 保活</b><p>上电唤醒自动拉回前台，熄火睡眠也不掉线。</p>
              <div class="chans"><span>自动启动</span><span>唤醒保活</span></div>
            </div>
          </div>
        </div>
        <div class="chip-row">
          <span class="chip">{ICONS['check']}蓝牙 CarPlay 音频（实验）</span>
          <span class="chip">{ICONS['check']}麦克风增益可调</span>
        </div>
      </div>
    </section>''')

    # 7 SETTINGS
    slides.append(f'''
    <section class="slide" data-name="07-settings">
      <div class="bg"><div class="blob b2"></div><div class="blob b4"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("06 · 高度可调")}
        <div class="head"><h2>为你的车机<br><span class="grad">量身定制</span></h2>
          <p class="lead">分辨率、CarPlay 尺寸、5GHz 热点、驾驶方向……<br>常用设置一屏搞定，高级选项折叠收纳。</p></div>
        <div class="stage-wrap">
          <div class="set-panel">
            <div class="set-row"><div class="set-l">{ICONS['gauge']}<span>分辨率</span></div><div class="set-r">1920×1080 <i>›</i></div></div>
            <div class="set-row"><div class="set-l">{ICONS['grid']}<span>CarPlay 尺寸</span></div><div class="set-r">中 <i>›</i></div></div>
            <div class="set-row"><div class="set-l">{ICONS['wifi']}<span>优先 5 GHz 热点</span></div><div class="set-r"><span class="toggle on"></span></div></div>
            <div class="set-row"><div class="set-l">{ICONS['sliders']}<span>驾驶方向</span></div><div class="set-r">左舵 <i>›</i></div></div>
            <div class="set-row"><div class="set-l">{ICONS['power']}<span>开机自动启动</span></div><div class="set-r"><span class="toggle on"></span></div></div>
            <div class="set-row"><div class="set-l">{ICONS['globe']}<span>界面语言</span></div><div class="set-r">简体中文 <i>›</i></div></div>
          </div>
        </div>
        <div class="chip-row">
          <span class="chip">{ICONS['check']}深浅色自适应</span>
          <span class="chip">{ICONS['check']}OEM 标签 / 图标自定义</span>
          <span class="chip">{ICONS['check']}中英双语</span>
        </div>
      </div>
    </section>''')

    # 8 CLOSER
    slides.append(f'''
    <section class="slide closer" data-name="08-closer">
      <div class="bg"><div class="blob b1"></div><div class="blob b2"></div><div class="blob b3"></div><div class="grid-lines"></div></div>
      <div class="pad">
        {topbar("GPLv3 · 开源", True)}
        <div class="stage-wrap">
          <div class="closer-hero">
            <img src="{LOGO}" class="closer-logo">
            <h1 class="closer-title">Hplay</h1>
            <p class="closer-tag">开箱即用的车机 CarPlay 接收端<br><span class="ct-lingos">主要适配 五菱 LingOS</span></p>
            <div class="stats">
              <div class="stat"><b>有线 / 无线</b><span>双通道连接</span></div>
              <div class="stat"><b>CarPlay + CarLife</b><span>双生态</span></div>
              <div class="stat"><b>Android 9+</b><span>广泛适配</span></div>
            </div>
          </div>
        </div>
        <div class="closer-foot">Hplay · CarPlay Receiver · 主要适配五菱 LingOS 车机</div>
      </div>
    </section>''')

    css = open('promo/style.css').read()
    doc = f'''<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=1080"><style>{css}</style></head><body>{''.join(slides)}</body></html>'''
    open('promo/index.html','w').write(doc)
    print('wrote promo/index.html', len(doc))

build()
