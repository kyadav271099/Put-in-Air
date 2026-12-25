p='app/src/main/java/com/putair/putair/WebViewHolder.kt'
s=open(p).read()
def sub(old,new,count=1):
    global s
    n=s.count(old); assert n==count,(old[:90],n); s=s.replace(old,new)

# 1. move the upload method off the all-frames JavaScript object
a=s.index("                @JavascriptInterface\n                fun startUniversalUpload(")
b=s.index("                @JavascriptInterface\n                fun cancelInterceptedUpload(")
method=s[a:b]; s=s[:a]+s[b:]
method="\n".join(l[12:] if l.startswith(' '*12) else l.lstrip() for l in method.split('\n')).rstrip()+"\n"
def m(old,new):
    global method
    assert method.count(old)==1,(old[:90],method.count(old)); method=method.replace(old,new)
m("    @JavascriptInterface\n    fun startUniversalUpload(payloadJson: String): Boolean {\n",
'''    /** Handles an upload handed over by the main frame of the page at [pageOrigin]. */
    private fun startPageUpload(managed: ManagedWebView, pageOrigin: String, payloadJson: String) {
        val webviewId = managed.webviewId
''')
a=method.index("        val payload = runCatching"); b=method.index("        val isSingleShot = ")
method=method[:a]+'''        val payload = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return
        val targetUrl = payload.optString("targetUrl")
        val requestId = payload.optString("requestId")
        if (requestId.isBlank()) return
        val httpMethod = payload.optString("method", "POST")
        val token = payload.optString("fileToken")
        val resolvedWebViewId = webviewId
        val sendCookies = UploadOriginPolicy.cookiesAllowed(pageOrigin, targetUrl, httpMethod)
        pageRequests["$webviewId|$requestId"] =
            PageRequest(pageOrigin, targetUrl, sendCookies == true)
        if (sendCookies == null || !pageMayUseFile(token, webviewId, pageOrigin)) {
            Log.w(UPLOAD_LOG_TAG, "upload_refused origin=$pageOrigin")
            NativeBridge.emitSyntheticJsError(webviewId, requestId, "Upload refused by the app")
            return
        }
'''+method[b:]
a=method.index("            val cookies = runCatching {"); b=method.index('            val parentSessionId = payload')
method=method[:a]+'''            val cookies = if (sendCookies) {
                runCatching { CookieManager.getInstance().getCookie(targetUrl).orEmpty() }
                    .getOrDefault("")
            } else {
                ""
            }

            val headersObj = JSONObject()
            val rawHeaders = payload.optJSONObject("headers")
            if (rawHeaders != null) {
                val keys = rawHeaders.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (UploadOriginPolicy.isAllowedHeader(key)) {
                        headersObj.put(key, rawHeaders.optString(key))
                    }
                }
            }
            // The app, not the page, says who is asking.
            headersObj.put("Origin", pageOrigin)
            val referer = payload.optString("referer")
            headersObj.put(
                "Referer",
                if (UploadOriginPolicy.originOf(referer) == pageOrigin) referer else "$pageOrigin/"
            )

'''+method[b:]
m('.put("method", payload.optString("method", "POST"))','.put("method", httpMethod.uppercase())')
assert method.rstrip().endswith("        return true\n    }")
method=method.rstrip()[:-len("        return true\n    }")]+"    }\n"

helpers='''    private fun pageMayUseFile(token: String, webviewId: String, pageOrigin: String): Boolean {
        if (token.isBlank()) return false
        // Blob tokens are random and only ever given to the page that created the data.
        if (blobTempFiles.containsKey(token)) return true
        val meta = selectedFiles[token] ?: return false
        return meta.webviewId == webviewId &&
            (meta.originHost.isEmpty() || meta.originHost == NativeBridge.normalizeHost(pageOrigin))
    }

    /** Removes anything from a native reply that the browser would not have shown this page. */
    private fun replyForPage(key: String, rawJson: String, request: PageRequest): String? {
        val reply = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val event = reply.optString("event")
        if (event == "complete" || event == "error") pageRequests.remove(key)
        if (event != "complete") return rawJson
        val headers = reply.optJSONObject("headers") ?: JSONObject()
        val readable = UploadOriginPolicy.canReadReply(
            request.pageOrigin,
            request.targetUrl,
            request.sentCookies,
            headers.optString("access-control-allow-origin")
        )
        if (!readable) {
            reply.put("headers", JSONObject()).put("body", "").put("responseUrl", "")
        } else {
            headers.remove("set-cookie")
            headers.remove("set-cookie2")
        }
        return reply.toString()
    }

    /** mailto:, tel: and similar links belong to other apps; the WebView only shows an error. */
    private fun openExternalLink(request: WebResourceRequest): Boolean {
        val uri = request.url ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme in setOf("about", "data", "blob", "javascript")) return false
        if (request.hasGesture() && scheme in setOf("mailto", "tel", "sms", "geo", "market")) {
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { appContext.startActivity(intent) }
                .onFailure { showMessage("No app can open this link") }
        }
        return true
    }

    private fun startDownload(url: String, userAgent: String?, disposition: String?, mimeType: String?) {
        // Android's download manager does not go through Tor.
        if (NativeBridge.torEnabled.value) {
            showMessage("Downloads are off in Tor mode, to keep your IP address private")
            return
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            showMessage("This type of download is not supported yet")
            return
        }
        runCatching {
            val fileName = URLUtil.guessFileName(url, disposition, mimeType)
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setMimeType(mimeType)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            CookieManager.getInstance().getCookie(url)?.let { request.addRequestHeader("Cookie", it) }
            userAgent?.let { request.addRequestHeader("User-Agent", it) }
            (appContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            showMessage("Downloading $fileName")
        }.onFailure { showMessage("The download could not start") }
    }

    private fun showMessage(text: String) {
        mainHandler.post { Toast.makeText(appContext, text, Toast.LENGTH_LONG).show() }
    }

'''
i=s.index("    private fun createConfiguredWebView(")
# keep any doc comment attached to createConfiguredWebView
j=s.rfind("\n\n",0,i)+2
s=s[:j]+method+"\n"+helpers+s[j:]

