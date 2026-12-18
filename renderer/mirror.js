const api = window.mirrorApi;

const el = {
  body: document.body,
  shellSelect: document.getElementById('shellSelect'),
  orientationBtn: document.getElementById('orientationBtn'),
  canvas: document.getElementById('screenStream'),
  placeholder: document.getElementById('placeholder'),
  streamFlag: document.getElementById('streamFlag'),
  deviceName: document.getElementById('deviceName'),
  resolution: document.getElementById('resolution'),
  fpsText: document.getElementById('fpsText'),
  controlBtn: document.getElementById('controlBtn'),
  topBtn: document.getElementById('topBtn'),
  minBtn: document.getElementById('minBtn'),
  closeBtn: document.getElementById('closeBtn'),
  navBar: document.getElementById('navBar'),
  toast: document.getElementById('toast')
};

const ctx = el.canvas.getContext('2d', { alpha: false });

let viewUrl = '';
let viewSocket = null;
let reconnectTimer = null;
let watchdogTimer = null;
let lastFrameAt = 0;
let decoding = false;
let latestFrame = null;
let canvasWidth = 0;
let canvasHeight = 0;
let toastTimer = null;

// ---- 横竖屏 ----
// auto：跟随画面帧比例；portrait/landscape：用户强制指定窗口方向
const ORIENTATION_MODES = ['auto', 'portrait', 'landscape'];
const ORIENTATION_LABELS = { auto: '自动', portrait: '竖屏', landscape: '横屏' };
let orientationMode = 'auto';
let currentOrientation = 'portrait';

// ---- 远程鼠标/键盘控制 ----
let controlEnabled = true;
let lastWheelAt = 0;
let dragState = null;

// 拖动滑动：按下记录起点，移动只记录终点，松手后一次发送完整滑动指令。
// 水平位移产生左右滑动，垂直位移产生上下滑动，方向由起点到终点自动决定。
const SWIPE_MIN_PX = 20; // 手机像素坐标下的最小滑动距离，小于它视为点击

const CONTROL_KEYS = new Set([
  'Backspace', 'Delete', 'Enter', 'Tab',
  'ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight',
  'Home', 'End', 'PageUp', 'PageDown'
]);

function showToast(msg) {
  el.toast.textContent = msg;
  el.toast.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.toast.classList.add('hidden'), 2200);
}

function setStreamFlag(show) {
  el.streamFlag.classList.toggle('show', !!show);
}

// 实际画面方向：自动模式跟随帧的宽高比，手动模式按用户选择
function effectiveOrientation() {
  if (orientationMode !== 'auto') return orientationMode;
  // 首帧未到时保持窗口现有方向，避免先误切成竖屏再切回来
  if (!canvasWidth || !canvasHeight) return currentOrientation;
  return canvasWidth > canvasHeight ? 'landscape' : 'portrait';
}

// 每次帧尺寸变化都会调用，但只有实际方向改变时才通知主进程调整窗口
function applyOrientation() {
  const next = effectiveOrientation();
  el.body.dataset.orientation = next;
  el.orientationBtn.textContent = ORIENTATION_LABELS[orientationMode];
  el.orientationBtn.title = `画面方向：${ORIENTATION_LABELS[orientationMode]}（点击切换）`;
  if (next === currentOrientation) return;
  currentOrientation = next;
  try { api.mirrorApplyOrientation(next); } catch (_) {}
}

function cycleOrientation() {
  const index = ORIENTATION_MODES.indexOf(orientationMode);
  orientationMode = ORIENTATION_MODES[(index + 1) % ORIENTATION_MODES.length];
  try { localStorage.setItem('phonescreen.orientation', orientationMode); } catch (_) {}
  try { api.setOrientationMode(orientationMode); } catch (_) {}
  applyOrientation();
  showToast(`画面方向：${ORIENTATION_LABELS[orientationMode]}`);
}

function sendInput(payload) {
  if (!controlEnabled) return false;
  if (!viewSocket || viewSocket.readyState !== WebSocket.OPEN) return false;
  try {
    viewSocket.send(JSON.stringify({ type: 'input', ...payload }));
    return true;
  } catch (_) {
    return false;
  }
}

