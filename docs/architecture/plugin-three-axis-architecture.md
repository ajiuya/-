# 插件三轴架构与通信契约

本文对应上游三轴设计、SDK、二进制通信和统一宿主入口的本地适配。设计参考提交 `5a06188b20fe9461462daf2481fdbec4c1620776`、`a3dcc1bff97dca4a535c51aa72fa868f27925300`、`4072295c687c0b7cddf36df597276527643fcbef`、`63be1118126ceae59dbf634fbc4d40ed667ca41c`。实现以当前目录内代码及验证结果为准。

## 职责与生效范围

三轴分别描述执行环境、工作流、会话来源。它们通过稳定身份交换请求和事件，不要求同一个插件同时提供所有能力。第十六批正在将三轴贡献接入运行路径；本节描述源码契约，新增能力、累计回归和最终制品仍待主线验证，不以类型或静态对账代替验收。

| 轴 | 协议职责 | 当前实现边界 |
| --- | --- | --- |
| 执行环境 | 文件、命令、终端、健康状态、工作区发现与选取 | `executionBackends`经内容加载和注册表发布，`PluginExecutionBackendAdapter`委派文件／命令／终端，工作区支持扫描和主动登记 |
| 工作流 | 开始／取消一轮、流式内容、工具与压缩、标题生成 | `workflows`经注册表与`PluginAgentWorkflowAdapter`接入，事件绑定当前调用和轮次；压缩、标题能力可选 |
| 会话来源 | 外部会话元数据、消息读取、刷新和变更事件 | `sessions`映射为`PluginContent.externalSessions`及`PluginManager.externalSessions()`；旧`sessionSources`和六个回调完整保留 |

Schema、Kotlin解析器、内容与管理器和SDK围绕同一组真实贡献对账。清单校验与发布仍是两步：安装默认停用，当前内容经原生信任启用后才发布贡献；旧安装、内容或启用代次不能继续操作新贡献。工作流不引回BUILD／PLAN／AUTO权限模式，`mode`、`modeChanged`不属于新运行契约。

## 稳定工作区身份与运行态捕获

`WorkspaceRef(backendInstanceId, workspaceId)`只表示持久归属。后端ID以`v1:<kind>:`开头，kind区分`NATIVE_LOCAL`、`NATIVE_SSH`、`PLUGIN`；其后是长度前缀字段，不用可歧义的路径或分隔符拼接。原生本地包含profile身份，SSH包含规范化端点和用户，插件包含插件ID与后端局部ID；同路径、不同后端或配置仍是不同引用，引用由宿主生成。

稳定引用不含运行权限代际。实际操作另外冻结插件安装版本、内容摘要、启用代次、贡献发布、来源与选择修订、目标工作区执行捕获，以及独立的本机启动捕获。两者分别检查有效性；引用可备份，不代表旧执行许可、待决审批、Root／Shizuku状态或来源捕获可恢复。

插件Node／Python始终由手机当前所选PRoot／CHROOT运行。目标工作区可属于内置SSH或插件后端，不把目标引用当作插件进程启动环境；SSH工作区不会使Node自动运行到服务器。本地依赖准备也继续绑定实际本地运行环境。

schema73为会话保存工作流、状态及工作区归属；旧会话不按路径自动猜测后端，需要原生界面显式关联。关联仅改变归属，不发送历史请求或重放工具。新版数据库不支持被旧版应用直接读取，备份缺字段按旧数据兼容处理，不补造旧授权。

## 现有身份和权限核心

`PluginManager` 对安装内容、版本及启用代次进行捕获。`PluginHostGateway` 冻结工作区选择、执行模式和配置修订、本地运行时 owner、远端身份及已授权目录；调用使用现有 `PluginInvocationContext`，而不是从新协议材料中重新取得来源。

公共调用保留在 `PluginHostGateway.call`：

1. 校验方法和输入大小，并应用已有别名。
2. 执行 cleanup 调用范围限制。
3. 在 `whileCurrent` 内执行核心方法或唯一归属的扩展。
4. 各能力继续检查真实授权、具体操作策略、归属和当前身份。
5. 检查输出上限及返回期间的来源有效性。

页面和浮层先路由各自的局部操作，再调用公共网关。进程反调直接进入公共网关，不经过页面 handler 路由。当前页面关闭、文件订阅及浮层 self 操作都需要具体实例；`host.` 前缀只按既有规则解析一次。裸浮层 self 方法与插件级管理方法保留不同语义。