# 2. register the main-frame-only channel and the download handler
sub('''            "PutAirBridge"
        )
''','''            "PutAirBridge"
        )

        // Unlike the object above, this channel tells the app which site and frame is calling.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                webView, "PutAirUploadChannel", setOf("*")
            ) { _, message, sourceOrigin, isMainFrame, _ ->
                val data = runCatching { message.data }.getOrNull()
                val origin = UploadOriginPolicy.originOf(sourceOrigin.toString())
                if (isMainFrame && data != null && origin != null) {
                    startPageUpload(managed, origin, data)
                }
            }
        }

        webView.setDownloadListener { url, userAgent, disposition, mimeType, _ ->
            startDownload(url, userAgent, disposition, mimeType)
        }
''')

# 3. replies only go to the site that asked
a=s.index("            NativeBridge.jsReplayEvents.collect { ev ->")
b=s.index("        // Immediately clear JS picked-file state",a)
s=s[:a]+'''            NativeBridge.jsReplayEvents.collect { ev ->
                val key = "${ev.webviewId}|${ev.requestId}"
                val request = pageRequests[key] ?: return@collect
                val target = findManagedWebViewById(ev.webviewId) ?: return@collect
                val reply = replyForPage(key, ev.rawJson, request) ?: return@collect
                target.lastActivityMs = System.currentTimeMillis()
                val js = "window.__putAirNativeCallback && window.__putAirNativeCallback($reply);"
                target.webView.post {
                    // The tab may have moved to another site since it asked.
                    if (UploadOriginPolicy.originOf(target.webView.url) == request.pageOrigin) {
                        runCatching { target.webView.evaluateJavascript(js, null) }
                    }
                }
            }
        }
'''+s[b:]

# 4. a site can only find files that were picked for it
sub('''                    val exact = selectedFiles.values.firstOrNull {
                        it.displayName == name && (size <= 0L || it.sizeBytes == size)
                    }
                    val byName = exact ?: selectedFiles.values.firstOrNull { it.displayName == name }
''','''                    val host = managed.currentHost
                    val mine = selectedFiles.values.filter {
                        it.webviewId == webviewId &&
                            (host.isEmpty() || it.originHost.isEmpty() || it.originHost == host)
                    }
                    val exact = mine.firstOrNull {
                        it.displayName == name && (size <= 0L || it.sizeBytes == size)
                    }
                    val byName = exact ?: mine.firstOrNull { it.displayName == name }
''')
sub('''    val mimeType: String,
    val lastModified: Long
)

private data class BlobTempSession(''','''    val mimeType: String,
    val lastModified: Long,
    val webviewId: String = "",
    val originHost: String = ""
)

private data class PageRequest(
    val pageOrigin: String,
    val targetUrl: String,
    val sentCookies: Boolean
)

private data class BlobTempSession(''')
sub("val meta = runCatching { queryUriMeta(uri) }.getOrNull() ?: continue\n",
    "val meta = runCatching { queryUriMeta(uri) }.getOrNull()\n                    ?.copy(webviewId = targetWvid, originHost = originHost) ?: continue\n")
a=s.index("    private fun hasRegisteredToken("); b=s.index("    private fun openTokenPfd(")
if s.count("hasRegisteredToken(")==1: s=s[:a]+s[b:]
sub('''                if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
                    return false
                }
                val targetHost''','''                if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
                    return openExternalLink(request)
                }
                val targetHost''')
sub("    private val mainHandler = Handler(Looper.getMainLooper())\n",
    "    private val mainHandler = Handler(Looper.getMainLooper())\n    private val pageRequests = ConcurrentHashMap<String, PageRequest>()\n")
sub("import android.app.Activity\n","import android.app.Activity\nimport android.app.DownloadManager\n")
sub("import android.os.Build\n","import android.os.Build\nimport android.os.Environment\n")
sub("import android.webkit.ServiceWorkerController\n","import android.webkit.ServiceWorkerController\nimport android.webkit.URLUtil\n")
sub("import android.view.ViewGroup\n","import android.view.ViewGroup\nimport android.widget.Toast\n")
open(p,'w').write(s)
