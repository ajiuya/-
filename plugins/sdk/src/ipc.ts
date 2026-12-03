import { timingSafeEqual } from 'node:crypto';
import * as fs from 'node:fs';
import { createServer, type Server, type Socket } from 'node:net';
import * as path from 'node:path';

export const IPC_MAGIC = 0x4143;
export const IPC_VERSION = 1;
export const IPC_HEADER_BYTES = 16;
export const MAX_META_BYTES = 1024 * 1024;
export const MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
export const DEFAULT_CHUNK_BYTES = 64 * 1024;
export const STREAM_WINDOW_BYTES = 256 * 1024;
const MIN_STREAM_FRAME_COST = 4 * 1024;
export const DEFAULT_REQUEST_TIMEOUT_MS = 120_000;
export const DEFAULT_AUTH_TIMEOUT_MS = 5_000;
const MAX_PENDING_REQUESTS = 32;
const MAX_CONNECTIONS = 8;
const EMPTY_BUFFER = Buffer.alloc(0);

export const FrameType = {
  REQ: 1, RESP: 2, ERR: 3, STREAM_DATA: 4, STREAM_END: 5, EVENT: 6, PING: 7, PONG: 8, WINDOW_UPDATE: 9
} as const;

export type FrameTypeValue = (typeof FrameType)[keyof typeof FrameType];

export interface IpcFrame<M = Record<string, unknown>> {
  type: FrameTypeValue;
  streamId: number;
  meta?: M;
  payload?: Uint8Array | null;
}

export interface DecodedFrame<M = Record<string, unknown>> {
  type: FrameTypeValue;
  streamId: number;
  meta?: M;
  payload: Buffer;
}

export interface BinaryResult<M = Record<string, unknown>> {
  meta?: M;
  payload: Uint8Array;
}

export type StreamChunk<M = Record<string, unknown>> =
  | Uint8Array
  | { meta?: M; payload?: Uint8Array | null };

export interface PluginRequestContext {
  signal: AbortSignal;
  payload: Buffer;
  payloadStream?: AsyncIterable<Uint8Array>;
  streamId: number;
  method: string;
}

export type IpcRequestHandler = (
  method: string,
  params: Record<string, unknown>,
  context: PluginRequestContext
) => unknown | Promise<unknown>;

export interface PluginIpcServerOptions {
  socketPath: string;
  token: string;
  onRequest?: IpcRequestHandler;
  onEvent?: (name: string, payload: unknown, rawPayload: Buffer) => void;
  onReady?: () => void;
  onClose?: () => void;
  onError?: (error: Error) => void;
  chunkBytes?: number;
  requestTimeoutMs?: number;
  authTimeoutMs?: number;
}

export interface CoalescedPushOptions {
  key?: string;
  rawPayload?: Uint8Array;
}

export interface CoalescedEventSenderOptions {
  windowMs?: number;
  send: (name: string, payload: unknown, rawPayload?: Uint8Array) => void;
  merge?: (previous: unknown, incoming: unknown, key: string) => unknown;
}

export class IpcError extends Error {
  constructor(public code: string, message: string) {
    super(message);
    this.name = 'IpcError';
  }
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value) && !(value instanceof Uint8Array);
}

function errorMessage(error: unknown): string {
  return String((error as { message?: unknown } | null)?.message || error);
}

function errorCode(error: unknown): string {
  const code = (error as { code?: unknown } | null)?.code;
  return typeof code === 'string' && code ? code : 'PLUGIN_ERROR';
}

function terminalError(meta?: Record<string, unknown>): IpcError | undefined {
  if (meta?.cancelled === true || meta?.cancel === true) return new IpcError('IPC_CANCELLED', 'IPC stream cancelled');
  const error = meta?.error;
  if (error != null || meta?.ok === false) {
    const detail = isPlainObject(error) ? error : meta;
    return new IpcError(typeof detail?.code === 'string' ? detail.code : 'IPC_STREAM_FAILED',
      typeof detail?.message === 'string' ? detail.message : 'IPC stream failed');
  }
}

function asError(error: unknown): Error {
  return error instanceof Error ? error : new Error(errorMessage(error));
}

function toBuffer(value: Uint8Array): Buffer {
  if (!(value instanceof Uint8Array)) throw new IpcError('PARAM_INVALID', 'Expected Uint8Array payload');
  return Buffer.isBuffer(value) ? value : Buffer.from(value.buffer, value.byteOffset, value.byteLength);
}

function boundedInteger(value: number | undefined, fallback: number, maximum: number, minimum = 1): number {
  if (value === undefined) return fallback;
  if (!Number.isInteger(value) || value < minimum || value > maximum) {
    throw new IpcError('PARAM_INVALID', 'Invalid IPC limit');
  }
  return value;
}

function validType(type: number): type is FrameTypeValue {
  return Number.isInteger(type) && type >= FrameType.REQ && type <= FrameType.WINDOW_UPDATE;
}

function sameSocket(actual: fs.Stats, expected: fs.Stats): boolean {
  return actual.isSocket() && !actual.isSymbolicLink() && actual.dev === expected.dev && actual.ino === expected.ino;
}

function tokensEqual(candidate: unknown, token: string): boolean {
  if (typeof candidate !== 'string') return false;
  const actual = Buffer.from(candidate, 'utf8');
  const expected = Buffer.from(token, 'utf8');
  return actual.length === expected.length && timingSafeEqual(actual, expected);
}

export function binaryResult<M = Record<string, unknown>>(payload: Uint8Array, meta?: M): BinaryResult<M> {
  return meta === undefined ? { payload } : { meta, payload };
}

export function isBinaryResult(value: unknown): value is BinaryResult {
  return isPlainObject(value) && value.payload instanceof Uint8Array;
}

export function isAsyncIterable(value: unknown): value is AsyncIterable<unknown> {
  return value !== null && typeof value === 'object' &&
    typeof (value as { [Symbol.asyncIterator]?: unknown })[Symbol.asyncIterator] === 'function';
}

