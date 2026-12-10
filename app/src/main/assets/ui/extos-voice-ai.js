// extos-voice-ai.js — Modular AI, WASM, Voice Control, DOM Scraping, Gemini Live & Utilities for EXT OS
import {
    initIntentModel,
    trainSemanticPhrase,
    matchSemanticPhrase,
    exportSemanticState,
    importSemanticState,
    setAssistantContext,
    getEngineInfo,
    isGeminiCoolingDown
} from './intent-embed.js';
import { seedSemanticNavigation } from './nav-seed.js';

let GEMINI_API_KEY = '';
async function syncGeminiKeyFromCloud() {
    if (GEMINI_API_KEY) return GEMINI_API_KEY;
    try {
        const cached = localStorage.getItem('extos-gemini-key');
        if (cached) { GEMINI_API_KEY = cached; return cached; }
    } catch (e) {}
    try {
        const base = (window.SPLIT_FIREBASE_CONFIG && window.SPLIT_FIREBASE_CONFIG.databaseURL || '').replace(/\/+$/, '');
        if (base) {
            const res = await fetch(base + '/aicompiler/gemini_key.json', { cache: 'no-store' });
            const k = res.ok ? await res.json() : '';
            if (typeof k === 'string' && k.trim()) {
                GEMINI_API_KEY = k.trim();
                localStorage.setItem('extos-gemini-key', GEMINI_API_KEY);
            }
        }
    } catch (e) {}
    return GEMINI_API_KEY;
}
syncGeminiKeyFromCloud();
const GEMINI_MODELS = ['gemini-flash-lite-latest', 'gemini-2.5-flash-lite', 'gemini-flash-latest'];
const GEMINI_LIVE_MODEL = localStorage.getItem('extos-gemini-live-model') || 'gemini-4-live';
const GEMINI_KEY_STORE = 'extos-gemini-key';
const GEMINI_RISKY = /\b(buy|sell|higher|lower|deposit|withdraw|pay|delete|uninstall|wipe)\b/i;
let voiceRecognizing = false, lastVoiceFinalText = '', lastVoiceFinalAt = 0;

const B = () => window.EXTOS_BRIDGE || {};

// ---------- REST Firebase Sync (shares same DB as EXT OS & HTML OS, zero SDK bloat) ----------
const DB_BASE = (window.SPLIT_FIREBASE_CONFIG && window.SPLIT_FIREBASE_CONFIG.databaseURL || '').replace(/\/+$/, '');
const BRAIN_URL = DB_BASE ? `${DB_BASE}/os_workspace_v1/voice_ml_brain.json` : '';
const SEMANTIC_URL = DB_BASE ? `${DB_BASE}/os_workspace_v1/voice_semantic_brain.json` : '';
const SMART_SITES_KEY = 'split-view:smart-sites:v1';

const SEMANTIC_CACHE_KEY = 'split-view:voice-semantic-cache:v1';

function loadSemanticCache() {
    try {
        const raw = localStorage.getItem(SEMANTIC_CACHE_KEY);
        return raw ? JSON.parse(raw) : null;
    } catch (e) { return null; }
}

function saveSemanticCache(state) {
    try {
        if (state && Array.isArray(state.examples) && state.examples.length) {
            localStorage.setItem(SEMANTIC_CACHE_KEY, JSON.stringify(state));
        }
    } catch (e) {}
}

async function fbGet(url, timeoutMs = 4000) {
    if (!url || (typeof navigator !== 'undefined' && navigator.onLine === false)) return null;
    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(), timeoutMs);
    try {
        const res = await fetch(url, { cache: 'no-store', signal: ctl.signal });
        if (!res.ok) return null;
        return await res.json();
    } catch (e) { return null; }
    finally { clearTimeout(timer); }
}

async function fbPut(url, data) {
    if (!url || (typeof navigator !== 'undefined' && navigator.onLine === false)) return false;
    try {
        const res = await fetch(url, { method: 'PUT', body: JSON.stringify(data) });
        return res.ok;
    } catch (e) { return false; }
}

function toast(msg, dur = 2500) {
    if (B().toast) { B().toast(msg, dur); return; }
    const el = document.getElementById('dev-toast');
    if (el) { el.textContent = msg; el.classList.add('show'); setTimeout(() => el.classList.remove('show'), dur); }
}

// ---------- Inject Compact #000432 Flat UI (Buttons, HUD & Modals) ----------
function mountUI() {
    if (document.getElementById('extos-ai-style')) return;
    const st = document.createElement('style');
    st.id = 'extos-ai-style';
    st.textContent = `
                .eai-btn { display:inline-flex;align-items:center;justify-content:center;width:28px;height:28px;
            background:#000432;color:#fff;border:1px solid #fff;border-radius:0;cursor:pointer;
            font-size:14px;padding:0;margin-right:4px;user-select:none; }
        .eai-btn:hover { background:#14b8a6;color:#000432; }
        .eai-btn.on { background:#16a34a;color:#fff;border-color:#fff; }
        .eai-btn.live { background:#dc2626;color:#fff;animation:eai-pulse 1.2s infinite; }
        #devBottomBar #dev-control-bar .dev-btn.eai-toggle { opacity:0.55;border-radius:6px !important;transition:background 0.15s ease,opacity 0.15s ease; }
        #devBottomBar #dev-control-bar .dev-btn.eai-toggle:hover { opacity:1; }
        #devBottomBar #dev-control-bar #btn-eai-voice.on,
        #devBottomBar #dev-control-bar #btn-eai-voice.on:hover { background:#16a34a !important;color:#fff !important;opacity:1 !important; }
        #devBottomBar #dev-control-bar #btn-gemini-live.live,
        #devBottomBar #dev-control-bar #btn-gemini-live.live:hover { background:#dc2626 !important;color:#fff !important;opacity:1 !important;animation:eai-pulse 1.2s infinite; }
        @keyframes eai-pulse { 0%,100%{opacity:1} 50%{opacity:0.55} }
        #voiceHud { position:fixed;left:50%;bottom:14px;transform:translateX(-50%);z-index:2147483500;
            background:#000432;color:#fff;border:1px solid #fff;padding:6px 12px;font:12px/1.3 monospace;
            max-width:min(480px,90vw);display:none;pointer-events:none;white-space:nowrap;overflow:hidden;text-overflow:ellipsis; }
        #voiceHud.show { display:block; }
        #voiceHud.boom { border-color:#14b8a6; }
        .eai-modal { position:fixed;inset:0;z-index:2147483400;background:rgba(0,0,0,0.65);
            display:none;align-items:center;justify-content:center; }
        .eai-modal.open { display:flex; }
        .eai-card { background:#000432;color:#fff;border:1px solid #fff;width:min(420px,94vw);
            max-height:82vh;display:flex;flex-direction:column;padding:14px;font:13px/1.4 monospace;box-sizing:border-box; }
        .eai-card h3 { margin:0 0 10px 0;font-size:14px;border-bottom:1px solid #fff;padding-bottom:6px; }
        .eai-in { width:100%;box-sizing:border-box;background:#000;color:#fff;border:1px solid #fff;
            padding:6px 8px;margin-bottom:8px;font:12px monospace; }
        .eai-row { display:flex;align-items:center;gap:6px;padding:5px 6px;border-bottom:1px solid rgba(255,255,255,0.2); }
        .eai-list { overflow-y:auto;max-height:300px;margin-bottom:10px;border:1px solid rgba(255,255,255,0.35); }
        .eai-actions { display:flex;gap:8px;justify-content:flex-end;flex-wrap:wrap; }
        .eai-act-btn { background:#000432;color:#fff;border:1px solid #fff;padding:5px 10px;cursor:pointer;font:12px monospace; }
        .eai-act-btn:hover { background:#fff;color:#000432; }
        .eai-act-btn.ok { background:#16a34a;color:#fff; }
        .eai-act-btn.danger { background:#dc2626;color:#fff; }
        #teachPhraseDisplay { border:1px solid #fff;padding:8px;margin-bottom:8px;background:#000;min-height:22px; }
        #teachActionsDisplay { border:1px solid rgba(255,255,255,0.4);padding:6px;max-height:110px;overflow-y:auto;margin-bottom:10px;font-size:12px; }
    `;
    document.head.appendChild(st);

            const taskbar = document.getElementById('taskbarMain') || document.body;
        const cxBtn = document.getElementById('cxBtn');
        if (taskbar) {
            const bar = document.createElement('div');
            bar.id = 'eai-toolbar';
            bar.style.cssText = 'display:none;align-items:center;flex:none;gap:2px;margin:0 4px;';
            const btns = [
                { id: 'btn-teach', icon: '🎓', title: 'Teach AI (Imitation Learning / say "369")' },
                { id: 'btn-eai-overlay', icon: '👁️', title: 'Show/Hide DOM Voice Labels' },
                { id: 'btn-eai-smart', icon: '✨', title: 'Smart Sites (Most Visited)' },
                { id: 'btn-eai-gh', icon: '🐙', title: 'GitHub Pages Auto-Scanner' },
                { id: 'btn-eai-bulk', icon: '☑️', title: 'Multi-Select Bulk Delete Sites' }
            ];
            for (const b of btns) {
                const el = document.createElement('button');
                el.id = b.id;
                el.type = 'button';
                el.className = 'eai-btn';
                el.textContent = b.icon;
                el.title = b.title;
                bar.appendChild(el);
            }
            if (cxBtn && cxBtn.parentNode === taskbar) taskbar.insertBefore(bar, cxBtn);
            else taskbar.appendChild(bar);
        }

        const devControlBar = document.getElementById('dev-control-bar');
        if (devControlBar) {
            const toggleBtns = [
                {
                    id: 'btn-eai-voice',
                    title: 'Local Voice Command: OFF (click to turn ON)',
                    aria: 'Toggle local voice command',
                    svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="9" y="2" width="6" height="12" rx="3"/><path d="M5 10a7 7 0 0 0 14 0"/><path d="M12 17v5"/><path d="M8 22h8"/></svg>'
                },
                {
                    id: 'btn-gemini-live',
                    title: 'Gemini Voice: OFF (click to turn ON)',
                    aria: 'Toggle Gemini voice',
                    svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor" aria-hidden="true"><path d="M12 2c.7 5.2 4.8 9.3 10 10-5.2.7-9.3 4.8-10 10-.7-5.2-4.8-9.3-10-10 5.2-.7 9.3-4.8 10-10z"/></svg>'
                }
            ];
            for (const b of toggleBtns) {
                const el = document.createElement('button');
                el.id = b.id;
                el.type = 'button';
                el.className = 'dev-btn eai-toggle';
                el.innerHTML = b.svg;
                el.title = b.title;
                el.setAttribute('aria-label', b.aria);
                el.setAttribute('aria-pressed', 'false');
                devControlBar.appendChild(el);
            }
        }

    const hud = document.createElement('div');
    hud.id = 'voiceHud';
    document.body.appendChild(hud);

    const modalsHtml = `
    <div id="teachModal" class="eai-modal">
      <div class="eai-card">
        <h3>🎓 Teach AI (Imitation Learning)</h3>
        <div style="font-size:11px;margin-bottom:6px;">Step 1: Say or type a phrase, press Enter. Step 2: Click actions, then say "done" or press Save.</div>
        <div id="teachPhraseDisplay">Listening...</div>
        <div id="teachActionsDisplay"></div>
        <div class="eai-actions">
          <button id="btn-teach-save" class="eai-act-btn ok">Done (Save)</button>
          <button id="btn-teach-cancel" class="eai-act-btn">Cancel</button>
        </div>
      </div>
    </div>
    <div id="githubImportModal" class="eai-modal">
      <div class="eai-card">
        <h3>🐙 Auto-Install GitHub Pages Apps</h3>
        <input id="ghUsername" class="eai-in" type="text" placeholder="GitHub username (e.g. 888znq)" value="888znq">
        <input id="ghToken" class="eai-in" type="password" placeholder="GitHub Token (optional)">
        <div id="ghImportStatus" style="font-size:12px;min-height:18px;margin-bottom:8px;"></div>
        <div class="eai-actions">
          <button id="btn-github-scan" class="eai-act-btn ok">Scan & Install</button>
          <button id="btn-cancel-github-import" class="eai-act-btn">Close</button>
        </div>
      </div>
    </div>
    <div id="smartSitesModal" class="eai-modal">
      <div class="eai-card">
        <h3>✨ Smart Sites (Auto Memory)</h3>
        <div id="smartSitesList" class="eai-list"></div>
        <div class="eai-actions">
          <button id="btn-cancel-smart-sites" class="eai-act-btn">Close</button>
        </div>
      </div>
    </div>
    <div id="bulkDeleteModal" class="eai-modal">
      <div class="eai-card">
        <h3>☑️ Bulk Delete Sites</h3>
        <div id="bulkDeleteList" class="eai-list"></div>
        <div class="eai-actions">
          <button id="btn-bulk-all" class="eai-act-btn">Select All</button>
          <button id="btn-bulk-del" class="eai-act-btn danger">Delete Selected</button>
          <button id="btn-bulk-close" class="eai-act-btn">Close</button>
        </div>
      </div>
    </div>
    <div id="downloadsModal" class="eai-modal">
      <div class="eai-card">
        <h3>⬇️ Active Downloads</h3>
        <div id="downloadsList" class="eai-list"></div>
        <div class="eai-actions">
          <button id="btn-dl-chrome" class="eai-act-btn">Open chrome://downloads</button>
          <button id="btn-dl-close" class="eai-act-btn">Close</button>
        </div>
      </div>
    </div>`;
    const wrap = document.createElement('div');
    wrap.innerHTML = modalsHtml;
    document.body.appendChild(wrap);
}