统一入口仅开放真实注册的方法，不继承聊天的Root、Shizuku、计划审批或工具许可。第十六批新增宿主方法为`host.workspaces.upsert/set/remove`、`host.sessions.upsert/replaceAll/remove/setLoading/setError/setThinking`、`host.workflow.emit`；各自使用独立来源校验，不提供register／unregister或任意send／stop别名。SDK、Schema、页面脚本和方法表检查脚本围绕实际支持集合对账。

工作区登记参数为`backendId`加`workspaces`或`workspaceIds`，只可操作本插件当前发布的后端，并经过具体操作授权。外部会话六类推送要求本插件`sessions`声明的`sourceId`及非负严格递增`revision`，六方法共用一个来源序列；原`host.sessionSource.*`仍只接受旧声明。创建、删除、重命名与置顶返回明确`PluginSessionMutationResult.Success`或`Rejected`，确认前不提前改列表。

工作流事件封套为`{turnId, sessionId, sourceKey?, sequence, event}`。`sourceKey`对External必需、Room省略；调用身份、插件安装／内容／启用代次、来源、轮次和会话均须匹配。`sequence`非负且严格递增，重复、结束后的迟到事件或消费者队列满均拒绝；`workflowState`事件可保存状态，`completed`／`failed`是领域终态。领域事件不进入通用页面总线。

## 双端线协议

二进制通信通过 Unix domain socket 传输。每帧有 16 字节的大端头：

| 偏移 | 长度 | 字段 |
| --- | --- | --- |
| 0 | 2 | magic，`0x4143` |
| 2 | 1 | 协议版本，`1` |
| 3 | 1 | 帧类型 |
| 4 | 4 | 无符号流编号 |
| 8 | 4 | JSON metadata 字节数 |
| 12 | 4 | raw payload 字节数 |

头后依次为 metadata 和 payload。metadata 使用严格 UTF-8 JSON 对象；长度在分配内存前检查。单帧 metadata 最多 1 MiB，payload 及同一流累计 payload 最多 16 MiB；实际宿主方法仍受其更严格的输入输出上限限制。分片不能绕过累计预算。

帧类型为 `REQ=1`、`RESP=2`、`ERR=3`、`STREAM_DATA=4`、`STREAM_END=5`、`EVENT=6`、`PING=7`、`PONG=8`、`WINDOW_UPDATE=9`。流编号 0 用于连接控制和事件；宿主请求使用低半区，SDK 请求使用高半区，分配时避开活动编号。

认证使用 `PING(0, {token})` 与 `PONG(0, {ok:true})`。两端都必须检查编号、帧类型、版本、metadata 内容和空控制载荷，不能把缺失 `ok` 当作认证成功。认证值不进入日志、测试报告或插件包。

`REQ` 的 metadata 为方法与 `params`，必要时标记分片。JSON 响应使用 `result`，较大 JSON 结果可标记编码后通过数据帧发送。事件使用 `{name,payload}`；两端不能分别猜测为 `method/args`。错误与取消有明确的终态，未知编号、重复请求和不合法阶段不能推进状态机。

EVENT是低层传输原语，当前宿主尚未提供插件到页面的通用事件消费者。[SDK](../../plugins/sdk/src/index.ts)的 `emit` 明确抛出 `METHOD_NOT_SUPPORTED`；未传入自定义 `send` 的 `createEventCoalescer()` 在创建时即抛同类错误，避免静默丢失事件。自定义发送器仍可用于已明确接线的消费端，不据此宣称通用页面事件已开放。

三轴专门入口统一为`backend.invoke`、`workflow.invoke`、`sessions.invoke`，请求封套保留`handler`与`args`。宿主`invokeBinary`、`invokeStream`、`uploadBinary`返回`BinaryResult(meta,payload)`或`BinaryStreamChunk(meta,payload,ended)`；`ended`只表示传输终态，不推定进程退出码、文件提交或工作流完成。SDK返回`binaryResult(payload,meta)`或异步迭代块，上传通过当前请求的`payloadStream`消费。

文件适配器实际派发`readStream`和`writeStream`，Bound调用同时带`backendId`、`workspaceId`。读取流没有额外`maxBytes`参数，调用方继续执行读取预算；写流带`overwrite`和唯一`writeId`，回执需`ok=true`且`bytesWritten`与实际上传相等。`readFile`、`readBytes`和指纹由宿主从流派生，不当作独立wire op。健康回执使用`ready`，终端列表由本地已归属句柄的状态组成，不额外派发`list`。

流式消费使用256KiB窗口、显式额度更新和有界等待；块消费后才释放额度，空块及metadata也有额度成本，避免只按裸字节记账导致无界队列。取消和来源失效关闭对应生产与消费。非流式及流式请求的单帧、累计预算和业务上限分别保持，不用更多分片扩大权限或内存预算。