export function encodeFrame(frame: IpcFrame): Buffer {
  if (!validType(frame.type)) throw new IpcError('INVALID_FRAME_TYPE', 'Invalid IPC frame type');
  if (!Number.isInteger(frame.streamId) || frame.streamId < 0 || frame.streamId > 0xffffffff) {
    throw new IpcError('INVALID_STREAM_ID', 'Invalid IPC stream ID');
  }
  if (frame.meta !== undefined && !isPlainObject(frame.meta)) {
    throw new IpcError('INVALID_META_JSON', 'Frame metadata must be an object');
  }
  const meta = frame.meta === undefined ? EMPTY_BUFFER : Buffer.from(JSON.stringify(frame.meta), 'utf8');
  if (meta.length > MAX_META_BYTES) throw new IpcError('META_TOO_LARGE', 'Frame metadata exceeds 1 MiB');
  const payload = frame.payload == null ? EMPTY_BUFFER : toBuffer(frame.payload);
  if (payload.length > MAX_PAYLOAD_BYTES) throw new IpcError('PAYLOAD_TOO_LARGE', 'Frame payload exceeds 16 MiB');
  const buffer = Buffer.allocUnsafe(IPC_HEADER_BYTES + meta.length + payload.length);
  buffer.writeUInt16BE(IPC_MAGIC, 0);
  buffer.writeUInt8(IPC_VERSION, 2);
  buffer.writeUInt8(frame.type, 3);
  buffer.writeUInt32BE(frame.streamId, 4);
  buffer.writeUInt32BE(meta.length, 8);
  buffer.writeUInt32BE(payload.length, 12);
  meta.copy(buffer, IPC_HEADER_BYTES);
  payload.copy(buffer, IPC_HEADER_BYTES + meta.length);
  return buffer;
}

const decodedMetaSizes = new WeakMap<DecodedFrame, number>();

function streamFrameCost(frame: DecodedFrame): number {
  return Math.max(MIN_STREAM_FRAME_COST, IPC_HEADER_BYTES + (decodedMetaSizes.get(frame) ?? 0) + frame.payload.length);
}

interface ParsedHeader {
  type: FrameTypeValue;
  streamId: number;
  metaLen: number;
  payloadLen: number;
}

export class FrameDecoder {
  private readonly maxMetaBytes: number;
  private readonly maxPayloadBytes: number;
  private chunks: Buffer[] = [];
  private offset = 0;
  private bufferedBytes = 0;
  private header: ParsedHeader | null = null;

  constructor(options?: { maxMetaBytes?: number; maxPayloadBytes?: number }) {
    this.maxMetaBytes = boundedInteger(options?.maxMetaBytes, MAX_META_BYTES, MAX_META_BYTES, 0);
    this.maxPayloadBytes = boundedInteger(options?.maxPayloadBytes, MAX_PAYLOAD_BYTES, MAX_PAYLOAD_BYTES, 0);
  }

  reset(): void {
    this.chunks = [];
    this.offset = 0;
    this.bufferedBytes = 0;
    this.header = null;
  }

  push(chunk: Uint8Array): DecodedFrame[] {
    const buffer = toBuffer(chunk);
    if (buffer.length) {
      this.chunks.push(buffer);
      this.bufferedBytes += buffer.length;
    }
    const frames: DecodedFrame[] = [];
    try {
      while (true) {
        if (!this.header) {
          if (this.bufferedBytes < IPC_HEADER_BYTES) break;
          const header = this.consume(IPC_HEADER_BYTES);
          if (header.readUInt16BE(0) !== IPC_MAGIC) throw new IpcError('INVALID_MAGIC', 'Invalid IPC magic');
          if (header.readUInt8(2) !== IPC_VERSION) throw new IpcError('UNSUPPORTED_VERSION', 'Unsupported IPC version');
          const type = header.readUInt8(3);
          if (!validType(type)) throw new IpcError('INVALID_FRAME_TYPE', 'Invalid IPC frame type');
          const metaLen = header.readUInt32BE(8);
          const payloadLen = header.readUInt32BE(12);
          if (metaLen > this.maxMetaBytes) throw new IpcError('META_TOO_LARGE', 'Frame metadata exceeds limit');
          if (payloadLen > this.maxPayloadBytes) throw new IpcError('PAYLOAD_TOO_LARGE', 'Frame payload exceeds limit');
          this.header = { type, streamId: header.readUInt32BE(4), metaLen, payloadLen };
        }
        const header = this.header;
        if (this.bufferedBytes < header.metaLen + header.payloadLen) break;
        const rawMeta = this.consume(header.metaLen);
        const payload = this.consume(header.payloadLen);
        let meta: Record<string, unknown> | undefined;
        if (rawMeta.length) {
          try {
            const text = rawMeta.toString('utf8');
            if (!Buffer.from(text, 'utf8').equals(rawMeta)) throw new Error('Invalid UTF-8');
            const decoded: unknown = JSON.parse(text);
            if (!isPlainObject(decoded)) throw new Error('Expected metadata object');
            meta = decoded;
          } catch {
            throw new IpcError('INVALID_META_JSON', 'Invalid frame metadata JSON');
          }
        }
        const frame = { type: header.type, streamId: header.streamId, ...(meta === undefined ? {} : { meta }), payload };
        decodedMetaSizes.set(frame, rawMeta.length);
        frames.push(frame);
        this.header = null;
      }
    } catch (error) {
      this.reset();
      throw error;
    }
    return frames;
  }

  private consume(size: number): Buffer {
    if (!size) return EMPTY_BUFFER;
    const first = this.chunks[0];
    if (first.length - this.offset >= size) {
      const result = first.subarray(this.offset, this.offset + size);
      this.offset += size;
      this.bufferedBytes -= size;
      if (this.offset === first.length) {
        this.chunks.shift();
        this.offset = 0;
      }
      return result;
    }
    const result = Buffer.allocUnsafe(size);
    let copied = 0;
    while (copied < size) {
      const head = this.chunks[0];
      const count = Math.min(size - copied, head.length - this.offset);
      head.copy(result, copied, this.offset, this.offset + count);
      copied += count;
      this.offset += count;
      if (this.offset === head.length) {
        this.chunks.shift();
        this.offset = 0;
      }
    }
    this.bufferedBytes -= size;
    return result;
  }
}

interface OutboundPending {
  controller: AbortController;
  resolve: (value: unknown) => void;
  reject: (error: Error) => void;
  timer: ReturnType<typeof setTimeout>;
  chunks: Buffer[];
  bytes: number;
  metaBytes: number;
  streaming: boolean;
  meta?: Record<string, unknown>;
}

interface InboundRequest {
  method: string;
  params: Record<string, unknown>;
  controller: AbortController;
  chunks: Buffer[];
  bytes: number;
  sentBytes: number;
  sentMetaBytes: number;
  credit: number;
  wakeCredit?: () => void;
  upload?: UploadBody;
  receiving: boolean;
  ended: boolean;
  timer: ReturnType<typeof setTimeout>;
}

class UploadBody implements AsyncIterable<Uint8Array> {
  private readonly queue: Array<{ payload: Buffer; cost: number }> = [];
  private credit = STREAM_WINDOW_BYTES;
  private wake?: () => void;
  private ended = false;
  private error?: Error;
  private claimed = false;
  private bytes = 0;
  consumed = false;