// ---------- Naive Bayes NLP Engine ----------
const VOICE_FILLER = new Set(['the', 'a', 'an', 'please', 'hey', 'could', 'you', 'can', 'just', 'for', 'me']);

class NaiveBayesClassifier {
    constructor() {
        this.vocabulary = new Set();
        this.docCount = 0;
        this.classDocCounts = {};
        this.wordCounts = {};
        this.wordTotals = {};
        this.trainingData = [];
        this.corrections = {};
    }
    tokenize(text) {
        return String(text || '').toLowerCase().replace(/[^a-z0-9\s]/g, ' ').split(/\s+/).filter(w => w && !VOICE_FILLER.has(w));
    }
    train(text, intent, save = true) {
        const tokens = this.tokenize(text);
        if (!tokens.length || !intent) return;
        if (!this.classDocCounts[intent]) {
            this.classDocCounts[intent] = 0;
            this.wordCounts[intent] = {};
            this.wordTotals[intent] = 0;
        }
        this.docCount++;
        this.classDocCounts[intent]++;
        for (const t of tokens) {
            this.vocabulary.add(t);
            this.wordCounts[intent][t] = (this.wordCounts[intent][t] || 0) + 1;
            this.wordTotals[intent]++;
        }
        if (save) this.trainingData.push({ text: text.trim().toLowerCase(), intent });
    }
    classify(text) {
        const tokens = this.tokenize(text);
        if (!tokens.length || !this.docCount) return null;
        const vocabSize = Math.max(1, this.vocabulary.size);
        let bestIntent = null, highestScore = -Infinity;
        const scores = {};
        for (const intent in this.classDocCounts) {
            let score = Math.log(this.classDocCounts[intent] / this.docCount);
            const denom = (this.wordTotals[intent] || 0) + vocabSize;
            for (const tok of tokens) {
                const cnt = (this.wordCounts[intent] && this.wordCounts[intent][tok]) || 0;
                score += Math.log((cnt + 1) / denom);
            }
            scores[intent] = score;
            if (score > highestScore) { highestScore = score; bestIntent = intent; }
        }
        let sumExp = 0;
        for (const intent in scores) sumExp += Math.exp(scores[intent] - highestScore);
        return { intent: bestIntent, confidence: sumExp > 0 ? (1 / sumExp) : 0, score: highestScore };
    }
    matchTrained(text) {
        const tokens = new Set(this.tokenize(text));
        if (!tokens.size) return null;
        let best = null;
        for (let i = this.trainingData.length - 1; i >= 0; i--) {
            const item = this.trainingData[i];
            const other = new Set(this.tokenize(item.text));
            if (!other.size) continue;
            let shared = 0;
            for (const t of tokens) if (other.has(t)) shared++;
            const score = shared / (tokens.size + other.size - shared);
            if (!best || score > best.confidence) best = { intent: item.intent, confidence: score, phrase: item.text };
            if (score === 1) break;
        }
        return best && best.confidence >= 0.8 ? best : null;
    }
    removePhrase(text) {
        const key = this.tokenize(text).join(' ');
        if (!key) return;
        const kept = this.trainingData.filter(item => this.tokenize(item.text).join(' ') !== key);
        if (kept.length !== this.trainingData.length) this.importState({ trainingData: kept, corrections: this.corrections });
    }
    exportState() { return { trainingData: this.trainingData, corrections: this.corrections }; }
    importState(state) {
        if (!state) return;
        this.vocabulary.clear(); this.docCount = 0; this.classDocCounts = {};
        this.wordCounts = {}; this.wordTotals = {}; this.trainingData = [];
        this.corrections = state.corrections || {};
        if (Array.isArray(state.trainingData)) {
            for (const item of state.trainingData) {
                if (item && item.text && item.intent) this.train(item.text, item.intent, true);
            }
        }
    }
}

const classifier = new NaiveBayesClassifier();
classifier.importState({
    trainingData: [
        { text: 'close pane', intent: 'close_pane' },
        { text: 'close window', intent: 'close_pane' },
        { text: 'full screen', intent: 'toggle_fullscreen' },
        { text: 'maximize window', intent: 'toggle_fullscreen' },
        { text: 'zoom in', intent: 'zoom_in' },
        { text: 'zoom out', intent: 'zoom_out' },
        { text: 'reset zoom', intent: 'zoom_reset' },
        { text: 'equalize panes', intent: 'equalize_panes' },
        { text: 'go back', intent: 'go_back' },
        { text: 'go forward', intent: 'go_forward' },
        { text: 'reload pane', intent: 'reload_pane' },
        { text: 'open apps', intent: 'open_apps' },
        { text: 'import github', intent: 'import_github' },
        { text: 'smart sites', intent: 'open_smart_sites' },
        { text: 'open downloads', intent: 'open_downloads' },
        { text: 'open dev tools', intent: 'toggle_dev' },
        { text: 'reload app', intent: 'reload_app' }
    ],
        corrections: {
            pipe: 'type', pick: 'click', kick: 'click', clothes: 'close'
        }
    });

    // ---------- HUD, Beeps & Speech Synthesis ----------
    const VOICE_LANG = 'en-US';
    const LOCAL_VOICE_STORE = 'split-view:voice-local-on';
    const GEMINI_VOICE_STORE = 'split-view:voice-gemini-on';
    const VoiceSR = window.SpeechRecognition || window.webkitSpeechRecognition;
    let voiceRecognizer = null, voiceWanted = false, voiceBusy = false, voiceAwake = false;
    let voiceRestartTimer = null, voiceRestartDelay = 250, voiceSpeakFailsafe = null, voiceAudioCtx = null;

let voiceHudTimer = null;

function fmtMs(t0) {
    const ms = Math.max(0, performance.now() - t0);
    return (ms < 10 ? ms.toFixed(1) : Math.round(ms)) + 'ms';
}

function voiceHudShow(text, boom, autoHideMs = 0) {
    const hud = document.getElementById('voiceHud');
    if (!hud) return;
    clearTimeout(voiceHudTimer);
    voiceHudTimer = null;
    hud.textContent = text;
    hud.classList.add('show');
    hud.classList.toggle('boom', !!boom);
    if (autoHideMs > 0) {
        voiceHudTimer = setTimeout(voiceHudHide, autoHideMs);
    }
}
function voiceHudHide() {
    clearTimeout(voiceHudTimer);
    voiceHudTimer = null;
    const hud = document.getElementById('voiceHud');
    if (hud) hud.classList.remove('show', 'boom');
}

