const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('mirrorApi', {
  getInfo: () => ipcRenderer.invoke('get-info'),
  getQrForHost: (host) => ipcRenderer.invoke('get-qr-for-host', host),
  refreshPairCode: (host) => ipcRenderer.invoke('refresh-pair-code', host),
  getState: () => ipcRenderer.invoke('get-state'),
  disconnect: () => ipcRenderer.invoke('disconnect'),
  openExternal: (url) => ipcRenderer.invoke('open-external', url),
  windowMinimize: () => ipcRenderer.invoke('window-minimize'),
  windowMaximize: () => ipcRenderer.invoke('window-maximize'),
  windowClose: () => ipcRenderer.invoke('window-close'),
  openProjectSettings: () => ipcRenderer.invoke('open-project-settings'),
  openWirelessReceiver: () => ipcRenderer.invoke('open-wireless-receiver'),
  // 投屏窗口
  mirrorOpen: () => ipcRenderer.invoke('mirror-open'),
  mirrorClose: () => ipcRenderer.invoke('mirror-close'),
  mirrorMinimize: () => ipcRenderer.invoke('mirror-minimize'),
  getShellStyle: () => ipcRenderer.invoke('get-shell-style'),
  setShellStyle: (style) => ipcRenderer.invoke('set-shell-style', style),
  getOrientationMode: () => ipcRenderer.invoke('get-orientation-mode'),
  setOrientationMode: (mode) => ipcRenderer.invoke('set-orientation-mode', mode),
  getMirrorOrientation: () => ipcRenderer.invoke('get-mirror-orientation'),
  mirrorApplyOrientation: (orientation) => ipcRenderer.invoke('mirror-apply-orientation', orientation),
  getAlwaysOnTop: () => ipcRenderer.invoke('get-always-on-top'),
  toggleAlwaysOnTop: () => ipcRenderer.invoke('toggle-always-on-top'),
  onStateChange: (callback) => ipcRenderer.on('state-change', (_event, payload) => callback(payload)),
  onInfoChange: (callback) => ipcRenderer.on('info-change', (_event, payload) => callback(payload)),
  onTokenChange: (callback) => ipcRenderer.on('token-change', (_event, payload) => callback(payload)),
  onStats: (callback) => ipcRenderer.on('stats', (_event, payload) => callback(payload)),
  onShellStyleChange: (callback) => ipcRenderer.on('shell-style-change', (_event, style) => callback(style))
});