// 画面按 object-fit: contain 居中显示，这里把窗口内的鼠标坐标换算成手机屏幕比例坐标。
function getNormalizedPoint(event) {
  const rect = el.canvas.getBoundingClientRect();
  const cw = canvasWidth || el.canvas.width || 1;
  const ch = canvasHeight || el.canvas.height || 1;
  const scale = Math.min(rect.width / cw, rect.height / ch);
  if (!Number.isFinite(scale) || scale <= 0) return { x: 0, y: 0 };
  const drawW = cw * scale;
  const drawH = ch * scale;
  const offsetX = (rect.width - drawW) / 2;
  const offsetY = (rect.height - drawH) / 2;
  const px = (event.clientX - rect.left - offsetX) / scale;
  const py = (event.clientY - rect.top - offsetY) / scale;
  const clamp = (v) => Math.min(1, Math.max(0, v));
  return { x: clamp(px / cw), y: clamp(py / ch) };
}

// 鼠标控制：左键短按 = 点击手机，按住拖动 = 松手后一次滑动，右键 = 返回。
function onPointerDown(event) {
  if (!controlEnabled) return;
  el.canvas.focus({ preventScroll: true });
  if (event.button === 2) {
    event.preventDefault();
    sendInput({ action: 'global', value: 'back' });
    return;
  }
  if (event.button !== 0) return;
  event.preventDefault();
  try { el.canvas.setPointerCapture(event.pointerId); } catch (_) {}
  const point = getNormalizedPoint(event);
  // 只记录起点，拖动过程不发任何消息，松手时一次性发送
  dragState = {
    id: event.pointerId,
    x: point.x, y: point.y
  };
}

function finishPointer(event, cancelled) {
  if (!dragState || event.pointerId !== dragState.id) return;
  const drag = dragState;
  dragState = null;
  try { el.canvas.releasePointerCapture(event.pointerId); } catch (_) {}
  if (!controlEnabled || cancelled) return;

  const point = getNormalizedPoint(event);
  const dx = (point.x - drag.x) * canvasWidth;
  const dy = (point.y - drag.y) * canvasHeight;
  const distance = Math.hypot(dx, dy);
  if (distance < SWIPE_MIN_PX) {
    // 全程几乎没移动，视为一次点击
    sendInput({ action: 'tap', x: point.x, y: point.y });
    return;
  }
  // 操作完成后一次发送完整滑动：方向由位移自动决定（左右/上下），
  // 时长随距离增长，让一次手势有自然的滚动惯性。
  const duration = Math.min(420, Math.max(160, Math.round(distance * 1.1)));
  sendInput({
    action: 'swipe',
    x: drag.x, y: drag.y,
    x2: point.x, y2: point.y,
    duration
  });
}

function onWheel(event) {
  if (!controlEnabled) return;
  event.preventDefault();
  const now = Date.now();
  if (now - lastWheelAt < 180) return;
  lastWheelAt = now;
  const point = getNormalizedPoint(event);
  const horizontal = Math.abs(event.deltaX) > Math.abs(event.deltaY) * 1.4;
  if (horizontal) {
    const left = event.deltaX < 0;
    sendInput({
      action: 'swipe',
      x: left ? 0.35 : 0.65, y: point.y,
      x2: left ? 0.65 : 0.35, y2: point.y,
      duration: 260
    });
  } else {
    const down = event.deltaY > 0;
    sendInput({
      action: 'swipe',
      x: point.x, y: down ? 0.65 : 0.35,
      x2: point.x, y2: down ? 0.35 : 0.65,
      duration: 260
    });
  }
}

function onKeyDown(event) {
  if (!controlEnabled) return;
  if (event.target && ['INPUT', 'TEXTAREA', 'SELECT', 'BUTTON'].includes(event.target.tagName)) return;
  if (event.isComposing) return;

  const key = event.key;
  let handled = true;
  if ((event.ctrlKey || event.metaKey) && !event.altKey) {
    const lower = String(key || '').toLowerCase();
    if (['a', 'c', 'v', 'x', 'z'].includes(lower)) {
      sendInput({ action: 'key', value: `Ctrl+${lower.toUpperCase()}` });
    } else if (key === 'Backspace') {
      sendInput({ action: 'key', value: 'Ctrl+Backspace' });
    } else {
      handled = false;
    }
  } else if (event.altKey || event.metaKey) {
    handled = false;
  } else if (key === 'Escape') {
    sendInput({ action: 'global', value: 'back' });
  } else if (key && key.length === 1) {
    sendInput({ action: 'text', value: key });
  } else if (CONTROL_KEYS.has(key)) {
    sendInput({ action: 'key', value: key });
  } else {
    handled = false;
  }
  if (handled) event.preventDefault();
}