function playConfirmBeep() {
    try {
        if (!voiceAudioCtx) voiceAudioCtx = new (window.AudioContext || window.webkitAudioContext)();
        if (voiceAudioCtx.state === 'suspended') voiceAudioCtx.resume().catch(() => {});
        const osc = voiceAudioCtx.createOscillator(), gain = voiceAudioCtx.createGain();
        osc.type = 'sine'; osc.frequency.value = 660;
        gain.gain.setValueAtTime(0.0001, voiceAudioCtx.currentTime);
        gain.gain.exponentialRampToValueAtTime(0.22, voiceAudioCtx.currentTime + 0.02);
        gain.gain.exponentialRampToValueAtTime(0.0001, voiceAudioCtx.currentTime + 0.3);
        osc.connect(gain).connect(voiceAudioCtx.destination);
        osc.start(); osc.stop(voiceAudioCtx.currentTime + 0.35);
    } catch (e) {}
}

function voiceSpeak(text) {
    if (!window.speechSynthesis || !text) return;
    window.speechSynthesis.cancel();
    const u = new SpeechSynthesisUtterance(text);
    u.rate = 1.05; u.lang = VOICE_LANG;
    u.onstart = () => { voiceBusy = true; };
    u.onend = () => { clearTimeout(voiceSpeakFailsafe); setTimeout(() => { voiceBusy = false; }, 250); };
    u.onerror = () => { clearTimeout(voiceSpeakFailsafe); voiceBusy = false; };
    clearTimeout(voiceSpeakFailsafe);
    voiceSpeakFailsafe = setTimeout(() => { voiceBusy = false; }, Math.max(2500, text.length * 100));
    window.speechSynthesis.speak(u);
}

function applyPhoneticCorrections(raw) {
    let text = String(raw || '').toLowerCase().trim().replace(/[.!?,;]+$/g, '').trim();
    for (const [wrong, right] of Object.entries(classifier.corrections || {})) {
        text = text.replace(new RegExp(`\\b${wrong}\\b`, 'gi'), right);
    }
    return text;
}

// ---------- Unified Visual DOM Overlay & Pointer ----------
const UV_COLORS = { click: '#fbbf24', field: '#14b8a6', scroll: '#3b82f6', zoom: '#a78bfa' };
const UV_GLYPH = { click: '', field: ' ✎', scroll: ' ↕', zoom: ' ⤢' };
const UV_OS_SEL = 'button, [role="button"], input, textarea, select, a[href]';
let uvLayer = null, uvTargets = [], uvFrameTargets = [], uvTimer = null, osHighlightsOn = false;
let osPtrX = 400, osPtrY = 300, osPtrEl = null, osPtrHideTimer = null;

function osActiveFrame() {
    const f = B().getActiveFrame ? B().getActiveFrame() : document.querySelector('#panesWrapper iframe');
    return (f && f.contentWindow) ? f : null;
}

function osPointerMove(x, y, action) {
    if (typeof x !== 'number' || typeof y !== 'number' || isNaN(x) || isNaN(y)) return;
    osPtrX = Math.max(0, Math.min(window.innerWidth - 1, x));
    osPtrY = Math.max(0, Math.min(window.innerHeight - 1, y));
    if (!osPtrEl) {
        osPtrEl = document.createElement('div');
        osPtrEl.style.cssText = 'position:fixed;top:0;left:0;width:24px;height:24px;border-radius:50%;border:2px solid #fbbf24;background:rgba(245,158,11,0.35);pointer-events:none;z-index:2147483647;transform:translate(-50%,-50%);display:none;transition:left 0.2s,top 0.2s;';
        document.body.appendChild(osPtrEl);
    }
    osPtrEl.style.borderColor = action === 'type' ? '#14b8a6' : action === 'scroll' ? '#3b82f6' : '#fbbf24';
    osPtrEl.style.display = 'block';
    osPtrEl.style.left = osPtrX + 'px';
    osPtrEl.style.top = osPtrY + 'px';
    clearTimeout(osPtrHideTimer);
    osPtrHideTimer = setTimeout(() => { if (osPtrEl) osPtrEl.style.display = 'none'; }, 3500);
}

function uvEnsureLayer() {
    if (uvLayer && uvLayer.isConnected) return uvLayer;
    uvLayer = document.createElement('div');
    uvLayer.id = 'voiceOverlay';
    uvLayer.style.cssText = 'position:fixed;left:0;top:0;width:100vw;height:100vh;pointer-events:none;z-index:2147483000;overflow:hidden;display:none;';
    document.body.appendChild(uvLayer);
    return uvLayer;
}

function uvIsTextField(el) {
    if (el.tagName === 'TEXTAREA') return true;
    if (el.tagName !== 'INPUT') return false;
    return !/^(button|submit|reset|checkbox|radio|file|range|color|image|hidden)$/i.test(el.type || 'text');
}

function uvNorm(s) {
    const map = { zero:'0', one:'1', two:'2', three:'3', four:'4', five:'5', six:'6', seven:'7', eight:'8', nine:'9', ten:'10' };
    return String(s || '').toLowerCase().replace(/[^a-z0-9\s]+/g, ' ').replace(/\s+/g, ' ').trim()
        .split(' ').map(w => map[w] || w).join(' ').trim();
}

function uvOsTargets() {
    const out = [];
    const els = document.querySelectorAll(UV_OS_SEL);
    for (let i = 0; i < els.length && out.length < 100; i++) {
        const el = els[i];
        if (el.closest('#voiceOverlay, #teachModal')) continue;
        const r = el.getBoundingClientRect();
        if (r.width < 6 || r.height < 6 || r.bottom < 0 || r.right < 0 || r.top > window.innerHeight || r.left > window.innerWidth) continue;
        const st = getComputedStyle(el);
        if (st.visibility === 'hidden' || st.display === 'none' || st.opacity === '0') continue;
        const label = el.getAttribute('aria-label') || el.title || el.placeholder || el.innerText || el.value || '';
        out.push({
            src: 'os', el, kind: uvIsTextField(el) ? 'field' : 'click',
            label: String(label).replace(/\s+/g, ' ').trim().slice(0, 40),
            x: r.left, y: r.top, w: r.width, h: r.height
        });
    }
    return out;
}

function uvRebuild() {
    const list = uvOsTargets();
    const f = osActiveFrame();
    let fb = null;
    if (f) {
        fb = f.getBoundingClientRect();
        const rawZ = B().getActiveZoom ? B().getActiveZoom() : 1;
        const z = rawZ > 5 ? (rawZ / 100) : (rawZ || 1);
        if (fb.width > 0 && fb.height > 0) {
            for (const t of uvFrameTargets) {
                list.push({
                    src: 'frame', local: t.i, kind: t.kind, label: t.label,
                    x: fb.left + t.x * z, y: fb.top + t.y * z, w: t.w * z, h: t.h * z
                });
            }
        }
    }
    list.sort((a, b) => (Math.round(a.y / 24) - Math.round(b.y / 24)) || (a.x - b.x));
    const counts = {};
    list.forEach((t, idx) => {
        t.n = idx + 1;
        const generic = t.kind === 'scroll' || t.kind === 'zoom';
        let base = generic ? '' : uvNorm(t.label).split(' ').filter(Boolean).slice(0, 4).join(' ');
        let shown = generic ? '' : String(t.label || '').replace(/\s+/g, ' ').trim().slice(0, 26);
        if (!base) { base = t.kind === 'scroll' ? 'page' : t.kind === 'zoom' ? 'view' : t.kind === 'field' ? 'field' : 'button'; shown = base; }
        counts[base] = (counts[base] || 0) + 1;
        if (counts[base] > 1) { base += ' ' + counts[base]; shown += ' ' + counts[base]; }
        t.key = base; t.name = shown;
    });
    uvTargets = list;

    if (!osHighlightsOn) return;
    const layer = uvEnsureLayer();
    const frag = document.createDocumentFragment();
    uvTargets.forEach(t => {
        const col = UV_COLORS[t.kind] || '#fbbf24';
        const big = t.kind === 'scroll' || t.kind === 'zoom';
        const box = document.createElement('div');
        box.style.cssText = `position:absolute;box-sizing:border-box;left:${t.x}px;top:${t.y}px;width:${t.w}px;height:${t.h}px;border:${big ? '1px dashed ' : '2px solid '}${col};background:${col}${big ? '14' : '22'};`;
        const tag = document.createElement('span');
        tag.textContent = `${t.n} ${t.name}${UV_GLYPH[t.kind] || ''}`;
        tag.style.cssText = `position:absolute;${big ? 'top:2px;left:2px;' : 'top:-10px;left:0;'}max-width:180px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;height:15px;padding:0 4px;background:${col};color:#000;font:bold 10px/15px monospace;`;
        box.appendChild(tag);
        frag.appendChild(box);
    });
    layer.textContent = '';
    layer.appendChild(frag);
}

let uvFreshScanResolve = null, lastFrameClickT0 = 0;

function uvScan() {
    const f = osActiveFrame();
    if (f) { try { f.contentWindow.postMessage({ type: 'voice-scan' }, '*'); } catch (e) {} }
    else uvFrameTargets = [];
    uvRebuild();
}

async function uvFreshScan() {
    uvFrameTargets = [];
    const f = osActiveFrame();
    if (!f) { uvRebuild(); return; }
    await new Promise(resolve => {
        let done = false;
        const finish = () => {
            if (done) return;
            done = true;
            if (uvFreshScanResolve === finish) uvFreshScanResolve = null;
            clearTimeout(tid);
            resolve();
        };
        uvFreshScanResolve = finish;
        const tid = setTimeout(finish, 180);
        try { f.contentWindow.postMessage({ type: 'voice-scan' }, '*'); } catch (e) { finish(); }
    });
    uvRebuild();
}

function osSetHighlights(on, silent) {
    osHighlightsOn = !!on;
    uvEnsureLayer().style.display = on ? '' : 'none';
    document.getElementById('btn-eai-overlay')?.classList.toggle('on', osHighlightsOn);
    if (!uvTimer) {
        uvTimer = setInterval(uvScan, 2500);
        window.addEventListener('resize', uvRebuild);
    }
    uvScan();
    if (!silent) {
        voiceHudShow(on ? `Showing ${uvTargets.length} DOM targets` : 'Overlay hidden', true);
        setTimeout(voiceHudHide, 1600);
    }
}

