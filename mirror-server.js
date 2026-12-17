const http = require('http');
const os = require('os');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');

const MAX_FRAME_BYTES = 8 * 1024 * 1024;
const BOUNDARY = 'phoneframe';
// 连接建立初期先给一张占位图，避免 img 显示破损图标
const PLACEHOLDER_JPEG = Buffer.from(
  '/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAYEBQYFBAYGBQYHBwYIChAKCgkJChQODwwQFxQYGBcUFhYaHSUfGhsjHBYWICwgIyYnKSopGR8tMC0oMCUoKSj/2wBDAQcHBwoIChMKChMoGhYaKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCj/wAARCAAQABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD5zooortMD/9k=',
  'base64'
);

function getLanAddresses() {
  const list = [];
  const interfaces = os.networkInterfaces();
  for (const name of Object.keys(interfaces)) {
    for (const item of interfaces[name] || []) {
      if (item.family === 'IPv4' && !item.internal) {
        list.push({ name, address: item.address });
      }
    }
  }
  return list;
}

function getPrimaryIp() {
  const addresses = getLanAddresses();
  const preferred = addresses.find((a) => /^(192\.168\.|10\.|172\.(1[6-9]|2\d|3[01])\.)/.test(a.address));
  return preferred ? preferred.address : (addresses[0] ? addresses[0].address : '127.0.0.1');
}

class MirrorServer {
  constructor(options = {}) {
    this.port = Number(options.port || process.env.PHONESCREEN_PORT || 8899);
    this.token = String(crypto.randomInt(100000, 1000000));
    this.onStateChange = options.onStateChange || (() => {});
    this.onStats = options.onStats || (() => {});
    this.onError = options.onError || (() => {});

    this.httpServer = null;
    this.wss = null;
    this.phoneSocket = null;
    this.phoneInfo = { device: '', width: 0, height: 0 };
    this.streamClients = new Set();
    this.state = 'waiting';
    this.frameCount = 0;
    this.lastFrameAt = 0;
    this.statsTimer = null;
  }

  setToken(token, reset = true) {
    this.token = String(token);
    if (!reset) return;
    // 配对码变化后旧连接不再有效，断开手机并关闭旧画面流
    if (this.phoneSocket && this.phoneSocket.readyState === 1) {
      this.phoneSocket.close(1000, 'pair code changed');
    }
    for (const res of this.streamClients) res.end();
    this.streamClients.clear();
  }

  getInfo() {
    return {
      ip: getPrimaryIp(),
      port: this.port,
      token: this.token,
      pairUri: `phonescreen://connect?host=${getPrimaryIp()}&port=${this.port}&token=${this.token}`,
      addresses: getLanAddresses(),
      streamUrl: `http://127.0.0.1:${this.port}/stream?token=${this.token}`
    };
  }

  getState() {
    return { state: this.state, device: this.phoneInfo, frameCount: this.frameCount };
  }

  start() {
    this.httpServer = http.createServer((req, res) => this.handleHttpRequest(req, res));
    this.httpServer.on('upgrade', (req, socket, head) => this.handleUpgrade(req, socket, head));
    this.httpServer.on('error', (err) => this.onError(err));

    this.wss = new WebSocketServer({ noServer: true, maxPayload: MAX_FRAME_BYTES });
    this.wss.on('connection', (ws, _req, url) => this.handleConnection(ws, url));

    this.httpServer.listen(this.port, '0.0.0.0', () => {
      this.statsTimer = setInterval(() => {
        if (this.state === 'connected') {
          this.onStats({ frameCount: this.frameCount, fps: this.frameCount });
        }
        this.frameCount = 0;
      }, 1000);
    });
    return this;
  }

  stop() {
    if (this.statsTimer) clearInterval(this.statsTimer);
    this.statsTimer = null;
    for (const res of this.streamClients) res.end();
    this.streamClients.clear();
    if (this.phoneSocket) this.phoneSocket.close();
    this.phoneSocket = null;
    if (this.wss) this.wss.close();
    if (this.httpServer) this.httpServer.close();
    this.state = 'waiting';
  }

  disconnect() {
    if (this.phoneSocket) {
      this.phoneSocket.close(1000, 'disconnect by desktop');
      return true;
    }
    return false;
  }

