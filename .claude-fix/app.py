import re
J='app/src/main/assets/universal_upload_hook.js'
s=open(J).read()
def sub(old,new,count=1):
    global s
    n=s.count(old); assert n==count,(old[:90],n); s=s.replace(old,new)
sub('''  function interceptHtmlForm(form) {''','''  // Hand an upload to the app only when it can behave like the browser would. The app sends
  // cookies to this site and its subdomains only, so other credentialed uploads stay here.
  function canHandOff(url, withCredentials) {
    if (window !== window.top || !window.PutAirUploadChannel) return false;
    try {
      var target = new URL(url, location.href);
      if (target.origin === location.origin) return true;
      var base = location.hostname.replace(/^www\\./, '');
      if (base.indexOf('.') > 0 && (target.hostname === base || target.hostname.endsWith('.' + base))) return true;
      return !withCredentials;
    } catch (e) { return false; }
  }

  function startNativeUpload(url, withCredentials, payload) {
    if (!canHandOff(url, withCredentials)) return false;
    try {
      window.PutAirUploadChannel.postMessage(JSON.stringify(payload));
      return true;
    } catch (e) { return false; }
  }

  function interceptHtmlForm(form) {''')
sub("if (!bridge || typeof bridge.startUniversalUpload !== 'function') return false;\n\n    var fileInputs",
    "if (!bridge) return false;\n\n    var fileInputs")
sub("    var method = (form.getAttribute('method') || 'POST').toUpperCase();\n",
    "    if (!canHandOff(absUrl, true)) return false;\n    var method = (form.getAttribute('method') || 'POST').toUpperCase();\n")
calls=[m.start() for m in re.finditer(r"var started = bridge\.startUniversalUpload\(JSON\.stringify\(payload\)\);",s)]
assert len(calls)==3
for cred in ["true","!!xhr.withCredentials","!!((init && init.credentials) === 'include' || (input && input.credentials) === 'include')"]:
    s=s.replace("var started = bridge.startUniversalUpload(JSON.stringify(payload));",
                "var started = startNativeUpload(absUrl, %s, payload);"%cred,1)
assert 'startUniversalUpload' not in s
open(J,'w').write(s)

def edit(path, pairs):
    t=open(path).read()
    for old,new in pairs:
        assert t.count(old)==1,(path,old[:90],t.count(old)); t=t.replace(old,new)
    open(path,'w').write(t)
N='app/src/main/java/com/putair/putair/NativeBridge.kt'
edit(N,[("    private var appContext: Context? = null\n",'''    private var appContext: Context? = null

    private const val NETWORK_PREFS = "putair_network"
    private const val KEY_TOR_ENABLED = "tor_enabled"

    /** Call before any WebView or network client exists, so nothing connects without Tor first. */
    fun restoreTorPreference(context: Context) {
        val app = context.applicationContext
        appContext = app
        _torEnabled.value = app.getSharedPreferences(NETWORK_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TOR_ENABLED, false)
    }
''')])
t=open(N).read()
m=re.search(r"\n    fun setTorMode\([^\n]*\{\n",t); assert m
name=re.search(r"setTorMode\(\s*(\w+)\s*:",m.group(0)).group(1)
t=t[:m.end()]+f'''        appContext?.getSharedPreferences(NETWORK_PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(KEY_TOR_ENABLED, {name})?.apply()
'''+t[m.end():]
open(N,'w').write(t)
