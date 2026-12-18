const { app, BrowserWindow, ipcMain, dialog, shell, screen } = require('electron');
const { exec } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const QRCode = require('qrcode');
const { MirrorServer } = require('./mirror-server');

let mainWindow = null;
let mirrorWindow = null;
let shellStyle = 'classic';
let tokenFilePath = null;
// 投屏窗口方向：窗口当前方向 + 用户偏好的方向模式（自动/竖屏/横屏）
let mirrorOrientation = 'portrait';
let orientationMode = 'auto';
const mirrorSizes = {
  portrait: [420, 780],
  landscape: [780, 470]
};
// 横竖屏切换窗口尺寸动画的状态
let orientationAnimTimer = null;
let orientationAnimating = false;

function getOrientationFilePath(name) {
  return path.join(app.getPath('userData'), name);
}

function loadSavedValue(name, allowed, fallback) {
  try {
    const saved = fs.readFileSync(getOrientationFilePath(name), 'utf8').trim();
    if (allowed.includes(saved)) return saved;
  } catch (_) {}
  return fallback;
}

function saveValue(name, value) {
  try {
    const filePath = getOrientationFilePath(name);
    fs.mkdirSync(path.dirname(filePath), { recursive: true });
    fs.writeFileSync(filePath, value, 'utf8');
  } catch (_) {}
}

function getTokenFilePath() {
  if (!tokenFilePath) {
    tokenFilePath = path.join(app.getPath('userData'), 'pair-code.txt');
  }
  return tokenFilePath;
}

function generatePairCode() {
  return String(crypto.randomInt(100000, 1000000));
}

function savePairCode(code) {
  const filePath = getTokenFilePath();
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  fs.writeFileSync(filePath, code, 'utf8');
}

function loadPairCode() {
  try {
    const saved = fs.readFileSync(getTokenFilePath(), 'utf8').trim();
    if (/^\d{6}$/.test(saved)) return saved;
  } catch (_) {}
  const code = generatePairCode();
  savePairCode(code);
  return code;
}

// 广播给所有窗口（主窗口 + 投屏窗口）
function broadcast(channel, payload) {
  for (const win of BrowserWindow.getAllWindows()) {
    if (!win.isDestroyed()) win.webContents.send(channel, payload);
  }
}

const server = new MirrorServer({
  onStateChange: (payload) => {
    broadcast('state-change', payload);
    // 手机连上时自动弹出投屏窗口，断开时关闭
    if (payload.state === 'connected') {
      createMirrorWindow();
    } else if (mirrorWindow && !mirrorWindow.isDestroyed()) {
      mirrorWindow.close();
    }
  },
  onStats: (payload) => broadcast('stats', payload),
  onError: (err) => {
    if (err.code === 'EADDRINUSE') {
      dialog.showErrorBox('端口被占用', `端口 ${server.port} 已被其他程序占用。\n可设置环境变量 PHONESCREEN_PORT 后重试。`);
    } else {
      dialog.showErrorBox('服务启动失败', err.message);
    }
  }
});

function send(channel, payload) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send(channel, payload);
  }
}

// 显示主界面（投屏窗口关闭后返回）
function showMainWindow() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  if (mainWindow.isMinimized()) mainWindow.restore();
  mainWindow.show();
  mainWindow.focus();
  // 窗口此前被隐藏，渲染进程可能漏掉断连时的广播；显示时主动补推一次
  // 当前状态与连接信息，确保主窗口一定回到扫码等待页且二维码有效。
  try {
    mainWindow.webContents.send('state-change', server.getState());
    buildQr().then((info) => {
      if (mainWindow && !mainWindow.isDestroyed()) {
        mainWindow.webContents.send('info-change', info);
      }
    }).catch(() => {});
  } catch (_) {}
}

// 隐藏主界面（开始投屏后只保留投屏窗口）
function hideMainWindow() {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  if (mainWindow.isVisible()) mainWindow.hide();
}