function uvFind(query, kinds) {
    const q = uvNorm(query);
    if (!q) return 0;
    const pool = uvTargets.filter(t => !kinds || kinds.includes(t.kind));
    const pick = fn => { const h = pool.find(fn); return h ? h.n : 0; };
    return pick(t => t.key === q)
        || pick(t => t.key.startsWith(q + ' '))
        || pick(t => (' ' + t.key + ' ').includes(' ' + q + ' '))
        || (/^\d+$/.test(q) ? pick(t => t.n === parseInt(q, 10)) : 0);
}

function uvAct(n, action, extra = {}) {
    if (action === 'press' && !n) {
        const af = osActiveFrame();
        const k = String(extra.key || 'Enter');
        if (af) af.contentWindow.postMessage({ type: 'voice-act', index: 0, action: 'press', key: k }, '*');
        else if (document.activeElement) document.activeElement.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true }));
        return true;
    }
    const t = uvTargets.find(x => x.n === n);
    if (!t) return false;
        if (t.src === 'frame') {
        const f = osActiveFrame();
        if (!f) return false;
        f.contentWindow.postMessage({ type: 'voice-act', index: t.local, action, text: extra.text, direction: extra.direction, amount: extra.amount, key: extra.key, submit: !!extra.submit }, '*');
        if (!extra.silentHud) {
            const msTxt = extra.t0 ? ` · ${fmtMs(extra.t0)}` : '';
            voiceHudShow(`${action} #${n} (${t.name})${msTxt}`, true, 1800);
        }
        return true;
    }
    const el = t.el;
    osPointerMove(t.x + t.w / 2, t.y + t.h / 2, action);
    if (action === 'click') { el.focus(); el.click(); }
    else if (action === 'focus') { el.focus(); }
    else if ((action === 'type' || action === 'clear') && uvIsTextField(el)) {
        el.focus();
        el.value = action === 'clear' ? '' : String(extra.text || '');
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
        if (action === 'type' && extra.submit) el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    }
    return true;
}

// ---------- Gemini Vision + Multi-Step Agent ----------
let geminiBusy = false;

function getGeminiKey(forceAsk) {
    let key = localStorage.getItem(GEMINI_KEY_STORE) || GEMINI_API_KEY;
    if (forceAsk || !key) {
        const typed = prompt('Gemini API Key:', key);
        if (typed !== null) { key = typed.trim(); localStorage.setItem(GEMINI_KEY_STORE, key); }
    }
    return key;
}

async function geminiScreenshot() {
    try {
        const url = await chrome.tabs.captureVisibleTab({ format: 'jpeg', quality: 60 });
        return url.split(',')[1] || null;
    } catch (e) { return null; }
}

function buildOsContext() {
    const sites = (B().getSites ? B().getSites() : []).slice(0, 40).map(s => s.name || s.url).join(', ') || 'none';
    return `EXT OS Split-Pane Shell\nSaved sites: ${sites}`;
}

async function askGemini(command, t0 = performance.now()) {
    if (geminiBusy) return 'stop';
    if (typeof navigator !== 'undefined' && navigator.onLine === false) {
        voiceHudShow(`⚠️ Offline (local only) · ${fmtMs(t0)}`, true, 1800);
        return 'unavailable';
    }
    await syncGeminiKeyFromCloud(); const key = getGeminiKey(false);
    if (!key) return 'unavailable';
    geminiBusy = true;
    try {
        await uvFreshScan();
        const seen = uvTargets.slice(0, 220);
        const sx = v => Math.round(v / window.innerWidth * 1000);
        const sy = v => Math.round(v / window.innerHeight * 1000);
        const list = seen.map(t => `${t.n}|${t.kind}|${t.name}|${sx(t.x + t.w / 2)},${sy(t.y + t.h / 2)}|${t.src}`).join('\n');
        const shot = await geminiScreenshot();
        voiceHudShow(shot ? '🤖 Gemini analyzing screen…' : '🤖 Gemini reading DOM…', false);

        const parts = [{
            text: `You are an autonomous browser OS agent inside EXT OS. User said: ${JSON.stringify(command)}\n${buildOsContext()}\n` +
                `Targets (n|kind|name|x,y|src):\n${list}\n\n` +
                `Reply JSON only: {"ignore":boolean,"say":string,"os":{"open_site":string,"open_url":string,"intent":string},` +
                `"steps":[{"n":number,"label":string,"action":"click"|"type"|"focus"|"clear"|"scroll"|"zoom"|"press","text":string,"submit":boolean,"key":string,"direction":"up"|"down"|"left"|"right"|"in"|"out"}]}`
        }];
        if (shot) parts.push({ inline_data: { mime_type: 'image/jpeg', data: shot } });

                const reqBody = JSON.stringify({ contents: [{ parts }], generationConfig: { responseMimeType: 'application/json' } });
        let data = null, lastErr = null;
        for (const model of GEMINI_MODELS) {
            const ctl = new AbortController();
            const timer = setTimeout(() => ctl.abort(), 15000);
            try {
                const res = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json', 'x-goog-api-key': key },
                    body: reqBody,
                    signal: ctl.signal
                });
                if (!res.ok) {
                    lastErr = new Error('HTTP ' + res.status);
                    if (res.status === 503 || res.status === 429 || res.status === 404) continue;
                    throw lastErr;
                }
                data = await res.json();
                break;
            } catch (e) {
                lastErr = e;
            } finally { clearTimeout(timer); }
        }
        if (!data) throw (lastErr || new Error('Gemini unavailable'));

        const raw = data?.candidates?.[0]?.content?.parts?.map(p => p.text || '').join('') || '';
        const ans = JSON.parse(raw.replace(/```json|```/g, '').trim());
        if (ans.ignore) { voiceHudHide(); return 'stop'; }

        let acted = false;
        if (ans.os) {
            if (ans.os.open_site && B().openSiteByQuery && B().openSiteByQuery(ans.os.open_site)) acted = true;
            if (ans.os.open_url && openSmartUrl(ans.os.open_url)) acted = true;
            if (ans.os.intent && await executeSingleIntent(ans.os.intent)) acted = true;
        }
        const steps = Array.isArray(ans.steps) ? ans.steps.slice(0, 5) : [];
        for (let i = 0; i < steps.length; i++) {
            const st = steps[i] || {};
            const act = st.action || 'click';
            if (act === 'press' && !Number(st.n)) { uvAct(0, 'press', { key: st.key || 'Enter' }); acted = true; continue; }
            if (i > 0) await new Promise(r => setTimeout(r, 350));
            await uvFreshScan();
            let n = Number(st.n || 0);
            if (!uvTargets.find(t => t.n === n) && st.label) n = uvFind(st.label);
            const target = uvTargets.find(t => t.n === n);
            if (!target) break;
            if (GEMINI_RISKY.test(target.label) && !confirm(`Gemini wants to ${act} "${target.name}". Allow?`)) break;
            if (uvAct(target.n, act, { text: st.text, direction: st.direction, key: st.key, submit: !!st.submit, silentHud: true })) acted = true;
        }
        if (ans.say) { voiceHudShow(`🤖 ${ans.say} · ${fmtMs(t0)}`, true, 3000); voiceSpeak(ans.say); return 'done'; }
        if (acted) { voiceHudShow(`🤖 Done · ${fmtMs(t0)}`, true, 2200); return 'done'; }
        return 'stop';
    } catch (err) {
        toast(`⚠️ Gemini error (${fmtMs(t0)}): ` + err.message, 4000);
        return 'unavailable';
    } finally { geminiBusy = false; }
}

// ---------- Teach Mode (Imitation Learning) ----------
let teachModeActive = false, teachPhase = 0, pendingLearnPhrase = null, pendingLearnActions = [];

function describeIntent(intent) {
    return String(intent || '').split(' -> ').map(s => s.trim().replace(/^click_/, 'click ').replace(/_/g, ' ')).join(', then ');
}

function registerManualAction(intent) {
    if (!teachModeActive || teachPhase !== 2 || !intent) return;
    pendingLearnActions.push(intent);
    const box = document.getElementById('teachActionsDisplay');
    if (box) {
        const d = document.createElement('div');
        d.textContent = `${pendingLearnActions.length}. ${describeIntent(intent)}`;
        box.appendChild(d);
    }
    voiceHudShow(`Recorded step ${pendingLearnActions.length}: ${describeIntent(intent)}`, true);
}

document.addEventListener('click', (e) => {
    if (!teachModeActive || teachPhase !== 2) return;
    if (e.target.closest('#teachModal, #btn-teach, #voiceHud')) return;
    const el = e.target.closest('button, [role="button"], a, .mgr-item');
    if (!el) return;
    const lbl = el.id || (el.title || el.innerText || '').trim().toLowerCase().slice(0, 25);
    if (lbl) registerManualAction('click_' + lbl);
}, true);

async function teachModel(phrase, intent) {
    const t0 = performance.now();
    const clean = String(phrase || '').trim().toLowerCase();
    if (!clean || !intent) return false;
    classifier.removePhrase(clean);
    classifier.train(clean, intent, true);
    await trainSemanticPhrase(clean, intent);
    const semState = exportSemanticState();
    saveSemanticCache(semState);
    const ms = fmtMs(t0);
    toast(`🧠 Learned: "${clean}" → ${describeIntent(intent)} · ${ms}`, 3500);
    voiceHudShow(`🧠 Learned "${clean}" · ${ms}`, true, 2200);
    voiceSpeak(`Learned ${clean}.`);
    fbPut(BRAIN_URL, classifier.exportState());
    fbPut(SEMANTIC_URL, semState);
    return true;
}

