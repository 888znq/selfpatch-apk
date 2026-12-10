// frame_sync.js — DOM Scraper, Voice Pointer, Visual Highlights & YouTube Tweaks (EXT OS Scoped)
(function () {
    'use strict';

    if (window.top === window.self) return;

    let extOrigin = '';
    try {
        extOrigin = chrome.runtime.getURL('').replace(/\/$/, '');
    } catch (e) {
        return;
    }

    const ancestors = location.ancestorOrigins;
    const isExtPane = ancestors && ancestors.length >= 1 && Array.from(ancestors).includes(extOrigin);
    if (!isExtPane) return;

    // Force-kill Service Workers inside framed panes to prevent stale CSP headers
    if ('serviceWorker' in navigator) {
        navigator.serviceWorker.getRegistrations().then(regs => regs.forEach(r => r.unregister())).catch(() => {});
    }

    // Strip CSP meta tags
    const stripMetaCSP = () => {
        document.querySelectorAll('meta[http-equiv]').forEach(m => {
            if ((m.getAttribute('http-equiv') || '').toLowerCase() === 'content-security-policy') m.remove();
        });
    };
    stripMetaCSP();
    const cspObserver = new MutationObserver(mutations => {
        for (const m of mutations) {
            for (const node of m.addedNodes) {
                if (node.tagName === 'META' && (node.getAttribute('http-equiv') || '').toLowerCase() === 'content-security-policy') {
                    node.remove();
                }
            }
        }
    });
    const observeHtml = () => {
        if (document.documentElement) cspObserver.observe(document.documentElement, { childList: true, subtree: true });
        else setTimeout(observeHtml, 10);
    };
    observeHtml();

    // === VISUAL LAYER & VOICE POINTER ===
    let voicePointer = null;
    function initVisualLayer() {
        if (document.getElementById('trinity-voice-pointer')) return;
        voicePointer = document.createElement('div');
        voicePointer.id = 'trinity-voice-pointer';
        voicePointer.style.cssText =
            'position:fixed;top:0;left:0;width:24px;height:24px;' +
            'background:rgba(245,158,11,0.4);border:2px solid #fbbf24;' +
            'border-radius:50%;pointer-events:none;z-index:2147483647;' +
            'transform:translate(-50%,-50%);display:none;' +
            'box-shadow:0 0 12px rgba(245,158,11,0.6);transition:top 0.2s ease-out,left 0.2s ease-out;';
        (document.body || document.documentElement).appendChild(voicePointer);

        if (!document.getElementById('voice-ripple-style')) {
            const style = document.createElement('style');
            style.id = 'voice-ripple-style';
            style.textContent = '@keyframes voice-ripple { 0% { width:24px;height:24px;opacity:1;border-width:3px; } 100% { width:80px;height:80px;opacity:0;border-width:1px; } }';
            (document.head || document.documentElement).appendChild(style);
        }
    }

    function animatePointerAction(x, y, actionType) {
        if (typeof x !== 'number' || typeof y !== 'number' || isNaN(x) || isNaN(y)) return;
        if (!voicePointer) initVisualLayer();
        if (!voicePointer) return;

        voicePointer.style.display = 'block';
        voicePointer.style.left = x + 'px';
        voicePointer.style.top = y + 'px';

        let color = '#fbbf24';
        if (actionType === 'type') color = '#14b8a6';
        if (actionType === 'scroll') color = '#3b82f6';
        if (actionType === 'move') color = '#a78bfa';
        voicePointer.style.borderColor = color;

        const ripple = document.createElement('div');
        ripple.style.cssText =
            'position:fixed;top:' + y + 'px;left:' + x + 'px;width:24px;height:24px;' +
            'background:transparent;border:3px solid ' + color + ';border-radius:50%;' +
            'pointer-events:none;z-index:2147483646;transform:translate(-50%,-50%);' +
            'animation:voice-ripple 0.6s ease-out forwards;';
        (document.body || document.documentElement).appendChild(ripple);
        setTimeout(() => ripple.remove(), 650);

        clearTimeout(animatePointerAction.timer);
        animatePointerAction.timer = setTimeout(() => { voicePointer.style.display = 'none'; }, 2000);
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initVisualLayer);
    } else {
        initVisualLayer();
    }

    // === SPATIAL HIGHLIGHT & DOM SCRAPER ===
    const TV_SELECTOR = 'a[href], button, input, textarea, select, summary, [role="button"], [role="link"], [role="tab"], [role="menuitem"], [role="option"], [role="checkbox"], [role="radio"], [role="switch"], [role="textbox"], [role="searchbox"], [role="combobox"], [contenteditable=""], [contenteditable="true"], [onclick], [tabindex]:not([tabindex="-1"]), .btn';
    let tvTargets = [];
    const tvIds = new WeakMap();
    let tvNextId = 1;
    const tvById = new Map();

    function tvIdOf(el) {
        let id = tvIds.get(el);
        if (!id) { id = tvNextId++; tvIds.set(el, id); }
        return id;
    }

    function tvAllElements() {
        const all = [];
        const roots = [document];
        while (roots.length && all.length < 8000) {
            const root = roots.shift();
            let list;
            try { list = root.querySelectorAll('*'); } catch (e) { continue; }
            for (let i = 0; i < list.length && all.length < 8000; i++) {
                all.push(list[i]);
                if (list[i].shadowRoot) roots.push(list[i].shadowRoot);
            }
        }
        return all;
    }

    function tvIsVisible(el, st, r) {
        if (!r) r = el.getBoundingClientRect();
        if (r.width < 6 || r.height < 6) return false;
        if (r.bottom < 0 || r.right < 0 || r.top > window.innerHeight || r.left > window.innerWidth) return false;
        if (!st) st = window.getComputedStyle(el);
        if (st.visibility === 'hidden' || st.display === 'none' || st.opacity === '0' || st.pointerEvents === 'none') return false;
        return true;
    }

    function tvIsCovered(el, r) {
        const cx = Math.max(0, Math.min(window.innerWidth - 1, r.left + r.width / 2));
        const cy = Math.max(0, Math.min(window.innerHeight - 1, r.top + r.height / 2));
        const root = el.getRootNode();
        const topEl = (root && typeof root.elementFromPoint === 'function')
            ? root.elementFromPoint(cx, cy)
            : document.elementFromPoint(cx, cy);
        if (!topEl) return false;
        return !(topEl === el || el.contains(topEl) || topEl.contains(el));
    }

    function tvKindOf(el) {
        const tag = el.tagName;
        const role = (el.getAttribute('role') || '').toLowerCase();
        const ce = el.getAttribute('contenteditable');
        if (tag === 'TEXTAREA' || role === 'textbox' || role === 'searchbox' || role === 'combobox') return 'field';
        if (ce === '' || ce === 'true' || ce === 'plaintext-only') return 'field';
        if (tag === 'INPUT') {
            const t = (el.type || 'text').toLowerCase();
            if (t === 'hidden') return '';
            if (/^(button|submit|reset|checkbox|radio|image|file|range)$/.test(t)) return 'click';
            return 'field';
        }
        return 'click';
    }

    function tvLabelOf(el) {
        let t = el.getAttribute('aria-label') || el.getAttribute('title') || el.getAttribute('placeholder') || el.getAttribute('alt') || '';
        if (!t && el.labels && el.labels.length) t = el.labels[0].innerText || '';
        if (!t && el.tagName === 'INPUT' && /^(button|submit|reset)$/i.test(el.type || '')) t = el.value || '';
        if (!t) t = el.innerText || el.textContent || '';
        return String(t).replace(/\s+/g, ' ').trim().slice(0, 40);
    }

    function tvIsScrollable(el, st) {
        if (!st) st = window.getComputedStyle(el);
        const canY = (st.overflowY === 'auto' || st.overflowY === 'scroll') && el.scrollHeight > el.clientHeight + 4;
        const canX = (st.overflowX === 'auto' || st.overflowX === 'scroll') && el.scrollWidth > el.clientWidth + 4;
        return canY || canX;
    }

    function tvCollectTargets() {
        const out = [];
        const seen = new Set();
        let nClick = 0, nScroll = 0, nZoom = 0;

        const root = document.scrollingElement || document.documentElement;
        if (root && (root.scrollHeight > window.innerHeight + 4 || root.scrollWidth > window.innerWidth + 4)) {
            out.push({ id: tvIdOf(root), el: root, kind: 'scroll' });
            seen.add(root);
        }

        const all = tvAllElements();
        for (let i = 0; i < all.length; i++) {
            const el = all[i];
            if (seen.has(el) || el === document.body || el === document.documentElement) continue;
            if (el.id === 'trinity-voice-pointer' || el.id === 'trinity-highlight-layer') continue;
            if (el.closest && el.closest('#trinity-highlight-layer')) continue;

            const r = el.getBoundingClientRect();
            if (r.width < 6 || r.height < 6) continue;
            if (r.bottom < 0 || r.right < 0 || r.top > window.innerHeight || r.left > window.innerWidth) continue;

            const st = window.getComputedStyle(el);
            if (!tvIsVisible(el, st, r)) continue;

            const tg = el.tagName;
            const cl = el.classList;

            let isStandard = false;
            try { isStandard = el.matches(TV_SELECTOR); } catch (e) {}
            const isPointerDiv = !isStandard && st.cursor === 'pointer' && r.width <= 500 && r.height <= 140 &&
                (el.childElementCount <= 4) && !(el.parentElement && seen.has(el.parentElement));

            if ((isStandard || isPointerDiv) && nClick < 180) {
                if (tvIsCovered(el, r)) continue;
                const kind = isStandard ? tvKindOf(el) : 'click';
                if (!kind) continue;
                out.push({ id: tvIdOf(el), el: el, kind: kind });
                seen.add(el);
                nClick++;
                continue;
            }

            const zoomy = tg === 'CANVAS' || (tg === 'IMG' && !(el.closest && el.closest('a, button'))) ||
                (cl && (cl.contains('leaflet-container') || cl.contains('mapboxgl-map') || cl.contains('gm-style')));
            if (zoomy && nZoom < 20) {
                const minW = tg === 'IMG' ? 200 : 120;
                const minH = tg === 'IMG' ? 150 : 120;
                if (r.width >= minW && r.height >= minH && !tvIsCovered(el, r)) {
                    out.push({ id: tvIdOf(el), el: el, kind: 'zoom' });
                    seen.add(el);
                    nZoom++;
                }
                continue;
            }

            if (nScroll < 30 && (el.scrollHeight > el.clientHeight + 4 || el.scrollWidth > el.clientWidth + 4) && tvIsScrollable(el, st)) {
                out.push({ id: tvIdOf(el), el: el, kind: 'scroll' });
                seen.add(el);
                nScroll++;
            }
        }

        tvById.clear();
        for (let k = 0; k < out.length; k++) tvById.set(out[k].id, out[k]);
        return out;
    }

    function tvRectOf(el) {
        if (el === document.scrollingElement || el === document.documentElement) {
            return { x: 0, y: 0, w: window.innerWidth, h: window.innerHeight };
        }
        const r = el.getBoundingClientRect();
        const l = Math.max(0, r.left), t = Math.max(0, r.top);
        const rt = Math.min(window.innerWidth, r.right), b = Math.min(window.innerHeight, r.bottom);
        return { x: l, y: t, w: Math.max(0, rt - l), h: Math.max(0, b - t) };
    }

    function tvSetText(el, text) {
        try { el.focus(); } catch (err) {}
        if (el.isContentEditable) {
            el.textContent = text;
        } else if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') {
            const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
            const desc = Object.getOwnPropertyDescriptor(proto, 'value');
            if (desc && desc.set) desc.set.call(el, text); else el.value = text;
        } else {
            return false;
        }
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
        return true;
    }

    function tvPressKey(el, keyName) {
        if (!el) return false;
        const key = String(keyName || 'Enter');
        const codeMap = { Enter: 13, Escape: 27, Tab: 9, Backspace: 8, ArrowDown: 40, ArrowUp: 38, ArrowLeft: 37, ArrowRight: 39, ' ': 32 };
        const keyCode = codeMap[key] || (key.length === 1 ? key.toUpperCase().charCodeAt(0) : 0);
        try { el.focus(); } catch (err) {}
        const opts = { key: key, code: key === ' ' ? 'Space' : key, keyCode: keyCode, which: keyCode, bubbles: true, cancelable: true };
        el.dispatchEvent(new KeyboardEvent('keydown', opts));
        el.dispatchEvent(new KeyboardEvent('keypress', opts));
        el.dispatchEvent(new KeyboardEvent('keyup', opts));
        if (key === 'Enter' && el.form) {
            try {
                if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
                else el.form.submit();
            } catch (err) {}
        }
        return true;
    }

    function tvClickElement(el) {
        const r = el.getBoundingClientRect();
        const cx = r.left + r.width / 2;
        const cy = r.top + r.height / 2;
        animatePointerAction(cx, cy, 'click');
        try { el.focus(); } catch (err) {}
        const opts = { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy, pointerId: 1, pointerType: 'mouse', isPrimary: true };
        try { el.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
        el.dispatchEvent(new MouseEvent('mousedown', opts));
        try { el.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
        el.dispatchEvent(new MouseEvent('mouseup', opts));
        el.dispatchEvent(new MouseEvent('click', opts));
    }

    // ---------- YouTube Background Play + In-Page Ad Skip ----------
    if (/(^|\.)youtube\.com$/i.test(location.hostname)) {
        try {
            const alwaysVisible = () => false;
            Object.defineProperty(document, 'hidden', { get: alwaysVisible, configurable: true });
            Object.defineProperty(document, 'webkitHidden', { get: alwaysVisible, configurable: true });
            Object.defineProperty(document, 'visibilityState', { get: () => 'visible', configurable: true });
            Object.defineProperty(document, 'webkitVisibilityState', { get: () => 'visible', configurable: true });

            const blockedTypes = new Set(['visibilitychange', 'webkitvisibilitychange', 'blur', 'beforeunload']);
            const realAdd = EventTarget.prototype.addEventListener;
            document.addEventListener = function (type, ...rest) {
                if (blockedTypes.has(type)) return;
                return realAdd.call(document, type, ...rest);
            };
            window.addEventListener = function (type, ...rest) {
                if (type === 'blur' || type === 'beforeunload') return;
                return realAdd.call(window, type, ...rest);
            };
        } catch (e) {}

        try {
            const adStyle = document.createElement('style');
            adStyle.textContent =
                '.ytp-ad-overlay-container, .ytp-ad-text-overlay, .ytp-ad-image-overlay,' +
                'ytd-display-ad-renderer, ytd-promoted-sparkles-web-renderer,' +
                'ytd-promoted-video-renderer, ytd-ad-slot-renderer, ytd-in-feed-ad-layout-renderer,' +
                'ytd-banner-promo-renderer, ytd-statement-banner-renderer, .ytd-merch-shelf-renderer,' +
                '#masthead-ad, #player-ads, .ytp-ad-module, ytd-companion-slot-renderer,' +
                'ytd-action-companion-ad-renderer { display: none !important; }';
            (document.head || document.documentElement).appendChild(adStyle);

            setInterval(() => {
                try {
                    const skipBtn = document.querySelector('.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button');
                    if (skipBtn) { skipBtn.click(); return; }
                    const video = document.querySelector('video');
                    const player = document.querySelector('.html5-video-player');
                    if (player && player.classList.contains('ad-showing') && video && !isNaN(video.duration) && video.duration > 0) {
                        video.muted = true;
                        if (video.duration - video.currentTime > 0.5) video.currentTime = video.duration;
                    }
                } catch (e) {}
            }, 400);
        } catch (e) {}
    }

    function findFirstYoutubeVideoLink() {
        const hostSelectors = ['ytd-video-renderer', 'ytd-compact-video-renderer', 'yt-lockup-view-model'];
        const linkSelectors = ['#video-title', 'a#thumbnail', 'a.yt-lockup-metadata-view-model__title', 'a.yt-lockup-view-model__content-image', 'a'];
        for (const hostSel of hostSelectors) {
            let hosts = [];
            try { hosts = Array.from(document.querySelectorAll(hostSel)); } catch (e) { continue; }
            for (const host of hosts) {
                const roots = [host.shadowRoot, host].filter(Boolean);
                for (const root of roots) {
                    for (const linkSel of linkSelectors) {
                        let a = null;
                        try { a = root.querySelector(linkSel); } catch (e) { continue; }
                        if (a && a.href && /\/watch\?/.test(a.href)) return a;
                    }
                }
            }
        }
        return null;
    }

    function deepQueryAll(selector, root = document) {
        let results = [];
        try { results = Array.from(root.querySelectorAll(selector)); } catch (e) {}
        let all = [];
        try { all = Array.from(root.querySelectorAll('*')); } catch (e) {}
        for (const el of all) {
            if (el.shadowRoot) results = results.concat(deepQueryAll(selector, el.shadowRoot));
        }
        return results;
    }

    // Notify URL changes for Smart Sites memory
    try { window.parent.postMessage({ type: 'extos-url-update', url: window.location.href }, '*'); } catch (e) {}
    let lastUrl = location.href;
    new MutationObserver(() => {
        if (location.href !== lastUrl) {
            lastUrl = location.href;
            try { window.parent.postMessage({ type: 'extos-url-update', url: lastUrl }, '*'); } catch (e) {}
        }
    }).observe(document, { subtree: true, childList: true });

    // Listen for Voice/AI DOM commands from EXT OS
    window.addEventListener('message', (e) => {
        if (!e.data || typeof e.data !== 'object') return;
        const d = e.data;

        if (d.type === 'voice-move') {
            animatePointerAction(d.x, d.y, d.action || 'move');
            return;
        }

        if (d.type === 'voice-scan') {
            tvTargets = tvCollectTargets();
            const scanOut = tvTargets.map(item => {
                const sb = tvRectOf(item.el);
                return { i: item.id, kind: item.kind, label: tvLabelOf(item.el), x: sb.x, y: sb.y, w: sb.w, h: sb.h };
            });
            window.parent.postMessage({ type: 'voice-scan-result', targets: scanOut, vw: window.innerWidth, vh: window.innerHeight }, '*');
            return;
        }

        if (d.type === 'voice-act') {
            const actId = parseInt(d.index, 10);
            const actItem = tvById.get(actId) || tvTargets[actId - 1];
            const actEl = (actItem && actItem.el) || (d.action === 'press' ? (document.activeElement || document.body) : null);
            let actOk = false;
            let actWhy = 'no-such-number';
            if (actEl && actEl.isConnected) {
                const act = d.action;
                const ab = tvRectOf(actEl);
                const acx = ab.x + ab.w / 2;
                const acy = ab.y + ab.h / 2;
                actWhy = 'unknown-action';
                if (act === 'click') {
                    tvClickElement(actEl); actOk = true; actWhy = 'clicked';
                } else if (act === 'focus') {
                    try { actEl.focus(); } catch (err) {}
                    animatePointerAction(acx, acy, 'type'); actOk = true; actWhy = 'focused';
                } else if (act === 'type' || act === 'clear') {
                    actOk = tvSetText(actEl, act === 'clear' ? '' : String(d.text || ''));
                    if (actOk && act === 'type' && d.submit) tvPressKey(actEl, 'Enter');
                    animatePointerAction(acx, acy, 'type');
                    actWhy = actOk ? 'typed' : 'not-a-field';
                } else if (act === 'press') {
                    actOk = tvPressKey(actEl, d.key || 'Enter');
                    animatePointerAction(acx, acy, 'type');
                    actWhy = actOk ? 'pressed' : 'press-failed';
                } else if (act === 'scroll') {
                    const sdir = String(d.direction || 'down').toLowerCase();
                    const horiz = sdir === 'left' || sdir === 'right';
                    const samt = d.amount || Math.round((horiz ? ab.w : ab.h) * 0.8);
                    const sdx = sdir === 'right' ? samt : (sdir === 'left' ? -samt : 0);
                    const sdy = sdir === 'down' ? samt : (sdir === 'up' ? -samt : 0);
                    animatePointerAction(acx, acy, 'scroll');
                    actEl.scrollBy({ left: sdx, top: sdy, behavior: 'smooth' });
                    actOk = true; actWhy = 'scrolled';
                } else if (act === 'zoom') {
                    const zin = String(d.direction || 'in') !== 'out';
                    animatePointerAction(acx, acy, 'move');
                    for (let zi = 0; zi < 3; zi++) {
                        actEl.dispatchEvent(new WheelEvent('wheel', { bubbles: true, cancelable: true, ctrlKey: true, deltaY: zin ? -100 : 100, clientX: acx, clientY: acy }));
                    }
                    actOk = true; actWhy = 'zoom-sent';
                }
            }
            window.parent.postMessage({ type: 'voice-act-result', ok: actOk, action: d.action, reason: actWhy }, '*');
            return;
        }

        if (d.type === 'voice-scroll') {
            const dir = (d.direction || 'down').toLowerCase();
            const amt = d.amount || 400;
            const opts = { behavior: 'smooth', top: 0, left: 0 };
            if (dir === 'down') opts.top = amt;
            else if (dir === 'up') opts.top = -amt;
            else if (dir === 'right') opts.left = amt;
            else if (dir === 'left') opts.left = -amt;
            animatePointerAction(window.innerWidth / 2, window.innerHeight / 2, 'scroll');
            window.scrollBy(opts);
            return;
        }

        if (d.type === 'voice-click') {
            if (d.index !== undefined) {
                if (!tvTargets.length) tvTargets = tvCollectTargets();
                const idxId = parseInt(d.index, 10);
                const idxItem = tvById.get(idxId) || tvTargets[idxId - 1];
                if (idxItem && idxItem.el && idxItem.el.isConnected) {
                    tvClickElement(idxItem.el);
                    window.parent.postMessage({ type: 'voice-click-result', ok: true, reason: 'clicked-number' }, '*');
                } else {
                    window.parent.postMessage({ type: 'voice-click-result', ok: false, reason: 'no-such-number' }, '*');
                }
                return;
            }
            if (d.x !== undefined && d.y !== undefined) {
                const pt = document.elementFromPoint(d.x, d.y);
                if (pt) {
                    tvClickElement(pt);
                    window.parent.postMessage({ type: 'voice-click-result', ok: true, reason: 'clicked-coords' }, '*');
                    return;
                }
            }
            const targetText = (d.text || '').toLowerCase();
            if (!targetText) return;

            if (targetText === 'video-title' && /(^|\.)youtube\.com$/i.test(location.hostname)) {
                const link = findFirstYoutubeVideoLink();
                if (link) {
                    window.parent.postMessage({ type: 'voice-click-result', ok: true, reason: 'navigated', href: link.href }, '*');
                    window.location.href = link.href;
                    return;
                }
                window.parent.postMessage({ type: 'voice-click-result', ok: false, reason: 'no-video-found-yet' }, '*');
                return;
            }

            const clickables = deepQueryAll('button, a, input[type="button"], input[type="submit"], [role="button"], .btn');
            let match = clickables.find(el => (el.id || el.title || el.innerText || el.value || el.getAttribute('aria-label') || '').toLowerCase().includes(targetText));
            if (!match) {
                match = deepQueryAll('*').find(el =>
                    el.children.length === 0 &&
                    (el.id || el.title || el.innerText || '').toLowerCase().includes(targetText) &&
                    el.offsetWidth > 0 && el.offsetHeight > 0
                );
            }
            if (match) {
                if (match.tagName === 'A' && match.href) {
                    const mb = match.getBoundingClientRect();
                    animatePointerAction(mb.left + mb.width / 2, mb.top + mb.height / 2, 'click');
                    window.location.href = match.href;
                } else {
                    tvClickElement(match);
                }
                window.parent.postMessage({ type: 'voice-click-result', ok: true, reason: 'clicked' }, '*');
            } else {
                window.parent.postMessage({ type: 'voice-click-result', ok: false, reason: 'no-match' }, '*');
            }
            return;
        }

        if (d.type === 'voice-type') {
            const targetText = d.text || '';
            let targetEl = (d.x !== undefined && d.y !== undefined) ? document.elementFromPoint(d.x, d.y) : null;
            const activeInput = targetEl || document.activeElement;
            if (activeInput && activeInput !== document.body && activeInput.getBoundingClientRect) {
                const tb = activeInput.getBoundingClientRect();
                animatePointerAction(tb.left + tb.width / 2, tb.top + tb.height / 2, 'type');
            }
            if (activeInput && (activeInput.tagName === 'INPUT' || activeInput.tagName === 'TEXTAREA' || activeInput.isContentEditable)) {
                tvSetText(activeInput, targetText);
            } else {
                const firstInput = document.querySelector('input[type="text"], input[type="search"], textarea');
                if (firstInput) tvSetText(firstInput, targetText);
            }
        }
    });
})();