  constructor(private readonly update: (bytes: number) => void) {}

  push(frame: DecodedFrame): void {
    if (this.ended || Object.keys(frame.meta ?? {}).length || !frame.payload.length) {
      throw new IpcError('IPC_PROTOCOL_ERROR', 'Invalid upload data frame');
    }
    const cost = streamFrameCost(frame);
    if (cost > this.credit) throw new IpcError('IPC_BACKPRESSURE', 'Upload exceeded its receive window');
    if (this.bytes + frame.payload.length > MAX_PAYLOAD_BYTES) throw new IpcError('PAYLOAD_TOO_LARGE', 'Upload exceeds 16 MiB');
    this.bytes += frame.payload.length;
    this.credit -= cost;
    this.queue.push({ payload: frame.payload, cost });
    this.wake?.();
  }

  finish(error?: Error): void {
    this.ended = true;
    if (error) { this.error = error; this.queue.length = 0; }
    this.wake?.();
  }

  async *[Symbol.asyncIterator](): AsyncGenerator<Uint8Array> {
    if (this.claimed) throw new IpcError('IPC_PROTOCOL_ERROR', 'Upload can only be consumed once');
    this.claimed = true;
    while (true) {
      if (this.error) throw this.error;
      const entry = this.queue.shift();
      if (entry) {
        yield entry.payload;
        this.credit += entry.cost;
        if (!this.ended) this.update(entry.cost);
      } else if (this.ended) {
        this.consumed = true;
        return;
      } else {
        await new Promise<void>(resolve => { this.wake = resolve; });
        this.wake = undefined;
      }
    }
  }
}

export class PluginIpcServer {
  private readonly options: PluginIpcServerOptions;
  private readonly chunkBytes: number;
  private readonly requestTimeoutMs: number;
  private readonly authTimeoutMs: number;
  private server: Server | null = null;
  private startPromise: Promise<void> | null = null;
  private closePromise: Promise<void> | null = null;
  private activeSocket: Socket | null = null;
  private readonly sockets = new Set<Socket>();
  private readonly outbound = new Map<number, OutboundPending>();
  private readonly inbound = new Map<number, InboundRequest>();
  private readonly iteratorCleanup = new Set<Promise<void>>();
  private cleanupFailed = false;
  private nextStreamId = 0x80000001;
  private closed = false;
  private authenticationAttempted = false;
  private windowNegotiated = false;
  private socketIdentity: fs.Stats | null = null;
  private socketParent: fs.Stats | null = null;

  constructor(options: PluginIpcServerOptions) {
    if (!options.socketPath || !options.token) throw new IpcError('PARAM_MISSING', 'socketPath and token are required');
    this.options = options;
    this.chunkBytes = boundedInteger(options.chunkBytes, DEFAULT_CHUNK_BYTES, DEFAULT_CHUNK_BYTES);
    this.requestTimeoutMs = boundedInteger(options.requestTimeoutMs, DEFAULT_REQUEST_TIMEOUT_MS, 0x7fffffff);
    this.authTimeoutMs = boundedInteger(options.authTimeoutMs, DEFAULT_AUTH_TIMEOUT_MS, 0x7fffffff);
  }

  get isReady(): boolean {
    return !this.closed && this.activeSocket !== null && !this.activeSocket.destroyed;
  }

  get hasAuthenticationAttempt(): boolean {
    return this.authenticationAttempted;
  }

  start(): Promise<void> {
    if (this.closed) return Promise.reject(new IpcError('IPC_CLOSED', 'IPC server closed'));
    if (this.startPromise) return this.startPromise;
    this.startPromise = this.startServer();
    return this.startPromise;
  }