// 独立的投屏窗口：无边框、可拖动、可缩放
function createMirrorWindow() {
  if (mirrorWindow && !mirrorWindow.isDestroyed()) {
    mirrorWindow.focus();
    hideMainWindow();
    return;
  }
  // 按上次的方向创建窗口，避免横屏用户启动时先闪一下竖屏窗口
  mirrorOrientation = orientationMode === 'auto'
    ? loadSavedValue('mirror-orientation.txt', ['portrait', 'landscape'], 'portrait')
    : orientationMode;
  const [initialWidth, initialHeight] = mirrorSizes[mirrorOrientation];
  mirrorWindow = new BrowserWindow({
    width: initialWidth,
    height: initialHeight,
    minWidth: 260,
    minHeight: 300,
    title: '投屏窗口 - 手机同屏',
    frame: false,
    resizable: true,
    show: false,
    backgroundColor: '#dbe8fb',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false
    }
  });
  // 页面渲染完成后再显示，避免窗口先弹出一个未绘制的黑/白框
  mirrorWindow.once('ready-to-show', () => {
    if (mirrorWindow && !mirrorWindow.isDestroyed()) {
      // 沿用上次位置时可能已超出屏幕（换显示器/改分辨率），先拉回可见区再显示
      keepMirrorWindowOnScreen();
      mirrorWindow.show();
    }
  });
  mirrorWindow.loadFile(path.join(__dirname, 'renderer', 'mirror.html'));
  // 记住用户手动调整过的窗口尺寸，横竖屏来回切换时各自恢复；
  // 动画期间的尺寸是中间过渡态，不能覆盖用户保存的尺寸
  mirrorWindow.on('resize', () => {
    if (!mirrorWindow || mirrorWindow.isDestroyed() || mirrorWindow.isMaximized()) return;
    if (orientationAnimating) return;
    mirrorSizes[mirrorOrientation] = mirrorWindow.getSize();
  });
  mirrorWindow.on('closed', () => {
    stopSizeAnimation();
    mirrorWindow = null;
    // 关闭投屏窗口即结束投屏：直接断开手机连接，避免主界面空留却仍在推流
    if (server.getState().state === 'connected') server.disconnect();
    // 返回主界面
    showMainWindow();
  });
  // 开始投屏后隐藏主界面，只显示投屏窗口
  hideMainWindow();
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1180,
    height: 760,
    minWidth: 820,
    minHeight: 580,
    title: '手机同屏',
    frame: false,
    show: false,
    backgroundColor: '#eaf1fb',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false
    }
  });
  // 内容就绪后再显示，消除启动瞬间闪过的深色/空白窗口
  mainWindow.once('ready-to-show', () => {
    if (mainWindow && !mainWindow.isDestroyed()) mainWindow.show();
  });
  mainWindow.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  mainWindow.on('closed', () => { mainWindow = null; });
}

function buildQr(host) {
  const info = server.getInfo();
  const address = host && info.addresses.some((a) => a.address === host)
    ? host : info.ip;
  const pairUri = `phonescreen://connect?host=${address}&port=${info.port}&token=${info.token}`;
  return QRCode.toDataURL(pairUri, {
    width: 360,
    margin: 1,
    errorCorrectionLevel: 'M',
    color: { dark: '#1f2937', light: '#ffffff' }
  }).then((qr) => ({ ...info, selectedIp: address, pairUri, qr }));
}

ipcMain.handle('get-info', async () => buildQr());

ipcMain.handle('get-qr-for-host', async (_event, host) => buildQr(host));

// 手动刷新配对码：写入用户配置后同步更新二维码与投屏窗口画面流
ipcMain.handle('refresh-pair-code', async (_event, host) => {
  const code = generatePairCode();
  savePairCode(code);
  server.setToken(code);
  const info = await buildQr(host);
  broadcast('token-change', { token: code, streamUrl: info.streamUrl, viewUrl: info.viewUrl });
  return info;
});

ipcMain.handle('get-state', () => server.getState());

ipcMain.handle('disconnect', () => server.disconnect());

