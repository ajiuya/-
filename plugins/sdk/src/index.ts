import { createInterface } from 'node:readline';
import {
  CoalescedEventSender,
  DEFAULT_REQUEST_TIMEOUT_MS,
  IpcError,
  PluginIpcServer,
  type CoalescedEventSenderOptions,
  type PluginRequestContext
} from './ipc.js';
import type {
  DeprecatedHostMethodMap,
  HostCallArgs,
  HostMethod,
  HostMethodMap,
  HostParamsOf,
  HostResultOf,
  JsonValue,
  ToolDelegateContext,
  ToolDelegateEvent
} from '../types/host';

// 宿主方法表与共用结构统一从 types/host.d.ts 导出，避免与页面桥两份定义各自漂移。
// 必须用 `export type *`：host.d.ts 是纯类型文件，运行时没有可解析的模块。
export type * from '../types/host';
export {
  CoalescedEventSender,
  DEFAULT_AUTH_TIMEOUT_MS,
  DEFAULT_CHUNK_BYTES,
  DEFAULT_REQUEST_TIMEOUT_MS,
  FrameDecoder,
  FrameType,
  IPC_HEADER_BYTES,
  IPC_MAGIC,
  IPC_VERSION,
  IpcError,
  MAX_META_BYTES,
  MAX_PAYLOAD_BYTES,
  STREAM_WINDOW_BYTES,
  PluginIpcServer,
  binaryResult,
  encodeFrame,
  isAsyncIterable,
  isBinaryResult
} from './ipc.js';
export type {
  BinaryResult,
  CoalescedEventSenderOptions,
  CoalescedPushOptions,
  DecodedFrame,
  FrameTypeValue,
  IpcFrame,
  IpcRequestHandler,
  PluginIpcServerOptions,
  PluginRequestContext,
  StreamChunk
} from './ipc.js';

export type PluginArgs = Record<string, unknown>;

export type HostParams = Record<string, unknown>;

export const permissions = {
  request: (options: import('../types/host').PermissionRequest) => hostCall('host.permissions.request', options),
  cancel: (requestId: string) => hostCall('host.permissions.cancel', { requestId })
};

export const sessionSource = {
  setMessages: (options: HostParamsOf<'host.sessionSource.setMessages'>) => hostCall('host.sessionSource.setMessages', options),
  pushEvent: (options: HostParamsOf<'host.sessionSource.pushEvent'>) => hostCall('host.sessionSource.pushEvent', options)
};

export const workspaces = {
  upsert: (options: HostParamsOf<'host.workspaces.upsert'>) => hostCall('host.workspaces.upsert', options),
  set: (options: HostParamsOf<'host.workspaces.set'>) => hostCall('host.workspaces.set', options),
  remove: (options: HostParamsOf<'host.workspaces.remove'>) => hostCall('host.workspaces.remove', options)
};

export const sessions = {
  upsert: (options: HostParamsOf<'host.sessions.upsert'>) => hostCall('host.sessions.upsert', options),
  replaceAll: (options: HostParamsOf<'host.sessions.replaceAll'>) => hostCall('host.sessions.replaceAll', options),
  remove: (options: HostParamsOf<'host.sessions.remove'>) => hostCall('host.sessions.remove', options),
  setLoading: (options: HostParamsOf<'host.sessions.setLoading'>) => hostCall('host.sessions.setLoading', options),
  setError: (options: HostParamsOf<'host.sessions.setError'>) => hostCall('host.sessions.setError', options),
  setThinking: (options: HostParamsOf<'host.sessions.setThinking'>) => hostCall('host.sessions.setThinking', options)
};

export const workflow = {
  emit: (options: HostParamsOf<'host.workflow.emit'>) => hostCall('host.workflow.emit', options)
};

export type PluginHandler = (
  args: PluginArgs,
  context?: PluginRequestContext
) => unknown | Promise<unknown>;

export interface PluginDefinition {
  /** 键与插件清单中的 handler 字段一致；返回 undefined 时宿主收到 null。 */
  handlers: Record<string, PluginHandler>;
}

