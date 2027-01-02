(function () {
  'use strict';
  if (window.__putairHookInstalled) return;
  window.__putairHookInstalled = true;
  window.__putAirUniversalHookInstalled = true;

  var BRIDGE_NAME = 'PutAirBridge';
  var SMALL_TEXT_SKIP_BYTES = 16 * 1024; // Only skip tiny < 16 KiB JSON/text when no File/Blob is present
  var BINARY_OBSERVE_MIN_BYTES = 32 * 1024; // 32 KiB threshold for binary POST/PUT when __putairPickedFile is set
  var BINARY_THRESHOLD_BYTES = 64 * 1024; // 64 KiB baseline threshold for legacy Mode A fallback
  var TWO_MB_BYTES = 2 * 1024 * 1024;
  var HALF_MB_BYTES = 512 * 1024;
  var QUARTER_MB_BYTES = 256 * 1024;
  var BLOB_STREAM_CHUNK_BYTES = 64 * 1024; // 64 KiB base64 handoff slices (paced to prevent GC spikes)
  var MAX_CONCURRENT_BLOB_HANDOFFS = 4; // Cap simultaneous Blob.arrayBuffer() handoffs so bursts never spike heap
  var CHUNK_BURST_WINDOW_MS = 120000; // 120s window for multi-chunk / encrypted block bursts
  var PICKED_FILE_UNSTARTED_TTL_MS = 180 * 1000; // 3-minute expiry for unstarted OS-picked files
  var FILE_SESSION_TTL_MS = 30 * 60 * 1000; // 30 minutes max retention for active file sessions
  var HEARTBEAT_INTERVAL_MS = 10000; // 10s keep-alive heartbeat pulse for parked WebViews
  var WEBLOCK_NAME = 'putair_active_upload';
  var WEBLOCK_INTER_CHUNK_GRACE_MS = 25000; // Bridge brief WebWorker encryption gaps between chunks

  var THUMB_URL_REGEX = /thumb|thumbnail|preview|poster|cover|avatar/i;
  var THUMB_FIELD_REGEX = /thumb|thumbnail|preview|poster|cover|avatar/i;
  var GRPC_OR_RPC_URL_REGEX = /\/web-grpc\/|\/grpc|FetchConstants|Prefetch|StreamAssignments|UxAnalytics|IdleTimeout|MarketingTracker|FingerPrint|stormcrow|braintreegateway|paypal\.com\/xoplatform/i;
  var GRPC_PROTO_CT_REGEX = /grpc|protobuf/i;
  var IGNORED_RPC_CT_REGEX = /grpc|protobuf|json|text\/|x-www-form-urlencoded/i;
  var MIN_UNPICKED_FILE_BYTES = 1024;
  var MIN_SYNTHETIC_BIN_BYTES = 64 * 1024;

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

  var hookReadyLogged = false;
  function emitHookReadyOnce() {
    if (hookReadyLogged) return;
    try {
      if (window !== window.top) return;
    } catch (e) {
      return;
    }
    var b = getBridge();
    if (b && typeof b.logUploadDebug === 'function') {
      hookReadyLogged = true;
      try {
        b.logUploadDebug('hook_ready|' + getWebViewId());
      } catch (e) {}
    }
  }
  emitHookReadyOnce();
  if (!hookReadyLogged && typeof document !== 'undefined' && document.addEventListener) {
    try {
      document.addEventListener('DOMContentLoaded', emitHookReadyOnce, { once: true });
    } catch (e) {}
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
    return GRPC_PROTO_CT_REGEX.test(ct) ||
      ct.indexOf('application/json') >= 0 ||
      ct.indexOf('+json') >= 0 ||
      ct.indexOf('application/x-www-form-urlencoded') >= 0 ||
      ct.indexOf('application/graphql') >= 0 ||
      ct.indexOf('text/html') >= 0;
  }

  function isIgnoredRpcContentType(contentType) {
    var ct = String(contentType || '').toLowerCase();
    if (!ct) return false;
    return IGNORED_RPC_CT_REGEX.test(ct);
  }

  function isNonFileContentType(contentType) {
    var ct = String(contentType || '').toLowerCase();
    if (!ct) return false;
    return isStrictNonFileContentType(ct) || ct.indexOf('text/') === 0;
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

  function getBinaryBufferByteLength(body) {
    if (!body || typeof body !== 'object') return -1;
    try {
      if (typeof ArrayBuffer !== 'undefined') {
        if (body instanceof ArrayBuffer) return body.byteLength || 0;
        if (typeof ArrayBuffer.isView === 'function' && ArrayBuffer.isView(body)) {
          return body.byteLength || 0;
        }
      }
      if (typeof SharedArrayBuffer !== 'undefined' && body instanceof SharedArrayBuffer) {
        return body.byteLength || 0;
      }
      if (typeof body.byteLength === 'number') {
        var tag = Object.prototype.toString.call(body);
        if (tag === '[object ArrayBuffer]' ||
            tag === '[object SharedArrayBuffer]' ||
            tag === '[object DataView]' ||
            /^\[object [A-Za-z0-9]+Array\]$/.test(tag)) {
          return body.byteLength || 0;
        }
      }
    } catch (e) {}
    return -1;
  }

  function isMegaUserStorageUrl(absUrl) {
    try {
      var u = new URL(absUrl);
      var host = (u.hostname || '').toLowerCase();
      var path = (u.pathname || '').toLowerCase();
      return host.indexOf('userstorage.mega.co.nz') >= 0 ||
        ((host === 'mega.co.nz' || host.endsWith('.mega.co.nz') || host === 'mega.nz' || host.endsWith('.mega.nz')) &&
          path.indexOf('/ul/') >= 0);
    } catch (e) {
      return false;
    }
  }

  function isChunkedEndpointUrl(absUrl) {
    try {
      var u = new URL(absUrl);
      var host = (u.hostname || '').toLowerCase();
      var path = (u.pathname || '').toLowerCase();
      var search = (u.search || '').toLowerCase();
      return host.indexOf('userstorage.mega.co.nz') >= 0 ||
        path.indexOf('/ul/') >= 0 ||
        path.indexOf('/storage/blocks') >= 0 ||
        path.indexOf('/blocks') >= 0 ||
        path.indexOf('/chunks') >= 0 ||
        path.indexOf('/parts') >= 0 ||
        search.indexOf('uploadid=') >= 0;
    } catch (e) {
      return false;
    }
  }

  function isIgnoredTelemetryOrSearchUrl(absUrl) {
    if (GRPC_OR_RPC_URL_REGEX.test(String(absUrl || ''))) {
      return true;
    }
    try {
      var u = new URL(absUrl);
      var host = (u.hostname || '').toLowerCase();
      var path = (u.pathname || '').toLowerCase();
      if (host === 'duckduckgo.com' || host.endsWith('.duckduckgo.com') ||
          host.indexOf('google-analytics.com') >= 0 ||
          host.indexOf('googletagmanager.com') >= 0 ||
          host.indexOf('cloudflareinsights.com') >= 0 ||
          host.indexOf('recaptcha') >= 0 ||
          host.indexOf('razorpay.com') >= 0 ||
          host.indexOf('sentry.io') >= 0 ||
          host.indexOf('doubleclick.net') >= 0 ||
          host.indexOf('unleash') >= 0) {
        return true;
      }
      if (path === '/cs' || path === '/sc' || path === '/wsc' || path.indexOf('/cs/') === 0 ||
          path.indexOf('/t/perf') >= 0 ||
          path.indexOf('/t/webvitals') >= 0 ||
          path.indexOf('/t/apss_') >= 0 ||
          path.indexOf('/t/atbsi_') >= 0 ||
          path.indexOf('/t/tqpae') >= 0 ||
          path.indexOf('/telemetry') >= 0 ||
          path.indexOf('/metrics') >= 0 ||
          path.indexOf('/analytics') >= 0 ||
          path.indexOf('/beacon') >= 0 ||
          path.indexOf('/csp-report') >= 0 ||
          path === '/ping' || path === '/log') {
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
      if (path === '/cs' || path === '/sc' || path === '/wsc' || path.indexOf('/cs/') === 0) {
        return false;
      }
      if (host.indexOf('userstorage.mega.co.nz') >= 0 ||
          host === 'storage.spacebyte.cloud' ||
          host.endsWith('.spacebyte.cloud') ||
          host.indexOf('storage.proton.me') >= 0 ||
          host.indexOf('r2.cloudflarestorage.com') >= 0 ||
          host.indexOf('amazonaws.com') >= 0 ||
          host.indexOf('storage.googleapis.com') >= 0 ||
          host.indexOf('backblazeb2.com') >= 0 ||
          host.indexOf('blob.core.windows.net') >= 0 ||
          host.indexOf('digitaloceanspaces.com') >= 0 ||
          host.indexOf('wasabisys.com') >= 0 ||
          host.indexOf('spacebyte.in') >= 0) {
        return true;
      }
      if (search.indexOf('x-amz-signature=') >= 0 ||
          search.indexOf('x-goog-signature=') >= 0 ||
          search.indexOf('uploadid=') >= 0) {
        return true;
      }
      if (path.indexOf('/ul/') >= 0 || path.indexOf('/storage/blocks') >= 0 || path.indexOf('/tus/') >= 0) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  // Always pass small auth, key-exchange, SRP, presign/init/commit, Mega RPC, and metadata calls straight through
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

  function isThumbnailFieldKey(key) {
    return THUMB_FIELD_REGEX.test(String(key || ''));
  }

  function isThumbnailOrPreviewUrl(absUrl) {
    try {
      var u = new URL(absUrl);
      var pathAndSearch = String((u.pathname || '') + (u.search || ''));
      return THUMB_URL_REGEX.test(pathAndSearch);
    } catch (e) {
      return THUMB_URL_REGEX.test(String(absUrl || ''));
    }
  }

  // Filters out ONLY explicit thumbnail/preview/cover/poster/avatar, Mega /cs RPC,
  // and tiny (< 16 KiB) JSON/text API calls when no File/Blob is present — letting Rust
  // perform authoritative URL/header classification.
  // CRITICAL: NEVER drops < 512 KB binary chunks (Mega.nz 128 KB start) or PATCH
  // application/offset+octet-stream (TUS) chunks.
  function isAuxiliaryThumbnailOrMetadataRequest(absUrl, headersMap, bodySize, bodyMime, bodyName, isBinaryLike, hasFileOrBlob) {
    var ct = String(bodyMime || getHeaderCaseInsensitive(headersMap, 'content-type') || '').toLowerCase();
    var isTusOrRange = hasChunkedHeaders(headersMap) || ct.indexOf('offset+octet-stream') >= 0;
    if (isTusOrRange) {
      return false;
    }

    // 1. Explicit thumbnail/preview/poster/cover/avatar URL or filename
    if (isThumbnailOrPreviewUrl(absUrl)) {
      return true;
    }
    var pf = getFreshOsPickedFile();
    if (bodyName && THUMB_FIELD_REGEX.test(String(bodyName))) {
      if (!pf || String(pf.name || '').toLowerCase() !== String(bodyName).toLowerCase()) {
        return true;
      }
    }

    // 2. Mega RPC endpoints (/cs, /sc, /wsc) are always control-plane API calls
    try {
      var uPath = (new URL(absUrl).pathname || '').toLowerCase();
      if (uPath === '/cs' || uPath === '/sc' || uPath === '/wsc' || uPath.indexOf('/cs/') === 0) {
        return true;
      }
    } catch (e) {}

    var isBinaryMime = !ct ||
      ct.indexOf('application/octet-stream') === 0 ||
      ct.indexOf('application/offset+octet-stream') === 0 ||
      ct.indexOf('binary/') === 0;

    // 3. Explicit image/* preview/thumbnail (< 512 KB) when picked file is NOT an image and > 2 MB
    if (pf && pf.size > TWO_MB_BYTES) {
      var pfMime = String(pf.mime || pf.type || '').toLowerCase();
      var pickedIsImage = pfMime.indexOf('image/') === 0;
      var bodyIsImage = ct.indexOf('image/') === 0;
      if (!pickedIsImage && bodyIsImage && bodySize > 0 && bodySize < HALF_MB_BYTES) {
        return true;
      }
    }

    // 4. Tiny (< 16 KiB) JSON / text / form-urlencoded API calls when no File/Blob is present
    var isRpcMime = isStrictNonFileContentType(ct) || ct.indexOf('text/') === 0;
    if (!hasFileOrBlob && isRpcMime && !isMegaUserStorageUrl(absUrl)) {
      if (bodySize < SMALL_TEXT_SKIP_BYTES) {
        return true;
      }
    }

    // Never drop binary chunks (Uint8Array / ArrayBuffer / octet-stream / offset+octet-stream / empty MIME)
    if (isBinaryLike || isBinaryMime) {
      return false;
    }

    return false;
  }

  // Determines whether a request should use Mode B (Observed Native XHR / Fetch-via-XHR):
  // Allows Chromium's own authenticated networking to stream directly (100% compatible with
  // Mega's plain-text completion handle, TUS PATCH Upload-Offset/Location headers, Proton Drive
  // PGP blocks, SpaceByte/S3/R2 presigned ETag/Location headers, and CORS preflights) while
  // forwarding real-time incremental deltaBytes + heartbeats into PutAirBridge -> Rust/C++20.
  function shouldUseObservedNativeMode(absUrl, method, headersMap) {
    try {
      var u = new URL(absUrl);
      var host = (u.hostname || '').toLowerCase();
      var path = (u.pathname || '').toLowerCase();
      var search = (u.search || '').toLowerCase();
      var m = String(method || '').toUpperCase();
      var ct = getHeaderCaseInsensitive(headersMap, 'content-type').toLowerCase();

      if (m === 'PUT' || m === 'PATCH' || hasChunkedHeaders(headersMap) || ct.indexOf('offset+octet-stream') >= 0) {
        return true;
      }
      // Mega.nz encrypted chunk storage
      if (host.indexOf('userstorage.mega.co.nz') >= 0) {
        return true;
      }
      // SpaceByte direct & presigned uploads
      if (host === 'spacebyte.in' || host.endsWith('.spacebyte.in') ||
          host === 'spacebyte.cloud' || host.endsWith('.spacebyte.cloud')) {
        return true;
      }
      // Proton Drive encrypted block storage
      if (host === 'proton.me' || host.endsWith('.proton.me')) {
        return true;
      }
      // Presigned S3 / Cloudflare R2 / GCS / B2 / Azure Blob / Spaces / Wasabi / custom PUT streams
      var isPresignedQuery = search.indexOf('x-amz-signature=') >= 0 ||
        search.indexOf('x-goog-signature=') >= 0 ||
        search.indexOf('x-amz-credential=') >= 0 ||
        search.indexOf('sig=') >= 0 ||
        search.indexOf('uploadid=') >= 0 ||
        search.indexOf('partnumber=') >= 0;
      if (isPresignedQuery) {
        return true;
      }
      var isObjectStorageHost = host.indexOf('r2.cloudflarestorage.com') >= 0 ||
        host.indexOf('r2.dev') >= 0 ||
        host.indexOf('amazonaws.com') >= 0 ||
        host.indexOf('storage.googleapis.com') >= 0 ||
        host.indexOf('backblazeb2.com') >= 0 ||
        host.indexOf('blob.core.windows.net') >= 0 ||
        host.indexOf('digitaloceanspaces.com') >= 0 ||
        host.indexOf('wasabisys.com') >= 0 ||
        host.indexOf('b-cdn.net') >= 0 ||
        host.indexOf('contabostorage.com') >= 0;
      if (isObjectStorageHost || path.indexOf('/ul/') >= 0 || path.indexOf('/storage/blocks') >= 0 || path.indexOf('/tus') >= 0) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  // Synchronously inspects an outgoing upload body without copying/draining bytes so native XHR
  // (or fetch-via-XHR) runs immediately at full Chromium speed while reporting accurate
  // pickedFileId & byte deltas. Does NOT require window.__putairPickedFile to be non-null;
  // passes pickedFileId = (pf && pf.id) || '' and lets Rust resolve the registered picked file.
  function inspectObservedUploadBody(body, headersMap, absUrl, method, overrideBodySize) {
    if (!body && !(overrideBodySize > 0)) return null;
    if (typeof body === 'string' || (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams)) {
      return null;
    }
    if (isIgnoredTelemetryOrSearchUrl(absUrl) || isThumbnailOrPreviewUrl(absUrl)) return null;

    var reqCt = getHeaderCaseInsensitive(headersMap, 'content-type');
    if (GRPC_PROTO_CT_REGEX.test(reqCt)) return null;

    var isApiEndpoint = isSmallAuthOrApiEndpoint(absUrl, headersMap);
    var isMegaUrl = isMegaUserStorageUrl(absUrl);
    var isCloudUrl = isCloudStorageUploadUrl(absUrl);
    var bodySize = 0;
    var bodyMime = reqCt;
    var bodyName = '';
    var isBinaryLike = false;
    var sliceMeta = null;
    var hasExplicitFile = false;
    var isRawBinaryBuffer = false;
    var isNonFileBlob = false;

    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      var pfF = getFreshOsPickedFile();
      var pickedIsLargeNonImageF = !!(pfF && pfF.size > TWO_MB_BYTES && String(pfF.mime || pfF.type || '').toLowerCase().indexOf('image/') !== 0);
      var bestSize = 0;
      var bestMime = '';
      var bestName = '';
      var bestSlice = null;
      var bestIsFile = false;
      if (typeof body.forEach === 'function') {
        body.forEach(function (val, key) {
          var isF = typeof File !== 'undefined' && val instanceof File;
          var isB = typeof Blob !== 'undefined' && val instanceof Blob;
          if (!isF && !isB) return;
          var sz = val.size || 0;
          var tp = String(val.type || '').toLowerCase();
          var nm = isF ? String(val.name || '') : '';
          var szMatch = matchesSelectedFileSize(sz);
          var isThumb = isThumbnailFieldKey(key) ||
            (nm && THUMB_FIELD_REGEX.test(nm) && (!pfF || pfF.name.toLowerCase() !== nm.toLowerCase())) ||
            (pickedIsLargeNonImageF && !szMatch && tp.indexOf('image/') === 0 && sz < HALF_MB_BYTES);
          var isJsonBlob = !isF && !szMatch && isStrictNonFileContentType(tp) && sz < BINARY_THRESHOLD_BYTES;
          if (!isThumb && !isJsonBlob && sz >= bestSize) {
            bestSize = sz;
            bestMime = tp || 'application/octet-stream';
            bestName = nm;
            bestSlice = sliceMetaMap ? sliceMetaMap.get(val) : null;
            bestIsFile = isF;
          }
        });
      }
      if (bestSize <= 0 && !bestIsFile) return null;
      bodySize = bestSize;
      bodyMime = bestMime || reqCt || 'application/octet-stream';
      bodyName = bestName;
      sliceMeta = bestSlice;
      hasExplicitFile = bestIsFile;
      isNonFileBlob = !bestIsFile;
      isBinaryLike = !bodyMime || bodyMime.indexOf('application/octet-stream') === 0;
    } else if ((typeof File !== 'undefined' && body instanceof File) ||
               (typeof Blob !== 'undefined' && body instanceof Blob)) {
      hasExplicitFile = typeof File !== 'undefined' && body instanceof File;
      isNonFileBlob = !hasExplicitFile;
      bodySize = body.size || 0;
      bodyMime = body.type || reqCt || 'application/octet-stream';
      bodyName = hasExplicitFile ? String(body.name || '') : '';
      sliceMeta = sliceMetaMap ? sliceMetaMap.get(body) : null;
      isBinaryLike = !bodyMime || bodyMime.indexOf('application/octet-stream') === 0;
    } else if (getBinaryBufferByteLength(body) >= 0) {
      isRawBinaryBuffer = true;
      bodySize = getBinaryBufferByteLength(body);
      bodyMime = reqCt || 'application/octet-stream';
      bodyName = '';
      isBinaryLike = true;
    } else if (overrideBodySize > 0) {
      isRawBinaryBuffer = true;
      bodySize = overrideBodySize;
      bodyMime = reqCt || 'application/octet-stream';
      bodyName = '';
      isBinaryLike = true;
    } else {
      return null;
    }
    if (overrideBodySize > 0 && overrideBodySize > bodySize) {
      bodySize = overrideBodySize;
    }

    if (GRPC_PROTO_CT_REGEX.test(bodyMime)) return null;

    var pfEarly = getFreshOsPickedFile();
    var hasActivePageUpload = activeUploadsTotal > 0 || computeTotalActiveCount() > 0;
    var hasGenuineFile = hasExplicitFile && bodySize >= MIN_UNPICKED_FILE_BYTES;

    // Hard Gate 1: Reject gRPC/protobuf/JSON/text/form-urlencoded RPC payloads unless
    // the body is a genuine user-selected File (e.g., uploading a .txt/.json document).
    if ((isIgnoredRpcContentType(reqCt) || (!hasGenuineFile && isIgnoredRpcContentType(bodyMime))) &&
        !hasGenuineFile) {
      return null;
    }

    // Hard Gate 2: When window.__putairPickedFile is null and no upload is active on this page,
    // NEVER intercept raw Uint8Array / ArrayBuffer / DataView / non-File Blob RPCs.
    // Only allow a genuine File >= 1024 bytes or FormData containing a genuine File >= 1024 bytes.
    if (!pfEarly && !hasActivePageUpload) {
      if (isRawBinaryBuffer || isNonFileBlob || !hasGenuineFile) {
        return null;
      }
    }

    var hasFileOrBlob = hasExplicitFile ||
      (typeof Blob !== 'undefined' && body instanceof Blob) ||
      (typeof FormData !== 'undefined' && body instanceof FormData);
    var upperMethod = String(method || 'POST').toUpperCase();
    var hasRangeHeaders = hasChunkedHeaders(headersMap);
    var isTusPatch = upperMethod === 'PATCH' ||
      hasRangeHeaders ||
      String(bodyMime || reqCt || '').toLowerCase().indexOf('offset+octet-stream') >= 0;

    if (bodySize <= 0 && !isTusPatch) return null;
    if (isAuxiliaryThumbnailOrMetadataRequest(absUrl, headersMap, bodySize, bodyMime, bodyName, isBinaryLike, hasFileOrBlob)) {
      return null;
    }
    if (isApiEndpoint && !isMegaUrl && !isTusPatch && !hasFileOrBlob && !matchesSelectedFileSize(bodySize) && bodySize < SMALL_TEXT_SKIP_BYTES) {
      return null;
    }
    if (!hasFileOrBlob && !isBinaryLike && !isTusPatch && !isMegaUrl && !isCloudUrl &&
        !matchesSelectedFileSize(bodySize) && bodySize < SMALL_TEXT_SKIP_BYTES) {
      return null;
    }

    syncOsPickedFilesToSessions();
    var fileSession = findMatchingFileSession(absUrl, bodyName, bodySize, sliceMeta);
    var pf = getFreshOsPickedFile();
    var host = extractHost(absUrl);
    var rootDomain = extractRootDomain(host);
    var pickedFileId = (fileSession && fileSession.pickedFileId)
      ? fileSession.pickedFileId
      : (pf && pf.id ? pf.id : '');

    var rangeInfo = detectContentRangeOrTusTotal(headersMap);
    var selectedSize = Math.max(
      fileSession ? (fileSession.totalSizeBytes || 0) : 0,
      sliceMeta ? (sliceMeta.parentSize || 0) : 0,
      pf ? (pf.size || 0) : 0
    );
    var expectedTotalBytes = (rangeInfo && rangeInfo.total > 0)
      ? Math.max(rangeInfo.total, selectedSize, bodySize)
      : Math.max(selectedSize, bodySize);

    var resolvedKnownName = !isGenericBlobName(bodyName)
      ? bodyName
      : (fileSession && !isGenericBlobName(fileSession.realFileName)
          ? fileSession.realFileName
          : (pf && pf.name && !isGenericBlobName(pf.name) ? pf.name : ''));

    // Never synthesize <host>_upload_<timestamp>.bin for bodies smaller than 64 KB
    if (!resolvedKnownName && bodySize < MIN_SYNTHETIC_BIN_BYTES && expectedTotalBytes < MIN_SYNTHETIC_BIN_BYTES) {
      return null;
    }
    var realFileName = resolvedKnownName || (host + '_upload_' + Math.floor(Date.now() / 1000) + '.bin');

    var isChunked = isMegaUrl ||
      isTusPatch ||
      isChunkedEndpointUrl(absUrl) ||
      hasRangeHeaders ||
      !!sliceMeta ||
      (selectedSize > 0 && bodySize > 0 && bodySize < Math.floor(selectedSize * 0.95));
    var isSingleShot = !isChunked;

    if (fileSession) {
      fileSession.chunkCount += 1;
      fileSession.bytesDispatched += bodySize;
      fileSession.lastUsedAt = Date.now();
    }

    var sessionKey = pickedFileId
      ? ('obs_' + pickedFileId)
      : (fileSession ? fileSession.sessionId : ('obs_' + rootDomain));

    return {
      method: upperMethod,
      bodySize: bodySize,
      bodyMime: bodyMime,
      pickedFileId: pickedFileId,
      realFileName: realFileName,
      expectedTotalBytes: expectedTotalBytes,
      isMegaUrl: isMegaUrl,
      isChunked: isChunked,
      isSingleShot: isSingleShot,
      sessionKey: sessionKey
    };
  }

  function isMegaFinalHandleResponse(respText) {
    if (typeof respText !== 'string') return false;
    var trimmed = respText.trim();
    // Mega returns "" or "0" on intermediate chunks, negative integer "-..." on error,
    // and a base64url node upload handle (~27-44 chars) on the final chunk.
    if (trimmed.length < 20 || trimmed.charAt(0) === '-') return false;
    return /^[A-Za-z0-9_-]{20,128}$/.test(trimmed);
  }

  var loggedDebugKeys = Object.create(null);

  function logUploadDebugOnce(bridge, key, message) {
    if (!bridge || typeof bridge.logUploadDebug !== 'function') return;
    var k = String(key || message || '');
    if (loggedDebugKeys[k]) return;
    loggedDebugKeys[k] = true;
    try {
      bridge.logUploadDebug(String(message || ''));
    } catch (e) {}
  }

  function reportExternalProgressSafe(bridge, obs, deltaBytes, isDone, isFailed) {
    if (!bridge || typeof bridge.onExternalUploadProgress !== 'function') return;
    try {
      bridge.onExternalUploadProgress(
        getWebViewId(),
        String(obs.pickedFileId || ''),
        String(obs.realFileName || 'upload.bin'),
        String(obs.absUrl || ''),
        Math.max(0, Math.floor(deltaBytes || 0)),
        Math.max(0, Math.floor(obs.bodySize || 0)),
        Math.max(0, Math.floor(obs.expectedTotalBytes || 0)),
        !!obs.isSingleShot,
        !!isDone,
        !!isFailed
      );
    } catch (e) {}
  }

  function clearPickedFileState() {
    try {
      window.__putairPickedFile = null;
      window.__putairPickedFiles = null;
    } catch (e) {}
    try {
      fileSessions = fileSessions.filter(function (s) {
        return s && (activeInFlightBySession[s.sessionId] || 0) > 0;
      });
    } catch (e) {}
  }

  defineSafeMethod(window, '__putairClearPickedFile', clearPickedFileState);

  try {
    window.addEventListener('beforeunload', clearPickedFileState);
    window.addEventListener('pagehide', clearPickedFileState);
  } catch (e) {}

  function getFreshOsPickedFile() {
    try {
      var pf = window.__putairPickedFile;
      if (!pf || typeof pf !== 'object') return null;
      var ts = Number(pf.ts || 0);
      var maxAge = (activeUploadsTotal > 0 || computeTotalActiveCount() > 0)
        ? FILE_SESSION_TTL_MS
        : PICKED_FILE_UNSTARTED_TTL_MS;
      if (ts > 0 && (Date.now() - ts) > maxAge) {
        window.__putairPickedFile = null;
        return null;
      }
      var name = String(pf.name || '').trim();
      var size = Number(pf.size || 0);
      if (!name && size <= 0) return null;
      var mime = String(pf.mime || pf.type || 'application/octet-stream');
      return {
        id: String(pf.id || ''),
        name: name,
        size: size,
        mime: mime,
        type: mime,
        token: String(pf.token || ''),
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
      if (s && (now - s.lastUsedAt) <= CHUNK_BURST_WINDOW_MS) {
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
      var active = (activeInFlightBySession[s.sessionId] || 0) > 0;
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
    var osPf = getFreshOsPickedFile();
    var lastRegistered = null;

    for (var i = 0; i < fileList.length; i++) {
      var f = fileList[i];
      if (!f || typeof f.name !== 'string') continue;
      var cleanName = f.name.trim();
      if (!cleanName || isGenericBlobName(cleanName)) continue;

      var explicitPid = typeof f.id === 'string' && f.id.trim()
        ? f.id.trim()
        : ((osPf && osPf.id && osPf.name === cleanName && (osPf.size === (f.size || 0) || !f.size)) ? osPf.id : '');

      var existing = null;
      for (var j = 0; j < fileSessions.length; j++) {
        var s = fileSessions[j];
        if ((explicitPid && s.pickedFileId === explicitPid) ||
            (s.realFileName === cleanName &&
             s.totalSizeBytes === (f.size || 0) &&
             s.pageHost === pageHost &&
             (now - s.startedAt) < 15000)) {
          existing = s;
          break;
        }
      }
      if (existing) {
        if (!existing.pickedFileId && explicitPid) {
          existing.pickedFileId = explicitPid;
        }
        existing.lastUsedAt = now;
        lastRegistered = existing;
        continue;
      }

      var created = {
        sessionId: nextSessionId('file'),
        pickedFileId: explicitPid,
        realFileName: cleanName,
        totalSizeBytes: f.size || 0,
        mimeType: f.mime || f.type || 'application/octet-stream',
        lastModified: f.lastModified || 0,
        pageHost: pageHost,
        rootDomain: rootDomain,
        startedAt: now,
        lastUsedAt: now,
        chunkCount: 0,
        bytesDispatched: 0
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
      var progressed = s.bytesDispatched || 0;
      if (s.totalSizeBytes > 0 &&
          progressed > 0 &&
          progressed < s.totalSizeBytes &&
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
      var hostMatches = (s3.pageHost === targetHost || s3.rootDomain === targetRoot || s3.rootDomain === pageRoot);
      if (hostMatches) {
        var progressed = s3.bytesDispatched || 0;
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
      if (!candidate) continue;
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
  //     NOTE: window.Worker and URL.createObjectURL are intentionally UNTOUCHED
  //     so Mega.nz workers (encrypter.js, naclworker.js, nodedec.js, sqlite3)
  //     execute 100% natively with zero relative importScripts() errors.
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
      blobRef = null;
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
          localBlob = null;
          var finalToken = bridge.finishBlobTransfer(blobToken);
          return Promise.resolve(finalToken || null);
        }
        var nextEnd = Math.min(offset + BLOB_STREAM_CHUNK_BYTES, totalSize);
        var part = localBlob.slice(offset, nextEnd);
        offset = nextEnd;
        return readBlobSliceAsArrayBuffer(part).then(function (ab) {
          part = null;
          var b64 = arrayBufferToBase64(ab);
          ab = null;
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

    // 3. Dynamically generated / encrypted Blob or ArrayBuffer (Mega.nz *.userstorage.mega.co.nz, Proton Drive blocks)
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
  // 2. Inspect outgoing body (FormData / File / Blob / ArrayBuffer / TypedArray)
  //    Strictly filters out thumbnail/preview/cover/poster/avatar uploads AND
  //    JSON/text API, auth, presign, init, commit, and Mega RPC calls.
  // ---------------------------------------------------------------------------
  function analyzeBody(body, headersMap, absUrl) {
    if (!body) return Promise.resolve(null);
    if (typeof body === 'string' || (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams)) {
      return Promise.resolve(null);
    }
    if (isIgnoredTelemetryOrSearchUrl(absUrl) || isThumbnailOrPreviewUrl(absUrl)) {
      return Promise.resolve(null);
    }

    var reqCt = getHeaderCaseInsensitive(headersMap, 'content-type');
    if (GRPC_PROTO_CT_REGEX.test(reqCt)) {
      return Promise.resolve(null);
    }
    var isApiEndpoint = isSmallAuthOrApiEndpoint(absUrl, headersMap);
    var hasActivePickedOrUpload = !!getFreshOsPickedFile() || activeUploadsTotal > 0 || computeTotalActiveCount() > 0;

    // Case A: FormData (ignores thumbnail/preview fields and picks the largest real File/Blob)
    if (typeof FormData !== 'undefined' && body instanceof FormData) {
      var entries = [];
      var eligibleFileCount = 0;
      var largestFileSize = 0;
      var largestFileIdx = -1;
      var hasExplicitRealFile = false;
      var hasSizeMatch = false;
      var pfA = getFreshOsPickedFile();
      var pickedIsLargeNonImage = !!(pfA && pfA.size > TWO_MB_BYTES && String(pfA.mime || pfA.type || '').toLowerCase().indexOf('image/') !== 0);

      if (typeof body.forEach === 'function') {
        body.forEach(function (value, key) {
          var isFileObj = typeof File !== 'undefined' && value instanceof File;
          var isBlobObj = typeof Blob !== 'undefined' && value instanceof Blob;
          if (isFileObj || isBlobObj) {
            var valSize = value.size || 0;
            var valType = String(value.type || '').toLowerCase();
            var valName = isFileObj ? String(value.name || '') : '';
            var valSizeMatches = matchesSelectedFileSize(valSize);
            var isJsonOrTextBlob = !isFileObj && !valSizeMatches && isStrictNonFileContentType(valType) && valSize < BINARY_THRESHOLD_BYTES;
            var isThumbPart = isThumbnailFieldKey(key) ||
              (valName && THUMB_FIELD_REGEX.test(valName) && (!pfA || pfA.name.toLowerCase() !== valName.toLowerCase())) ||
              (pickedIsLargeNonImage && !valSizeMatches && valType.indexOf('image/') === 0 && valSize < HALF_MB_BYTES);

            if (!isJsonOrTextBlob && !isThumbPart) {
              eligibleFileCount += 1;
              if (isFileObj && !isGenericBlobName(valName)) hasExplicitRealFile = true;
              if (valSizeMatches) hasSizeMatch = true;
              var entryIdx = entries.length;
              if (valSize >= largestFileSize) {
                largestFileSize = valSize;
                largestFileIdx = entryIdx;
              }
              entries.push({ isFile: true, key: key, value: value, size: valSize, mime: valType, name: valName });
            } else {
              entries.push({ isFile: false, key: key, value: '[metadata]' });
            }
          } else {
            entries.push({ isFile: false, key: key, value: String(value) });
          }
        });
      }

      if (eligibleFileCount === 0 || largestFileIdx < 0) return Promise.resolve(null);
      if (!hasActivePickedOrUpload && (!hasExplicitRealFile || largestFileSize < MIN_UNPICKED_FILE_BYTES)) {
        return Promise.resolve(null);
      }
      var bestEntry = entries[largestFileIdx];
      var bestIsBinary = !bestEntry.mime || bestEntry.mime.indexOf('application/octet-stream') === 0;
      if (isAuxiliaryThumbnailOrMetadataRequest(absUrl, headersMap, bestEntry.size, bestEntry.mime, bestEntry.name, bestIsBinary)) {
        return Promise.resolve(null);
      }
      if (isApiEndpoint && largestFileSize < BINARY_THRESHOLD_BYTES && !hasExplicitRealFile && !hasSizeMatch) {
        return Promise.resolve(null);
      }
      if (!hasExplicitRealFile && !hasSizeMatch && largestFileSize < BINARY_THRESHOLD_BYTES &&
          !(hasFreshPickedFile() && !isApiEndpoint && largestFileSize >= 512)) {
        return Promise.resolve(null);
      }

      var orderedParts = [];
      var primaryFileInfo = null;
      var chain = Promise.resolve();
      entries.forEach(function (entry, idx) {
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
              if (idx === largestFileIdx || !primaryFileInfo) {
                primaryFileInfo = resolved;
              }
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
      var blobNameB = isFileObjB ? String(body.name || '') : '';
      var matchesSelected = matchesSelectedFileSize(bodySizeB);
      var isCloudUrlB = isCloudStorageUploadUrl(absUrl);
      var hasPickedB = hasFreshPickedFile();
      var isBinaryBlobB = !blobCt || String(blobCt).toLowerCase().indexOf('application/octet-stream') === 0;

      if (isAuxiliaryThumbnailOrMetadataRequest(absUrl, headersMap, bodySizeB, blobCt, blobNameB, isBinaryBlobB)) {
        return Promise.resolve(null);
      }
      if (!hasActivePickedOrUpload && (!isFileObjB || bodySizeB < MIN_UNPICKED_FILE_BYTES)) {
        return Promise.resolve(null);
      }
      if (isIgnoredRpcContentType(reqCt) && (!isFileObjB || bodySizeB < MIN_UNPICKED_FILE_BYTES)) {
        return Promise.resolve(null);
      }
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

    // Case C: ArrayBuffer or ArrayBufferView (Uint8Array, Int8Array, DataView — exact byteOffset/byteLength slicing)
    var isArrayBuffer = typeof ArrayBuffer !== 'undefined' && body instanceof ArrayBuffer;
    var isArrayView = typeof ArrayBuffer !== 'undefined' && typeof ArrayBuffer.isView === 'function' && ArrayBuffer.isView(body);
    if (isArrayBuffer || isArrayView) {
      if (!hasActivePickedOrUpload) {
        return Promise.resolve(null);
      }
      if (isIgnoredRpcContentType(reqCt)) {
        return Promise.resolve(null);
      }
      var byteLen = body.byteLength || 0;
      var matchesSelectedC = matchesSelectedFileSize(byteLen);
      var isCloudUrlC = isCloudStorageUploadUrl(absUrl);
      var hasPickedC = hasFreshPickedFile();
      var isStrictRpcC = isStrictNonFileContentType(reqCt);

      if (isAuxiliaryThumbnailOrMetadataRequest(absUrl, headersMap, byteLen, reqCt, '', true)) {
        return Promise.resolve(null);
      }
      var allowBinaryC = !isStrictRpcC && (
        (byteLen >= BINARY_THRESHOLD_BYTES && !isApiEndpoint) ||
        matchesSelectedC ||
        (isCloudUrlC && byteLen >= 512) ||
        (hasPickedC && !isApiEndpoint && byteLen >= 512)
      );
      if (allowBinaryC) {
        var contentType = reqCt || 'application/octet-stream';
        // CRITICAL: always slice exact [byteOffset .. byteOffset + byteLength) for ArrayBufferView
        var exactPart = isArrayView
          ? new Uint8Array(body.buffer, body.byteOffset, body.byteLength)
          : new Uint8Array(body);
        var wrappedBlob = new Blob([exactPart], { type: contentType });
        exactPart = null;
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
    var pickedFileId = (fileSession && fileSession.pickedFileId)
      ? fileSession.pickedFileId
      : (pfFallback && pfFallback.id ? pfFallback.id : '');

    var selectedFileSize = fileSession
      ? (fileSession.totalSizeBytes || 0)
      : Math.max(primary.parentTotalBytes || 0, pfFallback ? (pfFallback.size || 0) : 0);
    var primarySize = primary.sizeBytes || 0;

    // Single-shot detection: body size >= 95% of selected/OS-picked File.size with NO Content-Range / TUS / slice / chunked endpoint
    var isSingleShot = !hasRangeHeaders &&
      !sliceMeta &&
      !primary.isSliceOfParentFd &&
      !isChunkedEndpointUrl(absUrl) &&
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
      isChunkedEndpointUrl(absUrl) ||
      (selectedFileSize > 0 && selectedFileSize > primarySize)
    );

    var isBurst = isSingleShot ? false : recordDomainBurst(rootDomain, primarySize, hasExplicitChunkCue);

    var realFileName = primary.fileName;
    var expectedTotalBytes = isSingleShot
      ? Math.max(selectedFileSize, primarySize)
      : ((rangeInfo && rangeInfo.total > 0)
          ? rangeInfo.total
          : Math.max(
              fileSession ? (fileSession.totalSizeBytes || 0) : 0,
              primary.parentTotalBytes || 0,
              pfFallback ? (pfFallback.size || 0) : 0,
              primarySize
            ));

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
      realFileName = (pfFallback && pfFallback.name && !isGenericBlobName(pfFallback.name))
        ? pfFallback.name
        : (host + '_upload_' + Math.floor(Date.now() / 1000) + '.bin');
    }

    return {
      requestId: requestId,
      webviewId: getWebViewId(),
      pickedFileId: pickedFileId,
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
      var terminalDone = msg.event === 'error' || msg.sessionCompleted === true;
      markChunkFinished(entry.sessionId, entry.isChunk, terminalDone);
      if (terminalDone) {
        clearPickedFileState();
      }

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

  // Hand an upload to the app only when it can behave like the browser would. The app sends
  // cookies to this site and its subdomains only, so other credentialed uploads stay here.
  function canHandOff(url, withCredentials) {
    if (window !== window.top || !window.PutAirUploadChannel) return false;
    try {
      var target = new URL(url, location.href);
      if (target.origin === location.origin) return true;
      var base = location.hostname.replace(/^www\./, '');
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

  function interceptHtmlForm(form) {
    if (!form || !form.querySelectorAll) return false;
    var bridge = getBridge();
    if (!bridge) return false;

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
    if (!canHandOff(absUrl, true)) return false;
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
      var started = startNativeUpload(absUrl, true, payload);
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
  // 5. XMLHttpRequest Interception (handles Mega.nz *.userstorage.mega.co.nz
  //    ArrayBuffer/Uint8Array/Blob chunks, SpaceByte, Proton Drive & all sites)
  // ---------------------------------------------------------------------------
  var origXhrOpen = null;
  var origXhrSetHeader = null;
  var origXhrSend = null;
  var origXhrAbort = null;

  if (typeof XMLHttpRequest !== 'undefined' && XMLHttpRequest.prototype) {
    origXhrOpen = XMLHttpRequest.prototype.open;
    origXhrSetHeader = XMLHttpRequest.prototype.setRequestHeader;
    origXhrSend = XMLHttpRequest.prototype.send;
    origXhrAbort = XMLHttpRequest.prototype.abort;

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

      var binaryLen = getBinaryBufferByteLength(body);
      var isBlobOrFile = (typeof File !== 'undefined' && body instanceof File) ||
        (typeof Blob !== 'undefined' && body instanceof Blob);
      var isFormData = typeof FormData !== 'undefined' && body instanceof FormData;
      var isMegaUrl = isMegaUserStorageUrl(absUrl);
      var rawBodyLen = binaryLen >= 0 ? binaryLen : (isBlobOrFile ? (body.size || 0) : 0);
      var hasExplicitBinaryWithPicked = (binaryLen >= BINARY_OBSERVE_MIN_BYTES ||
        (isBlobOrFile && rawBodyLen >= BINARY_OBSERVE_MIN_BYTES)) &&
        (method === 'POST' || method === 'PUT') &&
        !!getFreshOsPickedFile();

      var shouldInspect = isFormData || isBlobOrFile || binaryLen >= 0 || isMegaUrl;

      if (!shouldInspect || isIgnoredTelemetryOrSearchUrl(absUrl)) {
        return Reflect.apply(origXhrSend, xhr, arguments);
      }

      // MODE B: Observed Native XHR for ALL POST/PUT/PATCH binary, TUS, presigned & file streams
      // (Mega.nz *.userstorage.mega.co.nz/ul/..., SpaceByte, Proton Drive, S3/R2/GCS/B2, TUS PATCH, etc.).
      // Streams directly via Chromium with live upload.onprogress deltas into PutAirBridge -> Rust/C++20
      // without blocking or altering the site's native request/response.
      var obs = inspectObservedUploadBody(body, headersMap, absUrl, method, isMegaUrl ? Math.max(rawBodyLen, 1) : 0);
      if (obs && (shouldUseObservedNativeMode(absUrl, method, headersMap) ||
                  obs.isMegaUrl || isMegaUrl || hasExplicitBinaryWithPicked ||
                  obs.isChunked || obs.bodySize >= SMALL_TEXT_SKIP_BYTES ||
                  isCloudStorageUploadUrl(absUrl) || hasFreshPickedFile() ||
                  !canHandOff(absUrl, !!xhr.withCredentials))) {
        obs.absUrl = absUrl;
        var lastReportedLoaded = 0;
        var lastProgressPushMs = 0;
        var finalized = false;

        logUploadDebugOnce(
          bridge,
          'xhr_' + obs.sessionKey,
          'js_upload_seen|XHR|' + method + '|' + absUrl.slice(0, 140) + '|' + obs.bodySize
        );
        markChunkStarted(obs.sessionKey, true);
        reportExternalProgressSafe(bridge, obs, 0, false, false);

        if (xhr.upload && typeof xhr.upload.addEventListener === 'function') {
          xhr.upload.addEventListener('progress', function (ev) {
            if (finalized) return;
            try {
              var loaded = Math.max(0, Number(ev && ev.loaded) || 0);
              // Queued bytes are not received yet: only the reply may take a request past 99%.
              if (obs.bodySize > 0) loaded = Math.min(loaded, obs.bodySize - Math.ceil(obs.bodySize / 100));
              var delta = loaded - lastReportedLoaded;
              var nowMs = Date.now();
              if (delta > 0 && (delta >= 32768 || (nowMs - lastProgressPushMs) >= 100 || (ev.total && loaded >= ev.total))) {
                lastReportedLoaded = loaded;
                lastProgressPushMs = nowMs;
                reportExternalProgressSafe(bridge, obs, delta, false, false);
              }
            } catch (e) {}
          });
        }

        xhr.addEventListener('load', function () {
          if (finalized) return;
          finalized = true;
          try {
            var ok = xhr.status >= 200 && xhr.status < 300;
            var remaining = Math.max(0, obs.bodySize - lastReportedLoaded);
            if (ok) {
              var respIsMegaDone = false;
              if (obs.isMegaUrl) {
                try {
                  if (!xhr.responseType || xhr.responseType === 'text') {
                    respIsMegaDone = isMegaFinalHandleResponse(xhr.responseText);
                  } else if (xhr.responseType === 'arraybuffer' && xhr.response &&
                             xhr.response.byteLength >= 20 && xhr.response.byteLength <= 128) {
                    var bytes = new Uint8Array(xhr.response);
                    var ascii = '';
                    for (var bi = 0; bi < bytes.length; bi++) {
                      ascii += String.fromCharCode(bytes[bi]);
                    }
                    respIsMegaDone = isMegaFinalHandleResponse(ascii);
                  }
                } catch (e) {}
              }
              var isDone = obs.isSingleShot || respIsMegaDone;
              reportExternalProgressSafe(bridge, obs, remaining, isDone, false);
              markChunkFinished(obs.sessionKey, true, isDone);
              if (isDone) {
                clearPickedFileState();
              }
            } else {
              reportExternalProgressSafe(bridge, obs, 0, false, true);
              markChunkFinished(obs.sessionKey, true, true);
              clearPickedFileState();
            }
          } catch (e) {
            markChunkFinished(obs.sessionKey, true, false);
          }
        });

        xhr.addEventListener('error', function () {
          if (finalized) return;
          finalized = true;
          reportExternalProgressSafe(bridge, obs, 0, false, true);
          markChunkFinished(obs.sessionKey, true, true);
          clearPickedFileState();
        });

        xhr.addEventListener('abort', function () {
          if (finalized) return;
          finalized = true;
          reportExternalProgressSafe(bridge, obs, 0, false, true);
          markChunkFinished(obs.sessionKey, true, true);
          clearPickedFileState();
        });

        return Reflect.apply(origXhrSend, xhr, arguments);
      }

      // MODE A fallback: Full Rust Native Handoff for small non-observed XHR uploads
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
        var started = startNativeUpload(absUrl, !!xhr.withCredentials, payload);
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
  // 6. window.fetch Interception (Fetch-via-Internal-XHR real-time upload.onprogress
  //    with genuine Response + full headers, falling back seamlessly to origFetch)
  // ---------------------------------------------------------------------------
  var FORBIDDEN_XHR_HEADERS = {
    'accept-charset': true,
    'accept-encoding': true,
    'access-control-request-headers': true,
    'access-control-request-method': true,
    'connection': true,
    'content-length': true,
    'cookie': true,
    'cookie2': true,
    'date': true,
    'dnt': true,
    'expect': true,
    'host': true,
    'keep-alive': true,
    'origin': true,
    'referer': true,
    'te': true,
    'trailer': true,
    'transfer-encoding': true,
    'upgrade': true,
    'user-agent': true,
    'via': true
  };

  function isForbiddenXhrHeader(nameLower) {
    if (!nameLower) return true;
    if (FORBIDDEN_XHR_HEADERS[nameLower]) return true;
    if (nameLower.indexOf('sec-') === 0 || nameLower.indexOf('proxy-') === 0) return true;
    return false;
  }

  function isSameOriginUrl(absUrl) {
    try {
      return new URL(absUrl).origin === window.location.origin;
    } catch (e) {
      return false;
    }
  }

  function parseXhrResponseHeaders(rawHeaderString) {
    var headers = new Headers();
    if (!rawHeaderString || typeof rawHeaderString !== 'string') return headers;
    var lines = rawHeaderString.split(/\r?\n/);
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      if (!line) continue;
      var colonIdx = line.indexOf(':');
      if (colonIdx <= 0) continue;
      var key = line.slice(0, colonIdx).trim();
      var val = line.slice(colonIdx + 1).trim();
      if (key) {
        try { headers.append(key, val); } catch (e) {}
      }
    }
    return headers;
  }

  function decodeSmallArrayBufferUtf8(ab) {
    if (!ab || !(ab instanceof ArrayBuffer) || ab.byteLength === 0 || ab.byteLength > 512) return '';
    try {
      if (typeof TextDecoder === 'function') {
        return new TextDecoder('utf-8').decode(ab);
      }
      var bytes = new Uint8Array(ab);
      var str = '';
      for (var i = 0; i < bytes.length; i++) str += String.fromCharCode(bytes[i]);
      return str;
    } catch (e) {
      return '';
    }
  }

  function executeObservedOrigFetch(origFetchFn, thisArg, fetchArgs, obs, bridge) {
    logUploadDebugOnce(
      bridge,
      'fetch_orig_' + obs.sessionKey,
      'js_upload_seen|' + (obs.method || 'POST') + '|' + obs.absUrl.slice(0, 140) + '|' + obs.bodySize
    );
    markChunkStarted(obs.sessionKey, true);
    reportExternalProgressSafe(bridge, obs, 0, false, false);
    return Reflect.apply(origFetchFn, thisArg, fetchArgs).then(function (resp) {
      if (resp && resp.ok) {
        if (obs.isMegaUrl) {
          try {
            resp.clone().text().then(function (txt) {
              var megaDone = isMegaFinalHandleResponse(txt);
              reportExternalProgressSafe(bridge, obs, obs.bodySize, megaDone, false);
              markChunkFinished(obs.sessionKey, true, megaDone);
              if (megaDone) clearPickedFileState();
            }).catch(function () {
              reportExternalProgressSafe(bridge, obs, obs.bodySize, false, false);
              markChunkFinished(obs.sessionKey, true, false);
            });
          } catch (e) {
            reportExternalProgressSafe(bridge, obs, obs.bodySize, false, false);
            markChunkFinished(obs.sessionKey, true, false);
          }
        } else {
          reportExternalProgressSafe(bridge, obs, obs.bodySize, obs.isSingleShot, false);
          markChunkFinished(obs.sessionKey, true, obs.isSingleShot);
          if (obs.isSingleShot) clearPickedFileState();
        }
      } else {
        reportExternalProgressSafe(bridge, obs, 0, false, true);
        markChunkFinished(obs.sessionKey, true, true);
        clearPickedFileState();
      }
      return resp;
    }, function (err) {
      reportExternalProgressSafe(bridge, obs, 0, false, true);
      markChunkFinished(obs.sessionKey, true, true);
      clearPickedFileState();
      throw err;
    });
  }

  function executeObservedFetchViaXhr(absUrl, method, headersMap, body, init, obs, bridge, origFetchFn, thisArg, fetchArgs) {
    if (!origXhrOpen || !origXhrSetHeader || !origXhrSend || !origXhrAbort || typeof XMLHttpRequest !== 'function') {
      return executeObservedOrigFetch(origFetchFn, thisArg, fetchArgs, obs, bridge);
    }

    var signal = init && init.signal ? init.signal : null;
    if (signal && signal.aborted) {
      return Promise.reject(new DOMException('The user aborted a request.', 'AbortError'));
    }

    var xhr = null;
    var isFormDataBody = typeof FormData !== 'undefined' && body instanceof FormData;
    var credentials = (init && init.credentials) || (obs && obs.credentials) || 'same-origin';

    try {
      xhr = new XMLHttpRequest();
      Reflect.apply(origXhrOpen, xhr, [method, absUrl, true]);
      xhr.responseType = 'arraybuffer';
      xhr.withCredentials = (credentials === 'include');

      var headerKeys = Object.keys(headersMap || {});
      for (var i = 0; i < headerKeys.length; i++) {
        var hk = headerKeys[i];
        var hkLower = hk.toLowerCase();
        if (isForbiddenXhrHeader(hkLower)) continue;
        if (isFormDataBody && hkLower === 'content-type') continue;
        try {
          Reflect.apply(origXhrSetHeader, xhr, [hk, headersMap[hk]]);
        } catch (hdrErr) {}
      }
    } catch (setupErr) {
      return executeObservedOrigFetch(origFetchFn, thisArg, fetchArgs, obs, bridge);
    }

    return new Promise(function (resolve, reject) {
      var lastReportedLoaded = 0;
      var lastProgressPushMs = 0;
      var finalized = false;

      function onAbortSignal() {
        try { Reflect.apply(origXhrAbort, xhr, []); } catch (e) {}
      }
      if (signal && typeof signal.addEventListener === 'function') {
        signal.addEventListener('abort', onAbortSignal, { once: true });
      }
      function cleanupSignal() {
        if (signal && typeof signal.removeEventListener === 'function') {
          try { signal.removeEventListener('abort', onAbortSignal); } catch (e) {}
        }
      }

      logUploadDebugOnce(
        bridge,
        'fetch_xhr_' + obs.sessionKey,
        'js_upload_seen|' + method + '|' + absUrl.slice(0, 140) + '|' + obs.bodySize
      );
      markChunkStarted(obs.sessionKey, true);
      reportExternalProgressSafe(bridge, obs, 0, false, false);

      if (xhr.upload && typeof xhr.upload.addEventListener === 'function') {
        xhr.upload.addEventListener('progress', function (ev) {
          if (finalized) return;
          try {
            var loaded = Math.max(0, Number(ev && ev.loaded) || 0);
            // Queued bytes are not received yet: only the reply may take a request past 99%.
            if (obs.bodySize > 0) loaded = Math.min(loaded, obs.bodySize - Math.ceil(obs.bodySize / 100));
            var delta = loaded - lastReportedLoaded;
            var nowMs = Date.now();
            if (delta > 0 && (delta >= 32768 || (nowMs - lastProgressPushMs) >= 100 || (ev.total && loaded >= ev.total))) {
              lastReportedLoaded = loaded;
              lastProgressPushMs = nowMs;
              reportExternalProgressSafe(bridge, obs, delta, false, false);
            }
          } catch (e) {}
        });
      }

      xhr.addEventListener('load', function () {
        if (finalized) return;
        finalized = true;
        cleanupSignal();
        try {
          var status = xhr.status || 200;
          var statusText = xhr.statusText || (status >= 200 && status < 300 ? 'OK' : '');
          var ok = status >= 200 && status < 300;
          var respHeaders = parseXhrResponseHeaders(xhr.getAllResponseHeaders());
          var remaining = Math.max(0, obs.bodySize - lastReportedLoaded);

          if (ok) {
            var respIsMegaDone = false;
            if (obs.isMegaUrl) {
              respIsMegaDone = isMegaFinalHandleResponse(decodeSmallArrayBufferUtf8(xhr.response));
            }
            var isDone = obs.isSingleShot || respIsMegaDone;
            reportExternalProgressSafe(bridge, obs, remaining, isDone, false);
            markChunkFinished(obs.sessionKey, true, isDone);
            if (isDone) clearPickedFileState();
          } else {
            reportExternalProgressSafe(bridge, obs, 0, false, true);
            markChunkFinished(obs.sessionKey, true, true);
            clearPickedFileState();
          }

          var bodyInit = (status === 204 || status === 205 || status === 304) ? null : xhr.response;
          var response = new Response(bodyInit, {
            status: status,
            statusText: statusText,
            headers: respHeaders
          });
          resolve(response);
        } catch (respErr) {
          reject(respErr);
        }
      });

      xhr.addEventListener('error', function () {
        if (finalized) return;
        finalized = true;
        cleanupSignal();
        reportExternalProgressSafe(bridge, obs, 0, false, true);
        markChunkFinished(obs.sessionKey, true, true);
        clearPickedFileState();
        reject(new TypeError('Failed to fetch'));
      });

      xhr.addEventListener('timeout', function () {
        if (finalized) return;
        finalized = true;
        cleanupSignal();
        reportExternalProgressSafe(bridge, obs, 0, false, true);
        markChunkFinished(obs.sessionKey, true, true);
        clearPickedFileState();
        reject(new TypeError('Failed to fetch'));
      });

      xhr.addEventListener('abort', function () {
        if (finalized) return;
        finalized = true;
        cleanupSignal();
        reportExternalProgressSafe(bridge, obs, 0, false, true);
        markChunkFinished(obs.sessionKey, true, true);
        clearPickedFileState();
        reject(new DOMException('The user aborted a request.', 'AbortError'));
      });

      try {
        Reflect.apply(origXhrSend, xhr, [body]);
      } catch (sendErr) {
        if (!finalized) {
          finalized = true;
          cleanupSignal();
          markChunkFinished(obs.sessionKey, true, false);
          executeObservedOrigFetch(origFetchFn, thisArg, fetchArgs, obs, bridge).then(resolve, reject);
        }
      }
    });
  }

  var origFetch = window.fetch;
  if (typeof origFetch === 'function') {
    defineSafeMethod(window, 'fetch', function fetch(input, init) {
      var bridge = getBridge();
      if (!bridge) return Reflect.apply(origFetch, this, arguments);

      var isRequestInput = typeof Request !== 'undefined' && input instanceof Request;
      var isUrlInput = typeof URL !== 'undefined' && input instanceof URL;
      var rawUrl = typeof input === 'string'
        ? input
        : (isUrlInput
            ? input.href
            : (input && typeof input.url === 'string' ? input.url : ''));
      var absUrl = resolveAbsoluteUrl(rawUrl);
      var method = (
        (init && init.method) ||
        (isRequestInput ? input.method : (input && input.method)) ||
        'GET'
      ).toUpperCase();

      if (!isHttpUrl(absUrl) || !isUploadMethod(method) ||
          isIgnoredTelemetryOrSearchUrl(absUrl) || isThumbnailOrPreviewUrl(absUrl)) {
        return Reflect.apply(origFetch, this, arguments);
      }

      var mergedHeaders = normalizeHeaders(input && input.headers);
      var initHeaders = normalizeHeaders(init && init.headers);
      Object.keys(initHeaders).forEach(function (k) { mergedHeaders[k] = initHeaders[k]; });

      var body = init && init.body !== undefined ? init.body : null;
      var fetchMode = (init && init.mode) || (isRequestInput ? input.mode : (input && input.mode)) || '';
      var fetchCreds = (init && init.credentials) || (isRequestInput ? input.credentials : (input && input.credentials)) || 'same-origin';
      var effectiveInit = init || (isRequestInput ? { credentials: fetchCreds, signal: input.signal } : null);

      // Universal Fetch-via-XHR real-time upload streaming for ALL binary/file/TUS POST/PUT/PATCH
      // uploads (File, Blob, FormData with File/Blob, ArrayBuffer, ArrayBufferView).
      // For Mega userstorage, observe directly via origFetch so request/response remain 100% native.
      if (body && !(typeof ReadableStream !== 'undefined' && body instanceof ReadableStream)) {
        var isMegaFetch = isMegaUserStorageUrl(absUrl);
        var binFetchLen = getBinaryBufferByteLength(body);
        var obsFetch = inspectObservedUploadBody(body, mergedHeaders, absUrl, method, isMegaFetch ? Math.max(binFetchLen, 1) : 0);
        if (obsFetch) {
          obsFetch.absUrl = absUrl;
          obsFetch.credentials = fetchCreds;
          var canUseXhr = !isMegaFetch &&
            fetchMode !== 'no-cors' &&
            !(fetchCreds === 'omit' && isSameOriginUrl(absUrl));
          if (canUseXhr) {
            return executeObservedFetchViaXhr(
              absUrl,
              method,
              mergedHeaders,
              body,
              effectiveInit,
              obsFetch,
              bridge,
              origFetch,
              this,
              arguments
            );
          }
          return executeObservedOrigFetch(origFetch, this, arguments, obsFetch, bridge);
        }
      }

      // Fix fetch(new Request(...)) blind spot when body lives inside the Request object:
      // Inspect Request headers (Content-Range, Upload-Offset, Tus-Resumable, Content-Length,
      // Content-Type) and always observe binary/TUS/PUT/PATCH/picked-file uploads.
      if (!body && isRequestInput) {
        var ct = getHeaderCaseInsensitive(mergedHeaders, 'content-type').toLowerCase();
        var hasTusOrRangeReq = hasChunkedHeaders(mergedHeaders) || ct.indexOf('offset+octet-stream') >= 0;
        if (!hasTusOrRangeReq && isSmallAuthOrApiEndpoint(absUrl, mergedHeaders)) {
          return Reflect.apply(origFetch, this, arguments);
        }
        var cl = parseInt(getHeaderCaseInsensitive(mergedHeaders, 'content-length') || '0', 10) || 0;
        var isCandidateReq = hasTusOrRangeReq ||
          method === 'PUT' ||
          method === 'PATCH' ||
          cl >= SMALL_TEXT_SKIP_BYTES ||
          ct.indexOf('octet-stream') >= 0 ||
          ct.indexOf('multipart/') >= 0 ||
          isCloudStorageUploadUrl(absUrl) ||
          hasFreshPickedFile();
        if (isCandidateReq) {
          var pfReq = getFreshOsPickedFile();
          var rangeReq = detectContentRangeOrTusTotal(mergedHeaders);
          var rangeSpan = (rangeReq && rangeReq.end >= rangeReq.start && rangeReq.end > 0)
            ? (rangeReq.end - rangeReq.start + 1)
            : 0;
          var reqCl = cl > 0 ? cl : (rangeSpan > 0 ? rangeSpan : (pfReq ? (pfReq.size || 0) : 0));
          if ((reqCl > 0 || hasTusOrRangeReq) &&
              !isAuxiliaryThumbnailOrMetadataRequest(absUrl, mergedHeaders, reqCl, ct, '', true, false)) {
            var obsReq = inspectObservedUploadBody(null, mergedHeaders, absUrl, method, Math.max(reqCl, 1));
            if (obsReq) {
              var selSz = Math.max(
                obsReq.expectedTotalBytes || 0,
                rangeReq ? (rangeReq.total || 0) : 0,
                pfReq ? (pfReq.size || 0) : 0,
                reqCl
              );
              obsReq.absUrl = absUrl;
              obsReq.method = method;
              obsReq.bodySize = reqCl;
              obsReq.expectedTotalBytes = selSz;
              obsReq.isChunked = obsReq.isMegaUrl || hasTusOrRangeReq || method === 'PATCH' ||
                isChunkedEndpointUrl(absUrl) || (selSz > 0 && reqCl > 0 && reqCl < Math.floor(selSz * 0.95));
              obsReq.isSingleShot = !obsReq.isChunked;
              return executeObservedOrigFetch(origFetch, this, arguments, obsReq, bridge);
            }
          }
        }
        return Reflect.apply(origFetch, this, arguments);
      }

      if (!body) return Reflect.apply(origFetch, this, arguments);

      // ReadableStream body support: stream directly via origFetch while reporting start & completion
      if (typeof ReadableStream !== 'undefined' && body instanceof ReadableStream) {
        var streamCt = getHeaderCaseInsensitive(mergedHeaders, 'content-type') || 'application/octet-stream';
        var hasTusOrRangeStream = hasChunkedHeaders(mergedHeaders) || streamCt.toLowerCase().indexOf('offset+octet-stream') >= 0;
        if (!hasTusOrRangeStream && isSmallAuthOrApiEndpoint(absUrl, mergedHeaders)) {
          return Reflect.apply(origFetch, this, arguments);
        }
        var streamCl = parseInt(getHeaderCaseInsensitive(mergedHeaders, 'content-length') || '0', 10) || 0;
        var pfStream = getFreshOsPickedFile();
        var estStreamSize = streamCl > 0 ? streamCl : (pfStream ? (pfStream.size || 0) : 0);
        if ((estStreamSize > 0 || hasTusOrRangeStream) &&
            !isAuxiliaryThumbnailOrMetadataRequest(absUrl, mergedHeaders, estStreamSize, streamCt, '', true, false)) {
          var obsStream = inspectObservedUploadBody(null, mergedHeaders, absUrl, method, Math.max(estStreamSize, 1));
          if (obsStream) {
            var selStreamSz = Math.max(obsStream.expectedTotalBytes || 0, pfStream ? (pfStream.size || 0) : 0, estStreamSize);
            obsStream.absUrl = absUrl;
            obsStream.method = method;
            obsStream.bodySize = estStreamSize;
            obsStream.expectedTotalBytes = selStreamSz;
            obsStream.isChunked = obsStream.isMegaUrl || hasTusOrRangeStream || method === 'PATCH' ||
              isChunkedEndpointUrl(absUrl) || (selStreamSz > 0 && estStreamSize > 0 && estStreamSize < Math.floor(selStreamSz * 0.95));
            obsStream.isSingleShot = !obsStream.isChunked;
            return executeObservedOrigFetch(origFetch, this, arguments, obsStream, bridge);
          }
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
        var started = startNativeUpload(absUrl, !!((init && init.credentials) === 'include' || (input && input.credentials) === 'include'), payload);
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
