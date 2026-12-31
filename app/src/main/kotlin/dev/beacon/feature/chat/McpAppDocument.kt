package dev.beacon.feature.chat

import dev.beacon.core.render.CardDocument

/** Document-level adapter for the MCP Apps postMessage transport. */
internal object McpAppDocument {
    /**
     * The resource is loaded as the WebView's top-level document. The SDK's
     * default transport therefore uses window.parent === window. Save the
     * native postMessage before replacing it: app JSON-RPC goes directly to
     * the Kotlin bridge, while host JSON-RPC uses the saved native function so
     * the app's own transport listener receives it exactly once.
     */
    const val BOOTSTRAP: String =
        "(function(){" +
            "if(window.__beaconMcpAppBridge)return;" +
            "var nativePostMessage=window.postMessage.bind(window);" +
            "window.__beaconMcpHostReceive=function(raw){" +
            "try{var message=JSON.parse(raw);nativePostMessage(message,'*');}catch(e){}" +
            "};" +
            "window.postMessage=function(message){" +
            "if(message&&message.jsonrpc==='2.0'&&window.BeaconMcpApp&&window.BeaconMcpApp.receive){" +
            "try{window.BeaconMcpApp.receive(JSON.stringify(message));}catch(e){}return;" +
            "}" +
            "return nativePostMessage.apply(window,arguments);" +
            "};" +
            "window.__beaconMcpAppBridge=true;" +
            "})();"

    /** Put the adapter before the resource CSP so the host shim is allowed to
     * run even when the app declares a restrictive script policy. */
    fun build(html: String, csp: String, additionalCsp: String): String {
        val withCsp = withResourceCsp(html, csp, additionalCsp)
        return CardDocument.injectAfterHead(withCsp, "<script>$BOOTSTRAP</script>")
    }

    /** The web client injects both server CSP directives into the srcdoc. */
    internal fun withResourceCsp(html: String, vararg directives: String): String {
        val meta = directives.filter { it.isNotBlank() }.joinToString("") { directive ->
            "<meta http-equiv=\"Content-Security-Policy\" content=\"${directive.htmlAttribute()}\">"
        }
        if (meta.isBlank()) return html
        val head = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE)
        val htmlOpen = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE)
        return when {
            head.containsMatchIn(html) -> html.replace(head) { match ->
                "${match.value}$meta"
            }
            htmlOpen.containsMatchIn(html) -> html.replace(htmlOpen) { match ->
                "${match.value}<head>$meta</head>"
            }
            else -> "<!doctype html><html><head>$meta</head><body>$html</body></html>"
        }
    }

    private fun String.htmlAttribute(): String = replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
