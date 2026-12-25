# Claw-Java 1.2.0-SNAPSHOT 实现状态

当前开发版基于 `737c221`。旧版分析保存在源码目录的 `docs/status-1.1.md`。当前能力以本文件、README 和可运行测试为准。

## 如何验证

```bash
mvn clean verify
./claw eval evals/cases
python3 scripts/smoke.py
python3 scripts/terminal_smoke.py
python3 scripts/terminal_recovery.py
```

| 层级 | 当前覆盖 |
|---|---|
| 核心 | 轮次上限与权限、重试分类、取消、连续只读调用并行、保序、上下文限额、工具配对、任务清单 |
| 协议 | OpenAI 与 Anthropic 工具编解码、SSE 分片、断流、429 和认证失败、缓存 token 统计 |
| 工具 | 工作区范围、符号链接、文件读写和撤销、命令输出限制与超时、MCP 进程退出与调用错误 |
| CLI | JSON 和管道输入、唯一前缀、切换模型、子任务并发和权限隔离、父子运行 ID、图片编码与恢复、临时目录内的真实 JAR 运行 |
| 终端 | tmux 中的交互授权、Ctrl-C 取消 SSE、差异预览、并发分支后用量和撤销、固定备注、任务清单、压力测试中断与恢复 |

首批脚本评测通过 6/6。它们使用固定模型决策，验证执行引擎行为，无法推断任意真实模型的任务成功率。

| 用例 | 检查点 |
|---|---|
| `grep_then_patch` | 搜索、读取、精准编辑并逐文件比对结果 |
| `parallel_read_batch` | 多个读取结果按原顺序进入对话 |
| `permission_denied` | 只读权限禁止写入 |
| `workspace_boundary` | 拒绝工作区外路径 |
| `retry_429` | 限流后重试一次成功 |
| `fatal_401` | 鉴权错误不重试 |

用 `./claw eval evals/cases/grep_then_patch.json --json` 可单独运行用例。新增用例应包含 `id`、`prompt`、`permission`、`steps`、`expect`，可用 `files` 声明相对路径和初始文本。评测只注册文件工具，临时目录会在结束时清理。工具列表、最终回答、最终文件内容、拒绝和重试次数可作为断言。CI 在检测到失败时返回非零退出码。

## 已知边界

- 真实模型测试需要使用者单独启用 `-Dclaw.live=true` 并配置密钥。默认验证没有向付费模型发送请求。
- 工作区路径限制依赖常规文件系统检查。Bash、MCP、并发替换目录等场景需要外层隔离。不要让不可信程序和助手共享敏感目录。
- 会话包含明文内容。运行日志仅保存元数据，回放不能重建原始提示词或工具参数。撤销记录只存在当前进程内。
- 手动总结会发起模型请求。自动压缩使用本地摘要和裁剪，可能遗漏未固定的历史信息。token 统计只汇总有 usage 的成功响应。
- 本地 MCP 支持基本工具发现、调用和取消。远程 HTTP、OAuth、通用工作流 DSL 和交互模式的图片输入仍未实现。
- 主测试环境为 Linux、Java 21、Maven 3.9。Windows 启动脚本未在 Windows 实机上测试。
