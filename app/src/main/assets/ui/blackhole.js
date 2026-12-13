(function () {
  'use strict';
  var COUNT = 69, BANG = 7, HERD = 18;
  var FS = [
    'precision highp float;',
    'uniform vec2 R;uniform float T,B,Y,P,Q;',
    'float h(vec2 p){return fract(sin(dot(p,vec2(127.1,311.7)))*43758.5453);}',
    'float n(vec2 p){vec2 i=floor(p),f=fract(p);f=f*f*(3.-2.*f);',
    'return mix(mix(h(i),h(i+vec2(1,0)),f.x),mix(h(i+vec2(0,1)),h(i+vec2(1,1)),f.x),f.y);}',
    'float g2(float x){return exp(-x*x);}',
    'float fb(vec2 p){float a=.5,v=0.;for(int i=0;i<3;i++){v+=a*n(p);p=p*2.03+vec2(7.1,3.7);a*=.5;}return v*1.6;}',
    'void main(){',
    'vec2 uv=(gl_FragCoord.xy-.5*R)/min(R.x,R.y);float q=length(uv);',
    'uv+=.006*vec2(sin(uv.y*9.+T*.5),cos(uv.x*8.-T*.4));',
    'vec3 p=17.*vec3(sin(Y)*cos(P),sin(P),cos(Y)*cos(P));',
    'vec3 f=normalize(-p),r=normalize(cross(f,vec3(0,1,0))),u=cross(r,f);',
    'vec3 d=normalize(f*1.4+r*uv.x+u*uv.y),c=vec3(0);float a=0.;',
    'vec3 hv=cross(p,d);float h2=dot(hv,hv);',
    'for(int i=0;i<140;i++){if(float(i)>Q)break;',
    ' float r2=dot(p,p);if(r2<1.||r2>500.||a>.98)break;',
    ' float dt=clamp(sqrt(r2)*.07,.03,1.);',
    ' d+=-1.5*h2*p/pow(r2,2.5)*dt;vec3 np=p+d*dt;',
    ' if(p.y*np.y<0.){',
    '  vec3 x=mix(p,np,p.y/(p.y-np.y));float s=length(x.xz);',
    '  if(s>2.6&&s<8.){',
    '   float g=atan(x.z,x.x),w=g+5./s-T*.35;',
    '   float k=.35*n(vec2(s*9.,0.))+fb(vec2(cos(w),sin(w))*3.2+s*1.9+T*.02);',
    '   float al=clamp(smoothstep(2.6,3.2,s)*(1.-smoothstep(5.,8.,s))*k*1.25,0.,1.);',
    '   float dop=1.+.45*dot(normalize(vec3(-x.z,0.,x.x)),normalize(d));',
    '   vec3 col=mix(vec3(.36,.12,.04),vec3(.88,.55,.30),1.-smoothstep(2.8,6.5,s));',
    '   col=mix(col,col*vec3(1.1,.84,.72),(.5+.5*sin(s*5.5-T*.45+g*2.))*.5);col+=vec3(.5,.26,.12)*g2((s-2.85)*6.)*.5;',
    '   c+=(1.-a)*al*col*dop;a+=(1.-a)*al;',
    '  }',
    ' }',
    ' p=np;',
    '}',
    'if(dot(p,p)>100.){vec3 s=normalize(d);vec2 sp=vec2(atan(s.z,s.x),s.y);',
    ' float st=step(.996,h(floor(sp*90.)))+.6*step(.9985,h(floor(sp*210.)+3.));',
    ' float dust=fb(s.xy*2.6+s.z*1.3+T*.003);',
    ' c+=(1.-a)*(vec3(1.,.82,.64)*.3*st*(.75+.25*sin(T*2.+h(floor(sp*90.))*40.))+vec3(.09,.04,.015)*dust*dust);}',
    'c+=vec3(.5,.23,.08)*exp(-abs(q-.21)*20.)*.12;',
    'if(B>0.){float w=g2((q-B*1.4)*5.),w2=g2((q-B*1.05)*9.),w3=g2((q-B*.7)*14.);',
    ' float tb=.65+.7*fb(uv*5.+B*4.),fl=exp(-B*7.-q*2.2);',
    ' c+=vec3(.85,.55,.32)*w*tb*(1.-B)+vec3(.7,.38,.2)*(w2*.55+w3*.4)*tb*(1.-B)+vec3(1.,.8,.55)*fl*1.6;',
    ' c=mix(c,vec3(.72,.44,.25),sin(B*3.14159)*.35);}',
    'c=c/(1.+c*.55);c+=vec3(.031,.028,.026);c*=(1.-.3*min(q*q,1.))*(.95+.05*sin(T*.45));',
    'c+=(h(gl_FragCoord.xy+fract(T))-.5)*.028;',
    'gl_FragColor=vec4(c,1.);}'
  ].join('\n');

  var close = null;

  function open() {
    if (close) return;
    var el = document.createElement('div');
    el.style.cssText = 'position:fixed;inset:0;z-index:2147483200;background:#080706;touch-action:none;color:#d9a066;font-family:system-ui,sans-serif;user-select:none';
    var layer = 'position:absolute;inset:0;width:100%;height:100%';
    var btn = 'width:44px;height:44px;border-radius:50%;border:1px solid #5a3a24;background:#0d0b0a;color:#d9a066;font-size:17px';
    el.innerHTML = '<canvas style="' + layer + '"></canvas><canvas style="' + layer + '"></canvas>' +
      '<div style="position:absolute;left:0;right:0;top:calc(env(safe-area-inset-top,0px) + 18px);text-align:center;pointer-events:none">' +
      '<div style="font-size:clamp(34px,11vmin,76px);font-weight:200;font-variant-numeric:tabular-nums;letter-spacing:.04em"></div>' +
      '<div style="font-size:13px;color:#8a8079"></div></div>' +
      '<div style="position:absolute;right:16px;bottom:calc(env(safe-area-inset-bottom,0px) + 16px);display:flex;gap:10px">' +
      '<button style="' + btn + '" aria-label="Sound and vibration">🔊</button>' +
      '<button style="' + btn + '" aria-label="Close">✕</button></div>';
    document.body.appendChild(el);

    var panes = document.getElementById('panesWrapper');
    var oldDisplay = panes ? panes.style.display : '';
    if (panes) panes.style.display = 'none';
    window.dispatchEvent(new Event('resize'));

    var cv = el.querySelectorAll('canvas'), glc = cv[0], fx = cv[1], x = fx.getContext('2d');
    var text = el.children[2].children, clock = text[0], label = text[1];
    var buttons = el.querySelectorAll('button');
    var gl = glc.getContext('webgl', { antialias: false, alpha: false, depth: false, stencil: false, powerPreference: 'high-performance' });
    var U = {}, lost = false;
    function setup() {
      if (!gl) return;
      var prog = gl.createProgram();
      [[gl.VERTEX_SHADER, 'attribute vec2 a;void main(){gl_Position=vec4(a,0.,1.);}'], [gl.FRAGMENT_SHADER, FS]].forEach(function (s) {
        var sh = gl.createShader(s[0]);
        gl.shaderSource(sh, s[1]);
        gl.compileShader(sh);
        if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) console.log('[SelfPatch] blackhole shader: ' + gl.getShaderInfoLog(sh));
        gl.attachShader(prog, sh);
      });
      gl.linkProgram(prog);
      gl.useProgram(prog);
      gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
      gl.enableVertexAttribArray(0);
      gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);
      ['R', 'T', 'B', 'Y', 'P', 'Q'].forEach(function (k) { U[k] = gl.getUniformLocation(prog, k); });
    }
    setup();
    glc.addEventListener('webglcontextlost', function (ev) { ev.preventDefault(); lost = true; console.log('[SelfPatch] blackhole webgl context lost'); });
    glc.addEventListener('webglcontextrestored', function () { setup(); lost = false; console.log('[SelfPatch] blackhole webgl context restored'); });

    var sprites = ['🦕', '🦖', '🌴', '🐊', '🦕', '🌋', '🦖', '🌿', '🐢'].map(function (e) {
      var c = document.createElement('canvas');
      c.width = c.height = 96;
      var k = c.getContext('2d');
      k.font = '72px serif';
      k.textAlign = 'center';
      k.textBaseline = 'middle';
      k.fillText(e, 48, 52);
      k.globalCompositeOperation = 'source-atop';
      k.fillStyle = 'rgba(176,101,55,.86)';
      k.fillRect(0, 0, 96, 96);
      return c;
    });

    var AC = window.AudioContext || window.webkitAudioContext;
    var ac = AC ? new AC() : null, gain = null, comp = null, on = true;
    if (ac) {
      gain = ac.createGain();
      gain.gain.value = 0;
      comp = ac.createDynamicsCompressor();
      comp.connect(ac.destination);
      gain.connect(comp);
      // 69 Hz sub-bass drone + harmonics so phone speakers can actually reproduce it
      [[69, .5], [69.6, .5], [138, .2], [207, .08], [276, .04]].forEach(function (t) {
        var o = ac.createOscillator(), v = ac.createGain();
        o.frequency.value = t[0];
        v.gain.value = t[1];
        o.connect(v);
        v.connect(gain);
        o.start();
      });
      var lfo = ac.createOscillator(), lg = ac.createGain();
      lfo.frequency.value = .11;
      lg.gain.value = .04;
      lfo.connect(lg);
      lg.connect(gain.gain);
      lfo.start();
      ac.resume();
      gain.gain.setTargetAtTime(.16, ac.currentTime, 1.5);
    }
    var RUMBLE = [];
    for (var ri = 0; ri < 96; ri++) RUMBLE.push(7); // 7 ms on / 7 ms off ~ 71 Hz haptic buzz
    function buzz(p) {
      if (!on) return;
      var ok = false;
      try { ok = navigator.vibrate ? navigator.vibrate(p) : false; } catch (_) {}
      if (!ok) {
        try {
          var ms = Array.isArray(p) ? p.reduce(function (s, v) { return s + v; }, 0) : p;
          if (window.NativeBridge && NativeBridge.vibrate) NativeBridge.vibrate(Math.round(Math.min(1000, Math.max(10, ms))));
        } catch (_) {}
      }
    }
    function boom() {
      if (!ac || !comp || !on) return;
      var o = ac.createOscillator(), v = ac.createGain(), t0 = ac.currentTime;
      o.type = 'sine';
      o.frequency.setValueAtTime(138, t0);
      o.frequency.exponentialRampToValueAtTime(34, t0 + 2.4);
      v.gain.setValueAtTime(0, t0);
      v.gain.linearRampToValueAtTime(.7, t0 + .05);
      v.gain.exponentialRampToValueAtTime(.001, t0 + 3.2);
      o.connect(v);
      v.connect(comp);
      o.start(t0);
      o.stop(t0 + 3.3);
    }
    function level(v, tau) { if (ac) gain.gain.setTargetAtTime(on ? v : 0, ac.currentTime, tau); }

    var mem = navigator.deviceMemory || 4, cores = navigator.hardwareConcurrency || 4;
    var tier = mem >= 6 && cores >= 8 ? 2 : mem <= 3 || cores <= 4 ? 0 : 1;
    var maxScale = [.55, .75, .9][tier], steps = [72, 100, 130][tier];
    var W = 0, H = 0, scale = [.34, .5, .66][tier], frames = 0, mark = performance.now(), start = mark, raf = 0;
    var dragYaw = 0, dragPitch = 0, tiltX = 0, tiltY = 0, last = null, sec = -1, banged = false, rumbleAt = 0;
    var slow = matchMedia('(prefers-reduced-motion: reduce)').matches ? .3 : 1;

    function size() {
      W = el.clientWidth;
      H = el.clientHeight;
      var dpr = Math.min(window.devicePixelRatio || 1, 2);
      fx.width = W * dpr;
      fx.height = H * dpr;
      x.setTransform(dpr, 0, 0, dpr, 0, 0);
      glc.width = Math.round(W * dpr * scale);
      glc.height = Math.round(H * dpr * scale);
    }

    function frame(now) {
      raf = requestAnimationFrame(frame);
      if (++frames === 30) {
        var ms = (now - mark) / 30;
        var lag = ms > 24, spare = ms < 18;
        var next = lag ? scale * .85 : spare ? scale * 1.06 : scale;
        next = Math.max(.25, Math.min(maxScale, next));
        steps = lag ? Math.max(56, steps - 12) : spare ? Math.min(140, steps + 4) : steps;
        if (next !== scale) { scale = next; size(); }
        frames = 0;
        mark = now;
      }
      var e = (Date.now() / 1000) % (COUNT + BANG);
      var left = Math.max(0, COUNT - e), B = e > COUNT ? (e - COUNT) / BANG : 0;
      var t = (now - start) / 1000 * slow;

      if (gl && !lost) {
        var pitch = Math.max(-.5, Math.min(.5, .11 + dragPitch + tiltY));
        if (Math.abs(pitch) < .03) pitch = .03;
        gl.viewport(0, 0, glc.width, glc.height);
        gl.uniform2f(U.R, glc.width, glc.height);
        gl.uniform1f(U.T, t);
        gl.uniform1f(U.B, B);
        gl.uniform1f(U.Y, t * .03 + dragYaw + tiltX);
        gl.uniform1f(U.P, pitch);
        gl.uniform1f(U.Q, steps);
        gl.drawArrays(gl.TRIANGLES, 0, 3);
      }

      var S = Math.min(W, H), far = Math.hypot(W, H) / 2;
      x.clearRect(0, 0, W, H);
      for (var i = 0; i < HERD; i++) {
        var ph = (t * (.03 + (i % 4) * .004) + i / HERD) % 1, k = 1 - ph;
        var rad = S * .14 + (far - S * .14) * k + B * far;
        var ang = i * 2.4 + ph * ph * 8;
        var dx = Math.cos(ang) * rad, dy = Math.sin(ang) * rad * .65;
        var alpha = Math.min(1, ph * 5) * Math.max(0, Math.min(1, (Math.hypot(dx, dy) - S * .19) / (S * .15)));
        if (!alpha) continue;
        var sz = S * (.05 + .1 * k) * (.7 + (i % 3) * .3), dir = Math.atan2(dy, dx);
        x.save();
        x.globalAlpha = alpha;
        x.translate(W / 2 + dx, H / 2 + dy);
        x.rotate(dir);
        x.scale(1 + ph * ph * 1.6, 1 - ph * .6);
        x.rotate(-dir);
        x.drawImage(sprites[i % sprites.length], -sz / 2, -sz / 2, sz, sz);
        x.restore();
      }

      x.save();
      x.globalCompositeOperation = 'lighter';
      x.fillStyle = 'rgb(214,128,68)';
      for (var j = 0; j < 90; j++) {
        var pj = (t * .06 + j * .618034) % 1, kj = 1 - pj;
        var rj = S * .17 + (far - S * .17) * kj * kj + B * far * (1 + (j % 3) * .35);
        var aj = j * 2.39996 + pj * pj * 14;
        var ex = Math.cos(aj) * rj, ey = Math.sin(aj) * rj * .62;
        var ea = Math.min(1, pj * 6) * Math.max(0, Math.min(1, (Math.hypot(ex, ey) - S * .2) / (S * .12))) * (B ? 1 - B : 1) * .7;
        if (ea < .02) continue;
        x.globalAlpha = ea;
        x.fillRect(W / 2 + ex - 1, H / 2 + ey - 1, 2 + (j % 3), 2 + (j % 3));
      }
      x.restore();

      var whole = Math.ceil(left);
      if (B) {
        if (!banged) { banged = true; rumbleAt = now + 160; buzz([420, 60].concat(RUMBLE.slice(0, 50))); level(.45, .15); boom(); }
        else if (now - rumbleAt > 680) { rumbleAt = now; buzz(RUMBLE); }
        clock.textContent = 'Big bang';
        label.textContent = 'A new universe is forming';
      } else {
        if (banged) { banged = false; level(.16, 2); }
        if (whole !== sec) {
          sec = whole;
          if (whole <= 10) buzz(RUMBLE.slice(0, (11 - whole) * 9));
          else if (whole % 3 === 0) buzz(20);
        }
        var m = Math.floor(left / 60), s = (left % 60).toFixed(1);
        clock.textContent = '0' + m + ':' + (s.length < 4 ? '0' : '') + s;
        label.textContent = 'until the black hole explodes';
      }
    }

    el.onpointerdown = function (e) { last = [e.clientX, e.clientY]; };
    el.onpointermove = function (e) {
      if (!last) return;
      dragYaw += (e.clientX - last[0]) * .005;
      dragPitch = Math.max(-.6, Math.min(.4, dragPitch + (e.clientY - last[1]) * .003));
      last = [e.clientX, e.clientY];
    };
    el.onpointerup = el.onpointercancel = function () { last = null; if (ac) ac.resume(); };

    function tilt(e) {
      if (e.gamma === null) return;
      tiltX += (e.gamma / 90 * .35 - tiltX) * .08;
      tiltY += (Math.max(-1, Math.min(1, (e.beta - 45) / 90)) * .15 - tiltY) * .08;
    }
    function visibility() {
      if (!ac) return;
      if (document.hidden) ac.suspend();
      else ac.resume();
    }
    window.addEventListener('deviceorientation', tilt);
    window.addEventListener('resize', size);
    document.addEventListener('visibilitychange', visibility);

    buttons[0].onclick = function () {
      on = !on;
      this.textContent = on ? '🔊' : '🔇';
      level(.16, .2);
      if (!on && navigator.vibrate) navigator.vibrate(0);
    };
    buttons[1].onclick = function () { close(); };

    close = function () {
      cancelAnimationFrame(raf);
      window.removeEventListener('deviceorientation', tilt);
      window.removeEventListener('resize', size);
      document.removeEventListener('visibilitychange', visibility);
      if (navigator.vibrate) navigator.vibrate(0);
      if (ac) ac.close();
      var lose = gl && gl.getExtension('WEBGL_lose_context');
      if (lose) lose.loseContext();
      el.remove();
      if (panes) panes.style.display = oldDisplay;
      window.dispatchEvent(new Event('resize'));
      close = null;
    };

    size();
    raf = requestAnimationFrame(frame);
    console.log('[SelfPatch] blackhole open, webgl=' + !!gl + ' tier=' + tier + ' scale=' + scale + ' steps=' + steps);
  }

  var bar = document.getElementById('taskbarMain');
  if (!bar) return;
  var b = document.createElement('button');
  b.type = 'button';
  b.textContent = '🕳';
  b.title = 'Black hole';
  b.setAttribute('aria-label', 'Black hole');
  b.style.cssText = 'flex:0 0 32px;width:32px;height:32px;padding:0;border:0;border-radius:50%;background:transparent;font-size:18px;cursor:pointer';
  b.onclick = open;
  bar.appendChild(b);
  open();
})();
