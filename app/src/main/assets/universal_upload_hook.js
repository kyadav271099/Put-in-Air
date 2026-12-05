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
  var WORKER_COMPLETION_GRACE_MS = 2000; // 2s grace after worker reaches >=99% with 0 in-flight
  var MAX_TRACKED_BLOB_URLS = 128;

  var pendingRequests = Object.create(null);
  var requestSeq = 0;
  var sessionSeq = 0;
  var sliceMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var xhrStateMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var workerLastSessionMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var workerListenerWrappers = typeof WeakMap === 'function' ? new WeakMap() : null;
  var blobUrlSourceMap = typeof Map === 'function' ? new Map() : null;
  var wrappedBlobUrls = typeof Map === 'function' ? new Map() : null;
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

  function isStrictNonFileContentType(contentType) {
    var ct = String(contentType || '').toLowerCase();
    if (!ct) return false;
    return ct.indexOf('application/json') >= 0 ||
      ct.indexOf('+json') >= 0 ||
      ct.indexOf('application/x-www-form-urlencoded') >= 0 ||
      ct.indexOf('application/graphql') >= 0;
  }

  function isNonFileContentType(contentType) {
    var ct = String(contentType || '').toLowerCase();
    if (!ct) return false;
    return isStrictNonFileContentType(ct) ||
      ct.indexOf('text/plain') >= 0 ||
      ct.indexOf('text/html') >= 0;
  }

  function getHeaderCaseInsensitive(headersMap, targetLower) {
    if (!headersMap) return '';
    var keys = Object.keys(headersMap);
    for (var i = 0; i < keys.length; i++) {
      if (keys[i].toLowerCase() === targetLower) {
        return String(headersMap[keys[i]] || '');
      }
    }
    return '';
  }

  // Always pass small auth, key-exchange, SRP, presign/init/commit, and RPC metadata calls straight through
  function isSmallAuthOrApiEndpoint(absUrl, headersMap) {
    try {
      var ct = getHeaderCaseInsensitive(headersMap, 'content-type');
      if (isStrictNonFileContentType(ct)) {
        return true;
      }
      var u = new URL(absUrl);
      var p = (u.pathname || '').toLowerCase();
      if (p === '/cs' || p === '/sc' || p === '/wsc' || p.indexOf('/cs/') === 0) {
        return true;
      }
      if (p.indexOf('/auth') >= 0 ||
          p.indexOf('/oauth') >= 0 ||
          p.indexOf('/srp') >= 0 ||
          p.indexOf('/keys') >= 0 ||
          p.indexOf('/login') >= 0 ||
          p.indexOf('/token') >= 0 ||
          p.indexOf('/session') >= 0 ||
          p.indexOf('/events') >= 0 ||
          p.indexOf('/presign') >= 0 ||
          p.indexOf('/pre-sign') >= 0 ||
          p.indexOf('/upload/init') >= 0 ||
          p.indexOf('/upload/start') >= 0 ||
          p.indexOf('/upload/create') >= 0 ||
          p.indexOf('/upload/complete') >= 0 ||
          p.indexOf('/upload/commit') >= 0 ||
          p.indexOf('/upload/finish') >= 0 ||
          p.indexOf('/upload/finalize') >= 0 ||
          p.indexOf('/upload/meta') >= 0 ||
          p.indexOf('/multipart/init') >= 0 ||
          p.indexOf('/multipart/complete') >= 0 ||
          p.indexOf('/metadata') >= 0 ||
          p.indexOf('/manifest') >= 0 ||
          p.indexOf('/graphql') >= 0 ||
          p.indexOf('/metrics') >= 0 ||
          p.indexOf('/analytics') >= 0 ||
          p.indexOf('/telemetry') >= 0) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  function isCloudStorageUploadUrl(absUrl) {
    try {
      var u = new URL(absUrl);
      var host = (u.hostname || '').toLowerCase();
      var path = (u.pathname || '').toLowerCase();
      var search = (u.search || '').toLowerCase();
      if (host.indexOf('userstorage.mega.co.nz') >= 0 ||
          host.indexOf('.mega.co.nz') >= 0 ||
          host.indexOf('r2.cloudflarestorage.com') >= 0 ||
          host.indexOf('amazonaws.com') >= 0 ||
          host.indexOf('storage.googleapis.com') >= 0 ||
          host.indexOf('backblazeb2.com') >= 0 ||
          host.indexOf('blob.core.windows.net') >= 0 ||
          host.indexOf('digitaloceanspaces.com') >= 0 ||
          host.indexOf('wasabisys.com') >= 0 ||
          host.indexOf('spacebyte.in') >= 0) {
        return path !== '/cs' && path !== '/sc' && path !== '/wsc';
      }
      if (search.indexOf('x-amz-signature=') >= 0 ||
          search.indexOf('x-goog-signature=') >= 0 ||
          search.indexOf('uploadid=') >= 0) {
        return true;
      }
      if (path.indexOf('/ul/') >= 0 || path.indexOf('/storage/blocks') >= 0) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  function isCloudDriveWorkerHost(host) {
    var h = String(host || '').toLowerCase();
    return h === 'mega.nz' ||
      h.endsWith('.mega.nz') ||
      h === 'mega.io' ||
      h.endsWith('.mega.io') ||
      h === 'mega.co.nz' ||
      h.endsWith('.mega.co.nz') ||
      h.indexOf('proton.me') >= 0 ||
      h.indexOf('spacebyte.in') >= 0;
  }

  function getFreshOsPickedFile() {
    try {
      var pf = window.__putairPickedFile;
      if (!pf || typeof pf !== 'object') return null;
      var ts = Number(pf.ts || 0);
      if (ts > 0 && (Date.now() - ts) > FILE_SESSION_TTL_MS) return null;
      var name = String(pf.name || '').trim();
      var size = Number(pf.size || 0);
      if (!name && size <= 0) return null;
      return {
        name: name,
        size: size,
        type: String(pf.type || 'application/octet-stream'),
        ts: ts || Date.now()
      };
    } catch (e) {
      return null;
    }
  }

  function syncOsPickedFilesToSessions() {
    try {
      var list = Array.isArray(window.__putairPickedFiles) ? window.__putairPickedFiles : null;
      var single = getFreshOsPickedFile();
      if (list && list.length > 0) {
        var fresh = [];
        var now = Date.now();
        for (var i = 0; i < list.length; i++) {
          var item = list[i];
          if (!item || typeof item !== 'object') continue;
          if (item.ts && (now - Number(item.ts)) > FILE_SESSION_TTL_MS) continue;
          if (item.name || item.size > 0) fresh.push(item);
        }
        if (fresh.length > 0) registerSelectedFileList(fresh);
      } else if (single) {
        registerSelectedFileList([single]);
      }
    } catch (e) {}
  }

  function hasFreshPickedFile() {
    syncOsPickedFilesToSessions();
    if (getFreshOsPickedFile()) return true;
    var now = Date.now();
    for (var i = 0; i < fileSessions.length; i++) {
      var s = fileSessions[i];
      if (s && !s.workerDoneReported && (now - s.lastUsedAt) <= CHUNK_BURST_WINDOW_MS) {
        return true;
      }
    }
    return false;
  }

  function matchesSelectedFileSize(byteLen) {
    if (!byteLen || byteLen <= 0) return false;
    syncOsPickedFilesToSessions();
    var pf = getFreshOsPickedFile();
    if (pf && pf.size > 0) {
      if (pf.size === byteLen) return true;
      var pfDiff = Math.abs(pf.size - byteLen);
      var pfTol = Math.max(512, Math.floor(pf.size * 0.05));
      if (pfDiff <= pfTol && byteLen >= 256) return true;
    }
    if (!fileSessions.length) return false;
    var now = Date.now();
    for (var i = 0; i < fileSessions.length; i++) {
      var s = fileSessions[i];
      if (!s || (now - s.lastUsedAt) > FILE_SESSION_TTL_MS) continue;
      if (s.totalSizeBytes > 0) {
        if (s.totalSizeBytes === byteLen) return true;
        // Allow small encryption/framing overhead when matching a full selected file
        var diff = Math.abs(s.totalSizeBytes - byteLen);
        var tol = Math.max(512, Math.floor(s.totalSizeBytes * 0.05));
        if (diff <= tol && byteLen >= 256) return true;
      }
    }
    return false;
  }

  // ---------------------------------------------------------------------------
  // 0A. File Selection & Drag-and-Drop Session Tracker + Heartbeat Reporter
  // ---------------------------------------------------------------------------
  function pruneExpiredFileSessions() {
    var now = Date.now();
    fileSessions = fileSessions.filter(function (s) {
      var active = (activeInFlightBySession[s.sessionId] || 0) > 0 || (s.workerActiveCount || 0) > 0;
      return active || (now - s.lastUsedAt) <= FILE_SESSION_TTL_MS;
    });
    if (fileSessions.length > 24) {
      fileSessions.length = 24;
    }
  }

  function registerSelectedFileList(fileList) {
    if (!fileList || !fileList.length) return null;
    var now = Date.now();
    var pageHost = extractHost(window.location.href);
    var rootDomain = extractRootDomain(pageHost);
    var lastRegistered = null;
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
        lastRegistered = existing;
        continue;
      }

      var created = {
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
        bytesDispatched: 0,
        workerCommittedBytes: 0,
        workerInFlight: Object.create(null),
        workerActiveCount: 0,
        workerTargetUrl: '',
        workerDoneReported: false,
        workerGraceTimerId: null
      };
      fileSessions.unshift(created);
      lastRegistered = created;
    }
    pruneExpiredFileSessions();
    return lastRegistered;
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

  // Hook detached <input type="file"> click() (used by SpaceByte, Mega.nz, React/Next.js uploaders)
  try {
    if (typeof HTMLInputElement !== 'undefined' && HTMLInputElement.prototype && typeof HTMLInputElement.prototype.click === 'function') {
      var origInputClick = HTMLInputElement.prototype.click;
      defineSafeMethod(HTMLInputElement.prototype, 'click', function click() {
        try {
          if (this && this.type === 'file' && !this.__putairChangeHooked) {
            this.__putairChangeHooked = true;
            this.addEventListener('change', function () {
              try {
                if (this.files && this.files.length > 0) {
                  registerSelectedFileList(this.files);
                }
              } catch (e) {}
            }, true);
          }
        } catch (e) {}
        return Reflect.apply(origInputClick, this, arguments);
      });
    }
  } catch (e) {}

  // Callback invoked directly by Android WebViewHolder.onFileChooserResult after ContentResolver query
  defineSafeMethod(window, '__putairOnOsFilePicked', function __putairOnOsFilePicked(filesArray) {
    try {
      if (Array.isArray(filesArray) && filesArray.length > 0) {
        registerSelectedFileList(filesArray);
      } else {
        syncOsPickedFilesToSessions();
      }
    } catch (e) {}
  });

  // Ingest any OS-picked file metadata injected prior to script execution
  syncOsPickedFilesToSessions();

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
      if ((s.workerActiveCount || 0) > 0) return true;
      var progressed = Math.max(s.bytesDispatched || 0, s.workerCommittedBytes || 0);
      if (s.totalSizeBytes > 0 &&
          progressed > 0 &&
          progressed < s.totalSizeBytes &&
          !s.workerDoneReported &&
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
            if (epoch !== webLockEpoch || (activeUploadsTotal <= 0 && computeTotalActiveCount() <= 0 && !hasPendingChunkedFileSession())) {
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
    syncOsPickedFilesToSessions();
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

    // 3. Same pageHost or same rootDomain (e.g. drive.proton.me -> zrh-storage.proton.me, mega.nz -> userstorage.mega.co.nz)
    var bestDomainMatch = null;
    for (var k = 0; k < fileSessions.length; k++) {
      var s3 = fileSessions[k];
      if (s3.workerDoneReported) continue;
      var hostMatches = (s3.pageHost === targetHost || s3.rootDomain === targetRoot || s3.rootDomain === pageRoot);
      if (hostMatches) {
        var progressed = Math.max(s3.bytesDispatched || 0, s3.workerCommittedBytes || 0);
        var overheadAllowance = Math.max(256 * 1024, Math.ceil(s3.totalSizeBytes * 1.15));
        if (s3.totalSizeBytes <= 0 || progressed < overheadAllowance) {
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

    // 4. Presigned external storage URL (S3/R2/GCS/CDN/userstorage.mega.co.nz) triggered after picking a file on current page
    for (var m = 0; m < fileSessions.length; m++) {
      var candidate = fileSessions[m];
      if (!candidate || candidate.workerDoneReported) continue;
      if (candidate.pageHost === pageHost && (now - candidate.lastUsedAt) <= CHUNK_BURST_WINDOW_MS) {
        candidate.lastUsedAt = now;
        return candidate;
      }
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
    if (existing && !existing.workerDoneReported && (now - existing.lastUsedAt) <= CHUNK_BURST_WINDOW_MS) {
      existing.lastUsedAt = now;
      return existing;
    }
    var created = {
      sessionId: nextSessionId('blobburst'),
      realFileName: targetHost + '_upload_' + Math.floor(now / 1000) + '.bin',
      totalSizeBytes: 0,
      lastUsedAt: now,
      workerCommittedBytes: 0,
      workerInFlight: Object.create(null),
      workerActiveCount: 0,
      workerTargetUrl: '',
      workerDoneReported: false,
      workerGraceTimerId: null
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
  // 0C. WebWorker (`blob:` Worker) Upload Progress Observer + Parking Trigger
  //     Captures Mega.nz (`*.userstorage.mega.co.nz`) and other WebWorker chunked
  //     uploads without interfering with Worker encryption or message protocols.
  // ---------------------------------------------------------------------------
  function buildWorkerObserverShimSource(pageOrigin) {
    var originLiteral = JSON.stringify(String(pageOrigin || ''));
    return [
      '(function(){',
      'try{',
      'if(self.__putAirWorkerShimInstalled)return;',
      'self.__putAirWorkerShimInstalled=true;',
      'var PAGE_ORIGIN=' + originLiteral + ';',
      'var origPostMessage=self.postMessage.bind(self);',
      'var wReqSeq=0;',
      'function nextWReqId(){wReqSeq+=1;return "wreq_"+Date.now()+"_"+wReqSeq;}',
      'function emit(payload){try{payload.__putairWorkerUpload=true;payload.__putAirWorkerUploadEvent=true;origPostMessage(payload);}catch(e){}}',
      'function resolveWorkerUrl(raw){try{if(!raw)return "";if(/^https?:\\/\\//i.test(raw))return raw;if(PAGE_ORIGIN)return new URL(raw,PAGE_ORIGIN).href;return new URL(raw,self.location.href).href;}catch(e){return String(raw||"");}}',
      'function isStrictRpcCt(ct){var c=String(ct||"").toLowerCase();return c.indexOf("application/json")>=0||c.indexOf("+json")>=0||c.indexOf("application/x-www-form-urlencoded")>=0||c.indexOf("application/graphql")>=0;}',
      'function isRpcUrl(absUrl){try{var u=new URL(absUrl);var p=(u.pathname||"").toLowerCase();return p==="/cs"||p==="/sc"||p==="/wsc"||p.indexOf("/cs/")===0||p.indexOf("/auth")>=0||p.indexOf("/login")>=0||p.indexOf("/upload/init")>=0||p.indexOf("/presign")>=0;}catch(e){return false;}}',
      'function measureBinaryBody(body,ct){',
      '  if(!body||typeof body==="string")return 0;',
      '  if(typeof URLSearchParams!=="undefined"&&body instanceof URLSearchParams)return 0;',
      '  if(typeof Blob!=="undefined"&&body instanceof Blob){var bSz=body.size||0;if(bSz<65536&&isStrictRpcCt(body.type||ct))return 0;return bSz;}',
      '  if(typeof ArrayBuffer!=="undefined"){',
      '    if(body instanceof ArrayBuffer){var abSz=body.byteLength||0;return (abSz<65536&&isStrictRpcCt(ct))?0:abSz;}',
      '    if(typeof ArrayBuffer.isView==="function"&&ArrayBuffer.isView(body)){var vwSz=body.byteLength||0;return (vwSz<65536&&isStrictRpcCt(ct))?0:vwSz;}',
      '  }',
      '  if(typeof FormData!=="undefined"&&body instanceof FormData&&typeof body.forEach==="function"){',
      '    var sum=0;',
      '    body.forEach(function(v){if(typeof Blob!=="undefined"&&v instanceof Blob&&!isStrictRpcCt(v.type)){sum+=(v.size||0);}});',
      '    return sum;',
      '  }',
      '  return 0;',
      '}',
      'if(typeof XMLHttpRequest!=="undefined"&&XMLHttpRequest.prototype){',
      '  var origOpen=XMLHttpRequest.prototype.open;',
      '  var origSetHdr=XMLHttpRequest.prototype.setRequestHeader;',
      '  var origSend=XMLHttpRequest.prototype.send;',
      '  var xhrMeta=typeof WeakMap==="function"?new WeakMap():null;',
      '  XMLHttpRequest.prototype.open=function(method,url){',
      '    try{if(xhrMeta)xhrMeta.set(this,{method:String(method||"GET").toUpperCase(),url:resolveWorkerUrl(url),ct:""});}catch(e){}',
      '    return origOpen.apply(this,arguments);',
      '  };',
      '  XMLHttpRequest.prototype.setRequestHeader=function(k,v){',
      '    try{var m=xhrMeta&&xhrMeta.get(this);if(m&&String(k||"").toLowerCase()==="content-type")m.ct=String(v||"");}catch(e){}',
      '    return origSetHdr.apply(this,arguments);',
      '  };',
      '  XMLHttpRequest.prototype.send=function(body){',
      '    try{',
      '      var m=xhrMeta&&xhrMeta.get(this);',
      '      if(m&&(m.method==="POST"||m.method==="PUT"||m.method==="PATCH")&&/^https?:\\/\\//i.test(m.url)&&!isRpcUrl(m.url)){',
      '        var bSize=measureBinaryBody(body,m.ct);',
      '        if(bSize>=256){',
      '          var rid=nextWReqId();',
      '          var lastEmitTs=0;',
      '          var finished=false;',
      '          emit({kind:"start",reqId:rid,url:m.url,targetUrl:m.url,loaded:0,total:bSize,bodyBytes:bSize,done:false,failed:false});',
      '          if(this.upload&&typeof this.upload.addEventListener==="function"){',
      '            this.upload.addEventListener("progress",function(ev){',
      '              if(finished)return;',
      '              var now=Date.now();',
      '              var loaded=(ev&&typeof ev.loaded==="number")?ev.loaded:0;',
      '              var total=(ev&&typeof ev.total==="number"&&ev.total>0)?ev.total:bSize;',
      '              if(now-lastEmitTs>=100||loaded>=total){',
      '                lastEmitTs=now;',
      '                emit({kind:"progress",reqId:rid,url:m.url,targetUrl:m.url,loaded:loaded,total:total,bodyBytes:bSize,done:false,failed:false});',
      '              }',
      '            });',
      '          }',
      '          var selfXhr=this;',
      '          this.addEventListener("load",function(){',
      '            if(finished)return;finished=true;',
      '            var ok=selfXhr.status>=200&&selfXhr.status<300;',
      '            emit({kind:ok?"chunk_done":"error",reqId:rid,url:m.url,targetUrl:m.url,loaded:ok?bSize:0,total:bSize,bodyBytes:bSize,done:ok,failed:!ok,status:selfXhr.status||0});',
      '          });',
      '          this.addEventListener("error",function(){',
      '            if(finished)return;finished=true;',
      '            emit({kind:"error",reqId:rid,url:m.url,targetUrl:m.url,loaded:0,total:bSize,bodyBytes:bSize,done:false,failed:true});',
      '          });',
      '          this.addEventListener("abort",function(){',
      '            if(finished)return;finished=true;',
      '            emit({kind:"error",reqId:rid,url:m.url,targetUrl:m.url,loaded:0,total:bSize,bodyBytes:bSize,done:false,failed:true});',
      '          });',
      '        }',
      '      }',
      '    }catch(e){}',
      '    return origSend.apply(this,arguments);',
      '  };',
      '}',
      'if(typeof self.fetch==="function"){',
      '  var origWFetch=self.fetch;',
      '  self.fetch=function(input,init){',
      '    var p=origWFetch.apply(this,arguments);',
      '    try{',
      '      var rawUrl=typeof input==="string"?input:(input&&input.url?input.url:"");',
      '      var absUrl=resolveWorkerUrl(rawUrl);',
      '      var method=String((init&&init.method)||(input&&input.method)||"GET").toUpperCase();',
      '      var body=init&&init.body!==undefined?init.body:null;',
      '      var ct="";',
      '      var cl=0;',
      '      if(init&&init.headers){',
      '        if(typeof Headers!=="undefined"&&init.headers instanceof Headers){ct=init.headers.get("content-type")||"";cl=parseInt(init.headers.get("content-length")||"0",10)||0;}',
      '        else if(typeof init.headers==="object"){ct=init.headers["Content-Type"]||init.headers["content-type"]||"";cl=parseInt(init.headers["Content-Length"]||init.headers["content-length"]||"0",10)||0;}',
      '      }',
      '      if((method==="POST"||method==="PUT"||method==="PATCH")&&/^https?:\\/\\//i.test(absUrl)&&!isRpcUrl(absUrl)&&body){',
      '        var bSize=measureBinaryBody(body,ct);',
      '        if(bSize===0&&typeof ReadableStream!=="undefined"&&body instanceof ReadableStream&&!isStrictRpcCt(ct)){bSize=cl>0?cl:65536;}',
      '        if(bSize>=256){',
      '          var rid=nextWReqId();',
      '          emit({kind:"start",reqId:rid,url:absUrl,targetUrl:absUrl,loaded:0,total:bSize,bodyBytes:bSize,done:false,failed:false});',
      '          p.then(function(resp){',
      '            var ok=resp&&resp.status>=200&&resp.status<300;',
      '            emit({kind:ok?"chunk_done":"error",reqId:rid,url:absUrl,targetUrl:absUrl,loaded:ok?bSize:0,total:bSize,bodyBytes:bSize,done:ok,failed:!ok,status:resp?resp.status:0});',
      '          },function(){',
      '            emit({kind:"error",reqId:rid,url:absUrl,targetUrl:absUrl,loaded:0,total:bSize,bodyBytes:bSize,done:false,failed:true});',
      '          });',
      '        }',
      '      }',
      '    }catch(e){}',
      '    return p;',
      '  };',
      '}',
      '}catch(err){}',
      '})();'
    ].join('\n');
  }

  function isPutAirWorkerMessage(data) {
    return !!(data && (data.__putairWorkerUpload === true || data.__putAirWorkerUploadEvent === true));
  }

  function inspectPostedMessageForFiles(msg, workerRef) {
    if (!msg || typeof msg !== 'object') return;
    try {
      var foundFiles = [];
      if (typeof File !== 'undefined' && msg instanceof File) {
        foundFiles.push(msg);
      } else if (Array.isArray(msg)) {
        for (var i = 0; i < Math.min(msg.length, 16); i++) {
          if (typeof File !== 'undefined' && msg[i] instanceof File) {
            foundFiles.push(msg[i]);
          }
        }
      } else {
        var keys = Object.keys(msg);
        for (var j = 0; j < Math.min(keys.length, 24); j++) {
          var v = msg[keys[j]];
          if (typeof File !== 'undefined' && v instanceof File) {
            foundFiles.push(v);
          } else if (Array.isArray(v)) {
            for (var k = 0; k < Math.min(v.length, 8); k++) {
              if (typeof File !== 'undefined' && v[k] instanceof File) {
                foundFiles.push(v[k]);
              }
            }
          }
        }
      }
      if (foundFiles.length > 0) {
        var registered = registerSelectedFileList(foundFiles);
        if (registered && workerLastSessionMap && workerRef) {
          workerLastSessionMap.set(workerRef, registered);
        }
        // Immediately prime heartbeat on cloud drives like mega.nz as soon as a File enters the Worker
        var host = extractHost(window.location.href);
        if (registered && isCloudDriveWorkerHost(host)) {
          activeInFlightBySession[registered.sessionId] = Math.max(1, activeInFlightBySession[registered.sessionId] || 0);
          ensureHeartbeatLoop(registered.sessionId);
        }
      }
    } catch (e) {}
  }

  function sumWorkerInFlight(session) {
    if (!session || !session.workerInFlight) return 0;
    var sum = 0;
    var keys = Object.keys(session.workerInFlight);
    for (var i = 0; i < keys.length; i++) {
      sum += Math.max(0, session.workerInFlight[keys[i]] || 0);
    }
    return sum;
  }

  function emitWorkerProgressToNative(session, targetUrl, isDone) {
    var bridge = getBridge();
    if (!bridge || !session) return;
    var pf = getFreshOsPickedFile();
    if (pf) {
      if (isGenericBlobName(session.realFileName) && pf.name && !isGenericBlobName(pf.name)) {
        session.realFileName = pf.name;
      }
      if (pf.size > 0 && (session.totalSizeBytes || 0) < pf.size) {
        session.totalSizeBytes = pf.size;
      }
    }
    var inFlightSum = sumWorkerInFlight(session);
    var rawUploaded = (session.workerCommittedBytes || 0) + inFlightSum;
    var totalBytes = Math.max(session.totalSizeBytes || 0, rawUploaded);
    var uploadedBytes = isDone && totalBytes > 0
      ? totalBytes
      : (totalBytes > 0 ? Math.min(totalBytes, rawUploaded) : rawUploaded);
    var wvid = getWebViewId();
    var resolvedTarget = targetUrl || session.workerTargetUrl || window.location.href;

    try {
      if (typeof bridge.onWebWorkerUploadProgress === 'function') {
        bridge.onWebWorkerUploadProgress(
          wvid,
          String(session.sessionId || ''),
          String(session.realFileName || 'upload.bin'),
          Math.max(0, Math.floor(uploadedBytes)),
          Math.max(0, Math.floor(totalBytes)),
          String(resolvedTarget),
          !!isDone
        );
      }
    } catch (e) {}
  }

  function scheduleWorkerGraceCompletion(session, targetUrl) {
    if (!session || session.workerDoneReported) return;
    if (session.workerGraceTimerId !== null) {
      window.clearTimeout(session.workerGraceTimerId);
      session.workerGraceTimerId = null;
    }
    session.workerGraceTimerId = window.setTimeout(function () {
      session.workerGraceTimerId = null;
      if (session.workerDoneReported || (session.workerActiveCount || 0) > 0) return;
      var total = session.totalSizeBytes || 0;
      var committed = session.workerCommittedBytes || 0;
      var tol = total > 0 ? Math.max(1024, Math.floor(total * 0.01)) : 0;
      if (total > 0 && committed + tol >= total) {
        session.workerDoneReported = true;
        delete activeInFlightBySession[session.sessionId];
        emitWorkerProgressToNative(session, targetUrl, true);
        emitHeartbeat(session.sessionId);
        if (computeTotalActiveCount() <= 0 && heartbeatTimerId !== null) {
          window.clearInterval(heartbeatTimerId);
          heartbeatTimerId = null;
        }
        scheduleWebLockReleaseIfIdle(true);
      }
    }, WORKER_COMPLETION_GRACE_MS);
  }

  function handleWorkerUploadEvent(workerRef, data) {
    if (!isPutAirWorkerMessage(data)) return;
    var targetUrl = String(data.url || data.targetUrl || '');
    var bodyBytes = Number(data.bodyBytes || data.total || 0);
    var loaded = Number(data.loaded || 0);
    var kind = String(data.kind || (data.failed ? 'error' : (data.done ? 'chunk_done' : 'progress')));
    var reqId = String(data.reqId || ('wreq_' + targetUrl));
    if (!reqId || !isHttpUrl(targetUrl)) return;

    // Enforce binary upload filter while always allowing picked-file sizes and cloud storage chunks
    var isSubstantial = bodyBytes >= BINARY_THRESHOLD_BYTES ||
      matchesSelectedFileSize(bodyBytes) ||
      (isCloudStorageUploadUrl(targetUrl) && bodyBytes >= 256) ||
      (hasFreshPickedFile() && bodyBytes >= 512);
    if (!isSubstantial) return;

    syncOsPickedFilesToSessions();
    var session = (workerLastSessionMap && workerRef) ? workerLastSessionMap.get(workerRef) : null;
    if (session && session.workerDoneReported) {
      session = null;
    }
    if (!session) {
      session = findMatchingFileSession(targetUrl, '', bodyBytes, null);
    }
    if (!session) {
      var host = extractHost(targetUrl);
      session = getOrCreateDomainFallbackSession(host, extractRootDomain(host));
      var pf = getFreshOsPickedFile();
      if (pf && pf.name && !isGenericBlobName(pf.name)) {
        session.realFileName = pf.name;
      }
      if (pf && pf.size > 0) {
        session.totalSizeBytes = Math.max(session.totalSizeBytes || 0, pf.size);
      } else if (bodyBytes > 0) {
        session.totalSizeBytes = Math.max(session.totalSizeBytes || 0, (session.workerCommittedBytes || 0) + bodyBytes);
      }
    }
    if (!session) return;
    if (workerLastSessionMap && workerRef) {
      workerLastSessionMap.set(workerRef, session);
    }

    session.lastUsedAt = Date.now();
    session.workerTargetUrl = targetUrl;
    if (session.workerGraceTimerId !== null) {
      window.clearTimeout(session.workerGraceTimerId);
      session.workerGraceTimerId = null;
    }

    if (kind === 'start') {
      session.workerDoneReported = false;
      session.workerInFlight[reqId] = Math.max(0, loaded);
      session.workerActiveCount = Object.keys(session.workerInFlight).length;
      activeInFlightBySession[session.sessionId] = Math.max(1, session.workerActiveCount);
      ensureHeartbeatLoop(session.sessionId);
      emitWorkerProgressToNative(session, targetUrl, false);
      return;
    }

    if (kind === 'progress') {
      session.workerInFlight[reqId] = Math.max(session.workerInFlight[reqId] || 0, Math.min(bodyBytes || loaded, loaded));
      session.workerActiveCount = Object.keys(session.workerInFlight).length;
      activeInFlightBySession[session.sessionId] = Math.max(1, session.workerActiveCount);
      ensureHeartbeatLoop(session.sessionId);
      emitWorkerProgressToNative(session, targetUrl, false);
      return;
    }

    if (kind === 'chunk_done') {
      delete session.workerInFlight[reqId];
      session.workerCommittedBytes = (session.workerCommittedBytes || 0) + Math.max(0, bodyBytes);
      session.workerActiveCount = Object.keys(session.workerInFlight).length;

      var total = session.totalSizeBytes || 0;
      var isSingleShotWorker = total > 0 && bodyBytes >= Math.floor(total * 0.95) && session.workerActiveCount === 0;
      var tol = total > 0 ? Math.max(1024, Math.floor(total * 0.01)) : 0;
      var reachedTotal = total > 0 && (session.workerCommittedBytes + tol >= total) && session.workerActiveCount === 0;

      if (isSingleShotWorker) {
        session.workerDoneReported = true;
        delete activeInFlightBySession[session.sessionId];
        emitWorkerProgressToNative(session, targetUrl, true);
        emitHeartbeat(session.sessionId);
        if (computeTotalActiveCount() <= 0 && heartbeatTimerId !== null) {
          window.clearInterval(heartbeatTimerId);
          heartbeatTimerId = null;
        }
        scheduleWebLockReleaseIfIdle(true);
      } else if (reachedTotal) {
        delete activeInFlightBySession[session.sessionId];
        emitWorkerProgressToNative(session, targetUrl, false);
        scheduleWorkerGraceCompletion(session, targetUrl);
      } else {
        activeInFlightBySession[session.sessionId] = Math.max(1, session.workerActiveCount);
        ensureHeartbeatLoop(session.sessionId);
        emitWorkerProgressToNative(session, targetUrl, false);
      }
      return;
    }

    if (kind === 'error') {
      delete session.workerInFlight[reqId];
      session.workerActiveCount = Object.keys(session.workerInFlight).length;
      if (session.workerActiveCount <= 0) {
        delete activeInFlightBySession[session.sessionId];
        emitHeartbeat(session.sessionId);
        if (computeTotalActiveCount() <= 0 && heartbeatTimerId !== null) {
          window.clearInterval(heartbeatTimerId);
          heartbeatTimerId = null;
        }
        scheduleWebLockReleaseIfIdle(false);
      }
    }
  }

  // Install URL.createObjectURL + window.Worker hooks to intercept blob: & classic WebWorkers (Mega.nz, etc.)
  try {
    var origCreateObjectURL = (typeof URL !== 'undefined' && typeof URL.createObjectURL === 'function')
      ? URL.createObjectURL
      : null;
    var origRevokeObjectURL = (typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function')
      ? URL.revokeObjectURL
      : null;

    if (origCreateObjectURL && blobUrlSourceMap) {
      defineSafeMethod(URL, 'createObjectURL', function createObjectURL(obj) {
        var createdUrl = Reflect.apply(origCreateObjectURL, this, arguments);
        try {
          if (typeof createdUrl === 'string' &&
              createdUrl.indexOf('blob:') === 0 &&
              typeof Blob !== 'undefined' &&
              obj instanceof Blob &&
              (obj.size || 0) <= 32 * 1024 * 1024) {
            var t = String(obj.type || '').toLowerCase();
            var isMediaBlob = t.indexOf('image/') === 0 ||
              t.indexOf('video/') === 0 ||
              t.indexOf('audio/') === 0 ||
              t.indexOf('font/') === 0;
            if (!isMediaBlob) {
              if (blobUrlSourceMap.size >= MAX_TRACKED_BLOB_URLS) {
                var oldestKey = blobUrlSourceMap.keys().next().value;
                if (oldestKey !== undefined) blobUrlSourceMap.delete(oldestKey);
              }
              blobUrlSourceMap.set(createdUrl, obj);
            }
          }
        } catch (e) {}
        return createdUrl;
      });
    }

    if (origRevokeObjectURL && blobUrlSourceMap) {
      defineSafeMethod(URL, 'revokeObjectURL', function revokeObjectURL(url) {
        try {
          blobUrlSourceMap.delete(url);
          if (wrappedBlobUrls && wrappedBlobUrls.has(url)) {
            var wrapped = wrappedBlobUrls.get(url);
            wrappedBlobUrls.delete(url);
            if (wrapped) Reflect.apply(origRevokeObjectURL, this, [wrapped]);
          }
        } catch (e) {}
        return Reflect.apply(origRevokeObjectURL, this, arguments);
      });
    }

    if (typeof window.Worker === 'function') {
      var OrigWorker = window.Worker;
      var origWorkerPostMessage = OrigWorker.prototype && OrigWorker.prototype.postMessage;
      var origWorkerAddEventListener = OrigWorker.prototype && OrigWorker.prototype.addEventListener;
      var origWorkerRemoveEventListener = OrigWorker.prototype && OrigWorker.prototype.removeEventListener;
      var onmessageDescriptor = OrigWorker.prototype
        ? Object.getOwnPropertyDescriptor(OrigWorker.prototype, 'onmessage')
        : null;

      if (origWorkerPostMessage) {
        defineSafeMethod(OrigWorker.prototype, 'postMessage', function postMessage(message) {
          try {
            inspectPostedMessageForFiles(message, this);
          } catch (e) {}
          return Reflect.apply(origWorkerPostMessage, this, arguments);
        });
      }

      var WrappedWorker = function Worker(scriptURL, options) {
        var resolvedScriptUrl = scriptURL;
        var urlStr = '';
        try {
          urlStr = typeof scriptURL === 'string' ? scriptURL : String(scriptURL || '');
        } catch (e) {}

        var usedWrappedBlob = false;
        var tempWrappedUrl = null;
        var isModuleWorker = !!(options && String(options.type || '').toLowerCase() === 'module');
        if (origCreateObjectURL && blobUrlSourceMap && urlStr.indexOf('blob:') === 0 && blobUrlSourceMap.has(urlStr)) {
          try {
            var origBlob = blobUrlSourceMap.get(urlStr);
            if (origBlob) {
              var shimCode = buildWorkerObserverShimSource(window.location.origin);
              var wrappedBlob = new Blob([shimCode, '\n;\n', origBlob], {
                type: origBlob.type || 'application/javascript'
              });
              tempWrappedUrl = Reflect.apply(origCreateObjectURL, URL, [wrappedBlob]);
              resolvedScriptUrl = tempWrappedUrl;
              usedWrappedBlob = true;
              if (wrappedBlobUrls) {
                wrappedBlobUrls.set(urlStr, tempWrappedUrl);
              }
            }
          } catch (e) {
            resolvedScriptUrl = scriptURL;
            usedWrappedBlob = false;
          }
        } else if (origCreateObjectURL && !isModuleWorker && urlStr && urlStr.indexOf('blob:') !== 0 && isCloudDriveWorkerHost(extractHost(window.location.href))) {
          try {
            var absWorkerUrl = resolveAbsoluteUrl(urlStr);
            if (isHttpUrl(absWorkerUrl)) {
              var shimCode2 = buildWorkerObserverShimSource(window.location.origin);
              var trampolineCode = shimCode2 + '\n;importScripts(' + JSON.stringify(absWorkerUrl) + ');\n';
              var trampBlob = new Blob([trampolineCode], { type: 'application/javascript' });
              tempWrappedUrl = Reflect.apply(origCreateObjectURL, URL, [trampBlob]);
              resolvedScriptUrl = tempWrappedUrl;
              usedWrappedBlob = true;
            }
          } catch (e) {
            resolvedScriptUrl = scriptURL;
            usedWrappedBlob = false;
          }
        }

        var worker;
        try {
          worker = options !== undefined
            ? new OrigWorker(resolvedScriptUrl, options)
            : new OrigWorker(resolvedScriptUrl);
        } catch (e) {
          if (usedWrappedBlob) {
            worker = options !== undefined
              ? new OrigWorker(scriptURL, options)
              : new OrigWorker(scriptURL);
          } else {
            throw e;
          }
        }

        // Intercept internal PutAir telemetry events before Mega/site listeners ever see them
        try {
          if (origWorkerAddEventListener) {
            origWorkerAddEventListener.call(worker, 'message', function (ev) {
              try {
                if (ev && isPutAirWorkerMessage(ev.data)) {
                  if (typeof ev.stopImmediatePropagation === 'function') {
                    ev.stopImmediatePropagation();
                  }
                  handleWorkerUploadEvent(worker, ev.data);
                }
              } catch (err) {}
            });

            var userOnMessageHandler = null;
            var wrappedOnMessageHandler = null;
            Object.defineProperty(worker, 'onmessage', {
              configurable: true,
              enumerable: true,
              get: function () {
                return userOnMessageHandler;
              },
              set: function (fn) {
                userOnMessageHandler = typeof fn === 'function' ? fn : null;
                wrappedOnMessageHandler = userOnMessageHandler
                  ? function (ev) {
                      if (ev && isPutAirWorkerMessage(ev.data)) return;
                      return userOnMessageHandler.call(this, ev);
                    }
                  : null;
                if (onmessageDescriptor && typeof onmessageDescriptor.set === 'function') {
                  onmessageDescriptor.set.call(worker, wrappedOnMessageHandler);
                }
              }
            });

            defineSafeMethod(worker, 'addEventListener', function addEventListener(type, listener, opts) {
              if (type === 'message' && listener && (typeof listener === 'function' || typeof listener.handleEvent === 'function')) {
                var wrappedListener = function (ev) {
                  if (ev && isPutAirWorkerMessage(ev.data)) return;
                  if (typeof listener === 'function') return listener.call(this, ev);
                  return listener.handleEvent(ev);
                };
                if (workerListenerWrappers) {
                  workerListenerWrappers.set(listener, wrappedListener);
                }
                return origWorkerAddEventListener.call(this, type, wrappedListener, opts);
              }
              return origWorkerAddEventListener.apply(this, arguments);
            });

            if (origWorkerRemoveEventListener) {
              defineSafeMethod(worker, 'removeEventListener', function removeEventListener(type, listener, opts) {
                if (type === 'message' && listener && workerListenerWrappers && workerListenerWrappers.has(listener)) {
                  var wrapped = workerListenerWrappers.get(listener);
                  return origWorkerRemoveEventListener.call(this, type, wrapped, opts);
                }
                return origWorkerRemoveEventListener.apply(this, arguments);
              });
            }
          }
        } catch (e) {}

        return worker;
      };

      WrappedWorker.prototype = OrigWorker.prototype;
      try { Object.setPrototypeOf(WrappedWorker, OrigWorker); } catch (e) {}
      defineSafeMethod(window, 'Worker', WrappedWorker);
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
  //    Strictly rejects JSON/text API, auth, presign, init, and commit calls.
  // ---------------------------------------------------------------------------
  function analyzeBody(body, headersMap, absUrl) {
    if (!body) return Promise.resolve(null);
    if (typeof body === 'string' || (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams)) {
      return Promise.resolve(null);
    }

    var reqCt = getHeaderCaseInsensitive(headersMap, 'content-type');
    var isApiEndpoint = isSmallAuthOrApiEndpoint(absUrl, headersMap);

    // Case A: FormData (only when containing a real File or substantial binary Blob)
    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      var entries = [];
      var eligibleFileCount = 0;
      var totalBinaryBytes = 0;
      var hasExplicitRealFile = false;
      var hasSizeMatch = false;
      if (typeof body.forEach === 'function') {
        body.forEach(function (value, key) {
          var isFileObj = typeof File !== 'undefined' && value instanceof File;
          var isBlobObj = typeof Blob !== 'undefined' && value instanceof Blob;
          if (isFileObj || isBlobObj) {
            var valSize = value.size || 0;
            var valType = value.type || '';
            var valSizeMatches = matchesSelectedFileSize(valSize);
            var isJsonOrTextBlob = !isFileObj && !valSizeMatches && isStrictNonFileContentType(valType) && valSize < BINARY_THRESHOLD_BYTES;
            if (!isJsonOrTextBlob) {
              eligibleFileCount += 1;
              totalBinaryBytes += valSize;
              if (isFileObj && !isGenericBlobName(value.name)) hasExplicitRealFile = true;
              if (valSizeMatches) hasSizeMatch = true;
              entries.push({ isFile: true, key: key, value: value });
            } else {
              entries.push({ isFile: false, key: key, value: '[metadata]' });
            }
          } else {
            entries.push({ isFile: false, key: key, value: String(value) });
          }
        });
      }
      if (eligibleFileCount === 0) return Promise.resolve(null);
      if (isApiEndpoint && totalBinaryBytes < BINARY_THRESHOLD_BYTES && !hasExplicitRealFile && !hasSizeMatch) {
        return Promise.resolve(null);
      }
      // Pass through small non-file FormData metadata/encryption-key blobs untouched
      if (!hasExplicitRealFile && !hasSizeMatch && totalBinaryBytes < BINARY_THRESHOLD_BYTES &&
          !(hasFreshPickedFile() && !isApiEndpoint && totalBinaryBytes >= 512)) {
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
      var bodySizeB = body.size || 0;
      var sliceMeta = sliceMetaMap ? sliceMetaMap.get(body) : null;
      var blobCt = body.type || reqCt;
      var matchesSelected = matchesSelectedFileSize(bodySizeB);
      var isCloudUrlB = isCloudStorageUploadUrl(absUrl);
      var hasPickedB = hasFreshPickedFile();

      // Skip small strict JSON/form-urlencoded RPC payloads unless matching a picked File
      if (!isFileObjB && !matchesSelected && bodySizeB < BINARY_THRESHOLD_BYTES &&
          (isStrictNonFileContentType(blobCt) || isStrictNonFileContentType(reqCt))) {
        return Promise.resolve(null);
      }
      if (!isFileObjB && !matchesSelected && !isCloudUrlB && !hasPickedB &&
          (isNonFileContentType(blobCt) || isNonFileContentType(reqCt))) {
        return Promise.resolve(null);
      }
      if (isApiEndpoint && bodySizeB < BINARY_THRESHOLD_BYTES && !isFileObjB && !matchesSelected) {
        return Promise.resolve(null);
      }
      if (!isFileObjB && !sliceMeta && bodySizeB < BINARY_THRESHOLD_BYTES && !matchesSelected &&
          !(isCloudUrlB && bodySizeB >= 512) && !(hasPickedB && !isApiEndpoint && bodySizeB >= 512)) {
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

    // Case C: ArrayBuffer or ArrayBufferView (Uint8Array, Int8Array, DataView, etc.)
    var isArrayBuffer = typeof ArrayBuffer !== 'undefined' && body instanceof ArrayBuffer;
    var isArrayView = typeof ArrayBuffer !== 'undefined' && typeof ArrayBuffer.isView === 'function' && ArrayBuffer.isView(body);
    if (isArrayBuffer || isArrayView) {
      var byteLen = body.byteLength || 0;
      var matchesSelectedC = matchesSelectedFileSize(byteLen);
      var isCloudUrlC = isCloudStorageUploadUrl(absUrl);
      var hasPickedC = hasFreshPickedFile();
      var isStrictRpcC = isStrictNonFileContentType(reqCt);
      var allowBinaryC = !isStrictRpcC && (
        (byteLen >= BINARY_THRESHOLD_BYTES && !isApiEndpoint) ||
        matchesSelectedC ||
        (isCloudUrlC && byteLen >= 512) ||
        (hasPickedC && !isApiEndpoint && byteLen >= 512)
      );
      if (allowBinaryC) {
        var contentType = reqCt || 'application/octet-stream';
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
    var hasRangeHeaders = hasChunkedHeaders(headersMap);
    var primary = analyzed.primaryFile;
    var sliceMeta = primary.sliceMeta;
    var fileSession = primary.fileSession;

    var pfFallback = getFreshOsPickedFile();
    var selectedFileSize = fileSession
      ? (fileSession.totalSizeBytes || 0)
      : Math.max(primary.parentTotalBytes || 0, pfFallback ? (pfFallback.size || 0) : 0);
    var primarySize = primary.sizeBytes || 0;

    // Single-shot detection: body size >= 95% of selected/OS-picked File.size with NO Content-Range / TUS / slice
    var isSingleShot = !hasRangeHeaders &&
      !sliceMeta &&
      !primary.isSliceOfParentFd &&
      primarySize > 0 &&
      (
        (selectedFileSize > 0 && primarySize >= Math.floor(selectedFileSize * 0.95)) ||
        (selectedFileSize === 0 && !primary.isGenericBlob && primarySize >= BINARY_THRESHOLD_BYTES)
      );

    var hasExplicitChunkCue = !isSingleShot && (
      hasRangeHeaders ||
      !!sliceMeta ||
      primary.isSliceOfParentFd ||
      primary.isGenericBlob ||
      (selectedFileSize > 0 && selectedFileSize > primarySize)
    );

    var isBurst = isSingleShot ? false : recordDomainBurst(rootDomain, primarySize, hasExplicitChunkCue);

    var realFileName = primary.fileName;
    var expectedTotalBytes = isSingleShot
      ? Math.max(primarySize, selectedFileSize > 0 ? Math.min(selectedFileSize, primarySize) : primarySize)
      : ((rangeInfo && rangeInfo.total > 0)
          ? rangeInfo.total
          : Math.max(
              fileSession ? (fileSession.totalSizeBytes || 0) : 0,
              primary.parentTotalBytes || 0,
              primarySize
            ));
    if (isSingleShot && selectedFileSize > 0) {
      expectedTotalBytes = Math.max(selectedFileSize, primarySize);
    }

    var isChunk = !isSingleShot && (hasExplicitChunkCue || isBurst || (expectedTotalBytes > primarySize));
    var uploadSessionId = '';

    if (fileSession) {
      uploadSessionId = fileSession.sessionId;
      realFileName = fileSession.realFileName;
      fileSession.chunkCount += 1;
      fileSession.bytesDispatched += primarySize;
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
      fallbackSess.totalSizeBytes += primarySize;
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
      chunkSizeBytes: primarySize,
      parentTotalBytes: expectedTotalBytes,
      expectedTotalBytes: expectedTotalBytes,
      sliceStart: primary.isSliceOfParentFd ? primary.sliceStart : 0,
      sliceLength: primary.sliceLength || primarySize,
      isChunk: isChunk,
      isChunkedSession: isChunk,
      isSingleShot: isSingleShot,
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
        var ct = getHeaderCaseInsensitive(mergedHeaders, 'content-type').toLowerCase();
        var cl = parseInt(getHeaderCaseInsensitive(mergedHeaders, 'content-length') || '0', 10) || 0;
        if (cl >= BINARY_THRESHOLD_BYTES ||
            ct.indexOf('octet-stream') >= 0 ||
            ct.indexOf('multipart/') >= 0 ||
            isCloudStorageUploadUrl(absUrl) ||
            hasFreshPickedFile()) {
          var cloned = input.clone();
          return cloned.blob().then(function (reqBlob) {
            return handleFetchUpload(input, init, absUrl, method, mergedHeaders, reqBlob, null);
          }).catch(function () {
            return Reflect.apply(origFetch, window, [input, init]);
          });
        }
        return Reflect.apply(origFetch, this, arguments);
      }

      if (!body) return Reflect.apply(origFetch, this, arguments);

      // ReadableStream body support (drains safely to Blob once; replays Blob if not intercepted)
      if (typeof ReadableStream !== 'undefined' && body instanceof ReadableStream) {
        if (isSmallAuthOrApiEndpoint(absUrl, mergedHeaders)) {
          return Reflect.apply(origFetch, this, arguments);
        }
        var streamCt = getHeaderCaseInsensitive(mergedHeaders, 'content-type') || 'application/octet-stream';
        var streamCl = parseInt(getHeaderCaseInsensitive(mergedHeaders, 'content-length') || '0', 10) || 0;
        if (streamCl >= BINARY_THRESHOLD_BYTES ||
            streamCt.toLowerCase().indexOf('octet-stream') >= 0 ||
            isCloudStorageUploadUrl(absUrl) ||
            hasFreshPickedFile()) {
          return new Response(body, { headers: { 'Content-Type': streamCt } }).blob().then(function (streamBlob) {
            return handleFetchUpload(input, init, absUrl, method, mergedHeaders, streamBlob, streamBlob);
          }).catch(function () {
            return Reflect.apply(origFetch, window, [input, init]);
          });
        }
        return Reflect.apply(origFetch, this, arguments);
      }

      return handleFetchUpload(input, init, absUrl, method, mergedHeaders, body, null);
    });
  }

  function handleFetchUpload(input, init, absUrl, method, headersMap, body, fallbackReplayBlob) {
    var bridge = getBridge();
    return analyzeBody(body, headersMap, absUrl).then(function (analyzed) {
      if (!analyzed) {
        if (fallbackReplayBlob && init) {
          var replayInit = Object.assign({}, init, { body: fallbackReplayBlob });
          delete replayInit.duplex;
          return Reflect.apply(origFetch, window, [input, replayInit]);
        }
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
          if (fallbackReplayBlob && init) {
            var replayInit2 = Object.assign({}, init, { body: fallbackReplayBlob });
            delete replayInit2.duplex;
            Reflect.apply(origFetch, window, [input, replayInit2]).then(resolve, reject);
          } else {
            Reflect.apply(origFetch, window, [input, init]).then(resolve, reject);
          }
        }
      });
    });
  }
})();
