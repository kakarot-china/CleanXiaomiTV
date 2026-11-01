"use strict";
/* The phone side of the maintenance service: the same work TvInstaller does from the PC,
 * talking straight to the launcher over Wi-Fi. Token comes from the QR code's ?t= and stays
 * in localStorage; every /api call carries it in the X-Token header. */

const $ = id => document.getElementById(id);
const API = "";

let TOKEN = localStorage.getItem("maint_token") || "";
{
  const t = new URLSearchParams(location.search).get("t");
  if (t) {
    TOKEN = t;
    localStorage.setItem("maint_token", t);
    history.replaceState(null, "", location.pathname);   // keep it out of the address bar
  }
}
if (!TOKEN) TOKEN = prompt("输入电视上显示的配对码") || "";

let APPS = [];
let CFG = null;          // config.json as it stands on the TV
let DRAFT = null;        // the form's working copy

function toast(msg, ms = 2600) {
  const t = $("toast");
  t.textContent = msg;
  t.classList.remove("hidden");
  clearTimeout(t._h);
  t._h = setTimeout(() => t.classList.add("hidden"), ms);
}

async function api(path, opts = {}) {
  opts.headers = Object.assign({ "X-Token": TOKEN }, opts.headers || {});
  const r = await fetch(API + path, opts);
  if (r.status === 401 && !opts._retried) {
    // 电视重装过或配对码换了：弃掉旧码，让用户重输一次。
    localStorage.removeItem("maint_token");
    const t = prompt("配对码不匹配，请输入电视上显示的配对码");
    if (t) {
      TOKEN = t;
      localStorage.setItem("maint_token", t);
      return api(path, Object.assign({}, opts, { _retried: true }));
    }
  }
  const body = await r.json().catch(() => ({}));
  if (!r.ok || body.ok === false) throw new Error(body.error || "HTTP " + r.status);
  return body;
}

// ---------- tabs ----------

const TABS = ["apps", "install", "config"];
for (const t of TABS) {
  $("tab-" + t).onclick = () => {
    for (const x of TABS) {
      $("tab-" + x).classList.toggle("on", x === t);
      $("sec-" + x).classList.toggle("hidden", x !== t);
    }
  };
}

// ---------- status ----------

async function refreshStatus() {
  try {
    const s = await api("/api/status");
    $("tvinfo").textContent = `${s.model} · Android ${s.android} · ${s.ip}:${s.port}`;
    const warns = [];
    if (!s.can_install) warns.push("电视上尚未允许本桌面「安装未知来源应用」（设置 → 账号与安全），装 APK 前请先打开");
    $("warn").textContent = warns.join("；");
    $("warn").classList.toggle("hidden", warns.length === 0);
    return s;
  } catch (e) {
    $("tvinfo").textContent = "连接失败：" + e.message;
    return null;
  }
}

// ---------- 应用列表 ----------

function badge(text, cls) { return `<span class="badge ${cls || ""}">${text}</span>`; }

function appRow(a) {
  const tags =
    (a.system ? badge("系统", "sys") : "") +
    (a.disabled ? badge("已禁用", "dis") : "") +
    (a.protected ? badge("受保护") : "");
  const btns = [];
  if (a.launchable) btns.push(`<button data-act="open">打开</button>`);
  if (!a.protected) btns.push(`<button data-act="un" class="un">卸载</button>`);
  return `<div class="row" data-pkg="${a.package}">
    <img class="ic" loading="lazy" src="/api/icon/${a.package}?t=${TOKEN}" onerror="this.remove()">
    <div class="info"><div class="name">${esc(a.label || a.package)}${tags}</div>
      <div class="sub">${esc(a.package)}${a.version ? " · " + esc(a.version) : ""}</div></div>
    ${btns.join("")}</div>`;
}

