import { pipeline, env } from './vendor/transformers.min.js';

const HW_CORES = Math.max(1, Number((typeof navigator !== 'undefined' && navigator.hardwareConcurrency) || 4));
const CAN_THREADS = typeof SharedArrayBuffer !== 'undefined' && (typeof self !== 'undefined' && self.crossOriginIsolated === true);
const WASM_THREADS = CAN_THREADS ? HW_CORES : 1;

env.allowRemoteModels = false;
env.allowLocalModels = true;
env.useBrowserCache = false;
env.localModelPath = chrome.runtime.getURL('models/');
if (env.backends && env.backends.onnx) {
    if (env.backends.onnx.wasm) {
        env.backends.onnx.wasm.wasmPaths = chrome.runtime.getURL('vendor/');
        env.backends.onnx.wasm.simd = true;
        env.backends.onnx.wasm.numThreads = WASM_THREADS;
        env.backends.onnx.wasm.proxy = false;
        env.backends.onnx.wasm.initTimeout = 0;
    }
    if (env.backends.onnx.webgpu) {
        env.backends.onnx.webgpu.powerPreference = 'high-performance';
    }
}

const DIM = 384;
const MATCH_THRESHOLD = 0.62;
const MODEL_ID = 'Xenova/all-MiniLM-L6-v2';

// Hardcoded Gemini API key (per user preference; still overridable via chrome.storage.local)
let GEMINI_API_KEY = '';
const GEMINI_MODELS = ['gemini-flash-lite-latest', 'gemini-2.5-flash-lite', 'gemini-flash-latest'];
const geminiEndpoint = (m) => `https://generativelanguage.googleapis.com/v1beta/models/${m}:generateContent`;
const GEMINI_TIMEOUT_MS = 12000;
const GEMINI_MIN_CONFIDENCE = 0.6;
const GEMINI_RISKY_MIN_CONFIDENCE = 0.85;
const GEMINI_RISKY_INTENTS = new Set(['close_window', 'close_pane', 'reload_app']);

const BUILTIN_INTENTS = {
    close_window: 'close the active split pane',
    close_pane: 'close the active split pane',
    maximize_window: 'toggle fullscreen mode',
    toggle_fullscreen: 'toggle fullscreen mode',
    zoom_in: 'zoom in on the active pane',
    zoom_out: 'zoom out on the active pane',
    zoom_reset: 'reset zoom on the active pane',
    equalize_panes: 'equalize split pane sizes',
    go_back: 'navigate back in the active pane',
    go_forward: 'navigate forward in the active pane',
    reload_pane: 'reload the active pane',
    open_apps: 'open the EXT OS apps manager',
    open_start: 'open the EXT OS apps manager',
    import_github: 'open GitHub Pages app scanner',
    open_smart_sites: 'open Smart Sites visited list',
    open_downloads: 'open the downloads panel',
    toggle_dev: 'toggle the developer / extensions panel',
    toggle_overlay: 'show or hide numbered voice labels',
    reload_app: 'reload / restart the entire extension',
    scroll_up: 'scroll the active page up',
    scroll_down: 'scroll the active page down'
};

let geminiDisabledUntil = 0;
const geminiCache = new Map();
let extraAppIds = {};

export function setAssistantContext(ctx) {
    if (ctx && ctx.apps) {
        extraAppIds = {};
        for (const id in ctx.apps) {
            extraAppIds[id] = (ctx.apps[id] && ctx.apps[id].name) || id;
        }
        geminiCache.clear();
    }
}

async function getApiKey() {
    if (GEMINI_API_KEY) return GEMINI_API_KEY;
    try {
        const stored = await new Promise((resolve) => {
            chrome.storage.local.get(['geminiApiKey'], (r) => {
                void chrome.runtime.lastError;
                resolve((r && r.geminiApiKey) || '');
            });
        });
        if (stored) { GEMINI_API_KEY = stored; return stored; }
    } catch (e) {}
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
                try { localStorage.setItem('extos-gemini-key', GEMINI_API_KEY); } catch (e2) {}
                return GEMINI_API_KEY;
            }
        }
    } catch (e) {}
    return '';
}

function collectAllowedIntents() {
    const allowed = Object.assign({}, BUILTIN_INTENTS);
    for (const ex of examples) {
        if (ex.intent && !allowed[ex.intent]) {
            allowed[ex.intent] = `user-taught action (e.g. "${ex.text}")`;
        }
    }
    for (const id in extraAppIds) {
        allowed['app_' + id] = `open the site/app "${extraAppIds[id]}"`;
    }
    return allowed;
}

