package com.example.docreader.reader.word

/** Page size and margins in CSS pixels (96 per inch; 1 px = 15 twips). */
data class PageSetup(
    val width: Int,
    val height: Int,
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int,
    val headerDist: Int,
    val footerDist: Int
) {
    companion object {
        /** A4 with Word's default 1-inch margins. */
        val DEFAULT = PageSetup(794, 1123, 96, 96, 96, 96, 48, 48)

        fun fromTwips(w: Int?, h: Int?, t: Int?, b: Int?, l: Int?, r: Int?, hd: Int?, fd: Int?): PageSetup {
            fun px(v: Int?, def: Int) = if (v == null || v <= 0) def else v / 15
            val d = DEFAULT
            return PageSetup(
                px(w, d.width).coerceIn(200, 3000), px(h, d.height).coerceIn(200, 4000),
                px(t, d.top), px(b, d.bottom), px(l, d.left), px(r, d.right),
                px(hd, d.headerDist), px(fd, d.footerDist)
            )
        }
    }
}

/** Builds the final HTML page: the document flows into real pages with headers, footers and page numbers. */
object WordHtml {

    /** Marks a forced page break between blocks. */
    const val PAGE_BREAK = "<div class=\"page-break\"></div>"

    fun esc(s: String?): String =
        (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** A CSS font list for a Word font name, with look-alike fallbacks available on Android. */
    fun cssFont(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val n = name.lowercase()
        val generic = when {
            n.contains("courier") || n.contains("consolas") || n.contains("mono") || n.contains("lucida console") -> "monospace"
            n.contains("times") || n.contains("cambria") || n.contains("georgia") || n.contains("garamond") ||
                n.contains("book") || n.contains("serif") && !n.contains("sans") || n.contains("palatino") -> "serif"
            else -> "sans-serif"
        }
        val lookAlike = when {
            n.startsWith("calibri") -> "Carlito, "
            n.startsWith("cambria") -> "Caladea, "
            n.startsWith("times") -> "'Liberation Serif', 'Noto Serif', "
            n.startsWith("arial") || n.startsWith("helvetica") -> "'Liberation Sans', Roboto, "
            n.contains("mangal") || n.contains("devanagari") || n.contains("kokila") || n.contains("aparajita") ->
                "'Noto Sans Devanagari', "
            else -> ""
        }
        return "'${name.replace("'", "")}', $lookAlike$generic"
    }

    fun build(
        page: PageSetup,
        body: String,
        header: String? = null,
        footer: String? = null,
        firstHeader: String? = null,
        firstFooter: String? = null,
        defaultFont: String? = null,
        defaultSizePt: Float = 11f,
        extraCss: String = ""
    ): String {
        val viewport = page.width + 32
        val sb = StringBuilder(body.length + 8000)
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=$viewport, user-scalable=yes\">")
        sb.append("<style>")
        sb.append("html{-webkit-text-size-adjust:none;text-size-adjust:none}")
        sb.append("body{margin:0;padding:16px 0;background:#e3e6eb;color:#000;")
        sb.append("font-family:${cssFont(defaultFont) ?: "Carlito, Roboto, sans-serif"};font-size:${defaultSizePt}pt;line-height:1.17}")
        sb.append(".page{position:relative;background:#fff;margin:0 auto 16px auto;box-sizing:border-box;")
        sb.append("box-shadow:0 2px 8px rgba(0,0,0,.18);width:${page.width}px;min-height:${page.height}px;")
        sb.append("padding:${page.top}px ${page.right}px ${page.bottom}px ${page.left}px}")
        sb.append(".hf{position:absolute;left:${page.left}px;right:${page.right}px}")
        sb.append(".hf.h{top:${page.headerDist}px}.hf.f{bottom:${page.footerDist}px}")
        sb.append(".tpl,.page-break{display:none}")
        sb.append("p{margin:0;overflow-wrap:break-word}")
        sb.append("table{border-collapse:collapse;max-width:100%}")
        sb.append("td,th{vertical-align:top;padding:1px 5px}")
        sb.append("table.grid>tbody>tr>td{border:1px solid #000}")
        sb.append("img{max-width:100%;height:auto}")
        sb.append(".tab{display:inline-block;width:48px}")
        sb.append(".toc{display:flex;align-items:baseline}.toc .l{flex-shrink:1}")
        sb.append(".toc .d{flex-grow:1;border-bottom:1px dotted #666;margin:0 4px;min-width:12px;position:relative;top:-4px}")
        sb.append(".toc .r{flex-shrink:0}")
        sb.append(".tb{display:block;border:1px solid #999;padding:6px;margin:4px 0}")
        sb.append(".sa{max-width:100%;margin:6px auto}.sa-in{position:relative;width:100%;height:0}")
        sb.append(".sa-s{position:absolute;box-sizing:border-box;display:flex;align-items:center;justify-content:center;text-align:center;overflow:hidden;line-height:1.15;padding:2px}")
        sb.append(".sa-list{display:flex;flex-wrap:wrap;gap:6px;margin:6px 0}.sa-list span{color:#fff;padding:8px 12px;border-radius:6px;font-size:10pt}")
        sb.append("svg.chart text{font-family:sans-serif}")
        sb.append(".ph{display:inline-block;border:1px dashed #aaa;color:#777;padding:12px;margin:4px;font-size:10pt}")
        sb.append(".notes{border-top:1px solid #888;margin-top:18px;padding-top:6px;font-size:9pt}")
        sb.append("a{color:#0563c1}")
        sb.append(extraCss)
        sb.append("</style></head><body>")
        if (!header.isNullOrBlank()) sb.append("<div id=\"tpl-h\" class=\"tpl\">").append(header).append("</div>")
        if (!footer.isNullOrBlank()) sb.append("<div id=\"tpl-f\" class=\"tpl\">").append(footer).append("</div>")
        if (!firstHeader.isNullOrBlank()) sb.append("<div id=\"tpl-h1\" class=\"tpl\">").append(firstHeader).append("</div>")
        if (!firstFooter.isNullOrBlank()) sb.append("<div id=\"tpl-f1\" class=\"tpl\">").append(firstFooter).append("</div>")
        sb.append("<div id=\"flow\">").append(body).append("</div>")
        sb.append("<script>").append(paginate(page.height - page.top - page.bottom)).append("</script>")
        sb.append("</body></html>")
        return sb.toString()
    }

