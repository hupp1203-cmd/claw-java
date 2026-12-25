# 🦞 Claw-Java

Java 21 编写的终端编程助手。它可以搜索代码、精准修改文件、运行命令、并行分析项目，也能记录每次运行的工具决策、失败位置和重试过程。支持 OpenAI、Anthropic、DeepSeek 与本地 stdio MCP 工具。

## 从这里开始

**已经下载便携包**时，安装 Java 21 后解压，在解压目录打开终端。Linux 和 macOS 用 `./claw`，Windows 用 `claw.cmd`。只有 JAR 时，也可以用 `java -jar claw-cli-1.2.0-SNAPSHOT.jar --help`。

```bash
./claw --version
./claw doctor
./claw --demo -p "查看示例" --no-save --no-trace
./claw eval evals/cases
```

`--demo` 通过固定脚本让真实的 `find` 工具列出最多 10 个文件，不调用模型。`eval` 在独立的临时目录运行离线行为测试。两者都无需 API 密钥。

**从源码构建**需要 JDK 21 和 Maven 3.8+。

```bash
git clone https://github.com/hupp1203-cmd/claw-java.git
cd claw-java
mvn clean verify
./claw --help
```

已下载改进版源码时，直接在解压后的项目根目录执行后两条命令。首次构建会从 Maven Central 下载依赖。`python3 scripts/package.py` 可以生成包含启动脚本、JAR 和评测用例的 ZIP。

## 接入模型

运行 `./claw doctor` 查看配置位置和已配置的服务商。它只做本地检查，不能验证密钥是否有效。把对应密钥写入 `~/.claw-java/config` 或环境变量。配置文件示例如下。

```properties
OPENAI_API_KEY=填入自己的密钥
CLAW_PROVIDER=openai
CLAW_MODEL=gpt-4o
```

| `--provider` | 密钥变量 | 可选完整 API 地址 |
|---|---|---|
| `openai` | `OPENAI_API_KEY` | `OPENAI_API_ENDPOINT` |
| `anthropic` | `ANTHROPIC_API_KEY` | `ANTHROPIC_API_ENDPOINT` |
| `deepseek` | `DEEPSEEK_API_KEY` | `DEEPSEEK_ANTHROPIC_ENDPOINT` |
| `deepseek-openai` | `DEEPSEEK_API_KEY` | `DEEPSEEK_API_ENDPOINT` |

`deepseek` 使用 Anthropic Messages 协议，`deepseek-openai` 使用 OpenAI Chat Completions 协议。模型名可通过 `--model` 指定，请使用账号支持的名称。自定义服务地址需包含请求路径，例如 `https://example.com/v1/chat/completions`。仅为可信服务配置密钥。

命令行优先于环境变量，环境变量优先于用户配置。兼容旧版启动目录下的 `.claw-java/config` 中的密钥和 DeepSeek 模型默认值。自定义地址、`CLAW_SYSTEM_PROMPT`、默认服务商和工作目录只读环境或用户配置。请勿把密钥提交到版本库。

## 三种常用方式

```bash
# 交互式会话，目录名可包含空格
./claw -d "/path/to/my project" --provider openai

# 只读批处理，标准输出是一条 JSON
./claw -p "说明调用链并列出相关文件" --json --timeout 120

# 从管道读取任务，允许精确编辑，不授权 shell
cat task.md | ./claw -p --allow edit --max-rounds 8 --json
```

| 权限 | 行为 |
|---|---|
| `ask` | 交互默认。输入 `y` 批准一次，回车或 `n` 拒绝，`always` 记住批准，`never` 禁止本会话内该工具 |
| `read-only` | 批处理默认。仅允许 `find`、`grep`、`read_file` |
| `none` | 不提供工具定义，即使模型返回工具调用也拒绝 |
| `allow-all` | 允许全部已注册工具。仅应在可信、隔离的环境使用 |