function validateIntent(intent, allowed) {
    if (!intent || typeof intent !== 'string') return null;
    intent = intent.trim();
    if (allowed[intent]) return intent;
    if (/^url_[a-z0-9-]+(\.[a-z0-9-]+)*\.[a-z]{2,}$/i.test(intent)) return intent.toLowerCase();
    return null;
}

export function isGeminiCoolingDown() {
    return Date.now() < geminiDisabledUntil;
}

async function askGeminiIntent(text) {
    if (!text || Date.now() < geminiDisabledUntil) return null;
    if (typeof navigator !== 'undefined' && navigator.onLine === false) return null;
    if (geminiCache.has(text)) return geminiCache.get(text);

    const key = await getApiKey();
    if (!key) return null;

    const allowed = collectAllowedIntents();
    const intentList = Object.entries(allowed).map(([id, desc]) => `- ${id}: ${desc}`).join('\n');

    const systemPrompt =
        'You are the intent engine of EXT OS, a voice-controlled split-pane browser shell. ' +
        'Pick the ONE intent from the list below that best matches what the user wants. ' +
        'Also allowed: "url_<domain>" (e.g. url_youtube.com) to open a website. ' +
        'If nothing fits or it is a UI/page click/question, answer "none". ' +
        'Respond with JSON only: {"intent": "<id or none>", "confidence": <0..1>}\n\nIntents:\n' + intentList;

    const payload = JSON.stringify({
        systemInstruction: { parts: [{ text: systemPrompt }] },
        contents: [{ role: 'user', parts: [{ text: `User said: "${text}"` }] }],
        generationConfig: { temperature: 0, responseMimeType: 'application/json' }
    });

    for (const model of GEMINI_MODELS) {
        const ctl = new AbortController();
        const timer = setTimeout(() => ctl.abort(), GEMINI_TIMEOUT_MS);
        try {
            const res = await fetch(geminiEndpoint(model), {
                method: 'POST',
                signal: ctl.signal,
                headers: { 'Content-Type': 'application/json', 'x-goog-api-key': key },
                body: payload
            });
            if (!res.ok) {
                if (res.status === 503 || res.status === 429 || res.status === 404) continue;
                geminiDisabledUntil = Date.now() + 15000;
                return null;
            }
            const data = await res.json();
            const raw = data?.candidates?.[0]?.content?.parts?.map(p => p.text || '').join('') || '';
            const parsed = JSON.parse(raw.replace(/```json|```/g, '').trim());

            const intent = parsed.intent === 'none' ? null : validateIntent(parsed.intent, allowed);
            const confidence = Math.max(0, Math.min(1, Number(parsed.confidence) || 0));

            let result = null;
            if (intent) {
                const min = GEMINI_RISKY_INTENTS.has(intent) ? GEMINI_RISKY_MIN_CONFIDENCE : GEMINI_MIN_CONFIDENCE;
                if (confidence >= min) result = { intent, confidence, phrase: text, source: 'gemini' };
            }
            if (geminiCache.size > 200) geminiCache.clear();
            geminiCache.set(text, result);
            return result;
        } catch (err) {
            continue;
        } finally {
            clearTimeout(timer);
        }
    }
    geminiDisabledUntil = Date.now() + 30000;
    return null;
}

let embedderPromise = null;
let activeProvider = 'wasm';
let warmupMs = 0;
const embedCache = new Map();
const EMBED_CACHE_MAX = 256;

function buildSessionOptions(providers) {
    return {
        executionProviders: providers,
        graphOptimizationLevel: 'all',
        executionMode: WASM_THREADS > 1 ? 'parallel' : 'sequential',
        enableCpuMemArena: true,
        enableMemPattern: true,
        intraOpNumThreads: WASM_THREADS,
        interOpNumThreads: WASM_THREADS > 1 ? Math.max(1, Math.floor(WASM_THREADS / 2)) : 1
    };
}

function getEmbedder() {
    if (!embedderPromise) {
        embedderPromise = (async () => {
            try {
                const pipe = await pipeline('feature-extraction', MODEL_ID, {
                    quantized: true,
                    session_options: buildSessionOptions(['wasm'])
                });
                activeProvider = 'wasm';
                return pipe;
            } catch (e) {
                activeProvider = 'wasm';
                return await pipeline('feature-extraction', MODEL_ID, { quantized: true });
            }
        })().catch((err) => {
            embedderPromise = null;
            throw err;
        });
    }
    return embedderPromise;
}

