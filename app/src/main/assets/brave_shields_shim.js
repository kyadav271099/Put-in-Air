(function () {
  'use strict';
  if (window.__putAirBraveShieldsInstalled) return;
  window.__putAirBraveShieldsInstalled = true;

  // Deterministic session-scoped PRNG seed for farbling (canvas / audio / WebGL)
  var seed = (Math.floor(Math.random() * 0x7fffffff) ^ Date.now()) >>> 0;
  function nextNoise() {
    seed = (seed * 1664525 + 1013904223) >>> 0;
    return ((seed & 0xff) / 255.0 - 0.5) * 0.0001;
  }

  // 1. Fingerprint Protection: Clamp hardwareConcurrency & deviceMemory
  try {
    Object.defineProperty(navigator, 'hardwareConcurrency', {
      configurable: true,
      get: function () { return 4; }
    });
  } catch (e) {}

  try {
    if ('deviceMemory' in navigator) {
      Object.defineProperty(navigator, 'deviceMemory', {
        configurable: true,
        get: function () { return 4; }
      });
    }
  } catch (e) {}

  // 2. Canvas 2D Fingerprint Farbling (subtle 1-LSB perturbation per session)
  try {
    var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
    var origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
    var farbleDelta = (seed % 3) - 1;

    CanvasRenderingContext2D.prototype.getImageData = function (sx, sy, sw, sh) {
      var img = origGetImageData.apply(this, arguments);
      try {
        if (img && img.data && img.data.length >= 4 && farbleDelta !== 0) {
          img.data[0] = Math.max(0, Math.min(255, img.data[0] + farbleDelta));
        }
      } catch (err) {}
      return img;
    };

    HTMLCanvasElement.prototype.toDataURL = function () {
      try {
        var ctx = this.getContext && this.getContext('2d');
        if (ctx && this.width > 0 && this.height > 0) {
          var px = origGetImageData.call(ctx, 0, 0, 1, 1);
          px.data[0] = Math.max(0, Math.min(255, px.data[0] + farbleDelta));
          ctx.putImageData(px, 0, 0);
        }
      } catch (err) {}
      return origToDataURL.apply(this, arguments);
    };
  } catch (e) {}

  // 3. WebGL Renderer / Vendor Farbling
  try {
    if (typeof WebGLRenderingContext !== 'undefined') {
      var origGetParam = WebGLRenderingContext.prototype.getParameter;
      WebGLRenderingContext.prototype.getParameter = function (param) {
        if (param === 37445) return 'Google Inc. (Android)';
        if (param === 37446) return 'ANGLE (Android, OpenGL ES 3.0)';
        return origGetParam.apply(this, arguments);
      };
    }
  } catch (e) {}

  // 4. AudioContext Fingerprint Farbling
  try {
    if (typeof AudioBuffer !== 'undefined' && AudioBuffer.prototype.getChannelData) {
      var origGetChannelData = AudioBuffer.prototype.getChannelData;
      AudioBuffer.prototype.getChannelData = function (channel) {
        var data = origGetChannelData.apply(this, arguments);
        try {
          if (data && data.length > 0) {
            data[0] = data[0] + nextNoise();
          }
        } catch (err) {}
        return data;
      };
    }
  } catch (e) {}

  // 5. Cosmetic CSS & Scriptlet Injector API invoked by BraveShieldsManager
  window.__putAirApplyCosmetics = function (selectorsArray, scriptletCode) {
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
  };
})();
