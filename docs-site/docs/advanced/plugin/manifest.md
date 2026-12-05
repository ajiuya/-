# 清单与能力声明

插件根目录的 `plugin.json` 描述包身份、兼容范围、处理入口与用途。仓库的 `plugins/schema/plugin.schema.json` 提供编辑器提示和开发校验；安装时仍由宿主重新检查实际包，Schema 校验通过不等于已安装或已授权。

## 从模板开始

复制 `plugins/template` 后，先调整插件 ID、版本、作者、源码仓库、名称和说明。名称、说明和工具标题可使用模板所示的多语言对象。清单引用的技能、页面、Schema 和运行时入口必须包含在安装包内，并使用相对于插件根目录的路径。

插件 ID 用于隔离安装内容、私有数据和授权。多个插件可来自同一仓库，但每个插件都应有自己的 ID 与发布 ZIP。相同 ID 的包属于替换操作。用户选择更新并启用或替换并启用后，信任绑定到这次校验的包。

## 内容与运行时

| 内容 | 运行要求 |
| --- | --- |
| 技能、子代理定义 | 读取静态文件即可；其中写下的命令不自动执行 |
| 工具、事件 handler、页面动作 | 声明运行时、入口文件及处理函数 |
| 包内页面与配置页 | 包含页面文件，使用宿主提供的安全桥 |
| 执行后端与工作流 | 分别声明 `executionBackends`、`workflows` 及所需handler，需要运行时 |
| 外部会话来源 | 新来源使用 `sessions`；原 `sessionSources` 与六个旧回调继续兼容，需要运行时 |
| 模型、备份、浮层、Shizuku 与后台能力 | 按清单声明用途，且在原生界面取得相应能力与操作授权 |

本版支持 `executionBackends`、`workflows`、`sessions` 三类贡献，每类最多32项。每项具有插件内局部 `id`、标题、可选说明及handler对象；身份、重复ID、字段范围和必需handler由宿主重新校验，不能仅因Schema提示可填写就省略安装检查。

以下是清单的贡献片段，需要与已有的插件身份、运行时入口和实际处理函数一起使用：

```json
{
  "contributes": {
    "executionBackends": [{
      "id": "remote",
      "title": "示例环境",
      "capabilities": { "workspaceDiscovery": "hybrid" },
      "handlers": {
        "fs": "backend.fs",
        "exec": "backend.exec",
        "workspaceList": "backend.workspaces"
      }
    }],
    "workflows": [{
      "id": "chat",
      "title": "示例工作流",
      "handlers": { "startTurn": "chat.start", "cancelTurn": "chat.cancel" }
    }],
    "sessions": [{
      "id": "external",
      "title": "外部会话",
      "handlers": { "readMessages": "external.read", "refresh": "external.refresh" }
    }]
  }
}
```

### 执行后端

文件系统与命令能力默认启用，因此相应的 `fs`、`exec` 必须存在；明确将能力设为false才可省略。终端默认关闭，启用时必须提供 `terminal`。`execStream`、`execHealth`、工作区扫描／创建／删除／选取handler按实际需要声明；没有流式命令handler时宿主可使用一次性命令结果，没有工作区管理handler时不提供相应操作。

工作区发现可用扫描、主动登记或混合方式。项目配置默认保存在App私有目录；只有明确声明为本地执行环境时，才可选择放入工作区目录。当前不支持插件后端的文件监听或端口转发，不能把对应能力设为true。环境种类描述目标工作区；插件脚本的启动仍使用手机所选PRoot／CHROOT。

### 工作流与外部会话

工作流必须提供开始、取消handler。启用压缩或标题生成时，还需提供对应handler。工作流只有统一的运行与授权流程，不声明旧BUILD／PLAN／AUTO权限模式，也不发送模式切换事件。

新外部会话来源必须提供 `readMessages`，可选刷新、创建、删除、重命名与置顶handler。来源声明决定界面可用的管理动作；成功创建需返回新会话摘要，其他变更也须明确确认成功，宿主才更新缓存。列表和状态推送只接受该插件当前内容中声明的来源，修订号在同一有效来源内递增，切源或重启不能靠旧修订号恢复许可。

原 `sessionSources` 保留 `listSessions`、`readSession`、`sendMessage`、`interruptSession`、`createSession`、`refresh` 六个回调及原接口，旧发送／停止仍通过原路径。新 `sessions` 使用工作流处理轮次，不把旧字段直接改名；两类来源的局部ID也不能重复。具体参数和回执见[工具与运行时](./tools-runtime.md)。

## 声明权限用途

顶层 `permissions` 可为已支持的能力声明用途：`modelAccess`、`shizuku`、`overlay`、`backup`、`httpTransform`、`autostart`。每一项使用带 `purpose` 的对象；用途必须是非空、无控制字符且不超过 200 个字符的说明。不认识的能力或附加字段会被拒绝。

```json
{
  "permissions": {
    "modelAccess": {
      "purpose": "使用用户选择的模型总结当前选中的文本"
    }
  }
}
```

这只是清单中的用途片段，还需与插件实际功能一致。安装、启用、能力授权和具体操作授权是独立步骤；修改用途或代码后不能沿用旧包的信任。

## 工具参数与页面接口

工具参数 Schema 支持宿主文档与模板中的 JSON 类型、对象属性、必填字段、数组和边界约束。`$schema` 与 `default` 可作为静态注解保留；宿主不会因为默认值注解就为工具参数注入缺失内容，也不会联网读取 Schema 地址。不支持的 Schema 关键字仍会使内容校验失败。

页面与进程使用同一份已实现的宿主方法契约，但并非所有入口都拥有相同的局部操作。关闭当前页面、订阅页面文件事件、控制当前浮层等操作依赖真实页面实例，不能由进程自行伪造页面身份。页面配置不能替用户批准工具、计划或系统权限。

## 发布前检查

执行清单、方法表、页面桥和类型检查，再构建运行时与页面。遇到未知贡献点、权限名称或缺少文件，应按具体位置修正声明；不要通过放宽校验器解决。

发布 ZIP 使用 `{id}_{version}.zip`，确保与来源索引的 ID 和版本一致。用户从商店获取后仍需核对原生预览；源码仓库文字与内容摘要不能证明作者身份或代码安全。