- `--allow edit,write_file` 在只读工具上追加授权。`--allow bash` 允许任意命令，具有当前用户的系统权限。`--permission ask` 无法在批处理中使用。
- 在 `ask` 下，`always` 对 Bash 只匹配同一条命令，对写入和编辑只匹配相同工具和路径，对抓取只匹配相同 URL。其余工具按名称记忆。`/permissions reset` 清除临时决定。`/clear` 与恢复会话也会清除临时决定，命令行授权仍然有效。
- 文件工具限制在工作目录，拒绝符号链接和 `.git`、`.claw-java`、`.ssh`、`.aws`、`.env` 等路径。搜索默认跳过隐藏项。文件工具对读写文本设有 8 MiB 限制。网络抓取限制响应大小并检查目标地址。
- **工作目录不等于操作系统沙箱。** Bash 和用户配置的 MCP 程序可访问工作区外的资源。仓库内其他敏感文件仍可能被读取并发给模型。处理不可信项目时请使用隔离账户或容器。

### 带截图提问

```bash
./claw --provider openai --image ui.png -p "检查截图里的布局问题" --no-save
```

`--image` 在批处理模式下接受工作区内一张不超过 3 MiB 的 PNG、JPEG、GIF 或 WebP。请选择支持图片的 OpenAI 或 Anthropic 模型。图片会发送给所选服务商，也会随会话保存在本地。若不希望保留图片，请使用 `--no-save`。

## 交互命令速查

| 命令 | 用途 |
|---|---|
| `/help`、`/tools` | 查看命令和工具。Tab 可补全命令 |
| `/model [名称]` | 查看或切换当前服务商的模型，保留对话与工作目录 |
| `/context`、`/usage` | 查看上下文估算和本次打开会话以来服务商已报告的用量 |
| `/permissions [模式或 reset]` | 查看或更改权限 |
| `/tasks` | 列出任务。用 `/tasks add 编写测试`、`/tasks start 1`、`/tasks done 1` 或 `/tasks remove 1` 更新 |
| `/pin [内容]`、`/unpin 1` | 固定或移除长期约束，压缩后保留 |
| `/changes`、`/diff [序号]`、`/undo` | 查看文件工具改动、预览或撤销最近一次修改 |
| `/compact` | 请求模型总结较旧的历史，保留首条请求和最近一轮完整对话 |
| `/resume [ID 或 last]`、`/clear` | 列出会话、按唯一前缀恢复、另开会话 |
| `/runs`、`/debug [ID 或 last]` | 查看近期运行、复查一次运行的事件 |
| `/fork` | 复制当前对话到新的会话 ID，保留原会话 |
| `/exit`、`/quit` | 退出。输入行末加反斜杠可续行。运行中按 Ctrl-C 取消 |

`/undo` 只跟踪本次打开会话以来 `edit` 与 `write_file` 完成的改动，最多 30 次且合计最多约 800 万字符。撤销新建文件时会删除该文件，保留创建的目录。文件已变化、有外部改动冲突或超出记录上限时，需自行核对。无法撤销 Bash、MCP、网络操作或恢复上次进程里的撤销栈。

## 长任务和自动化

- `--max-rounds` 默认 25。耗尽后只请求一次文字总结，不再执行工具。连续的只读调用最多 4 个并发，按模型给出的顺序写回结果。写入、Shell 和外部工具串行。
- `--budget` 默认 64,000 个估算输入 token。估算采用 CL100K_BASE，未包含所有服务商特有开销和工具 schema。超限时会压缩早期历史或缩短本轮请求里的工具输出。`/usage` 与 JSON 的 `usage` 汇总成功响应中服务商报告的用量，包含子任务，不代表精确账单。
- `dispatch_agents` 最多分派 10 个独立任务，每个子任务仅能读取项目文件，无法继续分派。`todo_write` 用于更新会话清单。清单与固定备注随会话保存。
- 对 429、5xx 和部分网络错误最多请求 3 次。收到流式文本后不重放。401/403 直接失败。服务商报告上下文过长时只有在可缩短输入的情况下才重试一次。
- `--timeout 120` 限制单次批处理的模型调用、工具执行和退避总时间。退出码 0 表示运行完成，1 表示运行或评测失败，2 表示参数错误，124 表示超时，130 表示中断。工具失败可交给模型处理，运行完成不保证所有工具都成功。
- `--verbose` 把事件写入标准错误。`--json` 面向批处理。中断和超时不会回滚已产生的副作用，重试之前请检查实际文件状态。