function setControlEnabled(next, persist = true) {
  controlEnabled = !!next;
  el.body.dataset.control = controlEnabled ? 'on' : 'off';
  el.controlBtn.classList.toggle('on', controlEnabled);
  el.controlBtn.textContent = controlEnabled ? '控制已开' : '控制已关';
  if (persist) {
    try { localStorage.setItem('phonescreen.control', controlEnabled ? '1' : '0'); } catch (_) {}
  }
}

// 预热解码管线：首次 createImageBitmap 会初始化 Chromium 图像解码器并上传 GPU 纹理，
// 用一张极小的占位 JPEG 提前完成这一步，避免第一帧真实画面冷启动卡顿。
function warmupDecoder() {
  try {
    const b64 = '/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwcJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPDs0NDT/wAALCAABAAEBAREA/8QAFAABAQAAAAAAAAAAAAAAAAAAAAv/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFAEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AmAA//9k=';
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    createImageBitmap(new Blob([bytes], { type: 'image/jpeg' }))
      .then((bmp) => bmp.close()).catch(() => {});
  } catch (_) {}
}

function ensureCanvasSize(w, h) {
  if (canvasWidth !== w || canvasHeight !== h) {
    canvasWidth = w;
    canvasHeight = h;
    el.canvas.width = w;
    el.canvas.height = h;
    // 外壳比例实时跟随画面，横屏帧会被正确地显示为宽屏，避免上下大片黑边
    if (w > 0 && h > 0) {
      el.body.style.setProperty('--screen-ratio', `${w} / ${h}`);
      applyOrientation();
    }
  }
}

// 顺序、丢弃式渲染：只画最新帧，解码慢时自动丢中间帧，避免队列堆积造成延迟
function renderLoop() {
  if (!latestFrame) {
    decoding = false;
    return;
  }
  const data = latestFrame;
  latestFrame = null;
  decoding = true;
  const blob = new Blob([data], { type: 'image/jpeg' });
  createImageBitmap(blob).then((bitmap) => {
    ensureCanvasSize(bitmap.width, bitmap.height);
    ctx.drawImage(bitmap, 0, 0);
    bitmap.close();
    lastFrameAt = Date.now();
    el.placeholder.style.display = 'none';
    setStreamFlag(false);
  }).catch(() => {
    // 单帧损坏直接跳过，不影响后续帧
  }).finally(() => renderLoop());
}

function onFrame(data) {
  latestFrame = data;
  if (!decoding) renderLoop();
}

function connectView() {
  if (!viewUrl) return;
  clearTimeout(reconnectTimer);
  let ws;
  try {
    ws = new WebSocket(viewUrl);
  } catch (_) {
    // 构造失败属于真正的连接失败，显示提示后重连
    setStreamFlag(true);
    scheduleReconnect();
    return;
  }
  ws.binaryType = 'arraybuffer';
  viewSocket = ws;
  ws.onopen = () => {
    lastFrameAt = Date.now();
    setStreamFlag(false);
  };
  ws.onmessage = (event) => {
    if (event.data instanceof ArrayBuffer) {
      onFrame(event.data);
    } else if (typeof Blob !== 'undefined' && event.data instanceof Blob) {
      event.data.arrayBuffer().then(onFrame).catch(() => {});
    }
  };
  ws.onclose = () => {
    if (viewSocket === ws) viewSocket = null;
    // 断开属于正常重连，静默进行，不显示提示
    scheduleReconnect();
  };
  ws.onerror = () => {
    // 只有真正连接失败（连不上/被拒绝）才显示失败提示
    setStreamFlag(true);
    try { ws.close(); } catch (_) {}
  };
}

function scheduleReconnect() {
  clearTimeout(reconnectTimer);
  // 重连过程不显示提示；失败提示由 onerror 设置，并在连接成功后清除
  reconnectTimer = setTimeout(connectView, 700);
}

// 看门狗：连接正常但长时间没有画面（手机停止推流/网络冻结）时主动重连
function startWatchdog() {
  clearInterval(watchdogTimer);
  watchdogTimer = setInterval(() => {
    if (!viewUrl) return;
    if (Date.now() - lastFrameAt > 3000) {
      if (viewSocket && viewSocket.readyState === WebSocket.OPEN) {
        try { viewSocket.close(); } catch (_) {}
      } else if (!viewSocket) {
        connectView();
      }
    }
  }, 1000);
}