export function getEngineInfo() {
    return {
        provider: activeProvider,
        threads: WASM_THREADS,
        cores: HW_CORES,
        simd: true,
        isolated: CAN_THREADS,
        ready: modelReady,
        warmupMs
    };
}

async function embed(text) {
    const cached = embedCache.get(text);
    if (cached) return cached;
    const embedder = await getEmbedder();
    const output = await embedder(text, { pooling: 'mean', normalize: true });
    const vec = Float32Array.from(output.data);
    if (embedCache.size >= EMBED_CACHE_MAX) embedCache.clear();
    embedCache.set(text, vec);
    return vec;
}

function cosineSim(a, b) {
    let dot = 0;
    for (let i = 0; i < a.length; i++) dot += a[i] * b[i];
    return dot;
}

class IntentHead {
    constructor(dim = DIM) {
        this.dim = dim;
        this.weights = {};
        this.bias = {};
    }
    trainOne(vec, intent, lr = 0.15) {
        if (!this.weights[intent]) {
            this.weights[intent] = new Float32Array(this.dim);
            this.bias[intent] = 0;
        }
        for (const other in this.weights) {
            const w = this.weights[other];
            let score = this.bias[other];
            for (let i = 0; i < this.dim; i++) score += w[i] * vec[i];
            const pred = 1 / (1 + Math.exp(-score));
            const target = other === intent ? 1 : 0;
            const err = (target - pred) * lr;
            for (let i = 0; i < this.dim; i++) w[i] += err * vec[i];
            this.bias[other] += err;
        }
    }
        dropIntent(intent) {
            delete this.weights[intent];
            delete this.bias[intent];
        }
        predict(vec) {
            let best = null, bestScore = -Infinity;
            const dim = this.dim;
            for (const intent in this.weights) {
                const w = this.weights[intent];
                let s0 = this.bias[intent], s1 = 0, s2 = 0, s3 = 0;
                let i = 0;
                for (; i + 3 < dim; i += 4) {
                    s0 += w[i] * vec[i];
                    s1 += w[i + 1] * vec[i + 1];
                    s2 += w[i + 2] * vec[i + 2];
                    s3 += w[i + 3] * vec[i + 3];
                }
                let score = s0 + s1 + s2 + s3;
                for (; i < dim; i++) score += w[i] * vec[i];
                if (score > bestScore) { bestScore = score; best = intent; }
            }
            return best ? { intent: best, score: 1 / (1 + Math.exp(-bestScore)) } : null;
        }
    }

const head = new IntentHead();
let examples = [];
let flatMatrix = new Float32Array(0);
let flatMeta = [];
let exactMap = new Map();
let modelReady = false;
let initPromise = null;

function toVec384(raw) {
    if (raw instanceof Float32Array && raw.length === DIM) return raw;
    if (Array.isArray(raw) && raw.length === DIM) return Float32Array.from(raw);
    if (raw && typeof raw === 'object') {
        const out = new Float32Array(DIM);
        for (let i = 0; i < DIM; i++) {
            const v = Number(raw[i]);
            if (!Number.isFinite(v)) return null;
            out[i] = v;
        }
        return out;
    }
    return null;
}

function rebuildMatrix() {
    const valid = [];
    exactMap.clear();
    for (const ex of examples) {
        if (!ex || !ex.text || !ex.intent) continue;
        const f32 = ex._vec || toVec384(ex.vec);
        if (!f32) continue;
        ex._vec = f32;
        valid.push(ex);
        exactMap.set(ex.text, ex.intent);
    }
    flatMeta = valid;
    flatMatrix = new Float32Array(valid.length * DIM);
    for (let i = 0; i < valid.length; i++) {
        flatMatrix.set(valid[i]._vec, i * DIM);
    }
}

export async function initIntentModel() {
    if (modelReady) return;
    if (!initPromise) {
        initPromise = (async () => {
            const t0 = performance.now();
            await getEmbedder();
            await embed('open');
            warmupMs = Math.round(performance.now() - t0);
            modelReady = true;
        })().catch((err) => {
            initPromise = null;
            throw err;
        });
    }
    return initPromise;
}