function startTeachMode() {
    teachModeActive = true; teachPhase = 1; pendingLearnPhrase = null; pendingLearnActions = [];
    const modal = document.getElementById('teachModal');
    const disp = document.getElementById('teachPhraseDisplay');
    const acts = document.getElementById('teachActionsDisplay');
    if (modal) { modal.classList.add('open'); modal.style.pointerEvents = ''; modal.style.background = ''; }
    if (acts) acts.innerHTML = '';
    if (disp) { disp.contentEditable = 'true'; disp.textContent = ''; disp.focus(); }
    voiceHudShow('🎓 Say or type the phrase, then press Enter…', true);
    if (VoiceSR && !voiceWanted) voiceStart();
}

function teachLockPhrase(phrase) {
    const clean = String(phrase || '').trim().toLowerCase();
    if (!clean || teachPhase !== 1) return;
    pendingLearnPhrase = clean;
    teachPhase = 2;
    const modal = document.getElementById('teachModal');
    const disp = document.getElementById('teachPhraseDisplay');
    if (disp) { disp.contentEditable = 'false'; disp.textContent = `"${clean}"`; }
    if (modal) {
        modal.style.background = 'transparent';
        modal.style.pointerEvents = 'none';
        const card = modal.querySelector('.eai-card');
        if (card) card.style.pointerEvents = 'auto';
    }
    voiceHudShow(`Phrase "${clean}" set. Click actions, then press Done or say "done".`, true);
}

function teachFinish(save) {
    const phrase = pendingLearnPhrase, actions = pendingLearnActions.slice();
    teachModeActive = false; teachPhase = 0; pendingLearnPhrase = null; pendingLearnActions = [];
    const modal = document.getElementById('teachModal');
    if (modal) { modal.classList.remove('open'); modal.style.pointerEvents = ''; modal.style.background = ''; }
    if (save && phrase && actions.length) teachModel(phrase, actions.join(' -> '));
    else voiceHudHide();
}

// ---------- Intent Execution (Mapped to EXT OS Split-Pane Shell) ----------
function openSmartUrl(raw) {
    const clean = String(raw || '').trim();
    if (!clean) return false;
    const full = /^https?:\/\//i.test(clean) ? clean : 'https://' + clean;
    recordSiteVisit(full);
    return B().openUrl ? B().openUrl(full) : false;
}

async function executeSingleIntent(intent) {
    if (!intent) return false;
    if (intent.startsWith('app_')) {
        const q = intent.slice(4);
        if (B().openSiteByQuery && B().openSiteByQuery(q)) return true;
    }
    if (intent.startsWith('url_')) return openSmartUrl(intent.slice(4));
    if (intent.startsWith('click_')) {
        const tgt = intent.slice(6);
        const byId = document.getElementById(tgt);
        if (byId) { byId.click(); return true; }
        await uvFreshScan();
        const n = uvFind(tgt, ['click', 'field']);
        if (n) return uvAct(n, 'click');
        const f = osActiveFrame();
        if (f) { f.contentWindow.postMessage({ type: 'voice-click', text: tgt }, '*'); return true; }
        return false;
    }
    if (intent.startsWith('type_')) {
        const f = osActiveFrame();
        if (f) { f.contentWindow.postMessage({ type: 'voice-type', text: intent.slice(5).replace(/_/g, ' ') }, '*'); return true; }
        return false;
    }
    if (intent.startsWith('scroll_')) {
        const f = osActiveFrame();
        if (f) { f.contentWindow.postMessage({ type: 'voice-scroll', direction: intent.slice(7), amount: 450 }, '*'); return true; }
        return false;
    }

    switch (intent) {
        case 'close_pane':
        case 'close_window': return B().closeActivePane ? B().closeActivePane() : false;
        case 'toggle_fullscreen':
        case 'maximize_window': return B().toggleFullscreen ? B().toggleFullscreen() : false;
        case 'zoom_in': return B().zoomStep ? B().zoomStep(1) : false;
        case 'zoom_out': return B().zoomStep ? B().zoomStep(-1) : false;
        case 'zoom_reset': return B().zoomReset ? B().zoomReset() : false;
        case 'equalize_panes': return B().equalizeLayout ? B().equalizeLayout() : false;
        case 'go_back': return B().go ? B().go('back') : false;
        case 'go_forward': return B().go ? B().go('forward') : false;
        case 'reload_pane': return B().reloadPane ? B().reloadPane() : false;
        case 'open_apps':
        case 'open_start': document.getElementById('mgrFab')?.click(); return true;
        case 'import_github': document.getElementById('githubImportModal')?.classList.add('open'); return true;
        case 'open_smart_sites': renderSmartSitesList(); document.getElementById('smartSitesModal')?.classList.add('open'); return true;
        case 'open_downloads': openDownloadsModal(); return true;
        case 'toggle_dev': document.getElementById('cxBtn')?.click(); return true;
        case 'toggle_overlay': osSetHighlights(!osHighlightsOn); return true;
        case 'reload_app':
            chrome.runtime.sendMessage({ type: 'RELOAD_APP' }, () => { void chrome.runtime.lastError; });
            return true;
        default: return false;
    }
}

async function executeLearnedIntent(intent) {
    if (!intent) return false;
    if (intent.includes(' -> ')) {
        const steps = intent.split(' -> ');
        for (let i = 0; i < steps.length; i++) {
            await executeSingleIntent(steps[i].trim());
            if (i < steps.length - 1) await new Promise(r => setTimeout(r, 450));
        }
        return true;
    }
    return executeSingleIntent(intent);
}

// ---------- Universal Voice Dictation ----------
let dictationActive = false, dictationCommitted = '', dictationTimer = null;

function voiceTypeToActive(text) {
    const el = document.activeElement;
    if (el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.isContentEditable)) {
        if (el.isContentEditable) el.textContent = text; else el.value = text;
        el.dispatchEvent(new Event('input', { bubbles: true }));
        return;
    }
    const f = osActiveFrame();
    if (f) f.contentWindow.postMessage({ type: 'voice-type', text }, '*');
}

function dictationStart(initial) {
    dictationActive = true;
    dictationCommitted = String(initial || '').trim();
    if (dictationCommitted) voiceTypeToActive(dictationCommitted);
    voiceHudShow(`✍️ Writing: ${dictationCommitted || 'speak now…'}`, true);
    clearTimeout(dictationTimer);
    dictationTimer = setTimeout(dictationStop, 4500);
}

function dictationStop() {
    dictationActive = false;
    clearTimeout(dictationTimer);
    voiceHudShow('✅ Stopped writing', true);
    setTimeout(voiceHudHide, 1200);
}