  private async startServer(): Promise<void> {
    const directory = path.dirname(this.options.socketPath);
    fs.mkdirSync(directory, { recursive: true });
    const parent = fs.lstatSync(directory);
    this.socketParent = parent;
    if (!parent.isDirectory() || parent.isSymbolicLink()) throw new IpcError('IPC_SOCKET_INVALID', 'Invalid IPC directory');
    const checkParent = () => {
      const current = fs.lstatSync(directory);
      if (!current.isDirectory() || current.isSymbolicLink() || current.dev !== parent.dev || current.ino !== parent.ino ||
          current.uid !== parent.uid || current.gid !== parent.gid) {
        throw new IpcError('IPC_SOCKET_INVALID', 'IPC directory changed');
      }
    };
    try {
      fs.lstatSync(this.options.socketPath);
      throw new IpcError('IPC_SOCKET_EXISTS', 'IPC socket path already exists');
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== 'ENOENT') throw error;
    }
    const server = createServer(socket => this.handleConnection(socket));
    this.server = server;
    await new Promise<void>((resolve, reject) => {
      const fail = (error: Error) => {
        server.off('listening', listen);
        reject(error);
      };
      const listen = () => {
        server.off('error', fail);
        try {
          checkParent();
          const original = this.socketIdentity;
          const current = fs.lstatSync(this.options.socketPath);
          if (!original || !sameSocket(current, original)) throw new IpcError('IPC_SOCKET_INVALID', 'Invalid IPC socket');
          if (original.uid !== parent.uid || original.gid !== parent.gid) {
            if (process.getuid?.() !== 0) throw new IpcError('IPC_SOCKET_OWNER', 'IPC socket owner differs from directory');
            fs.lchownSync(this.options.socketPath, parent.uid, parent.gid);
          }
          const owned = fs.lstatSync(this.options.socketPath);
          if (!owned.isSocket() || owned.isSymbolicLink() || owned.dev !== original.dev || owned.ino !== original.ino ||
              owned.uid !== parent.uid || owned.gid !== parent.gid) {
            throw new IpcError('IPC_SOCKET_OWNER', 'IPC socket ownership could not be verified');
          }
          const verified = fs.lstatSync(this.options.socketPath);
          checkParent();
          if (!verified.isSocket() || verified.isSymbolicLink() || verified.dev !== original.dev || verified.ino !== original.ino ||
              verified.uid !== parent.uid || verified.gid !== parent.gid || (verified.mode & 0o777) !== 0o600) {
            throw new IpcError('IPC_SOCKET_INVALID', 'IPC socket identity or mode changed');
          }
          resolve();
        } catch (error) {
          reject(asError(error));
        }
      };
      server.once('error', fail);
      server.once('listening', listen);
      const mask = process.umask();
      try {
        process.umask(mask | 0o177);
        server.listen({ path: this.options.socketPath, exclusive: true });
        const bound = fs.lstatSync(this.options.socketPath);
        if (!bound.isSocket() || bound.isSymbolicLink()) throw new IpcError('IPC_SOCKET_INVALID', 'Invalid bound IPC socket');
        this.socketIdentity = bound;
      } finally {
        process.umask(mask);
      }
    }).catch(async error => {
      this.closed = true;
      await this.closeResources();
      throw error;
    });
    server.on('error', error => this.reportError(error));
  }

  close(): Promise<void> {
    this.closed = true;
    this.closePromise ??= this.finishClose();
    return this.closePromise;
  }

  private async finishClose(): Promise<void> {
    await this.startPromise?.catch(() => undefined);
    await this.closeResources();
  }

  private async closeResources(): Promise<void> {
    const socket = this.activeSocket;
    if (socket) this.cleanupSocket(socket, new IpcError('IPC_CLOSED', 'IPC server closed'));
    for (const connected of this.sockets) connected.destroy();
    this.sockets.clear();
    const server = this.server;
    if (server) {
      if (server.listening) {
        let matches = false;
        try {
          const parent = fs.lstatSync(path.dirname(this.options.socketPath));
          matches = this.socketIdentity !== null && this.socketParent !== null &&
            sameSocket(fs.lstatSync(this.options.socketPath), this.socketIdentity) &&
            parent.isDirectory() && !parent.isSymbolicLink() && parent.dev === this.socketParent.dev &&
            parent.ino === this.socketParent.ino && parent.uid === this.socketParent.uid && parent.gid === this.socketParent.gid;
        } catch {}
        if (!matches) {
          server.unref();
          const error = new IpcError('IPC_CLEANUP_UNKNOWN', 'IPC socket path changed; listener retained without deleting the replacement');
          this.reportError(error);
          throw error;
        }
      }
      await new Promise<void>(resolve => server.close(() => resolve()));
    }
    this.server = null;
    this.socketIdentity = null;
    await new Promise<void>(resolve => setImmediate(resolve));
    if (this.iteratorCleanup.size) {
      let timer: ReturnType<typeof setTimeout> | undefined;
      try {
        await Promise.race([
          Promise.all([...this.iteratorCleanup]),
          new Promise<never>((_resolve, reject) => {
            timer = setTimeout(() => reject(new IpcError('IPC_CLEANUP_UNKNOWN', 'Plugin iterator cleanup did not finish')),
              Math.min(this.requestTimeoutMs, DEFAULT_AUTH_TIMEOUT_MS));
          })
        ]);
      } finally { if (timer) clearTimeout(timer); }
    }
    if (this.cleanupFailed) throw new IpcError('IPC_CLEANUP_UNKNOWN', 'Plugin iterator cleanup could not be verified');
  }

  private closeIterator(iterator: AsyncIterator<unknown>): void {
    const cleanup = Promise.resolve().then(() => iterator.return?.()).then(() => undefined, () => { this.cleanupFailed = true; });
    this.iteratorCleanup.add(cleanup);
    void cleanup.finally(() => this.iteratorCleanup.delete(cleanup));
  }

  sendRequest<T = unknown>(
    method: string,
    params?: Record<string, unknown>,
    payload?: Uint8Array | null,
    timeoutMs = this.requestTimeoutMs
  ): Promise<T> {
    const socket = this.activeSocket;
    if (!this.isReady || !socket) return Promise.reject(new IpcError('IPC_NOT_READY', 'IPC channel is not ready'));
    if (this.outbound.size >= MAX_PENDING_REQUESTS) return Promise.reject(new IpcError('IPC_BUSY', 'Too many IPC requests'));
    let streamId: number;
    let raw: Buffer;
    let header: IpcFrame;
    try {
      if (!method || !isPlainObject(params ?? {})) throw new IpcError('PARAM_INVALID', 'Invalid IPC request');
      boundedInteger(timeoutMs, this.requestTimeoutMs, 0x7fffffff);
      raw = payload == null ? EMPTY_BUFFER : toBuffer(payload);
      if (raw.length > MAX_PAYLOAD_BYTES) throw new IpcError('PAYLOAD_TOO_LARGE', 'Request payload exceeds 16 MiB');
      streamId = this.allocateStreamId();
      header = {
        type: FrameType.REQ, streamId,
        meta: { method, params: params ?? {}, ...(raw.length > this.chunkBytes ? { streamed: true } : {}) },
        payload: raw.length > this.chunkBytes ? undefined : raw
      };
      encodeFrame(header);
    } catch (error) {
      return Promise.reject(asError(error));
    }
    return new Promise<T>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.failOutbound(streamId, new IpcError('IPC_TIMEOUT', 'IPC request timed out'));
        this.tryWrite(socket, { type: FrameType.STREAM_END, streamId, meta: { cancelled: true } });
      }, timeoutMs);
      timer.unref?.();
      const controller = new AbortController();
      this.outbound.set(streamId, {
        controller, resolve: resolve as (value: unknown) => void, reject, timer, chunks: [], bytes: 0, metaBytes: 0, streaming: false
      });
      void this.sendOutbound(socket, streamId, header, raw, controller.signal).catch(error => {
        if (!this.outbound.has(streamId)) return;
        this.failOutbound(streamId, asError(error));
        this.tryWrite(socket, { type: FrameType.STREAM_END, streamId, meta: { cancelled: true } });
      });
    });
  }

  sendEvent(name: string, payload: unknown = null, rawPayload?: Uint8Array | null): boolean {
    const socket = this.activeSocket;
    if (!this.isReady || !socket) return false;
    return this.writeImmediate(socket, {
      type: FrameType.EVENT, streamId: 0, meta: { name, payload: payload === undefined ? null : payload }, payload: rawPayload
    });
  }

  private allocateStreamId(): number {
    for (let count = 0; count <= this.outbound.size; count++) {
      const id = this.nextStreamId;
      this.nextStreamId = id === 0xffffffff ? 0x80000001 : id + 1;
      if (!this.outbound.has(id)) return id;
    }
    throw new IpcError('IPC_BUSY', 'No available IPC stream ID');
  }

  private async sendOutbound(socket: Socket, id: number, header: IpcFrame, payload: Buffer, signal: AbortSignal): Promise<void> {
    await this.writeWithYield(socket, header, signal);
    if (payload.length <= this.chunkBytes) return;
    for (let offset = 0; offset < payload.length; offset += this.chunkBytes) {
      if (!this.outbound.has(id)) return;
      await this.writeWithYield(socket, {
        type: FrameType.STREAM_DATA, streamId: id, payload: payload.subarray(offset, offset + this.chunkBytes)
      }, signal);
    }
    if (this.outbound.has(id)) await this.writeWithYield(socket, { type: FrameType.STREAM_END, streamId: id }, signal);
  }

  private handleConnection(socket: Socket): void {
    if (this.closed || this.sockets.size >= MAX_CONNECTIONS) {
      socket.destroy();
      return;
    }
    this.authenticationAttempted = true;
    this.sockets.add(socket);
    const decoder = new FrameDecoder();
    let authenticated = false;
    const timer = setTimeout(() => socket.destroy(), this.authTimeoutMs);
    timer.unref?.();
    socket.on('data', chunk => {
      try {
        for (const frame of decoder.push(chunk)) {
          if (!authenticated) {
            if (frame.type !== FrameType.PING || frame.streamId !== 0 || frame.payload.length ||
                Object.keys(frame.meta ?? {}).some(key => key !== 'token' && key !== 'window') ||
                frame.meta?.window !== undefined && frame.meta.window !== STREAM_WINDOW_BYTES ||
                !tokensEqual(frame.meta?.token, this.options.token)) {
              socket.destroy();
              return;
            }
            authenticated = true;
            clearTimeout(timer);
            const previous = this.activeSocket;
            if (previous) {
              this.cleanupSocket(previous, new IpcError('IPC_REPLACED', 'IPC connection replaced'));
              previous.destroy();
            }
            this.activeSocket = socket;
            this.windowNegotiated = frame.meta?.window === STREAM_WINDOW_BYTES;
            this.writeImmediate(socket, { type: FrameType.PONG, streamId: 0,
              meta: this.windowNegotiated ? { ok: true, window: STREAM_WINDOW_BYTES } : { ok: true } });
            this.options.onReady?.();
          } else {
            if (this.closed || this.activeSocket !== socket || socket.destroyed) return;
            this.dispatch(socket, frame);
          }
        }
      } catch (error) {
        this.reportError(asError(error));
        socket.destroy();
      }
    });
    socket.on('error', error => this.reportError(error));
    socket.on('close', () => {
      clearTimeout(timer);
      decoder.reset();
      this.sockets.delete(socket);
      if (this.activeSocket === socket) {
        this.cleanupSocket(socket, new IpcError('IPC_CLOSED', 'IPC connection closed'));
        this.options.onClose?.();
      }
    });
  }

  private cleanupSocket(socket: Socket, reason: Error): void {
    if (this.activeSocket !== socket) return;
    this.activeSocket = null;
    for (const id of this.outbound.keys()) this.failOutbound(id, reason);
    for (const [id, state] of this.inbound) this.releaseInbound(id, state);
  }

  private reportError(error: Error): void {
    this.options.onError?.(error);
  }

  private dispatch(socket: Socket, frame: DecodedFrame): void {
    const id = frame.streamId;
    if (frame.type === FrameType.PING || frame.type === FrameType.PONG) {
      if (id !== 0 || frame.payload.length) throw new IpcError('INVALID_STREAM_ID', 'Invalid IPC control frame');
      if (frame.type === FrameType.PING) this.writeImmediate(socket, { type: FrameType.PONG, streamId: 0, meta: { ok: true } });
      return;
    }
    if (frame.type === FrameType.EVENT) {
      if (id !== 0 || typeof frame.meta?.name !== 'string' || !frame.meta.name) {
        throw new IpcError('PARAM_INVALID', 'Invalid IPC event');
      }
      this.options.onEvent?.(frame.meta.name, frame.meta.payload, frame.payload);
      return;
    }
    if (id === 0 || id === 0x80000000) throw new IpcError('INVALID_STREAM_ID', 'Reserved IPC stream ID');
    if (frame.type === FrameType.REQ) {
      if (id > 0x7fffffff) throw new IpcError('INVALID_STREAM_ID', 'Peer requests must use low stream IDs');
      this.receiveRequest(socket, frame);
      return;
    }
    if (id >= 0x80000001) {
      this.receiveResponse(socket, frame);
      return;
    }
    const state = this.inbound.get(id);
    if (!state) return;
    if (frame.type === FrameType.WINDOW_UPDATE) {
      const bytes = frame.meta?.bytes;
      if (!this.windowNegotiated || frame.payload.length || Object.keys(frame.meta ?? {}).join() !== 'bytes' ||
          typeof bytes !== 'number' || !Number.isInteger(bytes) || bytes <= 0 || state.credit + bytes > STREAM_WINDOW_BYTES) {
        throw new IpcError('IPC_PROTOCOL_ERROR', 'Invalid stream window update');
      }
      state.credit += bytes;
      state.wakeCredit?.();
      return;
    }
    if (frame.type === FrameType.ERR || (frame.type === FrameType.STREAM_END &&
        (!state.receiving || frame.meta?.cancelled === true || frame.meta?.cancel === true))) {
      this.endInbound(socket, id, state, { cancelled: true });
      return;
    }
    if (!state.receiving || (frame.type !== FrameType.STREAM_DATA && frame.type !== FrameType.STREAM_END)) {
      throw new IpcError('INVALID_FRAME_TYPE', 'Invalid inbound stream sequence');
    }
    if (state.upload) {
      try {
        if (frame.type === FrameType.STREAM_END) {
          if (frame.payload.length || frame.meta?.ok === false || frame.meta?.error != null) {
            throw new IpcError('IPC_PROTOCOL_ERROR', 'Invalid upload end');
          }
          state.receiving = false;
          state.upload.finish();
        } else state.upload.push(frame);
      } catch (error) { this.failInbound(socket, id, state, asError(error)); }
      return;
    }
    if (state.bytes + frame.payload.length > MAX_PAYLOAD_BYTES) {
      this.failInbound(socket, id, state, new IpcError('PAYLOAD_TOO_LARGE', 'Request payload exceeds 16 MiB'));
      return;
    }
    state.bytes += frame.payload.length;
    if (frame.payload.length) state.chunks.push(frame.payload);
    if (frame.type === FrameType.STREAM_END) void this.runRequest(socket, id, state);
  }

  private receiveRequest(socket: Socket, frame: DecodedFrame): void {
    const id = frame.streamId;
    if (this.inbound.has(id)) throw new IpcError('DUPLICATE_STREAM_ID', 'Duplicate IPC request');
    if (this.inbound.size >= MAX_PENDING_REQUESTS) {
      this.writeImmediate(socket, { type: FrameType.ERR, streamId: id, meta: { code: 'IPC_BUSY', message: 'Too many IPC requests' } });
      return;
    }
    const method = frame.meta?.method;
    const params = frame.meta?.params ?? frame.meta?.args ?? {};
    if (typeof method !== 'string' || !method || !isPlainObject(params)) {
      this.writeImmediate(socket, { type: FrameType.ERR, streamId: id, meta: { code: 'PARAM_INVALID', message: 'Invalid IPC request' } });
      return;
    }
    if (['upload', 'streamed', 'stream'].some(key => frame.meta?.[key] !== undefined && typeof frame.meta[key] !== 'boolean')) {
      throw new IpcError('IPC_PROTOCOL_ERROR', 'Invalid request flags');
    }
    const upload = frame.meta?.upload === true;
    if (upload && (!this.windowNegotiated || frame.meta?.streamed === true || frame.payload.length)) {
      throw new IpcError('BINARY_UNSUPPORTED', 'Streaming upload was not negotiated');
    }
    const state: InboundRequest = {
      method, params, controller: new AbortController(), chunks: frame.payload.length ? [frame.payload] : [],
      bytes: frame.payload.length, sentBytes: 0, sentMetaBytes: 0, credit: STREAM_WINDOW_BYTES,
      receiving: upload || frame.meta?.streamed === true, ended: false,
      timer: setTimeout(() => this.failInbound(socket, id, state, new IpcError('IPC_TIMEOUT', 'IPC request timed out')), this.requestTimeoutMs)
    };
    state.timer.unref?.();
    this.inbound.set(id, state);
    if (upload) state.upload = new UploadBody(bytes => this.tryWrite(socket, { type: FrameType.WINDOW_UPDATE, streamId: id, meta: { bytes } }));
    if (upload || !state.receiving) void this.runRequest(socket, id, state);
  }

  private async runRequest(socket: Socket, id: number, state: InboundRequest): Promise<void> {
    if (!state.upload) state.receiving = false;
    const payload = state.chunks.length ? Buffer.concat(state.chunks, state.bytes) : EMPTY_BUFFER;
    state.chunks = [];
    try {
      if (!this.options.onRequest) throw new IpcError('METHOD_UNKNOWN', state.method);
      const result = await this.options.onRequest(state.method, state.params, {
        signal: state.controller.signal, payload, streamId: id, method: state.method,
        ...(state.upload ? { payloadStream: state.upload } : {})
      });
      if (!this.isInboundActive(socket, id, state)) {
        if (isAsyncIterable(result)) this.closeIterator(result[Symbol.asyncIterator]());
        return;
      }
      if (isAsyncIterable(result)) await this.sendIterable(socket, id, state, result);
      else if (state.upload && !state.upload.consumed) throw new IpcError('UPLOAD_INCOMPLETE', 'Handler returned before consuming upload EOF');
      else if (result instanceof Uint8Array || isBinaryResult(result)) {
        await this.sendBinary(socket, id, state, result instanceof Uint8Array ? { payload: result } : result);
      } else {
        const normalized = result === undefined ? null : result;
        const json = Buffer.from(JSON.stringify(normalized), 'utf8');
        if (json.length > MAX_PAYLOAD_BYTES) throw new IpcError('PAYLOAD_TOO_LARGE', 'Response payload exceeds 16 MiB');
        if (json.length <= this.chunkBytes && json.length + 11 <= MAX_META_BYTES) {
          await this.writeInbound(socket, id, state, { type: FrameType.RESP, streamId: id, meta: { result: normalized } });
        } else {
          await this.sendBinary(socket, id, state, { meta: { encoding: 'json' }, payload: json });
        }
      }
    } catch (error) {
      this.failInbound(socket, id, state, asError(error));
    } finally {
      this.releaseInbound(id, state);
    }
  }

  private isInboundActive(socket: Socket, id: number, state: InboundRequest): boolean {
    return !state.ended && !state.controller.signal.aborted && this.activeSocket === socket &&
      !socket.destroyed && this.inbound.get(id) === state;
  }

  private releaseInbound(id: number, state: InboundRequest): void {
    state.ended = true;
    clearTimeout(state.timer);
    state.controller.abort();
    state.wakeCredit?.();
    state.upload?.finish(new IpcError('IPC_CANCELLED', 'Upload ended'));
    state.chunks = [];
    if (this.inbound.get(id) === state) this.inbound.delete(id);
  }

  private failInbound(socket: Socket, id: number, state: InboundRequest, error: Error): void {
    if (!this.isInboundActive(socket, id, state)) return;
    this.tryWrite(socket, { type: FrameType.ERR, streamId: id, meta: { code: errorCode(error), message: errorMessage(error) } });
    this.releaseInbound(id, state);
  }

  private endInbound(socket: Socket, id: number, state: InboundRequest, meta: Record<string, unknown>): void {
    if (!this.isInboundActive(socket, id, state)) return;
    this.tryWrite(socket, { type: FrameType.STREAM_END, streamId: id, meta });
    this.releaseInbound(id, state);
  }

  private async sendBinary(socket: Socket, id: number, state: InboundRequest, result: BinaryResult): Promise<void> {
    const payload = toBuffer(result.payload);
    if (payload.length > MAX_PAYLOAD_BYTES) throw new IpcError('PAYLOAD_TOO_LARGE', 'Response payload exceeds 16 MiB');
    if (payload.length <= this.chunkBytes) {
      await this.writeInbound(socket, id, state, { type: FrameType.RESP, streamId: id, meta: result.meta ?? {}, payload });
      return;
    }
    await this.writeInbound(socket, id, state, { type: FrameType.RESP, streamId: id, meta: { ...(result.meta ?? {}), streamed: true } });
    await this.sendChunks(socket, id, state, payload);
    await this.writeInbound(socket, id, state, { type: FrameType.STREAM_END, streamId: id, meta: { ok: true } });
  }

  private async sendChunks(socket: Socket, id: number, state: InboundRequest, payload: Buffer, meta?: Record<string, unknown>): Promise<void> {
    if (state.sentBytes + payload.length > MAX_PAYLOAD_BYTES) throw new IpcError('PAYLOAD_TOO_LARGE', 'Stream payload exceeds 16 MiB');
    state.sentBytes += payload.length;
    for (let offset = 0; offset < payload.length || offset === 0; offset += this.chunkBytes) {
      if (!this.isInboundActive(socket, id, state)) return;
      await this.writeInbound(socket, id, state, {
        type: FrameType.STREAM_DATA, streamId: id, meta: offset === 0 ? meta : undefined,
        payload: payload.subarray(offset, offset + this.chunkBytes)
      });
      if (!payload.length) break;
    }
  }

  private async sendIterable(socket: Socket, id: number, state: InboundRequest, iterable: AsyncIterable<unknown>): Promise<void> {
    const iterator = iterable[Symbol.asyncIterator]();
    let completed = false;
    try {
      while (this.isInboundActive(socket, id, state)) {
        const next = await raceWithAbort(Promise.resolve(iterator.next()), state.controller.signal);
        if (next.aborted || !this.isInboundActive(socket, id, state)) return;
        if (next.value.done) {
          if (state.upload && !state.upload.consumed) throw new IpcError('UPLOAD_INCOMPLETE', 'Handler returned before consuming upload EOF');
          const meta = next.value.value === undefined ? { ok: true } : { ok: true, result: next.value.value };
          completed = true;
          await this.writeInbound(socket, id, state, { type: FrameType.STREAM_END, streamId: id, meta });
          return;
        }
        const chunk = next.value.value;
        if (chunk instanceof Uint8Array) await this.sendChunks(socket, id, state, toBuffer(chunk));
        else if (isPlainObject(chunk)) {
          const wrapper = Object.keys(chunk).length > 0 && Object.keys(chunk).every(key => key === 'meta' || key === 'payload') &&
            (chunk.payload == null || chunk.payload instanceof Uint8Array) && (chunk.meta === undefined || isPlainObject(chunk.meta));
          if (wrapper) {
            await this.sendChunks(socket, id, state, chunk.payload == null ? EMPTY_BUFFER : toBuffer(chunk.payload as Uint8Array), chunk.meta as Record<string, unknown> | undefined);
          } else {
            await this.writeInbound(socket, id, state, { type: FrameType.STREAM_DATA, streamId: id, meta: chunk });
          }
        } else if (chunk !== undefined) {
          await this.writeInbound(socket, id, state, { type: FrameType.STREAM_DATA, streamId: id, meta: { value: chunk } });
        }
      }
    } finally {
      if (!completed) this.closeIterator(iterator);
    }
  }

  private receiveResponse(socket: Socket, frame: DecodedFrame): void {
    const id = frame.streamId;
    const pending = this.outbound.get(id);
    if (!pending) return;
    if (frame.type === FrameType.ERR || (frame.type === FrameType.STREAM_END && isPlainObject(frame.meta?.error))) {
      const error = frame.type === FrameType.ERR ? frame.meta : frame.meta!.error as Record<string, unknown>;
      this.failOutbound(id, new IpcError(typeof error?.code === 'string' ? error.code : 'HOST_ERROR',
        typeof error?.message === 'string' ? error.message : 'IPC request failed'));
      return;
    }
    const terminalFailure = frame.type === FrameType.STREAM_END ? terminalError(frame.meta) : undefined;
    if (terminalFailure) {
      this.failOutbound(id, terminalFailure);
      return;
    }
    if (frame.type !== FrameType.RESP && frame.type !== FrameType.STREAM_DATA && frame.type !== FrameType.STREAM_END) {
      throw new IpcError('INVALID_FRAME_TYPE', 'Invalid IPC response sequence');
    }
    if (frame.type === FrameType.RESP && pending.streaming) throw new IpcError('INVALID_FRAME_TYPE', 'Duplicate IPC response');
    pending.metaBytes += decodedMetaSizes.get(frame) ?? 0;
    if (pending.metaBytes > MAX_META_BYTES) {
      this.failOutbound(id, new IpcError('META_TOO_LARGE', 'Response metadata exceeds 1 MiB'));
      return;
    }
    if (frame.meta?.streamed !== undefined && typeof frame.meta.streamed !== 'boolean') {
      throw new IpcError('IPC_PROTOCOL_ERROR', 'Invalid response flags');
    }
    if (pending.bytes + frame.payload.length > MAX_PAYLOAD_BYTES) {
      this.failOutbound(id, new IpcError('PAYLOAD_TOO_LARGE', 'Streamed response exceeds 16 MiB'));
      this.tryWrite(socket, { type: FrameType.STREAM_END, streamId: id, meta: { cancelled: true } });
      return;
    }
    pending.bytes += frame.payload.length;
    if (frame.payload.length) pending.chunks.push(frame.payload);
    if (frame.meta) pending.meta = { ...(pending.meta ?? {}), ...frame.meta };
    if (this.windowNegotiated && (frame.type === FrameType.STREAM_DATA || frame.type === FrameType.RESP && frame.meta?.streamed === true)) {
      this.tryWrite(socket, { type: FrameType.WINDOW_UPDATE, streamId: id, meta: { bytes: streamFrameCost(frame) } });
    }
    if ((frame.type === FrameType.RESP && frame.meta?.streamed !== true) || frame.type === FrameType.STREAM_END) {
      this.outbound.delete(id);
      clearTimeout(pending.timer);
      pending.controller.abort();
      const payload = pending.chunks.length ? Buffer.concat(pending.chunks, pending.bytes) : EMPTY_BUFFER;
      const meta = pending.meta;
      if (meta && Object.prototype.hasOwnProperty.call(meta, 'result') && payload.length) {
        pending.reject(new IpcError('IPC_PROTOCOL_ERROR', 'JSON result cannot contain raw bytes'));
      } else if (meta?.encoding === 'json') {
        try {
          const text = payload.toString('utf8');
          if (!Buffer.from(text, 'utf8').equals(payload)) throw new Error('Invalid UTF-8');
          pending.resolve(JSON.parse(text));
        } catch {
          pending.reject(new IpcError('INVALID_RESPONSE_JSON', 'Invalid JSON response payload'));
        }
      } else if (meta && Object.prototype.hasOwnProperty.call(meta, 'result')) pending.resolve(meta.result);
      else if (payload.length) pending.resolve({ meta: meta ?? {}, payload });
      else pending.resolve(meta ?? null);
    } else pending.streaming = true;
  }

  private failOutbound(id: number, error: Error): void {
    const pending = this.outbound.get(id);
    if (!pending) return;
    this.outbound.delete(id);
    clearTimeout(pending.timer);
    pending.controller.abort();
    pending.reject(error);
  }

  private async writeInbound(socket: Socket, id: number, state: InboundRequest, frame: IpcFrame): Promise<void> {
    const bytes = encodeFrame(frame);
    state.sentMetaBytes += bytes.readUInt32BE(8);
    if (state.sentMetaBytes > MAX_META_BYTES) throw new IpcError('META_TOO_LARGE', 'Response metadata exceeds 1 MiB');
    if (this.windowNegotiated && (frame.type === FrameType.STREAM_DATA || frame.type === FrameType.STREAM_END ||
        frame.type === FrameType.RESP && (frame.meta as Record<string, unknown> | undefined)?.streamed === true)) {
      const cost = Math.max(MIN_STREAM_FRAME_COST, bytes.length);
      if (cost > STREAM_WINDOW_BYTES) throw new IpcError('IPC_BACKPRESSURE', 'Stream frame exceeds its byte window');
      while (this.isInboundActive(socket, id, state) && state.credit < cost) {
        await new Promise<void>(resolve => { state.wakeCredit = resolve; });
        state.wakeCredit = undefined;
      }
      if (!this.isInboundActive(socket, id, state)) throw new IpcError('IPC_CANCELLED', 'IPC stream cancelled');
      state.credit -= cost;
    }
    await this.writeWithYield(socket, frame, state.controller.signal);
  }

  private writeImmediate(socket: Socket, frame: IpcFrame): boolean {
    if (socket.destroyed || this.activeSocket !== socket) throw new IpcError('IPC_CLOSED', 'IPC connection closed');
    if (socket.writableLength > MAX_PAYLOAD_BYTES + MAX_META_BYTES + IPC_HEADER_BYTES) {
      throw new IpcError('IPC_BACKPRESSURE', 'IPC write queue is full');
    }
    return socket.write(encodeFrame(frame));
  }

  private tryWrite(socket: Socket, frame: IpcFrame): void {
    try {
      this.writeImmediate(socket, frame);
    } catch (error) {
      this.reportError(asError(error));
      socket.destroy();
    }
  }

  private async writeWithYield(socket: Socket, frame: IpcFrame, signal?: AbortSignal): Promise<void> {
    if (signal?.aborted) throw new IpcError('IPC_CANCELLED', 'IPC request cancelled');
    if (!this.writeImmediate(socket, frame)) await waitForDrain(socket, this.requestTimeoutMs, signal);
    else await new Promise<void>(resolve => setImmediate(resolve));
    if (signal?.aborted) throw new IpcError('IPC_CANCELLED', 'IPC request cancelled');
    if (socket.destroyed || this.activeSocket !== socket) throw new IpcError('IPC_CLOSED', 'IPC connection closed');
  }
}

