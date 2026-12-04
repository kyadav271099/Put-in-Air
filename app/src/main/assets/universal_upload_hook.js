(function () {
  'use strict';
  if (window.__putAirUniversalHookInstalled) return;
  window.__putAirUniversalHookInstalled = true;

  var BRIDGE_NAME = 'PutAirBridge';
  var BINARY_THRESHOLD_BYTES = 64 * 1024; // 64 KiB threshold for raw binary blobs/buffers
  var BLOB_STREAM_CHUNK_BYTES = 64 * 1024; // 64 KiB base64 handoff slices (paced to prevent GC spikes)
  var MAX_CONCURRENT_BLOB_HANDOFFS = 4; // Cap simultaneous Blob.arrayBuffer() handoffs so 15-block bursts never spike heap
  var CHUNK_BURST_WINDOW_MS = 120000; // 120s window for multi-chunk / encrypted block bursts
  var FILE_SESSION_TTL_MS = 30 * 60 * 1000; // 30 minutes max retention for active file sessions
  var HEARTBEAT_INTERVAL_MS = 10000; // 10s keep-alive heartbeat pulse for parked WebViews
  var WEBLOCK_NAME = 'putair_active_upload';
  var WEBLOCK_INTER_CHUNK_GRACE_MS = 25000; // Bridge brief WebWorker encryption gaps between chunks

  var pendingRequests = Object.create(null);
  var requestSeq = 0;
  var sessionSeq = 0;
  var sliceMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var xhrStateMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var hostBurstHistory = Object.create(null);
  var domainFallbackSessions = Object.create(null);
  var fileSessions = []; // ordered newest-first
  var activeInFlightBySession = Object.create(null);
  var activeUploadsTotal = 0;
  var heartbeatTimerId = null;
  var webLockHeld = false;
  var webLockReleaseFn = null;
  var webLockEpoch = 0;
  var webLockReleaseTimerId = null;

  var GENERIC_BLOB_NAMES = {
    '': true,
    'blob': true,
    'blob.bin': true,
    'upload': true,
    'upload.bin': true,
    'binary_chunk': true,
    'binary_chunk.bin': true,
    'chunk': true,
    'chunk.bin': true,
    'file': true,
    'file.bin': true,
    'data': true,
    'data.bin': true,
    'part': true,
    'part.bin': true,
    'block': true,
    'block.bin': true
  };

  var MULTI_PART_TLDS = {
    'co.uk': true,
    'org.uk': true,
    'ac.uk': true,
    'gov.uk': true,
    'com.au': true,
    'net.au': true,
    'org.au': true,
    'co.jp': true,
    'ne.jp': true,
    'or.jp': true,
    'com.br': true,
    'com.mx': true,
    'co.in': true,
    'com.sg': true,
    'co.nz': true,
    'co.za': true,
    'com.cn': true,
    'com.tw': true,
    'com.hk': true
  };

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

  function getWebViewId() {
    try {
      return typeof window.__putairWebViewId === 'string' ? window.__putairWebViewId : '';
    } catch (e) {
      return '';
    }
  }

  function nextRequestId() {
    requestSeq += 1;
    return 'req_' + Date.now() + '_' + requestSeq + '_' + Math.floor(Math.random() * 100000);
  }

  function nextSessionId(prefix) {
    sessionSeq += 1;
    return (prefix || 'sess') + '_' + Date.now() + '_' + sessionSeq + '_' + Math.floor(Math.random() * 100000);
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
      return (new URL(absUrl).hostname || 'unknown').toLowerCase().replace(/^www\./, '');
    } catch (e) {
      return 'unknown';
    }
  }

  function extractRootDomain(host) {
    var clean = String(host || '').toLowerCase().trim().replace(/^www\./, '');
    if (!clean || clean === 'localhost' || /^\d+\.\d+\.\d+\.\d+$/.test(clean) || clean.indexOf(':') >= 0) {
      return clean || 'unknown';
    }
    var parts = clean.split('.').filter(Boolean);
    if (parts.length <= 2) return clean;
    var lastTwo = parts[parts.length - 2] + '.' + parts[parts.length - 1];
    if (MULTI_PART_TLDS[lastTwo] && parts.length >= 3) {
      return parts[parts.length - 3] + '.' + lastTwo;
    }
    return lastTwo;
  }

  function isGenericBlobName(name) {
    var clean = String(name || '').trim().toLowerCase();
    if (GENERIC_BLOB_NAMES[clean]) return true;
    if (/^(blob|chunk|part|block|slice|file|data)[-_.]?\d*(\.bin)?$/.test(clean)) return true;
    return false;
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

  // ---------------------------------------------------------------------------
  // 0A. File Selection & Drag-and-Drop Session Tracker + Heartbeat Reporter
  // ---------------------------------------------------------------------------
  function pruneExpiredFileSessions() {
    var now = Date.now();
    fileSessions = fileSessions.filter(function (s) {
      var active = (activeInFlightBySession[s.sessionId] || 0) > 0;
      return active || (now - s.lastUsedAt) <= FILE_SESSION_TTL_MS;
    });
    if (fileSessions.length > 24) {
      fileSessions.length = 24;
    }
  }

  function registerSelectedFileList(fileList) {
    if (!fileList || !fileList.length) return;
    var now = Date.now();
    var pageHost = extractHost(window.location.href);
    var rootDomain = extractRootDomain(pageHost);
    for (var i = 0; i < fileList.length; i++) {
      var f = fileList[i];
      if (!f || typeof f.name !== 'string') continue;
      var cleanName = f.name.trim();
      if (!cleanName || isGenericBlobName(cleanName)) continue;

      // Avoid duplicating identical file entry selected milliseconds ago
      var existing = null;
      for (var j = 0; j < fileSessions.length; j++) {
        var s = fileSessions[j];
        if (s.realFileName === cleanName &&
            s.totalSizeBytes === (f.size || 0) &&
            s.pageHost === pageHost &&
            (now - s.startedAt) < 15000) {
          existing = s;
          break;
        }
      }
      if (existing) {
        existing.lastUsedAt = now;
        continue;
      }

      fileSessions.unshift({
        sessionId: nextSessionId('file'),
        realFileName: cleanName,
        totalSizeBytes: f.size || 0,
        mimeType: f.type || 'application/octet-stream',
        lastModified: f.lastModified || 0,
        pageHost: pageHost,
        rootDomain: rootDomain,
        startedAt: now,
        lastUsedAt: now,
        chunkCount: 0,
        bytesDispatched: 0
      });
    }
    pruneExpiredFileSessions();
  }

  document.addEventListener('change', function (ev) {
    try {
      var target = ev && ev.target;
      if (target && target.tagName === 'INPUT' && target.type === 'file' && target.files && target.files.length > 0) {
        registerSelectedFileList(target.files);
      }
    } catch (e) {}
  }, true);

  document.addEventListener('drop', function (ev) {
    try {
      var dt = ev && ev.dataTransfer;
      if (dt && dt.files && dt.files.length > 0) {
        registerSelectedFileList(dt.files);
      }
    } catch (e) {}
  }, true);

  // Also observe File System Access API (showOpenFilePicker) when used by modern cloud drives
  try {
    if (typeof window.showOpenFilePicker === 'function') {
      var origShowOpenFilePicker = window.showOpenFilePicker;
      defineSafeMethod(window, 'showOpenFilePicker', function showOpenFilePicker() {
        return Reflect.apply(origShowOpenFilePicker, this, arguments).then(function (handles) {
          try {
            if (Array.isArray(handles)) {
              Promise.all(handles.map(function (h) {
                return (h && typeof h.getFile === 'function') ? h.getFile().catch(function () { return null; }) : null;
              })).then(function (files) {
                var valid = files.filter(Boolean);
                if (valid.length > 0) registerSelectedFileList(valid);
              });
            }
          } catch (e) {}
          return handles;
        });
      });
    }
  } catch (e) {}

  function computeTotalActiveCount() {
    var total = 0;
    var keys = Object.keys(activeInFlightBySession);
    for (var i = 0; i < keys.length; i++) {
      total += Math.max(0, activeInFlightBySession[keys[i]] || 0);
    }
    return total;
  }

  function hasPendingChunkedFileSession() {
    var now = Date.now();
    for (var i = 0; i < fileSessions.length; i++) {
      var s = fileSessions[i];
      if (!s) continue;
      if (s.totalSizeBytes > 0 &&
          s.bytesDispatched > 0 &&
          s.bytesDispatched < s.totalSizeBytes &&
          (now - s.lastUsedAt) <= WEBLOCK_INTER_CHUNK_GRACE_MS) {
        return true;
      }
    }
    return false;
  }

  function acquireUploadWebLock() {
    if (webLockReleaseTimerId !== null) {
      window.clearTimeout(webLockReleaseTimerId);
      webLockReleaseTimerId = null;
    }
    if (webLockHeld) return;
    try {
      if (typeof navigator !== 'undefined' &&
          navigator.locks &&
          typeof navigator.locks.request === 'function') {
        webLockHeld = true;
        var epoch = ++webLockEpoch;
        navigator.locks.request(WEBLOCK_NAME, function () {
          return new Promise(function (resolve) {
            if (epoch !== webLockEpoch || (activeUploadsTotal <= 0 && !hasPendingChunkedFileSession())) {
              webLockHeld = false;
              resolve();
              return;
            }
            webLockReleaseFn = function () {
              webLockReleaseFn = null;
              webLockHeld = false;
              resolve();
            };
          });
        }).catch(function () {
          if (epoch === webLockEpoch) {
            webLockHeld = false;
            webLockReleaseFn = null;
          }
        });
      }
    } catch (e) {
      webLockHeld = false;
    }
  }

  function releaseUploadWebLockNow() {
    if (webLockReleaseTimerId !== null) {
      window.clearTimeout(webLockReleaseTimerId);
      webLockReleaseTimerId = null;
    }
    webLockEpoch += 1;
    var fn = webLockReleaseFn;
    webLockReleaseFn = null;
    webLockHeld = false;
    if (typeof fn === 'function') {
      try { fn(); } catch (e) {}
    }
  }

  function scheduleWebLockReleaseIfIdle(immediate) {
    if (activeUploadsTotal > 0 || computeTotalActiveCount() > 0) return;
    if (immediate || !hasPendingChunkedFileSession()) {
      releaseUploadWebLockNow();
      return;
    }
    // Keep WebLock held briefly while WebWorker encrypts the next chunk so Chromium does not freeze
    if (webLockReleaseTimerId === null) {
      webLockReleaseTimerId = window.setTimeout(function () {
        webLockReleaseTimerId = null;
        if (activeUploadsTotal <= 0 && computeTotalActiveCount() <= 0) {
          releaseUploadWebLockNow();
        }
      }, WEBLOCK_INTER_CHUNK_GRACE_MS);
    }
  }

  function emitHeartbeat(sessionId) {
    var bridge = getBridge();
    if (!bridge || typeof bridge.onWebUploadHeartbeat !== 'function') return;
    var totalActive = computeTotalActiveCount();
    try {
      bridge.onWebUploadHeartbeat(getWebViewId(), String(sessionId || ''), totalActive);
    } catch (e) {}
  }

  function ensureHeartbeatLoop(sessionId) {
    acquireUploadWebLock();
    emitHeartbeat(sessionId);
    if (heartbeatTimerId === null && computeTotalActiveCount() > 0) {
      heartbeatTimerId = window.setInterval(function () {
        var count = computeTotalActiveCount();
        if (count <= 0) {
          window.clearInterval(heartbeatTimerId);
          heartbeatTimerId = null;
          emitHeartbeat('');
          scheduleWebLockReleaseIfIdle(false);
          return;
        }
        acquireUploadWebLock();
        var activeKeys = Object.keys(activeInFlightBySession);
        var primarySid = '';
        for (var i = 0; i < activeKeys.length; i++) {
          if ((activeInFlightBySession[activeKeys[i]] || 0) > 0) {
            primarySid = activeKeys[i];
            break;
          }
        }
        emitHeartbeat(primarySid);
      }, HEARTBEAT_INTERVAL_MS);
    }
  }

  function markChunkStarted(sessionId, isChunk) {
    activeUploadsTotal += 1;
    acquireUploadWebLock();
    if (!sessionId || !isChunk) return;
    activeInFlightBySession[sessionId] = (activeInFlightBySession[sessionId] || 0) + 1;
    ensureHeartbeatLoop(sessionId);
  }

  function markChunkFinished(sessionId, isChunk, forceReleaseLock) {
    activeUploadsTotal = Math.max(0, activeUploadsTotal - 1);
    if (sessionId && isChunk) {
      var prev = activeInFlightBySession[sessionId] || 0;
      if (prev <= 1) {
        delete activeInFlightBySession[sessionId];
      } else {
        activeInFlightBySession[sessionId] = prev - 1;
      }
      emitHeartbeat(sessionId);
      if (computeTotalActiveCount() <= 0 && heartbeatTimerId !== null) {
        window.clearInterval(heartbeatTimerId);
        heartbeatTimerId = null;
      }
    }
    scheduleWebLockReleaseIfIdle(!!forceReleaseLock);
  }

  defineSafeMethod(window, '__putairScreenPulse', function __putairScreenPulse() {
    try {
      var activeCount = computeTotalActiveCount();
      var hasPending = activeUploadsTotal > 0 || activeCount > 0 || hasPendingChunkedFileSession();
      if (hasPending) {
        acquireUploadWebLock();
        var activeKeys = Object.keys(activeInFlightBySession);
        var primarySid = '';
        for (var i = 0; i < activeKeys.length; i++) {
          if ((activeInFlightBySession[activeKeys[i]] || 0) > 0) {
            primarySid = activeKeys[i];
            break;
          }
        }
        if (!primarySid && fileSessions.length > 0 && fileSessions[0]) {
          primarySid = fileSessions[0].sessionId || '';
        }
        emitHeartbeat(primarySid);
      }
      // Dispatch a microtask + zero-delay macrotask wake so Chromium's JS event loop and
      // WebWorkers never stall when the Android display is off and locked.
      if (typeof queueMicrotask === 'function') {
        queueMicrotask(function () {
          if (hasPending) acquireUploadWebLock();
        });
      } else if (typeof Promise === 'function') {
        Promise.resolve().then(function () {
          if (hasPending) acquireUploadWebLock();
        });
      }
      window.setTimeout(function () {}, 0);
      return hasPending;
    } catch (e) {
      return false;
    }
  });

  function findMatchingFileSession(targetAbsUrl, explicitName, explicitSize, sliceMeta) {
    pruneExpiredFileSessions();
    if (!fileSessions.length) return null;

    var now = Date.now();
    var targetHost = extractHost(targetAbsUrl);
    var targetRoot = extractRootDomain(targetHost);
    var pageHost = extractHost(window.location.href);
    var pageRoot = extractRootDomain(pageHost);

    // 1. Deterministic match via File.prototype.slice() metadata
    if (sliceMeta && sliceMeta.parentName && !isGenericBlobName(sliceMeta.parentName)) {
      for (var i = 0; i < fileSessions.length; i++) {
        var s1 = fileSessions[i];
        if (s1.realFileName === sliceMeta.parentName &&
            (sliceMeta.parentSize <= 0 || s1.totalSizeBytes === sliceMeta.parentSize)) {
          s1.lastUsedAt = now;
          return s1;
        }
      }
    }

    // 2. Direct filename match when a real File name is supplied
    if (explicitName && !isGenericBlobName(explicitName)) {
      for (var j = 0; j < fileSessions.length; j++) {
        var s2 = fileSessions[j];
        if (s2.realFileName === explicitName &&
            (explicitSize <= 0 || s2.totalSizeBytes === explicitSize || explicitSize < s2.totalSizeBytes)) {
          s2.lastUsedAt = now;
          return s2;
        }
      }
    }

    // 3. Same pageHost or same rootDomain (e.g. drive.proton.me -> zrh-storage.proton.me)
    var bestDomainMatch = null;
    for (var k = 0; k < fileSessions.length; k++) {
      var s3 = fileSessions[k];
      var hostMatches = (s3.pageHost === targetHost || s3.rootDomain === targetRoot || s3.rootDomain === pageRoot);
      if (hostMatches) {
        // Prefer a session whose file isn't already completely surpassed by dispatched bytes
        var overheadAllowance = Math.max(256 * 1024, Math.ceil(s3.totalSizeBytes * 1.15));
        if (s3.totalSizeBytes <= 0 || s3.bytesDispatched < overheadAllowance) {
          s3.lastUsedAt = now;
          return s3;
        }
        if (!bestDomainMatch) bestDomainMatch = s3;
      }
    }
    if (bestDomainMatch && (now - bestDomainMatch.lastUsedAt) <= CHUNK_BURST_WINDOW_MS) {
      bestDomainMatch.lastUsedAt = now;
      return bestDomainMatch;
    }

    // 4. Presigned external storage URL (S3/R2/GCS/CDN) triggered right after picking a file on current page
    var latest = fileSessions[0];
    if (latest && latest.pageHost === pageHost && (now - latest.lastUsedAt) <= CHUNK_BURST_WINDOW_MS) {
      latest.lastUsedAt = now;
      return latest;
    }

    return null;
  }

  function recordDomainBurst(rootDomain, sizeBytes, hasRangeOrSlice) {
    var now = Date.now();
    var arr = hostBurstHistory[rootDomain] || [];
    arr = arr.filter(function (entry) { return now - entry.ts <= CHUNK_BURST_WINDOW_MS; });
    arr.push({ ts: now, size: sizeBytes, range: !!hasRangeOrSlice });
    hostBurstHistory[rootDomain] = arr;
    return arr.length >= 2 || !!hasRangeOrSlice;
  }

  function getOrCreateDomainFallbackSession(targetHost, rootDomain) {
    var now = Date.now();
    var existing = domainFallbackSessions[rootDomain];
    if (existing && (now - existing.lastUsedAt) <= CHUNK_BURST_WINDOW_MS) {
      existing.lastUsedAt = now;
      return existing;
    }
    var created = {
      sessionId: nextSessionId('blobburst'),
      realFileName: targetHost + '_upload_' + Math.floor(now / 1000) + '.bin',
      totalSizeBytes: 0,
      lastUsedAt: now
    };
    domainFallbackSessions[rootDomain] = created;
    return created;
  }

  // ---------------------------------------------------------------------------
  // 0B. Track File.prototype.slice() / Blob.prototype.slice() via Reflect.apply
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
            if (isFile && this.name && !isGenericBlobName(this.name)) {
              registerSelectedFileList([this]);
            }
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
              parentName: parentMeta ? parentMeta.parentName : (this.name || ''),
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
  var activeBlobHandoffs = 0;
  var blobHandoffWaitQueue = [];

  function withBlobHandoffSlot(taskFn) {
    return new Promise(function (resolve, reject) {
      function runTask() {
        activeBlobHandoffs += 1;
        var released = false;
        function releaseSlot() {
          if (released) return;
          released = true;
          activeBlobHandoffs = Math.max(0, activeBlobHandoffs - 1);
          if (blobHandoffWaitQueue.length > 0 && activeBlobHandoffs < MAX_CONCURRENT_BLOB_HANDOFFS) {
            var nextRun = blobHandoffWaitQueue.shift();
            if (typeof nextRun === 'function') nextRun();
          }
        }
        Promise.resolve().then(taskFn).then(function (result) {
          releaseSlot();
          resolve(result);
        }, function (err) {
          releaseSlot();
          reject(err);
        });
      }

      if (activeBlobHandoffs < MAX_CONCURRENT_BLOB_HANDOFFS) {
        runTask();
      } else {
        blobHandoffWaitQueue.push(runTask);
      }
    });
  }

  function arrayBufferToBase64(buffer) {
    var bytes = new Uint8Array(buffer);
    var binary = '';
    var step = 0x8000;
    for (var i = 0; i < bytes.length; i += step) {
      var sub = bytes.subarray(i, Math.min(i + step, bytes.length));
      binary += String.fromCharCode.apply(null, sub);
    }
    bytes = null;
    var encoded = btoa(binary);
    binary = '';
    return encoded;
  }

  function readBlobSliceAsArrayBuffer(blobSlice) {
    if (typeof blobSlice.arrayBuffer === 'function') {
      return blobSlice.arrayBuffer();
    }
    return new Promise(function (resolve, reject) {
      var reader = new FileReader();
      reader.onload = function () {
        var res = reader.result;
        reader.onload = null;
        reader.onerror = null;
        resolve(res);
      };
      reader.onerror = function () {
        var err = reader.error || new Error('FileReader error');
        reader.onload = null;
        reader.onerror = null;
        reject(err);
      };
      reader.readAsArrayBuffer(blobSlice);
    });
  }

  function streamBlobToNative(blobRef, fileName, mimeType, parentKey, sliceStart, sliceEnd) {
    return withBlobHandoffSlot(function () {
      var localBlob = blobRef;
      blobRef = null; // Drop outer closure reference immediately
      var bridge = getBridge();
      if (!bridge || typeof bridge.beginBlobTransfer !== 'function' || !localBlob) {
        localBlob = null;
        return Promise.resolve(null);
      }
      var totalSize = localBlob.size || 0;
      var blobToken = bridge.beginBlobTransfer(
        fileName || 'upload.bin',
        mimeType || localBlob.type || 'application/octet-stream',
        totalSize,
        parentKey || '',
        sliceStart || 0,
        sliceEnd || Math.max(0, totalSize - 1)
      );
      if (!blobToken) {
        localBlob = null;
        return Promise.resolve(null);
      }

      var offset = 0;
      function pumpNext() {
        if (offset >= totalSize) {
          localBlob = null; // Release Blob reference immediately once written to native temp file
          var finalToken = bridge.finishBlobTransfer(blobToken);
          return Promise.resolve(finalToken || null);
        }
        var nextEnd = Math.min(offset + BLOB_STREAM_CHUNK_BYTES, totalSize);
        var part = localBlob.slice(offset, nextEnd);
        offset = nextEnd;
        return readBlobSliceAsArrayBuffer(part).then(function (ab) {
          part = null;
          var b64 = arrayBufferToBase64(ab);
          ab = null; // Release ArrayBuffer immediately before native write
          var ok = bridge.appendBlobChunk(blobToken, b64);
          b64 = null;
          if (!ok) {
            localBlob = null;
            bridge.abortBlobTransfer(blobToken);
            return null;
          }
          return pumpNext();
        }).catch(function () {
          part = null;
          localBlob = null;
          try { bridge.abortBlobTransfer(blobToken); } catch (e) {}
          return null;
        });
      }
      return pumpNext();
    });
  }

  function resolveFileOrBlobToNativeToken(fileOrBlob, fallbackName, absUrl) {
    var bridge = getBridge();
    if (!bridge) return Promise.resolve(null);

    var host = extractHost(absUrl);
    var isFile = typeof File !== 'undefined' && fileOrBlob instanceof File;
    var sliceMeta = sliceMetaMap ? sliceMetaMap.get(fileOrBlob) : null;
    var rawName = isFile ? (fileOrBlob.name || '') : (sliceMeta ? (sliceMeta.parentName || '') : '');
    var size = fileOrBlob.size || 0;
    var matchedSession = findMatchingFileSession(absUrl, rawName, size, sliceMeta);

    var resolvedDisplayName = !isGenericBlobName(rawName)
      ? rawName
      : (matchedSession
          ? matchedSession.realFileName
          : (!isGenericBlobName(fallbackName) ? fallbackName : (host + '_upload_' + Math.floor(Date.now() / 1000) + '.bin')));

    var type = fileOrBlob.type ||
      (sliceMeta && sliceMeta.parentType) ||
      (matchedSession && matchedSession.mimeType) ||
      'application/octet-stream';
    var lastMod = isFile ? (fileOrBlob.lastModified || 0) : (sliceMeta ? sliceMeta.parentLastModified : 0);

    // 1. Full real File -> O(1) zero-copy native FD match
    if (isFile && !sliceMeta && !isGenericBlobName(rawName)) {
      try {
        var matchedToken = bridge.matchSelectedFile(rawName, size, type, lastMod);
        if (matchedToken) {
          return Promise.resolve({
            token: matchedToken,
            fileName: resolvedDisplayName,
            wireFileName: rawName,
            sizeBytes: size,
            mimeType: type,
            sliceStart: 0,
            sliceLength: size,
            parentTotalBytes: matchedSession ? Math.max(matchedSession.totalSizeBytes, size) : size,
            isSliceOfParentFd: false,
            isGenericBlob: false,
            sliceMeta: null,
            fileSession: matchedSession
          });
        }
      } catch (e) {}
    }

    // 2. File.prototype.slice() chunk -> stream [sliceStart..sliceStart+sliceLength) from native FD
    if (sliceMeta && sliceMeta.parentName && !isGenericBlobName(sliceMeta.parentName)) {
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
            fileName: resolvedDisplayName,
            wireFileName: sliceMeta.parentName,
            sizeBytes: size,
            mimeType: sliceMeta.parentType || type,
            sliceStart: sliceMeta.sliceStart,
            sliceLength: size,
            parentTotalBytes: Math.max(sliceMeta.parentSize || 0, matchedSession ? matchedSession.totalSizeBytes : 0, size),
            isSliceOfParentFd: true,
            isGenericBlob: false,
            sliceMeta: sliceMeta,
            fileSession: matchedSession
          });
        }
      } catch (e) {}
    }

    // 3. Dynamically generated / WebCrypto-encrypted Blob (e.g. Proton Drive 4 MB blocks)
    var isGeneric = isGenericBlobName(rawName);
    var wireName = (isFile && fileOrBlob.name) ? fileOrBlob.name : (isGeneric ? 'blob' : resolvedDisplayName);
    var parentKey = matchedSession
      ? matchedSession.sessionId
      : (extractRootDomain(host) + '::' + resolvedDisplayName + '::' + (sliceMeta ? sliceMeta.parentSize : size));

    var streamPromise = streamBlobToNative(
      fileOrBlob,
      resolvedDisplayName,
      type,
      parentKey,
      0,
      Math.max(0, size - 1)
    );
    fileOrBlob = null;
    return streamPromise.then(function (blobToken) {
      if (!blobToken) return null;
      return {
        token: blobToken,
        fileName: resolvedDisplayName,
        wireFileName: wireName,
        sizeBytes: size,
        mimeType: type,
        sliceStart: 0,
        sliceLength: size,
        parentTotalBytes: Math.max(
          matchedSession ? matchedSession.totalSizeBytes : 0,
          sliceMeta ? sliceMeta.parentSize : 0,
          size
        ),
        isSliceOfParentFd: false,
        isGenericBlob: isGeneric,
        sliceMeta: sliceMeta,
        fileSession: matchedSession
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
      if (k === 'content-range' ||
          k === 'tus-resumable' ||
          k === 'upload-offset' ||
          k === 'upload-length' ||
          k === 'x-chunk-index' ||
          k === 'x-upload-content-length') {
        return true;
      }
    }
    return false;
  }

  function detectContentRangeOrTusTotal(headersMap) {
    var keys = Object.keys(headersMap || {});
    var tusLength = 0;
    for (var i = 0; i < keys.length; i++) {
      var lk = keys[i].toLowerCase();
      if (lk === 'content-range') {
        var val = headersMap[keys[i]];
        var match = /bytes\s+(\d+)-(\d+)\/(\d+|\*)/i.exec(val);
        if (match) {
          return {
            start: parseInt(match[1], 10) || 0,
            end: parseInt(match[2], 10) || 0,
            total: match[3] === '*' ? 0 : (parseInt(match[3], 10) || 0)
          };
        }
      } else if (lk === 'upload-length' || lk === 'x-upload-content-length') {
        tusLength = parseInt(headersMap[keys[i]], 10) || 0;
      }
    }
    if (tusLength > 0) {
      return { start: 0, end: 0, total: tusLength };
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

    // Case A: FormData (captures metadata text fields + substantial File/Blob entries in order)
    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      var entries = [];
      var fileCount = 0;
      var totalBinaryBytes = 0;
      var hasExplicitRealFile = false;
      if (typeof body.forEach === 'function') {
        body.forEach(function (value, key) {
          var isFileObj = typeof File !== 'undefined' && value instanceof File;
          var isBlobObj = typeof Blob !== 'undefined' && value instanceof Blob;
          if (isFileObj || isBlobObj) {
            fileCount += 1;
            totalBinaryBytes += (value.size || 0);
            if (isFileObj && !isGenericBlobName(value.name)) hasExplicitRealFile = true;
            entries.push({ isFile: true, key: key, value: value });
          } else {
            entries.push({ isFile: false, key: key, value: String(value) });
          }
        });
      }
      if (fileCount === 0) return Promise.resolve(null);
      // Pass through small FormData encryption-key/metadata blobs untouched
      if (!hasExplicitRealFile && totalBinaryBytes < BINARY_THRESHOLD_BYTES && !hasChunkedHeaders(headersMap)) {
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
          var fileRef = entry.value;
          entry.value = null;
          return resolveFileOrBlobToNativeToken(fileRef, entry.key, absUrl).then(function (resolved) {
            fileRef = null;
            if (resolved) {
              if (!primaryFileInfo) primaryFileInfo = resolved;
              orderedParts.push({
                kind: 'file',
                name: entry.key,
                token: resolved.token,
                fileName: resolved.fileName,
                wireFileName: resolved.wireFileName,
                mimeType: resolved.mimeType,
                sizeBytes: resolved.sizeBytes
              });
            }
          });
        });
      });

      return chain.then(function () {
        entries.length = 0;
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
      var blobRefB = body;
      body = null;
      return resolveFileOrBlobToNativeToken(blobRefB, '', absUrl).then(function (resolved) {
        blobRefB = null;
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
        body = null;
        return resolveFileOrBlobToNativeToken(wrappedBlob, '', absUrl).then(function (resolved) {
          wrappedBlob = null;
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
    var rootDomain = extractRootDomain(host);
    var rangeInfo = detectContentRangeOrTusTotal(headersMap);
    var primary = analyzed.primaryFile;
    var sliceMeta = primary.sliceMeta;
    var fileSession = primary.fileSession;

    var hasExplicitChunkCue =
      hasChunkedHeaders(headersMap) ||
      !!sliceMeta ||
      primary.isSliceOfParentFd ||
      primary.isGenericBlob ||
      (fileSession && fileSession.totalSizeBytes > primary.sizeBytes);

    var isBurst = recordDomainBurst(rootDomain, primary.sizeBytes, hasExplicitChunkCue);

    var realFileName = primary.fileName;
    var expectedTotalBytes = (rangeInfo && rangeInfo.total > 0)
      ? rangeInfo.total
      : Math.max(
          fileSession ? (fileSession.totalSizeBytes || 0) : 0,
          primary.parentTotalBytes || 0,
          primary.sizeBytes || 0
        );

    var isChunk = hasExplicitChunkCue || isBurst || (expectedTotalBytes > primary.sizeBytes);
    var uploadSessionId = '';

    if (fileSession) {
      uploadSessionId = fileSession.sessionId;
      realFileName = fileSession.realFileName;
      fileSession.chunkCount += 1;
      fileSession.bytesDispatched += (primary.sizeBytes || 0);
      fileSession.lastUsedAt = Date.now();
    } else if (sliceMeta && sliceMeta.parentName && !isGenericBlobName(sliceMeta.parentName)) {
      uploadSessionId = 'slice_' + rootDomain + '::' + sliceMeta.parentName + '::' + (sliceMeta.parentSize || expectedTotalBytes);
      realFileName = sliceMeta.parentName;
    } else if (isChunk || primary.isGenericBlob) {
      var fallbackSess = getOrCreateDomainFallbackSession(host, rootDomain);
      uploadSessionId = fallbackSess.sessionId;
      if (isGenericBlobName(realFileName)) {
        realFileName = fallbackSess.realFileName;
      }
      fallbackSess.totalSizeBytes += (primary.sizeBytes || 0);
      expectedTotalBytes = Math.max(expectedTotalBytes, fallbackSess.totalSizeBytes);
    } else {
      uploadSessionId = nextSessionId('single');
    }

    // Never allow raw "blob" as display filename
    if (isGenericBlobName(realFileName)) {
      realFileName = host + '_upload_' + Math.floor(Date.now() / 1000) + '.bin';
    }

    return {
      requestId: requestId,
      webviewId: getWebViewId(),
      uploadSessionId: uploadSessionId,
      parentSessionId: uploadSessionId,
      aggregationKey: isChunk ? uploadSessionId : '',
      rootDomain: rootDomain,
      targetUrl: absUrl,
      method: (method || 'POST').toUpperCase(),
      bodyKind: analyzed.bodyKind,
      headers: headersMap,
      orderedParts: analyzed.orderedParts,
      fileToken: primary.token,
      fileName: realFileName,
      realFileName: realFileName,
      wireFileName: primary.wireFileName || realFileName,
      mimeType: primary.mimeType,
      chunkSizeBytes: primary.sizeBytes,
      parentTotalBytes: expectedTotalBytes,
      expectedTotalBytes: expectedTotalBytes,
      sliceStart: primary.isSliceOfParentFd ? primary.sliceStart : 0,
      sliceLength: primary.sliceLength || primary.sizeBytes,
      isChunk: isChunk,
      isChunkedSession: isChunk,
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
    try {
      if (!msg || !msg.requestId) return;
      var entry = pendingRequests[msg.requestId];
      if (!entry) return;

      if (msg.event === 'progress') {
        try {
          if (entry.type === 'xhr' && entry.xhr) {
            var loaded = typeof msg.chunkLoaded === 'number' ? msg.chunkLoaded : (msg.loaded || 0);
            var total = typeof msg.chunkTotal === 'number' && msg.chunkTotal > 0 ? msg.chunkTotal : (msg.total || entry.totalBytes || 0);
            dispatchSyntheticProgress(entry.xhr, loaded, total);
          }
        } catch (e) {}
        return;
      }

      delete pendingRequests[msg.requestId];
      markChunkFinished(entry.sessionId, entry.isChunk, msg.event === 'error' || msg.sessionCompleted === true);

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
            try { entry.reject(err); } catch (e2) {}
          }
        } else if (entry.type === 'xhr' && entry.xhr) {
          applySyntheticXhrResponse(entry.xhr, msg);
        }
        return;
      }

      if (msg.event === 'error') {
        if (entry.type === 'fetch') {
          try { entry.reject(new TypeError(msg.error || 'Background upload failed')); } catch (e) {}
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
    } catch (e) {}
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
        registerSelectedFileList(fileInputs[i].files);
        hasFiles = true;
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
      markChunkStarted(payload.uploadSessionId, payload.isChunk);
      var started = bridge.startUniversalUpload(JSON.stringify(payload));
      if (!started) {
        markChunkFinished(payload.uploadSessionId, payload.isChunk, true);
        if (origFormSubmit) Reflect.apply(origFormSubmit, form, []);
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
        st = { method: 'POST', url: window.location.href, headers: {}, requestId: null, sessionId: null, isChunk: false };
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
        st.sessionId = null;
        st.isChunk = false;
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
        if (st.sessionId) markChunkFinished(st.sessionId, st.isChunk, true);
        st.requestId = null;
        st.sessionId = null;
        st.isChunk = false;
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
        var payload = buildDispatchPayload(reqId, absUrl, method, headersMap, analyzed);
        if (st) {
          st.requestId = reqId;
          st.sessionId = payload.uploadSessionId;
          st.isChunk = !!payload.isChunk;
        }
        pendingRequests[reqId] = {
          type: 'xhr',
          xhr: xhr,
          sessionId: payload.uploadSessionId,
          isChunk: !!payload.isChunk,
          totalBytes: analyzed.primaryFile.sizeBytes
        };

        markChunkStarted(payload.uploadSessionId, payload.isChunk);
        var started = bridge.startUniversalUpload(JSON.stringify(payload));
        if (!started) {
          delete pendingRequests[reqId];
          markChunkFinished(payload.uploadSessionId, payload.isChunk, true);
          if (st) {
            st.requestId = null;
            st.sessionId = null;
            st.isChunk = false;
          }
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
        var payload = buildDispatchPayload(reqId, absUrl, method, headersMap, analyzed);
        pendingRequests[reqId] = {
          type: 'fetch',
          resolve: resolve,
          reject: reject,
          sessionId: payload.uploadSessionId,
          isChunk: !!payload.isChunk,
          totalBytes: analyzed.primaryFile.sizeBytes
        };

        if (init && init.signal) {
          init.signal.addEventListener('abort', function () {
            try { bridge.cancelInterceptedUpload(reqId); } catch (e) {}
            delete pendingRequests[reqId];
            markChunkFinished(payload.uploadSessionId, payload.isChunk, true);
            reject(new DOMException('The user aborted a request.', 'AbortError'));
          }, { once: true });
        }

        markChunkStarted(payload.uploadSessionId, payload.isChunk);
        var started = bridge.startUniversalUpload(JSON.stringify(payload));
        if (!started) {
          delete pendingRequests[reqId];
          markChunkFinished(payload.uploadSessionId, payload.isChunk, true);
          Reflect.apply(origFetch, window, [input, init]).then(resolve, reject);
        }
      });
    });
  }
})();
