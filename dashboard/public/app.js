(() => {
  "use strict";

  const RING_C = 2 * Math.PI * 74;
  const VIEW_TITLES = {
    home: "Home",
    sleep: "Sleep Studio",
    strain: "Strain & Live",
    breathe: "Breathe",
    trends: "Trends & Recovery",
    journal: "Journal & Insights",
    device: "Data & Device",
  };
  const HABIT_LABELS = {
    caffeine: "Caffeine", alcohol: "Alcohol", late_meal: "Late Meal", hydrated: "Hydrated",
    workout: "Workout", cold_plunge: "Cold Plunge", sauna: "Sauna", reading: "Reading",
    screen_before_bed: "Screen Before Bed", stressed: "High Stress", travel: "Travel", supplements: "Supplements",
  };
  const FORMULAS = {
    recovery: ["Recovery Score (0–100%)", "Compares today's HRV (rMSSD) and Resting HR against your rolling 7–30 day personal baseline. Displays 'Calibrating' until at least 3 baseline days and valid HRV exist."],
    strain: ["Day Strain (0.0–21.0)", "Banister TRIMP-inspired logarithmic curve over time-weighted Karvonen HR reserve zone minutes: 21 × (1 − exp(−load / 45))."],
    zones: ["Karvonen HR Zones (1–5)", "HRmax defaults to Tanaka (208 − 0.7 × age) and is user-overridable. When RHR is known, zones use %HRR (50/60/70/80/90%)."],
    hrv: ["HRV (Task Force Standard)", "rMSSD = √mean(ΔRR²) over contiguous valid intervals (300–2000 ms). SDNN = sample std dev in a rolling 60s window. Returns '--' with <5 valid consecutive intervals."],
  };
  const ZONE_COLORS = ["#5a6a82", "#2e8cff", "#10d97d", "#f5a623", "#ff3b5c"];

  const state = {
    activeView: "home",
    today: null,
    liveSamples: [],
    lastSampleId: 0,
    trendDays: 7,
    trendMetric: "avg_hr",
    rawTypeFilter: "all",
    journalTags: new Set(),
    journalLoadedDate: null,
    breatheTimerId: null,
    breatheRunning: false,
    breatheStartedAt: null,
    breathePreHr: null,
    breathePreRmssd: null,
  };

  const el = (id) => document.getElementById(id);
  const esc = (t) => String(t).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
  const fmtTime = (iso) => {
    if (!iso) return "--";
    const d = new Date(iso);
    return Number.isNaN(d.getTime()) ? iso : d.toISOString().replace("T", " ").slice(0, 19) + "Z";
  };
  const fmtShort = (iso) => {
    if (!iso) return "--";
    const d = new Date(iso);
    return Number.isNaN(d.getTime()) ? iso : d.toISOString().slice(11, 19);
  };
  const fmtDur = (sec) => {
    if (sec == null) return "In progress";
    const s = Math.round(sec), h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), r = s % 60;
    return h > 0 ? `${h}h ${m}m` : m > 0 ? `${m}m ${r}s` : `${r}s`;
  };
  const fmtMin = (m) => m == null ? "--" : `${Math.floor(m / 60)}:${String(Math.round(m % 60)).padStart(2, "0")}`;

  function setRing(id, frac) {
    const c = el(id);
    if (!c) return;
    c.style.strokeDasharray = `${RING_C}`;
    c.style.strokeDashoffset = `${RING_C * (1 - Math.max(0, Math.min(1, frac || 0)))}`;
  }

  function drawChart(canvas, emptyEl, tipEl, points, opts = {}) {
    if (!canvas) return;
    const key = opts.valueKey || "bpm", lKey = opts.labelKey || "received_at_utc";
    const valid = (points || []).filter((p) => typeof p[key] === "number");
    if (valid.length === 0) {
      if (emptyEl) emptyEl.classList.add("visible");
      const ctx = canvas.getContext("2d");
      if (ctx) ctx.clearRect(0, 0, canvas.width, canvas.height);
      if (tipEl) tipEl.style.display = "none";
      return;
    }
    if (emptyEl) emptyEl.classList.remove("visible");

    const rect = canvas.parentElement.getBoundingClientRect();
    const w = Math.max(rect.width, 180), h = Math.max(rect.height, 90), dpr = window.devicePixelRatio || 1;
    canvas.width = Math.round(w * dpr); canvas.height = Math.round(h * dpr);
    const ctx = canvas.getContext("2d");
    ctx.scale(dpr, dpr); ctx.clearRect(0, 0, w, h);

    const compact = Boolean(opts.compact);
    const pad = compact ? { top: 8, right: 6, bottom: 8, left: 6 } : { top: 18, right: 32, bottom: 28, left: 46 };
    const pw = w - pad.left - pad.right, ph = h - pad.top - pad.bottom;
    const vals = valid.map((p) => p[key]);
    let minV = Math.min(...vals), maxV = Math.max(...vals);
    if (maxV - minV < 1) { minV -= 1; maxV += 1; } else { const m = (maxV - minV) * 0.14; minV -= m; maxV += m; }
    if (opts.minZero && minV < 0) minV = 0;

    const xF = (i) => valid.length === 1 ? pad.left + pw / 2 : pad.left + (i / (valid.length - 1)) * pw;
    const yF = (v) => pad.top + ((maxV - v) / (maxV - minV)) * ph;

    if (!compact) {
      ctx.strokeStyle = "rgba(255,255,255,0.07)"; ctx.lineWidth = 1;
      ctx.font = "11px ui-monospace, Menlo, monospace"; ctx.fillStyle = "#8492a6";
      ctx.textAlign = "right"; ctx.textBaseline = "middle";
      for (let i = 0; i <= 4; i++) {
        const v = minV + ((maxV - minV) * i) / 4, y = yF(v);
        ctx.beginPath(); ctx.moveTo(pad.left, y); ctx.lineTo(w - pad.right, y); ctx.stroke();
        ctx.fillText(String(Math.round(v * 10) / 10), pad.left - 8, y);
      }
      ctx.textAlign = "center"; ctx.textBaseline = "top";
      const nLbl = Math.min(valid.length, 6);
      for (let i = 0; i < nLbl; i++) {
        const idx = nLbl === 1 ? 0 : Math.round((i / (nLbl - 1)) * (valid.length - 1));
        const txt = opts.isDate ? String(valid[idx][lKey]).slice(5) : fmtShort(valid[idx][lKey]);
        ctx.fillText(txt, xF(idx), h - 18);
      }
    }

    const grad = ctx.createLinearGradient(0, pad.top, 0, pad.top + ph);
    grad.addColorStop(0, opts.fillTop || "rgba(0,229,255,0.22)");
    grad.addColorStop(1, "rgba(0,0,0,0)");
    ctx.beginPath(); ctx.moveTo(xF(0), pad.top + ph);
    valid.forEach((p, i) => ctx.lineTo(xF(i), yF(p[key])));
    ctx.lineTo(xF(valid.length - 1), pad.top + ph); ctx.closePath();
    ctx.fillStyle = grad; ctx.fill();

    ctx.beginPath();
    valid.forEach((p, i) => { if (i === 0) ctx.moveTo(xF(i), yF(p[key])); else ctx.lineTo(xF(i), yF(p[key])); });
    ctx.strokeStyle = opts.color || "#00e5ff"; ctx.lineWidth = compact ? 1.8 : 2.2; ctx.lineJoin = "round"; ctx.stroke();
    ctx.beginPath(); ctx.arc(xF(valid.length - 1), yF(valid[valid.length - 1][key]), compact ? 3 : 4, 0, Math.PI * 2);
    ctx.fillStyle = opts.color || "#00e5ff"; ctx.fill();

    if (!compact && tipEl) {
      canvas.onmousemove = (evt) => {
        const r = canvas.getBoundingClientRect(), mx = evt.clientX - r.left;
        const idx = Math.round(Math.max(0, Math.min(1, (mx - pad.left) / Math.max(1, r.width - pad.left - pad.right))) * (valid.length - 1));
        const pt = valid[idx];
        const lbl = opts.isDate ? pt[lKey] : fmtShort(pt[lKey]) + "Z";
        tipEl.innerHTML = `<strong>${pt[key]}${opts.unit || ""}</strong><div style="color:#8492a6">${esc(lbl)}</div>`;
        tipEl.style.display = "block";
        tipEl.style.left = `${Math.min(Math.max(mx + 12, 8), r.width - 150)}px`;
        tipEl.style.top = "10px";
      };
      canvas.onmouseleave = () => { tipEl.style.display = "none"; };
    }
  }

  function renderToday(data) {
    state.today = data;
    el("topbarDate").textContent = data.date || "--";
    el("sidebarProfileName").textContent = `${data.profile.display_name} • Max HR ${data.profile.max_hr}`;

    const hm = data.health_monitor;
    const demoBadge = el("demoModeBadge");
    if (demoBadge) demoBadge.hidden = !data.demo_mode;
    el("livePulseDot").classList.toggle("live", Boolean(data.is_recording));
    el("chipStrapText").textContent = data.demo_mode ? "Demo Strap" : (data.is_recording ? "Recording Live" : (data.ble_status || "Scanning for BLE strap..."));
    el("chipBattery").textContent = hm.battery != null ? `Battery ${hm.battery}%` : "Battery --%";
    el("chipCrc").textContent = hm.crc_pct != null ? `CRC ${hm.crc_pct.toFixed(1)}%` : "CRC --%";
    el("breatheLiveBadge").textContent = `Live HR: ${hm.live_bpm ?? "--"} bpm | rMSSD: ${hm.hrv_rmssd ?? "--"}`;

    const rec = data.recovery;
    if (rec.score != null) {
      el("recoveryValue").textContent = `${rec.score}%`;
      el("recoverySub").textContent = rec.status;
      setRing("ringRecovery", rec.score / 100);
      el("recoveryBadge").textContent = rec.status;
      el("recoveryBadge").className = `badge ${rec.status === "high" ? "badge-high" : rec.status === "moderate" ? "badge-mid" : "badge-low"}`;
      el("ringRecovery").style.stroke = rec.status === "high" ? "url(#gradRecovery)" : rec.status === "moderate" ? "url(#gradRecoveryMid)" : "#ff3b5c";
    } else {
      el("recoveryValue").textContent = "--";
      el("recoverySub").textContent = `Calibrating · Day ${rec.baseline_days_ready} of ${rec.baseline_days_required}`;
      setRing("ringRecovery", Math.min(rec.baseline_days_ready / rec.baseline_days_required, 0.35));
      el("recoveryBadge").textContent = "Calibrating";
      el("recoveryBadge").className = "badge badge-mid";
      el("ringRecovery").style.stroke = "url(#gradRecoveryMid)";
    }

    // Drive WebGL2 liquid-glass shader with real telemetry
    if (window.NaivoPulseFX) {
      const tintHex = rec.status === "high" ? "#10D97D" : state.activeView === "sleep" ? "#7C6AFF" : state.activeView === "strain" ? "#2E8CFF" : "#00E5FF";
      window.NaivoPulseFX.setTelemetry({
        bpm: hm.live_bpm ?? 60,
        isLive: Boolean(data.is_recording),
        tintHex,
      });
    }
    el("recoveryHrv").textContent = rec.hrv_rmssd != null ? `${rec.hrv_rmssd}ms` : "--";
    el("recoveryRhr").textContent = rec.rhr != null ? `${rec.rhr}` : "--";
    el("recoveryBase").textContent = `${rec.baseline_days_ready}/${rec.baseline_days_required}d`;

    const st = data.strain;
    const sp = Math.min(st.score / 21, 1);
    el("strainValue").textContent = st.score.toFixed(1);
    el("strainAvgHr").textContent = st.avg_hr ?? "--";
    el("strainMaxHr").textContent = st.max_hr ?? "--";
    el("strainKcal").textContent = st.est_calories > 0 ? st.est_calories : "--";
    setRing("ringStrain", sp);
    el("strainTabValue").textContent = st.score.toFixed(1);
    el("strainTabActive").textContent = `${st.active_minutes.toFixed(1)} active min`;
    el("strainTabAvg").textContent = st.avg_hr ?? "--";
    el("strainTabMax").textContent = st.max_hr ?? "--";
    el("strainTabKcal").textContent = st.est_calories > 0 ? st.est_calories : "--";
    setRing("ringStrainTab", sp);

    const sl = data.sleep;
    const needH = `${(sl.need_minutes / 60).toFixed(1)}h`;
    el("sleepNeed").textContent = needH; el("sleepTabNeed").textContent = needH;
    if (sl.score != null) {
      el("sleepValue").textContent = `${sl.score}%`; el("sleepSub").textContent = sl.status === "imported_csv" ? "CSV baseline" : "detected";
      el("sleepBadge").textContent = "Tracked"; el("sleepActual").textContent = fmtMin(sl.total_minutes); el("sleepDebt").textContent = fmtMin(sl.debt_minutes);
      setRing("ringSleep", sl.score / 100);
      el("sleepTabValue").textContent = `${sl.score}%`; el("sleepTabActual").textContent = fmtMin(sl.total_minutes); el("sleepTabDebt").textContent = fmtMin(sl.debt_minutes);
      el("sleepTabBadge").textContent = sl.status === "imported_csv" ? "Imported" : "Duration Only";
      setRing("ringSleepTab", sl.score / 100);
    } else {
      el("sleepValue").textContent = "--"; el("sleepSub").textContent = "No overnight data yet"; el("sleepBadge").textContent = "Pending";
      el("sleepActual").textContent = "--"; el("sleepDebt").textContent = "--"; setRing("ringSleep", 0);
      el("sleepTabValue").textContent = "--"; el("sleepTabActual").textContent = "--"; el("sleepTabDebt").textContent = "--";
      el("sleepTabBadge").textContent = "No Overnight Data"; setRing("ringSleepTab", 0);
    }
    if (sl.reason) el("sleepEmptyReason").textContent = sl.reason;

    el("homeLiveBpm").textContent = hm.live_bpm ?? "--";
    el("rrStatusPill").textContent = hm.rr_locked ? "RR Locked" : "Awaiting optical RR lock";
    el("rrStatusPill").className = `badge ${hm.rr_locked ? "badge-high" : "badge-cyan"}`;
    el("hmRhr").textContent = hm.rhr ?? "--"; el("hmRhrFlag").textContent = `bpm (${hm.rhr_flag})`;
    el("hmRmssd").textContent = hm.hrv_rmssd ?? "--"; el("hmHrvFlag").textContent = `ms (${hm.hrv_flag})`;
    el("hmSdnn").textContent = hm.hrv_sdnn ?? "--";
    el("hmResp").textContent = hm.respiratory_rate ?? "--";
    el("hmBattery").textContent = hm.battery != null ? `${hm.battery}%` : "--";
    el("hmCrc").textContent = hm.crc_pct != null ? `${hm.crc_pct.toFixed(1)}%` : "--";
    el("hmCrcSub").textContent = `${hm.crc_valid_packets}/${hm.total_packets} pkts`;
    el("hmOverallBadge").textContent = hm.overall_flag === "in_range" ? "In Range" : hm.overall_flag === "elevated" ? "Elevated" : "Calibrating";
    el("hmOverallBadge").className = `badge ${hm.overall_flag === "in_range" ? "badge-high" : hm.overall_flag === "elevated" ? "badge-low" : "badge-mid"}`;

    const methodLbl = st.method === "karvonen_hrr" ? "Karvonen %HRR" : "%HRmax";
    el("homeZoneMeta").textContent = `${methodLbl} • Max HR ${data.profile.max_hr}`;
    el("zonesSubText").textContent = `Method: ${methodLbl} • Max HR ${data.profile.max_hr} bpm • RHR ${hm.rhr ?? "--"} bpm`;
    el("homeZoneBar").innerHTML = st.zones.map((z, i) => `<div class="zone-seg z${i + 1}" style="width:${z.pct}%" title="Z${z.zone} ${z.label}: ${z.pct}%"></div>`).join("");
    el("homeZoneLegend").innerHTML = st.zones.map((z) => `<div class="zone-legend-item">Z${z.zone}<strong>${z.pct}%</strong></div>`).join("");

    const hs = data.weekly_healthspan;
    el("hsText").textContent = `${hs.zone45_minutes.toFixed(1)} / ${hs.goal_minutes} min`;
    el("hsFill").style.width = `${hs.pct}%`;

    el("zonesList").innerHTML = st.zones.map((z, i) => `
      <div class="zone-row">
        <strong>Z${z.zone} &bull; ${z.label}</strong>
        <span class="mono muted">${z.min_bpm}&ndash;${z.max_bpm} bpm</span>
        <div class="zone-row-bar"><div class="zone-row-fill" style="width:${z.pct}%;background:${ZONE_COLORS[i]}"></div></div>
        <span class="mono" style="text-align:right">${(z.seconds / 60).toFixed(1)}m (${z.pct}%)</span>
      </div>`).join("");

    if (state.activeView === "trends") {
      drawChart(el("stressChart"), el("stressEmpty"), el("stressTooltip"), data.stress_series, {
        valueKey: "stress", labelKey: "timestamp", color: "#f5a623", fillTop: "rgba(245,166,35,0.22)", unit: " stress", minZero: true,
      });
    }
  }

  async function refreshLive() {
    const q = state.lastSampleId > 0 ? `/api/live?since_id=${state.lastSampleId}&limit=300` : `/api/live?limit=300`;
    const res = await fetch(q, { cache: "no-store" });
    if (!res.ok) return;
    const data = await res.json();
    if (Array.isArray(data.samples) && data.samples.length > 0) {
      state.liveSamples = state.lastSampleId === 0 ? data.samples : state.liveSamples.concat(data.samples).slice(-300);
      state.lastSampleId = data.last_id;
    }
    el("homeLiveMeta").textContent = `${state.liveSamples.length} samples`;
    if (state.liveSamples.length > 0) {
      const bpms = state.liveSamples.map((s) => s.bpm);
      el("strainChartMeta").textContent = `min ${Math.min(...bpms)} avg ${(bpms.reduce((a, b) => a + b, 0) / bpms.length).toFixed(1)} max ${Math.max(...bpms)} bpm`;
    }
    drawChart(el("homeSparkChart"), null, null, state.liveSamples, { compact: true });
    if (state.activeView === "strain") {
      drawChart(el("strainLiveChart"), el("strainChartEmpty"), el("strainTooltip"), state.liveSamples, { unit: " bpm" });
    }
  }

  async function refreshSessions() {
    const res = await fetch("/api/sessions", { cache: "no-store" });
    if (!res.ok) return;
    const data = await res.json();
    if (!data.sessions || data.sessions.length === 0) {
      el("sessionsCards").innerHTML = '<div class="empty-state">No sessions recorded yet.</div>';
      return;
    }
    el("sessionsCards").innerHTML = data.sessions.map((s) => `
      <div class="session-card" data-sid="${s.id}">
        <div class="session-card-head"><span>Session #${s.id}</span><span class="mono muted">${fmtDur(s.duration_seconds)}</span></div>
        <div class="session-card-meta">${esc(fmtTime(s.started_at_utc))}</div>
        <div class="session-card-stats"><span>${s.sample_count} samples</span><span>HR ${s.min_bpm ?? "--"}/${s.avg_bpm ?? "--"}/${s.max_bpm ?? "--"}</span><span>${s.battery_end ?? s.battery_start ?? "--"}%</span></div>
      </div>`).join("");
    el("sessionsCards").querySelectorAll(".session-card").forEach((c) => c.addEventListener("click", () => openDrawer(Number(c.dataset.sid))));
  }

  async function openDrawer(sid) {
    const res = await fetch(`/api/sessions/${sid}`, { cache: "no-store" });
    if (!res.ok) return;
    const d = await res.json(), s = d.session;
    el("drawerTitle").textContent = `Session #${s.id} — ${s.device_name || "WHOOP"}`;
    el("drawerSub").textContent = `${fmtTime(s.started_at_utc)} • ${fmtDur(s.duration_seconds)} • Battery ${s.battery_start ?? "--"}% → ${s.battery_end ?? "--"}%`;
    el("drawerStats").innerHTML = `
      <div class="diag-stat"><span>Min HR</span><strong>${s.min_bpm ?? "--"}</strong></div>
      <div class="diag-stat"><span>Avg HR</span><strong>${s.avg_bpm ?? "--"}</strong></div>
      <div class="diag-stat"><span>Max HR</span><strong>${s.max_bpm ?? "--"}</strong></div>
      <div class="diag-stat"><span>CRC Rate</span><strong>${s.crc_valid_pct ?? "--"}%</strong></div>`;
    el("sessionDrawerBackdrop").hidden = false;
    drawChart(el("drawerChart"), el("drawerChartEmpty"), el("drawerTooltip"), d.samples || [], { color: "#2e8cff", fillTop: "rgba(46,140,255,0.22)", unit: " bpm" });
  }

  async function refreshTrends() {
    const res = await fetch(`/api/trends?days=${state.trendDays}`, { cache: "no-store" });
    if (!res.ok) return;
    const data = await res.json();
    el("calText").textContent = `Day ${data.days_with_data} of ${data.baseline_days_required}`;
    el("calFill").style.width = `${Math.min(100, (data.days_with_data / data.baseline_days_required) * 100)}%`;
    const cmap = {
      avg_hr: ["#00e5ff", "rgba(0,229,255,0.2)", " bpm"],
      hrv_rmssd: ["#10d97d", "rgba(16,217,125,0.2)", " ms"],
      strain: ["#2e8cff", "rgba(46,140,255,0.2)", ""],
      sleep_minutes: ["#7c6aff", "rgba(124,106,255,0.2)", " min"],
      sample_count: ["#f5a623", "rgba(245,166,35,0.2)", " samples"],
    };
    const [color, fillTop, unit] = cmap[state.trendMetric] || cmap.avg_hr;
    drawChart(el("trendsChart"), el("trendsEmpty"), el("trendsTooltip"), data.series, {
      color, fillTop, unit, valueKey: state.trendMetric, labelKey: "date", isDate: true,
      minZero: state.trendMetric === "strain" || state.trendMetric === "sample_count" || state.trendMetric === "sleep_minutes",
    });
    if (state.today) {
      drawChart(el("stressChart"), el("stressEmpty"), el("stressTooltip"), state.today.stress_series, {
        valueKey: "stress", labelKey: "timestamp", color: "#f5a623", fillTop: "rgba(245,166,35,0.22)", unit: " stress", minZero: true,
      });
    }
  }

  async function refreshJournal(dateStr = null) {
    const res = await fetch(`/api/journal${dateStr ? `?date=${encodeURIComponent(dateStr)}` : ""}`, { cache: "no-store" });
    if (!res.ok) return;
    const data = await res.json();
    state.journalLoadedDate = data.entry.date;
    state.journalTags = new Set(data.entry.tags || []);
    el("journalDate").value = data.entry.date;
    el("journalNote").value = data.entry.note || "";
    el("journalDaysMeta").textContent = `${data.logged_days} day${data.logged_days === 1 ? "" : "s"} logged • needs 5 yes / 5 no per habit`;
    el("habitGrid").innerHTML = data.available_tags.map((tag) => {
      const on = state.journalTags.has(tag);
      return `<button type="button" class="habit-btn${on ? " on" : ""}" data-tag="${tag}"><span>${esc(HABIT_LABELS[tag] || tag)}</span><span>${on ? "ON" : "OFF"}</span></button>`;
    }).join("");
    el("habitGrid").querySelectorAll(".habit-btn").forEach((b) => b.addEventListener("click", () => {
      const t = b.dataset.tag;
      if (state.journalTags.has(t)) state.journalTags.delete(t); else state.journalTags.add(t);
      const on = state.journalTags.has(t);
      b.classList.toggle("on", on); b.lastElementChild.textContent = on ? "ON" : "OFF";
    }));
    refreshInsights();
  }

  async function refreshInsights() {
    const res = await fetch("/api/insights", { cache: "no-store" });
    if (!res.ok) return;
    const data = await res.json();
    el("insightsList").innerHTML = (data.correlations || []).map((c) => {
      const status = c.ready
        ? `<strong style="color:${(c.recovery_delta_pct || 0) >= 0 ? "#10d97d" : "#ff3b5c"}">${c.recovery_delta_pct != null ? `${c.recovery_delta_pct > 0 ? "+" : ""}${c.recovery_delta_pct}% Rec` : "--"} | ${c.hrv_delta_ms != null ? `${c.hrv_delta_ms > 0 ? "+" : ""}${c.hrv_delta_ms}ms HRV` : "--"}</strong>`
        : `<span class="mono muted">Y:${c.yes_count}/${c.needed} N:${c.no_count}/${c.needed}</span>`;
      const pct = Math.min(100, ((Math.min(c.yes_count, c.needed) + Math.min(c.no_count, c.needed)) / (c.needed * 2)) * 100);
      return `<div class="insight-row"><div class="insight-top"><strong>${esc(HABIT_LABELS[c.habit] || c.habit)}</strong>${status}</div><div class="cal-track"><div class="cal-fill" style="width:${pct}%"></div></div></div>`;
    }).join("");
  }

  async function refreshBreathe() {
    const res = await fetch("/api/breathe", { cache: "no-store" });
    if (!res.ok) return;
    const data = await res.json();
    if (!data.sessions || data.sessions.length === 0) {
      el("breatheHistory").innerHTML = '<div class="empty-state">No guided breathing sessions logged yet.</div>';
      return;
    }
    el("breatheHistory").innerHTML = data.sessions.map((s) => `
      <div class="journal-row"><strong>${esc(s.pattern)}</strong> &bull; ${fmtDur(s.duration_sec)}
        <div class="muted mono">${esc(fmtTime(s.started_at_utc))} | HR: ${s.pre_hr ?? "--"} → ${s.post_hr ?? "--"} | rMSSD: ${s.pre_rmssd ?? "--"} → ${s.post_rmssd ?? "--"}</div>
      </div>`).join("");
  }

  function startBreathe() {
    if (state.breatheRunning) return;
    const [patternSpec, patternName] = el("breatheProtocol").value.split("|");
    const [inS, h1S, outS, h2S] = patternSpec.split(",").map(Number);
    const totalSec = Number(el("breatheDuration").value);
    let remaining = totalSec, phaseIdx = 0, phaseLeft = inS;
    const phases = [["Inhale", inS, "inhale"], ["Hold", h1S, "hold"], ["Exhale", outS, "exhale"], ["Hold", h2S, "hold"]].filter((p) => p[1] > 0);

    state.breatheRunning = true;
    state.breatheStartedAt = new Date().toISOString();
    state.breathePreHr = state.today?.health_monitor?.live_bpm ?? null;
    state.breathePreRmssd = state.today?.health_monitor?.hrv_rmssd ?? null;
    el("breatheStartBtn").disabled = true;
    el("breatheStopBtn").disabled = false;
    el("breatheFeedback").textContent = "";

    const renderPhase = () => {
      const [name, , cls] = phases[phaseIdx];
      el("breathePhase").textContent = name;
      el("breatheOrb").className = `breathe-orb ${cls}`;
      el("breatheTimer").textContent = `${String(Math.floor(remaining / 60)).padStart(2, "0")}:${String(remaining % 60).padStart(2, "0")}`;
      if (window.NaivoPulseFX) {
        const scale = cls === "inhale" ? 1.30 : cls === "hold" ? 1.22 : 0.88;
        window.NaivoPulseFX.setTelemetry({ breatheScale: scale });
      }
    };
    renderPhase();

    state.breatheTimerId = setInterval(() => {
      remaining -= 1; phaseLeft -= 1;
      if (remaining <= 0) { stopBreathe(patternName, totalSec); return; }
      if (phaseLeft <= 0) { phaseIdx = (phaseIdx + 1) % phases.length; phaseLeft = phases[phaseIdx][1]; }
      renderPhase();
    }, 1000);
  }

  async function stopBreathe(patternName = null, plannedSec = null) {
    if (!state.breatheRunning) return;
    clearInterval(state.breatheTimerId); state.breatheTimerId = null;
    state.breatheRunning = false;
    el("breatheStartBtn").disabled = false; el("breatheStopBtn").disabled = true;
    el("breatheOrb").className = "breathe-orb"; el("breathePhase").textContent = "Complete";
    if (window.NaivoPulseFX) window.NaivoPulseFX.setTelemetry({ breatheScale: 1.0 });
    const pName = patternName || el("breatheProtocol").value.split("|")[1];
    const startedMs = new Date(state.breatheStartedAt).getTime();
    const elapsed = Math.max(15, Math.round((Date.now() - startedMs) / 1000));
    const res = await fetch("/api/breathe", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        started_at_utc: state.breatheStartedAt,
        ended_at_utc: new Date().toISOString(),
        pattern: pName,
        duration_sec: plannedSec || elapsed,
        pre_hr: state.breathePreHr,
        post_hr: state.today?.health_monitor?.live_bpm ?? null,
        pre_rmssd: state.breathePreRmssd,
        post_rmssd: state.today?.health_monitor?.hrv_rmssd ?? null,
      }),
    });
    if (res.ok) { el("breatheFeedback").textContent = "Session saved."; refreshBreathe(); }
  }

  async function refreshProfile() {
    const res = await fetch("/api/profile", { cache: "no-store" });
    if (!res.ok) return;
    const p = await res.json();
    el("profName").value = p.display_name; el("profAge").value = p.age;
    el("profMaxHr").value = p.max_hr; el("profRhrTarget").value = p.rhr_target;
    el("profSleepNeed").value = p.sleep_need_hours; el("profZ45").value = p.weekly_z45_goal_min;
  }

  async function refreshHistoryProbe() {
    const res = await fetch("/api/history-probe", { cache: "no-store" });
    if (!res.ok) return;
    const d = await res.json();
    if (!d.available) { el("historyProbeBody").innerHTML = '<div class="muted">No capture found.</div>'; return; }
    const types = Object.entries(d.type_counts).map(([k, v]) => `${k}: ${v}`).join(" · ");
    const first2f = d.packets_2f[0]?.candidate_timestamps?.[0]?.iso_utc || "--";
    el("historyProbeBody").innerHTML = `
      <div class="diag-stat"><span>Total / CRC Valid</span><strong>${d.crc_valid_packets}/${d.total_packets}</strong></div>
      <div class="diag-stat"><span>0x2F Historical</span><strong>${d.packets_2f.length} frames</strong></div>
      <div class="diag-stat"><span>0x31 Metadata</span><strong>${d.packets_31.length} frames</strong></div>
      <div class="diag-stat"><span>First 0x2F TS (off 11)</span><strong>${esc(first2f.slice(11, 19))}Z</strong></div>
      <div class="diag-stat" style="grid-column:span 2"><span>Packet Breakdown</span><strong>${esc(types)}</strong></div>`;
  }

  async function refreshRaw() {
    const res = await fetch(`/api/raw?limit=120&type=${encodeURIComponent(state.rawTypeFilter)}`, { cache: "no-store" });
    if (!res.ok) return;
    const d = await res.json();
    el("rawTableBody").innerHTML = (!d.packets || d.packets.length === 0)
      ? '<tr><td colspan="7" class="table-empty">No matching packets.</td></tr>'
      : d.packets.map((p) => `<tr><td>#${p.id}</td><td>${esc(fmtTime(p.received_at_utc))}</td><td>${esc(p.characteristic_short)}</td><td>${esc(p.packet_type || "--")}</td><td>${p.length}</td><td><span class="badge ${p.crc_valid ? "badge-high" : "badge-low"}">${p.crc_valid ? "OK" : "FAIL"}</span></td><td class="hex-cell" title="${esc(p.hex)}">${esc(p.hex)}</td></tr>`).join("");
  }

  function switchView(view) {
    state.activeView = view;
    el("viewTitle").textContent = VIEW_TITLES[view] || view;
    if (window.NaivoPulseFX) {
      window.NaivoPulseFX.setTelemetry({ view, breatheScale: 1.0 });
    }
    document.querySelectorAll(".nav-item").forEach((b) => {
      const a = b.dataset.view === view;
      b.classList.toggle("active", a); b.setAttribute("aria-selected", a ? "true" : "false");
    });
    document.querySelectorAll(".view").forEach((v) => v.classList.toggle("active", v.id === `view-${view}`));
    if (view === "strain") { refreshSessions(); drawChart(el("strainLiveChart"), el("strainChartEmpty"), el("strainTooltip"), state.liveSamples, { unit: " bpm" }); }
    else if (view === "sleep") { refreshV12(); }
    else if (view === "breathe") { refreshBreathe(); }
    else if (view === "trends") { refreshTrends(); refreshV12(); }
    else if (view === "journal") { refreshJournal(state.journalLoadedDate); }
    else if (view === "device") { refreshProfile(); refreshHistoryProbe(); refreshRaw(); refreshV12(); }
  }

  function applyTheme(theme) {
    const t = theme === "light" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", t);
    try { localStorage.setItem("rawbeat-theme", t); } catch (_) {}
    const btn = el("themeToggleBtn");
    if (btn) btn.textContent = t === "light" ? "Dark Mode" : "Light Mode";
  }

  function playWakeChime() {
    try {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      const ctx = new AC();
      const notes = [523.25, 659.25, 783.99];
      notes.forEach((freq, i) => {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.type = "sine";
        osc.frequency.value = freq;
        const start = ctx.currentTime + i * 0.22;
        gain.gain.setValueAtTime(0.0001, start);
        gain.gain.exponentialRampToValueAtTime(0.14, start + 0.04);
        gain.gain.exponentialRampToValueAtTime(0.0001, start + 0.7);
        osc.connect(gain);
        gain.connect(ctx.destination);
        osc.start(start);
        osc.stop(start + 0.72);
      });
      if ("Notification" in window && Notification.permission === "default") {
        Notification.requestPermission().catch(() => {});
      }
    } catch (_) {}
  }

  function drawHypnogram(canvas, emptyEl, epochs) {
    if (!canvas) return;
    if (!epochs || epochs.length === 0) {
      if (emptyEl) emptyEl.classList.add("visible");
      const ctx = canvas.getContext("2d");
      if (ctx) ctx.clearRect(0, 0, canvas.width, canvas.height);
      return;
    }
    if (emptyEl) emptyEl.classList.remove("visible");
    const rect = canvas.parentElement.getBoundingClientRect();
    const w = Math.max(rect.width, 200), h = Math.max(rect.height, 160), dpr = window.devicePixelRatio || 1;
    canvas.width = Math.round(w * dpr); canvas.height = Math.round(h * dpr);
    const ctx = canvas.getContext("2d");
    ctx.scale(dpr, dpr); ctx.clearRect(0, 0, w, h);

    const levels = { AWAKE: 0, REM: 1, LIGHT: 2, DEEP_SWS: 3 };
    const colors = { AWAKE: "#f97316", REM: "#a78bfa", LIGHT: "#38bdf8", DEEP_SWS: "#2563eb" };
    const labels = ["Awake", "REM", "Light", "Deep"];
    const pad = { top: 18, right: 16, bottom: 24, left: 50 };
    const pw = w - pad.left - pad.right, ph = h - pad.top - pad.bottom;
    const isLight = document.documentElement.getAttribute("data-theme") === "light";

    ctx.font = "11px ui-monospace, Menlo, monospace";
    ctx.fillStyle = isLight ? "#475569" : "#8b9ab0";
    ctx.strokeStyle = isLight ? "rgba(15,23,42,0.08)" : "rgba(255,255,255,0.07)";
    ctx.textAlign = "right"; ctx.textBaseline = "middle";
    for (let i = 0; i < 4; i++) {
      const y = pad.top + (i / 3) * ph;
      ctx.beginPath(); ctx.moveTo(pad.left, y); ctx.lineTo(w - pad.right, y); ctx.stroke();
      ctx.fillText(labels[i], pad.left - 8, y);
    }

    const barW = Math.max(2, pw / epochs.length);
    epochs.forEach((ep, i) => {
      const lv = levels[ep.stage] ?? 2;
      const y = pad.top + (lv / 3) * ph;
      const x = pad.left + (i / epochs.length) * pw;
      ctx.fillStyle = colors[ep.stage] || "#38bdf8";
      ctx.fillRect(x, y - 6, Math.ceil(barW), 12);
    });
  }

  function drawSleepOverlay(canvas, emptyEl, epochs) {
    if (!canvas) return;
    if (!epochs || epochs.length === 0) {
      if (emptyEl) emptyEl.classList.add("visible");
      const ctx = canvas.getContext("2d");
      if (ctx) ctx.clearRect(0, 0, canvas.width, canvas.height);
      return;
    }
    if (emptyEl) emptyEl.classList.remove("visible");
    const rect = canvas.parentElement.getBoundingClientRect();
    const w = Math.max(rect.width, 200), h = Math.max(rect.height, 160), dpr = window.devicePixelRatio || 1;
    canvas.width = Math.round(w * dpr); canvas.height = Math.round(h * dpr);
    const ctx = canvas.getContext("2d");
    ctx.scale(dpr, dpr); ctx.clearRect(0, 0, w, h);

    const pad = { top: 18, right: 16, bottom: 24, left: 40 };
    const pw = w - pad.left - pad.right, ph = h - pad.top - pad.bottom;
    const hrs = epochs.map((e) => e.hr_bpm || 0).filter((v) => v > 0);
    const hrvs = epochs.map((e) => e.hrv_ms || 0).filter((v) => v > 0);
    if (!hrs.length) return;
    const minH = Math.min(...hrs) - 4, maxH = Math.max(...hrs) + 4;
    const xF = (i) => epochs.length === 1 ? pad.left + pw / 2 : pad.left + (i / (epochs.length - 1)) * pw;
    const yH = (v) => pad.top + ((maxH - v) / Math.max(1, maxH - minH)) * ph;

    ctx.strokeStyle = "#00e5ff"; ctx.lineWidth = 2; ctx.beginPath();
    epochs.forEach((e, i) => { const x = xF(i), y = yH(e.hr_bpm || minH); i === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y); });
    ctx.stroke();

    if (hrvs.length) {
      const minV = Math.min(...hrvs) - 5, maxV = Math.max(...hrvs) + 5;
      const yV = (v) => pad.top + ((maxV - v) / Math.max(1, maxV - minV)) * ph;
      ctx.strokeStyle = "#10d97d"; ctx.lineWidth = 2; ctx.beginPath();
      epochs.forEach((e, i) => { const x = xF(i), y = yV(e.hrv_ms || minV); i === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y); });
      ctx.stroke();
    }
  }

  async function refreshV12() {
    try {
      const previewOn = Boolean(el("previewSleepToggle")?.checked);
      const url = previewOn ? "/api/v12/overview?preview_sleep=1" : "/api/v12/overview";
      const res = await fetch(url, { cache: "no-store" });
      if (!res.ok) return;
      const d = await res.json();
      const ss = d.sync_status || {};
      const chip = el("chipSync");
      if (chip) {
        chip.textContent = ss.is_syncing
          ? `0x2F Syncing: ${ss.synced_count}`
          : `0x2F Sync: ${d.historical_samples_count || ss.synced_count || 0}`;
      }
      if (el("diagSyncState")) el("diagSyncState").textContent = ss.is_syncing ? "Syncing..." : "Idle";
      if (el("diagSyncCount")) el("diagSyncCount").textContent = String(d.historical_samples_count ?? ss.synced_count ?? 0);
      if (el("diagRtcStatus")) el("diagRtcStatus").textContent = ss.rtc_status || "UNKNOWN";
      if (el("diagSyncLog")) el("diagSyncLog").textContent = ss.last_log || "--";

      // Stress gauge on Home
      const latestDaily = (d.daily_metrics && d.daily_metrics[0]) || null;
      if (latestDaily && typeof latestDaily.stress_avg === "number") {
        const st = Math.max(0, Math.min(3, latestDaily.stress_avg));
        const label = st < 1.0 ? "Restorative" : st < 2.0 ? "Moderate" : "High";
        if (el("homeStressBadge")) el("homeStressBadge").textContent = `${st.toFixed(1)} / 3.0`;
        if (el("homeStressFill")) el("homeStressFill").style.width = `${(st / 3) * 100}%`;
        if (el("homeStressStatus")) el("homeStressStatus").textContent = label;
        if (el("homeStressNote")) {
          el("homeStressNote").textContent = `${label} · ${latestDaily.date_iso} · Est ${latestDaily.est_kcal || 0} kcal`;
        }
      }

      // Sleep Planner & 4-stage Sleep Studio
      const plan = d.sleep_planner || {};
      if (el("sleepPlanBed")) el("sleepPlanBed").textContent = plan.recommended_bedtime || "--";
      if (el("sleepPlanWake")) el("sleepPlanWake").textContent = plan.target_wake_time || "--";

      const fmtHm = (m) => `${Math.floor((m || 0) / 60)}h ${Math.round((m || 0) % 60)}m`;
      const sleep = (d.sleep_sessions && d.sleep_sessions[0]) || null;
      if (sleep) {
        const total = Math.max(1, (sleep.awake_min || 0) + (sleep.light_min || 0) + (sleep.deep_min || 0) + (sleep.rem_min || 0));
        if (el("sleepTabBadge")) el("sleepTabBadge").textContent = sleep.is_preview ? "Preview Night" : (sleep.is_nap ? "Nap" : "Overnight");
        if (el("sleepTabValue")) el("sleepTabValue").textContent = `${Math.round(sleep.performance_pct || 0)}%`;
        setRing("ringSleepTab", (sleep.performance_pct || 0) / 100);
        if (el("sleepTabActual")) el("sleepTabActual").textContent = fmtHm(sleep.total_sleep_min);
        if (el("sleepTabDebt")) el("sleepTabDebt").textContent = fmtHm(sleep.debt_min);
        if (el("sleepTabEff")) el("sleepTabEff").textContent = `${(sleep.efficiency_pct || 0).toFixed(1)}%`;
        if (el("sleepTabRestorative")) el("sleepTabRestorative").textContent = `${(sleep.restorative_pct || 0).toFixed(1)}%`;
        if (el("sleepTabTib")) el("sleepTabTib").textContent = fmtHm(sleep.time_in_bed_min);
        if (el("sleepTabWakeLat")) el("sleepTabWakeLat").textContent = `${sleep.wake_events ?? 0} wakes / ${sleep.latency_min ?? 0}m`;
        if (el("stAwakeMin")) el("stAwakeMin").textContent = `${fmtHm(sleep.awake_min)} (${Math.round(((sleep.awake_min || 0) / total) * 100)}%)`;
        if (el("stLightMin")) el("stLightMin").textContent = `${fmtHm(sleep.light_min)} (${Math.round(((sleep.light_min || 0) / total) * 100)}%)`;
        if (el("stDeepMin")) el("stDeepMin").textContent = `${fmtHm(sleep.deep_min)} (${Math.round(((sleep.deep_min || 0) / total) * 100)}%)`;
        if (el("stRemMin")) el("stRemMin").textContent = `${fmtHm(sleep.rem_min)} (${Math.round(((sleep.rem_min || 0) / total) * 100)}%)`;
        if (el("sleepStageBar")) {
          el("sleepStageBar").innerHTML = [
            ["#f97316", sleep.awake_min || 0],
            ["#38bdf8", sleep.light_min || 0],
            ["#2563eb", sleep.deep_min || 0],
            ["#a78bfa", sleep.rem_min || 0],
          ].map(([c, m]) => `<div class="zone-seg" style="width:${(m / total) * 100}%;background:${c}"></div>`).join("");
        }
        if (el("sleepEmptyReason")) {
          const prefix = sleep.is_preview ? "PREVIEW DATA · " : "";
          el("sleepEmptyReason").textContent = `${prefix}Lowest HR: ${sleep.lowest_hr || "--"} bpm · Avg HRV: ${sleep.avg_hrv_ms || "--"} ms · Resp: ${sleep.resp_rate_brpm || "--"} br/min`;
        }
      }
      if (state.activeView === "sleep") {
        drawHypnogram(el("sleepHypnogramChart"), el("sleepHypnogramEmpty"), d.latest_sleep_epochs || []);
        drawSleepOverlay(el("sleepHrHrvChart"), el("sleepHrHrvEmpty"), d.latest_sleep_epochs || []);
      }

      // Highlight today's quick habit chips
      const todayIso = new Date().toISOString().slice(0, 10);
      const todayEntry = (d.journal_entries || []).find((j) => j.entry_date === todayIso);
      const activeSet = new Set(todayEntry ? JSON.parse(todayEntry.habits_json || "[]") : []);
      document.querySelectorAll("#quickHabitChips .filter-chip").forEach((btn) => {
        btn.classList.toggle("active", activeSet.has(btn.dataset.habit));
      });
    } catch (_) {}
  }

  function wire() {
    const qp = new URLSearchParams(window.location.search);
    let savedTheme = qp.get("theme") || "dark";
    if (!qp.get("theme")) {
      try { savedTheme = localStorage.getItem("rawbeat-theme") || "dark"; } catch (_) {}
    }
    applyTheme(savedTheme);
    if (qp.get("preview_sleep") === "1" && el("previewSleepToggle")) {
      el("previewSleepToggle").checked = true;
    }
    if (qp.get("view")) {
      setTimeout(() => switchView(qp.get("view")), 50);
    }
    if (el("themeToggleBtn")) {
      el("themeToggleBtn").addEventListener("click", () => {
        const cur = document.documentElement.getAttribute("data-theme") || "dark";
        applyTheme(cur === "dark" ? "light" : "dark");
        if (state.activeView === "sleep") refreshV12();
      });
    }
    if (el("wakeChimeBtn")) {
      el("wakeChimeBtn").addEventListener("click", playWakeChime);
    }
    if (el("previewSleepToggle")) {
      el("previewSleepToggle").addEventListener("change", () => refreshV12());
    }
    document.querySelectorAll("#quickHabitChips .filter-chip").forEach((btn) => {
      btn.addEventListener("click", async () => {
        btn.classList.toggle("active");
        const tags = Array.from(document.querySelectorAll("#quickHabitChips .filter-chip.active")).map((b) => b.dataset.habit);
        const todayIso = new Date().toISOString().slice(0, 10);
        const r = await fetch("/api/v12/journal", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ date: todayIso, tags, note: "" }),
        });
        if (r.ok && el("quickJournalFeedback")) {
          el("quickJournalFeedback").textContent = "Saved!";
          setTimeout(() => { el("quickJournalFeedback").textContent = ""; }, 1800);
        }
      });
    });
    if (el("importSqliteBtn")) {
      el("importSqliteBtn").addEventListener("click", async () => {
        const file = el("androidSqliteInput")?.files?.[0];
        if (!file) { if (el("sqliteImportFeedback")) el("sqliteImportFeedback").textContent = "Choose a .sqlite file first."; return; }
        const buf = await file.arrayBuffer();
        const r = await fetch("/api/v12/import-android-sqlite", {
          method: "POST",
          headers: { "Content-Type": "application/x-sqlite3" },
          body: buf,
        });
        const d = await r.json().catch(() => ({}));
        if (el("sqliteImportFeedback")) {
          el("sqliteImportFeedback").textContent = r.ok
            ? `Merged: ${d.imported?.historical_samples || 0} samples, ${d.imported?.sleep_sessions || 0} sleeps, ${d.imported?.journal_entries || 0} journal.`
            : (d.error || "Import failed");
        }
        if (r.ok) { refreshV12(); poll(); }
      });
    }
    document.querySelectorAll(".nav-item").forEach((b) => b.addEventListener("click", () => switchView(b.dataset.view)));
    document.querySelectorAll(".info-btn").forEach((b) => b.addEventListener("click", () => {
      const f = FORMULAS[b.dataset.formula]; if (!f) return;
      el("fpTitle").textContent = f[0]; el("fpBody").textContent = f[1]; el("formulaPopover").hidden = false;
    }));
    el("fpClose").addEventListener("click", () => { el("formulaPopover").hidden = true; });
    el("drawerCloseBtn").addEventListener("click", () => { el("sessionDrawerBackdrop").hidden = true; });
    el("sessionDrawerBackdrop").addEventListener("click", (e) => { if (e.target === el("sessionDrawerBackdrop")) el("sessionDrawerBackdrop").hidden = true; });
    el("breatheStartBtn").addEventListener("click", startBreathe);
    el("breatheStopBtn").addEventListener("click", () => stopBreathe());
    el("trendRangeSwitch").querySelectorAll(".seg-btn").forEach((b) => b.addEventListener("click", () => {
      state.trendDays = Number(b.dataset.days);
      el("trendRangeSwitch").querySelectorAll(".seg-btn").forEach((x) => x.classList.toggle("active", x === b));
      refreshTrends();
    }));
    el("trendMetricTabs").querySelectorAll(".subtab").forEach((b) => b.addEventListener("click", () => {
      state.trendMetric = b.dataset.metric;
      el("trendMetricTabs").querySelectorAll(".subtab").forEach((x) => x.classList.toggle("active", x === b));
      refreshTrends();
    }));
    el("rawTypeFilters").querySelectorAll(".filter-chip").forEach((b) => b.addEventListener("click", () => {
      state.rawTypeFilter = b.dataset.type;
      el("rawTypeFilters").querySelectorAll(".filter-chip").forEach((x) => x.classList.toggle("active", x === b));
      refreshRaw();
    }));
    el("journalDate").addEventListener("change", (e) => refreshJournal(e.target.value));
    el("saveJournalBtn").addEventListener("click", async () => {
      const r = await fetch("/api/journal", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ date: el("journalDate").value, tags: Array.from(state.journalTags), note: el("journalNote").value }) });
      if (r.ok) { el("journalFeedback").textContent = "Saved!"; setTimeout(() => { el("journalFeedback").textContent = ""; }, 2500); refreshJournal(el("journalDate").value); }
    });
    el("profileForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const r = await fetch("/api/profile", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ display_name: el("profName").value, age: Number(el("profAge").value), max_hr: Number(el("profMaxHr").value), rhr_target: Number(el("profRhrTarget").value), sleep_need_hours: Number(el("profSleepNeed").value), weekly_z45_goal_min: Number(el("profZ45").value) }) });
      if (r.ok) { el("profileFeedback").textContent = "Profile updated!"; setTimeout(() => { el("profileFeedback").textContent = ""; }, 2500); poll(); }
    });
    el("importCsvBtn").addEventListener("click", async () => {
      const file = el("csvFileInput").files?.[0];
      if (!file) { el("importFeedback").textContent = "Choose a CSV file first."; return; }
      const text = await file.text();
      const r = await fetch("/api/import/csv", { method: "POST", headers: { "Content-Type": "text/csv" }, body: text });
      const d = await r.json();
      el("importFeedback").textContent = r.ok ? `Imported ${d.imported} row(s), skipped ${d.skipped}.` : (d.error || "Import failed");
      if (r.ok) poll();
    });

    // Cursor-tracking optical specular glow + damped 3D tilt (capped at +-4 deg)
    const prefersReduced = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    document.querySelectorAll(".card").forEach((card) => {
      const allowTilt = !prefersReduced && (card.classList.contains("ring-card") || card.classList.contains("monitor-strip-wrap"));
      card.addEventListener("pointermove", (e) => {
        const rect = card.getBoundingClientRect();
        const x = e.clientX - rect.left;
        const y = e.clientY - rect.top;
        card.style.setProperty("--mx", `${x}px`);
        card.style.setProperty("--my", `${y}px`);
        if (allowTilt) {
          const rx = -((y / rect.height) - 0.5) * 8;
          const ry = ((x / rect.width) - 0.5) * 8;
          card.style.transform = `perspective(1000px) rotateX(${rx.toFixed(2)}deg) rotateY(${ry.toFixed(2)}deg)`;
        }
      }, { passive: true });
      card.addEventListener("pointerleave", () => {
        if (allowTilt) {
          card.style.transform = "perspective(1000px) rotateX(0deg) rotateY(0deg)";
        }
      }, { passive: true });
    });
  }

  async function poll() {
    try {
      const res = await fetch("/api/today", { cache: "no-store" });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      renderToday(await res.json());
      await refreshLive();
      await refreshV12();
    } catch (err) {
      console.error("Poll error:", err);
    }
  }

  wire();
  refreshProfile();
  poll();
  setInterval(poll, 2000);
})();
