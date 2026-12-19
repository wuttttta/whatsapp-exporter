package io.github.wuttttta.waexporter.export

/** HTML pieces. Every page is self-contained (inline CSS, no scripts, nothing fetched). */
object Html {
    const val PRIVACY = "Private: these chats contain other people's messages. Don't share them without their consent."
    const val UNOFFICIAL = "Exported with whatsapp-exporter, an unofficial tool not affiliated with WhatsApp or Meta."

    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) when (c) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;")
            '\'' -> sb.append("&#39;")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    /** URL-encodes each path segment, keeping the slashes. */
    fun href(path: String): String = path.split('/').joinToString("/") { seg ->
        java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
    }

    private val URL = Regex("https?://[^\\s<>\"]+[^\\s<>\".,;:!?)\\]'(]")

    /** Escaped text with links and line breaks. */
    fun text(s: String): String {
        val escaped = esc(s)
        val linked = URL.replace(escaped) { m -> "<a href=\"${m.value}\" rel=\"noreferrer\">${m.value}</a>" }
        return linked.replace("\r\n", "\n").replace("\n", "<br>")
    }

    val CSS = """
        :root{--bg:#efeae2;--me:#d9fdd3;--them:#fff;--sys:#fff5c4;--fg:#111b21;--muted:#667781;--accent:#0b7a5c;--quote:rgba(0,0,0,.05)}
        @media (prefers-color-scheme:dark){:root{--bg:#0b141a;--me:#005c4b;--them:#202c33;--sys:#182229;--fg:#e9edef;--muted:#8696a0;--accent:#53bdeb;--quote:rgba(255,255,255,.07)}}
        *{box-sizing:border-box}
        body{margin:0;background:var(--bg);color:var(--fg);font:15px/1.4 system-ui,-apple-system,Roboto,sans-serif}
        header{position:sticky;top:0;z-index:2;background:var(--them);padding:10px 14px;border-bottom:1px solid rgba(0,0,0,.1)}
        header h1{font-size:17px;margin:0}
        header .sub{color:var(--muted);font-size:12px}
        header a,nav a{color:var(--accent);text-decoration:none}
        .privacy{background:var(--sys);color:var(--fg);font-size:12px;padding:6px 14px}
        main{max-width:860px;margin:0 auto;padding:8px 10px 24px}
        .day{text-align:center;margin:14px 0 8px}
        .day span{background:var(--them);color:var(--muted);font-size:12px;padding:4px 10px;border-radius:8px}
        .row{display:flex;margin:3px 0}
        .row.me{justify-content:flex-end}
        .row.sys{justify-content:center}
        .bubble{max-width:82%;background:var(--them);padding:6px 9px 4px;border-radius:9px;box-shadow:0 1px .5px rgba(0,0,0,.13);overflow-wrap:anywhere}
        .me .bubble{background:var(--me)}
        .sys .bubble{background:var(--sys);color:var(--muted);font-size:13px;text-align:center}
        .sender{color:var(--accent);font-weight:600;font-size:13px}
        .quote{background:var(--quote);border-left:3px solid var(--accent);padding:3px 7px;margin:2px 0 4px;border-radius:4px;font-size:13px;color:var(--muted)}
        .meta{color:var(--muted);font-size:11px;text-align:right;margin-top:2px}
        .deleted{font-style:italic;color:var(--muted)}
        .reactions{font-size:13px;margin-top:2px}
        .media img{max-width:100%;max-height:420px;border-radius:6px;display:block}
        .media video{max-width:100%;max-height:420px;display:block}
        .media audio{width:260px;max-width:100%}
        .file{font-size:13px;color:var(--muted)}
        a{color:var(--accent)}
        nav{display:flex;justify-content:space-between;max-width:860px;margin:10px auto;padding:0 12px}
        .list a.chat{display:block;background:var(--them);margin:6px 0;padding:10px 12px;border-radius:8px;text-decoration:none;color:var(--fg)}
        .list .n{color:var(--muted);font-size:12px}
        .list .alt{font-size:12px;margin:-2px 0 0 12px}
        footer{color:var(--muted);font-size:11px;text-align:center;padding:16px}
    """.trimIndent().replace("\n", "")

    fun pageStart(title: String, subtitle: String, back: String?): String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<meta name=\"referrer\" content=\"no-referrer\">")
        append("<title>").append(esc(title)).append("</title><style>").append(CSS).append("</style></head><body>")
        append("<header>")
        if (back != null) append("<a href=\"").append(back).append("\">&larr; All chats</a>")
        append("<h1>").append(esc(title)).append("</h1><div class=\"sub\">").append(esc(subtitle)).append("</div></header>")
        append("<div class=\"privacy\">").append(esc(PRIVACY)).append("</div>")
    }

    fun nav(prev: String?, next: String?): String {
        if (prev == null && next == null) return ""
        return "<nav><span>${prev?.let { "<a href=\"${href(it)}\">&larr; Older</a>" } ?: ""}</span>" +
            "<span>${next?.let { "<a href=\"${href(it)}\">Newer &rarr;</a>" } ?: ""}</span></nav>"
    }

    fun pageEnd(): String = "<footer>${esc(UNOFFICIAL)}</footer></body></html>"
}