  setState(next, extra = {}) {
    this.state = next;
    this.onStateChange({ state: next, ...extra });
  }

  publishFrame(buffer) {
    // 计数与画面流连接解耦：即使浏览器还没有订阅 /stream，也要按手机推流计帧，
    // 否则 FPS 会因为在收到 first frame 之前没有 stream 客户端而长期显示 0。
    this.frameCount += 1;
    this.lastFrameAt = Date.now();
    if (!this.streamClients.size) return;
    const header = Buffer.from(
      `--${BOUNDARY}\r\nContent-Type: image/jpeg\r\nContent-Length: ${buffer.length}\r\n\r\n`
    );
    const tail = Buffer.from('\r\n');
    const packet = Buffer.concat([header, buffer, tail]);
    for (const res of this.streamClients) {
      if (res.destroyed || res.writableEnded) {
        this.streamClients.delete(res);
        continue;
      }
      res.write(packet);
    }
  }

  handleHttpRequest(req, res) {
    const url = new URL(req.url, `http://127.0.0.1:${this.port}`);

    if (url.pathname === '/stream') {
      if (url.searchParams.get('token') !== this.token) {
        res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end('forbidden');
        return;
      }
      res.writeHead(200, {
        // boundary 参数值不应带前导 "--"，分隔符才是 "--phoneframe"；
        // 写成 "--phoneframe" 会让浏览器去找 "----phoneframe"，导致整条流解析失败。
        'Content-Type': `multipart/x-mixed-replace; boundary=${BOUNDARY}`,
        'Cache-Control': 'no-store, no-cache, must-revalidate',
        'Connection': 'close',
        'Pragma': 'no-cache'
      });
      const intro = Buffer.concat([
        Buffer.from(`--${BOUNDARY}\r\nContent-Type: image/jpeg\r\nContent-Length: ${PLACEHOLDER_JPEG.length}\r\n\r\n`),
        PLACEHOLDER_JPEG,
        Buffer.from('\r\n')
      ]);
      res.write(intro);
      this.streamClients.add(res);
      req.on('close', () => this.streamClients.delete(res));
      req.on('error', () => this.streamClients.delete(res));
      return;
    }

    if (url.pathname === '/health') {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ state: this.state, phone: this.state === 'connected' ? this.phoneInfo : null, frameCount: this.frameCount }));
      return;
    }

    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end('<!doctype html><meta charset="utf-8"><title>手机同屏</title><h2>手机同屏服务运行中</h2><p>请在电脑上打开「手机同屏」客户端。</p>');
  }

  handleUpgrade(req, socket, head) {
    const url = new URL(req.url, `http://127.0.0.1:${this.port}`);
    if (url.pathname !== '/ws') {
      socket.destroy();
      return;
    }
    if (url.searchParams.get('token') !== this.token) {
      socket.write('HTTP/1.1 403 Forbidden\r\n\r\n');
      socket.destroy();
      return;
    }
    if (this.phoneSocket && this.phoneSocket.readyState === 1) {
      socket.write('HTTP/1.1 409 Conflict\r\n\r\n');
      socket.destroy();
      return;
    }
    this.wss.handleUpgrade(req, socket, head, (ws) => {
      this.wss.emit('connection', ws, req, url);
    });
  }

  handleConnection(ws, url) {
    this.phoneSocket = ws;
    this.phoneInfo = {
      device: url.searchParams.get('device') || '未知设备',
      width: Number(url.searchParams.get('w') || 0),
      height: Number(url.searchParams.get('h') || 0)
    };
    this.frameCount = 0;
    this.setState('connected', { ...this.phoneInfo });

    ws.on('message', (data, isBinary) => {
      if (!isBinary) return;
      // 允许最高约 40 FPS，手机端目标 30 FPS；避免旧版 25 FPS 上限造成顿挫
      if (Date.now() - this.lastFrameAt < 25) return;
      this.publishFrame(Buffer.from(data));
    });

    ws.on('close', () => {
      if (this.phoneSocket === ws) {
        this.phoneSocket = null;
        this.phoneInfo = { device: '', width: 0, height: 0 };
        this.setState('waiting');
      }
    });

    ws.on('error', () => {
      // close 事件负责复位状态
    });
  }
}

module.exports = { MirrorServer, getLanAddresses, getPrimaryIp };