已有JSON宿主API不能接收额外裸二进制内容；非空载荷必须明确拒绝或进入已定义的专门协议，而不能被悄悄丢弃后按JSON参数完成授权。

## 协商与执行

宿主为每次进程启动建立独占通信目录，经现有路径转换向 SDK 提供 `AICODE_IPC_SOCKET` 和 `AICODE_IPC_TOKEN`。SDK 在 socket 监听就绪后发送严格的 stdio `ipc.ready` 通知。旧插件没有宣告时继续纯 stdio。

协商等待有界。进程选定通信方式后，不把已经派发的请求换到另一个通道重发。仅持有运行时内部“请求字节尚未发送”的明确结果时，才可进入已经支持的stdio兼容调用；该内部判定不作为插件自行制造的外部授权。握手失败、超时、断连或未知结果都不能被解释为“请求未执行”。

每个收到的请求在首帧固定当前调用身份。分片积累、handler 调用、宿主反调和结果送达始终使用该身份；后续调用开始不能为旧片段补上新的授权。常驻进程的空闲回调仍受原有白名单和来源检查约束。

队列、活动请求、接收中的流与累计字节均有上限。写入采用背压，不以无界队列缓解慢端；取消会结束相应等待与生产。连接、握手、请求和关闭分别使用自己的时限，原生授权等待遵循原调用范围，不能因协议升级任意缩短。

## 资源归属与关闭

通信目录位于已映射的 `plugins` 可写区域，每次启动使用短随机代次。目录和 socket 的路径长度、身份、符号链接与权限都需要检查。CHROOT 不新增顶层挂载，也不借另一实例或宿主路径连接。

socket 与文件描述符由本次进程条目持有；连接、认证和发布之间每次跨异步边界都复查关闭状态与来源。撤权后完成的连接立即关闭，不能进入新条目。SDK 在监听时以受限创建掩码得到私有 socket，CHROOT guest 与 App 属主不同时只调整本次 socket 的属主，不通过扩大文件权限解决连接。

关闭前发现目录或 socket 身份被替换时，保留可疑路径和监听资源引用，返回清理结果未知，不把 `unref` 当作文件描述符已释放。Node 的正常 Unix socket 关闭会由 libuv 按绑定路径移除文件；前置身份校验与该内部移除不是一个原子操作，同一 UID 的并发改写或 guest root 仍可影响该窗口。这里提供来源校验与失败反馈，不宣称 socket 路径是对这些进程的安全沙箱。

关闭句柄和已核实清理是不同结果。真实 `LocalRuntimeCleanup` 为 UNKNOWN、异常或超时时，不能把资源静默、依赖 generation 发布、替换或卸载写成成功；某个新进程成功清理，也不能证明旧的未知资源已经清理。局部不确定结果绑定原条目及安装身份，不把一条历史 UNKNOWN 升格为所有新来源的全局阻挡。

## 验收证据

验证分别覆盖：帧的黄金字节与边界、SDK 和宿主互通、真实本地 UDS、Android 连接器替身、进程条目的来源及清理结果、页面／浮层／进程的入口矩阵、已有权限和会话回归。

完整回归以实际 JUnit 方法 ID 对账，不以文件数或循环检查次数当作用例数。第十六批以261类4028个不同actual JUnit方法标识为保护基线，新增用例单独核对；原Node90项与9项契约测试保留，SDK和Node测试另列结果。设备安装、实际插件启用、手机 socket 映射与真实外部服务调用不由主机测试推定通过。

第十五批最终V3实际通过259类4005个不同JUnit方法，固定旧基线3942项保留，新增或首次纳入63项；使用同源Gradle物化产物上的direct JUnit4，不冒称Gradle Test任务。Node的90项SDK／示例及9项契约检查分别通过，原签名1.13.0（1184）Universal Release已构建并完成静态验包，完整证据见[第十五批验证报告](../../app/build/reports/upstream-batch15-verification-20261201.json)。

第十五批上述Release的生产宿主走 `PluginProcessTransport.channel.request`，当时没有调用低层 `PluginBinaryChannel.openStream`／`deliverChunk`；这两个库级方法被该历史Release的R8移除，相应 `PLUGIN_STREAM_BACKPRESSURE` 字符串不在该APK中。第十六批新增实际流式调用，须以本批最终构建重新核对R8及制品，不用历史APK或同源JVM测试声称当前Release包含该错误码或已完成Android流式交互验收。各批开发与后续修复记录见[开发文档](../阿九工作台开发文档.md)。