// ---------- Speech Recognition Core ----------
function voiceHandleResult(e) {
    if (voiceBusy) return;

    if (teachModeActive) {
        for (let i = e.resultIndex; i < e.results.length; i++) {
            const r = e.results[i];
            const raw = (r[0]?.transcript || '').trim().toLowerCase();
            if (!raw || !r.isFinal) continue;
            if (teachPhase === 1) { teachLockPhrase(applyPhoneticCorrections(raw)); return; }
            if (teachPhase === 2) {
                if (/^(done|save|finish|finished)$/.test(raw)) { teachFinish(true); return; }
                if (/^(cancel|stop)$/.test(raw)) { teachFinish(false); return; }
            }
        }
        return;
    }

    if (dictationActive) {
        for (let i = e.resultIndex; i < e.results.length; i++) {
            const r = e.results[i];
            const raw = (r[0]?.transcript || '').trim();
            if (!raw) continue;
            clearTimeout(dictationTimer);
            dictationTimer = setTimeout(dictationStop, 4500);
            if (r.isFinal) {
                const norm = applyPhoneticCorrections(raw);
                if (/^(stop writing|stop typing|done|stop)$/.test(norm)) { dictationStop(); return; }
                dictationCommitted = dictationCommitted ? dictationCommitted + ' ' + raw : raw;
                voiceTypeToActive(dictationCommitted);
                voiceHudShow(`✍️ ${dictationCommitted}`, true);
            } else {
                const preview = dictationCommitted ? dictationCommitted + ' ' + raw : raw;
                voiceTypeToActive(preview);
                voiceHudShow(`✍️ ${preview}`, false);
            }
        }
        return;
    }

            for (let i = e.resultIndex; i < e.results.length; i++) {
            const res = e.results[i];
            if (!res.isFinal) { voiceHudShow(res[0]?.transcript?.trim() || 'Listening…', false); continue; }
            const t0 = performance.now();
            const text = applyPhoneticCorrections(res[0]?.transcript || '');
            if (!text) continue;
            const nowMs = Date.now();
            if (text === lastVoiceFinalText && nowMs - lastVoiceFinalAt < 800) continue;
            lastVoiceFinalText = text;
            lastVoiceFinalAt = nowMs;

            if (/^(3[\s-]*6[\s-]*9|three[\s-]+six[\s-]+nine|three[\s-]+sixty[\s-]*nine)$/.test(text)) {
                startTeachMode();
                voiceHudShow(`🎓 Teach Mode · ${fmtMs(t0)}`, true);
                return;
            }

            // Fast local scroll commands
            const scm = text.match(/^(?:scroll|move|page)\s+(up|down|left|right)$/);
            if (scm) {
                executeSingleIntent('scroll_' + scm[1]);
                voiceHudShow(`↕️ Scroll ${scm[1]} · ${fmtMs(t0)}`, true, 1600);
                return;
            }

        // Show/hide DOM labels
        if (/^(show|turn on)\s+(numbers|labels|overlay)$/.test(text)) {
            osSetHighlights(true, true);
            voiceHudShow(`👁️ Showing ${uvTargets.length} targets · ${fmtMs(t0)}`, true, 2000);
            return;
        }
        if (/^(hide|turn off)\s+(numbers|labels|overlay)$/.test(text)) {
            osSetHighlights(false, true);
            voiceHudShow(`👁️ Overlay hidden · ${fmtMs(t0)}`, true, 2000);
            return;
        }

        // Taught phrases always win
        const learned = classifier.matchTrained(text);
        if (learned) {
            (async () => {
                await executeLearnedIntent(learned.intent);
                voiceHudShow(`🎓 ${describeIntent(learned.intent)} · ${fmtMs(t0)}`, true, 2000);
            })();
            return;
        }

        // Direct Gemini trigger
        const gm = text.match(/^(?:hey\s+|ok\s+)?gemini\s+(.+)/);
        if (gm) {
            if (gm[1] === 'key') getGeminiKey(true);
            else askGemini(gm[1], t0);
            return;
        }

        // Write / Dictation
        if (/^(write|type|dictate)$/.test(text)) {
            dictationStart('');
            voiceHudShow(`✍️ Writing · ${fmtMs(t0)}`, true);
            return;
        }
        const wm = text.match(/^(?:write|type|dictate)\s+(.+)/);
        if (wm) {
            dictationStart(wm[1]);
            voiceHudShow(`✍️ ${wm[1]} · ${fmtMs(t0)}`, true);
            return;
        }

        // YouTube play macro
        const yt = text.match(/^(?:play|search youtube for)\s+(.+?)(?:\s+on youtube)?$/);
        if (yt) {
            openSmartUrl('https://www.youtube.com/results?search_query=' + encodeURIComponent(yt[1].trim()));
            [2000, 4000, 6500].forEach(ms => setTimeout(() => {
                const f = osActiveFrame();
                if (f) f.contentWindow.postMessage({ type: 'voice-click', text: 'video-title' }, '*');
            }, ms));
            voiceHudShow(`▶️ Playing ${yt[1]} · ${fmtMs(t0)}`, true, 2200);
            return;
        }

        // Google search macro
        const gs = text.match(/^search google for\s+(.+)$/);
        if (gs) {
            openSmartUrl('https://www.google.com/search?q=' + encodeURIComponent(gs[1].trim()));
            voiceHudShow(`🔍 ${gs[1].trim()} · ${fmtMs(t0)}`, true, 2000);
            return;
        }

        // Open website
        const om = text.match(/^(?:open|visit|go to)\s+(?:site\s+)?([a-z0-9.-]+\.[a-z]{2,})$/);
        if (om) {
            openSmartUrl(om[1]);
            voiceHudShow(`🌐 ${om[1]} · ${fmtMs(t0)}`, true, 2000);
            return;
        }

        // Click command
        const cm = text.match(/^(?:click|tap|press)\s+(.+)$/);
        if (cm) {
            (async () => {
                await uvFreshScan();
                const n = uvFind(cm[1], ['click', 'field']);
                if (n) {
                    uvAct(n, 'click', { t0, silentHud: true });
                    voiceHudShow(`✅ Clicked ${cm[1]} · ${fmtMs(t0)}`, true, 2000);
                    return;
                }
                const resG = await askGemini('click ' + cm[1], t0);
                if (resG === 'unavailable') {
                    const f = osActiveFrame();
                    if (f) {
                        lastFrameClickT0 = t0;
                        f.contentWindow.postMessage({ type: 'voice-click', text: cm[1] }, '*');
                    } else {
                        voiceHudShow(`⚠️ Not found: ${cm[1]} · ${fmtMs(t0)}`, true, 2000);
                    }
                }
            })();
            return;
        }

        // Open saved EXT OS site by name
        const openHit = text.match(/^(?:open|launch)\s+(.+)$/);
        if (openHit && B().openSiteByQuery && B().openSiteByQuery(openHit[1])) {
            voiceHudShow(`🚀 Opened ${openHit[1]} · ${fmtMs(t0)}`, true, 2000);
            return;
        }

        // Local Naive Bayes -> Local WASM MiniLM -> Gemini Vision Agent
        const pred = classifier.classify(text);
        if (pred && pred.intent && pred.confidence > 0.35) {
            (async () => {
                await executeLearnedIntent(pred.intent);
                voiceHudShow(`⚡ ${pred.intent.replace(/_/g, ' ')} · ${fmtMs(t0)}`, true, 2000);
            })();
            return;
        }

                (async () => {
            const sem = await matchSemanticPhrase(text);
            if (sem) {
                const ran = await executeLearnedIntent(sem.intent);
                const tag = sem.source === 'gemini' ? 'cloud' : (sem.backend || 'wasm');
                voiceHudShow(`🧠 ${describeIntent(sem.intent)} (${Math.round(sem.confidence * 100)}% ${tag}) · ${fmtMs(t0)}`, true, 2200);
                if (ran && sem.source === 'gemini' && sem.confidence >= 0.85) {
                    trainSemanticPhrase(text, sem.intent).then(() => {
                        const state = exportSemanticState();
                        saveSemanticCache(state);
                        return fbPut(SEMANTIC_URL, state);
                    }).catch(() => {});
                }
                return;
            }
            if (isGeminiCoolingDown()) {
                voiceHudShow(`❓ "${text}" (cloud busy) · ${fmtMs(t0)}`, true, 2000);
                return;
            }
            await askGemini(text, t0);
        })();
    }
}

function updateVoiceToggleButtons() {
    const localBtn = document.getElementById('btn-eai-voice');
    if (localBtn) {
        localBtn.classList.toggle('on', !!voiceWanted);
        localBtn.setAttribute('aria-pressed', voiceWanted ? 'true' : 'false');
        localBtn.title = voiceWanted ? 'Local Voice Command: ON (click to turn OFF)' : 'Local Voice Command: OFF (click to turn ON)';
    }
    const gemBtn = document.getElementById('btn-gemini-live');
    if (gemBtn) {
        gemBtn.classList.toggle('live', !!liveRunning);
        gemBtn.setAttribute('aria-pressed', liveRunning ? 'true' : 'false');
        gemBtn.title = liveRunning ? 'Gemini Voice: ON (click to turn OFF)' : 'Gemini Voice: OFF (click to turn ON)';
    }
}

function buildVoiceRecognizer() {
    const rec = new VoiceSR();
    rec.lang = VOICE_LANG;
    rec.continuous = true;
    rec.interimResults = true;
    rec.onstart = () => {
        voiceRecognizing = true;
        voiceRestartDelay = 250;
    };
    rec.onresult = voiceHandleResult;
    rec.onerror = (ev) => {
        const err = ev && ev.error;
        if (err === 'not-allowed' || err === 'service-not-allowed') {
            voiceWanted = false;
            voiceRecognizing = false;
            clearTimeout(voiceRestartTimer);
            try { localStorage.setItem(LOCAL_VOICE_STORE, 'false'); } catch (e) {}
            updateVoiceToggleButtons();
            voiceHudShow('⚠️ Mic blocked — tap 🎤 to allow', true, 3000);
            return;
        }
        voiceRestartDelay = Math.min(2000, Math.max(400, voiceRestartDelay * 1.5));
    };
    rec.onend = () => {
        voiceRecognizing = false;
        if (!voiceWanted) return;
        clearTimeout(voiceRestartTimer);
        voiceRestartTimer = setTimeout(() => {
            if (!voiceWanted || voiceRecognizing) return;
            try {
                voiceRecognizer.start();
            } catch (e) {
                voiceRecognizer = buildVoiceRecognizer();
                try { voiceRecognizer.start(); } catch (e2) {}
            }
        }, voiceRestartDelay);
    };
    return rec;
}

function voiceStart() {
    if (!VoiceSR) {
        try { localStorage.setItem(LOCAL_VOICE_STORE, 'false'); } catch (e) {}
        updateVoiceToggleButtons();
        toast('SpeechRecognition not supported', 3000);
        return;
    }
    voiceWanted = true;
    voiceAwake = true;
    voiceBusy = false;
    voiceRestartDelay = 250;
    try { localStorage.setItem(LOCAL_VOICE_STORE, 'true'); } catch (e) {}
    updateVoiceToggleButtons();
    if (!voiceRecognizer) voiceRecognizer = buildVoiceRecognizer();
    if (!voiceRecognizing) {
        try {
            voiceRecognizer.start();
        } catch (e) {
            voiceRecognizer = buildVoiceRecognizer();
            try { voiceRecognizer.start(); } catch (e2) {}
        }
    }
    voiceHudShow('🎤 Local Voice ON', true, 1800);
}

function voiceStop() {
    voiceWanted = false;
    voiceAwake = false;
    try { localStorage.setItem(LOCAL_VOICE_STORE, 'false'); } catch (e) {}
    clearTimeout(voiceRestartTimer);
    updateVoiceToggleButtons();
    try { voiceRecognizer && voiceRecognizer.abort(); } catch (e) {}
    voiceHudHide();
}

// ---------- Gemini Live API (Real-Time Voice + Screen + Tools) ----------
let liveWs = null, liveStream = null, liveInCtx = null, liveProc = null, liveOutCtx = null;
let liveNextPlayTime = 0, liveActiveSources = [], liveScreenTimer = null, liveRunning = false, liveWasVoice = false;

function liveBytesToBase64(bytes) {
    let bin = '';
    for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    return btoa(bin);
}

function liveStopAudioOut() {
    for (const s of liveActiveSources) { try { s.stop(); } catch (e) {} }
    liveActiveSources = [];
    if (liveOutCtx) liveNextPlayTime = liveOutCtx.currentTime;
}

function livePlayPcm24k(base64) {
    if (!liveOutCtx) liveOutCtx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 24000 });
    if (liveOutCtx.state === 'suspended') liveOutCtx.resume().catch(() => {});
    const bin = atob(base64);
    const pcm = new Int16Array(bin.length / 2);
    for (let i = 0; i < bin.length; i += 2) pcm[i / 2] = (bin.charCodeAt(i) & 0xff) | ((bin.charCodeAt(i + 1) & 0xff) << 8);
    const f32 = new Float32Array(pcm.length);
    for (let i = 0; i < pcm.length; i++) f32[i] = pcm[i] / 32768;
    const buf = liveOutCtx.createBuffer(1, f32.length, 24000);
    buf.getChannelData(0).set(f32);
    const src = liveOutCtx.createBufferSource();
    src.buffer = buf; src.connect(liveOutCtx.destination);
    const startAt = Math.max(liveOutCtx.currentTime + 0.02, liveNextPlayTime);
    src.start(startAt); liveNextPlayTime = startAt + buf.duration;
    liveActiveSources.push(src);
}

