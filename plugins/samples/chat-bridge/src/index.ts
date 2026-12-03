import { definePlugin, type PluginArgs, type PluginHandler, type ObserveHookResult } from '@jieapi/plugin-sdk';

const handlers = {
  'hooks.observePermission': (): ObserveHookResult => ({
    logs: ['授权仍由宿主原生界面处理。']
  }),

  'hooks.runFinished': (): ObserveHookResult => ({
    logs: ['已观察到会话运行结束。']
  }),

  'actions.notifySession': (args: PluginArgs): { message: string } => ({
    message: args.sessionId
      ? `已触发会话动作 ${String(args.sessionId).slice(0, 8)}`
      : '未收到会话上下文'
  })
} satisfies Record<string, PluginHandler>;

definePlugin({ handlers });