async function init() {
  // 页面一就绪就预热解码器，与 WebSocket 连接并行，首帧到来时管线已就绪
  warmupDecoder();
  let savedControl = '1';
  try { savedControl = localStorage.getItem('phonescreen.control') || '1'; } catch (_) {}
  setControlEnabled(savedControl !== '0', false);

  // 恢复画面方向偏好，并让窗口从实际方向起步（自动模式收到帧后再跟随画面切换）
  let savedOrientation = 'auto';
  try { savedOrientation = await api.getOrientationMode(); } catch (_) {}
  if (!ORIENTATION_MODES.includes(savedOrientation)) savedOrientation = 'auto';
  orientationMode = savedOrientation;
  // 以窗口实际方向为起点，避免自动模式下首帧前被误切
  try { currentOrientation = await api.getMirrorOrientation(); } catch (_) {}
  if (currentOrientation !== 'landscape') currentOrientation = 'portrait';
  applyOrientation();

  try {
    const info = await api.getInfo();
    viewUrl = info.viewUrl || (info.streamUrl
      ? info.streamUrl.replace(/^http/, 'ws').replace('/stream?', '/view?')
      : '');
    lastFrameAt = Date.now();
    connectView();
    startWatchdog();
  } catch (e) {
    showToast('获取画面流失败：' + e.message);
  }

  // 恢复外壳选择
  try {
    const style = await api.getShellStyle();
    if (style) {
      el.body.dataset.shell = style;
      el.shellSelect.value = style;
    }
  } catch (_) {}

  // 恢复置顶状态
  try {
    const on = await api.getAlwaysOnTop();
    el.topBtn.classList.toggle('on', !!on);
    el.topBtn.textContent = on ? '已置顶' : '置顶';
  } catch (_) {}

  try {
    const current = await api.getState();
    if (current.state === 'connected' && current.device) {
      applyDevice(current.device);
    }
  } catch (_) {}
}

function applyDevice(device) {
  if (!device) return;
  el.deviceName.textContent = device.device || '--';
  const w = Number(device.width) || 0;
  const h = Number(device.height) || 0;
  el.resolution.textContent = w && h ? `${w} × ${h}` : '--';
}

el.shellSelect.addEventListener('change', async () => {
  const style = el.shellSelect.value;
  el.body.dataset.shell = style;
  await api.setShellStyle(style);
  showToast('外形已切换');
});

el.orientationBtn.addEventListener('click', cycleOrientation);

el.controlBtn.addEventListener('click', () => setControlEnabled(!controlEnabled));
for (const button of el.navBar.querySelectorAll('[data-global]')) {
  button.addEventListener('click', (event) => {
    event.stopPropagation();
    sendInput({ action: 'global', value: button.dataset.global });
  });
}
el.canvas.addEventListener('pointerdown', onPointerDown);
el.canvas.addEventListener('pointerup', (event) => finishPointer(event, false));
el.canvas.addEventListener('pointercancel', (event) => finishPointer(event, true));
el.canvas.addEventListener('wheel', onWheel, { passive: false });
el.canvas.addEventListener('contextmenu', (event) => event.preventDefault());
window.addEventListener('keydown', onKeyDown);

el.topBtn.addEventListener('click', async () => {
  const on = await api.toggleAlwaysOnTop();
  el.topBtn.classList.toggle('on', on);
  el.topBtn.textContent = on ? '已置顶' : '置顶';
});
el.minBtn.addEventListener('click', () => api.mirrorMinimize());
el.closeBtn.addEventListener('click', () => api.mirrorClose());

// 主窗口切换外壳时同步
api.onShellStyleChange((style) => {
  if (!style) return;
  el.body.dataset.shell = style;
  el.shellSelect.value = style;
});

api.onStateChange((payload) => {
  if (payload.state !== 'connected') {
    dragState = null;
    el.deviceName.textContent = '未连接';
    el.fpsText.textContent = '-- FPS';
  } else {
    applyDevice(payload.device);
  }
});
api.onStats((payload) => {
  el.fpsText.textContent = `${payload.fps} FPS`;
});
api.onTokenChange((payload) => {
  if (!payload || !payload.viewUrl) return;
  viewUrl = payload.viewUrl;
  lastFrameAt = Date.now();
  if (viewSocket) {
    try { viewSocket.close(); } catch (_) {}
  } else {
    connectView();
  }
});

init();