async function liveRunTool(fc) {
    const t0 = performance.now();
    const args = fc.args || {};
    let out = { ok: false };
    if (fc.name === 'get_targets') {
        await uvFreshScan();
        out = { targets: uvTargets.slice(0, 150).map(t => `${t.n}|${t.kind}|${t.name}`).join('\n') || 'none' };
    } else if (fc.name === 'ui_action') {
        await uvFreshScan();
        let n = Number(args.n || 0);
        if (!n && args.label) n = uvFind(args.label);
        const t = uvTargets.find(x => x.n === n);
        if (!t) out = { ok: false, error: 'target not found' };
        else if (GEMINI_RISKY.test(t.label) && !confirm(`Gemini Live: ${args.action} "${t.name}"?`)) out = { ok: false, error: 'declined' };
        else out = { ok: uvAct(t.n, args.action || 'click', Object.assign({}, args, { t0, silentHud: true })) };
    } else if (fc.name === 'window_action') {
        if (args.url) out = { ok: openSmartUrl(args.url) };
        else if (args.app_name && B().openSiteByQuery) out = { ok: !!B().openSiteByQuery(args.app_name) };
        else if (args.intent) out = { ok: await executeSingleIntent(args.intent) };
    } else if (fc.name === 'teach_command') {
        out = { ok: await teachModel(args.phrase, args.intent) };
    }
    out.elapsed_ms = Math.round(performance.now() - t0);
    voiceHudShow(`⚡ ${fc.name} · ${fmtMs(t0)}`, true, 2000);
    return out;
}

async function geminiLiveStart() {
    if (liveRunning) return;
    await syncGeminiKeyFromCloud(); const key = getGeminiKey(false);
    if (!key) {
        try { localStorage.setItem(GEMINI_VOICE_STORE, 'false'); } catch (e) {}
        updateVoiceToggleButtons();
        return;
    }
    liveRunning = true;
    try { localStorage.setItem(GEMINI_VOICE_STORE, 'true'); } catch (e) {}
    updateVoiceToggleButtons();
    voiceHudShow('🎙️ Connecting Gemini Voice…', true);

    try {
        liveStream = await navigator.mediaDevices.getUserMedia({ audio: { sampleRate: 16000, channelCount: 1, echoCancellation: true, noiseSuppression: true } });
    } catch (err) { toast('❌ Mic error: ' + err.message, 4000); geminiLiveStop(); return; }

    const wsUrl = `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${encodeURIComponent(key)}`;
    liveWs = new WebSocket(wsUrl);
    liveWs.onopen = () => {
        liveWs.send(JSON.stringify({
            setup: {
                model: `models/${GEMINI_LIVE_MODEL}`,
                generationConfig: { responseModalities: ['AUDIO'] },
                inputAudioTranscription: {},
                outputAudioTranscription: {},
                systemInstruction: { parts: [{ text: 'You are a live voice assistant inside EXT OS. ' + buildOsContext() + '. Use get_targets and ui_action to interact with web pages, window_action for sites/panes, teach_command to learn shortcuts.' }] },
                tools: [{
                    functionDeclarations: [
                        { name: 'get_targets', description: 'Scan DOM and return numbered UI targets' },
                        { name: 'ui_action', description: 'Act on a UI target', parameters: { type: 'OBJECT', properties: { n: { type: 'INTEGER' }, label: { type: 'STRING' }, action: { type: 'STRING' }, text: { type: 'STRING' }, submit: { type: 'BOOLEAN' }, key: { type: 'STRING' }, direction: { type: 'STRING' } }, required: ['action'] } },
                        { name: 'window_action', description: 'Open site/url or run EXT OS intent', parameters: { type: 'OBJECT', properties: { app_name: { type: 'STRING' }, url: { type: 'STRING' }, intent: { type: 'STRING' } } } },
                        { name: 'teach_command', description: 'Teach a voice shortcut', parameters: { type: 'OBJECT', properties: { phrase: { type: 'STRING' }, intent: { type: 'STRING' } }, required: ['phrase', 'intent'] } }
                    ]
                }]
            }
        }));
    };
    liveWs.onmessage = async (ev) => {
        let msg;
        try { msg = JSON.parse(ev.data instanceof Blob ? await ev.data.text() : ev.data); } catch (e) { return; }
        if (msg.setupComplete) {
            voiceHudShow('🎙️ Gemini Live Active', true);
            liveInCtx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 16000 });
            await liveInCtx.audioWorklet.addModule(chrome.runtime.getURL('pcm-worklet.js'));
            const source = liveInCtx.createMediaStreamSource(liveStream);
            liveProc = new AudioWorkletNode(liveInCtx, 'pcm-worklet');
            liveProc.port.onmessage = (pe) => {
                if (!liveWs || liveWs.readyState !== 1) return;
                liveWs.send(JSON.stringify({ realtimeInput: { audio: { data: liveBytesToBase64(new Uint8Array(pe.data)), mimeType: 'audio/pcm;rate=16000' } } }));
            };
            source.connect(liveProc);
            liveScreenTimer = setInterval(async () => {
                if (!liveWs || liveWs.readyState !== 1) return;
                const shot = await geminiScreenshot();
                if (shot && liveWs && liveWs.readyState === 1) liveWs.send(JSON.stringify({ realtimeInput: { video: { data: shot, mimeType: 'image/jpeg' } } }));
            }, 1500);
            return;
        }
        if (msg.serverContent) {
            if (msg.serverContent.interrupted) liveStopAudioOut();
            if (msg.serverContent.inputTranscription?.text) voiceHudShow('🗣️ ' + msg.serverContent.inputTranscription.text.trim(), false);
            if (msg.serverContent.outputTranscription?.text) voiceHudShow('🤖 ' + msg.serverContent.outputTranscription.text.trim(), false);
            for (const p of (msg.serverContent.modelTurn?.parts || [])) {
                if (p.inlineData?.data && String(p.inlineData.mimeType || '').startsWith('audio/pcm')) livePlayPcm24k(p.inlineData.data);
            }
        }
        if (msg.toolCall?.functionCalls) {
            const functionResponses = [];
            for (const fc of msg.toolCall.functionCalls) functionResponses.push({ id: fc.id, name: fc.name, response: await liveRunTool(fc) });
            if (liveWs && liveWs.readyState === 1) liveWs.send(JSON.stringify({ toolResponse: { functionResponses } }));
        }
    };
    liveWs.onclose = () => { if (liveRunning) geminiLiveStop(); };
    liveWs.onerror = () => { toast('⚠️ Gemini Live error', 3500); };
}

function geminiLiveStop() {
    liveRunning = false;
    try { localStorage.setItem(GEMINI_VOICE_STORE, 'false'); } catch (e) {}
    updateVoiceToggleButtons();
    clearInterval(liveScreenTimer); liveScreenTimer = null;
    liveStopAudioOut();
    try { liveProc && liveProc.disconnect(); } catch (e) {} liveProc = null;
    try { liveInCtx && liveInCtx.close(); } catch (e) {} liveInCtx = null;
    if (liveStream) { liveStream.getTracks().forEach(t => t.stop()); liveStream = null; }
    try { liveWs && liveWs.close(); } catch (e) {} liveWs = null;
    voiceHudHide();
}

function geminiLiveToggle(force) {
    const want = force !== undefined ? !!force : !liveRunning;
    if (want) geminiLiveStart(); else geminiLiveStop();
}

// ---------- Smart Sites Auto-Memory ----------
function loadSmartSites() {
    try { return JSON.parse(localStorage.getItem(SMART_SITES_KEY) || '{}'); } catch (e) { return {}; }
}
function recordSiteVisit(url) {
    try {
        const u = new URL(url);
        if (!/^https?:$/.test(u.protocol)) return;
        const host = u.hostname.replace(/^www\./, '').toLowerCase();
        const db = loadSmartSites();
        const cur = db[host] || { name: host.split('.')[0], url: u.origin + '/', count: 0 };
        cur.count += 1; cur.last = Date.now(); cur.url = url;
        db[host] = cur;
        localStorage.setItem(SMART_SITES_KEY, JSON.stringify(db));
    } catch (e) {}
}
function renderSmartSitesList() {
    const el = document.getElementById('smartSitesList');
    if (!el) return;
    const items = Object.values(loadSmartSites()).sort((a, b) => (b.count - a.count) || (b.last - a.last)).slice(0, 30);
    el.innerHTML = items.length ? '' : '<div style="padding:10px;opacity:0.7;">Browse sites normally — they appear here automatically.</div>';
    items.forEach(item => {
        const row = document.createElement('div');
        row.className = 'eai-row';
        row.innerHTML = `<span style="flex:1;overflow:hidden;text-overflow:ellipsis;">${item.name} (${item.count}×)</span><button class="eai-act-btn">Open</button>`;
        row.querySelector('button').onclick = () => {
            openSmartUrl(item.url);
            document.getElementById('smartSitesModal')?.classList.remove('open');
        };
        el.appendChild(row);
    });
}

// ---------- GitHub Pages Auto-Scanner ----------
async function installGithubPagesApps() {
    const btn = document.getElementById('btn-github-scan');
    const status = document.getElementById('ghImportStatus');
    const username = document.getElementById('ghUsername')?.value.trim();
    const token = document.getElementById('ghToken')?.value.trim();
    if (!username) { status.textContent = 'Enter a GitHub username.'; return; }
    btn.disabled = true; status.textContent = 'Scanning repositories…';
    const headers = { Accept: 'application/vnd.github+json' };
    if (token) headers.Authorization = `Bearer ${token}`;
    try {
        let repos = [];
        for (let page = 1; page <= 5; page++) {
            const res = await fetch(`https://api.github.com/users/${encodeURIComponent(username)}/repos?per_page=100&page=${page}`, { headers });
            if (!res.ok) throw new Error('GitHub HTTP ' + res.status);
            const batch = await res.json();
            repos = repos.concat(batch);
            if (batch.length < 100) break;
        }
        const pages = repos.filter(r => r.has_pages);
        let added = 0, skipped = 0;
        for (const r of pages) {
            const isRoot = r.name.toLowerCase() === `${username.toLowerCase()}.github.io`;
            const url = isRoot ? `https://${username}.github.io/` : `https://${username}.github.io/${r.name}/`;
            if (B().addSiteUrl && B().addSiteUrl(r.name, url)) added++; else skipped++;
        }
        status.textContent = `Done! Added ${added}, skipped ${skipped} existing.`;
    } catch (err) {
        status.textContent = 'Failed: ' + err.message;
    } finally { btn.disabled = false; }
}