ipcMain.handle('open-external', async (_event, url) => {
  if (typeof url === 'string' && /^https?:\/\//.test(url)) {
    await shell.openExternal(url);
    return true;
  }
  return false;
});

ipcMain.handle('window-minimize', () => {
  if (mainWindow && !mainWindow.isDestroyed()) mainWindow.minimize();
});

ipcMain.handle('window-maximize', () => {
  if (!mainWindow || mainWindow.isDestroyed()) return false;
  if (mainWindow.isMaximized()) {
    mainWindow.unmaximize();
    return false;
  }
  mainWindow.maximize();
  return true;
});

ipcMain.handle('window-close', () => {
  if (mainWindow && !mainWindow.isDestroyed()) mainWindow.close();
});

// ---- 投屏窗口 ----
ipcMain.handle('mirror-open', () => {
  createMirrorWindow();
  return true;
});

ipcMain.handle('mirror-close', () => {
  if (mirrorWindow && !mirrorWindow.isDestroyed()) mirrorWindow.close();
});

ipcMain.handle('mirror-minimize', () => {
  if (mirrorWindow && !mirrorWindow.isDestroyed()) mirrorWindow.minimize();
});

// ---- 横竖屏 ----

// 停止正在进行的窗口尺寸动画
function stopSizeAnimation() {
  if (orientationAnimTimer) {
    clearInterval(orientationAnimTimer);
    orientationAnimTimer = null;
  }
  orientationAnimating = false;
}

// 横竖屏切换后，若窗口超出所在显示器可见区，把它平移回屏幕内。
// 只调整位置、不改变尺寸：优先让窗口完整落在工作区；窗口比工作区还大时，
// 至少保证左上角和标题栏可见，方便用户拖动。
function keepMirrorWindowOnScreen() {
  if (!mirrorWindow || mirrorWindow.isDestroyed()) return;
  const bounds = mirrorWindow.getBounds();
  // 以窗口当前所在显示器为准（多屏场景下 getDisplayMatching 取重叠最多的那块屏）
  const display = screen.getDisplayMatching(bounds) || screen.getPrimaryDisplay();
  const area = display.workArea;
  const margin = 24; // 窗口过大时，至少露出这么多便于抓住

  const clampAxis = (pos, size, min, max) => {
    if (size <= max - min) {
      // 窗口能完整放下：限制在 [min, max - size] 内
      return Math.max(min, Math.min(pos, max - size));
    }
    // 窗口比工作区大：保证左上可见即可
    return Math.max(min, Math.min(pos, max - margin));
  };

  const x = clampAxis(bounds.x, bounds.width, area.x, area.x + area.width);
  const y = clampAxis(bounds.y, bounds.height, area.y, area.y + area.height);

  if (x !== bounds.x || y !== bounds.y) {
    mirrorWindow.setPosition(Math.round(x), Math.round(y));
  }
}

// 以缓动动画把投屏窗口从当前尺寸过渡到目标尺寸，中心点保持不动。
// 分帧 setBounds 逐步逼近，视觉上平滑；结束后才落定到精确尺寸。
function animateMirrorSize(targetWidth, targetHeight) {
  if (!mirrorWindow || mirrorWindow.isDestroyed()) return;
  const startBounds = mirrorWindow.getBounds();
  const startW = startBounds.width;
  const startH = startBounds.height;
  if (startW === targetWidth && startH === targetHeight) return;

  stopSizeAnimation();
  // 保持窗口中心不变，避免以左上角为锚点造成画面跳动
  const centerX = startBounds.x + startW / 2;
  const centerY = startBounds.y + startH / 2;
  const targetX = Math.round(centerX - targetWidth / 2);
  const targetY = Math.round(centerY - targetHeight / 2);

  const durationMs = 320;
  const stepMs = 16;
  const totalSteps = Math.max(1, Math.round(durationMs / stepMs));
  let step = 0;
  orientationAnimating = true;
  orientationAnimTimer = setInterval(() => {
    step++;
    if (!mirrorWindow || mirrorWindow.isDestroyed()) {
      stopSizeAnimation();
      return;
    }
    const t = Math.min(step / totalSteps, 1);
    // easeInOutCubic：起步和收尾都平滑
    const eased = t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    const w = Math.round(startW + (targetWidth - startW) * eased);
    const h = Math.round(startH + (targetHeight - startH) * eased);
    const x = Math.round(startBounds.x + (targetX - startBounds.x) * eased);
    const y = Math.round(startBounds.y + (targetY - startBounds.y) * eased);
    mirrorWindow.setBounds({ x, y, width: w, height: h });
    if (t >= 1) {
      stopSizeAnimation();
      // 尺寸动画完成后，若窗口超出显示器可见区则移回屏幕内
      keepMirrorWindowOnScreen();
    }
  }, stepMs);
}