function esc(s) { return String(s).replace(/[&<>"]/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c])); }

async function loadApps() {
  try {
    const b = await api("/api/apps");
    APPS = b.apps;
    renderApps();
  } catch (e) { $("applist").innerHTML = `<div class="empty">读取失败：${esc(e.message)}</div>`; }
}

function renderApps() {
  const q = $("search").value.trim().toLowerCase();
  const list = APPS.filter(a => !q || a.label.toLowerCase().includes(q) || a.package.toLowerCase().includes(q));
  $("applist").innerHTML = list.length ? list.map(appRow).join("") : `<div class="empty">没有匹配的应用</div>`;
}

$("search").oninput = renderApps;

$("applist").onclick = async e => {
  const btn = e.target.closest("button");
  if (!btn) return;
  const pkg = btn.closest(".row").dataset.pkg;
  try {
    if (btn.dataset.act === "open") {
      await api("/api/apps/launch", { method: "POST", body: JSON.stringify({ package: pkg }) });
      toast("已在电视上打开");
    } else {
      const a = APPS.find(x => x.package === pkg);
      if (!confirm(`卸载「${a.label || pkg}」？\n卸载时请在电视上用遥控器确认。`)) return;
      const baseline = await resultBaseline();
      await api("/api/apps/uninstall", { method: "POST", body: JSON.stringify({ package: pkg }) });
      toast("请在电视上确认卸载…");
      const r = await waitResult("uninstall", baseline);
      toast(r.state === "success" ? "已卸载" : "失败：" + (r.message || "在电视上取消了？"));
      loadApps();
    }
  } catch (err) { toast("失败：" + err.message); }
};


/* 历史明细的人话版：键名翻译、布尔译成开/关；天气的三个键合并成一行「天气城市」。 */
const KEY_LABEL = { home_photo: "背景每日图", background_color: "背景色", icon_tile_banners: "图标合成横幅",
  icon_tile_fill: "图标占瓦片高度", module_cards: "模块卡片", now_playing: "正在播放胶囊",
  include_phone_apps: "显示手机版应用", show_home_settings_shortcut: "默认桌面入口",
  live_tv_package: "直播电视应用", hidden_apps: "隐藏的应用", dock_apps: "Dock 常驻应用",
  columns: "Dock 槽位数量", grid_columns: "网格每行列数", rows_below_dock: "Dock 下方保留行数",
  dream_photos: "屏保每日照片", dream_analog: "屏保模拟时钟", shamsi_date: "波斯历日期",
  home_prayer: "桌面礼拜时间", dream_prayer: "屏保礼拜时间", dream_athkar: "屏保赞词",
  prayer_method: "礼拜计算方法", wallpaper: "自定义壁纸",
  weather_latitude: "天气纬度", weather_longitude: "天气经度", weather_place: "天气城市", vpn_app: "VPN 应用" };

function fmtVal(v) {
  if (v === "true") return "开";
  if (v === "false") return "关";
  return v || "（未设置）";
}

function describeChanges(changes) {
  const keys = changes.map(c => c.key);
  const wIdx = k => keys.indexOf("weather_" + k);
  let rows = [];
  if (wIdx("latitude") >= 0 && wIdx("longitude") >= 0 && wIdx("place") >= 0) {
    const place = changes[wIdx("place")];
    rows.push(`<div>· 天气城市：${esc(fmtVal(place.from))} → ${esc(fmtVal(place.to))}</div>`);
  } else {
    for (const c of changes)
      rows.push(`<div>· ${esc(KEY_LABEL[c.key] || c.key)}：${esc(fmtVal(c.from))} → ${esc(fmtVal(c.to))}</div>`);
  }
  return rows.join("");
}

// ---------- 安装 ----------

async function uploadApk(file) {
  const box = document.createElement("div");
  box.className = "up";
  box.innerHTML = `<div class="t"><span>${esc(file.name)}</span><span class="pc">0%</span></div>
    <div class="bar"><i></i></div><div class="msg">上传中…</div>`;
  $("uploads").prepend(box);
  const bar = box.querySelector(".bar i"), pc = box.querySelector(".pc"), msg = box.querySelector(".msg");
  const baseline = await resultBaseline();
  await new Promise((res, rej) => {
    const xhr = new XMLHttpRequest();
    xhr.open("PUT", API + "/install?name=" + encodeURIComponent(file.name));
    xhr.setRequestHeader("X-Token", TOKEN);
    xhr.upload.onprogress = e => {
      const p = e.lengthComputable ? Math.round(e.loaded / e.total * 100) : 0;
      bar.style.width = p + "%"; pc.textContent = p + "%";
    };
    xhr.onload = () => xhr.status === 200 ? res() : rej(Error(explain(xhr)));
    xhr.onerror = () => rej(Error("网络错误"));
    xhr.send(file);
  });
  msg.textContent = "电视上弹出安装确认后，用遥控器选「安装」…";
  const r = await waitResult("install", baseline);
  box.classList.add(r.state === "success" ? "ok" : "bad");
  bar.style.width = "100%";
  msg.textContent = r.state === "success" ? "安装成功" : "失败：" + hintInstall(r.message);
  loadApps();
}

/* pm install 的常见失败码 → 中文（与 TvInstaller 同一份对照）。 */
const INSTALL_HINTS = {
  INSTALL_FAILED_UPDATE_INCOMPATIBLE: "签名与电视上已装版本不一致，请先卸载旧版",
  INSTALL_FAILED_VERSION_DOWNGRADE: "要装的版本比电视上的旧",
  INSTALL_FAILED_INSUFFICIENT_STORAGE: "电视存储空间不足",
  INSTALL_FAILED_NO_MATCHING_ABIS: "APK 与电视 CPU 架构不兼容",
  INSTALL_FAILED_OLDER_SDK: "电视系统版本过低，不支持该 APK",
  INSTALL_PARSE_FAILED_NOT_APK: "文件不是有效的 APK",
  INSTALL_FAILED_CANCELLED_BY_USER: "在电视上取消了安装",
  INCOMPATIBLE: "签名与电视上已装版本不一致，请先卸载旧版",
  CANCELLED: "在电视上取消了安装",
};
function hintInstall(msg) {
  msg = msg || "";
  for (const k of Object.keys(INSTALL_HINTS))
    if (msg.toUpperCase().includes(k)) return INSTALL_HINTS[k] + "（" + k + "）";
  return msg || "在电视上取消了？";
}

function explain(xhr) {
  try { return JSON.parse(xhr.responseText).error || "HTTP " + xhr.status; }
  catch (_) { return "HTTP " + xhr.status; }
}

/* 电视自己的 last_result 时间戳作基线：手机与电视的时钟可能有偏差，不能拿手机时钟比。 */
async function resultBaseline() {
  try {
    const b = await api("/api/install/last");
    return b.result ? b.result.at : 0;
  } catch (_) { return 0; }
}

function waitResult(kind, baseline, timeoutMs = 10 * 60 * 1000) {
  const since = Date.now();   // only for the timeout, on the phone's own clock
  return new Promise((res, rej) => {
    const tick = async () => {
      try {
        const b = await api("/api/install/last");
        const r = b.result;
        if (r && r.kind === kind && r.at > baseline && r.state !== "waiting")
          return res(r);
      } catch (_) { /* the TV restarts its home screen sometimes; keep polling */ }
      if (Date.now() - since > timeoutMs) return rej(Error("等待超时"));
      setTimeout(tick, 1500);
    };
    setTimeout(tick, 1200);
  });
}

$("apkfile").onchange = e => runUploads([...e.target.files]);
const drop = $("drop");
drop.ondragover = e => { e.preventDefault(); drop.classList.add("hot"); };
drop.ondragleave = () => drop.classList.remove("hot");
drop.ondrop = e => { e.preventDefault(); drop.classList.remove("hot"); runUploads([...e.dataTransfer.files].filter(f => /\.apk$/i.test(f.name))); };

async function runUploads(files) {
  if (!files.length) return;
  for (const f of files) {
    try { await uploadApk(f); }
    catch (e) { toast(f.name + "：" + e.message, 4000); }
  }
  $("apkfile").value = "";
}

// ---------- 桌面设置 ----------

/* 与 TvInstaller 同一份 schema：写的就是桌面 config.json（见 Config.java / SettingsOverlay.java），
 * 每一项未设置时用桌面内置默认值，保存后要重启桌面生效。 */
const WEATHER_PLACES = [
  ["关闭（不显示天气）", "", ""],
  ["西安", "34.3416", "108.9398"], ["北京", "39.9042", "116.4074"], ["上海", "31.2304", "121.4737"],
  ["广州", "23.1291", "113.2644"], ["深圳", "22.5431", "114.0579"], ["成都", "30.5728", "104.0668"],
  ["杭州", "30.2741", "120.1551"], ["武汉", "30.5928", "114.3055"], ["南京", "32.0603", "118.7963"],
  ["重庆", "29.5630", "106.5516"], ["天津", "39.3434", "117.2272"], ["苏州", "31.2989", "120.5853"],
  ["郑州", "34.7466", "113.7466"], ["长沙", "28.2282", "112.9388"], ["合肥", "31.8206", "117.2272"],
  ["福州", "26.4747", "119.2801"], ["厦门", "24.4798", "118.0894"], ["济南", "36.6512", "117.1201"],
  ["青岛", "36.0671", "120.3826"], ["沈阳", "41.8057", "123.4315"], ["大连", "38.9140", "121.6147"],
  ["哈尔滨", "45.8038", "126.5349"], ["长春", "43.8171", "125.3235"], ["昆明", "24.8801", "102.8329"],
  ["贵阳", "26.6470", "106.6302"], ["南宁", "22.8171", "108.3665"], ["海口", "20.0442", "110.1999"],
  ["三亚", "18.2528", "109.5120"], ["兰州", "36.0611", "103.8343"], ["西宁", "36.6171", "101.7783"],
  ["银川", "38.4872", "106.2309"], ["乌鲁木齐", "43.8256", "87.6168"], ["拉萨", "29.6500", "91.1000"],
  ["呼和浩特", "40.8414", "111.7519"], ["太原", "37.8706", "112.5489"], ["石家庄", "38.0428", "114.5149"],
  ["南昌", "28.6820", "115.8579"],
];
const PRAYER_METHODS = [["21 · 摩洛哥", 21], ["3 · 世界伊斯兰联盟", 3], ["2 · 北美伊斯兰协会", 2],
  ["4 · 乌姆盖万", 4], ["5 · 埃及", 5], ["12 · 法国", 12], ["13 · 土耳其", 13]];
const BG_PRESETS = [["纯黑", "#000000"], ["石墨灰", "#52525B"], ["深蓝", "#1E40AF"],
  ["墨绿", "#166534"], ["酒红", "#9F1239"], ["深紫", "#6B21A8"]];

const SCHEMA = [
  ["外观", [
    { k: "home_photo", t: "bool", n: "背景每日图", hint: "桌面上铺 Bing 每日图片；关掉则只用背景色" },
    { k: "background_color", t: "color", n: "背景色", hint: "最底层的纯色兜底", presets: BG_PRESETS },
    { k: "icon_tile_banners", t: "bool", n: "图标合成横幅", hint: "没有横幅图的应用用图标合成 16:9 瓦片" },
    { k: "icon_tile_fill", t: "choice", n: "图标占瓦片高度", choices: [40, 50, 62, 70, 80], suffix: "%" },
    { k: "module_cards", t: "bool", n: "模块卡片", hint: "允许应用自带卡片替代普通瓦片" },
    { k: "now_playing", t: "bool", n: "正在播放胶囊", hint: "桌面左侧显示正在播放（需通知使用权）" },
    { k: "wallpaper", t: "wallpaper", n: "自定义壁纸", hint: "上传一张图片作为全屏壁纸，优先级高于背景每日图" },
  ]],
  ["应用", [
    { k: "include_phone_apps", t: "bool", n: "显示手机版应用", hint: "只有普通 LAUNCHER 入口的应用也进网格" },
    { k: "show_home_settings_shortcut", t: "bool", n: "显示「默认桌面」入口" },
    { k: "live_tv_package", t: "app", n: "直播电视应用", hint: "「信号源」菜单末尾的入口；选「无」不显示" },
    { k: "hidden_apps", t: "multi", n: "隐藏的应用", hint: "勾选的应用不出现在桌面网格里" },
    { k: "dock_apps", t: "dock", n: "Dock 常驻应用", hint: "按顺序排列；点「+」添加、✕ 移除；在电视上改过 Dock 后这里保存即可夺回" },
  ]],
  ["布局", [
    { k: "columns", t: "choice", n: "Dock 槽位数量", choices: [3, 4, 5, 6] },
    { k: "grid_columns", t: "choice", n: "网格每行列数", choices: [4, 5, 6, 7, 8] },
    { k: "rows_below_dock", t: "choice", n: "Dock 下方保留行数", choices: [0, 1, 2, 3] },
  ]],
  ["屏保 / 时钟", [
    { k: "dream_photos", t: "bool", n: "屏保每日照片", hint: "每 3 分钟换一张 Bing 每日照片" },
    { k: "dream_analog", t: "bool", n: "屏保模拟时钟", hint: "关掉则显示数字时钟（电视端设置页也可改，后改的生效）" },
    { k: "shamsi_date", t: "bool", n: "波斯历日期" },
    { k: "home_prayer", t: "bool", n: "桌面显示礼拜时间", hint: "需要天气城市已设置；电视端也可改，后改的生效" },
    { k: "dream_prayer", t: "bool", n: "屏保显示礼拜时间", hint: "电视端也可改，后改的生效" },
    { k: "dream_athkar", t: "bool", n: "屏保显示赞词", hint: "电视端也可改，后改的生效" },
    { k: "prayer_method", t: "choice", n: "礼拜时间计算方法", choices: PRAYER_METHODS.map(x => x[1]), labels: PRAYER_METHODS.map(x => x[0]) },
  ]],
  ["地点与网络", [
    { k: "weather", t: "weather", n: "天气城市", hint: "桌面顶部天气与礼拜时间取自该城市（Open-Meteo）" },
    { k: "vpn_app", t: "app", n: "VPN 应用", hint: "网络胶囊点击时打开的应用；选「无」打开 Wi-Fi 设置" },
  ]],
];

/* 类型强转（与 TvInstaller / Config.java 一致）：类型不符的值桌面会忽略，所以这里写对类型很重要。 */
function coerce(key, v) {
  const t = { home_photo: "bool", background_color: "str", icon_tile_banners: "bool", icon_tile_fill: "int",
    module_cards: "bool", now_playing: "bool", wallpaper: "bool", include_phone_apps: "bool",
    show_home_settings_shortcut: "bool", live_tv_package: "str", hidden_apps: "list", dock_apps: "list",
    columns: "int", grid_columns: "int", rows_below_dock: "int", dream_photos: "bool", dream_analog: "bool",
    shamsi_date: "bool", home_prayer: "bool", dream_prayer: "bool", dream_athkar: "bool", prayer_method: "int",
    weather_latitude: "str", weather_longitude: "str", weather_place: "str", vpn_app: "str" }[key];
  if (t === "bool") return typeof v === "boolean" ? v : v === "true";
  if (t === "int") { const n = parseInt(v, 10); return isNaN(n) ? undefined : n; }
  if (t === "list") return (Array.isArray(v) ? v : []).map(x => String(x).trim()).filter(Boolean);
  if (t === "str") return key === "background_color" ? String(v || "").trim().toUpperCase() : String(v || "").trim();
  return v;
}

const DEF = { home_photo: true, background_color: "#000000", icon_tile_banners: true, icon_tile_fill: 62,
  module_cards: true, now_playing: true, include_phone_apps: true, show_home_settings_shortcut: false,
  live_tv_package: "com.xiaomi.mitv.tvplayer", hidden_apps: ["com.xiaomi.mitv.tvplayer"], dock_apps: [],
  columns: 4, grid_columns: 5, rows_below_dock: 0, dream_photos: true, dream_analog: true, shamsi_date: false,
  home_prayer: false, dream_prayer: false, dream_athkar: false, prayer_method: 21,
  weather_latitude: "", weather_longitude: "", weather_place: "", vpn_app: "", wallpaper: true };

async function loadConfig() {
  try {
    const b = await api("/api/config");
    CFG = b.config || {};
    DRAFT = JSON.parse(JSON.stringify(CFG));
    renderConfig({ wallpaper: b.wallpaper, path: b.path });
  } catch (e) { $("cfgform").innerHTML = `<div class="empty">读取失败：${esc(e.message)}</div>`; }
}

function renderConfig(state = {}) {
  if (!APPS.length) { loadApps().then(() => APPS.length && renderConfig(state)); }
  let html = `<div class="hint" style="color:var(--dim);font-size:12px">配置文件：${esc(state.path || "（不可用）")}${state.wallpaper ? " · 已有壁纸" : ""}</div>`;
  for (const [cat, items] of SCHEMA) {
    html += `<div class="cat">${cat}</div>`;
    for (const it of items) html += renderItem(it);
  }
  $("cfgform").innerHTML = html;
  bindConfig();
}

function renderItem(it) {
  const v = DRAFT[it.k];
  let body = "";
  if (it.t === "bool") body = `<div class="switch ${v === undefined ? DEF[it.k] : v ? "on" : ""}" data-k="${it.k}"><i></i></div>`;
  else if (it.t === "choice") {
    const opts = it.choices.map((c, i) => `<option value="${c}">${(it.labels ? it.labels[i] : c) + (it.suffix || "")}</option>`).join("");
    body = `<select data-k="${it.k}">${opts}</select>`;
  } else if (it.t === "color") body = `<input type="color" data-k="${it.k}" value="${normColor(v)}">`;
  else if (it.t === "app") body = `<select data-k="${it.k}"></select>`;
  else if (it.t === "multi") body = `<div class="chips" data-k="${it.k}"></div>`;
  else if (it.t === "dock") body = `<div class="docklist" data-k="${it.k}"></div><div class="chips"><span class="chip" data-add="${it.k}">＋ 添加应用</span></div>`;
  else if (it.t === "weather") body = `<select data-k="weather"></select>`;
  else if (it.t === "wallpaper") body = `<span class="chip" data-w="up">上传</span> <span class="chip" data-w="del">删除</span>`;
  return `<div class="item"><div class="t"><div><div class="name">${it.n}</div>
    ${it.hint ? `<div class="hint">${it.hint}</div>` : ""}</div>${body}</div></div>`;
}

function normColor(v) {
  const s = String(v || DEF.background_color);
  return /^#[0-9a-fA-F]{6}$/.test(s) ? s : "#000000";
}

function bindConfig() {
  // switches
  document.querySelectorAll(".switch[data-k]").forEach(sw => {
    sw.onclick = () => {
      const k = sw.dataset.k;
      DRAFT[k] = !(sw.classList.contains("on"));
      sw.classList.toggle("on", DRAFT[k]);
    };
  });
  // selects
  document.querySelectorAll("select[data-k]").forEach(sel => {
    const k = sel.dataset.k;
    if (k === "weather") {
      const cur = DRAFT.weather_latitude || "";
      sel.innerHTML = WEATHER_PLACES.map(([n, lat, lon]) =>
        `<option value="${lat}|${lon}|${n}" ${lat === cur ? "selected" : ""}>${n}</option>`).join("");
      sel.onchange = () => {
        const [lat, lon, name] = sel.value.split("|");
        DRAFT.weather_latitude = lat; DRAFT.weather_longitude = lon;
        DRAFT.weather_place = lat === "" ? "" : name;
      };
    } else if (k === "live_tv_package" || k === "vpn_app") {
      const none = `<option value="" ${!DRAFT[k] ? "selected" : ""}>无</option>`;
      sel.innerHTML = none + APPS.map(a => `<option value="${esc(a.package)}" ${a.package === DRAFT[k] ? "selected" : ""}>${esc(a.label || a.package)}</option>`).join("");
      sel.onchange = () => DRAFT[k] = sel.value;
    } else {
      const v = DRAFT[k] === undefined ? DEF[k] : DRAFT[k];
      sel.value = String(v);
      sel.onchange = () => DRAFT[k] = coerce(k, sel.value);
    }
  });
  // color
  document.querySelectorAll("input[type=color][data-k]").forEach(inp => {
    inp.onchange = () => DRAFT[inp.dataset.k] = inp.value.toUpperCase();
  });
  // multi + dock
  document.querySelectorAll(".chips[data-k]").forEach(box => {
    const k = box.dataset.k;
    const chosen = Array.isArray(DRAFT[k]) ? DRAFT[k].slice() : [];
    const draw = () => {
      box.innerHTML = APPS.map(a => `<span class="chip ${chosen.includes(a.package) ? "on" : ""}" data-p="${esc(a.package)}">${esc(a.label || a.package)}</span>`).join("");
      box.querySelectorAll(".chip").forEach(ch => ch.onclick = () => {
        const p = ch.dataset.p, i = chosen.indexOf(p);
        i < 0 ? chosen.push(p) : chosen.splice(i, 1);
        ch.classList.toggle("on");
      });
      DRAFT[k] = chosen.slice();
    };
    draw();
  });
  // Dock：有序列表，↑↓ 调序、✕ 移除、＋ 从应用列表添加
  document.querySelectorAll(".docklist[data-k]").forEach(box => {
    const k = box.dataset.k;
    const list = Array.isArray(DRAFT[k]) ? DRAFT[k].slice() : [];
    const draw = () => {
      box.innerHTML = list.map((p, i) => {
        const a = APPS.find(x => x.package === p);
        return `<div class="dockrow"><button class="mv" data-mv="${i}" data-d="-1" ${i === 0 ? "disabled" : ""}>↑</button>
          <span class="chip on">${i + 1}. ${esc(a ? a.label : p)}</span>
          <button class="mv" data-mv="${i}" data-d="1" ${i === list.length - 1 ? "disabled" : ""}>↓</button>
          <button class="mv" data-rm="${i}">✕</button></div>`;
      }).join("") || `<div class="hint" style="color:var(--dim);font-size:12px">空（桌面用内置 Dock）</div>`;
      DRAFT[k] = list.slice();
      box.querySelectorAll("[data-mv]").forEach(b => b.onclick = () => {
        const i = +b.dataset.mv, d = +b.dataset.d;
        [list[i], list[i + d]] = [list[i + d], list[i]];
        draw();
      });
      box.querySelectorAll("[data-rm]").forEach(b => b.onclick = () => {
        list.splice(+b.dataset.rm, 1);
        draw();
      });
    };
    draw();
  });
  document.querySelectorAll(".chip[data-add]").forEach(ch => ch.onclick = () => {
    const k = ch.dataset.add;
    const list = Array.isArray(DRAFT[k]) ? DRAFT[k] : [];
    pickApp("添加到 Dock", a => !list.includes(a.package), a => {
      DRAFT[k] = [...list, a.package];
      renderConfig();
    });
  });
  // wallpaper
  document.querySelectorAll(".chip[data-w]").forEach(ch => ch.onclick = () => {
    if (ch.dataset.w === "up") {
      const inp = document.createElement("input");
      inp.type = "file"; inp.accept = "image/*";
      inp.onchange = async () => {
        if (!inp.files.length) return;
        try {
          await api("/api/wallpaper", { method: "PUT", body: inp.files[0] });
          DRAFT.wallpaper = true;
          toast("壁纸已上传，重启桌面后生效");
        } catch (e) { toast("上传失败：" + e.message); }
      };
      inp.click();
    } else {
      api("/api/wallpaper", { method: "DELETE" }).then(() => toast("壁纸已删除")).catch(e => toast(e.message));
    }
  });
}

/* 从已装应用里挑一个（Dock 添加等）；`ok` 过滤，`onPick` 收到选中的应用。 */
function pickApp(title, ok, onPick) {
  $("mtitle").textContent = title;
  $("msearch").value = "";
  const draw = q => {
    const list = APPS.filter(a => ok(a) && (!q || a.label.toLowerCase().includes(q) || a.package.toLowerCase().includes(q)));
    $("mlist").innerHTML = list.map(a => appRow(a)).join("") || `<div class="empty">没有匹配的应用</div>`;
    $("mlist").querySelectorAll(".row").forEach(row => row.onclick = () => {
      const a = APPS.find(x => x.package === row.dataset.pkg);
      closeModal();
      if (a) onPick(a);
    });
    // 弹层里的行不该带「打开/卸载」按钮
    $("mlist").querySelectorAll("button").forEach(b => b.remove());
  };
  $("msearch").oninput = () => draw($("msearch").value.trim().toLowerCase());
  draw("");
  $("modal").classList.remove("hidden");
}
function closeModal() { $("modal").classList.add("hidden"); }
$("mclose").onclick = closeModal;
$("modal").onclick = e => { if (e.target === $("modal")) closeModal(); };

// ---------- 修改历史 ----------

const SOURCE_LABEL = { tv: "电视", phone: "手机", external: "电脑" };
const ACTION_LABEL = { write: "修改", clear: "恢复默认", restore: "恢复备份" };

async function loadHistory() {
  const box = $("cfghistory");
  try {
    const b = await api("/api/config/history");
    if (!b.items.length) { box.innerHTML = ""; return; }
    box.innerHTML = `<div class="cat">修改历史（改前自动备份 · 写入即生效）</div>` + b.items.slice(0, 30).map(it => {
      const when = new Date(it.at).toLocaleString("zh-CN", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit" });
      const chg = describeChanges(it.changes || []);
      return `<div class="hist"><div class="t">
        <span>${when} · ${SOURCE_LABEL[it.source] || it.source || "?"} · ${ACTION_LABEL[it.action] || it.action || "修改"}</span>
        ${it.backup ? `<button data-b="${esc(it.backup)}">恢复</button>` : ""}</div>
        ${chg ? `<details><summary>${chg.length ? it.changes.length : 0} 处修改</summary>${chg}</details>` : ""}</div>`;
    }).join("");
    box.querySelectorAll("button[data-b]").forEach(btn => btn.onclick = async () => {
      if (!confirm("恢复这份备份？当前设置会先自动备份，可再次恢复回来。")) return;
      try {
        await api("/api/config/restore", { method: "POST", body: JSON.stringify({ backup: btn.dataset.b }) });
        toast("已恢复，桌面重载中");
        loadConfig();
        loadHistory();
      } catch (e) { toast("恢复失败：" + e.message); }
    });
  } catch (_) { box.innerHTML = ""; }
}

$("cfgsave").onclick = async () => {
  try {
    // 从电视上的现值出发，只叠加表单里出现过的键 —— 其余内容原样保留。
    const out = JSON.parse(JSON.stringify(CFG));
    for (const [, items] of SCHEMA) for (const it of items) {
      if (it.t === "weather") {
        for (const k of ["weather_latitude", "weather_longitude", "weather_place"]) out[k] = coerce(k, DRAFT[k]);
      } else if (it.t === "wallpaper") {
        // 壁纸文件单独上传；这里的开关只控制显示与否
      } else if (DRAFT[it.k] !== undefined) {
        const v = coerce(it.k, DRAFT[it.k]);
        if (v !== undefined) out[it.k] = v;
      }
    }
    await api("/api/config", { method: "PUT", body: JSON.stringify(out) });
    CFG = out;
    toast("已保存，桌面已自动应用");
    loadHistory();
  } catch (e) { toast("保存失败：" + e.message); }
};

$("cfgreset").onclick = async () => {
  if (!confirm("删除电视上的配置文件，全部回到桌面内置默认值？")) return;
  try {
    await api("/api/config", { method: "DELETE" });
    toast("已恢复默认，桌面已自动应用");
    loadConfig();
    loadHistory();
  } catch (e) { toast(e.message); }
};

$("cfgrestart").onclick = async () => {
  if (!confirm("重启电视桌面（约 1~2 秒黑屏）？")) return;
  restartHome();
};

async function restartHome() {
  try { await api("/api/home/restart", { method: "POST" }); } catch (_) { /* 进程正退出 */ }
  const since = Date.now();
  const tick = async () => {
    const s = await refreshStatus();
    if (s) { toast("桌面已重启"); loadApps(); if (DRAFT) loadConfig(); return; }
    if (Date.now() - since < 30000) setTimeout(tick, 1200);
  };
  setTimeout(tick, 2500);
}

// ---------- boot ----------

(async () => {
  await refreshStatus();
  loadApps();
  loadConfig();
  loadHistory();
})();
