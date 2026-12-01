package com.putair.putair.browser

import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import com.putair.putair.upload.UploadDispatchRequest
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight JavaScript-to-Kotlin bridge paired with [WebChromeClient.onShowFileChooser]
 * and [CookieManager] to intercept browser file uploads initiated via HTML forms,
 * XMLHttpRequest, or fetch(), and hand them off to [UploadForegroundService].
 */
class UploadJsBridge(
    private val onUploadIntercepted: (UploadDispatchRequest) -> Unit
) {
    private val selectedFileUris = CopyOnWriteArrayList<Uri>()

    fun recordUserSelectedFiles(uris: List<Uri>) {
        selectedFileUris.clear()
        selectedFileUris.addAll(uris)
    }

    fun hasPendingSelectedFiles(): Boolean = selectedFileUris.isNotEmpty()

    @JavascriptInterface
    fun onInterceptUpload(
        targetUrl: String?,
        method: String?,
        fieldName: String?,
        headersJson: String?,
        fileNameHint: String?
    ): Boolean {
        val safeUrl = targetUrl?.trim().orEmpty()
        if (!isAllowedUploadUrl(safeUrl)) {
            Log.w(TAG, "Blocked intercepted upload to disallowed URL scheme: $safeUrl")
            return false
        }

        val uri = selectedFileUris.firstOrNull() ?: return false
        val safeMethod = when (method?.uppercase()?.trim()) {
            "PUT" -> "PUT"
            else -> "POST"
        }
        val safeField = fieldName?.trim()?.takeIf { it.isNotBlank() && it.length <= 64 } ?: "file"

        val parsedHeaders = mutableMapOf<String, String>()
        if (!headersJson.isNullOrBlank()) {
            runCatching {
                val json = JSONObject(headersJson)
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = json.optString(key)
                    if (key.isNotBlank() &&
                        value.isNotBlank() &&
                        !key.equals("Cookie", ignoreCase = true) &&
                        !key.contains('\r') && !key.contains('\n') &&
                        !value.contains('\r') && !value.contains('\n')
                    ) {
                        parsedHeaders[key] = value
                    }
                }
            }
        }

        // Capture authoritative cookies (including HttpOnly) natively from CookieManager
        val cookies = runCatching {
            CookieManager.getInstance().getCookie(safeUrl).orEmpty()
        }.getOrDefault("")

        onUploadIntercepted(
            UploadDispatchRequest(
                fileUri = uri,
                targetUrl = safeUrl,
                httpMethod = safeMethod,
                formFieldName = safeField,
                customHeaders = parsedHeaders,
                cookies = cookies,
                overrideFileName = fileNameHint?.takeIf { it.isNotBlank() }
            )
        )
        return true
    }

    private fun isAllowedUploadUrl(url: String): Boolean {
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase() ?: return false
        return (scheme == "https" || scheme == "http") && !parsed.host.isNullOrBlank()
    }

    companion object {
        private const val TAG = "UploadJsBridge"
        const val BRIDGE_NAME = "PutAirUploadBridge"

        /**
         * Idempotent lightweight JS shim injected on page load to intercept:
         * 1. HTML <form> submissions containing <input type="file">
         * 2. XMLHttpRequest.send(FormData | File | Blob)
         * 3. window.fetch(url, { body: FormData | File | Blob })
         */
        val INTERCEPTOR_SCRIPT: String = """
            (function() {
              if (window.__putAirBridgeInstalled) return;
              window.__putAirBridgeInstalled = true;

              function resolveAbsoluteUrl(rawUrl) {
                try {
                  return new URL(rawUrl || window.location.href, window.location.href).href;
                } catch (e) {
                  return window.location.href;
                }
              }

              function inspectFormData(fd) {
                var result = { hasFile: false, fieldName: 'file', fileName: '' };
                if (typeof FormData !== 'undefined' && fd instanceof FormData) {
                  fd.forEach(function(value, key) {
                    if (typeof File !== 'undefined' && value instanceof File) {
                      result.hasFile = true;
                      result.fieldName = key || 'file';
                      result.fileName = value.name || '';
                    } else if (typeof Blob !== 'undefined' && value instanceof Blob && value.size > 0) {
                      result.hasFile = true;
                      result.fieldName = key || 'file';
                    }
                  });
                }
                return result;
              }

              // 1. Intercept HTML form submissions containing a selected file
              document.addEventListener('submit', function(ev) {
                try {
                  var form = ev.target;
                  if (!form || !form.querySelectorAll) return;
                  var fileInputs = form.querySelectorAll('input[type="file"]');
                  var selectedInput = null;
                  for (var i = 0; i < fileInputs.length; i++) {
                    if (fileInputs[i].files && fileInputs[i].files.length > 0) {
                      selectedInput = fileInputs[i];
                      break;
                    }
                  }
                  if (!selectedInput) return;
                  var targetUrl = resolveAbsoluteUrl(form.getAttribute('action'));
                  var method = (form.getAttribute('method') || 'POST').toUpperCase();
                  var fieldName = selectedInput.getAttribute('name') || 'file';
                  var fileName = selectedInput.files[0] ? selectedInput.files[0].name : '';
                  if (window.$BRIDGE_NAME && window.$BRIDGE_NAME.onInterceptUpload(targetUrl, method, fieldName, '{}', fileName)) {
                    ev.preventDefault();
                    ev.stopPropagation();
                  }
                } catch (e) {}
              }, true);

              // 2. Intercept XMLHttpRequest file uploads
              var origOpen = XMLHttpRequest.prototype.open;
              var origSetHeader = XMLHttpRequest.prototype.setRequestHeader;
              var origSend = XMLHttpRequest.prototype.send;

              XMLHttpRequest.prototype.open = function(method, url) {
                this.__putAirMethod = (method || 'POST').toUpperCase();
                this.__putAirUrl = resolveAbsoluteUrl(url);
                this.__putAirHeaders = {};
                return origOpen.apply(this, arguments);
              };

              XMLHttpRequest.prototype.setRequestHeader = function(k, v) {
                if (!this.__putAirHeaders) this.__putAirHeaders = {};
                this.__putAirHeaders[k] = v;
                return origSetHeader.apply(this, arguments);
              };

              XMLHttpRequest.prototype.send = function(body) {
                try {
                  var hasFile = false;
                  var fieldName = 'file';
                  var fileName = '';
                  if (typeof File !== 'undefined' && body instanceof File) {
                    hasFile = true;
                    fileName = body.name || '';
                  } else if (typeof FormData !== 'undefined' && body instanceof FormData) {
                    var info = inspectFormData(body);
                    hasFile = info.hasFile;
                    fieldName = info.fieldName;
                    fileName = info.fileName;
                  }
                  if (hasFile && window.$BRIDGE_NAME) {
                    var handedOff = window.$BRIDGE_NAME.onInterceptUpload(
                      this.__putAirUrl || window.location.href,
                      this.__putAirMethod || 'POST',
                      fieldName,
                      JSON.stringify(this.__putAirHeaders || {}),
                      fileName
                    );
                    if (handedOff) {
                      return;
                    }
                  }
                } catch (e) {}
                return origSend.apply(this, arguments);
              };

              // 3. Intercept fetch() file uploads
              var origFetch = window.fetch;
              if (typeof origFetch === 'function') {
                window.fetch = function(input, init) {
                  try {
                    var body = init && init.body;
                    var hasFile = false;
                    var fieldName = 'file';
                    var fileName = '';
                    if (typeof File !== 'undefined' && body instanceof File) {
                      hasFile = true;
                      fileName = body.name || '';
                    } else if (typeof FormData !== 'undefined' && body instanceof FormData) {
                      var info = inspectFormData(body);
                      hasFile = info.hasFile;
                      fieldName = info.fieldName;
                      fileName = info.fileName;
                    }
                    if (hasFile && window.$BRIDGE_NAME) {
                      var url = typeof input === 'string' ? input : (input && input.url) || window.location.href;
                      var method = (init && init.method) || (input && input.method) || 'POST';
                      var headersObj = {};
                      if (init && init.headers) {
                        if (typeof Headers !== 'undefined' && init.headers instanceof Headers) {
                          init.headers.forEach(function(v, k) { headersObj[k] = v; });
                        } else if (typeof init.headers === 'object') {
                          headersObj = init.headers;
                        }
                      }
                      var handedOff = window.$BRIDGE_NAME.onInterceptUpload(
                        resolveAbsoluteUrl(url),
                        method.toUpperCase(),
                        fieldName,
                        JSON.stringify(headersObj),
                        fileName
                      );
                      if (handedOff) {
                        return Promise.resolve(new Response(JSON.stringify({ status: 'handed_off_to_put_in_air' }), {
                          status: 202,
                          headers: { 'Content-Type': 'application/json' }
                        }));
                      }
                    }
                  } catch (e) {}
                  return origFetch.apply(this, arguments);
                };
              }
            })();
        """.trimIndent()
    }
}