function waitForDrain(socket: Socket, timeoutMs: number, signal?: AbortSignal): Promise<void> {
  if (signal?.aborted) return Promise.reject(new IpcError('IPC_CANCELLED', 'IPC request cancelled'));
  if (socket.destroyed) return Promise.reject(new IpcError('IPC_CLOSED', 'IPC connection closed'));
  if (!socket.writableNeedDrain) return Promise.resolve();
  return new Promise<void>((resolve, reject) => {
    const cleanup = () => {
      clearTimeout(timer);
      socket.off('drain', drained);
      socket.off('close', closed);
      socket.off('error', failed);
      signal?.removeEventListener('abort', aborted);
    };
    const aborted = () => { cleanup(); reject(new IpcError('IPC_CANCELLED', 'IPC request cancelled')); };
    const drained = () => { cleanup(); resolve(); };
    const closed = () => { cleanup(); reject(new IpcError('IPC_CLOSED', 'IPC connection closed')); };
    const failed = (error: Error) => { cleanup(); reject(error); };
    const timer = setTimeout(() => {
      cleanup();
      socket.destroy();
      reject(new IpcError('IPC_TIMEOUT', 'IPC write timed out'));
    }, timeoutMs);
    timer.unref?.();
    socket.once('drain', drained);
    socket.once('close', closed);
    socket.once('error', failed);
    signal?.addEventListener('abort', aborted, { once: true });
  });
}

