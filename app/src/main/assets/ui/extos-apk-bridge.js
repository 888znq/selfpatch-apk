// extos-apk-bridge.js — 1:1 Chrome Extension API + Native Multi-WebView Pane Shim for EXT OS APK
(function () {
  'use strict';
  if (!window.NativeBridge) return; // Safe no-op if opened in normal desktop Chrome

  var B = window.NativeBridge;
  var BASE_URL = 'https://appassets.androidplatform.net/assets/ui/';
  var PANE_ID_TO_KEY = {
    viewTop: 'top',
    viewBottom: 'bottom',
    viewThird: 'third',
    viewFourth: 'fourth',
    viewFifth: 'fifth',
    viewSixth: 'sixth'
  };
  var KEY_TO_PANE_ID = {
    top: 'viewTop',
    bottom: 'viewBottom',
    third: 'viewThird',
    fourth: 'viewFourth',
    fifth: 'viewFifth',
    sixth: 'viewSixth'
  };

  // ── 1. Full chrome.* API shim ──
  var storagePrefix = 'extos:chromeStorage:';
  var msgListeners = [];
  var version = '1.9.8';
  try {
    var st = JSON.parse(B.getStatusJson());
    if (st && st.versionName) version = st.versionName;
  } catch (e) {}

  window.chrome = window.chrome || {};
  window.chrome.runtime = {
    id: 'extos-apk',
    lastError: null,
    getURL: function (path) {
      return BASE_URL + String(path || '').replace(/^\/+/, '');
    },
    getManifest: function () {
      return { manifest_version: 3, name: 'EXT OS', version: version };
    },
    reload: function () {
      try { B.reloadApp(); } catch (e) { window.location.reload(); }
    },
    onMessage: {
      addListener: function (fn) { if (typeof fn === 'function') msgListeners.push(fn); },
      removeListener: function (fn) {
        var i = msgListeners.indexOf(fn);
        if (i >= 0) msgListeners.splice(i, 1);
      }
    },
    sendMessage: function (msg, cb) {
      window.chrome.runtime.lastError = null;
      var reply = { ok: true };
      try {
        if (msg && msg.type === 'RELOAD_APP') {
          if (typeof cb === 'function') cb({ ok: true });
          setTimeout(function () { B.reloadApp(); }, 100);
          return;
        }
        if (msg && msg.type === 'FIX_PO_COOKIES') {
          var n = B.fixPoCookies ? B.fixPoCookies() : 0;
          reply = { ok: true, updated: n };
        } else if (msg && msg.type === 'GET_PO_SESSION') {
          var val = B.getPoSession ? B.getPoSession(msg.url || 'https://po.trade/') : '';
          reply = { ok: true, ci_session: val || '' };
        }
      } catch (e) {
        reply = { ok: false };
      }
      if (typeof cb === 'function') setTimeout(function () { cb(reply); }, 0);
    }
  };

  window.chrome.declarativeNetRequest = {
    updateSessionRules: function () { return Promise.resolve(); },
    getSessionRules: function () { return Promise.resolve([]); }
  };

  window.chrome.tabs = {
    getCurrent: function (cb) {
      var tab = { id: 1, url: window.location.href };
      if (typeof cb === 'function') { cb(tab); return; }
      return Promise.resolve(tab);
    },
    create: function (opts, cb) {
      var u = (opts && opts.url) || '';
      if (u === 'chrome://downloads/' || u === 'chrome://downloads') {
        if (B.openDownloads) B.openDownloads();
      } else if (u && B.openExternalUrl) {
        B.openExternalUrl(u);
      }
      var res = { id: Date.now(), url: u };
      if (typeof cb === 'function') cb(res);
      return Promise.resolve(res);
    },
    captureVisibleTab: function (_winId, _opts, cb) {
      var fn = typeof _opts === 'function' ? _opts : cb;
      if (typeof fn === 'function') fn('');
      return Promise.resolve('');
    }
  };

  window.chrome.windows = {
    create: function (opts, cb) {
      var u = (opts && opts.url) || '';
      if (u && B.openExternalUrl) B.openExternalUrl(u);
      var w = { id: Date.now() };
      if (typeof cb === 'function') cb(w);
      return Promise.resolve(w);
    },
    update: function (id, _opts, cb) {
      var w = { id: id };
      if (typeof cb === 'function') cb(w);
      return Promise.resolve(w);
    }
  };

  window.chrome.cookies = {
    getAll: function (details) {
      try {
        var raw = B.getCookiesJson ? B.getCookiesJson(JSON.stringify(details || {})) : '[]';
        return Promise.resolve(JSON.parse(raw || '[]'));
      } catch (e) {
        return Promise.resolve([]);
      }
    },
    set: function (details) {
      try {
        if (B.setCookieJson) B.setCookieJson(JSON.stringify(details || {}));
        return Promise.resolve(details || null);
      } catch (e) {
        return Promise.resolve(null);
      }
    },
    remove: function (details) {
      try {
        if (B.removeCookieJson) B.removeCookieJson(JSON.stringify(details || {}));
        return Promise.resolve(details || null);
      } catch (e) {
        return Promise.resolve(null);
      }
    }
  };

  window.chrome.storage = {
    local: {
      get: function (keys, cb) {
        var out = {};
        var list = Array.isArray(keys) ? keys : (typeof keys === 'string' ? [keys] : Object.keys(keys || {}));
        list.forEach(function (k) {
          try {
            var v = localStorage.getItem(storagePrefix + k);
            if (v !== null) out[k] = JSON.parse(v);
            else if (keys && typeof keys === 'object' && !Array.isArray(keys) && k in keys) out[k] = keys[k];
          } catch (e) {}
        });
        if (typeof cb === 'function') cb(out);
        return Promise.resolve(out);
      },
      set: function (obj, cb) {
        Object.keys(obj || {}).forEach(function (k) {
          try { localStorage.setItem(storagePrefix + k, JSON.stringify(obj[k])); } catch (e) {}
        });
        if (typeof cb === 'function') cb();
        return Promise.resolve();
      }
    }
  };

  // Clipboard via NativeBridge (Android WebView restricts navigator.clipboard.readText)
  if (!navigator.clipboard) navigator.clipboard = {};
  var origWrite = navigator.clipboard.writeText && navigator.clipboard.writeText.bind(navigator.clipboard);
  navigator.clipboard.writeText = function (t) {
    try { B.copyText(String(t || '')); return Promise.resolve(); } catch (e) {}
    return origWrite ? origWrite(t) : Promise.reject(new Error('clipboard unavailable'));
  };
  navigator.clipboard.readText = function () {
    try { return Promise.resolve(B.readClipboard() || ''); } catch (e) { return Promise.resolve(''); }
  };

  // ── 2. Transparent Native WebView Proxy for the 6 EXTOS Panes ──
  var paneProxies = {};
  var paneUrls = {};

  function getPaneKey(el) {
    return el && el.id ? PANE_ID_TO_KEY[el.id] || null : null;
  }

  function isRealHttpUrl(u) {
    return /^https?:\/\//i.test(String(u || '').trim());
  }

  function makeProxyWindow(key) {
    if (paneProxies[key]) return paneProxies[key];
    paneProxies[key] = {
      __extosNativePane: key,
      postMessage: function (data) {
        try {
          if (data && data.splitViewNav) {
            B.navPane(key, String(data.splitViewNav));
            return;
          }
          B.postToPane(key, JSON.stringify(data));
        } catch (e) {}
      }
    };
    return paneProxies[key];
  }

  var srcDesc = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'src');
  var cwDesc = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'contentWindow');
  var origGetAttr = Element.prototype.getAttribute;
  var origSetAttr = Element.prototype.setAttribute;

  Object.defineProperty(HTMLIFrameElement.prototype, 'src', {
    configurable: true,
    enumerable: true,
    get: function () {
      var k = getPaneKey(this);
      if (k) return paneUrls[k] || 'about:blank';
      return srcDesc.get.call(this);
    },
    set: function (val) {
      var k = getPaneKey(this);
      if (k) {
        var u = String(val || 'about:blank').trim();
        if (u === 'chrome://downloads/' || u === 'chrome://downloads') {
          if (B.openDownloads) B.openDownloads();
          return;
        }
        paneUrls[k] = u;
        this.dataset.nativeSrc = u;
        try { B.loadPane(k, u); } catch (e) {}
        return;
      }
      return srcDesc.set.call(this, val);
    }
  });

  Object.defineProperty(HTMLIFrameElement.prototype, 'contentWindow', {
    configurable: true,
    enumerable: true,
    get: function () {
      var k = getPaneKey(this);
      if (k) return makeProxyWindow(k);
      return cwDesc.get.call(this);
    }
  });

  Element.prototype.getAttribute = function (name) {
    if (String(name).toLowerCase() === 'src') {
      var k = getPaneKey(this);
      if (k) return paneUrls[k] || '';
    }
    return origGetAttr.call(this, name);
  };

  Element.prototype.setAttribute = function (name, value) {
    if (String(name).toLowerCase() === 'src') {
      var k = getPaneKey(this);
      if (k) {
        this.src = value;
        return;
      }
    }
    return origSetAttr.call(this, name, value);
  };

  // Native Kotlin -> EXTOS shell message relay
  window.__extosReceiveFromPane = function (paneKey, msgJson, origin) {
    try {
      var data = JSON.parse(msgJson);
      var srcWin = makeProxyWindow(paneKey);
      var ev = new MessageEvent('message', {
        data: data,
        origin: origin || '*',
        
      });
      try{Object.defineProperty(ev,'source',{value:srcWin,enumerable:true,configurable:true});}catch(e1){} window.dispatchEvent(ev);
    } catch (e) {}
  };

  window.__extosPaneUrlChanged = function (paneKey, url, title) {
    paneUrls[paneKey] = url || '';
    var id = KEY_TO_PANE_ID[paneKey];
    var el = id ? document.getElementById(id) : null;
    if (el) {
      el.dataset.nativeSrc = url || '';
      try { el.dispatchEvent(new Event('load')); } catch (e) {}
    }
    try {
      var srcWin = makeProxyWindow(paneKey);
      var ev2 = new MessageEvent('message', {
        data: { splitViewReady: true, url: url, title: title || '' },
        origin: '*' }); try{Object.defineProperty(ev2,'source',{value:srcWin,enumerable:true,configurable:true});}catch(e2){} window.dispatchEvent(ev2);
    } catch (e) {}
  };

  // ── 3. Continuous Pane Layout + Overlay Occlusion Sync ──
  var GLOBAL_OVERLAY_SELECTORS = [
    '#cxPanel:not([hidden])',
    '#dev-log-panel:not([hidden])',
    '.bb-sugg:not([hidden])',
    '.type-peek:not([hidden])',
    '.tile-menu:not([hidden])',
    '.sp-pop:not([hidden])',
    '.bm-bubble:not([hidden])',
    '.bm-mgr:not([hidden])',
    '.bm-menu:not([hidden])',
    '.bm-dlg-back:not([hidden])',
    '.drop-hint:not([hidden])',
    '.usr-pop:not([hidden])',
    '.ctx-menu:not([hidden])',
    '.cr-menu-pop:not([hidden])',
    '.tab-search-pop:not([hidden])'
  ].join(',');

  function isElVisible(el) {
    if (!el || el.hidden) return false;
    var cs = getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) === 0) return false;
    var r = el.getBoundingClientRect();
    return r.width > 1 && r.height > 1;
  }

  function hasGlobalOverlay() {
    if (document.body && (document.body.classList.contains('dragging') || document.body.classList.contains('resizing'))) return true;
    var mgr = document.getElementById('mgr');
    if (mgr && isElVisible(mgr) && !mgr.closest('.pane')) return true;

    var nodes = document.querySelectorAll(GLOBAL_OVERLAY_SELECTORS);
    for (var i = 0; i < nodes.length; i++) {
      if (isElVisible(nodes[i])) return true;
    }

    // Catch dynamically created fixed modals/pickers (parts map, camera box, dialogs)
    if (document.body) {
      var kids = document.body.children;
      for (var j = 0; j < kids.length; j++) {
        var el = kids[j];
        if (!el || el.classList.contains('app') || el.id === 'mgr' || el.id === 'dev-toast' || el.id === 'trinityDiag' || el.classList.contains('th-toast')) continue;
        if (!isElVisible(el)) continue;
        var cs = getComputedStyle(el);
        if (cs.position === 'fixed' && cs.pointerEvents !== 'none' && (parseInt(cs.zIndex, 10) || 0) >= 100) {
          return true;
        }
      }
    }
    return false;
  }

  function parseZoom(el) {
    var tf = (el && el.style && el.style.transform) || '';
    var m = /scale\(([0-9.]+)\)/.exec(tf);
    return m ? parseFloat(m[1]) : 1;
  }

  var lastLayoutSig = '';
  function syncPaneLayout() {
    if (!B.syncPanesLayout) return;
    var globalBlocked = hasGlobalOverlay();
    var dpr = window.devicePixelRatio || 1;
    var payload = [];
    Object.keys(PANE_ID_TO_KEY).forEach(function (viewId) {
      var key = PANE_ID_TO_KEY[viewId];
      var iframe = document.getElementById(viewId);
      var pane = iframe && iframe.closest('.pane');
      var body = iframe && iframe.closest('.pane-body');
      var paneOverlay = pane && pane.querySelector('#mgr:not([hidden])');
      var hasUrl = isRealHttpUrl(paneUrls[key]);
      var visible = !globalBlocked && hasUrl && pane && !pane.hidden && body && !paneOverlay;
      if (visible) {
        var r = body.getBoundingClientRect();
        var zoom = parseZoom(iframe);
        visible = r.width >= 8 && r.height >= 8;
        payload.push({
          key: key,
          visible: visible,
          focused: pane.classList.contains('focus'),
          x: Math.round(r.left * dpr),
          y: Math.round(r.top * dpr),
          w: Math.round(r.width * dpr),
          h: Math.round(r.height * dpr),
          zoom: zoom
        });
      } else {
        payload.push({ key: key, visible: false, focused: false, x: 0, y: 0, w: 0, h: 0, zoom: 1 });
      }
    });
    var sig = JSON.stringify(payload);
    if (sig !== lastLayoutSig) {
      lastLayoutSig = sig;
      try { B.syncPanesLayout(sig); } catch (e) {}
    }
  }

  // ── 4. Native Fullscreen API Shim (top .fs-btn) & Per-Pane Action Relay (- / + / panes-only) ──
  var fakeFsEl = null;
  function fireFsChange() {
    try { document.dispatchEvent(new Event('fullscreenchange')); } catch (e) {}
    try { document.dispatchEvent(new Event('webkitfullscreenchange')); } catch (e) {}
  }
  ['fullscreenElement', 'webkitFullscreenElement'].forEach(function (prop) {
    try {
      Object.defineProperty(Document.prototype, prop, {
        configurable: true,
        get: function () { return fakeFsEl; }
      });
    } catch (e) {}
  });
  var nativeReqFs = function () {
    fakeFsEl = this || document.documentElement;
    try { if (B.setFullscreen) B.setFullscreen(true); } catch (e) {}
    fireFsChange();
    return Promise.resolve();
  };
  ['requestFullscreen', 'webkitRequestFullscreen', 'webkitRequestFullScreen'].forEach(function (m) {
    try { Element.prototype[m] = nativeReqFs; } catch (e) {}
  });
  var nativeExitFs = function () {
    fakeFsEl = null;
    try { if (B.setFullscreen) B.setFullscreen(false); } catch (e) {}
    fireFsChange();
    return Promise.resolve();
  };
  ['exitFullscreen', 'webkitExitFullscreen', 'webkitCancelFullScreen'].forEach(function (m) {
    try { Document.prototype[m] = nativeExitFs; } catch (e) {}
  });

  var KEY_TO_SUFFIX = { top: 'Top', bottom: 'Bottom', third: 'Third', fourth: 'Fourth', fifth: 'Fifth', sixth: 'Sixth' };
  function clickTimes(el,n){if(!el)return;for(var i=0;i<n;i++)el.click();}
  window.__extosPaneAction = function(paneKey,action){
    var suf=KEY_TO_SUFFIX[paneKey]; if(!suf) return;
    if(action==='zoomIn'){ clickTimes(document.getElementById('zoomIn'+suf),5); syncPaneLayout(); }
    else if(action==='zoomOut'){ clickTimes(document.getElementById('zoomOut'+suf),5); syncPaneLayout(); }
    else if(action==='zoomReset'){ var f=document.getElementById(KEY_TO_PANE_ID[paneKey]); var d=Math.round((1-parseZoom(f))*100); if(d>0) clickTimes(document.getElementById('zoomIn'+suf),d); else if(d<0) clickTimes(document.getElementById('zoomOut'+suf),-d); syncPaneLayout(); }
    else if(action==='panesOnly'){ var po=document.getElementById('panesOnly'+suf); if(po) po.click(); var fr=document.getElementById('frame'); var on=!!(fr&&fr.classList.contains('panes-only')); try{if(B.setPanesOnly)B.setPanesOnly(on);}catch(e){} syncPaneLayout(); }
  };

  function hideExtDevBar() {
    if (document.getElementById("extos-apk-hide-devbar")) return;
    var st = document.createElement("style");
    st.id = "extos-apk-hide-devbar";
    st.textContent = "#frame > #devBottomBar, #frame > #devBottomBar.taskbar, #devBottomBar, #dev-bar { display: none !important; } #taskbarMain .fs-btn, .taskbar .fs-btn { color: #9da5b4 !important; opacity: 1 !important; display: inline-flex !important; }";
    (document.head || document.documentElement).appendChild(st);
  }
  document.addEventListener("DOMContentLoaded", hideExtDevBar);
  window.addEventListener("load", hideExtDevBar);

  function tick() {
    syncPaneLayout();
    requestAnimationFrame(tick);
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { requestAnimationFrame(tick); });
  } else {
    requestAnimationFrame(tick);
  }
})();