// ---------- Multi-Select Bulk Delete ----------
function openBulkDeleteModal() {
    const list = document.getElementById('bulkDeleteList');
    if (!list) return;
    const sites = B().getSites ? B().getSites() : [];
    list.innerHTML = sites.length ? '' : '<div style="padding:10px;">No sites found.</div>';
    sites.forEach(s => {
        const row = document.createElement('label');
        row.className = 'eai-row';
        row.innerHTML = `<input type="checkbox" value="${String(s.url || '').replace(/"/g, '&quot;')}"><span style="flex:1;overflow:hidden;text-overflow:ellipsis;">${s.name || s.url}</span>`;
        list.appendChild(row);
    });
    document.getElementById('bulkDeleteModal')?.classList.add('open');
}

// ---------- Live Downloads Panel ----------
let liveDownloads = {};
function renderDownloadsList() {
    const el = document.getElementById('downloadsList');
    if (!el) return;
    const arr = Object.values(liveDownloads);
    el.innerHTML = arr.length ? '' : '<div style="padding:10px;opacity:0.7;">No active downloads tracked yet.</div>';
    arr.forEach(d => {
        const pct = d.totalBytes > 0 ? Math.round((d.receivedBytes / d.totalBytes) * 100) + '%' : d.state;
        const row = document.createElement('div');
        row.className = 'eai-row';
        row.innerHTML = `<span style="flex:1;overflow:hidden;text-overflow:ellipsis;">${d.filename || 'file'} (${pct})</span>` +
            `<button class="eai-act-btn" data-a="show">Folder</button>` +
            `<button class="eai-act-btn" data-a="open">Open</button>` +
            (d.state === 'progressing' ? `<button class="eai-act-btn danger" data-a="cancel">✕</button>` : '');
        row.querySelectorAll('button').forEach(btn => {
            btn.onclick = () => {
                const act = btn.dataset.a;
                const map = { show: 'SHOW_DOWNLOAD', open: 'OPEN_DOWNLOAD', cancel: 'CANCEL_DOWNLOAD' };
                chrome.runtime.sendMessage({ type: map[act], id: d.id });
            };
        });
        el.appendChild(row);
    });
}
function openDownloadsModal() {
    chrome.runtime.sendMessage({ type: 'GET_ACTIVE_DOWNLOADS' }, (res) => {
        void chrome.runtime.lastError;
        if (Array.isArray(res)) { liveDownloads = {}; res.forEach(d => { liveDownloads[d.id] = d; }); }
        renderDownloadsList();
        document.getElementById('downloadsModal')?.classList.add('open');
    });
}

// ---------- Wire Events & Boot WASM Brain ----------
mountUI();

window.addEventListener('message', (e) => {
    const d = e.data;
    if (!d || typeof d !== 'object') return;
    if (d.type === 'extos-url-update' && d.url) {
        recordSiteVisit(d.url);
        setTimeout(uvScan, 600);
    }
        if (d.type === 'voice-scan-result') {
        const f = osActiveFrame();
        if (f && e.source === f.contentWindow) {
            uvFrameTargets = d.targets || [];
            uvRebuild();
            if (uvFreshScanResolve) uvFreshScanResolve();
        }
    }
    if (d.type === 'voice-click-result') {
        const msTxt = lastFrameClickT0 ? ` · ${fmtMs(lastFrameClickT0)}` : '';
        lastFrameClickT0 = 0;
        voiceHudShow((d.ok ? '✅ Clicked target' : `⚠️ ${d.reason}`) + msTxt, true, 2000);
    }
});

chrome.runtime.onMessage.addListener((msg) => {
    if (msg && msg.type === 'DOWNLOAD_UPDATE' && msg.data) {
        liveDownloads[msg.data.id] = msg.data;
        if (document.getElementById('downloadsModal')?.classList.contains('open')) renderDownloadsList();
    }
});

document.getElementById('btn-eai-voice')?.addEventListener('click', () => {
    if (voiceWanted) { voiceStop(); toast('Local Voice OFF', 1500); }
    else { voiceStart(); }
});
document.getElementById('btn-gemini-live')?.addEventListener('click', () => {
    if (liveRunning) { geminiLiveStop(); toast('Gemini Voice OFF', 1500); }
    else { geminiLiveStart(); }
});
document.getElementById('btn-teach')?.addEventListener('click', startTeachMode);
document.getElementById('btn-eai-overlay')?.addEventListener('click', () => osSetHighlights(!osHighlightsOn));
osSetHighlights(false, true);
updateVoiceToggleButtons();
setTimeout(uvScan, 1000);
setTimeout(() => {
    try { if (localStorage.getItem(LOCAL_VOICE_STORE) === 'true' && !voiceWanted) voiceStart(); } catch (e) {}
    try { if (localStorage.getItem(GEMINI_VOICE_STORE) === 'true' && !liveRunning) geminiLiveStart(); } catch (e) {}
}, 1500);
document.getElementById('btn-eai-smart')?.addEventListener('click', () => { renderSmartSitesList(); document.getElementById('smartSitesModal')?.classList.add('open'); });
document.getElementById('btn-eai-gh')?.addEventListener('click', () => document.getElementById('githubImportModal')?.classList.add('open'));
document.getElementById('btn-eai-bulk')?.addEventListener('click', openBulkDeleteModal);

document.getElementById('btn-teach-save')?.addEventListener('click', () => teachFinish(true));
document.getElementById('btn-teach-cancel')?.addEventListener('click', () => teachFinish(false));
document.getElementById('teachPhraseDisplay')?.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); teachLockPhrase(e.target.innerText); }
});
document.getElementById('btn-github-scan')?.addEventListener('click', installGithubPagesApps);
document.getElementById('btn-cancel-github-import')?.addEventListener('click', () => document.getElementById('githubImportModal')?.classList.remove('open'));
document.getElementById('btn-cancel-smart-sites')?.addEventListener('click', () => document.getElementById('smartSitesModal')?.classList.remove('open'));
document.getElementById('btn-bulk-close')?.addEventListener('click', () => document.getElementById('bulkDeleteModal')?.classList.remove('open'));
document.getElementById('btn-bulk-all')?.addEventListener('click', () => {
    const boxes = document.querySelectorAll('#bulkDeleteList input[type="checkbox"]');
    const allChecked = Array.from(boxes).every(b => b.checked);
    boxes.forEach(b => { b.checked = !allChecked; });
});
document.getElementById('btn-bulk-del')?.addEventListener('click', () => {
    const urls = Array.from(document.querySelectorAll('#bulkDeleteList input[type="checkbox"]:checked')).map(b => b.value);
    if (!urls.length) return;
    if (!confirm(`Delete ${urls.length} selected site(s)?`)) return;
    const removed = B().deleteSitesByUrls ? B().deleteSitesByUrls(urls) : 0;
    toast(`🗑️ Deleted ${removed} site(s)`);
    document.getElementById('bulkDeleteModal')?.classList.remove('open');
});
document.getElementById('btn-dl-close')?.addEventListener('click', () => document.getElementById('downloadsModal')?.classList.remove('open'));
document.getElementById('btn-dl-chrome')?.addEventListener('click', () => chrome.tabs.create({ url: 'chrome://downloads/' }));

// Right-click on existing Downloads buttons opens the live in-app downloads drawer
['navDownloads', 'paneDlBtn'].forEach(id => {
    document.getElementById(id)?.addEventListener('contextmenu', (e) => { e.preventDefault(); openDownloadsModal(); });
});

// Boot local WASM MiniLM + load cloud brain from Firebase REST
(async () => {
    const bootT0 = performance.now();
    try {
        const sitesMap = {};
        (B().getSites ? B().getSites() : []).forEach((s, i) => { sitesMap[s.id || ('s' + i)] = { name: s.name || s.url }; });
        setAssistantContext({ apps: sitesMap });

        const cachedSem = loadSemanticCache();
        if (cachedSem && Array.isArray(cachedSem.examples) && cachedSem.examples.length) {
            importSemanticState(cachedSem);
        }

        const modelP = initIntentModel();
        const brainP = fbGet(BRAIN_URL, 4000).then((cloudBrain) => {
            if (!cloudBrain) return;
            if (cloudBrain.corrections && typeof cloudBrain.corrections === 'object') {
                for (const [k, v] of Object.entries(cloudBrain.corrections)) {
                    if (v !== 'c4' && v !== 'c5') classifier.corrections[k] = v;
                }
            }
            if (Array.isArray(cloudBrain.trainingData)) {
                const seen = new Set(classifier.trainingData.map(it => `${it.text}|${it.intent}`));
                for (const item of cloudBrain.trainingData) {
                    if (item && item.text && item.intent) {
                        const k = `${String(item.text).trim().toLowerCase()}|${item.intent}`;
                        if (!seen.has(k)) { seen.add(k); classifier.train(item.text, item.intent, true); }
                    }
                }
            }
        }).catch(() => {});

        const semP = fbGet(SEMANTIC_URL, 4000).catch(() => null);

                await modelP;
        const seededCount = await seedSemanticNavigation();
        if (seededCount > 0) {
            const seeded = exportSemanticState();
            saveSemanticCache(seeded);
            fbPut(SEMANTIC_URL, seeded).catch(() => {});
        }
        const info = getEngineInfo();
        console.log(`[EXTOS-AI] Engine Ready (${info.provider}, ${info.threads}/${info.cores}T, SIMD:${info.simd}) in ${fmtMs(bootT0)}`);

        semP.then((cloudSem) => {
            if (cloudSem && Array.isArray(cloudSem.examples) && cloudSem.examples.length) {
                importSemanticState(cloudSem);
                saveSemanticCache(exportSemanticState());
            }
        }).catch(() => {});
        await brainP;
    } catch (err) {
        console.warn('[EXTOS-AI] Init warning:', err);
    }
})();