ipcMain.handle('get-orientation-mode', () => orientationMode);

ipcMain.handle('set-orientation-mode', (_event, mode) => {
  if (['auto', 'portrait', 'landscape'].includes(mode)) {
    orientationMode = mode;
    saveValue('orientation-mode.txt', mode);
  }
  return orientationMode;
});

ipcMain.handle('get-mirror-orientation', () => mirrorOrientation);

// 由投屏页根据画面帧比例/用户选择计算出的实际方向，主进程据此调整窗口尺寸
ipcMain.handle('mirror-apply-orientation', (_event, orientation) => {
  const next = orientation === 'landscape' ? 'landscape' : 'portrait';
  if (next === mirrorOrientation) return next;
  mirrorOrientation = next;
  saveValue('mirror-orientation.txt', next);
  if (!mirrorWindow || mirrorWindow.isDestroyed()) return next;
  const [width, height] = mirrorSizes[next] || [420, 780];
  animateMirrorSize(width, height);
  return next;
});

ipcMain.handle('get-shell-style', () => shellStyle);

ipcMain.handle('set-shell-style', (_event, style) => {
  const allowed = ['classic', 'notch', 'punch', 'rounded', 'retro'];
  if (allowed.includes(style)) shellStyle = style;
  broadcast('shell-style-change', shellStyle);
  return shellStyle;
});

ipcMain.handle('get-always-on-top', () => {
  return !!(mirrorWindow && !mirrorWindow.isDestroyed() && mirrorWindow.isAlwaysOnTop());
});

ipcMain.handle('toggle-always-on-top', () => {
  if (!mirrorWindow || mirrorWindow.isDestroyed()) return false;
  const next = !mirrorWindow.isAlwaysOnTop();
  mirrorWindow.setAlwaysOnTop(next);
  return next;
});

// 打开 Windows「投影到此电脑」设置页
ipcMain.handle('open-project-settings', async () => {
  try {
    await shell.openExternal('ms-settings:project');
    return true;
  } catch (err) {
    // 部分系统 ms-settings:project 未注册，退回控制面板式命令
    exec('start ms-settings:project');
    return false;
  }
});

// 启动系统投屏接收窗口：Win11 22H2+ 为「无线显示器」，旧版为「连接」应用
ipcMain.handle('open-wireless-receiver', async () => {
  const commands = [
    'start ms-screenmirroring:',
    'start "" "ms-windows-store://pdp/?productid=9N1F85V9T8BN"',
    'start WirelessDisplay',
    'start Connect'
  ];
  for (const cmd of commands) {
    await new Promise((resolve) => exec(cmd, () => resolve()));
  }
  return true;
});

app.whenReady().then(() => {
  orientationMode = loadSavedValue('orientation-mode.txt', ['auto', 'portrait', 'landscape'], 'auto');
  server.setToken(loadPairCode(), false);
  server.start();
  createWindow();
});

app.on('window-all-closed', () => {
  server.stop();
  if (process.platform !== 'darwin') app.quit();
});

app.on('activate', () => {
  if (BrowserWindow.getAllWindows().length === 0) createWindow();
});
