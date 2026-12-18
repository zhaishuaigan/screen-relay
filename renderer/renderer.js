const api = window.mirrorApi;

const el = {
  waitingView: document.getElementById('waitingView'),
  connectedView: document.getElementById('connectedView'),
  statusPill: document.getElementById('statusPill'),
  statusText: document.getElementById('statusText'),
  qrImage: document.getElementById('qrImage'),
  pairCode: document.getElementById('pairCode'),
  refreshPairBtn: document.getElementById('refreshPairBtn'),
  addressSelect: document.getElementById('addressSelect'),
  addressHint: document.getElementById('addressHint'),
  portText: document.getElementById('portText'),
  openMirrorBtn: document.getElementById('openMirrorBtn'),
  shellSelect: document.getElementById('shellSelect'),
  deviceName: document.getElementById('deviceName'),
  resolution: document.getElementById('resolution'),
  fpsText: document.getElementById('fpsText'),
  disconnectBtn: document.getElementById('disconnectBtn'),
  helpBtn: document.getElementById('helpBtn'),
  minBtn: document.getElementById('minBtn'),
  maxBtn: document.getElementById('maxBtn'),
  closeBtn: document.getElementById('closeBtn'),
  tabApp: document.getElementById('tabApp'),
  tabSystem: document.getElementById('tabSystem'),
  appPanel: document.getElementById('appPanel'),
  systemPanel: document.getElementById('systemPanel'),
  openSettingsBtn: document.getElementById('openSettingsBtn'),
  openReceiverBtn: document.getElementById('openReceiverBtn'),
  toast: document.getElementById('toast')
};

let toastTimer = null;

function showToast(message) {
  el.toast.textContent = message;
  el.toast.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.toast.classList.add('hidden'), 2600);
}

function setView(state, payload = {}) {
  const connected = state === 'connected';
  el.waitingView.classList.toggle('hidden', connected);
  el.connectedView.classList.toggle('hidden', !connected);

  el.statusPill.classList.toggle('connected', connected);
  el.statusPill.classList.toggle('waiting', !connected);
  el.statusText.textContent = connected ? '已连接' : '等待连接';
  el.refreshPairBtn.disabled = connected;
  el.refreshPairBtn.title = connected ? '断开连接后可刷新配对码' : '手动刷新配对码';

  if (connected) {
    el.deviceName.textContent = (payload.device && payload.device.device) || payload.device || '手机设备';
    const w = Number(payload.width || (payload.device && payload.device.width)) || 0;
    const h = Number(payload.height || (payload.device && payload.device.height)) || 0;
    el.resolution.textContent = w && h ? `${w} × ${h}` : '--';
  } else {
    el.fpsText.textContent = '-- FPS';
  }
}

function renderAddresses(info) {
  const addresses = (info.addresses && info.addresses.length)
    ? info.addresses.map((a) => a.address)
    : [info.ip];
  el.addressSelect.innerHTML = '';
  for (const ip of addresses) {
    const option = document.createElement('option');
    option.value = ip;
    option.textContent = ip;
    el.addressSelect.appendChild(option);
  }
  if (addresses.indexOf(info.selectedIp || info.ip) >= 0) {
    el.addressSelect.value = info.selectedIp || info.ip;
  }
  el.addressHint.textContent = addresses.length > 1
    ? `检测到 ${addresses.length} 个地址，请选手机能访问的那个，二维码会同步更新`
    : '扫码后如连不上，请确认手机与电脑在同一 Wi-Fi';
}

function applyInfo(info) {
  el.qrImage.src = info.qr;
  el.pairCode.textContent = info.token;
  el.portText.textContent = String(info.port);
  renderAddresses(info);
}

async function init() {
  try {
    applyInfo(await api.getInfo());
  } catch (error) {
    showToast('读取服务信息失败：' + error.message);
  }

  try {
    const current = await api.getState();
    setView(current.state, current.device || {});
  } catch (_) {
    setView('waiting');
  }
}

el.addressSelect.addEventListener('change', async () => {
  const host = el.addressSelect.value;
  try {
    const info = await api.getQrForHost(host);
    applyInfo(info);
    showToast('二维码已切换到 ' + host);
  } catch (error) {
    showToast('切换地址失败：' + error.message);
  }
});

el.refreshPairBtn.addEventListener('click', async () => {
  try {
    applyInfo(await api.refreshPairCode(el.addressSelect.value));
    showToast('配对码已刷新，二维码已同步更新');
  } catch (error) {
    showToast('刷新配对码失败：' + error.message);
  }
});

api.onStateChange((payload) => setView(payload.state, payload));
api.onInfoChange((info) => {
  // 返回主窗口时刷新扫码信息，确保二维码/地址/端口与当前连接状态一致
  if (info) applyInfo(info);
});
api.onTokenChange((payload) => {
  if (payload && payload.token) el.pairCode.textContent = payload.token;
});
api.onStats((payload) => {
  if (!el.connectedView.classList.contains('hidden')) {
    el.fpsText.textContent = `${payload.fps} FPS`;
  }
});

el.disconnectBtn.addEventListener('click', async () => {
  await api.disconnect();
  showToast('已断开手机连接');
});

el.openMirrorBtn.addEventListener('click', async () => {
  await api.mirrorOpen();
  showToast('已打开投屏窗口');
});

el.shellSelect.addEventListener('change', async () => {
  await api.setShellStyle(el.shellSelect.value);
  showToast('外形已切换，投屏窗口同步更新');
});

// 初始化外壳选择（投屏窗口切换时双向同步）
(async () => {
  try {
    el.shellSelect.value = await api.getShellStyle();
  } catch (_) {}
})();
api.onShellStyleChange((style) => {
  if (style) el.shellSelect.value = style;
});

el.helpBtn.addEventListener('click', () => {
  api.openExternal('https://www.workbuddy.cn/docs/workbuddy/Overview');
});

el.minBtn.addEventListener('click', () => api.windowMinimize());
el.maxBtn.addEventListener('click', () => api.windowMaximize());
el.closeBtn.addEventListener('click', () => api.windowClose());

function switchMode(mode) {
  const system = mode === 'system';
  el.tabApp.classList.toggle('active', !system);
  el.tabSystem.classList.toggle('active', system);
  el.tabApp.setAttribute('aria-selected', String(!system));
  el.tabSystem.setAttribute('aria-selected', String(system));
  el.appPanel.classList.toggle('hidden', system);
  el.systemPanel.classList.toggle('hidden', !system);
}
el.tabApp.addEventListener('click', () => switchMode('app'));
el.tabSystem.addEventListener('click', () => switchMode('system'));

el.openSettingsBtn.addEventListener('click', async () => {
  await api.openProjectSettings();
  showToast('已打开投屏设置，请开启"投影到此电脑"');
});
el.openReceiverBtn.addEventListener('click', async () => {
  await api.openWirelessReceiver();
  showToast('已尝试唤起系统接收窗口，请在系统面板中确认');
});

init();
