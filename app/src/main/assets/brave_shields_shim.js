(function () {
  'use strict';
  if (window.__putAirBraveShieldsInstalled) return;
  window.__putAirBraveShieldsInstalled = true;

  // IMPORTANT: Never delete, freeze, or wrap modern platform APIs required by
  // encrypted cloud storage & PWAs (Proton Drive, Mega, Google Drive):
  //   window.crypto.subtle, indexedDB, Worker, SharedWorker, navigator.serviceWorker,
  //   WebAssembly, ReadableStream, WritableStream, TransformStream,
  //   FileSystemHandle, navigator.storage.

  // 1. Align navigator.userAgentData with the stripped Chrome Mobile / Desktop User-Agent
  //    so strict browser-support checks never observe an "Android WebView" brand.
  try {
    var ua = String(navigator.userAgent || '');
    var chromeMatch = /Chrome\/(\d+)(?:\.(\d+\.\d+\.\d+))?/.exec(ua);
    var major = chromeMatch ? chromeMatch[1] : '135';
    var fullVersion = chromeMatch
      ? (chromeMatch[2] ? (chromeMatch[1] + '.' + chromeMatch[2]) : (chromeMatch[1] + '.0.0.0'))
      : (major + '.0.0.0');
    var isDesktop = /\bX11;\s*Linux\s*x86_64\b/i.test(ua) || !/\bMobile\b/i.test(ua);
    var platformName = isDesktop ? 'Linux' : 'Android';
    var platformVersion = isDesktop ? '6.6.0' : '15.0.0';
    var androidVerMatch = /Android\s+([0-9]+(?:\.[0-9]+)*)/i.exec(ua);
    if (!isDesktop && androidVerMatch && androidVerMatch[1]) {
      platformVersion = androidVerMatch[1];
    }

    var cleanBrands = [
      { brand: 'Chromium', version: major },
      { brand: 'Google Chrome', version: major },
      { brand: 'Not-A.Brand', version: '99' }
    ];
    var cleanFullVersionList = [
      { brand: 'Chromium', version: fullVersion },
      { brand: 'Google Chrome', version: fullVersion },
      { brand: 'Not-A.Brand', version: '99.0.0.0' }
    ];

    var existingUaData = navigator.userAgentData;
    var hasWebViewBrand = false;
    if (existingUaData && Array.isArray(existingUaData.brands)) {
      for (var i = 0; i < existingUaData.brands.length; i++) {
        var b = existingUaData.brands[i] && existingUaData.brands[i].brand;
        if (typeof b === 'string' && /webview/i.test(b)) {
          hasWebViewBrand = true;
          break;
        }
      }
    }

    if (!existingUaData || hasWebViewBrand) {
      var uaDataShim = {
        brands: cleanBrands.slice(),
        mobile: !isDesktop,
        platform: platformName,
        toJSON: function () {
          return {
            brands: cleanBrands.slice(),
            mobile: !isDesktop,
            platform: platformName
          };
        },
        getHighEntropyValues: function (hints) {
          var requested = Array.isArray(hints) ? hints : [];
          var result = {
            brands: cleanBrands.slice(),
            mobile: !isDesktop,
            platform: platformName
          };
          for (var h = 0; h < requested.length; h++) {
            var key = requested[h];
            if (key === 'architecture') result.architecture = isDesktop ? 'x86' : 'arm';
            else if (key === 'bitness') result.bitness = '64';
            else if (key === 'formFactors') result.formFactors = [isDesktop ? 'Desktop' : 'Mobile'];
            else if (key === 'fullVersionList') result.fullVersionList = cleanFullVersionList.slice();
            else if (key === 'model') result.model = '';
            else if (key === 'platformVersion') result.platformVersion = platformVersion;
            else if (key === 'uaFullVersion') result.uaFullVersion = fullVersion;
            else if (key === 'wow64') result.wow64 = false;
          }
          return Promise.resolve(result);
        }
      };

      Object.defineProperty(navigator, 'userAgentData', {
        configurable: true,
        enumerable: true,
        get: function () { return uaDataShim; }
      });
    }
  } catch (e) {}

  // 2. Deterministic session-scoped PRNG seed for lightweight fingerprint farbling
  var seed = (Math.floor(Math.random() * 0x7fffffff) ^ Date.now()) >>> 0;
  function nextNoise() {
    seed = (seed * 1664525 + 1013904223) >>> 0;
    return ((seed & 0xff) / 255.0 - 0.5) * 0.0001;
  }

  // 3. Canvas 2D Fingerprint Farbling (subtle 1-LSB perturbation, preserves prototype & integrity)
  try {
    if (typeof HTMLCanvasElement !== 'undefined' && typeof CanvasRenderingContext2D !== 'undefined') {
      var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
      var origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
      var farbleDelta = (seed % 3) - 1;

      Object.defineProperty(CanvasRenderingContext2D.prototype, 'getImageData', {
        configurable: true,
        writable: true,
        value: function getImageData() {
          var img = Reflect.apply(origGetImageData, this, arguments);
          try {
            if (img && img.data && img.data.length >= 4 && farbleDelta !== 0) {
              img.data[0] = Math.max(0, Math.min(255, img.data[0] + farbleDelta));
            }
          } catch (err) {}
          return img;
        }
      });

      Object.defineProperty(HTMLCanvasElement.prototype, 'toDataURL', {
        configurable: true,
        writable: true,
        value: function toDataURL() {
          try {
            var ctx = this.getContext && this.getContext('2d');
            if (ctx && this.width > 0 && this.height > 0) {
              var px = Reflect.apply(origGetImageData, ctx, [0, 0, 1, 1]);
              px.data[0] = Math.max(0, Math.min(255, px.data[0] + farbleDelta));
              ctx.putImageData(px, 0, 0);
            }
          } catch (err) {}
          return Reflect.apply(origToDataURL, this, arguments);
        }
      });
    }
  } catch (e) {}

  // 4. AudioContext Fingerprint Farbling
  try {
    if (typeof AudioBuffer !== 'undefined' && AudioBuffer.prototype && AudioBuffer.prototype.getChannelData) {
      var origGetChannelData = AudioBuffer.prototype.getChannelData;
      Object.defineProperty(AudioBuffer.prototype, 'getChannelData', {
        configurable: true,
        writable: true,
        value: function getChannelData() {
          var data = Reflect.apply(origGetChannelData, this, arguments);
          try {
            if (data && data.length > 0) {
              data[0] = data[0] + nextNoise();
            }
          } catch (err) {}
          return data;
        }
      });
    }
  } catch (e) {}

  // 5. Cosmetic CSS & Scriptlet Injector API invoked by WebViewHolder
  Object.defineProperty(window, '__putAirApplyCosmetics', {
    configurable: true,
    writable: true,
    enumerable: false,
    value: function (selectorsArray, scriptletCode) {
      try {
        if (Array.isArray(selectorsArray) && selectorsArray.length > 0) {
          var styleId = '__putair_brave_cosmetic_style';
          var styleEl = document.getElementById(styleId);
          if (!styleEl) {
            styleEl = document.createElement('style');
            styleEl.id = styleId;
            (document.head || document.documentElement).appendChild(styleEl);
          }
          styleEl.textContent = selectorsArray.join(',\n') + ' { display: none !important; visibility: hidden !important; }';
        }
        if (typeof scriptletCode === 'string' && scriptletCode.trim().length > 0) {
          var s = document.createElement('script');
          s.textContent = scriptletCode;
          (document.head || document.documentElement).appendChild(s);
          s.remove();
        }
      } catch (e) {}
    }
  });
})();
