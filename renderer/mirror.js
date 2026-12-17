const api = window.mirrorApi;

const el = {
  body: document.body,
  shellSelect: document.getElementById('shellSelect'),
  screenStream: document.getElementById('screenStream'),
  placeholder: document.getElementById('placeholder'),
  deviceName: document.getElementById('deviceName'),
  resolution: document.getElementById('resolution'),
  fpsText: document.getElementById('fpsText'),
  topBtn: document.getElementById('topBtn'),
  minBtn: document.getElementById('minBtn'),
  closeBtn: document.getElementById('closeBtn'),
  toast: document.getElementById('toast')
};

let streamUrl = '';
let toastTimer = null;

function showToast(msg) {
  el.toast.textContent = msg;
  el.toast.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.toast.classList.add('hidden'), 2200);
}

async function init() {
  try {
    const info = await api.getInfo();
    streamUrl = info.streamUrl;
    // 收到真实帧后隐藏占位文字
    el.screenStream.addEventListener('load', () => {
      el.placeholder.style.display = 'none';
    });
    el.screenStream.src = streamUrl + '&t=' + Date.now();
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
      el.deviceName.textContent = current.device.device || '--';
      const w = Number(current.device.width) || 0;
      const h = Number(current.device.height) || 0;
      el.resolution.textContent = w && h ? `${w} × ${h}` : '--';
    }
  } catch (_) {}
}

el.shellSelect.addEventListener('change', async () => {
  const style = el.shellSelect.value;
  el.body.dataset.shell = style;
  await api.setShellStyle(style);
  showToast('外形已切换');
});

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
    el.deviceName.textContent = '未连接';
    el.fpsText.textContent = '-- FPS';
  } else {
    el.deviceName.textContent = payload.device || '--';
    const w = Number((payload.device && payload.device.width)) || 0;
    const h = Number((payload.device && payload.device.height)) || 0;
    el.resolution.textContent = w && h ? `${w} × ${h}` : '--';
  }
});
api.onStats((payload) => {
  el.fpsText.textContent = `${payload.fps} FPS`;
});
api.onTokenChange((payload) => {
  if (!payload || !payload.streamUrl) return;
  streamUrl = payload.streamUrl;
  el.placeholder.style.display = '';
  el.screenStream.src = streamUrl + '&t=' + Date.now();
});

init();