function raceWithAbort<T>(promise: Promise<T>, signal: AbortSignal): Promise<{ aborted: true } | { aborted: false; value: T }> {
  if (signal.aborted) return Promise.resolve({ aborted: true });
  return new Promise((resolve, reject) => {
    const abort = () => { signal.removeEventListener('abort', abort); resolve({ aborted: true }); };
    signal.addEventListener('abort', abort, { once: true });
    promise.then(value => {
      signal.removeEventListener('abort', abort);
      resolve({ aborted: false, value });
    }, error => {
      signal.removeEventListener('abort', abort);
      if (signal.aborted) resolve({ aborted: true });
      else reject(error);
    });
  });
}

function defaultMergePayload(previous: unknown, incoming: unknown): unknown {
  if (typeof previous === 'string' && typeof incoming === 'string') return previous + incoming;
  if (isPlainObject(previous) && isPlainObject(incoming)) {
    for (const field of ['text', 'delta', 'chunk', 'content', 'data']) {
      if (typeof previous[field] === 'string' && typeof incoming[field] === 'string') {
        return { ...previous, ...incoming, [field]: previous[field] + incoming[field] };
      }
    }
    return { ...previous, ...incoming };
  }
  return incoming;
}

export class CoalescedEventSender {
  private readonly windowMs: number;
  private readonly send: CoalescedEventSenderOptions['send'];
  private readonly merge: NonNullable<CoalescedEventSenderOptions['merge']>;
  private readonly buffer = new Map<string, { name: string; payload: unknown }>();
  private timer: ReturnType<typeof setTimeout> | undefined;

