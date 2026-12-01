(function () {
  'use strict';
  if (window.__putAirUniversalHookInstalled) return;
  window.__putAirUniversalHookInstalled = true;

  var BRIDGE_NAME = 'PutAirBridge';
  var BINARY_THRESHOLD_BYTES = 256 * 1024; // 256 KiB
  var BLOB_STREAM_CHUNK_BYTES = 64 * 1024; // 64 KiB base64 handoff slices
  var CHUNK_BURST_WINDOW_MS = 10000;

  // Map requestId -> { type: 'fetch'|'xhr', resolve, reject, xhr, totalBytes }
  var pendingRequests = Object.create(null);
  var requestSeq = 0;

  // WeakMap tracking File.prototype.slice() lineage for Tier 2/3 chunk correlation
  var sliceMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;

  // Track recent uploads per host to detect rapid multi-chunk / WASM-encrypted bursts
  var hostBurstHistory = Object.create(null);

  function getBridge() {
    try {
      return window[BRIDGE_NAME] || null;
    } catch (e) {
      return null;
    }
  }

  function nextRequestId() {
    requestSeq += 1;
    return 'req_' + Date.now() + '_' + requestSeq + '_' + Math.floor(Math.random() * 100000);
  }

  function resolveAbsoluteUrl(rawUrl) {
    try {
      return new URL(rawUrl || window.location.href, window.location.href).href;
    } catch (e) {
      return window.location.href;
    }
  }

  function extractHost(absUrl) {
    try {
      return new URL(absUrl).host || 'unknown';
    } catch (e) {
      return 'unknown';
    }
  }

  function isHttpUrl(absUrl) {
    return typeof absUrl === 'string' && /^https?:\/\//i.test(absUrl);
  }

  function recordHostBurst(host, sizeBytes, hasRangeHeader) {
    var now = Date.now();
    var arr = hostBurstHistory[host] || [];
    arr = arr.filter(function (entry) { return now - entry.ts <= CHUNK_BURST_WINDOW_MS; });
    arr.push({ ts: now, size: sizeBytes, range: !!hasRangeHeader });
    hostBurstHistory[host] = arr;
    return arr.length >= 2 || hasRangeHeader;
  }

  // ---------------------------------------------------------------------------
  // 0. Track File.prototype.slice() / Blob.prototype.slice() for chunk lineage
  // ---------------------------------------------------------------------------
  try {
    if (sliceMetaMap && typeof Blob !== 'undefined' && Blob.prototype && Blob.prototype.slice) {
      var origBlobSlice = Blob.prototype.slice;
      Blob.prototype.slice = function (start, end, contentType) {
        var sliced = origBlobSlice.apply(this, arguments);
        try {
          var parentMeta = sliceMetaMap.get(this);
          var isFile = typeof File !== 'undefined' && this instanceof File;
          if (isFile || parentMeta) {
            var baseStart = parentMeta ? parentMeta.sliceStart : 0;
            var totalParentSize = parentMeta ? parentMeta.parentSize : (this.size || 0);
            var s = typeof start === 'number' ? (start < 0 ? Math.max(0, this.size + start) : start) : 0;
            var e = typeof end === 'number' ? (end < 0 ? Math.max(0, this.size + end) : Math.min(this.size, end)) : this.size;
            sliceMetaMap.set(sliced, {
              parentName: parentMeta ? parentMeta.parentName : (this.name || 'blob.bin'),
              parentSize: totalParentSize,
              parentType: parentMeta ? parentMeta.parentType : (this.type || 'application/octet-stream'),
              parentLastModified: parentMeta ? parentMeta.parentLastModified : (this.lastModified || 0),
              sliceStart: baseStart + s,
              sliceEnd: Math.max(baseStart + s, baseStart + e - 1)
            });
          }
        } catch (err) {}
        return sliced;
      };
    }
  } catch (e) {}

  // ---------------------------------------------------------------------------
  // 1. Blob -> Native Temp Cache Streamer & SelectedFileRegistry Matcher
  // ---------------------------------------------------------------------------
  function arrayBufferToBase64(buffer) {
    var bytes = new Uint8Array(buffer);
    var binary = '';
    var step = 0x8000;
    for (var i = 0; i < bytes.length; i += step) {
      var sub = bytes.subarray(i, Math.min(i + step, bytes.length));
      binary += String.fromCharCode.apply(null, sub);
    }
    return btoa(binary);
  }

  function readBlobSliceAsArrayBuffer(blobSlice) {
    if (typeof blobSlice.arrayBuffer === 'function') {
      return blobSlice.arrayBuffer();
    }
    return new Promise(function (resolve, reject) {
      var reader = new FileReader();
      reader.onload = function () { resolve(reader.result); };
      reader.onerror = function () { reject(reader.error || new Error('FileReader error')); };
      reader.readAsArrayBuffer(blobSlice);
    });
  }

  function streamBlobToNative(blob, fileName, mimeType, parentKey, sliceStart, sliceEnd) {
    var bridge = getBridge();
    if (!bridge || typeof bridge.beginBlobTransfer !== 'function') {
      return Promise.resolve(null);
    }
    var totalSize = blob.size || 0;
    var blobToken = bridge.beginBlobTransfer(
      fileName || 'blob.bin',
      mimeType || blob.type || 'application/octet-stream',
      totalSize,
      parentKey || '',
      sliceStart || 0,
      sliceEnd || Math.max(0, totalSize - 1)
    );
    if (!blobToken) return Promise.resolve(null);

    var offset = 0;
    function pumpNext() {
      if (offset >= totalSize) {
        var finalToken = bridge.finishBlobTransfer(blobToken);
        return Promise.resolve(finalToken || null);
      }
      var nextEnd = Math.min(offset + BLOB_STREAM_CHUNK_BYTES, totalSize);
      var part = blob.slice(offset, nextEnd);
      offset = nextEnd;
      return readBlobSliceAsArrayBuffer(part).then(function (ab) {
        var b64 = arrayBufferToBase64(ab);
        var ok = bridge.appendBlobChunk(blobToken, b64);
        if (!ok) {
          bridge.abortBlobTransfer(blobToken);
          return null;
        }
        return pumpNext();
      }).catch(function () {
        try { bridge.abortBlobTransfer(blobToken); } catch (e) {}
        return null;
      });
    }
    return pumpNext();
  }

  function resolveFileOrBlobToNativeToken(fileOrBlob, fallbackName, host) {
    var bridge = getBridge();
    if (!bridge) return Promise.resolve(null);

    var isFile = typeof File !== 'undefined' && fileOrBlob instanceof File;
    var sliceMeta = sliceMetaMap ? sliceMetaMap.get(fileOrBlob) : null;
    var name = isFile ? (fileOrBlob.name || fallbackName || 'upload.bin') :
      (sliceMeta ? sliceMeta.parentName : (fallbackName || 'blob.bin'));
    var size = fileOrBlob.size || 0;
    var type = fileOrBlob.type || (sliceMeta ? sliceMeta.parentType : 'application/octet-stream');
    var lastMod = isFile ? (fileOrBlob.lastModified || 0) : (sliceMeta ? sliceMeta.parentLastModified : 0);

    // 1. Try O(1) zero-copy match against SelectedFileRegistry
    if (isFile && !sliceMeta) {
      try {
        var matchedToken = bridge.matchSelectedFile(name, size, type, lastMod);
        if (matchedToken) {
          return Promise.resolve({
            token: matchedToken,
            fileName: name,
            sizeBytes: size,
            mimeType: type,
            isDynamicBlob: false,
            sliceMeta: null
          });
        }
      } catch (e) {}
    }

    // 2. If this is a slice of a registered file and not mutated, still stream slice safely as blob
    var parentKey = sliceMeta
      ? (host + '::' + sliceMeta.parentName + '::' + sliceMeta.parentSize)
      : (host + '::' + name + '::' + size);

    return streamBlobToNative(
      fileOrBlob,
      name,
      type,
      parentKey,
      sliceMeta ? sliceMeta.sliceStart : 0,
      sliceMeta ? sliceMeta.sliceEnd : Math.max(0, size - 1)
    ).then(function (blobToken) {
      if (!blobToken) return null;
      return {
        token: blobToken,
        fileName: name,
        sizeBytes: size,
        mimeType: type,
        isDynamicBlob: true,
        sliceMeta: sliceMeta
      };
    });
  }

  function normalizeHeaders(rawHeaders) {
    var result = {};
    if (!rawHeaders) return result;
    try {
      if (typeof Headers !== 'undefined' && rawHeaders instanceof Headers) {
        rawHeaders.forEach(function (val, key) { result[key] = String(val); });
      } else if (Array.isArray(rawHeaders)) {
        for (var i = 0; i < rawHeaders.length; i++) {
          var pair = rawHeaders[i];
          if (pair && pair.length >= 2) result[String(pair[0])] = String(pair[1]);
        }
      } else if (typeof rawHeaders === 'object') {
        var keys = Object.keys(rawHeaders);
        for (var j = 0; j < keys.length; j++) {
          result[keys[j]] = String(rawHeaders[keys[j]]);
        }
      }
    } catch (e) {}
    return result;
  }

  function hasChunkedHeaders(headersMap) {
    var keys = Object.keys(headersMap || {});
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i].toLowerCase();
      if (k === 'content-range' || k === 'tus-resumable' || k === 'upload-offset' || k === 'x-chunk-index') {
        return true;
      }
    }
    return false;
  }

  function detectContentRangeTotal(headersMap) {
    var keys = Object.keys(headersMap || {});
    for (var i = 0; i < keys.length; i++) {
      if (keys[i].toLowerCase() === 'content-range') {
        var val = headersMap[keys[i]];
        var match = /bytes\s+(\d+)-(\d+)\/(\d+|\*)/i.exec(val);
        if (match) {
          return {
            start: parseInt(match[1], 10) || 0,
            end: parseInt(match[2], 10) || 0,
            total: match[3] === '*' ? 0 : (parseInt(match[3], 10) || 0)
          };
        }
      }
    }
    return null;
  }

  // ---------------------------------------------------------------------------
  // 2. Inspect outgoing body (FormData / File / Blob / ArrayBuffer)
  // ---------------------------------------------------------------------------
  function analyzeBody(body, headersMap, absUrl) {
    if (!body) return Promise.resolve(null);
    var host = extractHost(absUrl);

    // Case A: FormData
    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      var entries = [];
      var fileCount = 0;
      if (typeof body.forEach === 'function') {
        body.forEach(function (value, key) {
          if ((typeof File !== 'undefined' && value instanceof File) ||
              (typeof Blob !== 'undefined' && value instanceof Blob)) {
            fileCount += 1;
            entries.push({ isFile: true, key: key, value: value });
          } else {
            entries.push({ isFile: false, key: key, value: String(value) });
          }
        });
      }
      if (fileCount === 0) return Promise.resolve(null);

      var orderedParts = [];
      var primaryFileInfo = null;
      var chain = Promise.resolve();
      entries.forEach(function (entry) {
        chain = chain.then(function () {
          if (!entry.isFile) {
            orderedParts.push({ kind: 'text', name: entry.key, value: entry.value });
            return;
          }
          return resolveFileOrBlobToNativeToken(entry.value, entry.key + '.bin', host).then(function (resolved) {
            if (resolved) {
              if (!primaryFileInfo) primaryFileInfo = resolved;
              orderedParts.push({
                kind: 'file',
                name: entry.key,
                token: resolved.token,
                fileName: resolved.fileName,
                mimeType: resolved.mimeType,
                sizeBytes: resolved.sizeBytes
              });
            }
          });
        });
      });

      return chain.then(function () {
        if (!primaryFileInfo) return null;
        return {
          bodyKind: 'multipart',
          orderedParts: orderedParts,
          primaryFile: primaryFileInfo
        };
      });
    }

    // Case B: File or Blob
    if ((typeof File !== 'undefined' && body instanceof File) ||
        (typeof Blob !== 'undefined' && body instanceof Blob)) {
      var isFileObj = typeof File !== 'undefined' && body instanceof File;
      var sliceMeta = sliceMetaMap ? sliceMetaMap.get(body) : null;
      var isRange = hasChunkedHeaders(headersMap);
      if (!isFileObj && !sliceMeta && !isRange && (body.size || 0) < BINARY_THRESHOLD_BYTES) {
        return Promise.resolve(null);
      }
      return resolveFileOrBlobToNativeToken(body, 'upload.bin', host).then(function (resolved) {
        if (!resolved) return null;
        return {
          bodyKind: 'raw_binary',
          orderedParts: [],
          primaryFile: resolved
        };
      });
    }

    // Case C: ArrayBuffer or TypedArray > 256 KB (or chunked range)
    var isArrayBuffer = typeof ArrayBuffer !== 'undefined' && body instanceof ArrayBuffer;
    var isArrayView = typeof ArrayBuffer !== 'undefined' && typeof ArrayBuffer.isView === 'function' && ArrayBuffer.isView(body);
    if (isArrayBuffer || isArrayView) {
      var byteLen = body.byteLength || 0;
      if (byteLen >= BINARY_THRESHOLD_BYTES || hasChunkedHeaders(headersMap)) {
        var contentType = headersMap['Content-Type'] || headersMap['content-type'] || 'application/octet-stream';
        var wrappedBlob = new Blob([body], { type: contentType });
        return resolveFileOrBlobToNativeToken(wrappedBlob, 'binary_chunk.bin', host).then(function (resolved) {
          if (!resolved) return null;
          return {
            bodyKind: 'raw_binary',
            orderedParts: [],
            primaryFile: resolved
          };
        });
      }
    }

    return Promise.resolve(null);
  }

  function buildDispatchPayload(requestId, absUrl, method, headersMap, analyzed) {
    var host = extractHost(absUrl);
    var rangeInfo = detectContentRangeTotal(headersMap);
    var sliceMeta = analyzed.primaryFile.sliceMeta;
    var isChunked = recordHostBurst(host, analyzed.primaryFile.sizeBytes, hasChunkedHeaders(headersMap) || !!sliceMeta);

    var parentFileName = sliceMeta ? sliceMeta.parentName : analyzed.primaryFile.fileName;
    var parentTotalBytes = (rangeInfo && rangeInfo.total > 0)
      ? rangeInfo.total
      : (sliceMeta && sliceMeta.parentSize > 0 ? sliceMeta.parentSize : analyzed.primaryFile.sizeBytes);

    var aggregationKey = isChunked
      ? (host + '::' + parentFileName + '::' + parentTotalBytes)
      : '';

    return {
      requestId: requestId,
      targetUrl: absUrl,
      method: (method || 'POST').toUpperCase(),
      bodyKind: analyzed.bodyKind,
      headers: headersMap,
      orderedParts: analyzed.orderedParts,
      fileToken: analyzed.primaryFile.token,
      fileName: parentFileName,
      mimeType: analyzed.primaryFile.mimeType,
      chunkSizeBytes: analyzed.primaryFile.sizeBytes,
      parentTotalBytes: parentTotalBytes,
      sliceStart: rangeInfo ? rangeInfo.start : (sliceMeta ? sliceMeta.sliceStart : 0),
      sliceEnd: rangeInfo ? rangeInfo.end : (sliceMeta ? sliceMeta.sliceEnd : Math.max(0, analyzed.primaryFile.sizeBytes - 1)),
      isChunkedSession: isChunked,
      aggregationKey: aggregationKey,
      origin: window.location.origin || '',
      referer: window.location.href || '',
      userAgent: navigator.userAgent || ''
    };
  }

  // ---------------------------------------------------------------------------
  // 3. Bidirectional Native -> JS Callback Dispatcher (Progress + Response Replay)
  // ---------------------------------------------------------------------------
  function dispatchSyntheticProgress(xhr, loaded, total) {
    try {
      var eventInit = { lengthComputable: total > 0, loaded: loaded, total: total };
      var ev = typeof ProgressEvent === 'function'
        ? new ProgressEvent('progress', eventInit)
        : (function () {
            var e = document.createEvent('Event');
            e.initEvent('progress', false, false);
            e.lengthComputable = total > 0;
            e.loaded = loaded;
            e.total = total;
            return e;
          })();
      if (xhr.upload) {
        if (typeof xhr.upload.dispatchEvent === 'function') {
          xhr.upload.dispatchEvent(ev);
        } else if (typeof xhr.upload.onprogress === 'function') {
          xhr.upload.onprogress(ev);
        }
      }
    } catch (e) {}
  }

  function applySyntheticXhrResponse(xhr, msg) {
    try {
      var status = typeof msg.status === 'number' ? msg.status : 200;
      var statusText = msg.statusText || (status >= 200 && status < 300 ? 'OK' : 'Error');
      var bodyText = typeof msg.body === 'string' ? msg.body : '';
      var headersMap = msg.headers || {};
      var responseUrl = msg.responseUrl || xhr.__putAirUrl || '';

      var responseVal = bodyText;
      if (xhr.responseType === 'json') {
        try { responseVal = JSON.parse(bodyText); } catch (e) { responseVal = null; }
      } else if (xhr.responseType === 'blob') {
        responseVal = new Blob([bodyText], { type: headersMap['content-type'] || 'application/octet-stream' });
      } else if (xhr.responseType === 'arraybuffer') {
        responseVal = new TextEncoder().encode(bodyText).buffer;
      }

      var rawHeadersStr = Object.keys(headersMap).map(function (k) {
        return k.toLowerCase() + ': ' + headersMap[k];
      }).join('\r\n');

      Object.defineProperty(xhr, 'readyState', { configurable: true, get: function () { return 4; } });
      Object.defineProperty(xhr, 'status', { configurable: true, get: function () { return status; } });
      Object.defineProperty(xhr, 'statusText', { configurable: true, get: function () { return statusText; } });
      Object.defineProperty(xhr, 'responseText', { configurable: true, get: function () { return bodyText; } });
      Object.defineProperty(xhr, 'response', { configurable: true, get: function () { return responseVal; } });
      Object.defineProperty(xhr, 'responseURL', { configurable: true, get: function () { return responseUrl; } });

      xhr.getAllResponseHeaders = function () { return rawHeadersStr; };
      xhr.getResponseHeader = function (name) {
        if (!name) return null;
        var target = String(name).toLowerCase();
        var keys = Object.keys(headersMap);
        for (var i = 0; i < keys.length; i++) {
          if (keys[i].toLowerCase() === target) return headersMap[keys[i]];
        }
        return null;
      };

      if (xhr.upload) {
        try { xhr.upload.dispatchEvent(new Event('load')); } catch (e) {}
        try { xhr.upload.dispatchEvent(new Event('loadend')); } catch (e) {}
      }
      try { xhr.dispatchEvent(new Event('readystatechange')); } catch (e) {}
      try { xhr.dispatchEvent(new Event('load')); } catch (e) {}
      try { xhr.dispatchEvent(new Event('loadend')); } catch (e) {}
    } catch (e) {}
  }

  window.__putAirNativeCallback = function (msg) {
    if (!msg || !msg.requestId) return;
    var entry = pendingRequests[msg.requestId];
    if (!entry) return;

    if (msg.event === 'progress') {
      if (entry.type === 'xhr' && entry.xhr) {
        dispatchSyntheticProgress(entry.xhr, msg.loaded || 0, msg.total || entry.totalBytes || 0);
      }
      return;
    }

    delete pendingRequests[msg.requestId];

    if (msg.event === 'complete') {
      if (entry.type === 'fetch') {
        try {
          var status = typeof msg.status === 'number' ? msg.status : 200;
          var respHeaders = new Headers();
          var map = msg.headers || {};
          Object.keys(map).forEach(function (k) {
            try { respHeaders.append(k, String(map[k])); } catch (e) {}
          });
          var bodyInit = (status === 204 || status === 205 || status === 304) ? null : (msg.body || '');
          var resp = new Response(bodyInit, {
            status: status,
            statusText: msg.statusText || 'OK',
            headers: respHeaders
          });
          entry.resolve(resp);
        } catch (err) {
          entry.reject(err);
        }
      } else if (entry.type === 'xhr' && entry.xhr) {
        applySyntheticXhrResponse(entry.xhr, msg);
      }
      return;
    }

    if (msg.event === 'error') {
      if (entry.type === 'fetch') {
        entry.reject(new TypeError(msg.error || 'Background upload failed'));
      } else if (entry.type === 'xhr' && entry.xhr) {
        try {
          Object.defineProperty(entry.xhr, 'readyState', { configurable: true, get: function () { return 4; } });
          Object.defineProperty(entry.xhr, 'status', { configurable: true, get: function () { return 0; } });
          if (entry.xhr.upload) {
            try { entry.xhr.upload.dispatchEvent(new Event('error')); } catch (e) {}
            try { entry.xhr.upload.dispatchEvent(new Event('loadend')); } catch (e) {}
          }
          entry.xhr.dispatchEvent(new Event('readystatechange'));
          entry.xhr.dispatchEvent(new Event('error'));
          entry.xhr.dispatchEvent(new Event('loadend'));
        } catch (e) {}
      }
    }
  };

  // ---------------------------------------------------------------------------
  // 4. Tier 2A: HTML <form> Interception (submit event + prototype.submit)
  // ---------------------------------------------------------------------------
  function interceptHtmlForm(form) {
    if (!form || !form.querySelectorAll) return false;
    var bridge = getBridge();
    if (!bridge || typeof bridge.startUniversalUpload !== 'function') return false;

    var fileInputs = form.querySelectorAll('input[type="file"]');
    var hasFiles = false;
    for (var i = 0; i < fileInputs.length; i++) {
      if (fileInputs[i].files && fileInputs[i].files.length > 0) {
        hasFiles = true;
        break;
      }
    }
    if (!hasFiles) return false;

    var absUrl = resolveAbsoluteUrl(form.getAttribute('action'));
    if (!isHttpUrl(absUrl)) return false;
    var method = (form.getAttribute('method') || 'POST').toUpperCase();
    var fd = new FormData(form);

    analyzeBody(fd, {}, absUrl).then(function (analyzed) {
      if (!analyzed) {
        HTMLFormElement.prototype.__putAirOrigSubmit.call(form);
        return;
      }
      var reqId = nextRequestId();
      var payload = buildDispatchPayload(reqId, absUrl, method, {}, analyzed);
      var started = bridge.startUniversalUpload(JSON.stringify(payload));
      if (!started) {
        HTMLFormElement.prototype.__putAirOrigSubmit.call(form);
      }
    }).catch(function () {
      try { HTMLFormElement.prototype.__putAirOrigSubmit.call(form); } catch (e) {}
    });

    return true;
  }

  document.addEventListener('submit', function (ev) {
    try {
      if (ev.defaultPrevented) return;
      if (interceptHtmlForm(ev.target)) {
        ev.preventDefault();
        ev.stopPropagation();
      }
    } catch (e) {}
  }, true);

  if (typeof HTMLFormElement !== 'undefined' && HTMLFormElement.prototype && !HTMLFormElement.prototype.__putAirOrigSubmit) {
    HTMLFormElement.prototype.__putAirOrigSubmit = HTMLFormElement.prototype.submit;
    HTMLFormElement.prototype.submit = function () {
      try {
        if (interceptHtmlForm(this)) return;
      } catch (e) {}
      return HTMLFormElement.prototype.__putAirOrigSubmit.apply(this, arguments);
    };
  }

  // ---------------------------------------------------------------------------
  // 5. Tier 2B: XMLHttpRequest Interception with Synthetic Progress & Replay
  // ---------------------------------------------------------------------------
  var origXhrOpen = XMLHttpRequest.prototype.open;
  var origXhrSetHeader = XMLHttpRequest.prototype.setRequestHeader;
  var origXhrSend = XMLHttpRequest.prototype.send;
  var origXhrAbort = XMLHttpRequest.prototype.abort;

  XMLHttpRequest.prototype.open = function (method, url) {
    this.__putAirMethod = (method || 'POST').toUpperCase();
    this.__putAirUrl = resolveAbsoluteUrl(url);
    this.__putAirHeaders = {};
    this.__putAirRequestId = null;
    return origXhrOpen.apply(this, arguments);
  };

  XMLHttpRequest.prototype.setRequestHeader = function (k, v) {
    if (!this.__putAirHeaders) this.__putAirHeaders = {};
    this.__putAirHeaders[String(k)] = String(v);
    return origXhrSetHeader.apply(this, arguments);
  };

  XMLHttpRequest.prototype.abort = function () {
    if (this.__putAirRequestId) {
      var bridge = getBridge();
      try { bridge && bridge.cancelInterceptedUpload(this.__putAirRequestId); } catch (e) {}
      delete pendingRequests[this.__putAirRequestId];
      this.__putAirRequestId = null;
      return;
    }
    return origXhrAbort.apply(this, arguments);
  };

  XMLHttpRequest.prototype.send = function (body) {
    var xhr = this;
    var bridge = getBridge();
    var absUrl = xhr.__putAirUrl || window.location.href;
    var method = xhr.__putAirMethod || 'POST';
    var headersMap = xhr.__putAirHeaders || {};

    if (!bridge || !body || !isHttpUrl(absUrl) || (method !== 'POST' && method !== 'PUT' && method !== 'PATCH')) {
      return origXhrSend.apply(xhr, arguments);
    }

    var shouldInspect =
      (typeof FormData !== 'undefined' && body instanceof FormData) ||
      (typeof File !== 'undefined' && body instanceof File) ||
      (typeof Blob !== 'undefined' && body instanceof Blob) ||
      (typeof ArrayBuffer !== 'undefined' && (body instanceof ArrayBuffer || (ArrayBuffer.isView && ArrayBuffer.isView(body))));

    if (!shouldInspect) {
      return origXhrSend.apply(xhr, arguments);
    }

    // Notify Tier 3 Keep-Alive if rapid sliced/encrypted chunk stream detected
    var sliceMeta = sliceMetaMap ? sliceMetaMap.get(body) : null;
    if (sliceMeta && typeof bridge.notifyKeepAliveActivity === 'function') {
      try {
        var sessionKey = extractHost(absUrl) + '::' + sliceMeta.parentName + '::' + sliceMeta.parentSize;
        bridge.notifyKeepAliveActivity(
          sessionKey,
          sliceMeta.parentName,
          sliceMeta.parentSize,
          sliceMeta.sliceEnd + 1,
          absUrl,
          true
        );
      } catch (e) {}
    }

    var args = arguments;
    analyzeBody(body, headersMap, absUrl).then(function (analyzed) {
      if (!analyzed) {
        origXhrSend.apply(xhr, args);
        return;
      }
      var reqId = nextRequestId();
      xhr.__putAirRequestId = reqId;
      pendingRequests[reqId] = {
        type: 'xhr',
        xhr: xhr,
        totalBytes: analyzed.primaryFile.sizeBytes
      };

      var payload = buildDispatchPayload(reqId, absUrl, method, headersMap, analyzed);
      var started = bridge.startUniversalUpload(JSON.stringify(payload));
      if (!started) {
        delete pendingRequests[reqId];
        xhr.__putAirRequestId = null;
        origXhrSend.apply(xhr, args);
      }
    }).catch(function () {
      try { origXhrSend.apply(xhr, args); } catch (e) {}
    });
  };

  // ---------------------------------------------------------------------------
  // 6. Tier 2C: window.fetch Interception (Request object + (url, init))
  // ---------------------------------------------------------------------------
  var origFetch = window.fetch;
  if (typeof origFetch === 'function') {
    window.fetch = function (input, init) {
      var bridge = getBridge();
      if (!bridge) return origFetch.apply(this, arguments);

      var rawUrl = typeof input === 'string'
        ? input
        : (input && typeof input.url === 'string' ? input.url : '');
      var absUrl = resolveAbsoluteUrl(rawUrl);
      var method = ((init && init.method) || (input && input.method) || 'GET').toUpperCase();

      if (!isHttpUrl(absUrl) || (method !== 'POST' && method !== 'PUT' && method !== 'PATCH')) {
        return origFetch.apply(this, arguments);
      }

      var mergedHeaders = normalizeHeaders(input && input.headers);
      var initHeaders = normalizeHeaders(init && init.headers);
      Object.keys(initHeaders).forEach(function (k) { mergedHeaders[k] = initHeaders[k]; });

      var body = init && init.body !== undefined ? init.body : null;
      if (!body && typeof Request !== 'undefined' && input instanceof Request) {
        // Clone request body only when Content-Length/Content-Type hints binary or multipart
        var ct = (mergedHeaders['Content-Type'] || mergedHeaders['content-type'] || '').toLowerCase();
        var cl = parseInt(mergedHeaders['Content-Length'] || mergedHeaders['content-length'] || '0', 10) || 0;
        if (cl >= BINARY_THRESHOLD_BYTES || ct.indexOf('octet-stream') >= 0 || ct.indexOf('multipart/') >= 0 || hasChunkedHeaders(mergedHeaders)) {
          var cloned = input.clone();
          return cloned.blob().then(function (reqBlob) {
            return handleFetchUpload(input, init, absUrl, method, mergedHeaders, reqBlob);
          }).catch(function () {
            return origFetch.call(window, input, init);
          });
        }
        return origFetch.apply(this, arguments);
      }

      if (!body) return origFetch.apply(this, arguments);
      return handleFetchUpload(input, init, absUrl, method, mergedHeaders, body);
    };
  }

  function handleFetchUpload(input, init, absUrl, method, headersMap, body) {
    var bridge = getBridge();
    var sliceMeta = sliceMetaMap ? sliceMetaMap.get(body) : null;
    if (sliceMeta && typeof bridge.notifyKeepAliveActivity === 'function') {
      try {
        var sessionKey = extractHost(absUrl) + '::' + sliceMeta.parentName + '::' + sliceMeta.parentSize;
        bridge.notifyKeepAliveActivity(
          sessionKey,
          sliceMeta.parentName,
          sliceMeta.parentSize,
          sliceMeta.sliceEnd + 1,
          absUrl,
          true
        );
      } catch (e) {}
    }

    return analyzeBody(body, headersMap, absUrl).then(function (analyzed) {
      if (!analyzed) {
        return origFetch.call(window, input, init);
      }
      return new Promise(function (resolve, reject) {
        var reqId = nextRequestId();
        pendingRequests[reqId] = {
          type: 'fetch',
          resolve: resolve,
          reject: reject,
          totalBytes: analyzed.primaryFile.sizeBytes
        };

        if (init && init.signal) {
          init.signal.addEventListener('abort', function () {
            try { bridge.cancelInterceptedUpload(reqId); } catch (e) {}
            delete pendingRequests[reqId];
            reject(new DOMException('The user aborted a request.', 'AbortError'));
          }, { once: true });
        }

        var payload = buildDispatchPayload(reqId, absUrl, method, headersMap, analyzed);
        var started = bridge.startUniversalUpload(JSON.stringify(payload));
        if (!started) {
          delete pendingRequests[reqId];
          origFetch.call(window, input, init).then(resolve, reject);
        }
      });
    });
  }
})();