export async function trainSemanticPhrase(text, intent) {
    const clean = String(text || '').trim().toLowerCase();
    if (!clean || !intent) return false;
    await initIntentModel();
    await forgetSemanticPhrase(clean);
    const vec = await embed(clean);
    head.trainOne(vec, intent);
    examples.push({ text: clean, intent, vec: Array.from(vec), _vec: vec });
    rebuildMatrix();
    geminiCache.clear();
    return true;
}

export async function forgetSemanticPhrase(text) {
    const clean = String(text || '').trim().toLowerCase();
    const before = examples.length;
    examples = examples.filter(e => e.text !== clean);
    if (examples.length !== before) {
        const remainingIntents = new Set(examples.map(e => e.intent));
        for (const intent of Object.keys(head.weights)) {
            if (!remainingIntents.has(intent)) head.dropIntent(intent);
        }
        rebuildMatrix();
        geminiCache.clear();
    }
    return examples.length !== before;
}

async function matchLocal(clean) {
    const exactIntent = exactMap.get(clean);
    if (exactIntent) {
        return { intent: exactIntent, confidence: 1, phrase: clean, source: 'local', backend: 'exact' };
    }
    if (!modelReady) {
        try { await initIntentModel(); } catch (e) { return null; }
    }
    if (!modelReady || flatMeta.length === 0) return null;
    const vec = await embed(clean);
    const m = flatMatrix;
    const nEx = flatMeta.length;
    let bestIdx = -1, bestSim = -Infinity;
    for (let j = 0; j < nEx; j++) {
        const off = j * DIM;
        let s0 = 0, s1 = 0, s2 = 0, s3 = 0;
        for (let i = 0; i < DIM; i += 4) {
            const k = off + i;
            s0 += vec[i] * m[k];
            s1 += vec[i + 1] * m[k + 1];
            s2 += vec[i + 2] * m[k + 2];
            s3 += vec[i + 3] * m[k + 3];
        }
        const sim = s0 + s1 + s2 + s3;
        if (sim > bestSim) { bestSim = sim; bestIdx = j; }
    }
    if (bestIdx < 0 || bestSim < MATCH_THRESHOLD) return null;
    const bestNeighbor = flatMeta[bestIdx];
    const headPred = head.predict(vec);
    if (headPred && headPred.intent !== bestNeighbor.intent && headPred.score > bestSim) {
        return { intent: headPred.intent, confidence: headPred.score, phrase: bestNeighbor.text, source: 'local', backend: activeProvider };
    }
    return { intent: bestNeighbor.intent, confidence: bestSim, phrase: bestNeighbor.text, source: 'local', backend: activeProvider };
}

export async function matchSemanticPhrase(text) {
    const clean = String(text || '').trim().toLowerCase();
    if (!clean) return null;
    try {
        const local = await matchLocal(clean);
        if (local) return local;
    } catch (err) {
        console.warn('[SEMANTIC] local match failed, trying Gemini:', err);
    }
    return askGeminiIntent(clean);
}

export function exportSemanticState() {
    return {
        examples: examples
            .filter(ex => ex && ex.text && ex.intent && (ex._vec || Array.isArray(ex.vec)))
            .map(ex => ({
                text: ex.text,
                intent: ex.intent,
                vec: Array.isArray(ex.vec) ? ex.vec : Array.from(ex._vec)
            }))
    };
}

export function hasSemanticPhrase(text) {
    const clean = String(text || '').trim().toLowerCase();
    return !!clean && exactMap.has(clean);
}

export function importSemanticState(state) {
    if (!state || !Array.isArray(state.examples)) return;
    const byText = new Map();
    for (const ex of examples) {
        if (ex && ex.text && ex.intent && (ex._vec || toVec384(ex.vec))) {
            byText.set(ex.text, ex);
        }
    }
    let added = 0;
    for (const ex of state.examples) {
        if (!ex || !ex.text || !ex.intent) continue;
        const f32 = toVec384(ex.vec);
        if (!f32) continue;
        const clean = String(ex.text).trim().toLowerCase();
        byText.set(clean, { text: clean, intent: ex.intent, vec: Array.from(f32), _vec: f32 });
        added++;
    }
    if (added > 0) {
        examples = Array.from(byText.values());
        head.weights = {};
        head.bias = {};
        for (const ex of examples) {
            const f32 = ex._vec || toVec384(ex.vec);
            if (f32) head.trainOne(f32, ex.intent);
        }
        rebuildMatrix();
        geminiCache.clear();
    }
}