/** 将异步生成器注册为委托 handler；yield 进度文本，return 最终 JSON 数据。 */
export function toolDelegate(
  execute: (context: ToolDelegateContext) => AsyncGenerator<string, JsonValue, void>
): PluginHandler {
  type Execution = {
    controller: AbortController;
    iterator: AsyncGenerator<string, JsonValue, void>;
    pending?: Promise<IteratorResult<string, JsonValue>>;
    reading: boolean;
    timer: ReturnType<typeof setTimeout>;
    runId: string;
    callId: string;
    toolName: string;
  };
  const executions = new Map<string, Execution>();
  const retired = new Map<string, number>();
  function retire(id: string): void {
    retired.set(id, Date.now() + 31 * 60_000);
  }
  function release(id: string, execution: Execution): void {
    executions.delete(id);
    retire(id);
    clearTimeout(execution.timer);
    execution.controller.abort();
    void execution.iterator.return(null).catch(() => undefined);
  }
  return async (args): Promise<ToolDelegateEvent> => {
    const { executionId, runId, callId, toolName, operation } = args;
    if (typeof executionId !== 'string' || !executionId ||
        typeof runId !== 'string' || typeof callId !== 'string' || typeof toolName !== 'string') {
      throw new Error('Invalid tool delegation identity');
    }
    let execution = executions.get(executionId);
    if (operation === 'start') {
      const now = Date.now();
      for (const [id, until] of retired) {
        if (until <= now) retired.delete(id);
      }
      if (execution || retired.has(executionId)) throw new Error('Duplicate tool delegation');
      if (retired.size >= 4096) throw new Error('Too many recent tool delegations');
      if (executions.size >= 64) throw new Error('Too many tool delegations');
      if (!args.arguments || typeof args.arguments !== 'object' || Array.isArray(args.arguments)) {
        throw new Error('Invalid tool delegation arguments');
      }
      const controller = new AbortController();
      execution = {
        controller,
        iterator: execute({ executionId, runId, callId, toolName,
          arguments: args.arguments as ToolDelegateContext['arguments'], signal: controller.signal }),
        reading: false,
        timer: setTimeout(() => {
          const current = executions.get(executionId);
          if (current) release(executionId, current);
        }, 31 * 60_000),
        runId, callId, toolName
      };
      execution.timer.unref();
      executions.set(executionId, execution);
    }
    if (!execution || execution.runId !== runId || execution.callId !== callId || execution.toolName !== toolName) {
      throw new Error('Unknown tool delegation');
    }
    if (operation === 'cancel') {
      release(executionId, execution);
      return { executionId, type: 'completed', data: null };
    }
    if (operation !== 'start' && operation !== 'next') throw new Error('Invalid delegation operation');
    if (execution.reading) throw new Error('Concurrent delegation read');
    execution.reading = true;
    let timer: ReturnType<typeof setTimeout> | undefined;
    try {
      execution.pending ??= Promise.resolve().then(() => {
        if (execution!.controller.signal.aborted) throw new Error('Tool delegation cancelled');
        return execution!.iterator.next();
      });
      const result = await Promise.race([
        execution.pending,
        new Promise<null>((resolve) => { timer = setTimeout(() => resolve(null), 25_000); })
      ]);
      if (execution.controller.signal.aborted) throw new Error('Tool delegation cancelled');
      if (result === null) return { executionId, type: 'pending' };
      execution.pending = undefined;
      if (result.done) {
        executions.delete(executionId);
        retire(executionId);
        clearTimeout(execution.timer);
        return { executionId, type: 'completed', data: result.value ?? null };
      }
      if (typeof result.value !== 'string' || result.value.length > 64 * 1024) {
        throw new Error('Invalid delegation progress');
      }
      return { executionId, type: 'progress', chunk: result.value };
    } catch (error) {
      release(executionId, execution);
      return { executionId, type: 'error', message: errorMessage(error) };
    } finally {
      if (timer) clearTimeout(timer);
      execution.reading = false;
    }
  };
}

interface RpcError {
  code?: string;
  message?: string;
}

interface RpcMessage {
  jsonrpc?: string;
  id?: string | number;
  method?: string;
  params?: Record<string, unknown>;
  result?: unknown;
  error?: RpcError;
}

const SUPPORTED_METHODS = new Set([
  'tool.invoke', 'hook.invoke', 'ui.invoke', 'backend.invoke', 'workflow.invoke', 'sessions.invoke'
]);

const pending = new Map<
  string,
  { resolve: (value: unknown) => void; reject: (error: Error) => void }
>();

let hostSeq = 0;
let started = false;
let inputClosed = false;
let ipcServer: PluginIpcServer | null = null;
let transport: 'waiting' | 'binary' | 'stdio' | 'closed' = 'waiting';
let binaryAuthenticated = false;

function send(message: unknown): void {
  process.stdout.write(JSON.stringify(message) + '\n');
}

function errorMessage(error: unknown): string {
  return String((error as { message?: unknown } | null)?.message || error);
}

function errorCode(error: unknown): string {
  const code = (error as { code?: unknown } | null)?.code;
  return typeof code === 'string' && code ? code : 'PLUGIN_ERROR';
}

