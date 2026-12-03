import { binaryResult, createEventCoalescer, hostCall, permissions, sessions, sessionSource, workflow, workspaces } from '@jieapi/plugin-sdk';
import type {
  ExecutionBackendExecParams,
  ExecutionBackendFsOp,
  ExecutionBackendFsParams,
  ExecutionBackendTerminalParams,
  ExternalSessionPage,
  HostMethod,
  HostParamsOf,
  JsonObject,
  JsonValue,
  ExternalSessionCreateResult,
  PluginExternalSessionRef,
  PluginHandler,
  PluginWorkflowRef,
  PluginRequestContext,
  WorkflowEmitParams,
  WorkflowStreamEvent,
  WorkflowTurnRequest,
  WorkspaceRef
} from '@jieapi/plugin-sdk';
import type { JsonValue as CommonJson } from '../types/common';
import type { JsonValue as PageJson } from '@jieapi/plugin-sdk/page';

type Equal<A, B> =
  (<T>() => T extends A ? 1 : 2) extends (<T>() => T extends B ? 1 : 2) ? true : false;
type Assert<T extends true> = T;

export type SharedJson = Assert<Equal<CommonJson, JsonValue>>;
export type SharedPageJson = Assert<Equal<CommonJson, PageJson>>;
export type UnsupportedRuntimeMethods = Assert<Equal<
  Extract<HostMethod, 'host.tools.resolve' | `host.chat.resolve${string}`>,
  never
>>;
export type CurrentSessionMethods = Assert<Equal<
  Extract<HostMethod, `host.sessionSource.${string}`>,
  'host.sessionSource.setSessions' | 'host.sessionSource.setMessages' | 'host.sessionSource.pushEvent' |
  'host.sessionSource.setLoading' | 'host.sessionSource.setError' | 'host.sessionSource.setThinking'
>>;
export type WorkspaceMethods = Assert<Equal<
  Extract<HostMethod, `host.workspaces.${string}`>,
  'host.workspaces.upsert' | 'host.workspaces.set' | 'host.workspaces.remove'
>>;
export type ExternalSessionMethods = Assert<Equal<
  Extract<HostMethod, `host.sessions.${string}`>,
  'host.sessions.upsert' | 'host.sessions.replaceAll' | 'host.sessions.remove' |
  'host.sessions.setLoading' | 'host.sessions.setError' | 'host.sessions.setThinking'
>>;
export type WorkflowMethods = Assert<Equal<Extract<HostMethod, `host.workflow.${string}`>, 'host.workflow.emit'>>;
export type NoWorkflowPermissionMode = Assert<Equal<Extract<keyof WorkflowTurnRequest, 'mode'>, never>>;
export type NoWorkflowModeEvent = Assert<Equal<Extract<WorkflowStreamEvent, { type: 'modeChanged' }>, never>>;
export type ExactWorkflowEventTypes = Assert<Equal<WorkflowStreamEvent['type'],
  'assistant.delta' | 'reasoning.delta' | 'assistant.message' | 'tool.preparing' | 'tool.started' |
  'tool.progress' | 'tool.finished' | 'retrying' | 'keySwitched' | 'contextUsage' |
  'compaction.started' | 'compaction.finished' | 'compaction.failed' | 'workflowState' | 'completed' | 'failed'
>>;
export type FilesystemOps = Assert<Equal<ExecutionBackendFsParams['op'], ExecutionBackendFsOp>>;
export type FilesystemReadStream = Assert<Equal<Extract<ExecutionBackendFsParams, { op: 'readStream' }>['op'], 'readStream'>>;
export type FilesystemWriteStream = Assert<Equal<Pick<Extract<ExecutionBackendFsParams, { op: 'writeStream' }>, 'overwrite' | 'writeId'>, { overwrite: boolean; writeId: string }>>;
export type SourceRevisionRequired = Assert<Equal<Pick<HostParamsOf<'host.sessions.upsert'>, 'sourceId' | 'revision'>, { sourceId: string; revision: number }>>;
export type SessionHelperParams = Assert<Equal<Parameters<typeof sessions.replaceAll>[0], HostParamsOf<'host.sessions.replaceAll'>>>;
export type WorkflowHelperParams = Assert<Equal<Parameters<typeof workflow.emit>[0], WorkflowEmitParams>>;
export type PermissionRequestParams = Assert<Equal<Parameters<typeof permissions.request>[0], HostParamsOf<'host.permissions.request'>>>;
export type HandlerContext = Assert<Equal<Parameters<PluginHandler>[1], PluginRequestContext | undefined>>;

