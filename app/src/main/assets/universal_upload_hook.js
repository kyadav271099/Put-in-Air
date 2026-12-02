(function () {
  'use strict';
  if (window.__putAirUniversalHookInstalled) return;
  window.__putAirUniversalHookInstalled = true;

  var BRIDGE_NAME = 'PutAirBridge';
  var BINARY_THRESHOLD_BYTES = 64 * 1024; // 64 KiB threshold for raw binary blobs/buffers
  var BLOB_STREAM_CHUNK_BYTES = 64 * 1024; // 64 KiB base64 handoff slices (fallback only)
  var CHUNK_BURST_WINDOW_MS = 12000;

  var pendingRequests = Object.create(null);
  var requestSeq = 0;
  var sliceMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var xhrStateMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var hostBurstHistory = Object.create(null);

  function defineSafeMethod(target, propName, wrapperFn) {
    try {
      Object.defineProperty(target, propName, {
        configurable: true,
        writable: true,
        enumerable: false,
        value: wrapperFn
      });
    } catch (e) {
      try {
        target[propName] = wrapperFn;
      } catch (err) {}
    }
  }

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

  function isUploadMethod(method) {
    var m = (method || '').toUpperCase();
    return m === 'POST' || m === 'PUT' || m === 'PATCH';
  }

  // Always pass small auth, key-exchange, SRP, and API metadata calls straight through untouched
  function isSmallAuthOrApiEndpoint(absUrl, headersMap) {
    try {
      var u = new URL(absUrl);
      var p = (u.pathname || '').toLowerCase();
      if (p.indexOf('/auth') >= 0 ||
          p.indexOf('/oauth') >= 0 ||
          p.indexOf('/srp') >= 0 ||
          p.indexOf('/keys') >= 0 ||
          p.indexOf('/login') >= 0 ||
          p.indexOf('/token') >= 0 ||
          p.indexOf('/session') >= 0 ||
          p.indexOf('/events') >= 0) {
        return true;
      }
      var ct = (headersMap['Content-Type'] || headersMap['content-type'] || '').toLowerCase();
      if (ct.indexOf('application/json') >= 0 ||
          ct.indexOf('application/x-www-form-urlencoded') >= 0 ||
          ct.indexOf('text/plain') >= 0) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  function recordHostBurst(host, sizeBytes, hasRangeOrSlice) {
    var now = Date.now();
    var arr = hostBurstHistory[host] || [];
    arr = arr.filter(function (entry) { return now - entry.ts <= CHUNK_BURST_WINDOW_MS; });
    arr.push({ ts: now, size: sizeBytes, range: !!hasRangeOrSlice });
    hostBurstHistory[host] = arr;
    return arr.length >= 2 || !!hasRangeOrSlice;
  }

  // ---------------------------------------------------------------------------
  // 0. Track File.prototype.slice() / Blob.prototype.slice() via Reflect.apply
  // ---------------------------------------------------------------------------
  try {
    if (sliceMetaMap && typeof Blob !== 'undefined' && Blob.prototype && typeof Blob.prototype.slice === 'function') {
      var origBlobSlice = Blob.prototype.slice;
      defineSafeMethod(Blob.prototype, 'slice', function slice(start, end, contentType) {
        var sliced = Reflect.apply(origBlobSlice, this, arguments);
        try {
          var parentMeta = sliceMetaMap.get(this);
          var isFile = typeof File !== 'undefined' && this instanceof File;
          if (isFile || parentMeta) {
            var baseStart = parentMeta ? parentMeta.sliceStart : 0;
            var totalParentSize = parentMeta ? parentMeta.parentSize : (this.size || 0);
            var s = typeof start === 'number'
              ? (start < 0 ? Math.max(0, this.size + start) : Math.min(this.size, start))
              : 0;
            var e = typeof end === 'number'
              ? (end < 0 ? Math.max(0, this.size + end) : Math.min(this.size, end))
              : this.size;
            var len = Math.max(0, e - s);
            sliceMetaMap.set(sliced, {
              parentName: parentMeta ? parentMeta.parentName : (this.name || 'upload.bin'),
              parentSize: totalParentSize,
              parentType: parentMeta ? parentMeta.parentType : (this.type || 'application/octet-stream'),
              parentLastModified: parentMeta ? parentMeta.parentLastModified : (this.lastModified || 0),
              sliceStart: baseStart + s,
              sliceLength: len,
              sliceEnd: Math.max(baseStart + s, baseStart + s + len - 1)
            });
          }
        } catch (err) {}
        return sliced;
      });
    }
  } catch (e) {}

  // ---------------------------------------------------------------------------
  // 1. SelectedFileRegistry Zero-Copy Matcher + Dynamic Blob Fallback Streamer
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

    // 1. Full File -> O(1) zero-copy native FD match
    if (isFile && !sliceMeta) {
      try {
        var matchedToken = bridge.matchSelectedFile(name, size, type, lastMod);
        if (matchedToken) {
          return Promise.resolve({
            token: matchedToken,
            fileName: name,
            sizeBytes: size,
            mimeType: type,
            sliceStart: 0,
            sliceLength: size,
            parentTotalBytes: size,
            isSliceOfParentFd: false,
            sliceMeta: null
          });
        }
      } catch (e) {}
    }

    // 2. File.prototype.slice() chunk -> stream [sliceStart..sliceStart+sliceLength) from native FD
    if (sliceMeta) {
      try {
        var parentToken = bridge.matchSelectedFile(
          sliceMeta.parentName,
          sliceMeta.parentSize,
          sliceMeta.parentType,
          sliceMeta.parentLastModified
        );
        if (parentToken) {
          return Promise.resolve({
            token: parentToken,
            fileName: sliceMeta.parentName,
            sizeBytes: size,
            mimeType: sliceMeta.parentType || type,
            sliceStart: sliceMeta.sliceStart,
            sliceLength: size,
            parentTotalBytes: sliceMeta.parentSize,
            isSliceOfParentFd: true,
            sliceMeta: sliceMeta
          });
        }
      } catch (e) {}
    }

    // 3. Dynamically generated / WebCrypto-encrypted Blob -> stream cleanly to native cache FD
    var parentKey = sliceMeta
      ? (host + '::' + sliceMeta.parentName + '::' + sliceMeta.parentSize)
      : (host + '::' + name + '::' + size);

    return streamBlobToNative(
      fileOrBlob,
      name,
      type,
      parentKey,
      0,
      Math.max(0, size - 1)
    ).then(function (blobToken) {
      if (!blobToken) return null;
      return {
        token: blobToken,
        fileName: name,
        sizeBytes: size,
        mimeType: type,
        sliceStart: 0,
        sliceLength: size,
        parentTotalBytes: sliceMeta ? sliceMeta.parentSize : size,
        isSliceOfParentFd: false,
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
  //    Never intercepts small API, auth, or encryption-key requests.
  // ---------------------------------------------------------------------------
  function analyzeBody(body, headersMap, absUrl) {
    if (!body) return Promise.resolve(null);
    if (typeof body === 'string' || (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams)) {
      return Promise.resolve(null);
    }

    var host = extractHost(absUrl);

    // Case A: FormData (captures metadata text fields + substantial File/Blob entries in order)
    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      var entries = [];
      var fileCount = 0;
      var totalBinaryBytes = 0;
      var hasExplicitFile = false;
      if (typeof body.forEach === 'function') {
        body.forEach(function (value, key) {
          var isFileObj = typeof File !== 'undefined' && value instanceof File;
          var isBlobObj = typeof Blob !== 'undefined' && value instanceof Blob;
          if (isFileObj || isBlobObj) {
            fileCount += 1;
            totalBinaryBytes += (value.size || 0);
            if (isFileObj) hasExplicitFile = true;
            entries.push({ isFile: true, key: key, value: value });
          } else {
            entries.push({ isFile: false, key: key, value: String(value) });
          }
        });
      }
      if (fileCount === 0) return Promise.resolve(null);
      // Pass through small FormData encryption-key/metadata blobs (e.g., Proton key packets) untouched
      if (!hasExplicitFile && totalBinaryBytes < BINARY_THRESHOLD_BYTES && !hasChunkedHeaders(headersMap)) {
        return Promise.resolve(null);
      }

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
      var isFileObjB = typeof File !== 'undefined' && body instanceof File;
      var sliceMeta = sliceMetaMap ? sliceMetaMap.get(body) : null;
      var isRange = hasChunkedHeaders(headersMap);
      var ct = (body.type || headersMap['Content-Type'] || headersMap['content-type'] || '').toLowerCase();
      if (!isFileObjB && !sliceMeta && !isRange &&
          ((body.size || 0) < BINARY_THRESHOLD_BYTES || ct.indexOf('application/json') >= 0 || isSmallAuthOrApiEndpoint(absUrl, headersMap))) {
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

    // Case C: ArrayBuffer or TypedArray >= 64 KB (or chunked range), never small auth/key buffers
    var isArrayBuffer = typeof ArrayBuffer !== 'undefined' && body instanceof ArrayBuffer;
    var isArrayView = typeof ArrayBuffer !== 'undefined' && typeof ArrayBuffer.isView === 'function' && ArrayBuffer.isView(body);
    if (isArrayBuffer || isArrayView) {
      var byteLen = body.byteLength || 0;
      if ((byteLen >= BINARY_THRESHOLD_BYTES || hasChunkedHeaders(headersMap)) &&
          !isSmallAuthOrApiEndpoint(absUrl, headersMap)) {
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
    var primary = analyzed.primaryFile;
    var sliceMeta = primary.sliceMeta;
    var isChunked = recordHostBurst(
      host,
      primary.sizeBytes,
      hasChunkedHeaders(headersMap) || !!sliceMeta || primary.isSliceOfParentFd
    );

    var parentFileName = sliceMeta ? sliceMeta.parentName : primary.fileName;
    var parentTotalBytes = (rangeInfo && rangeInfo.total > 0)
      ? rangeInfo.total
      : (primary.parentTotalBytes > 0 ? primary.parentTotalBytes : primary.sizeBytes);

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
      fileToken: primary.token,
      fileName: parentFileName,
      mimeType: primary.mimeType,
      chunkSizeBytes: primary.sizeBytes,
      parentTotalBytes: parentTotalBytes,
      sliceStart: primary.isSliceOfParentFd ? primary.sliceStart : 0,
      sliceLength: primary.sliceLength || primary.sizeBytes,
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
      var st = xhrStateMap ? xhrStateMap.get(xhr) : null;
      var status = typeof msg.status === 'number' ? msg.status : 200;
      var statusText = msg.statusText || (status >= 200 && status < 300 ? 'OK' : 'Error');
      var bodyText = typeof msg.body === 'string' ? msg.body : '';
      var headersMap = msg.headers || {};
      var responseUrl = msg.responseUrl || (st && st.url) || '';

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

      defineSafeMethod(xhr, 'getAllResponseHeaders', function getAllResponseHeaders() { return rawHeadersStr; });
      defineSafeMethod(xhr, 'getResponseHeader', function getResponseHeader(name) {
        if (!name) return null;
        var target = String(name).toLowerCase();
        var keys = Object.keys(headersMap);
        for (var i = 0; i < keys.length; i++) {
          if (keys[i].toLowerCase() === target) return headersMap[keys[i]];
        }
        return null;
      });

      Object.defineProperty(xhr, 'status', { configurable: true, get: function () { return status; } });
      Object.defineProperty(xhr, 'statusText', { configurable: true, get: function () { return statusText; } });
      Object.defineProperty(xhr, 'responseText', { configurable: true, get: function () { return bodyText; } });
      Object.defineProperty(xhr, 'response', { configurable: true, get: function () { return responseVal; } });
      Object.defineProperty(xhr, 'responseURL', { configurable: true, get: function () { return responseUrl; } });

      Object.defineProperty(xhr, 'readyState', { configurable: true, get: function () { return 2; } });
      try { xhr.dispatchEvent(new Event('readystatechange')); } catch (e) {}
      Object.defineProperty(xhr, 'readyState', { configurable: true, get: function () { return 3; } });
      try { xhr.dispatchEvent(new Event('readystatechange')); } catch (e) {}
      Object.defineProperty(xhr, 'readyState', { configurable: true, get: function () { return 4; } });

      if (xhr.upload) {
        try { xhr.upload.dispatchEvent(new Event('load')); } catch (e) {}
        try { xhr.upload.dispatchEvent(new Event('loadend')); } catch (e) {}
      }
      try { xhr.dispatchEvent(new Event('readystatechange')); } catch (e) {}
      try { xhr.dispatchEvent(new Event('load')); } catch (e) {}
      try { xhr.dispatchEvent(new Event('loadend')); } catch (e) {}
    } catch (e) {}
  }

  defineSafeMethod(window, '__putAirNativeCallback', function (msg) {
    if (!msg || !msg.requestId) return;
    var entry = pendingRequests[msg.requestId];
    if (!entry) return;

    if (msg.event === 'progress') {
      if (entry.type === 'xhr' && entry.xhr) {
        var loaded = typeof msg.chunkLoaded === 'number' ? msg.chunkLoaded : (msg.loaded || 0);
        var total = typeof msg.chunkTotal === 'number' && msg.chunkTotal > 0 ? msg.chunkTotal : (msg.total || entry.totalBytes || 0);
        dispatchSyntheticProgress(entry.xhr, loaded, total);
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
  });

  // ---------------------------------------------------------------------------
  // 4. HTML <form> Interception (submit event + prototype.submit via Reflect.apply)
  // ---------------------------------------------------------------------------
  var origFormSubmit = (typeof HTMLFormElement !== 'undefined' && HTMLFormElement.prototype)
    ? HTMLFormElement.prototype.submit
    : null;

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
    if (!isUploadMethod(method)) return false;
    var fd = new FormData(form);

    analyzeBody(fd, {}, absUrl).then(function (analyzed) {
      if (!analyzed) {
        if (origFormSubmit) Reflect.apply(origFormSubmit, form, []);
        return;
      }
      var reqId = nextRequestId();
      var payload = buildDispatchPayload(reqId, absUrl, method, {}, analyzed);
      var started = bridge.startUniversalUpload(JSON.stringify(payload));
      if (!started && origFormSubmit) {
        Reflect.apply(origFormSubmit, form, []);
      }
    }).catch(function () {
      try { if (origFormSubmit) Reflect.apply(origFormSubmit, form, []); } catch (e) {}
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

  if (origFormSubmit) {
    defineSafeMethod(HTMLFormElement.prototype, 'submit', function submit() {
      try {
        if (interceptHtmlForm(this)) return;
      } catch (e) {}
      return Reflect.apply(origFormSubmit, this, arguments);
    });
  }

  // ---------------------------------------------------------------------------
  // 5. XMLHttpRequest Interception (preserves prototype chain via WeakMap + Reflect.apply)
  // ---------------------------------------------------------------------------
  if (typeof XMLHttpRequest !== 'undefined' && XMLHttpRequest.prototype) {
    var origXhrOpen = XMLHttpRequest.prototype.open;
    var origXhrSetHeader = XMLHttpRequest.prototype.setRequestHeader;
    var origXhrSend = XMLHttpRequest.prototype.send;
    var origXhrAbort = XMLHttpRequest.prototype.abort;

    function getXhrState(xhr) {
      if (!xhrStateMap) return null;
      var st = xhrStateMap.get(xhr);
      if (!st) {
        st = { method: 'POST', url: window.location.href, headers: {}, requestId: null };
        xhrStateMap.set(xhr, st);
      }
      return st;
    }

    defineSafeMethod(XMLHttpRequest.prototype, 'open', function open(method, url) {
      var st = getXhrState(this);
      if (st) {
        st.method = (method || 'POST').toUpperCase();
        st.url = resolveAbsoluteUrl(url);
        st.headers = {};
        st.requestId = null;
      }
      return Reflect.apply(origXhrOpen, this, arguments);
    });

    defineSafeMethod(XMLHttpRequest.prototype, 'setRequestHeader', function setRequestHeader(k, v) {
      var st = getXhrState(this);
      if (st) {
        var key = String(k);
        var val = String(v);
        st.headers[key] = st.headers[key] ? (st.headers[key] + ', ' + val) : val;
      }
      return Reflect.apply(origXhrSetHeader, this, arguments);
    });

    defineSafeMethod(XMLHttpRequest.prototype, 'abort', function abort() {
      var st = getXhrState(this);
      if (st && st.requestId) {
        var bridge = getBridge();
        try { bridge && bridge.cancelInterceptedUpload(st.requestId); } catch (e) {}
        delete pendingRequests[st.requestId];
        st.requestId = null;
        return;
      }
      return Reflect.apply(origXhrAbort, this, arguments);
    });

    defineSafeMethod(XMLHttpRequest.prototype, 'send', function send(body) {
      var xhr = this;
      var bridge = getBridge();
      var st = getXhrState(xhr);
      var absUrl = (st && st.url) || window.location.href;
      var method = (st && st.method) || 'POST';
      var headersMap = (st && st.headers) || {};

      if (!bridge || !body || !isHttpUrl(absUrl) || !isUploadMethod(method)) {
        return Reflect.apply(origXhrSend, xhr, arguments);
      }

      var shouldInspect =
        (typeof FormData !== 'undefined' && body instanceof FormData) ||
        (typeof File !== 'undefined' && body instanceof File) ||
        (typeof Blob !== 'undefined' && body instanceof Blob) ||
        (typeof ArrayBuffer !== 'undefined' && (body instanceof ArrayBuffer || (ArrayBuffer.isView && ArrayBuffer.isView(body))));

      if (!shouldInspect) {
        return Reflect.apply(origXhrSend, xhr, arguments);
      }

      var args = arguments;
      analyzeBody(body, headersMap, absUrl).then(function (analyzed) {
        if (!analyzed) {
          Reflect.apply(origXhrSend, xhr, args);
          return;
        }
        var reqId = nextRequestId();
        if (st) st.requestId = reqId;
        pendingRequests[reqId] = {
          type: 'xhr',
          xhr: xhr,
          totalBytes: analyzed.primaryFile.sizeBytes
        };

        var payload = buildDispatchPayload(reqId, absUrl, method, headersMap, analyzed);
        var started = bridge.startUniversalUpload(JSON.stringify(payload));
        if (!started) {
          delete pendingRequests[reqId];
          if (st) st.requestId = null;
          Reflect.apply(origXhrSend, xhr, args);
        }
      }).catch(function () {
        try { Reflect.apply(origXhrSend, xhr, args); } catch (e) {}
      });
    });
  }

  // ---------------------------------------------------------------------------
  // 6. window.fetch Interception (preserves Request/Response/Headers untouched)
  // ---------------------------------------------------------------------------
  var origFetch = window.fetch;
  if (typeof origFetch === 'function') {
    defineSafeMethod(window, 'fetch', function fetch(input, init) {
      var bridge = getBridge();
      if (!bridge) return Reflect.apply(origFetch, this, arguments);

      var rawUrl = typeof input === 'string'
        ? input
        : (input && typeof input.url === 'string' ? input.url : '');
      var absUrl = resolveAbsoluteUrl(rawUrl);
      var method = ((init && init.method) || (input && input.method) || 'GET').toUpperCase();

      if (!isHttpUrl(absUrl) || !isUploadMethod(method)) {
        return Reflect.apply(origFetch, this, arguments);
      }

      var mergedHeaders = normalizeHeaders(input && input.headers);
      var initHeaders = normalizeHeaders(init && init.headers);
      Object.keys(initHeaders).forEach(function (k) { mergedHeaders[k] = initHeaders[k]; });

      var body = init && init.body !== undefined ? init.body : null;
      if (!body && typeof Request !== 'undefined' && input instanceof Request) {
        if (isSmallAuthOrApiEndpoint(absUrl, mergedHeaders)) {
          return Reflect.apply(origFetch, this, arguments);
        }
        var ct = (mergedHeaders['Content-Type'] || mergedHeaders['content-type'] || '').toLowerCase();
        var cl = parseInt(mergedHeaders['Content-Length'] || mergedHeaders['content-length'] || '0', 10) || 0;
        if (cl >= BINARY_THRESHOLD_BYTES || ct.indexOf('octet-stream') >= 0 || ct.indexOf('multipart/') >= 0 || hasChunkedHeaders(mergedHeaders)) {
          var cloned = input.clone();
          return cloned.blob().then(function (reqBlob) {
            return handleFetchUpload(input, init, absUrl, method, mergedHeaders, reqBlob);
          }).catch(function () {
            return Reflect.apply(origFetch, window, [input, init]);
          });
        }
        return Reflect.apply(origFetch, this, arguments);
      }

      if (!body) return Reflect.apply(origFetch, this, arguments);
      return handleFetchUpload(input, init, absUrl, method, mergedHeaders, body);
    });
  }

  function handleFetchUpload(input, init, absUrl, method, headersMap, body) {
    var bridge = getBridge();
    return analyzeBody(body, headersMap, absUrl).then(function (analyzed) {
      if (!analyzed) {
        return Reflect.apply(origFetch, window, [input, init]);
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
          Reflect.apply(origFetch, window, [input, init]).then(resolve, reject);
        }
      });
    });
  }
})();
