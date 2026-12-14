package com.example.docreader.reader.slides

import com.example.docreader.reader.word.WordHtml
import java.util.Locale

/**
 * The slide viewer page. Slides are laid out at their real size and scaled to the screen.
 * Modes: "swipe" (one slide at a time), "scroll" (all slides in a column), "present" (full screen).
 * Talks to the app through the DRBridge JavaScript interface.
 */
object SlideHtml {

    class Slide(val html: String, val bg: String, val notes: String?, val hidden: Boolean)
    class Deck(val w: Double, val h: Double, val slides: List<Slide>, val paths: List<String> = emptyList())

    private fun f(d: Double) = String.format(Locale.US, "%.2f", d)

    fun build(deck: Deck, mode: String, notes: Boolean): String {
        val slidePaths = deck.paths
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,minimum-scale=1,maximum-scale=5\">")
        sb.append("<style>").append(CSS).append("</style></head>")
        sb.append("<body class=\"$mode${if (notes) " shownotes" else ""}\"><div id=\"deck\">")
        for ((i, s) in deck.slides.withIndex()) {
            val target = slidePaths.getOrNull(i)?.let { " data-path=\"${WordHtml.esc(it)}\"" } ?: ""
            sb.append("<div class=\"sw\" id=\"s${i + 1}\"$target${if (s.hidden) " data-hidden=\"1\"" else ""}>")
            sb.append("<div class=\"fr\"><div class=\"slide\" style=\"width:${f(deck.w)}px;height:${f(deck.h)}px;${s.bg}\">")
            sb.append(s.html)
            sb.append("</div></div>")
            if (s.notes != null) sb.append("<div class=\"notes\">${WordHtml.esc(s.notes)}</div>")
            sb.append("</div>")
        }
        if (deck.slides.isEmpty()) sb.append("<div class=\"empty\">This presentation has no slides.</div>")
        sb.append("</div><div id=\"thumbs\"></div>")
        sb.append("<script>var DR_W=${f(deck.w)},DR_H=${f(deck.h)};").append(JS).append("</script></body></html>")
        return sb.toString()
    }

    fun message(title: String, text: String): String =
        "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"></head>" +
            "<body style=\"font-family:sans-serif;padding:32px 24px;color:#333;background:#fff\"><h3>${WordHtml.esc(title)}</h3>" +
            "<p>${WordHtml.esc(text)}</p></body></html>"

    private const val CSS = """
html,body{margin:0;padding:0;height:100%;overflow:hidden;background:#202124;-webkit-text-size-adjust:none;text-size-adjust:none}
#deck{position:absolute;left:0;top:0;right:0;bottom:0;overflow:auto;-webkit-overflow-scrolling:touch}
body.swipe #deck,body.present #deck{display:flex;overflow-x:auto;overflow-y:hidden;scroll-snap-type:x mandatory;scrollbar-width:none}
body.swipe #deck::-webkit-scrollbar,body.present #deck::-webkit-scrollbar{display:none}
body.swipe .sw,body.present .sw{flex:0 0 100%;width:100%;height:100%;scroll-snap-align:center;scroll-snap-stop:always;display:flex;flex-direction:column;align-items:center;justify-content:center;box-sizing:border-box}
body.scroll .sw{display:flex;flex-direction:column;align-items:center;padding:6px 0;content-visibility:auto;contain-intrinsic-size:auto 300px}
body.present{background:#000}
.fr{position:relative;overflow:hidden;background:#fff;box-shadow:0 2px 10px rgba(0,0,0,.5);flex:none}
body.present .fr{box-shadow:none}
.slide{position:absolute;left:0;top:0;transform-origin:0 0;overflow:hidden;background:#fff;font-family:Carlito,Roboto,sans-serif;color:#000}
.notes{display:none;box-sizing:border-box;color:#e8eaed;background:#303134;padding:8px 12px;font:14px/1.4 sans-serif;white-space:pre-wrap;margin-top:8px;border-radius:6px;overflow:auto;flex:none}
body.shownotes:not(.present) .notes{display:block}
.empty{color:#ccc;font:16px sans-serif;padding:40px;text-align:center;width:100%}
.s{position:absolute;box-sizing:border-box}
.s>svg{position:absolute;left:0;top:0;width:100%;height:100%;overflow:visible}
.t{position:absolute;left:0;top:0;right:0;bottom:0;display:flex;flex-direction:column;box-sizing:border-box;overflow:visible;overflow-wrap:break-word;--k:1}
.t p,.tc p{margin:0}
.ti{flex:none}
.tbl{border-collapse:collapse;table-layout:fixed}
.tbl td{box-sizing:border-box;overflow:hidden;overflow-wrap:break-word}
.tc{--k:1}
.ph{position:absolute;left:0;top:0;right:0;bottom:0;display:flex;align-items:center;justify-content:center;border:1px dashed #999;color:#777;font:14px sans-serif;background:rgba(240,240,240,.6)}
.err{position:absolute;left:0;top:0;right:0;bottom:0;display:flex;align-items:center;justify-content:center;color:#777;font:24px sans-serif}
.chart svg{width:100%!important;height:100%!important;max-width:none!important;margin:0!important}
.sa{max-width:100%;margin:0 auto}.sa-in{position:relative;width:100%;height:0}
.sa-s{position:absolute;box-sizing:border-box;display:flex;align-items:center;justify-content:center;text-align:center;overflow:hidden;line-height:1.15;padding:2px}
.sa-list{display:flex;flex-wrap:wrap;gap:6px}.sa-list span{color:#fff;padding:8px 12px;border-radius:6px;font-size:14pt}
a{color:inherit}
#thumbs{position:fixed;left:0;top:0;right:0;bottom:0;background:#202124;overflow:auto;display:none;z-index:9;padding:12px;box-sizing:border-box}
#thumbs.on{display:grid;grid-template-columns:repeat(auto-fill,minmax(140px,1fr));gap:14px;align-content:start}
.th{cursor:pointer;content-visibility:auto;contain-intrinsic-size:auto 120px}
.th .fr{width:100%;box-shadow:0 1px 4px rgba(0,0,0,.6)}
.th.cur .fr{outline:3px solid #8ab4f8;outline-offset:1px}
.th .n{color:#bdc1c6;font:12px sans-serif;text-align:center;margin-top:5px}
.th[data-hidden] .fr{opacity:.45}
"""

    private const val JS = """
(function(){
var deck=document.getElementById('deck'),thumbs=document.getElementById('thumbs');
var sws=[].slice.call(deck.querySelectorAll('.sw'));
var cur=-1,timer=0,built=false;
function mode(){var c=document.body.classList;return c.contains('scroll')?'scroll':c.contains('present')?'present':'swipe';}
function bridge(fn,a,b){try{if(window.DRBridge)window.DRBridge[fn](a,b);}catch(e){}}
function fitText(root){
  var els=root.querySelectorAll('.t[data-fit]');
  for(var i=0;i<els.length;i++){var el=els[i];if(el.getAttribute('data-done'))continue;
    var ti=el.firstElementChild;if(!ti)continue;
    var cs=getComputedStyle(el),avail=el.clientHeight-parseFloat(cs.paddingTop)-parseFloat(cs.paddingBottom);
    var k=1,n=0;while(ti.offsetHeight>avail+1&&k>0.45&&n<14){k-=0.05;n++;el.style.setProperty('--k',k.toFixed(2));}
    el.setAttribute('data-done','1');}
}
function layout(){
  var m=mode(),vw=deck.clientWidth,vh=deck.clientHeight,notes=document.body.classList.contains('shownotes')&&m!='present';
  for(var i=0;i<sws.length;i++){var sw=sws[i],fr=sw.firstElementChild,nt=sw.querySelector('.notes'),s;
    if(m=='scroll'){s=(vw-12)/DR_W;}
    else{var pad=m=='present'?0:16,avail=vh-pad;
      if(nt&&notes){nt.style.maxHeight=Math.round(vh*0.3)+'px';avail-=Math.min(nt.scrollHeight,vh*0.3)+8;}
      s=Math.min((vw-pad)/DR_W,avail/DR_H);}
    if(!(s>0))s=0.1;
    fr.style.width=(DR_W*s)+'px';fr.style.height=(DR_H*s)+'px';fr.firstElementChild.style.transform='scale('+s+')';
    if(nt)nt.style.width=(DR_W*s)+'px';}
}
function index(){
  if(!sws.length)return 0;
  if(mode()=='scroll'){var mid=deck.scrollTop+deck.clientHeight/3,best=0;for(var i=0;i<sws.length;i++){if(sws[i].offsetTop<=mid)best=i;else break;}return best;}
  return Math.max(0,Math.min(sws.length-1,Math.round(deck.scrollLeft/Math.max(1,deck.clientWidth))));
}
function report(){var i=index();if(i!=cur){cur=i;if(sws[i])fitText(sws[i]);if(sws[i+1])fitText(sws[i+1]);bridge('onSlide',i,sws.length);}}
deck.addEventListener('scroll',function(){clearTimeout(timer);timer=setTimeout(report,80);},{passive:true});
function go(i,smooth){
  if(!sws.length)return;i=Math.max(0,Math.min(sws.length-1,i));
  var b=smooth?'smooth':'auto';
  if(mode()=='scroll')deck.scrollTo({top:sws[i].offsetTop-6,behavior:b});else deck.scrollTo({left:i*deck.clientWidth,behavior:b});
  if(!smooth){cur=-1;setTimeout(report,20);}
}
function step(d){
  var i=index()+d;
  if(mode()=='present'){while(sws[i]&&sws[i].getAttribute('data-hidden'))i+=d;}
  if(i>=0&&i<sws.length)go(i,true);
}
function setMode(m){var at=cur<0?index():cur;var c=document.body.classList;c.remove('swipe','scroll','present');c.add(m);layout();go(at,false);}
function setNotes(on){var at=cur<0?index():cur;document.body.classList.toggle('shownotes',!!on);layout();go(at,false);}
function buildThumbs(){
  if(built)return;built=true;
  for(var i=0;i<sws.length;i++){(function(i){
    var th=document.createElement('div');th.className='th';if(sws[i].getAttribute('data-hidden'))th.setAttribute('data-hidden','1');
    var fr=sws[i].firstElementChild.cloneNode(true);fr.style.width='';fr.style.height='';th.appendChild(fr);
    var n=document.createElement('div');n.className='n';n.textContent=(i+1)+(sws[i].getAttribute('data-hidden')?' (hidden)':'');th.appendChild(n);
    th.onclick=function(){showThumbs(false);go(i,false);};
    thumbs.appendChild(th);})(i);}
}
function sizeThumbs(){
  var ths=thumbs.children;
  for(var i=0;i<ths.length;i++){var fr=ths[i].firstElementChild,w=fr.clientWidth||140,s=w/DR_W;
    fr.style.height=(DR_H*s)+'px';fr.firstElementChild.style.transform='scale('+s+')';
    ths[i].classList.toggle('cur',i==cur);}
}
function showThumbs(on){
  if(on){buildThumbs();thumbs.classList.add('on');sizeThumbs();fitText(thumbs);
    var c=thumbs.children[cur];if(c)c.scrollIntoView({block:'center'});}
  else{thumbs.classList.remove('on');bridge('onThumbs',0,0);}
}
deck.addEventListener('click',function(e){
  var a=e.target.closest?e.target.closest('a'):null;
  if(a){var g=a.getAttribute('data-go'),p=a.getAttribute('data-slide');
    if(g){e.preventDefault();if(g=='next')step(1);else if(g=='prev')step(-1);else if(g=='first')go(0,true);else go(sws.length-1,true);return;}
    if(p){e.preventDefault();for(var i=0;i<sws.length;i++)if(sws[i].getAttribute('data-path')==p){go(i,true);break;}return;}
    return;}
  if(mode()=='present'){if(e.clientX<deck.clientWidth/3)step(-1);else step(1);}
  else bridge('onTap',0,0);
});
document.addEventListener('keydown',function(e){
  if(e.key=='ArrowRight'||e.key=='PageDown'||e.key==' ')step(1);else if(e.key=='ArrowLeft'||e.key=='PageUp')step(-1);
});
var rz=0;window.addEventListener('resize',function(){clearTimeout(rz);rz=setTimeout(function(){var at=cur<0?index():cur;layout();go(at,false);if(thumbs.classList.contains('on'))sizeThumbs();},60);});
window.DR={go:function(i){go(i,false);},next:function(){step(1);},prev:function(){step(-1);},setMode:setMode,setNotes:setNotes,thumbs:showThumbs,
  count:function(){return sws.length;},current:function(){return cur;}};
layout();go(0,false);
var fq=0;(function bg(){if(fq>=sws.length)return;var e=Math.min(sws.length,fq+4);for(;fq<e;fq++)fitText(sws[fq]);setTimeout(bg,40);})();
})();
"""
}
