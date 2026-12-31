(() => {
  "use strict";

  const canvas = document.getElementById("pulseWebglCanvas");
  if (!canvas) return;

  const prefersReduced =
    window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  const state = {
    bpm: 60,
    isLive: false,
    view: "home",
    tint: [0.0, 0.898, 1.0], // cyan #00E5FF
    targetTint: [0.0, 0.898, 1.0],
    breatheScale: 1.0,
    targetBreatheScale: 1.0,
    centerX: 0.56,
    centerY: 0.30,
    targetCenterX: 0.56,
    targetCenterY: 0.30,
    orbRadius: 0.32,
    targetOrbRadius: 0.32,
    intensity: 0.72,
    targetIntensity: 0.72,
    mouseX: 0.0,
    mouseY: 0.0,
    smoothMouseX: 0.0,
    smoothMouseY: 0.0,
    phase: 0.0,
    lastTime: 0,
    rafId: null,
  };

  function hexToRgb(hex) {
    const clean = String(hex || "#00e5ff").replace("#", "");
    const n = parseInt(clean, 16);
    if (Number.isNaN(n)) return [0.0, 0.898, 1.0];
    return [((n >> 16) & 255) / 255, ((n >> 8) & 255) / 255, (n & 255) / 255];
  }

  function applyViewPreset(view) {
    if (view === "breathe") {
      state.targetCenterX = 0.56;
      state.targetCenterY = 0.48;
      state.targetOrbRadius = 0.46;
      state.targetIntensity = 0.95;
      state.targetTint = hexToRgb("#00E5FF");
    } else if (view === "sleep") {
      state.targetCenterX = 0.62;
      state.targetCenterY = 0.32;
      state.targetOrbRadius = 0.34;
      state.targetIntensity = 0.62;
      state.targetTint = hexToRgb("#7C6AFF");
    } else if (view === "strain") {
      state.targetCenterX = 0.74;
      state.targetCenterY = 0.30;
      state.targetOrbRadius = 0.31;
      state.targetIntensity = 0.65;
      state.targetTint = hexToRgb("#2E8CFF");
    } else if (view === "home") {
      state.targetCenterX = 0.56;
      state.targetCenterY = 0.24;
      state.targetOrbRadius = 0.34;
      state.targetIntensity = 0.72;
    } else {
      state.targetCenterX = 0.76;
      state.targetCenterY = 0.22;
      state.targetOrbRadius = 0.28;
      state.targetIntensity = 0.42;
    }
  }

  window.NaivoPulseFX = {
    setTelemetry(opts = {}) {
      if (typeof opts.bpm === "number" && opts.bpm >= 30 && opts.bpm <= 230) {
        state.bpm = opts.bpm;
      }
      if (typeof opts.isLive === "boolean") {
        state.isLive = opts.isLive;
      }
      if (typeof opts.view === "string") {
        state.view = opts.view;
        applyViewPreset(opts.view);
      }
      if (typeof opts.tintHex === "string") {
        state.targetTint = hexToRgb(opts.tintHex);
      }
      if (typeof opts.breatheScale === "number") {
        state.targetBreatheScale = Math.max(0.75, Math.min(1.42, opts.breatheScale));
      }
    },
  };

  window.addEventListener(
    "pointermove",
    (e) => {
      state.mouseX = (e.clientX / Math.max(1, window.innerWidth)) * 2 - 1;
      state.mouseY = (e.clientY / Math.max(1, window.innerHeight)) * 2 - 1;
    },
    { passive: true }
  );

  function lerp(a, b, t) {
    return a + (b - a) * t;
  }

  function stepState(dt) {
    const k = Math.min(1, dt * 3.5);
    state.smoothMouseX = lerp(state.smoothMouseX, state.mouseX, k);
    state.smoothMouseY = lerp(state.smoothMouseY, state.mouseY, k);
    state.centerX = lerp(state.centerX, state.targetCenterX, k);
    state.centerY = lerp(state.centerY, state.targetCenterY, k);
    state.orbRadius = lerp(state.orbRadius, state.targetOrbRadius, k);
    state.intensity = lerp(state.intensity, state.targetIntensity, k);
    state.breatheScale = lerp(state.breatheScale, state.targetBreatheScale, Math.min(1, dt * 2.1));
    for (let i = 0; i < 3; i++) {
      state.tint[i] = lerp(state.tint[i], state.targetTint[i], k);
    }
    const hz = (state.isLive ? state.bpm : Math.max(54, Math.min(state.bpm, 64))) / 60.0;
    state.phase += dt * hz * Math.PI * 2.0;
  }

  function resizeCanvas() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const w = Math.max(1, Math.floor(window.innerWidth * dpr));
    const h = Math.max(1, Math.floor(window.innerHeight * dpr));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
  }

  // Try WebGL2 first
  const gl = canvas.getContext("webgl2", {
    alpha: false,
    antialias: false,
    powerPreference: "low-power",
    preserveDrawingBuffer: false,
  });

  if (gl) {
    const vsSource = `#version 300 es
      in vec2 aPos;
      out vec2 vUv;
      void main() {
        vUv = aPos * 0.5 + 0.5;
        gl_Position = vec4(aPos, 0.0, 1.0);
      }
    `;

    const fsSource = `#version 300 es
      precision highp float;
      in vec2 vUv;
      out vec4 outColor;

      uniform vec2 uResolution;
      uniform float uTime;
      uniform float uPulse;
      uniform vec2 uMouse;
      uniform vec2 uCenter;
      uniform float uRadius;
      uniform float uIntensity;
      uniform vec3 uTint;

      float hash(vec3 p) {
        p = fract(p * 0.3183099 + 0.1);
        p *= 17.0;
        return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
      }

      float noise(vec3 x) {
        vec3 i = floor(x);
        vec3 f = fract(x);
        f = f * f * (3.0 - 2.0 * f);
        return mix(
          mix(mix(hash(i + vec3(0,0,0)), hash(i + vec3(1,0,0)), f.x),
              mix(hash(i + vec3(0,1,0)), hash(i + vec3(1,1,0)), f.x), f.y),
          mix(mix(hash(i + vec3(0,0,1)), hash(i + vec3(1,0,1)), f.x),
              mix(hash(i + vec3(0,1,1)), hash(i + vec3(1,1,1)), f.x), f.y),
          f.z
        );
      }

      float fbm(vec3 p) {
        float v = 0.0;
        float a = 0.5;
        for (int i = 0; i < 3; i++) {
          v += a * noise(p);
          p *= 2.03;
          a *= 0.5;
        }
        return v;
      }

      float sdOrb(vec3 p, float r) {
        float n = fbm(p * 2.1 + vec3(uTime * 0.18, -uTime * 0.14, uTime * 0.11));
        float disp = (n - 0.5) * (0.12 + 0.045 * uPulse);
        return length(p) - (r + disp);
      }

      vec3 calcNormal(vec3 p, float r) {
        vec2 e = vec2(0.004, 0.0);
        return normalize(vec3(
          sdOrb(p + e.xyy, r) - sdOrb(p - e.xyy, r),
          sdOrb(p + e.yxy, r) - sdOrb(p - e.yxy, r),
          sdOrb(p + e.yyx, r) - sdOrb(p - e.yyx, r)
        ));
      }

      void main() {
        vec2 uv = vUv;
        float aspect = uResolution.x / max(1.0, uResolution.y);
        vec2 p = (uv - vec2(uCenter.x, 1.0 - uCenter.y)) * vec2(aspect, 1.0);

        // Deep obsidian void backdrop with subtle directional vignette
        vec3 bg = vec3(0.015, 0.022, 0.038);
        float halo = exp(-dot(p, p) * (3.2 / max(0.08, uRadius * uRadius * 4.5)));
        bg += uTint * halo * 0.16 * uIntensity;
        bg += vec3(0.04, 0.06, 0.14) * exp(-length(uv - vec2(0.18, 0.15)) * 2.8) * 0.45;

        // Ray setup with damped pointer parallax
        vec3 ro = vec3(uMouse.x * 0.28, -uMouse.y * 0.22, 2.35);
        vec3 rd = normalize(vec3(p * 1.45, -1.65));
        float orbR = uRadius * (1.0 + 0.045 * uPulse);

        float t = 0.0;
        bool hit = false;
        for (int i = 0; i < 28; i++) {
          vec3 pos = ro + rd * t;
          float d = sdOrb(pos, orbR * 2.1);
          if (d < 0.004) { hit = true; break; }
          if (t > 4.2) break;
          t += d * 0.92;
        }

        vec3 col = bg;
        if (hit) {
          vec3 pos = ro + rd * t;
          vec3 n = calcNormal(pos, orbR * 2.1);
          vec3 v = -rd;
          vec3 l1 = normalize(vec3(0.7 + uMouse.x * 0.5, 0.65 - uMouse.y * 0.4, 0.8));
          vec3 l2 = normalize(vec3(-0.8, -0.45, 0.6));

          float fres = pow(1.0 - max(dot(n, v), 0.0), 3.2);
          float spec1 = pow(max(dot(reflect(-l1, n), v), 0.0), 36.0);
          float spec2 = pow(max(dot(reflect(-l2, n), v), 0.0), 18.0);
          float diff = max(dot(n, l1), 0.0);

          // Dark liquid-chrome core + iridescent optical glass rim
          vec3 irid = 0.5 + 0.5 * cos(vec3(0.0, 2.1, 4.2) + fres * 4.5 + uTime * 0.4 + pos.y * 2.0);
          vec3 core = mix(vec3(0.02, 0.03, 0.055), uTint * 0.22, diff * 0.65);
          vec3 rimCol = mix(uTint, irid, 0.38);

          vec3 orbCol = core + rimCol * fres * 1.15 + vec3(0.92, 0.97, 1.0) * spec1 * 0.85 + uTint * spec2 * 0.45;
          col = mix(bg, orbCol, 0.84 * uIntensity);
        }

        // Subtle outer caustic ring
        float distEdge = abs(length(p) - orbR * 1.12);
        col += uTint * exp(-distEdge * 22.0) * 0.08 * uIntensity * (0.7 + 0.3 * uPulse);

        outColor = vec4(col, 1.0);
      }
    `;

    function compile(type, src) {
      const s = gl.createShader(type);
      gl.shaderSource(s, src);
      gl.compileShader(s);
      if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) {
        gl.deleteShader(s);
        return null;
      }
      return s;
    }

    const vs = compile(gl.VERTEX_SHADER, vsSource);
    const fs = compile(gl.FRAGMENT_SHADER, fsSource);
    if (vs && fs) {
      const prog = gl.createProgram();
      gl.attachShader(prog, vs);
      gl.attachShader(prog, fs);
      gl.linkProgram(prog);
      if (gl.getProgramParameter(prog, gl.LINK_STATUS)) {
        const quad = new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]);
        const vbo = gl.createBuffer();
        gl.bindBuffer(gl.ARRAY_BUFFER, vbo);
        gl.bufferData(gl.ARRAY_BUFFER, quad, gl.STATIC_DRAW);
        const locPos = gl.getAttribLocation(prog, "aPos");
        gl.enableVertexAttribArray(locPos);
        gl.vertexAttribPointer(locPos, 2, gl.FLOAT, false, 0, 0);

        const uRes = gl.getUniformLocation(prog, "uResolution");
        const uTime = gl.getUniformLocation(prog, "uTime");
        const uPulse = gl.getUniformLocation(prog, "uPulse");
        const uMouse = gl.getUniformLocation(prog, "uMouse");
        const uCenter = gl.getUniformLocation(prog, "uCenter");
        const uRadius = gl.getUniformLocation(prog, "uRadius");
        const uIntensity = gl.getUniformLocation(prog, "uIntensity");
        const uTint = gl.getUniformLocation(prog, "uTint");

        const renderGL = (nowMs) => {
          state.rafId = null;
          if (document.hidden) return;
          const now = nowMs * 0.001;
          const dt = state.lastTime ? Math.min(0.05, now - state.lastTime) : 0.016;
          state.lastTime = now;
          stepState(dt);
          resizeCanvas();

          gl.viewport(0, 0, canvas.width, canvas.height);
          gl.useProgram(prog);
          const pulseVal = Math.pow(0.5 + 0.5 * Math.sin(state.phase), 2.4);
          gl.uniform2f(uRes, canvas.width, canvas.height);
          gl.uniform1f(uTime, prefersReduced ? 0.0 : now);
          gl.uniform1f(uPulse, prefersReduced ? 0.2 : pulseVal);
          gl.uniform2f(uMouse, state.smoothMouseX, state.smoothMouseY);
          gl.uniform2f(uCenter, state.centerX, state.centerY);
          gl.uniform1f(uRadius, state.orbRadius * state.breatheScale);
          gl.uniform1f(uIntensity, state.intensity);
          gl.uniform3f(uTint, state.tint[0], state.tint[1], state.tint[2]);
          gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

          if (!prefersReduced) {
            state.rafId = requestAnimationFrame(renderGL);
          }
        };

        document.addEventListener("visibilitychange", () => {
          if (!document.hidden && !state.rafId) {
            state.lastTime = 0;
            state.rafId = requestAnimationFrame(renderGL);
          }
        });
        window.addEventListener("resize", () => {
          resizeCanvas();
          if (prefersReduced && !state.rafId) requestAnimationFrame(renderGL);
        });
        state.rafId = requestAnimationFrame(renderGL);
        return;
      }
    }
  }

  // Automatic 2D Canvas fallback if WebGL2 is unavailable
  const ctx2d = canvas.getContext("2d");
  if (!ctx2d) return;

  const render2D = (nowMs) => {
    state.rafId = null;
    if (document.hidden) return;
    const now = nowMs * 0.001;
    const dt = state.lastTime ? Math.min(0.05, now - state.lastTime) : 0.016;
    state.lastTime = now;
    stepState(dt);
    resizeCanvas();

    const w = canvas.width;
    const h = canvas.height;
    ctx2d.fillStyle = "#04060a";
    ctx2d.fillRect(0, 0, w, h);

    const pulse = Math.pow(0.5 + 0.5 * Math.sin(state.phase), 2.2);
    const cx = w * state.centerX + state.smoothMouseX * w * 0.025;
    const cy = h * state.centerY + state.smoothMouseY * h * 0.02;
    const r = Math.min(w, h) * state.orbRadius * state.breatheScale * (1 + 0.04 * pulse);
    const [cr, cg, cb] = state.tint.map((v) => Math.round(v * 255));

    const grad = ctx2d.createRadialGradient(cx, cy, r * 0.1, cx, cy, r * 1.45);
    grad.addColorStop(0, `rgba(${cr}, ${cg}, ${cb}, ${0.26 * state.intensity})`);
    grad.addColorStop(0.5, `rgba(${cr}, ${cg}, ${cb}, ${0.1 * state.intensity})`);
    grad.addColorStop(1, "rgba(4, 6, 10, 0)");
    ctx2d.fillStyle = grad;
    ctx2d.beginPath();
    ctx2d.arc(cx, cy, r * 1.45, 0, Math.PI * 2);
    ctx2d.fill();

    if (!prefersReduced) {
      state.rafId = requestAnimationFrame(render2D);
    }
  };

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && !state.rafId) {
      state.lastTime = 0;
      state.rafId = requestAnimationFrame(render2D);
    }
  });
  state.rafId = requestAnimationFrame(render2D);
})();