  constructor(options: CoalescedEventSenderOptions) {
    if (!Number.isFinite(options.windowMs ?? 16)) throw new IpcError('PARAM_INVALID', 'Invalid coalescing window');
    this.windowMs = options.windowMs ?? 16;
    this.send = options.send;
    this.merge = options.merge ?? defaultMergePayload;
  }

  get pendingSize(): number {
    return this.buffer.size;
  }

  push(name: string, payload: unknown, keyOrOptions?: string | CoalescedPushOptions): void {
    const key = typeof keyOrOptions === 'string' ? keyOrOptions : keyOrOptions?.key;
    const rawPayload = typeof keyOrOptions === 'object' && keyOrOptions !== null ? keyOrOptions.rawPayload : undefined;
    if (!key || rawPayload !== undefined || this.windowMs <= 0) {
      this.flush();
      this.send(name, payload, rawPayload);
      return;
    }
    const existing = this.buffer.get(key);
    if (existing?.name === name) existing.payload = this.merge(existing.payload, payload, key);
    else {
      if (existing) this.flush(key);
      this.buffer.set(key, { name, payload });
    }
    if (!this.timer) {
      this.timer = setTimeout(() => { this.timer = undefined; this.flush(); }, this.windowMs);
      this.timer.unref?.();
    }
  }

  flush(key?: string): void {
    if (key !== undefined) {
      const entry = this.buffer.get(key);
      if (!entry) return;
      this.buffer.delete(key);
      if (!this.buffer.size && this.timer) {
        clearTimeout(this.timer);
        this.timer = undefined;
      }
      this.send(entry.name, entry.payload);
      return;
    }
    if (this.timer) clearTimeout(this.timer);
    this.timer = undefined;
    const entries = Array.from(this.buffer.values());
    this.buffer.clear();
    for (const entry of entries) this.send(entry.name, entry.payload);
  }

  dispose(flushRemaining = true): void {
    if (flushRemaining) this.flush();
    else {
      if (this.timer) clearTimeout(this.timer);
      this.timer = undefined;
      this.buffer.clear();
    }
  }
}