function protocolUsage(): void {
  const fs: ExecutionBackendFsParams = { backendId: 'community.demo:remote', workspaceId: 'project', path: '/project', op: 'readStream' };
  const writeStream: ExecutionBackendFsParams = { backendId: 'community.demo:remote', workspaceId: 'project', path: '/project/file', op: 'writeStream', overwrite: false, writeId: 'write' };
  const exec: ExecutionBackendExecParams = { backendId: 'community.demo:remote', workspaceId: 'project', command: 'pwd', projectPath: '/project', timeoutMs: 120000, unbounded: false };
  const terminal: ExecutionBackendTerminalParams = { backendId: 'community.demo:remote', workspaceId: 'project', op: 'start', command: 'pwd', notify: false };
  const page: ExternalSessionPage = { messages: [{ id: 'm', role: 'assistant', blocks: [{ type: 'text', text: 'hi' }] }], nextCursor: { next: 1 } };
  const turn: WorkflowTurnRequest = { sessionId: 's', turnId: 't', workflowId: 'community.demo:chat', userRequest: 'hi', workspacePath: '/project', recentMessages: [] };
  const event: WorkflowStreamEvent = { type: 'tool.finished', callId: 'c', status: 'success', result: { ok: true } };
  const json: JsonObject = { page: page.nextCursor ?? null, event: event.type };
  void binaryResult(new Uint8Array([1]), { contentType: 'application/octet-stream' });
  void createEventCoalescer({ windowMs: 16 });
  void sessionSource.setMessages({ sourceId: 'src', sessionId: 's', page: { messages: [] } });
  void hostCall('host.workspaces.upsert', { backendId: 'community.demo:remote', workspaces: [] });
  void workspaces.remove({ backendId: 'community.demo:remote', workspaceIds: ['project'] });
  void hostCall('host.sessions.replaceAll', { sourceId: 'external', revision: 0, sessions: [] });
  void sessions.setThinking({ sourceId: 'external', revision: 1, sessionId: 's', visible: false });
  void workflow.emit({ turnId: 't', sessionId: 's', sequence: 0, event });
  const reference: WorkspaceRef = { backendInstanceId: 'v1:PLUGIN:14:community.demo6:remote', workspaceId: 'project' };
  const source: PluginExternalSessionRef = { id: 'external', title: 'External', handlers: { readMessages: 'external.read' } };
  const definition: PluginWorkflowRef = { id: 'chat', title: 'Chat', handlers: { startTurn: 'chat.start', cancelTurn: 'chat.cancel' } };
  const created: ExternalSessionCreateResult = { ok: true, session: { sessionId: 's' } };
  void reference; void source; void definition; void created;
  void permissions.cancel('request');
  void fs; void writeStream; void exec; void terminal; void turn; void json;
}

function unsupportedUsage(): void {
  // @ts-expect-error Workspace registration does not accept another source as a backend ID substitute.
  void hostCall('host.workspaces.upsert', { sourceId: 'source', workspaces: [] });
  // @ts-expect-error Workspace removal uses workspaceIds, not sessionIds.
  void hostCall('host.workspaces.remove', { backendId: 'backend', sessionIds: ['project'] });
  // @ts-expect-error Unimplemented workspace aliases are not exposed.
  void hostCall('host.workspaces.register', { backendId: 'backend', workspaces: [] });
  // @ts-expect-error External session publications require the caller revision.
  void hostCall('host.sessions.replaceAll', { sourceId: 'source', sessions: [] });
  // @ts-expect-error External session publications require a declared local source ID.
  void hostCall('host.sessions.upsert', { revision: 1, sessions: [] });
  // @ts-expect-error Workflow events require the exact turn/session/sequence envelope.
  void hostCall('host.workflow.emit', { event: { type: 'completed' } });
  // @ts-expect-error Removed permission modes are not workflow events.
  const modeEvent: WorkflowStreamEvent = { type: 'modeChanged', mode: 'plan' };
  // @ts-expect-error Removed permission modes are not workflow turn parameters.
  const modeTurn: WorkflowTurnRequest = { sessionId: 's', turnId: 't', workflowId: 'wf', workspacePath: '/p', userRequest: 'hi', recentMessages: [], mode: 'build' };
  // @ts-expect-error Stream writes require their unique write identity.
  const writeStream: ExecutionBackendFsParams = { backendId: 'backend', workspaceId: 'project', path: '/file', op: 'writeStream', overwrite: true };
  // @ts-expect-error Stream reads require the target workspace identity.
  const readStream: ExecutionBackendFsParams = { backendId: 'backend', path: '/file', op: 'readStream' };
  // @ts-expect-error A successful create must supply the created session.
  const created: ExternalSessionCreateResult = { ok: true };
  void modeEvent; void modeTurn; void writeStream; void readStream; void created;
  // @ts-expect-error Approval decisions remain native.
  void hostCall('host.tools.resolve', { requestId: 'request', choice: 'once' });
  // @ts-expect-error IDL operation requires the exact filesystem arguments.
  const fs: ExecutionBackendFsParams = { backendId: 'remote', workspaceId: 'project', path: '/a', op: 'writeBytes' };
  void fs;
}

void protocolUsage;
void unsupportedUsage;