/**
 * 调用宿主能力，对应文档中的 host.* 方法。
 *
 * 方法名与入参取自 `types/host.d.ts` 的 `HostMethodMap`：
 *
 * - 不写显式泛型时，入参与返回值按方法名自动推导；
 * - 需要指定返回类型时仍可写 `hostCall<T>(...)`，此时入参归到所有方法入参的联合，
 *   仅保留“错字段 / 错类型”的检查，不校验必填字段与方法的对应关系。
 */
export function hostCall<M extends keyof HostMethodMap>(
  method: M,
  ...args: HostCallArgs<M>
): Promise<HostResultOf<M>>;

/**
 * @deprecated 该方法已废弃，仅保留在过渡期。请看本条声明对应的 `DeprecatedHostMethodMap`
 * 条目上的 `replacedBy` / `removedIn`，尽早迁到现行方法。
 *
 * 这个重载单独拆出来，就是为了让调用处能拿到 deprecated 标记：`keyof` 会丢掉属性上的
 * JSDoc，只标在 `DeprecatedHostMethodMap` 的属性上是没用的。
 */
export function hostCall<M extends keyof DeprecatedHostMethodMap>(
  method: M,
  ...args: HostCallArgs<M>
): Promise<HostResultOf<M>>;

export function hostCall<T = never>(
  method: [T] extends [never] ? never : HostMethod,
  ...args: [] | [params: HostParamsOf<HostMethod>]
): Promise<T>;
export function hostCall(method: string, ...args: unknown[]): Promise<unknown> {
  const params = args[0] as HostParams | undefined;
  if (inputClosed) return Promise.reject(new IpcError('IPC_CLOSED', 'Plugin input closed'));
  if (transport === 'binary') {
    if (!ipcServer) return Promise.reject(new IpcError('IPC_CLOSED', 'IPC channel closed'));
    return ipcServer.sendRequest(method, params ?? {}, undefined, hostTimeout(method, params));
  }
  const id = 'host-' + ++hostSeq;
  return new Promise<unknown>((resolve, reject) => {
    pending.set(id, { resolve, reject });
    try {
      send({ jsonrpc: '2.0', id, method, params: params ?? {} });
    } catch (error) {
      pending.delete(id);
      reject(error instanceof Error ? error : new Error(errorMessage(error)));
    }
  });
}

function unsupportedPageEvents(): never {
  throw new IpcError('METHOD_NOT_SUPPORTED', 'The current host does not support generic plugin page events');
}

/** 当前宿主未提供插件到页面的通用事件；调用会抛出 METHOD_NOT_SUPPORTED。 */
export function emit(_name: string, _payload: JsonValue = null, _rawPayload?: Uint8Array): void {
  unsupportedPageEvents();
}

export interface CreateEventCoalescerOptions {
  windowMs?: number;
  send?: CoalescedEventSenderOptions['send'];
  merge?: CoalescedEventSenderOptions['merge'];
}

export function createEventCoalescer(options?: CreateEventCoalescerOptions): CoalescedEventSender {
  const send = options?.send;
  if (!send) return unsupportedPageEvents();
  return new CoalescedEventSender({
    windowMs: options?.windowMs,
    merge: options?.merge,
    send
  });
}

function hostTimeout(method: string, params?: HostParams): number {
  const milliseconds = params?.timeoutMs;
  const seconds = params?.timeout;
  const declared = typeof milliseconds === 'number' && Number.isFinite(milliseconds) && milliseconds > 0
    ? milliseconds
    : typeof seconds === 'number' && Number.isFinite(seconds) && seconds > 0
      ? seconds * 1000 : DEFAULT_REQUEST_TIMEOUT_MS;
  const timeout = Math.max(DEFAULT_REQUEST_TIMEOUT_MS, declared) + 1000;
  return Math.min(0x7fffffff, Math.ceil(method === 'host.permissions.request' ? Math.max(121_000, timeout) : timeout));
}

/** 写入 stderr，宿主会转入应用日志。 */
export function log(message: string): void {
  process.stderr.write('[plugin] ' + message + '\n');
}

function resolveHandlerInvocation(
  method: string,
  params: Record<string, unknown>,
  handlers: Record<string, PluginHandler>
): { handler: PluginHandler; args: PluginArgs } {
  if (!SUPPORTED_METHODS.has(method)) throw new IpcError('METHOD_UNKNOWN', method);
  const name = typeof params.handler === 'string' ? params.handler : '';
  const handler = Object.prototype.hasOwnProperty.call(handlers, name) ? handlers[name] : undefined;
  if (typeof handler !== 'function') throw new IpcError('HANDLER_NOT_FOUND', name);
  const args = params.args ?? {};
  if (typeof args !== 'object' || args === null || Array.isArray(args)) {
    throw new IpcError('PARAM_INVALID', 'Handler args must be an object');
  }
  return { handler, args: args as PluginArgs };
}

