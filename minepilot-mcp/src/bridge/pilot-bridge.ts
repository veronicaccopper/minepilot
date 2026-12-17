import WebSocket from 'ws';
import { randomUUID } from 'node:crypto';

type ConnectionState = 'disconnected' | 'connecting' | 'connected';

interface ModInfo {
  protocolVersion: number;
  modVersion: string;
  minecraftVersion: string;
  mod: string;
}

interface PendingRequest {
  resolve: (value: unknown) => void;
  reject: (error: Error) => void;
  timeout: ReturnType<typeof setTimeout>;
}

export class PilotBridge {
  private readonly url = process.env.MINEPILOT_WS_URL ?? 'ws://127.0.0.1:8766';
  private socket?: WebSocket;
  private state: ConnectionState = 'disconnected';
  private modInfo: ModInfo | null = null;
  private stopped = true;
  private reconnectTimer?: ReturnType<typeof setTimeout>;
  private readonly pending = new Map<string, PendingRequest>();

  start(): void {
    if (!this.stopped) return;
    this.stopped = false;
    this.connect();
  }

  close(): void {
    this.stopped = true;
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = undefined;
    }
    const socket = this.socket;
    this.socket = undefined;
    socket?.close();
    this.state = 'disconnected';
    this.modInfo = null;
    this.rejectPending('MinePilot bridge closed.');
  }

  getStatus() {
    return {
      state: this.state,
      websocketConnected: this.socket?.readyState === WebSocket.OPEN,
      modIdentified: this.modInfo !== null,
      endpoint: this.url,
      mod: this.modInfo
    };
  }

  async request(
    method: string,
    params: Record<string, unknown> = {},
    timeoutMs = 15000
  ): Promise<unknown> {
    const socket = this.socket;
    if (!socket || socket.readyState !== WebSocket.OPEN || !this.modInfo) {
      throw new Error('MinePilot mod is not connected on ' + this.url + '.');
    }

    const id = randomUUID();
    return new Promise((resolve, reject) => {
      const timeout = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`Timeout waiting for ${method} (${timeoutMs} ms).`));
      }, timeoutMs);

      this.pending.set(id, { resolve, reject, timeout });

      try {
        socket.send(JSON.stringify({ type: 'request', id, method, params }));
      } catch (error) {
        clearTimeout(timeout);
        this.pending.delete(id);
        reject(error instanceof Error ? error : new Error(String(error)));
      }
    });
  }

  private connect(): void {
    if (this.stopped) return;
    this.state = 'connecting';
    const socket = new WebSocket(this.url);
    this.socket = socket;

    socket.on('open', () => {
      if (this.socket !== socket) return;
      this.state = 'connected';
      console.error('[MinePilot] WebSocket connected.');
    });

    socket.on('message', (data) => {
      if (this.socket !== socket) return;
      this.handleMessage(data.toString());
    });

    socket.on('error', (err) => {
      console.error(`[MinePilot] WebSocket error: ${err.message}`);
    });

    socket.on('close', () => {
      if (this.socket !== socket) return;
      this.socket = undefined;
      this.state = 'disconnected';
      this.modInfo = null;
      this.rejectPending('Connection to Minecraft lost.');
      if (!this.stopped) {
        this.reconnectTimer = setTimeout(() => {
          this.reconnectTimer = undefined;
          this.connect();
        }, 3000);
      }
    });
  }

  private handleMessage(raw: string): void {
    let message: Record<string, unknown>;
    try {
      const parsed: unknown = JSON.parse(raw);
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return;
      message = parsed as Record<string, unknown>;
    } catch {
      return;
    }

    if (message.type === 'hello') {
      if (
        typeof message.protocolVersion === 'number' &&
        typeof message.modVersion === 'string' &&
        typeof message.minecraftVersion === 'string'
      ) {
        this.modInfo = {
          protocolVersion: message.protocolVersion,
          modVersion: message.modVersion,
          minecraftVersion: message.minecraftVersion,
          mod: typeof message.mod === 'string' ? message.mod : 'minepilot'
        };
        console.error(`[MinePilot] Identified ${this.modInfo.mod} ${this.modInfo.modVersion} (MC ${this.modInfo.minecraftVersion}).`);
      }
      return;
    }

    if (message.type !== 'response' || typeof message.id !== 'string') return;
    const pending = this.pending.get(message.id);
    if (!pending) return;

    clearTimeout(pending.timeout);
    this.pending.delete(message.id);

    if (message.success === true) {
      pending.resolve(message.result ?? null);
    } else {
      pending.reject(new Error(typeof message.error === 'string' ? message.error : 'Unknown MinePilot error.'));
    }
  }

  private rejectPending(reason: string): void {
    for (const p of this.pending.values()) {
      clearTimeout(p.timeout);
      p.reject(new Error(reason));
    }
    this.pending.clear();
  }
}