```bash
./claw sessions --json
./claw --resume last -p "继续完成剩余任务" --json
./claw --resume last --fork -p "尝试另一种思路"
./claw runs
./claw replay last --dry-run
./claw replay last --from-step 3 --markdown > report.md
```

会话以明文 JSON 原子替换到 `~/.claw-java/sessions/`，可能包含提示词、源代码和工具输出。`--no-save` 可禁用保存。新会话会记录工作目录，恢复时需要相同的目录与服务商。旧版没有目录字段的会话无法做此校验。若两个进程恢复同一版本后分别修改，后保存者会自动分支，避免覆盖另一份修改。此时会显示新会话 ID，保留本进程的用量统计和撤销记录，清除临时授权。

运行元数据写入 `~/.claw-java/runs/<runId>.jsonl`，不记录原始消息、请求头或工具参数。`--no-trace` 可禁用。回放只读取事件，不会重新执行模型请求或工具。

## 接入本地 MCP 工具

仅加载明确指定的可信 JSON 配置。指定 `--mcp-config` 会在启动时执行配置里的程序并进行工具发现，先于工具调用确认。请检查命令、参数和环境变量。服务端应通过标准输入输出传输逐行 JSON-RPC。

```json
{
  "mcpServers": {
    "local": {
      "command": "python3",
      "args": ["/absolute/path/to/scripts/echo_mcp.py"]
    }
  }
}
```

```bash
./claw --mcp-config /path/to/mcp.json
./claw --mcp-config /path/to/mcp.json --allow mcp__local__echo -p "使用 echo 工具返回 hello"
```

外部工具使用 `mcp__服务名__工具名`。当前支持本地 stdio、工具发现、文本与结构化结果。中断正在调用的 MCP 服务会终止该进程，需要重新启动 CLI 才能再次使用它。`--demo` 和 `--permission none` 禁用 MCP。

## 开发与验证

```bash
mvn clean verify
./claw eval evals/cases --json
python3 scripts/smoke.py
python3 scripts/terminal_smoke.py
python3 scripts/terminal_recovery.py
python3 scripts/soak.py 1000
python3 scripts/terminal_soak.py --seconds 60
```

脚本需要 Python 3.10+，其中 HTTP 和终端测试使用本机回环网络，终端测试还需 tmux。所有默认测试使用本地替身，不会消耗模型额度。显式加 `-Dclaw.live=true` 才会运行需要真实凭据的集成测试。

### 终端稳定性测试

在 Linux 或 macOS 上从源码构建后，选择按轮数或按时间运行。每轮检查终端回复和磁盘快照，轮流执行文件查找、MCP 调用、拒绝写入和普通问答。每 20 轮恢复会话，每 50 轮执行压缩。日志逐轮落盘，Linux 还会记录进程的常驻内存和文件描述符数量。

```bash
python3 scripts/terminal_soak.py --turns 730 --interval 0.1 --report target/fast.jsonl
python3 scripts/terminal_soak.py --seconds 25500 --interval 35 --report nightly.jsonl
```

如果第二条命令中断，在原命令末尾加 `--resume` 重新启动。使用同一个 JAR、间隔和目标，保留原报告。脚本只会续写未完成的报告。重启后会启动全新的终端并增加 `segment`，不计停机时间。末行 `complete` 为 `true` 表示达到目标且客户端正常退出。只有 `segment` 为 1 才表示在同一进程内完成。快速轮次测试和按时间测试各自记录结果。

### 模块

| 模块 | 阅读入口 |
|---|---|
| `claw-core` | `AgentLoop`、`QueryEngine`、`ContextBuilder`、`PermissionManager`、`RunTrace` |
| `claw-provider` | `HttpProvider`、`RequestCodec`、`StreamDecoder`、`Usage` |
| `claw-tools` | `ToolRegistry`、`WorkspaceTool`、`ChangeHistory`、`McpServers` |
| `claw-cli` | `ClawApplication`、`ClawContext`、`ClawRepl`、`SessionStore`、`EvalRunner` |

查看 [实现状态](STATUS.md)、[项目路线图](PLAN.md) 和 [原有示例](https://hupp1203-cmd.github.io/plane-war/)。本项目供学习和研究使用。

## License

MIT