function handleRequest(
  id: string | number,
  method: string,
  params: Record<string, unknown>,
  handlers: Record<string, PluginHandler>
): void {
  let invocation: { handler: PluginHandler; args: PluginArgs };
  try {
    invocation = resolveHandlerInvocation(method, params, handlers);
  } catch (error) {
    send({ jsonrpc: '2.0', id, error: { code: errorCode(error), message: errorMessage(error) } });
    return;
  }
  Promise.resolve()
    .then(() => invocation.handler(invocation.args))
    .then((result) => send({ jsonrpc: '2.0', id, result: result === undefined ? null : result }))
    .catch((error) =>
      send({
        jsonrpc: '2.0',
        id,
        error: { code: errorCode(error), message: errorMessage(error) }
      })
    );
}

function handleResponse(message: RpcMessage): void {
  const id = String(message.id);
  const waiter = pending.get(id);
  if (!waiter) return;
  pending.delete(id);
  if (message.error) {
    const error = new Error(message.error.message || 'host error') as Error & { code?: string };
    error.code = message.error.code || 'HOST_ERROR';
    waiter.reject(error);
  } else {
    waiter.resolve(message.result === undefined ? null : message.result);
  }
}

/** 注册 handlers 并开始读取宿主的 NDJSON 请求；每个进程只能调用一次。 */
export function definePlugin(definition: PluginDefinition): void {
  if (started) throw new Error('definePlugin 只能调用一次');
  started = true;
  const handlers = definition.handlers;
  const socketPath = process.env.AICODE_IPC_SOCKET;
  const token = process.env.AICODE_IPC_TOKEN;
  if (socketPath && token) {
    const server = new PluginIpcServer({
      socketPath,
      token,
      onReady: () => {
        if (transport === 'stdio' || transport === 'closed') {
          void server.close().catch(() => undefined);
          return;
        }
        transport = 'binary';
        binaryAuthenticated = true;
      },
      onRequest: (method, params, context) => {
        if (transport !== 'binary') throw new IpcError('IPC_NOT_READY', 'Binary transport is not selected');
        const invocation = resolveHandlerInvocation(method, params, handlers);
        return invocation.handler(invocation.args, context);
      },
      onError: () => log('IPC channel error')
    });
    ipcServer = server;
    void server.start().then(() => {
      if (inputClosed || transport === 'stdio') return server.close();
      transport = 'binary';
      send({ jsonrpc: '2.0', method: 'ipc.ready', params: { socket: socketPath } });
    }).catch(() => {
      if (ipcServer === server) ipcServer = null;
      if (transport === 'waiting') transport = 'stdio';
      log('IPC startup failed');
    });
  } else transport = 'stdio';

  const rl = createInterface({ input: process.stdin });
  rl.on('line', (line) => {
    if (!line.trim()) return;
    let message: RpcMessage;
    try {
      message = JSON.parse(line) as RpcMessage;
    } catch {
      return;
    }
    if (!message || typeof message !== 'object' || Array.isArray(message)) return;
    if (message.id !== undefined && typeof message.id !== 'string' && typeof message.id !== 'number') return;
    if (typeof message.method === 'string' && message.id !== undefined) {
      const candidate = message.params;
      const params = candidate && typeof candidate === 'object' && !Array.isArray(candidate) ? candidate : {};
      if (!binaryAuthenticated && transport === 'binary' && ipcServer?.hasAuthenticationAttempt) {
        send({ jsonrpc: '2.0', id: message.id, error: { code: 'IPC_NOT_READY', message: 'Binary authentication is required' } });
        return;
      }
      if (!binaryAuthenticated && transport !== 'stdio') {
        try {
          resolveHandlerInvocation(message.method, params, handlers);
          transport = 'stdio';
          const server = ipcServer;
          if (server) void server.start().then(() => server.close()).catch(() => undefined);
        } catch {}
      }
      handleRequest(message.id, message.method, params, handlers);
    } else if (message.method) {
      return;
    } else if (message.id !== undefined) {
      handleResponse(message);
    }
  });
  rl.on('close', () => {
    inputClosed = true;
    transport = 'closed';
    for (const [id, waiter] of pending) {
      pending.delete(id);
      waiter.reject(new IpcError('IPC_CLOSED', 'Plugin input closed'));
    }
    const server = ipcServer;
    if (server) void server.start().then(() => server.close()).catch(() => undefined);
  });
}