    /**
     * Splits the document into pages: blocks are added to a page until it is full, then a new page
     * starts. A block taller than a page (a huge table or picture) simply makes its page longer.
     */
    private fun paginate(limit: Int): String = """
(function(){
  var flow=document.getElementById('flow'); if(!flow) return;
  var blocks=Array.prototype.slice.call(flow.children);
  while(blocks.length===1 && blocks[0].tagName==='DIV' && blocks[0].children.length>1 && !blocks[0].classList.contains('page-break')){
    blocks=Array.prototype.slice.call(blocks[0].children);
  }
  var tH=document.getElementById('tpl-h'), tF=document.getElementById('tpl-f');
  var tH1=document.getElementById('tpl-h1'), tF1=document.getElementById('tpl-f1');
  var pages=[], content=null, limit=$limit;
  function hf(tpl, cls, pg){ if(!tpl) return; var d=document.createElement('div'); d.className='hf '+cls; d.innerHTML=tpl.innerHTML; pg.appendChild(d); }
  function newPage(){
    var pg=document.createElement('div'); pg.className='page';
    var first=pages.length===0;
    hf(first&&tH1?tH1:tH,'h',pg); hf(first&&tF1?tF1:tF,'f',pg);
    content=document.createElement('div'); content.className='content'; pg.appendChild(content);
    document.body.insertBefore(pg, flow); pages.push(pg);
  }
  newPage();
  for(var i=0;i<blocks.length;i++){
    var b=blocks[i];
    if(b.classList && b.classList.contains('page-break')){ if(content.children.length) newPage(); continue; }
    content.appendChild(b);
    if(content.offsetHeight>limit && content.children.length>1){ content.removeChild(b); newPage(); content.appendChild(b); }
  }
  flow.parentNode.removeChild(flow);
  for(var p=0;p<pages.length;p++){
    var a=pages[p].querySelectorAll('.pg'); for(var k=0;k<a.length;k++) a[k].textContent=String(p+1);
    var c=pages[p].querySelectorAll('.pgs'); for(var k=0;k<c.length;k++) c[k].textContent=String(pages.length);
  }
})();
""".trimIndent()

    /** A simple page with a message (for errors and unsupported files). */
    fun message(title: String, text: String): String =
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"></head>" +
            "<body style=\"font-family:sans-serif;padding:28px;color:#333\"><h3>${esc(title)}</h3><p>${esc(text)}</p></body></html>"

    /** Plain text (one paragraph per line) laid out as pages. */
    fun plainText(text: String): String {
        val body = StringBuilder()
        for (line in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            body.append("<p style=\"padding-bottom:6px\">").append(if (line.isBlank()) "<br>" else esc(line)).append("</p>")
        }
        return build(PageSetup.DEFAULT, body.toString())
    }
}
